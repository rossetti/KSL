/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package ksl.modeling.agent

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import ksl.animation.AnimationEvent
import ksl.modeling.elements.EventGenerator
import ksl.modeling.elements.GeneratorActionIfc
import ksl.modeling.entity.ProcessModel
import ksl.modeling.entity.Registration
import ksl.modeling.entity.ResumeSource
import ksl.modeling.entity.WaitTrigger
import ksl.modeling.variable.Response
import ksl.modeling.variable.ResponseCIfc
import ksl.modeling.variable.TWResponse
import ksl.modeling.variable.TWResponseCIfc
import ksl.simulation.ConditionalAction
import ksl.simulation.KSLEvent
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.RVariableIfc

/**
 *  Container for an agent-based modeling layer that runs alongside KSL's
 *  process view. Following the precedent of
 *  [ksl.modeling.entity.TaskProcessingSystem], an `AgentModel` ships two
 *  kinds of agent — transient and permanent — plus the supporting
 *  machinery (inner-class [Statechart] and [AgentMailbox]) that lets
 *  both kinds work uniformly.
 *
 *  Transient and permanent split:
 *   - [Agent]: a transient `Entity`-based actor (an `inner class`).
 *     A `QObject` under the hood, not a `ModelElement`, so it can be
 *     constructed *during* a replication. No automatic per-agent
 *     statistics. Use for arrival-driven populations, swarms, dynamic
 *     coalitions.
 *   - [PermanentAgent]: a `ModelElement`-derived setup-time actor.
 *     Constructed before `simulate()` runs. Full KSL lifecycle hooks
 *     and can register per-agent `Response`/`TWResponse` statistics.
 *     Use for structural cast members, named role-holders, anything
 *     where you want individual stats.
 *
 *  Both implement [AgentLike] (mailbox + name + currentTime) so the
 *  same [Statechart] and [AgentMailbox] machinery serves both.
 *
 *  Messaging:
 *   - Each agent has its own [AgentMailbox], a plain object rather than
 *     a `ModelElement`, which is what makes transient agents possible:
 *     agent construction creates no `ModelElement` child. A send calls
 *     `deliver` on the recipient's mailbox, in the sender's call, at the
 *     current time; there is no shared queue between sender and
 *     recipient. The mailbox offers the message to a reservation, then to
 *     a waiting receiver, and otherwise keeps it and shows it to the
 *     statechart.
 *   - Per-mailbox queue statistics are not collected automatically.
 *     Permanent agents can register their own `Response`/`TWResponse`
 *     observers if they want individual stats (see the
 *     [ksl.modeling.entity.TaskProcessingSystem.TaskProcessorPerformance]
 *     pattern).
 *
 *  Statechart:
 *   - [Statechart] is an `inner class` of `AgentModel`, not a
 *     `ModelElement`. It uses the outer's `protected schedule(...)` and
 *     `executive` to schedule timeout events and register conditional
 *     actions. Lifecycle (start/stop on replication boundaries) is
 *     driven by `AgentModel.initialize()` / `afterReplication()` for
 *     transient `Agent`s, and by each `PermanentAgent` /
 *     `AgentResource`'s own lifecycle hooks for the permanent case.
 *
 *  @param parent the parent model element
 *  @param name an optional name for the agent model
 */
