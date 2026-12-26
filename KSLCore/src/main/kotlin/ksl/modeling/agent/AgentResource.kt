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

import ksl.modeling.entity.RequestQ
import ksl.modeling.entity.ResourceWithQ

/**
 *  A resource that is also an agent. Behaves like an ordinary
 *  [ResourceWithQ] from the seizing entity's perspective — entities
 *  pass it to `seize` / `release` from inside a process — and on top
 *  of that exposes the agent capabilities the user might want for a
 *  forklift, repair worker, or nurse:
 *
 *   - a [mailbox] for receiving [AgentMessage] traffic, which a send
 *     delivers into directly, in the sender's call,
 *   - an optional [AgentModel.Statechart] for reactive autonomous
 *     behavior,
 *   - convenience helpers for taking the resource off-shift
 *     (`goOffShift`) and back on-shift (`goOnShift`).
 *
 *  `AgentResource` sits in the *permanent* tier of agents — it is a
 *  [ResourceWithQ], which is a [ksl.simulation.ModelElement], so
 *  instances must be constructed before `simulate()` runs. Its
 *  statechart lifecycle is driven by its own `initialize()` /
 *  `afterReplication()` hooks rather than by [AgentModel]'s registry.
 *
 *  Note that `AgentResource` is intentionally *not* an
 *  [AgentModel.Agent] subclass — it's-a `Resource` first. The
 *  [AgentLike] interface gives it the same mailbox/statechart
 *  capabilities without forcing the inheritance.
 *
 *  Per-request decisions (`shouldGrant` / refuse) are not in this
 *  version: the cleanest hook for that intercepts inside
 *  `ProcessModel`'s seize implementation, which is out of scope.
 *  The on/off-shift pattern (capacity manipulation) covers most of
 *  the practical refusal use cases — an off-shift resource cannot be
 *  newly seized, and in-flight allocations finish naturally.
 *
 *  @param agentModel the enclosing AgentModel (needed for mailbox /
 *    statechart machinery; passed explicitly so `AgentResource` can
 *    be parented to it)
 *  @param name optional name for the resource
 *  @param capacity initial capacity (also the on-shift capacity to
 *    restore after returning from a break)
 *  @param queue optional shared request queue; if null a private one
 *    is created
 */