open class AgentModel(
    parent: ModelElement,
    name: String? = null,
) : ProcessModel(parent, name) {

    companion object {
        /**
         *  Logger for the agent layer, under the category
         *  `ksl.modeling.agent.AgentModel`.
         *
         *  Currently it reports one condition: a `transitionTo` issued from a state's
         *  exit action, which is deferred rather than substituted and so causes the
         *  in-flight transition's target to be entered on the way through. See the
         *  `Statechart` KDoc for what that means and why. Raise the category to WARN
         *  or lower to see it; it is silent otherwise.
         */
        val logger: KLogger = KotlinLogging.logger {}

        /**
         *  The default priority of the event that starts a statechart. It is ahead of every other priority, so a
         *  statechart is in its first state before the other events of its instant occur.
         */
        const val STATECHART_START_PRIORITY: Int = Int.MIN_VALUE
    }

    // ── Registry of setup-time agents ────────────────────────────────────────

    private val _agents: MutableList<AgentLike> = mutableListOf()

    /** Contexts created in this model, for the animation layer to enumerate spaces. */
    private val _animationContexts: MutableList<Context<*>> = mutableListOf()

    /** The model's contexts, so the animation coordinator can emit their projections' spaces. */
    internal fun animationContexts(): List<Context<*>> = _animationContexts

    /**
     *  The setup-time agents that drive the per-replication restart: `Agent` and `PermanentAgent`.
     *  By design this registry does **not** include `AgentResource`s (which manage their own
     *  statechart lifecycle) or transient `Agent`s created *during* a replication; both are instead
     *  surfaced via [AgentRegistryObserver]. (See `AgentRegistryObserverTest`.)
     *
     *  Registration is one-way on purpose: there is no way to drop an entry. Because
     *  membership here is what drives the per-replication restart, removing one would
     *  silently stop a `PermanentAgent` restarting on later replications. To retire an
     *  agent, use `AgentLike.dispose` for its behaviour and [Context.remove] for its
     *  population membership; neither touches this registry.
     */
    val agents: List<AgentLike>
        get() = _agents

    val agentCount: Int
        get() = _agents.size

    /**
     *  Setup-time resource-agents ([ksl.modeling.agent.AgentResource]). Kept **separate** from
     *  [_agents] on purpose: by design (see `AgentRegistryObserverTest`) the public [agents]
     *  registry holds only `Agent`/`PermanentAgent` (the per-replication-restart drivers), not
     *  `AgentResource`s. This list exists so integrations (e.g. the animation registry snapshot)
     *  can still find setup-time resource-agents whose construction predates their attach.
     */
    private val _setupResourceAgents: MutableList<AgentLike> = mutableListOf()

    /**
     *  All setup-time agents an integration should announce/wire at replication start: the public
     *  [agents] plus setup-time [ksl.modeling.agent.AgentResource]s. Used by the animation
     *  registry-snapshot so resource-agents (and their statecharts) are covered without polluting
     *  the public [agents] registry.
     */
    internal fun snapshotAgents(): List<AgentLike> = _agents + _setupResourceAgents

    /**
     *  Registers a resource-agent. It is announced to observers (so a registry observer present at
     *  construction sees it) and, when created at setup time, recorded in [_setupResourceAgents] for
     *  the replication-start snapshot — but it is deliberately NOT added to the public [agents]
     *  registry.
     */
    internal fun registerResourceAgent(agent: AgentLike) {
        if (!model.isRunning) {
            _setupResourceAgents.add(agent)
        }
        notifyAgentRegistered(agent)
    }

    private val registryObservers: MutableList<AgentRegistryObserver> = mutableListOf()

    /**
     *  Register an [AgentRegistryObserver] to be notified when any agent
     *  (setup-time or transient) is constructed and registered with this
     *  model. Typically attached at setup time. See [AgentRegistryObserver].
     */
    fun attachRegistryObserver(observer: AgentRegistryObserver) {
        registryObservers.add(observer)
    }

    /** Remove a previously-attached [AgentRegistryObserver]. No-op if not attached. */
    fun detachRegistryObserver(observer: AgentRegistryObserver) {
        registryObservers.remove(observer)
    }

    /** Number of currently-attached [AgentRegistryObserver]s (for diagnostics). */
    val registryObserverCount: Int
        get() = registryObservers.size

    internal fun notifyAgentRegistered(agent: AgentLike) {
        if (registryObservers.isEmpty()) return
        for (o in registryObservers.toList()) o.onAgentRegistered(agent)
    }

    // ── Mailbox (POJO inner class) ───────────────────────────────────────────

    /**
     *  Observer hook for an [AgentMailbox]. Called for every successful
     *  delivery (whether the message was queued or handed off directly
     *  to a waiting receiver) and for every successful consumption
     *  (whether via `tryTake`, `consume`, or `Waiter` match). Used by
     *  [AgentPerformance] to gather mailbox traffic statistics without
     *  coupling the mailbox to the statistics machinery.
     *
     *  Default methods are no-ops so observers only need to override
     *  what they care about.
     */
    interface MailboxObserver<M : AgentMessage> {
        fun onMessageDelivered(message: M, currentSize: Int) {}
        fun onMessageConsumed(message: M, currentSize: Int) {}
    }

    /**
     *  Observer hook for a [Statechart]. Fires on every state entry,
     *  state exit, and completed transition. Used by [AgentPerformance]
     *  to gather statechart-state statistics (time-in-state,
     *  entry counts, transition counts).
     *
     *  Default methods are no-ops.
     */
    interface StatechartObserver {
        /** Fires after entry actions have run for the entered state. */
        fun onStateEntered(stateName: String, time: Double) {}

        /** Fires after exit actions have run for the exited state. */
        fun onStateExited(stateName: String, time: Double) {}

        /**
         *  Fires once per completed transition, after both exit
         *  actions of [fromState] and entry actions of [toState] have
         *  run. A self-transition (transitionTo current state) still
         *  counts.
         */
        fun onTransition(fromState: String, toState: String, time: Double) {}
    }

    /**
     *  Observer hook notified when an agent — [Agent] (setup-time *or*
     *  transient/runtime), [PermanentAgent], or [AgentResource] — is
     *  constructed and registered with this model. Its purpose is to
     *  hand external/integration/reporting code a reference to every
     *  agent that comes into existence, *including transient agents
     *  created during a replication that are not in the [agents]
     *  registry and could not otherwise be referenced*.
     *
     *  Timing: fires from the agent's base constructor. The agent's
     *  [AgentLike.mailbox] is available (so a [MailboxObserver] can be
     *  attached immediately), but a statechart configured in a
     *  *subclass* `init { statechart { ... } }` is not installed yet —
     *  attach a [StatechartObserver] when the chart is built, or read
     *  `agent.statechart` later. There is intentionally no
     *  disposal/deregistration counterpart: transient agents may simply
     *  be garbage-collected, so end-of-life is not reliably observable
     *  here — observe a process completion or a statechart final state
     *  instead.
     *
     *  Attach via [attachRegistryObserver]; non-suspending, so it is
     *  safe to call from coroutine-free integration code.
     */
    interface AgentRegistryObserver {
        fun onAgentRegistered(agent: AgentLike) {}
    }

    /**
     *  A typed mailbox that holds [AgentMessage] values for a single
     *  [AgentLike] owner.
     *
     *  This is a *POJO* inner class — not a `ModelElement`, not backed
     *  by a `BlockingQueue`. Storage is a plain [ArrayDeque]; suspending
     *  receives use [ksl.modeling.entity.ProcessModel.Entity.Suspension]
     *  directly, which is KSL's per-entity custom-suspension primitive.
     *  This means a mailbox can be constructed at any time (notably,
     *  when its owning [Agent] is created during a replication).
     *
     *  Per-mailbox queue statistics are *not* collected. If you need
     *  them, register a `Response`/`TWResponse` observer at setup time
     *  via [PermanentAgent] and update it from your own send/receive
     *  call sites.
     *
     *  The mailbox is unbounded: [deliver] never blocks. Capacity-based
     *  back-pressure can be added later if needed.
     */
    open inner class AgentMailbox<M : AgentMessage> internal constructor(
        val owner: AgentLike,
    ) {

        /**
         *  Records a process waiting for a message on this mailbox. The
         *  predicate selects which messages this waiter accepts. A waiter
         *  of [receiveMessage] has a [suspension], which a matching message
         *  resumes after setting [result]. A waiter of a message trigger has
         *  a [registration] instead, and a matching message claims the
         *  trigger's wait.
         */
        internal inner class Waiter(
            val predicate: (M) -> Boolean,
            val suspension: ProcessModel.Entity.Suspension?,
            val registration: Registration? = null,
        ) {
            var result: M? = null

            /** When its wait began: for a message trigger, when the trigger's wait began. */
            val waitBegan: Double = registration?.group?.startTime ?: time
        }

        private val pending: ArrayDeque<M> = ArrayDeque()
        private val waiters: MutableList<Waiter> = mutableListOf()
        private val arrivalListeners: MutableList<(M) -> Unit> = mutableListOf()
        private val observers: MutableList<MailboxObserver<M>> = mutableListOf()
        private val reservations: MutableList<Reservation> = mutableListOf()

        /**
         *  A scoped capture of messages matching [predicate]. While
         *  active, a matching message delivered to this mailbox is routed
         *  into the reservation's private [buffer] with priority over
         *  waiters, the pending queue, and arrival listeners — so a
         *  reserved conversation (e.g. a Contract-Net round) is never
         *  seen or consumed by an unrelated receiver on the same mailbox
         *  (a statechart `onMessage` handler, another `receiveMessage`).
         *  Call [release] when done.
         */
        inner class Reservation internal constructor(
            internal val predicate: (M) -> Boolean,
        ) {
            internal val buffer: ArrayDeque<M> = ArrayDeque()

            /** Messages captured so far, in arrival order. */
            fun collected(): List<M> = buffer.toList()

            /** Stop capturing; subsequent matching messages flow normally. */
            fun release() {
                reservations.remove(this)
            }
        }

        /**
         *  Reserve all messages matching [predicate] into an isolated
         *  side-channel until the returned [Reservation] is released.
         */
        internal fun reserve(predicate: (M) -> Boolean): Reservation {
            val r = Reservation(predicate)
            reservations.add(r)
            return r
        }

        /** Number of messages currently in the mailbox awaiting consumption. */
        val size: Int
            get() = pending.size

        val isEmpty: Boolean
            get() = pending.isEmpty()

        val isNotEmpty: Boolean
            get() = pending.isNotEmpty()

        /**
         *  Non-suspending message insertion. If a process is currently
         *  suspended in [receiveMessage] with a matching predicate,
         *  hand the message directly to that waiter and resume it.
         *  Otherwise queue the message in [pending] and fire any
         *  registered arrival listeners. Once the replication's events
         *  have ended (a message sent from `replicationEnded()`), nothing
         *  can be resumed: the message is queued, and no waiter or arrival
         *  listener is offered it.
         */
        fun deliver(message: M) {
            accept(message, atFront = false)
        }

        /**
         *  Takes back [message], which was handed to a waiting receiver whose process was then terminated
         *  before it resumed to take it. The message is delivered again as [deliver] delivers it, to a
         *  reservation, to the next waiting receiver that accepts it, or to the mailbox, except that in the
         *  mailbox it goes ahead of the messages already waiting, since it was handed over before them.
         *  Observers see it delivered a second time. Once the run has ended, as when the replication's entities
         *  are terminated at its end, nothing can be resumed: the message goes back to the front of the mailbox,
         *  and no waiting receiver or arrival listener is offered it.
         */
        internal fun handBack(message: M) {
            accept(message, atFront = true)
        }

        private fun accept(message: M, atFront: Boolean) {
            // Once the replication's events have ended (a message sent from replicationEnded(), or handed back as
            // the entities are terminated), nothing can be resumed: the message waits in the mailbox, and no
            // reservation, waiting receiver or arrival listener is offered it.
            if (executive.isEnded) {
                if (atFront) pending.addFirst(message) else pending.addLast(message)
                notifyDelivered(message)
                return
            }
            // Reserved conversations capture matching messages first, in
            // isolation from every other consumer on this mailbox.
            val reservation = reservations.firstOrNull { it.predicate(message) }
            if (reservation != null) {
                reservation.buffer.addLast(message)
                notifyDelivered(message)
                notifyConsumed(message)  // captured out of the public flow
                return
            }
            // First, try to satisfy a waiting receiver directly. A message trigger's waiter whose wait is held,
            // claimed and not yet released, keeps its place and is passed over.
            val waiterIdx = waiters.indexOfFirst { it.predicate(message) && it.registration?.isHeld != true }
            if (waiterIdx >= 0) {
                val waiter = waiters.removeAt(waiterIdx)
                waiter.result = message
                val registration = waiter.registration
                if (registration != null) {
                    // A message trigger's waiter. Claiming its wait releases the wait's other
                    // registrations, so it comes before the observers: a message an observer
                    // sends from here is offered only to waiters that are still waiting.
                    val claimed = registration.claimWait(message, ResumeSource.MAILBOX, ProcessModel.RESUME_PRIORITY)
                    check(claimed) { "A message trigger's waiter was still in the mailbox of $owner after its wait had ended." }
                    notifyDelivered(message)
                    notifyConsumed(message)
                    return
                }
                notifyDelivered(message)
                notifyConsumed(message)   // direct handoff is delivery + immediate consumption
                checkNotNull(waiter.suspension).resume()
                return
            }
            // No matching waiter — queue the message.
            if (atFront) pending.addFirst(message) else pending.addLast(message)
            notifyDelivered(message)
            // Notify arrival listeners (statechart hooks etc.).
            if (arrivalListeners.isNotEmpty()) {
                val snapshot = arrivalListeners.toList()
                for (l in snapshot) l(message)
            }
        }

        private fun notifyDelivered(message: M) {
            if (observers.isEmpty()) return
            val sz = pending.size
            for (o in observers.toList()) o.onMessageDelivered(message, sz)
        }

        /** Tells the observers that [message] was consumed; `takeUnannounced`'s caller calls it once its taking is settled. */
        internal fun notifyConsumed(message: M) {
            if (observers.isEmpty()) return
            val sz = pending.size
            for (o in observers.toList()) o.onMessageConsumed(message, sz)
        }

        /**
         *  Register [listener] to be invoked whenever a new message
         *  is delivered to this mailbox (after queueing — i.e., not for
         *  messages that were immediately handed off to a waiter).
         *  Returns a deregister function. Used by the statechart
         *  runtime.
         */
        fun onArrival(listener: (M) -> Unit): () -> Unit {
            arrivalListeners.add(listener)
            return { arrivalListeners.remove(listener) }
        }

        /**
         *  Snapshot of the messages currently in this mailbox awaiting
         *  consumption, in arrival order. Does not remove anything.
         *  Used by the statechart runtime to re-scan when entering a
         *  new state.
         */
        fun snapshot(): List<M> = pending.toList()

        /**
         *  Remove [message] from the mailbox if present (identity
         *  comparison). Returns true if removed. Used by the
         *  statechart runtime after consuming a matching message.
         */
        internal fun consume(message: M): Boolean {
            val idx = pending.indexOfFirst { it === message }
            if (idx < 0) return false
            val removed = pending.removeAt(idx)
            notifyConsumed(removed)
            return true
        }

        /**
         *  True if a message matching [predicate] is waiting in the mailbox,
         *  not yet taken. Removes nothing.
         */
        internal fun hasMatch(predicate: (M) -> Boolean): Boolean = pending.any(predicate)

        /**
         *  A trigger for a message on this mailbox that matches [predicate], for use in a
         *  wait for the first of several things (`waitForFirst`). The trigger fires when a
         *  matching message is delivered while the wait is open, or at once if one is
         *  already waiting in the mailbox; its value is the message, which is taken from
         *  the mailbox. While the wait is open, its waiter takes its place among this
         *  mailbox's waiting receivers in the order it was registered, as a
         *  `receiveMessage` waiter does.
         *
         *  A trigger holds no state of any wait, so it can be kept and used in any number
         *  of waits.
         *
         *  @param predicate selects the messages the trigger accepts; by default, any message
         */
        fun trigger(predicate: (M) -> Boolean = { true }): WaitTrigger<M> = MessageTrigger(this, predicate)

        /**
         *  A trigger for a message of type T on this mailbox that also matches [predicate].
         *  See `trigger`; the trigger's value is the message, typed as T.
         *
         *  @param predicate selects, among the messages of type T, those the trigger accepts
         */
        inline fun <reified T : M> triggerOfType(noinline predicate: (T) -> Boolean = { true }): WaitTrigger<T> {
            @Suppress("UNCHECKED_CAST")
            return trigger { it is T && predicate(it) } as WaitTrigger<T>
        }

        /**
         *  Non-suspending take: scan [pending] for a message matching
         *  [predicate], remove and return it if found, else return
         *  null. Used by the suspending `receiveMessage` extension to
         *  short-circuit when a matching message is already queued.
         */
        internal fun tryTake(predicate: (M) -> Boolean): M? {
            val taken = takeUnannounced(predicate) ?: return null
            notifyConsumed(taken)
            return taken
        }

        /**
         *  Removes and returns the first pending message matching [predicate], or null, without telling the
         *  observers: the caller tells them (`notifyConsumed`) once the taking is settled, so that an observer
         *  acting on the notice sees the receiver's wait already ended.
         */
        internal fun takeUnannounced(predicate: (M) -> Boolean): M? {
            val idx = pending.indexOfFirst(predicate)
            if (idx < 0) return null
            return pending.removeAt(idx)
        }
        /**
         *  Register a [MailboxObserver] to receive notifications on
         *  every delivery and consumption.
         *
         *  Used by [AgentPerformance] and other stats collectors, and by
         *  cross-view integration code (e.g. a station adapter that owns
         *  a mailbox and completes a service when a reply arrives).
         *  Observers are normally attached at setup time; attaching at
         *  runtime is allowed but only sees traffic delivered after the
         *  attach. Mirrors the public [Statechart.attachObserver].
         */
        fun attachObserver(observer: MailboxObserver<M>) {
            observers.add(observer)
        }

        /** Remove a previously-attached [MailboxObserver]. No-op if not attached. */
        fun detachObserver(observer: MailboxObserver<M>) {
            observers.remove(observer)
        }

        /** Number of currently-registered [MailboxObserver]s (for diagnostics). */
        val observerCount: Int
            get() = observers.size

        /**
         *  Register [predicate] as a waiter. The caller is responsible
         *  for suspending its entity via the returned suspension and
         *  reading the result after resumption.
         */
        internal fun registerWaiter(
            predicate: (M) -> Boolean,
            suspension: ProcessModel.Entity.Suspension,
        ): Waiter {
            val waiter = Waiter(predicate, suspension)
            addWaiter(waiter)
            return waiter
        }

        /**
         *  Register a message trigger's waiter, which claims the trigger's wait through
         *  [registration] when a matching message arrives. It joins the same ordered list
         *  as a `receiveMessage` waiter.
         */
        internal fun registerWaiter(
            predicate: (M) -> Boolean,
            registration: Registration,
        ): Waiter {
            val waiter = Waiter(predicate, null, registration)
            addWaiter(waiter)
            return waiter
        }

        /**
         *  Adds [waiter] at the end of the receivers, who are served in the order they began to wait. With the
         *  invariant checks on, a waiter whose wait began before that of the last one waiting breaks that order.
         */
        private fun addWaiter(waiter: Waiter) {
            val last = waiters.lastOrNull()
            if (ksl.modeling.entity.ResourceInvariants.enabled && last != null && waiter.waitBegan < last.waitBegan) {
                throw IllegalStateException(
                    "Invariant broken at time $time on the mailbox of $owner: a receiver whose wait began at " +
                            "${waiter.waitBegan} joins behind one that began at ${last.waitBegan}"
                )
            }
            waiters.add(waiter)
        }

        /**
         *  Remove a waiter that no longer needs to wait (cancellation
         *  or completion path).
         */
        internal fun removeWaiter(waiter: Waiter) {
            waiters.remove(waiter)
        }

        /**
         *  Clear all per-replication state: undelivered messages,
         *  suspended waiters, and statechart arrival listeners. Called
         *  before each replication for permanent agents so a
         *  mailbox does not carry replication *n*'s traffic (or a waiter
         *  whose entity was terminated at end of replication) into
         *  replication *n+1*. Setup-time [observers] (stats collectors)
         *  are preserved; arrival listeners are registered again when the
         *  statechart starts, at time zero.
         */
        internal fun reset() {
            pending.clear()
            waiters.clear()
            reservations.clear()
            arrivalListeners.clear()
        }
    }

    // ── Statechart (POJO inner class) ────────────────────────────────────────

    /**
     *  A hierarchical statechart attached to an [AgentLike] owner.
     *  Behavior consists of named states which may nest: a state
     *  declared inside another is a substate of it. Once started the
     *  chart occupies a *chain* of states — one leaf plus each of its
     *  ancestors — not a single state. [activeStateNames] exposes that
     *  chain, and it degenerates to one element for a chart with no
     *  nesting.
     *
     *  Transitions resolve through the least common ancestor of the
     *  source and target chains: states are exited from the leaf upward
     *  to (but not including) the LCA, then entered from below the LCA
     *  downward to the new leaf. So a transition between two substates
     *  of the same parent leaves that parent — and any pending triggers
     *  it owns — untouched. Where a substate and an ancestor both have
     *  a trigger enabled by the same event, the innermost wins and the
     *  ancestor's action does not run.
     *
     *  ## Calling `transitionTo` from an exit action
     *
     *  `transitionTo` records a target and schedules a zero-delay event
     *  rather than transitioning on the spot, so where it is called from
     *  matters:
     *
     *   - From a **trigger** (timeout, condition, signal, message) or an
     *     **entry** action, the request is folded into the transition
     *     being processed. A second call in the same action body is
     *     ignored — the *first* target wins.
     *   - From an **exit** action, the transition in flight is already
     *     past the point of redirection, so the request becomes a
     *     *second* transition performed once the first completes. The
     *     in-flight target is therefore entered on the way through, and
     *     **its entry actions run**, before the chart moves on to the
     *     state the exit action asked for.
     *
     *  The second case is deterministic but easy to be surprised by, so
     *  it is reported: a WARN is emitted to the `AgentModel.logger`
     *  category (`ksl.modeling.agent.AgentModel`) naming the agent, the
     *  statechart, the exiting state, the requested target and the
     *  in-flight target. Enable that category at WARN or lower to see
     *  it. To move directly to a state, trigger the transition from the
     *  source state rather than from its exit action.
     *
     *  Implemented as an `inner class` of [AgentModel] rather than a
     *  separate `ModelElement`: the inner-class outer-instance
     *  reference (`this@AgentModel`) gives this class direct access to
     *  the outer's `protected schedule(...)` and `executive`. No
     *  `ModelElement` registration is needed, so a `Statechart` can be
     *  constructed at any time — including during a replication, as
     *  part of a transient [Agent]'s construction.
     *
     *  Lifecycle:
     *   - [start] enters the initial state and installs triggers, in the
     *     call. [scheduleStart] schedules an event that does so.
     *   - [stop] tears down pending timeout/condition/transition
     *     events and the arrival listener, in the call.
     *     [cancelScheduledStart] cancels a scheduled start.
     *   - The selected statechart of a setup-time agent is started in each
     *     replication by an event at time zero, ahead of the other events,
     *     once every element is initialized, so entry actions may act on
     *     other elements. It is stopped when the replication ends. The
     *     owner's `autoStartStatechart` turns the automatic start off.
     *   - For transient `Agent`s created during a replication,
     *     `statechart { }` starts the chart in the call; for ones created
     *     in an `initialize()`, an event at time zero does, like the others.
     *
     *  Hierarchical states, history, and `onSignal` are not
     *  supported.
     */
    inner class Statechart internal constructor(
        val owner: AgentLike,
        private val initialStateName: String,
        private val states: Map<String, StatechartState>,
        val statechartName: String,
        private val completionHandler: ((finalStateName: String) -> Unit)? = null,
    ) {

        init {
            require(states.containsKey(initialStateName)) {
                "Initial state '$initialStateName' is not declared in this statechart."
            }
        }

        private var currentLeaf: StatechartState? = null
        private var cachedActiveChain: List<StatechartState> = emptyList()

        /**
         *  Non-null only while [performTransition] is running exit actions, holding
         *  the target of the transition in flight. Lets a `transitionTo` issued from
         *  an exit action be recognised and logged.
         */
        private var exitingTowardTarget: String? = null

        // Per-state pending triggers — hierarchical states have
        // multiple active levels concurrently, each with its own
        // timeout, condition, and signal subscriptions.
        private val pendingTimeoutByState: MutableMap<String, KSLEvent<Nothing>> = mutableMapOf()
        private val pendingConditionByState: MutableMap<String, ConditionalAction> = mutableMapOf()
        private val signalDeregistersByState: MutableMap<String, List<() -> Unit>> = mutableMapOf()

        private var pendingTransitionTarget: String? = null
        private var pendingTransitionEvent: KSLEvent<Nothing>? = null
        private var arrivalDeregister: (() -> Unit)? = null
        private var started: Boolean = false

        /** Tells one start from the next, so that an action can see that its statechart was stopped, or started again. */
        private var startCount: Long = 0

        /** The event of the last [scheduleStart], and the replication it was scheduled in. */
        private var startEvent: KSLEvent<Nothing>? = null
        private var startEventReplication: Long = 0

        /** The replication in which it was last stopped or its owner disposed, so its automatic start is not to follow. */
        private var stoppedInReplication: Long = 0

        private val observers: MutableList<StatechartObserver> = mutableListOf()

        /**
         *  All state names declared in this statechart (including
         *  nested substates), in undefined order. Used by
         *  [AgentPerformance] to pre-allocate per-state statistics
         *  responses.
         */
        val stateNames: Set<String>
            get() = states.keys

        /**
         *  Register an observer to receive state-entry, state-exit,
         *  and transition events. Events fire for *every* level of
         *  the active chain (composite + leaf), in entry / exit order.
         */
        fun attachObserver(observer: StatechartObserver) {
            observers.add(observer)
        }

        /** Remove a previously-attached observer. No-op if not attached. */
        fun detachObserver(observer: StatechartObserver) {
            observers.remove(observer)
        }

        /** Number of currently-attached observers (for diagnostics). */
        val observerCount: Int
            get() = observers.size

        /**
         *  Name of the currently active leaf state, or the last leaf
         *  held before the statechart was stopped at end-of-replication.
         *  `null` until the statechart starts in a replication, for one
         *  that its owner has selected.
         */
        val currentStateName: String?
            get() = currentLeaf?.name

        /**
         *  All currently-active state names, root composite first,
         *  leaf last. For a flat statechart this is always a
         *  single-element list. Useful for diagnostics and for
         *  checking whether a particular composite is active.
         */
        val activeStateNames: List<String>
            get() = cachedActiveChain.map { it.name }

        val isRunning: Boolean
            get() = started

        /**
         *  True while this statechart is started (between [start] and
         *  [stop]). The guard used by `useStatechart` to forbid
         *  replacing a chart that is currently governing an agent.
         */
        val isStarted: Boolean
            get() = started

        /** True while an event of [scheduleStart] is pending. Check it before calling [scheduleStart]. */
        val isStartScheduled: Boolean
            get() {
                val event = startEvent ?: return false
                // the events left at the end of a replication are dropped without being told so
                return event.isScheduled && !event.cancel && !executive.isEnded &&
                    startEventReplication == model.replicationSetupCount
            }

        /**
         *  Schedule an event that starts the statechart: nothing is entered until the event occurs. If the
         *  statechart is started by then, or is not the one its owner has selected, the event does nothing.
         *
         *  An owner schedules the start of its selected statechart at time zero of each replication itself. To choose
         *  another time or priority, set the owner's `autoStartStatechart` to false and call this from an
         *  `initialize()`. During the replication it starts again a statechart that was stopped.
         *
         *  @param timeUntilStart the time from now until the statechart starts. The default is 0.0, an event at the
         *  current time.
         *  @param priority the priority of the event. The default is ahead of the other events of that time.
         *  @return the scheduled event. As with any event, it is not scheduled if its time is after the end of the
         *  replication.
         *  @throws IllegalStateException if a start is already scheduled ([isStartScheduled] is the check)
         */
        fun scheduleStart(
            timeUntilStart: Double = 0.0, priority: Int = STATECHART_START_PRIORITY
        ): KSLEvent<Nothing> {
            check(!isStartScheduled) {
                "A start of statechart '$statechartName' is already scheduled for time ${startEvent?.time}. Call " +
                    "cancelScheduledStart() before scheduling another. Statechart.isStartScheduled is the check."
            }
            val event = this@AgentModel.schedule(
                ModelElement.EventActionIfc<Nothing> { _ ->
                    if (!started && owner.statechart === this) enterInitialState()
                },
                timeUntilStart, null, priority, "$statechartName:start",
            )
            startEvent = event
            startEventReplication = model.replicationSetupCount
            return event
        }

        /**
         *  Cancel the start scheduled by [scheduleStart], if one is pending. It does not affect the automatic start at
         *  time zero, which the owner's `autoStartStatechart` turns off.
         */
        fun cancelScheduledStart() {
            if (isStartScheduled) startEvent?.cancel = true
            startEvent = null
        }

        /**
         *  Enter the initial state and install triggers now, before this function returns. Idempotent:
         *  a second call before [stop] is a no-op. If the declared
         *  initial state is composite, descends through `initial`
         *  substates to reach the leaf. Registers with the enclosing
         *  [AgentModel] so it is cleaned up deterministically at
         *  end-of-replication even if the owning agent is never
         *  explicitly stopped.
         *
         *  Use [scheduleStart] to start it by an event, as from an `initialize()`.
         *
         *  @throws IllegalStateException unless the replication has started (`Model.hasReplicationStarted` is the check),
         *  and once its events have ended
         */
        fun start() {
            model.requireReplicationStarted("start of statechart '$statechartName'")
            check(!executive.isEnded) {
                "Statechart '$statechartName' cannot be started: the replication's events have ended."
            }
            if (!started) enterInitialState()
        }

        /**
         *  Puts the statechart in no state before a replication, so each one begins alike however the previous one
         *  ended.
         */
        internal fun prepareForReplication() {
            // the executive has dropped the conditions of a statechart that a failed run left started
            pendingConditionByState.clear()
            tearDown()
            currentLeaf = null
            cachedActiveChain = emptyList()
        }

        /** Makes a statechart that a failed run left started like one that the end of a replication stopped. */
        internal fun forgetFailedRun() {
            if (started && !model.hasReplicationStarted) prepareForReplication()
        }

        /** Readies a statechart selected before the replication's first event, also one that was disposed before. */
        internal fun selectedBeforeFirstEvent() {
            prepareForReplication()
            stoppedInReplication = 0
        }

        /** Whether it was stopped, or its owner disposed, in this replication, so its automatic start is not to follow. */
        internal val isKeptFromStarting: Boolean
            get() = stoppedInReplication == model.replicationSetupCount

        /** The owner's automatic start, unless it was disposed, or stopped by an earlier automatic start's actions. */
        internal fun startAutomatically() {
            if (!started && !isKeptFromStarting) enterInitialState()
        }

        /** What the disposal of the owner does: neither running nor to be started, until it is asked for again. */
        internal fun retire() {
            forgetFailedRun()
            tearDown()
            cancelScheduledStart()
            stoppedInReplication = model.replicationSetupCount
        }

        /** True while the elements are being made ready for a replication, before its first event. */
        private val isBeforeFirstEvent: Boolean
            get() = model.isRunning && !model.hasReplicationStarted && !executive.isEnded

        private fun enterInitialState() {
            started = true
            startCount++
            pendingTimeoutByState.clear()
            pendingConditionByState.clear()
            signalDeregistersByState.clear()
            pendingTransitionTarget = null
            pendingTransitionEvent = null
            arrivalDeregister = owner.mailbox.onArrival { msg -> onMessageArrival(msg) }
            this@AgentModel.registerActiveStatechart(this)

            val initialLeaf = resolveLeaf(states.getValue(initialStateName))
            val newChain = chainTo(initialLeaf)
            enterChain(fromIndex = 0, newChain = newChain)
        }

        /**
         *  Stop the statechart now: tear down all pending triggers across every active level
         *  and deregister from the [AgentModel] active-statechart
         *  registry. Leaves [currentStateName] reporting the last leaf
         *  for post-simulation inspection. Idempotent. Safe to call
         *  while the model is running (graceful stop) or between runs.
         *  A start scheduled by [scheduleStart] remains scheduled; [cancelScheduledStart] cancels it.
         *
         *  Before a replication's first event no statechart has started, so there is nothing to stop. To keep an owner's
         *  statechart from starting, select none with `useStatechart(null)`, or set `autoStartStatechart` to false
         *  between runs.
         *
         *  @throws IllegalStateException while a replication is being set up, before its first event
         *  (`Model.hasReplicationStarted` is the check)
         */
        fun stop() {
            forgetFailedRun()
            check(started || !isBeforeFirstEvent) {
                "Statechart '$statechartName' cannot be stopped before the replication's first event: it has not " +
                    "started. To keep it from starting, select no statechart with useStatechart(null), or set " +
                    "autoStartStatechart to false between runs. Model.hasReplicationStarted is the check."
            }
            tearDown()
            stoppedInReplication = model.replicationSetupCount
        }

        private fun tearDown() {
            if (!started) return
            cancelPendingTransition()
            for (state in cachedActiveChain.reversed()) {
                cancelStateTriggers(state)
            }
            arrivalDeregister?.invoke()
            arrivalDeregister = null
            started = false
            this@AgentModel.deregisterActiveStatechart(this)
        }

        // ── Hierarchy helpers ────────────────────────────────────────────────

        /** Descend through `initialSubstate` chain to find the leaf. */
        private fun resolveLeaf(state: StatechartState): StatechartState {
            var s = state
            while (s.isComposite) {
                s = states.getValue(s.initialSubstate!!)
            }
            return s
        }

        /** Build root-to-leaf chain by walking parent pointers. */
        private fun chainTo(leaf: StatechartState): List<StatechartState> {
            val out = ArrayDeque<StatechartState>()
            var s: StatechartState? = leaf
            while (s != null) {
                out.addFirst(s)
                s = s.parent
            }
            return out.toList()
        }

        /**
         *  Find the deepest state common to both chains. Null when
         *  the chains share no ancestor — happens when transitioning
         *  between top-level state trees.
         */
        private fun findLCA(
            oldChain: List<StatechartState>,
            newChain: List<StatechartState>,
        ): StatechartState? {
            var lca: StatechartState? = null
            val limit = minOf(oldChain.size, newChain.size)
            for (i in 0 until limit) {
                if (oldChain[i] === newChain[i]) lca = oldChain[i] else break
            }
            return lca
        }

        // ── Entry / exit of state chains ────────────────────────────────────

        /**
         *  Enter the states in [newChain] starting at [fromIndex].
         *  Runs entry actions and installs triggers for each state
         *  top-down. After the leaf is entered, the mailbox is
         *  re-scanned against the new chain's message handlers in
         *  case any buffered messages now match.
         */
        private fun enterChain(fromIndex: Int, newChain: List<StatechartState>) {
            val start = startCount
            for (i in fromIndex until newChain.size) {
                val state = newChain[i]
                currentLeaf = state
                cachedActiveChain = newChain.subList(0, i + 1)
                runEntryActions(state)
                notifyStateEntered(state.name)
                // an entry action may have stopped the statechart, and even started it again
                if (!started || startCount != start) return
                if (pendingTransitionTarget != null) return
                installStateTriggers(state)
            }
            cachedActiveChain = newChain
            rescanMailboxForChain()
        }

        private fun installStateTriggers(state: StatechartState) {
            installTimeout(state)
            installCondition(state)
            installSignalHandlers(state)
        }

        private fun cancelStateTriggers(state: StatechartState) {
            pendingTimeoutByState[state.name]?.let { if (it.isScheduled) it.cancel = true }
            pendingTimeoutByState.remove(state.name)
            pendingConditionByState[state.name]?.let { this@AgentModel.executive.unregister(it) }
            pendingConditionByState.remove(state.name)
            signalDeregistersByState[state.name]?.forEach { it() }
            signalDeregistersByState.remove(state.name)
        }

        // ── Action context and notifications ────────────────────────────────

        private fun runEntryActions(state: StatechartState) {
            val ctx = newContext(state)
            for (action in state.entryActions) action(ctx)
        }

        private fun runExitActions(state: StatechartState) {
            val ctx = newContext(state)
            for (action in state.exitActions) action(ctx)
            notifyStateExited(state.name)
        }

        private fun notifyStateEntered(stateName: String) {
            if (observers.isEmpty()) return
            val t = this@AgentModel.time
            for (o in observers.toList()) o.onStateEntered(stateName, t)
        }

        private fun notifyStateExited(stateName: String) {
            if (observers.isEmpty()) return
            val t = this@AgentModel.time
            for (o in observers.toList()) o.onStateExited(stateName, t)
        }

        private fun notifyTransition(fromState: String, toState: String) {
            if (observers.isEmpty()) return
            val t = this@AgentModel.time
            for (o in observers.toList()) o.onTransition(fromState, toState, t)
        }

        // ── Per-state trigger installation ──────────────────────────────────

        private fun installTimeout(state: StatechartState) {
            val h = state.timeoutHandler ?: return
            val action = ModelElement.EventActionIfc<Nothing> { _ ->
                pendingTimeoutByState.remove(state.name)
                // Guard: state must still be in the active chain.
                if (state in cachedActiveChain && pendingTransitionTarget == null) {
                    val ctx = newContext(state)
                    h.action(ctx)
                }
            }
            val ev = this@AgentModel.schedule(
                action, h.duration, null, KSLEvent.DEFAULT_PRIORITY,
                "$statechartName:timeout:${state.name}",
            )
            pendingTimeoutByState[state.name] = ev
        }

        private fun installCondition(state: StatechartState) {
            val h = state.conditionHandler ?: return
            val ca = object : ConditionalAction() {
                private var fired = false
                override fun testCondition(): Boolean = !fired && h.test()
                override fun action() {
                    fired = true
                    if (state in cachedActiveChain && pendingTransitionTarget == null) {
                        val ctx = newContext(state)
                        h.action(ctx)
                    }
                }
            }
            this@AgentModel.executive.register(ca)
            pendingConditionByState[state.name] = ca
            // Bootstrap: the executive only sweeps ConditionalActions at a
            // time-advance boundary *after* an event executes. Without this,
            // a condition that is the only active trigger (e.g. on the
            // initial state, in a model that otherwise schedules nothing)
            // would never be evaluated. A zero-delay event guarantees a
            // prompt first sweep; the action itself is a no-op.
            this@AgentModel.schedule(
                ModelElement.EventActionIfc<Nothing> { _ -> },
                0.0, null, KSLEvent.DEFAULT_PRIORITY,
                "$statechartName:cond-bootstrap:${state.name}",
            )
        }

        private fun installSignalHandlers(state: StatechartState) {
            if (state.signalHandlers.isEmpty()) return
            val deregs = mutableListOf<() -> Unit>()
            for (sh in state.signalHandlers) {
                val dereg = sh.signal.subscribe {
                    // Once the replication's events have ended (a signal fired from replicationEnded()), nothing can
                    // happen: a transition would schedule an event on an ended executive. The chart is stopped next.
                    if (executive.isEnded) return@subscribe
                    // Guard 1: chain integrity.
                    if (state !in cachedActiveChain) return@subscribe
                    if (pendingTransitionTarget != null) return@subscribe
                    // Guard 2: most-specific (deepest active state) wins.
                    // Walk leaf-to-root; if there's a deeper active state
                    // listening to this same signal, defer to that one.
                    val mostSpecific = cachedActiveChain.asReversed().firstOrNull { s ->
                        s.signalHandlers.any { it.signal === sh.signal }
                    }
                    if (mostSpecific !== state) return@subscribe
                    val ctx = newContext(state)
                    sh.action(ctx)
                }
                deregs.add(dereg)
            }
            signalDeregistersByState[state.name] = deregs
        }

        private fun cancelPendingTransition() {
            pendingTransitionEvent?.let { ev ->
                if (ev.isScheduled) ev.cancel = true
            }
            pendingTransitionEvent = null
            pendingTransitionTarget = null
        }

        // ── Message handling (chain walk, most-specific wins) ───────────────

        private fun onMessageArrival(msg: AgentMessage) {
            if (pendingTransitionTarget != null) return
            for (state in cachedActiveChain.asReversed()) {
                val handler = state.messageHandlers.firstOrNull { it.matches(msg) } ?: continue
                @Suppress("UNCHECKED_CAST")
                (owner.mailbox as AgentMailbox<AgentMessage>).consume(msg)
                val ctx = newContext(state)
                handler.fire(ctx, msg)
                return
            }
        }

        /** Re-scan buffered mailbox messages against the current chain. */
        private fun rescanMailboxForChain() {
            if (cachedActiveChain.none { it.messageHandlers.isNotEmpty() }) return
            val start = startCount
            for (msg in owner.mailbox.snapshot()) {
                var consumed = false
                for (state in cachedActiveChain.asReversed()) {
                    val handler = state.messageHandlers.firstOrNull { it.matches(msg) } ?: continue
                    @Suppress("UNCHECKED_CAST")
                    (owner.mailbox as AgentMailbox<AgentMessage>).consume(msg)
                    val ctx = newContext(state)
                    handler.fire(ctx, msg)
                    consumed = true
                    break
                }
                if (consumed && (pendingTransitionTarget != null || !started || startCount != start)) return
            }
        }

        // ── Transitions ─────────────────────────────────────────────────────

        private fun newContext(state: StatechartState): StateAction {
            return object : StateAction() {
                override val agent: AgentLike = owner
                override val currentStateName: String = state.name
                override fun transitionTo(stateName: String) {
                    // a statechart that the action stopped makes no more transitions
                    if (!started || pendingTransitionTarget != null) return
                    require(states.containsKey(stateName)) {
                        "Unknown state '$stateName' in statechart for ${owner.name}."
                    }
                    // A transition requested while exit actions are running becomes a
                    // *second* transition, performed after the one in flight finishes —
                    // so the in-flight target is entered on the way through. That is
                    // deliberate (see the Statechart KDoc) but easy to be surprised by,
                    // so make it findable rather than silent.
                    exitingTowardTarget?.let { inFlight ->
                        AgentModel.logger.warn {
                            "statechart '$statechartName' for agent '${owner.name}' at time " +
                                "${owner.currentTime}: transitionTo('$stateName') was called from " +
                                "the exit action of state '${state.name}' while a transition to " +
                                "'$inFlight' was in flight. The in-flight transition completes " +
                                "first, so '$inFlight' is entered (its entry actions run) before " +
                                "'$stateName'. To go straight to '$stateName', trigger the " +
                                "transition from the source state instead of from its exit action."
                        }
                    }
                    pendingTransitionTarget = stateName
                    val action = ModelElement.EventActionIfc<Nothing> { _ -> performTransition() }
                    pendingTransitionEvent = this@AgentModel.schedule(
                        action, 0.0, null, KSLEvent.DEFAULT_PRIORITY,
                        "$statechartName:transition:${state.name}->$stateName",
                    )
                }
            }
        }

        private fun performTransition() {
            val target = pendingTransitionTarget ?: return
            pendingTransitionEvent = null
            pendingTransitionTarget = null

            val targetLeaf = resolveLeaf(states.getValue(target))
            val newChain = chainTo(targetLeaf)
            val oldChain = cachedActiveChain
            val lca = findLCA(oldChain, newChain)
            val fromLeafName = currentLeaf?.name

            // Exit from leaf up to (not including) LCA, bottom-up. The target is held
            // for the duration so that a transitionTo issued from an exit action can be
            // detected and reported; try/finally so a throwing exit action cannot leave
            // the flag set and mis-report the next transition.
            val start = startCount
            exitingTowardTarget = target
            try {
                for (state in oldChain.asReversed()) {
                    if (state === lca) break
                    cancelStateTriggers(state)
                    runExitActions(state)
                    // an exit action may have stopped the statechart, and even started it again: then the transition ends
                    if (!started || startCount != start) return
                }
            } finally {
                exitingTowardTarget = null
            }

            // Trim the cached chain down to the LCA.
            val lcaIdx = if (lca == null) -1 else oldChain.indexOf(lca)
            cachedActiveChain = if (lcaIdx >= 0) oldChain.subList(0, lcaIdx + 1) else emptyList()
            currentLeaf = if (lcaIdx >= 0) oldChain[lcaIdx] else null

            // Enter from below LCA down to new leaf, top-down.
            val startIdx = if (lca == null) 0 else newChain.indexOf(lca) + 1
            enterChain(fromIndex = startIdx, newChain = newChain)
            // an entry action may have started the statechart again, or stopped it before it reached the target
            if (startCount != start || (!started && currentLeaf !== targetLeaf)) return

            // Fire the transition event.
            if (fromLeafName != null) notifyTransition(fromLeafName, target)

            // If the new leaf is a final state, the statechart's life
            // is over: stop it (tears down triggers, deregisters), then
            // fire the completion handler. The handler runs with the
            // chart already stopped, so it may select and start a
            // replacement via the owner's useStatechart(...).
            //
            // Exception: if the final state's entry action itself requested
            // a transition (pendingTransitionTarget is set), honor that
            // instead of finalizing — otherwise the requested transition
            // would be silently discarded. (Transitioning out of a final
            // state is unusual, but we don't drop the user's explicit
            // request; the scheduled performTransition will run next.)
            if (targetLeaf.isFinal && pendingTransitionTarget == null) {
                val finalName = targetLeaf.name
                stop()
                completionHandler?.invoke(finalName)
                // an agent whose disposal waited for its chart is disposed now, unless the
                // completion handler started another chart, or scheduled a start
                val agent = owner as? Agent
                if (agent != null && !agent.defersAutoDispose) agent.completeDeferredDisposal()
            }
        }
    }

    /**
     *  Starts the selected statechart of an [agent] in each replication. The start is one event at time zero, which
     *  starts whichever statechart is selected when it occurs, so it does not matter whether another element selects
     *  one before or after the agent is initialized.
     */
    internal inner class StatechartStarter(private val agent: AgentLike) {

        /** An agent made in a replication has no initialize() to schedule its start. */
        private val isTransient = model.isRunning

        private var event: KSLEvent<Nothing>? = null
        private var eventReplication: Long = 0

        var isAutomatic: Boolean = true
            set(value) {
                check(isTransient || model.isNotRunning) {
                    "autoStartStatechart of ${agent.name} cannot be changed while the model is running: it holds for " +
                        "every replication of a run. Model.isRunning is the check."
                }
                field = value
            }

        /** Schedules the start at time zero, once in a replication. */
        fun scheduleAutomaticStart() {
            if (!isAutomatic) return
            if (event != null && eventReplication == model.replicationSetupCount) return
            eventReplication = model.replicationSetupCount
            event = this@AgentModel.schedule(
                ModelElement.EventActionIfc<Nothing> { _ -> if (isAutomatic) agent.statechart?.startAutomatically() },
                0.0, null, STATECHART_START_PRIORITY, "${agent.name}:startStatechart",
            )
        }

        /** True until the start at time zero, when it will start the selected statechart. */
        val isStartPending: Boolean
            get() {
                val pending = event?.isScheduled == true && eventReplication == model.replicationSetupCount
                return pending && isAutomatic && !executive.isEnded && agent.statechart?.isKeptFromStarting == false
            }

        /** Called when a statechart is selected: during a replication's events, it starts now. */
        fun selected(chart: Statechart?) {
            if (chart == null || executive.isEnded) return
            if (model.hasReplicationStarted) {
                if (isAutomatic) chart.start()
            } else if (model.isRunning) {
                chart.selectedBeforeFirstEvent()
                if (isTransient) scheduleAutomaticStart()
            }
        }
    }

    /**
     *  Factory used by [StatechartBuilder.build]; surface only because
     *  the builder is a top-level class and needs to construct an inner
     *  `Statechart` of this `AgentModel`.
     */
    internal fun newStatechart(
        owner: AgentLike,
        initialStateName: String,
        states: Map<String, StatechartState>,
        statechartName: String,
        completionHandler: ((finalStateName: String) -> Unit)? = null,
    ): Statechart = Statechart(owner, initialStateName, states, statechartName, completionHandler)

    // ── Active-statechart registry ──────────────────────────────────────────

    /**
     *  Every statechart that is currently started registers here, so
     *  that any still-active chart can be stopped deterministically at
     *  end-of-replication — even one owned by a transient [Agent] that
     *  the modeler never explicitly stopped. Without this, a chart
     *  that subscribed to an [AgentSignal] would be held alive by the
     *  signal's subscriber list and keep firing into a finished agent.
     */
    private val activeStatecharts: MutableSet<Statechart> = mutableSetOf()

    internal fun registerActiveStatechart(sc: Statechart) {
        activeStatecharts.add(sc)
    }

    internal fun deregisterActiveStatechart(sc: Statechart) {
        activeStatecharts.remove(sc)
    }

    // Per-model conversation-id counter, reset each replication so
    // Contract-Net ids are reproducible run-to-run and isolated from
    // other models in the same JVM (the simulation is single-threaded).
    private var conversationCounter: Long = 0

    internal fun nextConversationId(prefix: String = "cnp"): String =
        "$prefix-${++conversationCounter}"

    // ── Lifecycle: drive statechart start/stop ──────────────────────────────

    override fun beforeReplication() {
        super.beforeReplication()
        // before any element is initialized, so what another element does to an agent in its initialize() is kept
        conversationCounter = 0
        // none is left started, unless the previous run failed before its last replication was over
        for (sc in activeStatecharts.toList()) sc.prepareForReplication()
        for (a in _agents) {
            if (a is Agent) {
                a.mailbox.reset()
                a.forgetDeferredDisposal()
                a.statechart?.prepareForReplication()
            }
        }
    }

    override fun initialize() {
        super.initialize()
        for (a in _agents) {
            if (a is Agent) a.starter.scheduleAutomaticStart()
        }
    }

    override fun afterReplication() {
        super.afterReplication()
        // Stop every still-active statechart, regardless of whether its
        // owner is a registered agent or a transient one. Copy first —
        // stop() deregisters and would mutate the set during iteration.
        for (sc in activeStatecharts.toList()) {
            sc.stop()
        }
        activeStatecharts.clear()
    }

    /**
     *  When an entity is disposed (e.g., a transient [Agent] whose
     *  process completed and is being reclaimed), stop its statechart
     *  so its subscriptions are torn down promptly rather than waiting
     *  for the end-of-replication sweep.
     */
    override fun dispose(entity: Entity) {
        super.dispose(entity)
        if (entity is Agent) entity.statechart?.retire()
    }

    // ── Transient agent ──────────────────────────────────────────────────────

    /**
     *  Emits an animation state-change for [agentName], reusing [AnimationEvent.AgentStateEntered]
     *  (which the renderer already consumes for state-based coloring). Lets a plain-field agent — one
     *  without a statechart — drive `agentStateColor` styling. Guarded, so it costs nothing when no
     *  animation sink is installed.
     */
    internal fun emitAgentAnimationState(agentName: String, stateName: String) {
        val sink = model.animationSink
        if (sink.isActive) sink.emit(AnimationEvent.AgentStateEntered(time, agentName, stateName))
    }

    /** Whether the planned-path overlay is being captured this run; set by the animation coordinator. */
    private var capturePlannedPaths = false
    internal fun setCapturePlannedPaths(on: Boolean) { capturePlannedPaths = on }

    /**
     * Report a route the model just planned for [agentName] as the world-coordinate polyline [worldPoints]
     * for the planned-path overlay. A no-op unless the planned-path overlay is being captured, so models can call it
     * unconditionally with zero cost when the overlay is off. Needs ≥ 2 points to draw.
     */
    fun reportPlannedPath(agentName: String, worldPoints: List<Point2D>) {
        if (!capturePlannedPaths || worldPoints.size < 2) return
        val sink = model.animationSink
        if (sink.isActive) sink.emit(AnimationEvent.PlannedPath(time, agentName, worldPoints.map { ksl.animation.PathPoint(it.x, it.y) }))
    }

    /**
     * Report a route the model just planned for [agentName] through 3D space, as the world-coordinate polyline
     * [worldPoints] with each point's height; otherwise as `reportPlannedPath`. Its name differs from the 2D
     * form's because the two would have the same JVM signature.
     */
    fun reportPlannedPath3D(agentName: String, worldPoints: List<Point3D>) {
        if (!capturePlannedPaths || worldPoints.size < 2) return
        val sink = model.animationSink
        if (sink.isActive) sink.emit(AnimationEvent.PlannedPath(time, agentName, worldPoints.map { ksl.animation.PathPoint(it.x, it.y, it.z) }))
    }

    /** Whether the marker-pulse overlay is being captured this run; set by the animation coordinator. */
    private var captureMarkerPulses = false
    internal fun setCaptureMarkerPulses(on: Boolean) { captureMarkerPulses = on }

    /**
     * Report a transient highlight ("pulse") at world location ([x],[y]) — e.g. when a delivery completes at a
     * drop-off point. The renderer draws an expanding, fading ring over the window
     * `[now, now + holdTime]` (model time). A no-op unless the marker-pulse overlay is being captured, so models
     * can call it unconditionally with zero cost when the overlay is off. [label]/[colorHex] are optional styling.
     */
    fun reportMarkerPulse(x: Double, y: Double, holdTime: Double = 1.0, label: String? = null, colorHex: String? = null) {
        if (!captureMarkerPulses) return
        val sink = model.animationSink
        if (sink.isActive) sink.emit(AnimationEvent.MarkerPulsed(time, x, y, holdTime = holdTime, label = label, colorHex = colorHex))
    }

    /**
     * Report a transient highlight at the 3D [point], keeping its height; otherwise as the x-y form of
     * `reportMarkerPulse`. A no-op unless the marker-pulse overlay is being captured.
     */
    fun reportMarkerPulse(point: Point3D, holdTime: Double = 1.0, label: String? = null, colorHex: String? = null) {
        if (!captureMarkerPulses) return
        val sink = model.animationSink
        if (sink.isActive) sink.emit(AnimationEvent.MarkerPulsed(time, point.x, point.y, point.z, holdTime, label, colorHex))
    }

    /**
     *  An autonomous, reactive actor. An `Agent` is a
     *  [ProcessModel.Entity] (and therefore a `QObject`, not a
     *  `ModelElement`), so instances can be constructed at any time —
     *  including during a running replication. Each agent gets a
     *  POJO [mailbox] for receiving messages and may optionally have a
     *  [statechart].
     *
     *  Two construction patterns:
     *
     *  **Setup-time** (before `simulate()`): the agent is added to
     *  the [agents] registry. Its statechart, if any, is started by
     *  an event at time zero of each replication and stopped
     *  by [AgentModel.afterReplication]. Use for the structural cast.
     *
     *  **Runtime** (during a replication): the agent is *not* added
     *  to the registry — it's an ephemeral actor that owns its own
     *  lifetime. Its statechart, if any, is auto-started by
     *  `statechart { }`, or at time zero if the agent is created in an
     *  `initialize()`. The
     *  caller is responsible for any cleanup; in typical arrival-driven
     *  patterns the agent's process completes and the agent is GC'd.
     *
     *  Behavior is supplied via the inherited `process { }` builder
     *  and/or a [statechart]. Both compose; see [Statechart].
     *
     *  @param aName an optional name for the agent
     */
    open inner class Agent(aName: String? = null) : Entity(aName), AgentLike {

        /** The enclosing [AgentModel] (for helpers like Contract-Net). */
        internal val agentModel: AgentModel get() = this@AgentModel

        /**
         *  Reports a state change for animation. For a plain-field agent (no statechart), call
         *  this whenever the agent's state changes to drive state-based coloring (`agentStateColor`).
         *  A no-op when no animation sink is installed.
         */
        fun reportAnimationState(stateName: String) = emitAgentAnimationState(name, stateName)

        override val mailbox: AgentMailbox<AgentMessage> = AgentMailbox(this)

        override var statechart: Statechart? = null
            internal set

        internal val starter = StatechartStarter(this)

        /**
         *  Whether the selected statechart starts by itself: by an event at time zero of each replication, or, once
         *  the replication's events are under way, in the call that selects it.
         *  True by default. When it is false, start the statechart with [Statechart.scheduleStart] or
         *  [Statechart.start]. For an agent made before the simulation it can be changed only while the model is not
         *  running; one made during a replication can change it before its statechart starts.
         */
        var autoStartStatechart: Boolean by starter::isAutomatic

        /** An agent whose statechart is running, or is to start, outlives its process; see `Entity.autoDispose`. */
        override val defersAutoDispose: Boolean
            get() = starter.isStartPending || statechart?.let { it.isRunning || it.isStartScheduled } == true

        /**
         *  Stops the statechart and clears the mailbox (see `AgentLike.dispose`), and completes the
         *  agent's disposal if it was waiting for this since its last process ended.
         */
        override fun dispose() {
            super<AgentLike>.dispose()
            completeDeferredDisposal()
        }

        /**
         *  Declare and install this agent's statechart in one step. May
         *  be called at most once per agent (use [buildStatechart] +
         *  [useStatechart] for the multi-variant case). If the
         *  replication's events are under way (runtime creation), the
         *  chart starts immediately; otherwise an event at time zero
         *  starts it in each replication (see [autoStartStatechart]).
         */
        fun statechart(block: StatechartBuilder.() -> Unit): Statechart {
            check(statechart == null) {
                "Agent ${this.name} already has a statechart configured."
            }
            val sc = buildStatechart("statechart", block)
            useStatechart(sc)
            return sc
        }

        /**
         *  Build a statechart *without* installing it. Use to define
         *  alternative behaviors that can be selected via [useStatechart]
         *  — at construction time (e.g., per-instance design variants)
         *  or between runs (e.g., a Controls-package parameter that
         *  selects which design the next `simulate()` exercises).
         */
        fun buildStatechart(name: String, block: StatechartBuilder.() -> Unit): Statechart {
            val builder = StatechartBuilder(this).apply(block)
            return builder.build(this@AgentModel, "${this.name}:$name")
        }

        /**
         *  Select the agent's active statechart. Allowed only when the
         *  current chart (if any) is not started — between runs, before
         *  activation, or after the current chart has stopped / reached
         *  a final state. Throws otherwise. If the replication's events
         *  are under way when this is called, the new chart starts
         *  in the call. Called from an `initialize()`, the new chart is
         *  the one that the event at time zero starts, and the one it
         *  replaces never starts. Between runs, the new chart starts
         *  with the next replication. A start scheduled for the chart
         *  it replaces has no effect while another is selected. With
         *  [autoStartStatechart] false, selecting never starts a chart.
         */
        fun useStatechart(chart: Statechart?) {
            val current = statechart
            current?.forgetFailedRun()
            check(current == null || !current.isStarted) {
                "cannot replace ${this.name}'s statechart while it is running; " +
                    "stop it (or let it reach a final state) first."
            }
            statechart = chart
            starter.selected(chart)
        }

        /**
         *  Gracefully stop the agent's active statechart now, if any
         *  (see [Statechart.stop]).
         *  Tears down its triggers and subscriptions and deregisters it.
         *  The agent persists; a different chart may be selected via
         *  [useStatechart] and started. Idempotent.
         */
        fun stopStatechart() {
            statechart?.stop()
        }

        init {
            // Only add to the registry if created at setup time. Runtime
            // agents own their own lifecycle and don't need the
            // per-replication restart that the registry drives. Registry
            // *observers*, however, are notified for both — the transient
            // case is the one external code could not otherwise reference.
            if (!this@AgentModel.model.isRunning) {
                this@AgentModel._agents.add(this)
            }
            this@AgentModel.notifyAgentRegistered(this)
        }
    }

    // ── AgentPerformance: stats observer for PermanentAgent mailboxes ───────

    /**
     *  Per-agent statistics observer for a [PermanentAgent]. Modeled on
     *  [ksl.modeling.entity.TaskProcessingSystem.TaskProcessorPerformance]:
     *  a [ModelElement] that subscribes to a specific mailbox via
     *  [MailboxObserver] (and optionally a statechart via
     *  [StatechartObserver]) and publishes standard KSL
     *  [Response]/[TWResponse] instances.
     *
     *  **Mailbox metrics** (always published):
     *   - `NumMessagesReceived` — total messages delivered to the
     *     mailbox during a replication.
     *   - `NumMessagesConsumed` — total messages consumed from the
     *     mailbox during a replication.
     *   - `NumInMailbox` — time-weighted size of the pending queue.
     *
     *  With `allPerformance = true`, additionally:
     *   - `NumPendingAtEndOfReplication` — final pending size at
     *     end-of-replication.
     *
     *  **Statechart metrics** (published when the agent had a
     *  statechart configured at the time `collectPerformance` was
     *  called):
     *   - `TimeInState_<name>` — time-weighted fraction of replication
     *     time spent in each declared state.
     *   - `NumTimesEntered_<name>` — number of entries into each state
     *     per replication.
     *   - `NumTransitions` — total state transitions per replication.
     *
     *  Per-state responses are pre-allocated at construction from
     *  `statechart.stateNames` so no new ModelElements are created
     *  during simulate(). Consequently, **the statechart must be
     *  configured on the agent before `collectPerformance` is called**
     *  for statechart stats to be tracked.
     *
     *  Must be constructed before `simulate()` runs — it's a
     *  [ModelElement] and registers in the model's element map.
     *  Typically created via [PermanentAgent.collectPerformance].
     */
    inner class AgentPerformance internal constructor(
        parent: ModelElement,
        agent: AgentLike,
        val allPerformance: Boolean = false,
        name: String? = null,
    ) : ModelElement(parent, name ?: "${agent.name}:Performance") {

        // --- Mailbox-traffic responses ----------------------------------------

        private val myNumReceived: Response = Response(this, "${this.name}:NumMessagesReceived")
        val numMessagesReceivedResponse: ResponseCIfc
            get() = myNumReceived

        private val myNumConsumed: Response = Response(this, "${this.name}:NumMessagesConsumed")
        val numMessagesConsumedResponse: ResponseCIfc
            get() = myNumConsumed

        private val myNumInMailbox: TWResponse = TWResponse(this, "${this.name}:NumInMailbox")
        val numInMailboxResponse: TWResponseCIfc
            get() = myNumInMailbox

        private val myFinalPending: Response by lazy {
            Response(this, "${this.name}:NumPendingAtEndOfReplication")
        }
        val finalPendingResponse: ResponseCIfc?
            get() = if (allPerformance) myFinalPending else null

        // --- Statechart responses (only if statechart was defined at ctor) ---

        /**
         *  True if statechart stats are being collected. False if the
         *  agent had no statechart at the time of construction.
         */
        val tracksStatechart: Boolean = agent.statechart != null

        private val timeInStateResponses: Map<String, TWResponse>
        private val numTimesEnteredResponses: Map<String, Response>
        private val myNumTransitions: Response?

        /** Per-state time-weighted occupancy (1.0 while in state, else 0.0). */
        val timeInStateResponse: Map<String, TWResponseCIfc>
            get() = timeInStateResponses

        /** Per-state count of entries per replication. */
        val numTimesEnteredResponse: Map<String, ResponseCIfc>
            get() = numTimesEnteredResponses

        /** Total transitions per replication (null if no statechart). */
        val numTransitionsResponse: ResponseCIfc?
            get() = myNumTransitions

        // --- Accumulators reset before each replication and at warmUp ---------

        private var deliveredCount: Long = 0
        private var consumedCount: Long = 0
        private val perStateEntryCounts: MutableMap<String, Long> = mutableMapOf()
        private var transitionCount: Long = 0

        private val observedAgent: AgentLike = agent

        init {
            if (allPerformance) {
                myFinalPending.id  // force lazy
            }

            // Pre-allocate statechart responses if the agent has a statechart.
            val sc = agent.statechart
            if (sc != null) {
                timeInStateResponses = sc.stateNames.associateWith { stateName ->
                    TWResponse(this, "${this.name}:TimeInState_$stateName")
                }
                numTimesEnteredResponses = sc.stateNames.associateWith { stateName ->
                    Response(this, "${this.name}:NumTimesEntered_$stateName")
                }
                myNumTransitions = Response(this, "${this.name}:NumTransitions")
                sc.attachObserver(object : StatechartObserver {
                    override fun onStateEntered(stateName: String, time: Double) {
                        perStateEntryCounts[stateName] =
                            (perStateEntryCounts[stateName] ?: 0L) + 1L
                        timeInStateResponses[stateName]?.value = 1.0
                    }
                    override fun onStateExited(stateName: String, time: Double) {
                        timeInStateResponses[stateName]?.value = 0.0
                    }
                    override fun onTransition(fromState: String, toState: String, time: Double) {
                        transitionCount += 1
                    }
                })
            } else {
                timeInStateResponses = emptyMap()
                numTimesEnteredResponses = emptyMap()
                myNumTransitions = null
            }

            // Subscribe to mailbox events.
            agent.mailbox.attachObserver(object : MailboxObserver<AgentMessage> {
                override fun onMessageDelivered(message: AgentMessage, currentSize: Int) {
                    deliveredCount += 1
                    myNumInMailbox.value = currentSize.toDouble()
                }
                override fun onMessageConsumed(message: AgentMessage, currentSize: Int) {
                    consumedCount += 1
                    myNumInMailbox.value = currentSize.toDouble()
                }
            })
        }

        override fun beforeReplication() {
            super.beforeReplication()
            resetCounts()
        }

        override fun warmUp() {
            super.warmUp()
            resetCounts()
        }

        private fun resetCounts() {
            deliveredCount = 0
            consumedCount = 0
            perStateEntryCounts.clear()
            transitionCount = 0
        }

        override fun replicationEnded() {
            super.replicationEnded()
            myNumReceived.value = deliveredCount.toDouble()
            myNumConsumed.value = consumedCount.toDouble()
            if (allPerformance) {
                myFinalPending.value = observedAgent.mailbox.size.toDouble()
            }
            if (tracksStatechart) {
                for ((stateName, response) in numTimesEnteredResponses) {
                    response.value = (perStateEntryCounts[stateName] ?: 0L).toDouble()
                }
                myNumTransitions!!.value = transitionCount.toDouble()
            }
        }
    }

    // ── Permanent agent (ModelElement, setup-time, stats-friendly) ──────────

    /**
     *  A setup-time agent that *is* a `ModelElement`. Use when you need
     *  KSL lifecycle hooks (`initialize`, `warmUp`, `afterReplication`)
     *  on the agent itself, or want to own per-agent
     *  `Response`/`TWResponse` statistics. Modeled on
     *  [ksl.modeling.entity.TaskProcessingSystem.TaskProcessor]: a
     *  ModelElement wrapper that holds its own POJO mailbox and
     *  statechart and drives their lifecycle through its own hooks.
     *
     *  Must be constructed before `simulate()` since [ModelElement]s
     *  cannot be added to the model while it is running.
     */
    open inner class PermanentAgent(name: String? = null) :
        ModelElement(this@AgentModel, name), AgentLike {

        override val mailbox: AgentMailbox<AgentMessage> = AgentMailbox(this)

        override val currentTime: Double
            get() = time

        /**
         *  Reports a state change for animation. For a plain-field agent (no statechart), call
         *  this whenever the agent's state changes to drive state-based coloring (`agentStateColor`).
         *  A no-op when no animation sink is installed.
         */
        fun reportAnimationState(stateName: String) = emitAgentAnimationState(name, stateName)

        override var statechart: Statechart? = null
            internal set

        internal val starter = StatechartStarter(this)

        /**
         *  Whether the selected statechart starts by itself: by an event at time zero of each replication, or, once
         *  the replication's events are under way, in the call that selects it.
         *  True by default. When it is false, start the statechart with [Statechart.scheduleStart] or
         *  [Statechart.start]. It can be changed only while the model is not running.
         */
        var autoStartStatechart: Boolean by starter::isAutomatic

        /**
         *  Optional performance observer attached to this agent's
         *  mailbox. Created by [collectPerformance]; null otherwise.
         */
        var performance: AgentPerformance? = null
            private set

        fun statechart(block: StatechartBuilder.() -> Unit): Statechart {
            check(statechart == null) {
                "PermanentAgent ${this.name} already has a statechart configured."
            }
            val sc = buildStatechart("statechart", block)
            useStatechart(sc)
            return sc
        }

        /**
         *  Build a statechart *without* installing it. See
         *  [Agent.buildStatechart]. For a `PermanentAgent`, alternatives
         *  are typically selected via a control parameter between runs
         *  to compare designs without reconstructing the model.
         */
        fun buildStatechart(name: String, block: StatechartBuilder.() -> Unit): Statechart {
            val builder = StatechartBuilder(this).apply(block)
            return builder.build(this@AgentModel, "${this.name}:$name")
        }

        /**
         *  Select the active statechart. Allowed only when the current
         *  chart (if any) is not started. The selected chart is started
         *  as [Agent.useStatechart] describes.
         */
        fun useStatechart(chart: Statechart?) {
            val current = statechart
            current?.forgetFailedRun()
            check(current == null || !current.isStarted) {
                "cannot replace ${this.name}'s statechart while it is running."
            }
            statechart = chart
            starter.selected(chart)
        }

        /** Gracefully stop this agent's statechart, if any. Idempotent. */
        fun stopStatechart() {
            statechart?.stop()
        }

        /**
         *  Opt this agent in to mailbox-traffic statistics. Must be
         *  called before `simulate()` runs since the returned
         *  [AgentPerformance] is a [ModelElement]. Idempotent — a
         *  second call returns the existing observer.
         *
         *  @param allPerformance if true, additionally publishes the
         *    `NumPendingAtEndOfReplication` response
         */
        fun collectPerformance(allPerformance: Boolean = false): AgentPerformance {
            performance?.let {
                require(it.allPerformance == allPerformance) {
                    "${this.name} already has performance collection configured with " +
                        "allPerformance=${it.allPerformance}; cannot re-request with " +
                        "allPerformance=$allPerformance."
                }
                return it
            }
            val perf = AgentPerformance(parent = this, agent = this, allPerformance = allPerformance)
            performance = perf
            return perf
        }

        init {
            this@AgentModel._agents.add(this)
            this@AgentModel.notifyAgentRegistered(this)
        }

        override fun beforeReplication() {
            super.beforeReplication()
            // before any element is initialized, so a message sent from another element's initialize() is kept
            mailbox.reset()
            statechart?.prepareForReplication()
        }

        override fun initialize() {
            super.initialize()
            starter.scheduleAutomaticStart()
        }

        override fun afterReplication() {
            super.afterReplication()
            statechart?.stop()
        }
    }

    // ── Context: typed agent collection with attached projections ───────────

    /**
     *  A typed collection of agents with optional [Projection]s
     *  attached. Modeled on Repast Simphony's context concept:
     *  membership lives here, *structure* (positions, edges, networks)
     *  lives in attached projections.
     *
     *  Why a separate abstraction from [AgentModel._agents]:
     *   - The model-level registry tracks every setup-time agent for
     *     lifecycle dispatch. Contexts are user-defined groupings —
     *     pedestrians vs. vehicles, friendlies vs. adversaries, members
     *     of organization X — and the same agent can belong to
     *     multiple contexts.
     *   - Projections need a stable, queryable membership set to
     *     attach to. Contexts give it to them; projections subscribe
     *     to [add] / [remove] via `Projection.onAgentJoined` /
     *     `onAgentLeft`.
     *
     *  Context is a [ModelElement] so it gets a stable name in the
     *  model, lifecycle hooks (in case future projections need them),
     *  and a place in KSL reporting output. Membership changes during
     *  a replication are fine; the context itself must be constructed
     *  before `simulate()`.
     *
     *  Generic in the agent type [A] — typically `AgentModel.Agent` or
     *  a user subclass. Bounded by [AgentLike] so contexts can also
     *  hold [PermanentAgent] or [AgentResource] instances.
     */
    open inner class Context<A : AgentLike>(name: String? = null) :
        ModelElement(this@AgentModel, name) {

        init {
            // Register so the animation layer can enumerate this model's spaces.
            this@AgentModel._animationContexts.add(this)
        }

        private val _members: MutableSet<A> = LinkedHashSet()
        private val _projections: MutableList<Projection<A>> = mutableListOf()

        /**
         *  The permanent members: the agents added during model
         *  construction or between runs (the permanent scaffolding,
         *  such as intersections in a road network), and not removed
         *  then. Restored before every replication. See
         *  [beforeReplication].
         */
        private val _setupMembers: LinkedHashSet<A> = LinkedHashSet()

        /** Whether a change in membership made now lasts beyond a replication. */
        private val isSettingUp: Boolean
            get() = model.isNotRunning

        /** Number of agents currently in this context. */
        val size: Int
            get() = _members.size

        val isEmpty: Boolean
            get() = _members.isEmpty()

        val isNotEmpty: Boolean
            get() = _members.isNotEmpty()

        /** True if [agent] is currently a member. */
        operator fun contains(agent: A): Boolean = _members.contains(agent)

        /** Read-only view of the current membership. */
        val members: Collection<A>
            get() = _members

        /** Read-only view of attached projections. */
        val projections: List<Projection<A>>
            get() = _projections

        /** Obstacle/cost geometry declared for a projection, keyed by the projection's name. */
        private val _geometries: MutableMap<String, GridGraph> = mutableMapOf()

        /**
         *  Declare that [graph] supplies the obstacles/costs for the space drawn as [projection]. This is for
         *  animation/extraction only — it does **not** change simulation behavior (the model still uses the
         *  graph however it already does). Lets the animation layer find a graph it otherwise can't discover
         *  (a [GridGraph] is not a model element and projections don't reference one).
         */
        fun attachGeometry(projection: Projection<*>, graph: GridGraph) {
            _voxelGeometries.remove(projection.name)
            _geometries[projection.name] = graph
        }

        /** The grid geometry graphs declared via [attachGeometry], keyed by projection name. */
        val geometries: Map<String, GridGraph>
            get() = _geometries

        /** Voxel obstacle and cost geometry declared for a projection, keyed by the projection's name. */
        private val _voxelGeometries: MutableMap<String, VoxelGraph> = mutableMapOf()

        /**
         *  Declare that the voxel [graph] supplies the obstacles and costs for the space drawn as [projection],
         *  as the [GridGraph] overload does for a flat space. It is for animation only and does not change the
         *  simulation. A projection has one geometry: attaching a voxel graph replaces a grid graph attached
         *  for the same projection, and the reverse. Only a 3D space takes a voxel graph; see [acceptsVoxelGeometry].
         *
         *  @throws IllegalArgumentException if [projection] is not a [ContinuousVolume] or a [VoxelProjection]
         */
        fun attachGeometry(projection: Projection<*>, graph: VoxelGraph) {
            require(acceptsVoxelGeometry(projection)) {
                "A voxel graph describes a 3D space, but projection '${projection.name}' is a flat " +
                    "${projection::class.simpleName}; attach a GridGraph to it instead."
            }
            _geometries.remove(projection.name)
            _voxelGeometries[projection.name] = graph
        }

        /** Whether [projection] takes a voxel graph as its geometry: true for a [ContinuousVolume] or a [VoxelProjection]. */
        fun acceptsVoxelGeometry(projection: Projection<*>): Boolean =
            projection is ContinuousVolume<*> || projection is VoxelProjection<*>

        /** The voxel geometry graphs declared via the [VoxelGraph] overload of `attachGeometry`, keyed by projection name. */
        val voxelGeometries: Map<String, VoxelGraph>
            get() = _voxelGeometries

        /** Named locations (landmarks / points of interest) declared in this context's space, with their heights. */
        private val _namedLocations = LinkedHashMap<String, Point3D>()

        /**
         * Declare a named location (a landmark / point of interest) at ([x], [y]) in this context's space — a
         * depot, drop-off, station, etc. Like [attachGeometry], this is for animation/extraction only: the
         * animation layer surfaces and places it (no hand-authored layout needed); it does **not** change
         * simulation behavior. Re-declaring a name overwrites its position.
         */
        fun location(name: String, x: Double, y: Double) { _namedLocations[name] = Point3D(x, y, 0.0) }
        /** Declares a named location at [point]. */
        fun location(name: String, point: Point2D) = location(name, point.x, point.y)
        /** Declares a named location at the 3D [point], keeping its height. */
        fun location(name: String, point: Point3D) { _namedLocations[name] = point }

        /** The named locations declared via [location], keyed by name, as their x-y footprints. */
        val namedLocations: Map<String, Point2D>
            get() = _namedLocations.mapValues { (_, p) -> Point2D(p.x, p.y) }

        /** The named locations declared via [location], keyed by name, with their heights (0 for a 2D declaration). */
        val namedLocations3D: Map<String, Point3D>
            get() = _namedLocations

        /** Flow fields declared for the flow-field overlay, keyed by the space they overlay. */
        private val _flowFields: MutableMap<String, FlowField> = mutableMapOf()

        /**
         *  Declare that [flowField] is the distance gradient drawn over the space named [spaceName], for the
         *  opt-in flow-field overlay. Animation-only — no effect on the simulation. A [FlowField] is not
         *  a model element and projections don't reference one, so the animation layer can't find it otherwise.
         */
        fun attachFlowField(spaceName: String, flowField: FlowField) {
            _flowFields3D.remove(spaceName)
            _flowFields[spaceName] = flowField
        }

        /** The flow fields declared via [attachFlowField], keyed by space name. */
        val flowFields: Map<String, FlowField>
            get() = _flowFields

        /** 3D flow fields declared for the flow-field overlay, keyed by the space they overlay. */
        private val _flowFields3D: MutableMap<String, FlowField3D> = mutableMapOf()

        /**
         *  Declare that the 3D [flowField] is the distance gradient drawn over the space named [spaceName], as the
         *  [FlowField] overload does for a flat grid. Animation only, with no effect on the simulation. A space has
         *  one flow field: attaching a 3D field replaces a 2D one attached for the same space, and the reverse.
         */
        fun attachFlowField(spaceName: String, flowField: FlowField3D) {
            _flowFields.remove(spaceName)
            _flowFields3D[spaceName] = flowField
        }

        /** The 3D flow fields declared via the [FlowField3D] overload of `attachFlowField`, keyed by space name. */
        val flowFields3D: Map<String, FlowField3D>
            get() = _flowFields3D

        /** Dynamics declared for the velocity/force overlay, keyed by the projection space they drive. */
        private val _dynamics: MutableMap<String, Dynamics<*>> = mutableMapOf()

        /**
         *  Declare a [dynamics] so the velocity/force overlay can sample its per-agent velocities and net
         *  forces. Animation-only — no effect on the simulation. A [Dynamics] is a plain object the model holds,
         *  so the animation layer can't find it otherwise. Keyed by space name, so re-declaring each replication
         *  (e.g. from initialize()) overwrites rather than accumulates.
         */
        fun attachDynamics(dynamics: Dynamics<*>) {
            _dynamics[dynamics.space.name] = dynamics
        }

        /** The dynamics declared via [attachDynamics]. */
        val dynamicsLinks: Collection<Dynamics<*>>
            get() = _dynamics.values

        /** 3D dynamics declared for the overlay, keyed by the volume they drive. */
        private val _dynamics3D: MutableMap<String, Dynamics3D<*>> = mutableMapOf()

        /**
         *  Declare a 3D [dynamics] so the velocity/force overlay can sample it —
         *  the [ContinuousVolume] counterpart of the [Dynamics] overload above, and
         *  keyed the same way, so re-declaring each replication overwrites rather than
         *  accumulates.
         *
         *  Samples carry all three components of each velocity and force; see
         *  `Dynamics3D.overlaySample`.
         */
        fun attachDynamics(dynamics: Dynamics3D<*>) {
            _dynamics3D[dynamics.space.name] = dynamics
        }

        /** The 3D dynamics declared via the [Dynamics3D] overload of `attachDynamics`. */
        val dynamics3DLinks: Collection<Dynamics3D<*>>
            get() = _dynamics3D.values

        /**
         *  Add [agent] to this context. Notifies every attached
         *  projection via `onAgentJoined`. No-op if already a member.
         *  An agent added during model construction, between runs or in
         *  a `beforeExperiment()` is a permanent member; one added
         *  during a replication, or in an `initialize()`, is removed
         *  before the next replication.
         */
        fun add(agent: A) {
            if (isSettingUp) _setupMembers.add(agent)
            if (_members.add(agent)) {
                // Snapshot: a projection callback may mutate the context.
                for (p in _projections.toList()) p.onAgentJoined(agent)
            }
        }

        /**
         *  Remove [agent] from this context. Notifies every attached
         *  projection via `onAgentLeft`. No-op if not a member. A
         *  permanent member removed during a replication is a member
         *  again in the next one; one removed between runs is not,
         *  except a [MovableAgentResource], which always starts a
         *  replication in the context of its space.
         */
        fun remove(agent: A) {
            if (isSettingUp) _setupMembers.remove(agent)
            if (_members.remove(agent)) {
                // Animation: the agent has left the population — emit a removal so a renderer can
                // stop drawing it (otherwise it would ghost at its last position). Guarded, so it
                // costs nothing when no sink is installed.
                val sink = model.animationSink
                if (sink.isActive) sink.emit(AnimationEvent.AgentRemoved(time, agent.name))
                tellProjectionsLeft(agent)
            }
        }

        /** Makes [agent] a permanent member whenever it is called, for an element that belongs in this context. */
        internal fun addPermanently(agent: A) {
            _setupMembers.add(agent)
            add(agent)
        }

        private fun tellProjectionsLeft(agent: A) {
            // Snapshot: a projection callback may mutate the context.
            for (p in _projections.toList()) p.onAgentLeft(agent)
        }

        /**
         *  Attach [projection] to this context. The projection's
         *  lifecycle hooks fire on subsequent [add] / [remove]
         *  operations. Existing members do NOT retroactively trigger
         *  `onAgentJoined` — projections that need to initialize state
         *  for all existing members should do so explicitly.
         */
        fun <P : Projection<A>> addProjection(projection: P): P {
            require(!_projections.contains(projection)) {
                "projection '${projection.name}' is already attached to context '${this.name}'"
            }
            _projections.add(projection)
            return projection
        }

        /** Iterate the current membership snapshot. */
        fun forEach(action: (A) -> Unit) {
            for (m in _members.toList()) action(m)
        }

        /** Members of subtype [T]. */
        inline fun <reified T : A> ofType(): List<T> = members.filterIsInstance<T>()

        /** Members matching [predicate]. */
        fun where(predicate: (A) -> Boolean): List<A> = members.filter(predicate)

        /**
         *  Reset context membership before every replication, and so
         *  before any element is initialized: an agent added in any
         *  element's `initialize()` is a member for that replication,
         *  whichever of the two is initialized first.
         *
         *  Semantics:
         *   - Every agent added *during* the previous replication is
         *     removed, firing each projection's `onAgentLeft` so
         *     per-agent spatial state is cleaned. The animation is told
         *     by [initialize].
         *   - Every permanent member (added during model construction or
         *     between runs) that the previous replication removed is a
         *     member again, in its original place in the order, and each
         *     projection's `onAgentJoined` is fired. The projections
         *     dropped its position and edges when it left, so a model
         *     whose permanent members leave places and connects them
         *     again in its `initialize()`.
         *   - The other permanent members are not touched, nor is the
         *     projection state tied to them, such as network edges laid
         *     at construction.
         *
         *  This makes multi-replication runs independent without
         *  requiring users to manually `clear()` in `afterReplication`.
         */
        override fun beforeReplication() {
            super.beforeReplication()
            val runtimeMembers = _members.filter { it !in _setupMembers }
            for (a in runtimeMembers) {
                if (_members.remove(a)) {
                    tellProjectionsLeft(a)
                    myUnannouncedRemovals.add(a.name)
                }
            }
            // the members are visited in order, so every replication begins with the same one, also when a member left
            // and came back
            if (_members.toList() != _setupMembers.toList()) {
                val returning = _setupMembers.filter { it !in _members }
                _members.clear()
                _members.addAll(_setupMembers)
                for (a in returning) {
                    for (p in _projections.toList()) p.onAgentJoined(a)
                }
            }
        }

        /** The agents removed before the replication, which the animation is told of once a trace is being written. */
        private val myUnannouncedRemovals: LinkedHashSet<String> = LinkedHashSet()

        override fun initialize() {
            super.initialize()
            val sink = model.animationSink
            if (sink.isActive) {
                // an agent added again under the same name, before this context was initialized, is not gone
                val present = _members.mapTo(HashSet()) { it.name }
                for (name in myUnannouncedRemovals) {
                    if (name !in present) sink.emit(AnimationEvent.AgentRemoved(time, name))
                }
            }
            myUnannouncedRemovals.clear()
        }

        /**
         *  Clear all members and notify projections. Rarely needed now
         *  that [beforeReplication] resets runtime membership automatically;
         *  still available for models that want to empty the context
         *  mid-replication. The permanent members are back in the next
         *  replication, unless this is called between runs.
         */
        fun clear() {
            if (isSettingUp) _setupMembers.clear()
            val snapshot = _members.toList()
            _members.clear()
            val sink = model.animationSink
            if (sink.isActive) for (m in snapshot) sink.emit(AnimationEvent.AgentRemoved(time, m.name))
            for (p in _projections) {
                for (m in snapshot) p.onAgentLeft(m)
            }
        }
    }

    // ── AgentGenerator ──────────────────────────────────────────────────────

    /**
     *  Schedules the creation of agents over time and activates each new agent's
     *  default process. The agent-layer mirror of
     *  [ksl.modeling.entity.ProcessModel.EntityGenerator], and the most direct
     *  translation of "entities arrive from a stochastic process" into the agent
     *  view. Being a subclass of [EventGenerator], the usual generator controls
     *  apply.
     *
     *  Being `protected`, it is constructed from inside an [AgentModel] subclass —
     *  the same visibility `EntityGenerator` has.
     *
     *  ```
     *  private val arrivals = AgentGenerator(
     *      agentFactory = { Shopper("shopper-${++created}") },
     *      timeUntilFirst = ExponentialRV(2.0, streamNum = 1),
     *      timeBetween = ExponentialRV(2.0, streamNum = 2),
     *      context = shoppers,
     *  )
     *  ```
     *
     *  ## What the generator does, and what it leaves to you
     *
     *  It creates the agent, optionally adds it to [context], and activates its
     *  default process. It does **not** place the agent in a projection, because
     *  where a new agent belongs — which cell, which point, which node — is a
     *  modelling decision the generator cannot make. Do that in [agentFactory],
     *  which runs before activation:
     *
     *  ```
     *  agentFactory = {
     *      Shopper("shopper-${++created}").also { grid.placeAt(it, Cell(0, midRow)) }
     *  }
     *  ```
     *
     *  The failure mode is quiet, so it is worth stating: an agent that never joins
     *  a context has no projection position, is invisible to [Population] queries,
     *  and does not appear in animation. Nothing raises an error — the model simply
     *  runs with an agent nobody can see. Passing [context] removes the commonest
     *  half of that mistake; the placement half stays with the factory.
     *
     *  @param agentFactory builds one agent; also the right place to position it
     *  @param timeUntilFirst time until the first agent is created
     *  @param timeBetween time between successive creations
     *  @param context optional context to add each new agent to before activation.
     *    Null means the factory is responsible for membership, if any is wanted
     *  @param maxAgents maximum number of agents to create
     *  @param timeOfLast simulated time after which no further agents are created
     *  @param activationPriority tie-break priority for the activation event
     *  @param name optional name for the generator
     */
    protected inner class AgentGenerator<A : Agent>(
        private val agentFactory: () -> A,
        timeUntilFirst: RVariableIfc,
        timeBetween: RVariableIfc,
        private val context: Context<A>? = null,
        maxAgents: Long = Long.MAX_VALUE,
        timeOfLast: Double = Double.POSITIVE_INFINITY,
        var activationPriority: Int = KSLEvent.DEFAULT_PRIORITY + 1,
        name: String? = null,
    ) : EventGenerator(
        this@AgentModel, null, timeUntilFirst, timeBetween, maxAgents, timeOfLast, name
    ) {

        @Suppress("unused")
        private val myAction = GeneratorActionIfc { generate() }

        override fun generate() {
            val agent = agentFactory()
            require(agent.defaultProcess != null) {
                "Agent ${agent.name} has no default process. Define one via " +
                    "process(isDefaultProcess = true) { ... } before generation."
            }
            // Join the context before activating, so the agent's own process sees
            // itself as a member from its first instruction.
            context?.add(agent)
            activate(agent.defaultProcess!!, priority = activationPriority)
        }
    }
}