open class AgentResource @JvmOverloads constructor(
    /** The agent model this resource belongs to, through which its behavior can reach other agents. */
    val agentModel: AgentModel,
    name: String? = null,
    capacity: Int = Defaults.capacity,
    queue: RequestQ? = null,
) : ResourceWithQ(agentModel, name, capacity, queue), AgentLike {

    /**
     *  Mutable global defaults for [AgentResource] construction.
     */
    companion object Defaults {
        /** Default on-shift capacity for new agent resources. Must be positive. */
        var capacity: Int by positive(1)
    }

    /**
     *  The capacity `goOnShift` restores after a break: the resource's
     *  `initialCapacity` for the current replication.
     */
    val onShiftCapacity: Int
        get() = initialCapacity

    /**
     *  Default mailbox for receiving [AgentMessage] traffic. A send to
     *  this resource delivers into it directly, in the sender's call.
     */
    override val mailbox: AgentModel.AgentMailbox<AgentMessage> =
        agentModel.AgentMailbox(this)

    /**
     *  The current simulation time, exposed via [AgentLike] so
     *  statechart actions can read it without reaching for `time` on
     *  the outer model element.
     */
    override val currentTime: Double
        get() = time

    /**
     *  Optional statechart governing this resource's reactive
     *  behavior. Configured via [statechart] and started automatically
     *  by an event at time zero of each replication.
     */
    override var statechart: AgentModel.Statechart? = null
        internal set

    private val starter = agentModel.StatechartStarter(this)

    /**
     *  Whether the selected statechart starts by itself: by an event at time zero of each replication, or, once the
     *  replication's events are under way, in the call that selects it. True by default. When it is false, start the
     *  statechart with [AgentModel.Statechart.scheduleStart] or [AgentModel.Statechart.start]. It can be changed only
     *  while the model is not running.
     */
    var autoStartStatechart: Boolean by starter::isAutomatic

    /**
     *  Declare and install this resource's statechart in one step. May
     *  be called at most once; a second call throws. Use
     *  [buildStatechart] + [useStatechart] for the multi-variant /
     *  design-comparison case. See [AgentModel.Statechart] for the DSL
     *  and semantics. Throws when the resource has a behavior: a resource
     *  has a statechart or a behavior, not both.
     */
    fun statechart(block: StatechartBuilder.() -> Unit): AgentModel.Statechart {
        check(statechart == null) {
            "AgentResource ${this.name} already has a statechart configured."
        }
        check(!hasBehavior) { oneSourceOfTruth() }
        val sc = buildStatechart("statechart", block)
        useStatechart(sc)
        return sc
    }

    /**
     *  Build a statechart *without* installing it. See
     *  [AgentModel.Agent.buildStatechart].
     */
    fun buildStatechart(name: String, block: StatechartBuilder.() -> Unit): AgentModel.Statechart {
        val builder = StatechartBuilder(this).apply(block)
        return builder.build(agentModel, "${this.name}:$name")
    }

    /**
     *  Select the active statechart. Allowed only when the current
     *  chart (if any) is not started. The selected chart is started as
     *  [AgentModel.Agent.useStatechart] describes. Installing a chart throws when the
     *  resource has a behavior; `useStatechart(null)` is always allowed.
     */
    fun useStatechart(chart: AgentModel.Statechart?) {
        check(chart == null || !hasBehavior) { oneSourceOfTruth() }
        val current = statechart
        current?.forgetFailedRun()
        check(current == null || !current.isStarted) {
            "cannot replace ${this.name}'s statechart while it is running."
        }
        statechart = chart
        starter.selected(chart)
    }

    /**
     *  A resource with a statechart cannot also have a behavior: it has one source of truth for its
     *  reactions.
     */
    override fun checkBehaviorAllowed() {
        check(statechart == null) { oneSourceOfTruth() }
    }

    private fun oneSourceOfTruth(): String =
        "AgentResource ${this.name} cannot have both a statechart and a behavior: a resource has one source of truth " +
                "for its reactions. Use a statechart for reactions that do not wait, and a behavior for ones that do."

    /** Gracefully stop this resource's statechart now, if any (see [AgentModel.Statechart.stop]). Idempotent. */
    fun stopStatechart() {
        statechart?.stop()
    }

    /**
     *  Optional performance observer attached to this resource's
     *  mailbox (and statechart, if one is configured). Created by
     *  [collectPerformance]; null otherwise.
     */
    var performance: AgentModel.AgentPerformance? = null
        private set

    /**
     *  Opt this resource in to mailbox-traffic and (if a statechart
     *  was configured before this call) statechart-state statistics.
     *  Must be called before `simulate()` runs since the returned
     *  [AgentModel.AgentPerformance] is a [ksl.simulation.ModelElement].
     *  Idempotent — a second call returns the existing observer.
     *
     *  See [AgentModel.AgentPerformance] for the metrics published.
     *
     *  @param allPerformance if true, additionally publishes the
     *    `NumPendingAtEndOfReplication` response
     */
    fun collectPerformance(allPerformance: Boolean = false): AgentModel.AgentPerformance {
        performance?.let {
            require(it.allPerformance == allPerformance) {
                "${this.name} already has performance collection configured with " +
                    "allPerformance=${it.allPerformance}; cannot re-request with " +
                    "allPerformance=$allPerformance."
            }
            return it
        }
        val perf = agentModel.AgentPerformance(parent = this, agent = this, allPerformance = allPerformance)
        performance = perf
        return perf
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


    init {
        // Register with the model so this resource-agent participates in the registry snapshot
        // (which announces its type and wires its statechart for animation) and `agents` reporting,
        // mirroring Agent/PermanentAgent. The mailbox above is already constructed; a
        // subclass-configured statechart is not yet — the replication-start snapshot wires the chart
        // once it exists, so setup-time resource-agents are covered.
        agentModel.registerResourceAgent(this)
    }
}
