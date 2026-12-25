/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2026  Manuel D. Rossetti, rossetti@uark.edu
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
package ksl.modeling.guidedpath

import ksl.controls.ControlType
import ksl.controls.KSLControl
import ksl.controls.KSLStringControl
import ksl.modeling.guidedpath.exceptions.GuidedPathDeadlockException
import ksl.modeling.guidedpath.exceptions.GuidedPathNetworkException
import ksl.modeling.guidedpath.exceptions.GuidedPathObstructionException
import ksl.modeling.guidedpath.internal.DeadlockDetector
import ksl.modeling.guidedpath.internal.MovementEngine
import ksl.modeling.guidedpath.rules.createZoneContentionRule
import ksl.modeling.guidedpath.rules.nameOfZoneContentionRule
import ksl.modeling.guidedpath.rules.FIFOZoneContentionRule
import ksl.modeling.guidedpath.rules.ZoneContentionRuleIfc
import ksl.modeling.guidedpath.internal.ZoneInvariantChecker
import ksl.modeling.spatial.LocationIfc
import ksl.modeling.spatial.MovePurpose
import ksl.modeling.variable.Counter
import ksl.modeling.variable.CounterCIfc
import ksl.modeling.variable.Response
import ksl.modeling.variable.ResponseCIfc
import ksl.modeling.variable.TWResponse
import ksl.modeling.variable.TWResponseCIfc
import ksl.modeling.entity.HoldQueue
import ksl.modeling.entity.ProcessModel
import ksl.modeling.queue.QueueCIfc
import ksl.simulation.KSLEvent
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import ksl.simulation.ConditionalResponse
import ksl.simulation.ModelElement
import ksl.simulation.SettingCondition

/**
 * What a waiter on a transporter's journey is waiting *for*, which decides the queue that holds it.
 *
 * Three kinds, and they are genuinely different situations rather than three phases of one. The
 * first two are the passive paradigm's, and describe an entity that is not driving: it is standing
 * somewhere while a transporter comes for it, or it is aboard one. The third is the active
 * paradigm's, and describes the vehicle's own agent waiting for a leg its body is making -- which
 * may have nothing aboard at all, and so is neither of the first two.
 */
internal enum class MovementWait {

    /** Standing where it is, while a transporter travels to collect it. */
    AWAITING_PICKUP,

    /** Aboard a transporter that is carrying it. */
    RIDING,

    /** Driving a transporter, and waiting for the leg it is making to end. */
    DRIVING
}

/**
 * The runtime half of a guide path: it owns everything about the network that changes during a run.
 *
 * The network describes the guide path and never changes. This owns which transporter holds which
 * zone, resets all of it at the start of every replication, hosts the transporters, and reports how
 * congested the path is. Splitting the two is not tidiness. A spatial model and a model element are
 * both abstract classes, so one object cannot be both, and the split falls naturally along the line
 * between what is fixed and what is not: nothing about the guide path itself can differ between
 * replications, because the network has nothing to differ.
 *
 * A network belongs to one running system. A second system attaching to the same network would
 * share its zones and quietly corrupt both, so the attempt is refused rather than left to produce
 * an inexplicable run.
 *
 * ## Why this is its own class
 *
 * Everything here is about **space**: who holds which zone, who is blocked behind whom, how far and
 * how long anyone travelled. None of it is about *how a modeller asks for a vehicle*, and that is
 * the one thing the two subsystems built on it disagree about. The passive
 * [GuidedPathTransportSystem] has the entity hold a transporter and steer it; the active
 * `AgvSystem` has the entity state a need and a dispatcher decide. Both move vehicles over zones in
 * exactly the same way, and this is that way, named.
 *
 * Neither subsystem owns the other. Each composes this layer, so the physics has one home and a
 * per-carry statistic registered here is fed by whichever protocol delivered the load. A third
 * consumer -- a rail network, a stacker crane, an AS/RS aisle -- needs this and none of the passive
 * protocol, and can say so in its type.
 *
 * @param parent the containing model element
 * @param network the guide path to operate, already built
 * @param name a name for the system
 */
open class GuidedPathSpace @JvmOverloads constructor(
    parent: ModelElement,
    val network: GuidedPathNetwork,
    zoneContentionRule: ZoneContentionRuleIfc = FIFOZoneContentionRule(),
    collectLinkStatistics: Boolean = false,
    collectZoneStatistics: Boolean = false,
    name: String? = null
) : ModelElement(parent, name), ksl.animation.NotCapturedByDefaultIfc {

    init {
        network.attachTo(this.name)
        spatialModel = network
    }

    /**
     * Which of several transporters waiting for one zone is let in when it frees.
     *
     * Substitutable while the model is not running. It is read at the moment a zone is handed over
     * rather than captured, so the rule in force is always the one set; the guard is here because
     * a rule swapped mid-replication would apply to part of a run and not the rest, and no
     * statistic would say which part.
     */
    var zoneContentionRule: ZoneContentionRuleIfc = zoneContentionRule
        set(value) {
            require(model.isNotRunning) {
                "The zone contention rule of ($name) cannot be changed while the model is running."
            }
            field = value
        }

    /**
     * The contention rule by name, so a scenario or an app can change it without holding a rule
     * object. Reading it reports the rule's own `toString` when the rule is one no name stands for.
     */
    @set:KSLStringControl(
        allowedValues = ["FIFO", "LoadedFirst"],
        comment = "Which waiting transporter is let into a zone when it frees"
    )
    var zoneContentionRuleName: String
        get() = nameOfZoneContentionRule(zoneContentionRule) ?: zoneContentionRule.toString()
        set(value) {
            zoneContentionRule = createZoneContentionRule(value)
        }

    private val myTransporters = mutableListOf<GuidedTransporter>()

    private val myPools = mutableListOf<GuidedTransporterPoolWithQ>()

    /**
     * Records a pool operating on this guide path, so that the truncation responses below can see
     * the entities waiting for a transporter as well as those already on a journey.
     */
    internal fun registerPool(pool: GuidedTransporterPoolWithQ) {
        if (myPools.none { it === pool }) myPools.add(pool)
    }

    /** Forgets a pool removed from the model. */
    internal fun removePool(pool: GuidedTransporterPoolWithQ) {
        myPools.removeIf { it === pool }
    }

    /** The transporters on this guide path, in the order they were declared. */
    val transporters: List<GuidedTransporter>
        get() = myTransporters

    internal val engine: MovementEngine = MovementEngine(this)

    private val myInvariantChecker: ZoneInvariantChecker = ZoneInvariantChecker(this)

    /**
     * The instant whose finished state has not yet been audited, or NaN when nothing is owing.
     *
     * The guide path audits the instant *before* the one it is in, and it does so from inside its
     * own work rather than by being swept for. That is the whole of the mechanism: at the top of any
     * of the places [auditFinishedInstant] is called from, before that place has done anything, the
     * state on view is precisely the state the previous instant left behind -- which is the only
     * state worth asserting about, since within an instant a zero-delay hand-off legitimately
     * leaves a woken transporter on no waiting list at all.
     */
    private var myUnauditedInstant: Double = Double.NaN

    /**
     * Audits the instant that has just finished, if one has and if auditing is on.
     *
     * Called first thing in every place the guide path can be made to change, which is a closed set
     * and demonstrably so: every mutator on [Zone] and [GuidedTransporter] is internal to this
     * package, every call to one is in `MovementEngine` or in `placeAtInitialPosition`, and every
     * call into `MovementEngine` from outside the engine is one of the handful of sites below.
     * `AuditGateTest` holds that list to the source, so another cannot be added without either
     * gating it or failing.
     *
     * Not a scan, and deliberately not one. An audit that asked the executive to sweep it would pay
     * for a hook it does not need, would be re-run whenever any unrelated model element's condition
     * fired, and would walk the guide path at instants in which the guide path did nothing. This
     * runs once per instant in which there was something to audit, and when checking is off it is
     * one boolean test -- which is what lets it sit on paths that run millions of times.
     */
    private fun auditFinishedInstant() {
        if (!checkInvariants) return
        val owed = myUnauditedInstant
        myUnauditedInstant = time
        if (owed.isFinite() && time > owed) {
            myInvariantChecker.check(owed)
        }
    }

    /**
     * Whether the space-exclusivity invariants are checked at the end of every instant in which the
     * guide path did anything.
     *
     * Off by default, because the check walks every zone and every transporter and a model that is
     * correct pays for nothing. Tests turn it on: it is the standing proof that no transporter ever
     * shares space with another, ever covers a broken run of zones, or ever loses track of what it
     * holds.
     *
     * The initial value comes from the [CHECK_INVARIANTS_PROPERTY] system property, so that a whole
     * suite -- or a whole model tree being debugged -- can be checked without every system in it
     * being found and switched on by hand. Setting this explicitly still decides for itself.
     */
    @set:KSLControl(controlType = ControlType.BOOLEAN)
    var checkInvariants: Boolean = defaultCheckInvariants()
        set(value) {
            require(model.isNotRunning) {
                "Invariant checking cannot be switched while the model is running."
            }
            field = value
        }

    /**
     * Whether the guide path audits itself once, as each replication ends.
     *
     * On by default, and unlike [checkInvariants] it is meant to stay on. The two differ in cost by
     * the whole length of a run: the continuous check walks every zone at the end of every instant
     * the guide path took part in, while this walks them once per replication, which no model will
     * notice. What it buys is that a
     * corruption which produced plausible-looking output announces itself at the end of the
     * replication that caused it, rather than at some later replication or not at all.
     *
     * It audits what is true *while the replication is still running*, which is the state this hook
     * sees. It is emphatically not a check that everything has been tidied away: a replication may
     * legitimately end with a transporter blocked, a load aboard and a queue full of work. What must
     * hold is that the model's account of that state is self-consistent.
     */
    @set:KSLControl(controlType = ControlType.BOOLEAN)
    var auditAtReplicationEnd: Boolean = true

    /**
     * Whether the wait-for graph is walked when a transporter blocks.
     *
     * On by default. A guide path that deadlocks and says nothing is the failure mode the whole
     * subsystem exists to improve on, so the cost is accepted: the walk happens only when a
     * transporter blocks, which in a well-designed network is rare, and it is proportional to the
     * fleet rather than to the number of events.
     *
     * Turning it off buys throughput and gives up the promise that a deadlock is reported. A run that
     * then deadlocks stops advancing and finishes normally, with nothing but the end-of-replication warning to say so.
     */
    @set:KSLControl(controlType = ControlType.BOOLEAN)
    var deadlockDetectionEnabled: Boolean = true
        set(value) {
            require(model.isNotRunning) {
                "Deadlock detection cannot be switched while the model is running."
            }
            field = value
        }

    /**
     * Whether an idle transporter obstructing another ends the replication instead of being warned
     * about and counted.
     *
     * Off by default, and the asymmetry with deadlock is deliberate. A cycle cannot resolve itself,
     * so it is always an error. An obstruction can: dispatching the idle transporter clears it, and
     * the condition is judged from a single instant, so raising by default would fail models that
     * are perfectly sound. Set this when a study needs the obstruction treated as a design failure
     * rather than as a warning, and expect occasional false alarms in exchange for certainty.
     */
    @set:KSLControl(controlType = ControlType.BOOLEAN)
    var strictObstructionPolicy: Boolean = false
        set(value) {
            require(model.isNotRunning) {
                "The obstruction policy cannot be changed while the model is running."
            }
            field = value
        }

    /**
     * What a circular wait does: raise, ending the run (the default), or end only the replication in
     * which it formed.
     *
     * Choosing [GuidedPathDeadlockPolicy.END_REPLICATION] adds the response `TimeToDeadlock`
     * ([timeToDeadlock]), and choosing [GuidedPathDeadlockPolicy.THROW] again removes it. Changed only
     * while the model is not running.
     */
    var deadlockPolicy: GuidedPathDeadlockPolicy = GuidedPathDeadlockPolicy.THROW
        set(value) {
            require(model.isNotRunning) {
                "The deadlock policy cannot be changed while the model is running."
            }
            field = value
            if (value == GuidedPathDeadlockPolicy.END_REPLICATION && myTimeToDeadlock == null) {
                myTimeToDeadlock = Response(this, name = timeToDeadlockName)
            } else if (value == GuidedPathDeadlockPolicy.THROW) {
                myTimeToDeadlock?.let { discard(listOf(it)) }
                myTimeToDeadlock = null
            }
        }

    /**
     * The deadlock policy by name, so a scenario or an app can change it: THROW or END_REPLICATION.
     */
    @set:KSLStringControl(
        allowedValues = ["THROW", "END_REPLICATION"],
        comment = "What a circular wait among transporters does"
    )
    var deadlockPolicyName: String
        get() = deadlockPolicy.name
        set(value) {
            deadlockPolicy = GuidedPathDeadlockPolicy.valueOf(value)
        }

    private var myTimeToDeadlock: Response? = null

    private val timeToDeadlockName: String
        get() = "${this.name}:TimeToDeadlock"

    /**
     * The names of the responses each setting creates, by the name of the control that switches them:
     * `TimeToDeadlock` under the deadlock policy END_REPLICATION, the link and intersection coverage under
     * [collectLinkStatistics], and the zone coverage under [collectZoneStatistics]. Computed from the network,
     * whether or not the responses exist now.
     */
    internal fun responseNamesBySetting(): Map<String, List<String>> = linkedMapOf(
        "deadlockPolicyName" to listOf(timeToDeadlockName),
        "collectLinkStatistics" to network.links.flatMap {
            listOf("${this.name}:${it.name}:NumZonesCovered", "${this.name}:${it.name}:Utilization")
        } + network.intersections.map { "${this.name}:${it.name}:IntersectionCovered" },
        "collectZoneStatistics" to network.zones.map { "${this.name}:${it.name}:ZoneCovered" }
    ).mapValues { (_, names) -> names.map { canonicalName(it) } } // the names the responses take, dots replaced

    /** The setting, by control name, under which the responses of [responseNamesBySetting] exist. */
    internal fun settingFor(propertyName: String, key: String): SettingCondition =
        if (propertyName == "deadlockPolicyName") SettingCondition(key, textValue = GuidedPathDeadlockPolicy.END_REPLICATION.name)
        else SettingCondition(key, numericValue = 1.0)

    // a setting excluded from the controls cannot change in a run, so its responses are not conditional
    override fun conditionalResponses(): List<ConditionalResponse> =
        responseNamesBySetting().filterKeys { hasControlNamed(it) }.flatMap { (property, names) ->
            val condition = settingFor(property, controlKeyOf(property))
            names.map { ConditionalResponse(it, listOf(condition)) }
        }

    /**
     * When the replication's deadlock formed, observed once per replication when it ends, or the
     * time the replication ended if none formed: a time measured from zero and right-censored at
     * the replication's end. Null unless [deadlockPolicy] is END_REPLICATION.
     */
    val timeToDeadlock: ResponseCIfc?
        get() = myTimeToDeadlock

    // when this replication's deadlock formed, under END_REPLICATION; NaN while none has
    private var myDeadlockTime: Double = Double.NaN

    private val myDetector: DeadlockDetector = DeadlockDetector(this)

    // ---- what the guide path costs the executive -----------------------------------------------
    //
    // A zone traversal is one event, so discretizing a layout finely to make an animation look
    // smooth buys that smoothness in events, and a modeler who picks zone size for the picture
    // rather than for the control granularity can make a model far slower without meaning to. The
    // guide says so; these two make it measurable, and their ratio is what catches the failure that
    // matters most -- a regression into repeated wake-ups, where a transporter is woken, refused,
    // and rescheduled over and over. That shows up as events per traversal climbing while the model
    // still gives the right answers.

    private val myNumZoneTraversals = Counter(this, name = "${this.name}:NumZoneTraversals")

    /** How many zones were entered, across the whole fleet. */
    val numZoneTraversals: CounterCIfc
        get() = myNumZoneTraversals

    private val myNumEventsScheduled = Counter(this, name = "${this.name}:NumEventsScheduled")

    /**
     * The counts of zone traversals and events scheduled are bookkeeping, changed thousands of times a shift and
     * drawn from by nothing on a canvas, so an animation of everything leaves them out unless they are included
     * by name.
     */
    override val notCapturedByDefault: Set<String>
        get() = setOf(myNumZoneTraversals.name, myNumEventsScheduled.name)

    /** How many events the guide path put on the calendar: traversals, rear releases, and retries. */
    val numEventsScheduled: CounterCIfc
        get() = myNumEventsScheduled

    private val myEventsPerTraversal = Response(this, name = "${this.name}:EventsPerZoneTraversal")

    /**
     * Events scheduled per zone entered, computed when the replication ends.
     *
     * One is the floor: a transporter that never waits for anything schedules a single traversal
     * for each zone it enters. Distance-based zone control adds a second event per traversal by
     * design and lands near two. Anything much above that is transporters being woken and refused,
     * which is a performance defect rather than a modelling choice.
     */
    val eventsPerZoneTraversal: ResponseCIfc
        get() = myEventsPerTraversal

    private val myNumDeadlocks = Counter(this, name = "${this.name}:NumDeadlocksDetected")

    /**
     * How many circular waits were found. At most one per replication, since finding one ends the
     * run or, under [GuidedPathDeadlockPolicy.END_REPLICATION], the replication.
     *
     * Under END_REPLICATION its average across replications is the fraction of replications that
     * deadlocked. Under THROW it is counted anyway, for the parameter sweep that catches the
     * exception and records the design point as infeasible.
     */
    val numDeadlocksDetected: CounterCIfc
        get() = myNumDeadlocks

    private val myNumObstructions = Counter(this, name = "${this.name}:NumObstructionsDetected")

    /**
     * How many times a transporter was blocked behind one that had nothing to do at that instant.
     *
     * What this measures is parking on the travel path. Zero means idle transporters clear the
     * running lines; a positive count means they do not, and each count is one journey that had to
     * wait for a parked transporter to be dispatched before it could pass. The simple AGV shop
     * takes about forty a replication when its carts are left where they stop, delivers the same
     * number of parts as when they are sent home, and pays for the difference in time in system.
     *
     * It is not a stall detector, and cannot be: the detector reads one instant and an entity may
     * seize the parked transporter the moment after. What turns a count into a stall is nothing
     * arriving to move it, and a count cannot see that. [numBlockedByIdleVehicle] is the same
     * condition measured as a duration and is the reading to put beside this one; the
     * replication-end audit is the third, naming every transporter still waiting when the horizon
     * fell. A count with a small duration beside it is congestion, and the remedy is a home base
     * on a parking spur, off the running line. A count with most of the fleet behind it, or a run
     * that ends with transporters still blocked, is a fleet that stopped, and that is the reading
     * not to believe until it is explained.
     *
     * A transporter going home or to a staging area that waits behind the idle transporter already
     * standing there is not counted: that is the queue a shared staging area forms.
     *
     * Counted rather than logged, so that the condition appears in the standard report, where an
     * analyst will see it. Each instance is logged only at debug level.
     */
    val numObstructionsDetected: CounterCIfc
        get() = myNumObstructions

    /**
     * Examines a transporter that has just become blocked, and is the only place either condition
     * is looked for.
     *
     * A cycle can only come into existence when somebody enters the blocked state, so checking
     * there is both necessary and sufficient; checking on a timer or at every event would cost in
     * proportion to the event count and find nothing extra.
     *
     * @throws GuidedPathDeadlockException when the transporter lies on a circular wait and the
     *   deadlock policy is THROW
     * @throws GuidedPathObstructionException when it is behind an idle transporter and the strict
     *   policy is set
     */
    internal fun transporterBlocked(transporter: GuidedTransporter) {
        // after a deadlock has ended the replication, the rest of the event finds nothing new
        if (!deadlockDetectionEnabled || !myDeadlockTime.isNaN()) return
        val cycle = myDetector.findCycle(transporter)
        if (cycle != null) {
            myNumDeadlocks.increment()
            if (deadlockPolicy == GuidedPathDeadlockPolicy.THROW) {
                logger.error { cycle.toString() }
                throw GuidedPathDeadlockException(cycle)
            }
            logger.warn { "Replication ${model.currentReplicationNumber} ended by a deadlock: $cycle" }
            myDeadlockTime = time
            stopReplication("deadlock on guide path (${this.name})")
            return
        }
        val obstruction = myDetector.findObstruction(transporter) ?: return
        myNumObstructions.increment()
        if (strictObstructionPolicy) {
            logger.error { obstruction.toString() }
            throw GuidedPathObstructionException(obstruction)
        }
        // Counted, and reported by the replication-end audit when it lasts; a log line for each
        // instance added nothing to those and could run to hundreds of thousands of lines.
        logger.debug { obstruction.toString() }
    }

    /**
     * True when [waiting] is going home or to a staging area and waits behind [holder], the idle
     * transporter already standing at that destination. That is the queue a shared staging area
     * forms, which is what it is for, and is not counted or reported as an obstruction.
     */
    internal fun isStagingQueueWait(waiting: GuidedTransporter, holder: GuidedTransporter): Boolean {
        if (waiting.journeyPurpose != MovePurpose.HOME) return false
        val destination = waiting.currentRoute?.destination ?: return false
        return holder.isPermanentlyStationary && holder.frontZone === destination.zone
    }

    /**
     * True when [transporter] is waiting in a staging queue: going home or to a staging area, behind
     * either the idle transporter at that destination or another transporter queueing for it. The
     * transporter in the way is the one holding the zone awaited or, for a wait at a spur's mouth,
     * the one that has reserved the spur.
     */
    internal fun isInStagingQueue(
        transporter: GuidedTransporter,
        seen: MutableSet<GuidedTransporter> = mutableSetOf()
    ): Boolean {
        if (!seen.add(transporter)) return false
        if (transporter.journeyPurpose != MovePurpose.HOME) return false
        val destination = transporter.currentRoute?.destination ?: return false
        val holder = transporter.awaitedLink?.spurReservation
            ?: transporter.awaitedZone?.holder as? GuidedTransporter
            ?: return false
        if (isStagingQueueWait(transporter, holder)) return true
        return holder.transporterState == TransporterState.BLOCKED &&
                holder.currentRoute?.destination === destination &&
                isInStagingQueue(holder, seen)
    }

    /**
     * Re-counts the fleet when a transporter that another is blocked behind is allocated or released:
     * whether it is parked for good, and so whether those behind it are a staging queue, has changed,
     * though nothing moved.
     */
    internal fun busyChanged(transporter: GuidedTransporter) {
        val behind = myTransporters.any {
            it.transporterState == TransporterState.BLOCKED &&
                    (it.awaitedZone?.holder === transporter || it.awaitedLink?.spurReservation === transporter)
        }
        if (behind) refreshFleetCounts()
    }

    private val myNumMoving = TWResponse(this, name = "${this.name}:NumTransportersMoving")

    /** How many transporters are travelling. */
    val numTransportersMoving: TWResponseCIfc
        get() = myNumMoving

    private val myNumBlocked = TWResponse(this, name = "${this.name}:NumTransportersBlocked")

    /**
     * How many transporters cannot claim the space ahead of them, not counting those queued for a
     * staging area, which count as idle.
     */
    val numTransportersBlocked: TWResponseCIfc
        get() = myNumBlocked

    private val myNumIdle = TWResponse(this, name = "${this.name}:NumTransportersIdle")

    /** How many transporters are standing still with nothing to do. */
    val numTransportersIdle: TWResponseCIfc
        get() = myNumIdle

    private val myZoneUtilization = TWResponse(this, name = "${this.name}:ZoneUtilization")

    /** The fraction of the guide path's zones that are covered by a transporter. */
    val zoneUtilization: TWResponseCIfc
        get() = myZoneUtilization

    // ---- opt-in detail statistics -------------------------------------------------------------
    //
    // A guide path of a thousand zones would register a thousand time-weighted responses if
    // occupancy were collected automatically, and every report and every output-database table
    // would carry them whether or not anyone asked. So the detail is off unless requested, while
    // the system-level aggregates above -- which are O(1) in network size and answer the first
    // question anybody asks about congestion -- are always there.
    //
    // Both flags are settable up to the moment the model runs, and either direction takes effect
    // immediately: switching one on registers its responses, switching it off removes them. That
    // works because the model only refuses to add or remove a model element while it is *running*,
    // so everything either flag does is legal right up to the first replication. Turning the detail
    // off therefore genuinely shrinks the report rather than merely stopping the numbers being
    // updated, which matters -- a response left registered but never written would appear in every
    // report and every database table with nothing in it, which is worse than either honest answer.

    private var myLinkCoverage: Map<Link, TWResponse> = emptyMap()
    private var myLinkUtilization: Map<Link, Response> = emptyMap()
    private var myIntersectionCoverage: Map<GuidedPathNetwork.Intersection, TWResponse> = emptyMap()
    private var myZoneCoverage: Map<Zone, TWResponse> = emptyMap()

    /**
     * Whether coverage is collected for each link and each intersection.
     *
     * Settable until the model runs. Setting it registers or removes the responses there and then,
     * so the flag and the report always agree.
     */
    @set:KSLControl(controlType = ControlType.BOOLEAN)
    var collectLinkStatistics: Boolean = false
        set(value) {
            require(model.isNotRunning) {
                "Link statistics cannot be switched while the model is running."
            }
            if (value == field) return
            if (value) {
                myLinkCoverage = network.links.associateWith {
                    TWResponse(this, name = "${this.name}:${it.name}:NumZonesCovered")
                }
                myLinkUtilization = network.links.associateWith {
                    Response(this, name = "${this.name}:${it.name}:Utilization")
                }
                // Named for the tier rather than just for the place. An intersection *is* a zone,
                // so with both flags on it would otherwise be registered twice under one name and
                // the model would refuse to build -- which is exactly what happened the first time
                // the two tiers were switched on together.
                myIntersectionCoverage = network.intersections.associateWith {
                    TWResponse(this, name = "${this.name}:${it.name}:IntersectionCovered")
                }
            } else {
                discard(myLinkCoverage.values)
                discard(myLinkUtilization.values)
                discard(myIntersectionCoverage.values)
                myLinkCoverage = emptyMap()
                myLinkUtilization = emptyMap()
                myIntersectionCoverage = emptyMap()
            }
            field = value
        }

    /**
     * Whether coverage is collected for every individual zone.
     *
     * The finest tier and the most expensive: one response per zone. Settable until the model runs,
     * in either direction, as [collectLinkStatistics] is.
     */
    @set:KSLControl(controlType = ControlType.BOOLEAN)
    var collectZoneStatistics: Boolean = false
        set(value) {
            require(model.isNotRunning) {
                "Zone statistics cannot be switched while the model is running."
            }
            if (value == field) return
            if (value) {
                myZoneCoverage = network.zones.associateWith {
                    TWResponse(this, name = "${this.name}:${it.name}:ZoneCovered")
                }
            } else {
                discard(myZoneCoverage.values)
                myZoneCoverage = emptyMap()
            }
            field = value
        }

    /**
     * Takes responses back out of the model, so that switching a tier off shrinks the report
     * instead of leaving empty columns in it. The name each held becomes free again, which is what
     * lets a tier be switched off and on again.
     */
    private fun discard(responses: Collection<ModelElement>) {
        for (response in responses) {
            model.removeFromModel(response)
        }
    }

    init {
        // Applied through the setters, so that constructing with a flag and setting it afterwards
        // go down exactly the same path and cannot drift apart.
        this.collectLinkStatistics = collectLinkStatistics
        this.collectZoneStatistics = collectZoneStatistics
    }

    /** Zones of each link covered by a transporter, when link statistics were asked for. */
    val linkCoverage: Map<Link, TWResponseCIfc>
        get() = myLinkCoverage

    /**
     * The fraction of each link's zones covered over the replication, computed when the replication
     * ends in the same way a conveyor computes its cell utilization.
     */
    val linkUtilization: Map<Link, ResponseCIfc>
        get() = myLinkUtilization

    /** Whether each intersection was covered, when link statistics were asked for. */
    val intersectionCoverage: Map<GuidedPathNetwork.Intersection, TWResponseCIfc>
        get() = myIntersectionCoverage

    /** Whether each individual zone was covered, when zone statistics were asked for. */
    val zoneCoverage: Map<Zone, TWResponseCIfc>
        get() = myZoneCoverage

    // ---- what each completed transport cost ----------------------------------------------------
    //
    // These are returned to the process in a GuidedTransportResult as well as accumulated here. The
    // duplication is deliberate: a modeler who wants per-entity outcomes gets them without
    // attaching an observer, and one who wants the fleet-level summary gets it without writing any
    // collection code at all.
    //
    // The first two are named for the INTERVAL they measure and not for the vehicle's state during
    // it. An approach includes time the vehicle spent blocked and time it spent disengaging from a
    // repositioning move, neither of which is "moving empty"; and a vehicle carrying one load while
    // going to collect another is moving loaded throughout its approach to the second. The state
    // question is answered instead by the vehicle's own `fracTimeMovingEmpty` and
    // `fracTimeTransporting`, which are time-weighted and mean exactly what they say at every
    // capacity. These two answer the protocol question, and always can.

    // ---- work in flight when the horizon fell --------------------------------------------------
    //
    // The passive counterparts of the fleet subsystem's three truncation responses, and named to be
    // read beside them. On one shop modelled both ways they agree term for term, which is worth
    // knowing because it is the only way to tell truncation apart from a difference between the
    // paradigms:
    //
    //   passive                                active
    //   NumTransportsNeverStarted          =   NumTasksNeverAssigned
    //   NumTransportsUnfinished            =   NumAssignmentsStillOpen
    //   the two of them summed             =   NumEntitiesNeverResumed
    //
    // There are deliberately two rows here and not three. The fleet subsystem reports the total as
    // well, but it may not be reported *here* under that name: `StatisticNamingTest` holds the two
    // subsystems' own row names disjoint, because a quantity both paradigms report belongs to the
    // layer they share and a label carried by both separately is two measurements wearing one name.
    // The total is the sum of the two rows beside it, so nothing is lost by leaving it out -- and a
    // derived row that a reader can add up is not worth a name it would have to fight for.
    //
    // A terminating run that does not drain always leaves some, so these are observations about the
    // horizon rather than symptoms. What they are for is deciding whether a run was long enough:
    // a figure that is a rounding error against throughput is truncation, and one that is not says
    // the averages describe a smaller problem than the one posed.

    /**
     * Entities still waiting for a transporter when the replication ended, over every pool on this
     * guide path. They never started a journey, so nothing about them is in any journey statistic.
     */
    private val myNumTransportsNeverStarted =
        Response(this, name = "${this.name}:NumTransportsNeverStarted")
    val numTransportsNeverStarted: ResponseCIfc
        get() = myNumTransportsNeverStarted

    /**
     * Entities part-way through a journey when the replication ended: waiting for a transporter to
     * arrive, riding one, or driving one. The passive analogue of an assignment left open, and the
     * reason a run that looks like it ran out of work can be told from one that was cut off.
     */
    private val myNumTransportsUnfinished =
        Response(this, name = "${this.name}:NumTransportsUnfinished")
    val numTransportsUnfinished: ResponseCIfc
        get() = myNumTransportsUnfinished

    private val myApproachTime = Response(this, name = "${this.name}:ApproachTime")

    /**
     * Per delivered load: from the transporter being committed to it until the load is aboard,
     * excluding the loading delay.
     *
     * A protocol interval, not a physical state. Whether the vehicle was empty during it is a
     * separate question, answered by [GuidedTransporter.fracTimeMovingEmpty].
     */
    val approachTime: ResponseCIfc
        get() = myApproachTime

    private val myRideTime = Response(this, name = "${this.name}:RideTime")

    /**
     * Per delivered load: from the load being aboard until it is set down, excluding the unloading
     * delay.
     *
     * A protocol interval, as [approachTime] is. A vehicle may be carrying other loads throughout,
     * and this figure is about this one.
     */
    val rideTime: ResponseCIfc
        get() = myRideTime

    private val myTransportBlockedTime = Response(this, name = "${this.name}:TransportBlockedTime")

    /**
     * How much of a transport was spent unable to claim the space ahead. The quantity a free-path
     * model cannot produce at all, which is why it is reported per transport and not only as a
     * fraction of each transporter's time.
     */
    val transportBlockedTime: ResponseCIfc
        get() = myTransportBlockedTime

    private val myZonesTraversed = Response(this, name = "${this.name}:ZonesTraversedPerTransport")

    /** How many zones a loaded transporter crossed. */
    val zonesTraversedPerTransport: ResponseCIfc
        get() = myZonesTraversed

    private val myRouteLength = Response(this, name = "${this.name}:RouteLengthPerTransport")

    /** How far a loaded transporter travelled. */
    val routeLengthPerTransport: ResponseCIfc
        get() = myRouteLength

    /**
     * Records what one completed carry cost the guide path, whichever paradigm drove it.
     *
     * Deliberately takes five numbers rather than a `GuidedTransportResult`. These five are
     * properties of *one load's journey* -- how long it waited to be collected, how long it rode, how
     * much of that it spent unable to claim the space ahead, and how far over how many zones -- and
     * the traversal is the one thing both paradigms genuinely share. Taking the passive protocol's
     * result type here would make the active subsystem depend on a type belonging to the paradigm it
     * is an alternative to, in order to report a figure about the layer underneath both. So the seam
     * is paradigm-neutral and each caller assembles its own numbers.
     *
     * `transportTime` is **not** among them, and that is not an oversight. The two paradigms mean
     * different things by it -- request to set-down on one side, aboard to set-down on the other --
     * so each publishes its own, and one row that meant two things would be worse than two rows.
     */
    internal fun collectCarry(
        approachTime: Double,
        rideTime: Double,
        blockedTime: Double,
        zonesTraversed: Int,
        routeLength: Double
    ) {
        myApproachTime.value = approachTime
        myRideTime.value = rideTime
        myTransportBlockedTime.value = blockedTime
        myZonesTraversed.value = zonesTraversed.toDouble()
        myRouteLength.value = routeLength
    }

    // ---- animation -----------------------------------------------------------------------------

    private val myAnimationEmitter = GuidedPathAnimationEmitter(this)

    /** Emits a transporter's state change, doing nothing when no animation sink is active. */
    internal fun emitTransporterState(transporter: GuidedTransporter, state: TransporterState) {
        myAnimationEmitter.emitTransporterState(transporter, state)
    }

    /**
     * Re-states this guide path for an animation window that opens mid-run: the definition, each
     * transporter's position, state and loads, and every closure currently reserved or held. The
     * live definition fires only at replication start, which a window drops.
     */
    internal fun emitAnimationSnapshot() {
        myAnimationEmitter.beginReplication()
        myAnimationEmitter.ensureGuidedPathDefined()
        for (transporter in myTransporters) {
            transporter.frontZone?.let { myAnimationEmitter.emitTransporterMoved(transporter, it) }
            myAnimationEmitter.emitTransporterState(transporter, transporter.transporterState)
            for (load in transporter.manifest) myAnimationEmitter.emitLoadChange(transporter, load, boarded = true)
        }
        for (request in myZoneRequests.values) myAnimationEmitter.emitClosureChanged(request, "RESERVED")
        for (allocation in myZoneAllocations.values) {
            myAnimationEmitter.emitClosureChanged(allocation.request, "RESERVED")
            myAnimationEmitter.emitClosureChanged(allocation.request, "HELD")
        }
    }

    /** Emits a load going aboard or being set down, doing nothing when no animation sink is active. */
    internal fun emitLoadChange(transporter: GuidedTransporter, load: ksl.modeling.entity.ProcessModel.Entity, boarded: Boolean) {
        myAnimationEmitter.emitLoadChange(transporter, load, boarded)
    }

    /** Emits a transporter's arrival in a zone, doing nothing when no animation sink is active. */
    internal fun emitTransporterMoved(transporter: GuidedTransporter, zone: Zone) {
        myAnimationEmitter.emitTransporterMoved(transporter, zone)
    }

    /** Records that a transporter entered a zone while travelling. */
    internal fun countZoneTraversal() {
        myNumZoneTraversals.increment()
    }

    // ---- the three movement queues -------------------------------------------------------------
    //
    // A journey spans many events, so whoever is waiting on one cannot simply be delayed for it:
    // they are held here for the whole journey and woken when the transporter announces that it has
    // arrived. Three queues rather than one, split by *what the wait is*, which is the division
    // `Conveyor` makes between accessing, riding and exiting for the same reason: a single queue
    // holding three unrelated kinds of waiter can be told apart only by reading a suspension name
    // out of a trace, and its size answers no question anybody asks.
    //
    // All three report nothing, for the reason in `statisticalReportingForHoldQueues`.

    private val myAwaitingPickupHoldQ = HoldQueue(this, "${this.name}:AwaitingPickupHoldQ")

    /** Entities standing where they are while a transporter travels to collect them. */
    val awaitingPickupHoldQ: QueueCIfc<ProcessModel.Entity>
        get() = myAwaitingPickupHoldQ

    private val myRidingHoldQ = HoldQueue(this, "${this.name}:RidingHoldQ")

    /** Entities aboard a transporter that is carrying them. */
    val ridingHoldQ: QueueCIfc<ProcessModel.Entity>
        get() = myRidingHoldQ

    private val myDrivingHoldQ = HoldQueue(this, "${this.name}:DrivingHoldQ")

    /**
     * Entities waiting on a transporter they are *driving* rather than riding.
     *
     * Empty under the passive paradigm, where nobody drives: a transporter fetches and carries on
     * an entity's behalf and the entity is in one of the two queues above. It is the active
     * paradigm's vehicle agents that wait here, for their own body to finish a leg -- including a
     * leg with nothing aboard, which is a wait neither of the other two describes.
     */
    val drivingHoldQ: QueueCIfc<ProcessModel.Entity>
        get() = myDrivingHoldQ

    init {
        statisticalReportingForHoldQueues(false)
    }

    /**
     * Switches reporting for the three movement queues. **Off by default.**
     *
     * A hold queue is how a suspended entity is found again; it is not a waiting line, and letting
     * it double as the statistic conflates a mechanism with a measurement. Left on, `RidingHoldQ`
     * would put a row on the report whose "time in queue" is the mean length of a loaded move and
     * whose "number in queue" is a count of moving carts -- read by anybody scanning the report as
     * a line of entities waiting for something. Both quantities are already reported properly and
     * separately, by [approachTime] and [rideTime], which is what a modeller should read.
     *
     * `Conveyor` makes the same call for the same three-way split, and turning these on is for
     * debugging a model that has stopped moving, not for analysis.
     *
     * @param option true means the three movement queues appear on the summary report
     */
    fun statisticalReportingForHoldQueues(option: Boolean) {
        for (q in listOf(myAwaitingPickupHoldQ, myRidingHoldQ, myDrivingHoldQ)) {
            q.waitTimeStatOption = option
            q.defaultReportingOption = option
        }
    }

    /** Which movement queue a waiter belongs in, and therefore what its wait is called. */
    internal fun holdQueueFor(wait: MovementWait): HoldQueue = when (wait) {
        MovementWait.AWAITING_PICKUP -> myAwaitingPickupHoldQ
        MovementWait.RIDING -> myRidingHoldQ
        MovementWait.DRIVING -> myDrivingHoldQ
    }

    internal fun addTransporter(transporter: GuidedTransporter) {
        require(model.isNotRunning) {
            "A transporter cannot be added while the model is running."
        }
        myTransporters.add(transporter)
    }

    /** Takes out a transporter removed from the model, so that it is no longer placed, counted or reported. */
    internal fun removeTransporter(transporter: GuidedTransporter) {
        myTransporters.removeIf { it === transporter }
    }

    /**
     * Wakes whoever was waiting on a transporter's journey.
     *
     * Called by the transporter itself when it arrives, rather than through a listener registered
     * from here. Registering one during `addTransporter` would mean reaching back into a
     * transporter that is still running its own constructor, whose properties are not all in place
     * yet -- an initialisation order that happens to work only while the declarations stay in the
     * order they are in today.
     */
    internal fun transporterArrived(transporter: GuidedTransporter) {
        val wait = transporter.journeyWait ?: return
        transporter.journeyWait = null
        if (wait.waiter.myJourney === transporter) wait.waiter.myJourney = null
        wait.queue.removeAndResume(wait.waiter)
    }

    /**
     * Wakes whoever was driving a journey that a movement gate stopped part way.
     *
     * The same resumption as an arrival, and deliberately not the same thing: the transporter is
     * halted on a zone that is not where it was going, still holding its zones and keeping its
     * route. Whoever was driving has to be told so that it can decide what to do -- resume the
     * journey with [resumeHaltedTransporter], or send the transporter somewhere else -- which is why
     * this exists at all, and why a gate that refuses is not the same as a transporter that vanishes.
     *
     * A waiter woken this way must not assume it has arrived. [GuidedTransporter.isHalted] is what
     * distinguishes the two, and it stays set until the transporter is resumed or given a new move.
     *
     * Only a driver is woken. An entity riding the transporter or waiting for it to collect it is
     * not driving and can decide nothing about the halt, so it goes on waiting, and the arrival after
     * [resumeHaltedTransporter] wakes it as any arrival does. A fleet vehicle halted by one of the
     * modeler's gates wakes nobody: its agent goes on waiting, and the fleet withdraws the vehicle
     * from work until `FleetVehicle.resumeHalted` is called.
     */
    internal fun transporterInterrupted(transporter: GuidedTransporter) {
        // a fleet vehicle halted by a modeler's gate: its agent goes on waiting, and the fleet withdraws it
        val owner = transporter.fleetOwner
        if (owner != null && transporter.isHaltedByModelerGate) {
            owner.gateHaltStarted()
            return
        }
        val wait = transporter.journeyWait ?: return
        // a rider, or an entity awaiting its pickup, goes on waiting
        if (wait.kind != MovementWait.DRIVING) return
        transporter.journeyWait = null
        if (wait.waiter.myJourney === transporter) wait.waiter.myJourney = null
        wait.queue.removeAndResume(wait.waiter)
    }

    /**
     * What holds a zone on [transporter]'s remaining route within [withinDistance] of its leading edge: other
     * transporters, crossings, closures and crowds, nearest first, each reported once at its nearest zone.
     *
     * The walk follows the route under way, from the zone being claimed when there is one, else from the route's next
     * zone, and measures along it in the zones' own lengths: a transporter standing still measures from the end of
     * its front zone, and one part way into a zone from how far its leading edge has gone into it. A holder counts
     * when it covers a zone of the route or has only claimed it; a vehicle on another link that will merge in later
     * is not ahead yet. While a redirection is pending the walk follows the route under way, which the transporter
     * keeps until its next zone boundary. A transporter with no route, idle, has nothing ahead; a halted or blocked
     * one keeps its route and gets an answer.
     *
     * @throws IllegalArgumentException for a transporter of another guide path, or a negative or NaN distance
     */
    fun holdersAhead(transporter: GuidedTransporter, withinDistance: Double): List<HolderAhead> {
        require(transporter.system === this) {
            "Transporter (${transporter.name}) is not on guide path (${this.name})."
        }
        require(!withinDistance.isNaN() && withinDistance >= 0.0) {
            "holdersAhead of transporter (${transporter.name}) was given a distance of $withinDistance; a distance must be >= 0.0."
        }
        val route = transporter.currentRoute ?: return emptyList()
        val claimed = transporter.claimedZone
        // the route's next zone is the one being claimed, while one is
        val zones = route.remainingZones
        val found = mutableListOf<HolderAhead>()
        val seen = mutableSetOf<ZoneHolderIfc>()
        // After a reversal the leading edge is ahead of the zones by the length credit still owed to the
        // zones beyond the claimed one, which has already had its share.
        val credit = transporter.lengthCreditRemaining
        // the start of the first zone, measured from the leading edge
        var start = if (claimed != null) -transporter.distanceIntoClaimedZone() else -credit
        var owed = if (claimed != null) credit else 0.0
        for (zone in zones) {
            if (start > withinDistance) break
            val holder = zone.holder
            if (holder != null && holder !== transporter && seen.add(holder)) {
                found.add(HolderAhead(holder, zone, maxOf(0.0, start)))
            }
            start += zone.length - owed
            owed = 0.0
        }
        return found
    }

    /** The transporters among [holdersAhead], nearest first. */
    fun transportersAhead(transporter: GuidedTransporter, withinDistance: Double): List<HolderAhead> =
        holdersAhead(transporter, withinDistance).filter { it.holder is GuidedTransporter }

    /**
     * How far along [transporter]'s remaining route the nearest other transporter holding a zone of it is, measured
     * as [holdersAhead] measures, or `Double.POSITIVE_INFINITY` when none holds a zone of the route.
     */
    fun distanceToTransporterAhead(transporter: GuidedTransporter): Double =
        transportersAhead(transporter, Double.MAX_VALUE).firstOrNull()?.distance ?: Double.POSITIVE_INFINITY

    /**
     * The transporters standing still right now because this one is in their way.
     *
     * Answered exactly rather than guessed: a blocked transporter records the zone or the link it is
     * waiting for, so being in the way is a fact about what this transporter holds, not an inference
     * from where it happens to be.
     *
     * What it is for is a policy that has to decide whether a stopped vehicle is worth moving. A
     * vehicle broken down on a spur nobody uses can be repaired where it stands; the same vehicle
     * across a main aisle cannot, and this is the difference between the two.
     */
    fun transportersHeldUpBy(transporter: GuidedTransporter): List<GuidedTransporter> {
        val held = transporter.heldZones
        if (held.isEmpty()) return emptyList()
        val heldLinks = held.filterIsInstance<LinkZone>().map { it.link }.toSet()
        return myTransporters.filter { other ->
            other !== transporter && other.transporterState == TransporterState.BLOCKED &&
                    (other.awaitedZone?.let { it in held } == true ||
                            other.awaitedLink?.let { it in heldLinks } == true)
        }
    }

    /**
     * Starts a transporter that a [TransporterMovementGateIfc] halted at a zone boundary, along the
     * route it kept.
     *
     * Nothing else will: a halted transporter has nothing scheduled, which is the point of halting
     * rather than blocking. A driver was woken by the halt, though a fleet vehicle's agent was not; an
     * entity riding it, or waiting for it to arrive and collect it, is still waiting, and the arrival
     * this journey reaches wakes it.
     * Whatever refused it passage is what decides it may go on, and this is how it says so. The
     * gates are asked again at the next boundary. Harmless on a transporter that is not halted.
     *
     * @throws IllegalStateException while a speed policy, movement listener or movement gate runs
     *   (`Model.isInMovementCallback` is the check), and unless the replication has started
     *   (`Model.hasReplicationStarted` is the check)
     */
    fun resumeHaltedTransporter(transporter: GuidedTransporter) {
        model.requireNotInMovementCallback("resumeHaltedTransporter of guide path $name")
        model.requireReplicationStarted("resumeHaltedTransporter of guide path $name")
        require(transporter.system === this) {
            "Transporter (${transporter.name}) is not on guide path (${this.name})."
        }
        auditFinishedInstant()
        engine.resumeHalted(transporter)
    }

    /**
     * Sets a transporter travelling and returns whether it actually has to go anywhere.
     *
     * Returning the queue rather than a flag is what keeps the two ends of a wait in agreement.
     * The caller has to be told whether to suspend at all, and it also has to suspend in the queue
     * this journey will be resumed from; making that one answer means a caller cannot suspend in
     * one queue while the arrival wakes it from another.
     *
     * @param waiter who to suspend for the journey: the entity being fetched or carried under the
     *   passive paradigm, and the vehicle's own agent under the active one
     * @param wait what kind of wait it is, which decides the queue
     * @return the queue to suspend the waiter in, or null when the transporter was already there
     */
    internal fun beginJourney(
        transporter: GuidedTransporter,
        destinationName: String,
        purpose: MovePurpose,
        waiter: ProcessModel.Entity,
        wait: MovementWait
    ): HoldQueue? {
        // first, so that nothing is re-routed before it throws
        check(!transporter.isOnRequestJourney || transporter.journeyWait?.waiter === waiter) {
            "Transporter (${transporter.name}) is carrying or fetching (${transporter.journeyWait?.waiter?.name}) " +
                    "and cannot be given a journey for (${waiter.name}) until that one ends. " +
                    "Check isOnRequestJourney first."
        }
        if (!startMove(transporter, destinationName, purpose)) return null
        val queue = holdQueueFor(wait)
        // a waiter this journey replaces no longer waits on this transporter
        transporter.journeyWait?.waiter?.let { if (it !== waiter && it.myJourney === transporter) it.myJourney = null }
        transporter.journeyWait = JourneyWait(waiter, queue, wait)
        waiter.myJourney = transporter
        return queue
    }

    /**
     * Turns a declared placement into the zones a transporter covers, rear first.
     *
     * A transporter longer than one zone extends backwards from where it is placed, because the
     * zone named is where its front is. Backwards means against the direction of travel on the
     * link, so a transporter placed on a link is ready to move forward off it.
     */
    internal fun resolvePlacement(
        transporter: GuidedTransporter,
        placement: TransporterPlacement
    ): List<Zone> = when (placement) {
        is TransporterPlacement.At -> {
            val intersection = network.location(placement.locationName)
                ?: throw GuidedPathNetworkException(
                    "Transporter (${transporter.name}) is placed at (${placement.locationName}), " +
                            "which is neither an intersection nor a station alias of network " +
                            "${network.name}."
                )
            if (transporter.lengthInZones > 1) {
                throw GuidedPathNetworkException.multiZoneTransporterAtIntersection(
                    transporter.name, transporter.lengthInZones, intersection.name
                )
            }
            listOf(intersection.zone)
        }

        is TransporterPlacement.OnZone -> {
            val zone = network.zone(placement.zoneName)
                ?: throw GuidedPathNetworkException(
                    "Transporter (${transporter.name}) is placed on zone (${placement.zoneName}), " +
                            "which network ${network.name} does not have."
                )
            when (zone) {
                is IntersectionZone -> {
                    if (transporter.lengthInZones > 1) {
                        throw GuidedPathNetworkException.multiZoneTransporterAtIntersection(
                            transporter.name, transporter.lengthInZones, zone.intersection.name
                        )
                    }
                    listOf(zone)
                }

                is LinkZone -> {
                    val link = zone.link
                    if (transporter.lengthInZones > link.numZones) {
                        throw GuidedPathNetworkException.transporterTooLongForPlacement(
                            transporter.name, transporter.lengthInZones, link.name, link.numZones
                        )
                    }
                    val front = zone.positionOnLink
                    if (front < transporter.lengthInZones) {
                        throw GuidedPathNetworkException(
                            "Transporter (${transporter.name}) covers ${transporter.lengthInZones} " +
                                    "zones and was placed with its front at (${zone.name}), which is " +
                                    "only position $front along link (${link.name}). Its rear would " +
                                    "hang off the start of the link. Place its front further along."
                        )
                    }
                    (front - transporter.lengthInZones until front).map { link.zones[it] }
                }
            }
        }
    }

    /** Where a transporter is, expressed as a location the rest of the library understands. */
    internal fun locationOf(transporter: GuidedTransporter): LocationIfc {
        val front = transporter.frontZone
        return when (front) {
            is IntersectionZone -> front.intersection
            is LinkZone -> front.link.endIntersection
            null -> network.defaultLocation
        }
    }

    /**
     * Starts a transporter travelling toward a destination.
     *
     * @return true when a movement was started, false when it is already there
     */
    internal fun startMove(
        transporter: GuidedTransporter,
        destinationName: String,
        purpose: MovePurpose
    ): Boolean {
        model.requireNotInMovementCallback("A move of transporter ${transporter.name} on guide path $name")
        model.requireReplicationStarted("A move of transporter ${transporter.name} on guide path $name")
        val destination = network.requireLocation(destinationName)
        // A transporter given somewhere new to go is no longer halted, whatever stopped it before.
        // Clearing it here rather than at each call site is what keeps the flag meaning one thing:
        // stopped at a boundary with nothing scheduled and nowhere it is going.
        val wasHalted = transporter.isHalted
        transporter.clearHalt()
        if (wasHalted && transporter.hasMovementListeners) transporter.tellMovement { it.resumed(transporter) }
        auditFinishedInstant()
        return engine.startMove(transporter, destination, purpose)
    }

    /**
     * Keeps the fleet-level counts current. Called whenever a transporter changes what it is doing.
     *
     * On the hot path, and by a wide margin the hottest thing in the subsystem: the movement engine
     * calls it at seven points, among them the completion of every zone traversal. So what it does
     * *not* do matters as much as what it does.
     *
     * It does not walk the zones. How many zones are covered is the number this needs, and it is
     * asked of the transporters rather than of the network -- a loop over a fleet of twenty instead
     * of a loop over four hundred zones, folded into the loop that was being run anyway. The two
     * are the same number, and not by coincidence: `checkCoverageIsConserved` exists to assert
     * exactly that equality, continuously under the test suite and once per replication everywhere
     * else. This is that invariant being spent rather than merely checked.
     *
     * The zones are walked only when somebody asked for per-zone, per-intersection or per-link
     * detail, which is off by default. Walking them unconditionally to maintain one ratio cost
     * roughly half of the reference benchmark's entire runtime.
     */
    internal fun refreshFleetCounts() {
        var moving = 0
        var blocked = 0
        var idle = 0
        var covered = 0
        var byVehicle = 0
        var byOccupier = 0
        var byPopulation = 0
        var byIdleVehicle = 0
        for (t in myTransporters) {
            // Reclassified on every refresh, so a staging wait follows its queue: a cart behind a
            // leader still driving in is blocked until the leader parks, and blocked again once the
            // parked cart is sent away and until the zone frees.
            if (t.transporterState == TransporterState.BLOCKED) t.isInStagingWait = isInStagingQueue(t)
            when {
                t.transporterState == TransporterState.BLOCKED && t.isInStagingWait -> idle++

                t.transporterState == TransporterState.BLOCKED -> {
                    blocked++
                    // Which of the three things now in a vehicle's way is in this one's. Bucketed
                    // here because this loop is running anyway and each transporter already records
                    // what it awaits; a transporter held up by a link is held up by the vehicles on
                    // it, so it counts as the first.
                    //
                    // The vehicle bucket is split again by whether what is in the way has anything
                    // to do, which is the difference between a queue and a fleet that has stopped.
                    // Both tests are field reads on an object already in hand, which is what keeps
                    // them in this loop: a general two-way link would have to be scanned instead,
                    // and scanning is the cost this method is written to avoid.
                    val zone = t.awaitedZone
                    val link = t.awaitedLink
                    val holder = zone?.holder
                    when {
                        link != null -> {
                            byVehicle++
                            if (link.spurReservation?.isPermanentlyStationary == true) {
                                byIdleVehicle++
                            }
                        }
                        zone == null -> Unit
                        holder is GuidedTransporter -> {
                            byVehicle++
                            if (holder.isPermanentlyStationary && !isStagingQueueWait(t, holder)) byIdleVehicle++
                        }
                        holder != null -> byOccupier++
                        zone.numPresent > 0 -> byPopulation++
                        else -> byOccupier++   // promised to an occupier, still draining
                    }
                }

                t.isMoving -> moving++
                else -> idle++
            }
            covered += t.coveredZones.size
        }
        // Assigned only when they change. This runs after every transporter event, and a count that is
        // reassigned its own value adds nothing to its time-weighted average, minimum or maximum, but
        // still records an observation, notifies observers and emits: eight of each per event, which
        // was most of an animated vehicle model's trace.
        myNumMoving.assignIfChanged(moving.toDouble())
        myNumBlocked.assignIfChanged(blocked.toDouble())
        myNumIdle.assignIfChanged(idle.toDouble())
        myNumBlockedByVehicle.assignIfChanged(byVehicle.toDouble())
        myNumBlockedByOccupier.assignIfChanged(byOccupier.toDouble())
        myNumBlockedByPopulation.assignIfChanged(byPopulation.toDouble())
        myNumBlockedByIdleVehicle.assignIfChanged(byIdleVehicle.toDouble())
        myZoneUtilization.assignIfChanged(covered.toDouble() / network.zones.size)
        if (collectZoneStatistics || collectLinkStatistics) {
            refreshZoneDetail()
        }
    }

    /**
     * Writes the per-zone, per-intersection and per-link coverage responses.
     *
     * Separate from [refreshFleetCounts] so that the walk it needs is paid for only by the models
     * that asked for the detail. One walk serves all three, so having asked for any of them costs
     * the map lookups and nothing more.
     */
    private fun refreshZoneDetail() {
        val perLink = if (collectLinkStatistics) HashMap<Link, Int>(network.links.size) else null
        for (z in network.zones) {
            val isCovered = z.isCovered
            myZoneCoverage[z]?.assignIfChanged(if (isCovered) 1.0 else 0.0)
            when (z) {
                is LinkZone -> if (perLink != null && isCovered) {
                    perLink[z.link] = (perLink[z.link] ?: 0) + 1
                }

                is IntersectionZone ->
                    myIntersectionCoverage[z.intersection]?.assignIfChanged(if (isCovered) 1.0 else 0.0)
            }
        }
        if (perLink != null) {
            for ((link, response) in myLinkCoverage) {
                response.assignIfChanged((perLink[link] ?: 0).toDouble())
            }
        }
    }

    // ---- event scheduling ---------------------------------------------------------------------
    //
    // The engine decides what happens and when; the scheduling lives here because a model element
    // is what the executive will accept events from. Each transporter has at most one traversal in
    // flight, so a traversal event needs no bookkeeping beyond the transporter and the zone.

    private inner class TraversalAction : EventActionIfc<Pair<GuidedTransporter, Zone>> {
        override fun action(event: KSLEvent<Pair<GuidedTransporter, Zone>>) {
            auditFinishedInstant()
            val (transporter, zone) = event.message!!
            engine.endZoneTraversal(transporter, zone)
        }
    }

    private inner class ClaimRetryAction : EventActionIfc<GuidedTransporter> {
        override fun action(event: KSLEvent<GuidedTransporter>) {
            auditFinishedInstant()
            engine.retryClaim(event.message!!)
        }
    }

    private inner class RearReleaseAction : EventActionIfc<GuidedTransporter> {
        override fun action(event: KSLEvent<GuidedTransporter>) {
            auditFinishedInstant()
            engine.releaseRearAfterDistance(event.message!!)
        }
    }

    private val myTraversalAction = TraversalAction()
    private val myClaimRetryAction = ClaimRetryAction()
    private val myRearReleaseAction = RearReleaseAction()

    /**
     * Admits one occupant to a zone, or refuses because a vehicle holds it.
     *
     * The population's half of the exclusion rule of [Zone.admit]. Nothing decides *whether* to
     * admit here -- how many is too many is a modelling statement and belongs to whatever governs
     * the population -- this only reports whether the space is free of vehicles to be entered.
     *
     * @return true when the occupant is now present in the zone
     */
    internal fun admitToZone(zone: Zone, under: ZonePopulationHostIfc? = null): Boolean {
        model.requireNotInMovementCallback("admitToZone of guide path $name")
        require(zone in network.zones) {
            "Zone (${zone.name}) is not on guide path (${this.name})."
        }
        auditFinishedInstant()
        return zone.admit(under)
    }

    /**
     * Releases one occupant from a zone, and wakes a vehicle if that emptied it.
     *
     * Paired with the scheduling here rather than left to the zone, exactly as
     * `MovementEngine.releaseZone` is: the zone decides *who* should be woken, and the space is
     * what the executive accepts events from, so it does the waking. Keeping the two together in
     * one call is what stops a departure from silently leaving a vehicle waiting for a zone that
     * is now empty.
     */
    internal fun departFromZone(zone: Zone) {
        model.requireNotInMovementCallback("departFromZone of guide path $name")
        require(zone in network.zones) {
            "Zone (${zone.name}) is not on guide path (${this.name})."
        }
        auditFinishedInstant()
        handOver(zone.depart(zoneContentionRule))
    }

    /**
     * Tells whoever a zone has just been offered to that they may take it.
     *
     * The one place the two kinds of handover are told apart, and the reason `Zone` answers a
     * [ZoneHolderIfc] rather than a transporter. A woken vehicle retries a claim it was refused; a
     * granted request takes a zone that has finished draining. Both are scheduled rather than done
     * here, so that their order against everything else at that instant is explicit.
     */
    internal fun handOver(offeredTo: ZoneHolderIfc?) {
        // Nothing can be handed over once the replication has ended: there is nobody left to wake,
        // no time left to wake them in -- the executive refuses the event outright -- and the state
        // this would hand over is about to be thrown away by beforeReplication().
        //
        // This is reachable rather than theoretical. The end of a replication terminates every
        // suspended entity, and an entity terminated while holding an aisle gives that aisle back,
        // which funnels through here and finds whatever vehicle was waiting for it. Guarding the
        // one funnel rather than each of its three callers is why the funnel exists.
        if (executive.isEnded) return
        when (offeredTo) {
            null -> Unit
            is GuidedTransporter -> scheduleClaimRetry(offeredTo)
            // Anything else was offered the zone *because it holds a reservation on it*, and the
            // reservation carries the way to tell it. So there is no type switch to keep up to
            // date and no third kind of holder to enumerate; scheduleZoneGrant asserts that the
            // reservation is really there, which is the condition that makes this arm sound.
            else -> scheduleZoneGrant(offeredTo)
        }
    }

    // ---- general occupancy: a holder that is not a vehicle -------------------------------------
    //
    // The space owns these rather than the holder, and for the same reason the resource layer owns
    // allocations rather than entities: exclusivity can only be guaranteed if nothing outside can
    // mint a claim on the space. A holder asks; the space decides, records and schedules.
    //
    // Keyed on the interface rather than on a class, which is what lets the cast of holders be
    // decided at run time. A crew, a spill, a picker entity made by an arrival process -- none of
    // them can be enumerated before the run, and none of them needs to be: what a holder supplies
    // is a name and an awaited zone, and the space supplies everything else. These two maps are
    // the single owner of who is waiting and who holds, and nothing outside keeps a second copy.

    /**
     * Numbers the requests, so that the escape rule on `ZoneClosureIfc` has a strict order to work
     * with. Simulated time will not do: two closures asked for in the same instant still have to be
     * ordered, and in the case that found this they were.
     */
    private var myNextRequestSequence = 0L

    // Keyed by **identity**, not by equality, and that is a correctness matter rather than a
    // preference. A holder is whatever the model makes, and the first idiom a Kotlin modeller
    // reaches for is a data class -- at which point two genuinely different crews with the same id
    // compare equal, the second request is refused as though the first crew had asked twice, and
    // the message sends its reader looking for a release that is not missing. Identity is also what
    // the rest of the subsystem already means by "the same holder": `DeadlockDetector` walks with
    // IdentityHashMap-backed sets for exactly this reason.
    private val myZoneRequests: MutableMap<ZoneHolderIfc, ZoneRequest> =
        java.util.IdentityHashMap()
    private val myZoneAllocations: MutableMap<ZoneHolderIfc, ZoneAllocation> =
        java.util.IdentityHashMap()

    /** What this holder has asked for and not yet been given, or null. */
    fun requestFor(holder: ZoneHolderIfc): ZoneRequest? = myZoneRequests[holder]

    /** The space this holder currently holds, or null when it holds none. */
    fun allocationFor(holder: ZoneHolderIfc): ZoneAllocation? = myZoneAllocations[holder]

    /** True while space is draining for this holder. */
    fun isWaitingForZones(holder: ZoneHolderIfc): Boolean = myZoneRequests.containsKey(holder)

    /** True while this holder holds guide-path space. */
    fun isHoldingZones(holder: ZoneHolderIfc): Boolean = myZoneAllocations.containsKey(holder)

    /**
     * Asks for a zone, which closes to new traffic at once and is held as soon as it has drained.
     *
     * Returns without waiting, whether or not the zone was free. What the zone does from this
     * instant is refuse every new claim and every new admission; what was already in it finishes
     * and leaves in its own time. [ZoneHoldActionIfc.holdBegan] fires when the hold actually
     * begins, which is this same instant when the zone was already empty.
     *
     * @param holder who is taking the space -- anything at all that can be named and that says
     *   what it is waiting for, which for a holder that never queues is nothing
     * @param zone the zone to take, which must be on this guide path
     * @param action told when the hold begins and when it ends
     * @return the request, whose [ZoneRequest.isGranted] says whether the hold began at once
     */
    fun requestZone(
        holder: ZoneHolderIfc,
        zone: Zone,
        action: ZoneHoldActionIfc,
        onOverlap: ZoneOverlap = ZoneOverlap.RAISE
    ): ZoneRequest = requestZones(holder, listOf(zone), action, onOverlap)

    /**
     * Asks for a set of zones, which all close to new traffic at once and are held **together**.
     *
     * All or nothing, and that is a rule rather than a convenience. Taking the zones one by one as
     * they drain would let the holder hold part of a region while waiting for the rest, and a
     * vehicle inside the region could then be waiting for a zone the holder holds while the holder
     * waits for the zone the vehicle is standing in. That is a deadlock, and holding nothing until
     * every zone has drained prevents it outright rather than leaving it to be diagnosed.
     *
     * What it does **not** do is make a deadlock through a holder impossible. What a *pending*
     * closure waits for is every vehicle occupying its reserved zones, and that wait runs through
     * the reservation rather than through [ZoneHolderIfc.awaitedZone], so two closures over
     * abutting regions can still wait on each other. That case is prevented by the ordering rule
     * on `ZoneClosureIfc` and reported by the detector when it survives.
     *
     * Traffic already inside the region is let out rather than trapped -- see `ZoneClosureIfc` --
     * which is what makes the drain terminate however busy the region is. The cost is that a
     * closure over busy space begins later, and that delay is measured rather than hidden.
     *
     * The extent is chosen per occurrence, at run time, and the sources cost nothing: a link's
     * zones by name, a junction's zone, a zone at a station, or a sample drawn from the network.
     *
     * The zones refuse every new claim and every new admission from this instant. What was already
     * in them leaves in its own time, and the grant follows through the same handover that wakes a
     * waiting vehicle -- which is the point of routing both through one place.
     *
     * **One request per holder.** A holder is the identity of a closure, so two overlapping
     * closures are two holders -- which costs nothing, because a holder is whatever implements
     * [ZoneHolderIfc] and a model may make as many as the run turns out to need.
     *
     * @param holder who is taking the space
     * @param zones the zones to take, all on this guide path, distinct, at least one
     * @param action told when the hold begins and when it ends
     * @return the request, whose [ZoneRequest.isGranted] says whether the hold began at once
     */
    fun requestZones(
        holder: ZoneHolderIfc,
        zones: List<Zone>,
        action: ZoneHoldActionIfc,
        onOverlap: ZoneOverlap = ZoneOverlap.RAISE
    ): ZoneRequest {
        model.requireNotInMovementCallback("requestZones of guide path $name")
        validateRequest(holder, zones)
        if (onOverlap != ZoneOverlap.QUEUE) {
            firstPromisedZone(zones)?.let { require(false) { overlapMessage(it, holder) } }
        }
        return requestSpace(holder, zones, Double.NaN, action, onOverlap == ZoneOverlap.QUEUE)
    }

    /**
     * Asks for a set of zones, and answers **null** when some zone of it is already promised.
     *
     * [requestZones] with the one refusable condition turned into an answer. A zone carries one
     * promise at a time, and by default a second asker is refused rather than put in a queue
     * behind the first -- [ZoneOverlap.QUEUE] is the opt-in for waiting instead. So a model whose
     * closures land where they land -- spills, most obviously -- has to say what an overlap means.
     * This is how it says it, in one call that cannot be got wrong.
     *
     * The hand-written alternative is the reason this exists. The test that matters is a *promise*,
     * not a hold: asking for a zone another holder already **holds** is perfectly ordinary and
     * simply waits for the hold to end. A guard written by hand tends to test the hold as well,
     * and then refuses closures that would have worked.
     *
     * ```
     * // A spill landing where one is already being dealt with is part of that spill.
     * val request = space.tryRequestZones(crew, extent, action)
     * if (request == null) {
     *     absorbed.increment()
     *     return
     * }
     * ```
     *
     * Everything else a request must satisfy still raises: an empty set, a repeated zone, a zone of
     * another guide path, or a holder that already has a request are programming errors rather than
     * conditions of the guide path, and answering null to those would hide a defect.
     *
     * [tryRequestZone] is the single-zone spelling. It was left out at first, on the argument that
     * what matters is handling the null rather than how the call is written -- true, but it left
     * `requestZone` with no `try` counterpart while `requestZones` had one, and an asymmetry a
     * reader has to remember is worth more than the argument against it.
     *
     * @param holder who is taking the space
     * @param zones the zones to take, all on this guide path, distinct, at least one
     * @param action told when the hold begins and when it ends
     * @return the request, or null when some zone of the set is already promised to another holder
     */
    fun tryRequestZones(
        holder: ZoneHolderIfc,
        zones: List<Zone>,
        action: ZoneHoldActionIfc
    ): ZoneRequest? {
        model.requireNotInMovementCallback("tryRequestZones of guide path $name")
        validateRequest(holder, zones)
        if (firstPromisedZone(zones) != null) return null
        return requestSpace(holder, zones, Double.NaN, action)
    }

    /**
     * Asks for one zone unless it is already promised to another holder, in which case: null.
     *
     * [tryRequestZones] with one zone, and the same contract: null means an overlap that the model
     * has to answer for itself, and every other defect still raises.
     *
     * @param holder who is taking the space
     * @param zone the zone to take, which must be on this guide path
     * @param action told when the hold begins and when it ends
     * @return the request, or null when the zone is already promised to another holder
     */
    fun tryRequestZone(holder: ZoneHolderIfc, zone: Zone, action: ZoneHoldActionIfc): ZoneRequest? =
        tryRequestZones(holder, listOf(zone), action)

    /**
     * Takes a zone for a stated duration, and gives it back without being asked again.
     *
     * The commonest case, and the one with the trap in it. The duration is measured **from the
     * instant the hold begins**, not from the request -- so a closure of twenty minutes on an aisle
     * that takes two minutes to drain occupies the zone for twenty minutes and is outstanding for
     * twenty-two. Measuring from the request instead would silently shorten every closure by
     * however long the drain happened to take, which depends on traffic and so varies between
     * replications: a defect that shows up as a closure duration that is not the one the modeller
     * asked for, and nowhere as an error.
     *
     * @param holder who is taking the space
     * @param zone the zone to take, which must be on this guide path
     * @param duration how long to hold it once the hold begins, strictly positive
     * @param action told when the hold begins and when the clock gives it back
     * @return the request, whose [ZoneRequest.isGranted] says whether the hold began at once
     */
    fun holdZoneFor(
        holder: ZoneHolderIfc,
        zone: Zone,
        duration: Double,
        action: ZoneHoldActionIfc,
        onOverlap: ZoneOverlap = ZoneOverlap.RAISE
    ): ZoneRequest {
        require(duration > 0.0) {
            "Holder (${holder.name}) was asked to hold zone (${zone.name}) for $duration, which " +
                    "is not a duration. To take a zone until told otherwise, use requestZone."
        }
        return holdZonesFor(holder, listOf(zone), duration, action, onOverlap)
    }

    /**
     * Takes a set of zones together for a stated duration, and gives them back without being asked.
     *
     * [requestZones] for the all-or-nothing rule, [holdZoneFor] for why the duration runs from the
     * instant the hold begins rather than from the request.
     *
     * @param holder who is taking the space
     * @param zones the zones to take, all on this guide path, distinct, at least one
     * @param duration how long to hold them once the hold begins, strictly positive
     * @param action told when the hold begins and when the clock gives it back
     * @return the request, whose [ZoneRequest.isGranted] says whether the hold began at once
     */
    fun holdZonesFor(
        holder: ZoneHolderIfc,
        zones: List<Zone>,
        duration: Double,
        action: ZoneHoldActionIfc,
        onOverlap: ZoneOverlap = ZoneOverlap.RAISE
    ): ZoneRequest {
        model.requireNotInMovementCallback("holdZonesFor of guide path $name")
        require(duration > 0.0) {
            "Holder (${holder.name}) was asked to hold ${zones.size} zone(s) for $duration, which " +
                    "is not a duration. To take space until told otherwise, use requestZones."
        }
        validateRequest(holder, zones)
        if (onOverlap != ZoneOverlap.QUEUE) {
            firstPromisedZone(zones)?.let { require(false) { overlapMessage(it, holder) } }
        }
        return requestSpace(holder, zones, duration, action, onOverlap == ZoneOverlap.QUEUE)
    }

    /**
     * Takes a set of zones for a stated duration, and answers **null** when some zone of it is
     * already promised.
     *
     * [tryRequestZones] for why this exists and what null means, [holdZoneFor] for why the duration
     * runs from the instant the hold begins rather than from the request.
     *
     * @param holder who is taking the space
     * @param zones the zones to take, all on this guide path, distinct, at least one
     * @param duration how long to hold them once the hold begins, strictly positive
     * @param action told when the hold begins and when the clock gives it back
     * @return the request, or null when some zone of the set is already promised to another holder
     */
    fun tryHoldZonesFor(
        holder: ZoneHolderIfc,
        zones: List<Zone>,
        duration: Double,
        action: ZoneHoldActionIfc
    ): ZoneRequest? {
        model.requireNotInMovementCallback("tryHoldZonesFor of guide path $name")
        require(duration > 0.0) {
            "Holder (${holder.name}) was asked to hold ${zones.size} zone(s) for $duration, which " +
                    "is not a duration. To take space until told otherwise, use tryRequestZones."
        }
        validateRequest(holder, zones)
        if (firstPromisedZone(zones) != null) return null
        return requestSpace(holder, zones, duration, action)
    }

    /**
     * Takes one zone for a stated duration unless it is already promised, in which case: null.
     *
     * [tryHoldZonesFor] with one zone. The duration runs from the instant the hold begins, exactly
     * as in [holdZoneFor], so a zone that takes a while to drain is still held for its full term.
     *
     * @param holder who is taking the space
     * @param zone the zone to take, which must be on this guide path
     * @param duration how long to hold it once the hold begins, strictly positive
     * @param action told when the hold begins and when the clock gives it back
     * @return the request, or null when the zone is already promised to another holder
     */
    fun tryHoldZoneFor(
        holder: ZoneHolderIfc,
        zone: Zone,
        duration: Double,
        action: ZoneHoldActionIfc
    ): ZoneRequest? = tryHoldZonesFor(holder, listOf(zone), duration, action)

    private val myNumBlockedByVehicle =
        TWResponse(this, name = "${this.name}:NumBlockedByVehicle")
    private val myNumBlockedByOccupier =
        TWResponse(this, name = "${this.name}:NumBlockedByOccupier")
    private val myNumBlockedByPopulation =
        TWResponse(this, name = "${this.name}:NumBlockedByPopulation")
    private val myNumBlockedByIdleVehicle =
        TWResponse(this, name = "${this.name}:NumBlockedByIdleVehicle")

    /**
     * Vehicle blocked time, decomposed by what was in the way: another vehicle, an occupier, or a
     * population.
     *
     * **This split is what makes the whole construct validatable.** A model with no spills, no
     * closures and no picking interference must still match observed throughput, so that time is
     * fitted into inflated task times or a depressed velocity -- the model then matches the
     * aggregate and is wrong about the mechanism, and will give bad advice about any change that
     * alters the obstruction rate, which is the change a study is usually commissioned to evaluate.
     * Three separately observable quantities turn one fitted fudge into a testable claim.
     *
     * Time-weighted counts, so each one's time-average is the mean number of vehicles held up by
     * that cause, and the three sum to [numTransportersBlocked]. On the space rather than on the
     * transporters, because three responses per vehicle would multiply the response count of every
     * fleet to report what three responses per guide path report just as well.
     *
     * [numBlockedByIdleVehicle] splits this one further and is **not** a fourth term in that sum.
     */
    val numBlockedByVehicle: TWResponseCIfc
        get() = myNumBlockedByVehicle

    /** Vehicles held up by an occupier: see [numBlockedByVehicle]. */
    val numBlockedByOccupier: TWResponseCIfc
        get() = myNumBlockedByOccupier

    /** Vehicles held up by a zone's population: see [numBlockedByVehicle]. */
    val numBlockedByPopulation: TWResponseCIfc
        get() = myNumBlockedByPopulation

    /**
     * How many vehicles are held up by a vehicle that has nothing to do: parked on the travel path.
     *
     * **A subset of [numBlockedByVehicle], not a fourth bucket.** The three causes above sum to
     * [numTransportersBlocked] and this one does not join that sum; it says how much of the vehicle
     * cause is a vehicle nothing is due to move. Summing four would double-count.
     *
     * This is the duration that [numObstructionsDetected] cannot give. That counter records the
     * instants at which a vehicle was found behind a parked one, and a count alone cannot tell a
     * queue from a stall: forty waits that clear and one that never does look the same in it, and
     * on a pair of real models the count puts them in the wrong order. This is time-weighted, so
     * its average is the mean number of vehicles standing behind a parked vehicle at any moment.
     *
     * The simple AGV shop with its carts left where they stop reads 40.5 obstructions a
     * replication and 0.1166 here: a tenth of one cart out of two, waiting at any moment, which is
     * what forty waits that each end at the next arrival come to. Sending the carts home takes
     * both readings to zero. A fleet that has actually stopped reads the number of vehicles that
     * stopped and holds it there -- one stuck vehicle of two is 0.96 for the rest of the run,
     * against a count of one.
     *
     * What counts is judged the same way the obstruction detector judges it
     * ([GuidedTransporter.isPermanentlyStationary]), so the two agree about any one instant. Two
     * cases are deliberately outside it, both because resolving them means scanning rather than
     * reading a field: a vehicle waiting for a general two-way link's direction, whose obstructors
     * are every vehicle running that link, and a vehicle refused a free zone by a closure that has
     * not been granted. A vehicle waiting on a **spur** is included, since a spur's reservation
     * names one vehicle. So this reads low rather than high where it is incomplete, which is the
     * safe direction for a diagnostic: it never invents a stall.
     */
    val numBlockedByIdleVehicle: TWResponseCIfc
        get() = myNumBlockedByIdleVehicle

    private var myClosedZoneCount = 0
    private val myNumZonesClosed = TWResponse(this, name = "${this.name}:NumZonesClosed")

    /**
     * How many zones are held by something other than a vehicle.
     *
     * The statistic that makes the whole construct validatable, and the reason it is here rather
     * than on the zones: there are thousands of zones and a handful of occupiers, so this is one
     * response for the space instead of one per zone. Its time-average is the mean amount of guide
     * path closed to traffic over the run, which is exactly the quantity a model without spills or
     * closures has to hide inside inflated task times.
     *
     * Separate from [zoneUtilization], which counts vehicle bodies. Three different things can now
     * make a zone unavailable -- a vehicle, an occupier, a population -- and collapsing them into
     * one number would lose the decomposition that this work exists to expose.
     */
    val numZonesClosed: TWResponseCIfc
        get() = myNumZonesClosed

    private val myNumHoldersAwaitingSpace =
        TWResponse(this, name = "${this.name}:NumHoldersAwaitingSpace")

    /**
     * How many holders are waiting for guide-path space to drain.
     *
     * The cost of draining rather than evicting, measured. A closure that is wanted *now* and
     * begins late because an aisle was busy is a real effect on whatever the holder represents, and
     * it is invisible unless it is counted. Its time-average is the mean number of closures pending
     * over the run.
     *
     * Here rather than on the holders, and that is the point of this whole construct rather than a
     * detail of it: a model may make as many holders as the run turns out to need -- an arrival
     * stream of spills, a picker entity per rack face -- so a response per holder would be a
     * response count that nobody can state before the run. Four numbers describe any model.
     */
    val numHoldersAwaitingSpace: TWResponseCIfc
        get() = myNumHoldersAwaitingSpace

    private val myTimeToCloseZones = Response(this, name = "${this.name}:TimeToCloseZones")

    /**
     * How long each request waited for its space to drain. Zero when the space was already free.
     *
     * An observation per request, which is why pooling it across holders loses nothing: a mean
     * drain delay over every closure in the run is the quantity a modeller wants, and one holder's
     * share of it is [ZoneAllocation.timeToEngage] on that holder's own allocations.
     */
    val timeToCloseZones: ResponseCIfc
        get() = myTimeToCloseZones

    private val myNumZoneEngagements = Counter(this, name = "${this.name}:NumZoneEngagements")

    /** How many times guide-path space was taken by something that is not a vehicle. */
    val numZoneEngagements: CounterCIfc
        get() = myNumZoneEngagements

    private val myNumRequestsUnfilled =
        Counter(this, name = "${this.name}:NumRequestsUnfilled")

    /**
     * How many requests were still waiting for their space when a replication ended.
     *
     * A count rather than only a warning, because the warning goes to the log and a parameter sweep
     * does not read logs. Space asked for and never granted means the hold never happened: the
     * closure a modeller wrote is absent from the run, and the replication otherwise looks exactly
     * like one in which nothing was ever meant to close. Anything above zero here says some part of
     * the model did not take place, and [timeToCloseZones] will be short an observation for each.
     *
     * It is not by itself a fault. A replication that ends while a closure is legitimately still
     * draining counts here too, which is the same reading a conveyor gives for a load still in
     * transit at the horizon. What matters is the size of it relative to [numZoneEngagements].
     */
    val numRequestsUnfilled: CounterCIfc
        get() = myNumRequestsUnfilled

    /**
     * The zone of this set that is already promised to somebody else, or null when none is.
     *
     * Public because it is the one condition a model may legitimately have to react to, and the
     * hand-written version of it is easy to get wrong: the interesting test is a *promise*, not a
     * hold. Asking for a zone another holder already holds is allowed and simply waits for the
     * hold to end. [tryRequestZones] and [tryHoldZonesFor] are this test and the request made
     * together, and are the better way to use it; this is here for a model that wants to report
     * the conflict rather than react to it.
     *
     * @param zones the zones a closure would cover
     * @return the first zone already promised, or null when the whole set could be asked for
     */
    fun firstPromisedZone(zones: List<Zone>): Zone? = zones.firstOrNull { it.closingFor != null }

    /**
     * True when a vehicle is standing in this zone that nothing in the model will move again.
     *
     * The one case where "this space will never come free" is a judgement the guide path can
     * actually make. The vehicle carries nobody, has no route under way and waits for nothing
     * ([GuidedTransporter.isPermanentlyStationary]), so no event on the calendar and no process in
     * flight is going to shift it. A closure asked for over such a zone is granted only if some
     * other part of the model dispatches that vehicle.
     *
     * **Deliberately narrow, and the narrowness was bought.** An earlier version of this also
     * called an *untimed* hold indefinite, on the reasoning that a timed hold puts its release on
     * the calendar and an untimed one does not. That is wrong, and one example proved it: a spill
     * entity holding space through `trySeizeZones` releases it when its process resumes, which is
     * every bit as certain as a clock and simply invisible from here. The overreach produced 139
     * warnings in a model with no faults in it at all. A holder's untimed hold and a holder that
     * has forgotten to release look identical from inside the guide path, so this does not guess
     * between them.
     *
     * A reading about one instant rather than a proof, for the same reason the deadlock detector's
     * idle obstruction is: an entity may seize the vehicle a moment later. That is why nothing is
     * raised or warned on the strength of it -- a model asks this and decides for itself.
     *
     * False for a free zone whatever is reserved or present in it. A reservation is a different
     * question with a different answer -- see [firstPromisedZone].
     */
    fun isHeldByStationaryVehicle(zone: Zone): Boolean {
        val current = zone.holder ?: return false
        return current is GuidedTransporter && current.isPermanentlyStationary
    }

    /**
     * The zone of this set that a parked vehicle is standing in, or null when none is.
     *
     * The companion of [firstPromisedZone], and deliberately a separate question rather than an
     * extra reason folded into the same one. "Is this promised to somebody else?" and "is anything
     * parked in it?" are different properties with different remedies, and this subsystem has
     * already paid three defects for treating two different properties as one word. A request
     * refused by a promise fails at once and says so; a request over space a parked vehicle
     * occupies succeeds, waits, and is never granted -- the quiet failure [numRequestsUnfilled]
     * counts and the end-of-replication report names.
     *
     * Checking first is what turns that into a decision:
     *
     * ```
     * val parked = space.firstZoneHeldByStationaryVehicle(aisle.zones)
     * if (parked != null) {
     *     dispatch(parked.holder)          // move it, clean elsewhere, or postpone
     * } else {
     *     space.holdZonesFor(crew, aisle.zones, cleanupTime.value, this)
     * }
     * ```
     *
     * It is not a guarantee that a set which passes will drain promptly: a busy aisle takes as long
     * as it takes, and a holder that never releases its own untimed hold is a fault this cannot
     * see. What it rules out is the one hopeless case the guide path can recognise.
     *
     * @param zones the zones a closure would cover
     * @return the first zone with a parked vehicle in it, or null when none has one
     */
    fun firstZoneHeldByStationaryVehicle(zones: List<Zone>): Zone? =
        zones.firstOrNull { isHeldByStationaryVehicle(it) }

    /**
     * Everything a request must satisfy regardless of whether an overlap refuses it or answers null.
     *
     * These are all programming errors rather than conditions of the guide path -- a malformed set,
     * a foreign zone, a holder that already has a request -- so they raise in both forms of the
     * verb. Only the overlap is a condition, and only the overlap is what the two forms differ on.
     */
    private fun validateRequest(holder: ZoneHolderIfc, zones: List<Zone>) {
        require(zones.isNotEmpty()) {
            "Holder (${holder.name}) asked for no zones at all."
        }
        require(zones.distinct().size == zones.size) {
            "Holder (${holder.name}) asked for the same zone twice: " +
                    zones.joinToString { it.name }
        }
        for (zone in zones) {
            require(zone in network.zones) {
                "Zone (${zone.name}) is not on guide path (${this.name})."
            }
        }
        check(!isWaitingForZones(holder) && !isHoldingZones(holder)) {
            "Holder (${holder.name}) already " +
                    (if (isHoldingZones(holder)) "holds" else "has asked for") + " space on guide " +
                    "path (${this.name}). One request at a time: give it back before asking for more."
        }
    }

    private fun overlapMessage(zone: Zone, holder: ZoneHolderIfc): String =
        "Zone (${zone.name}) is already promised to holder " +
                "(${zone.closingFor?.name ?: "no one"}), which is still waiting for it to drain, " +
                "so holder (${holder.name}) cannot be promised it as well. A zone carries one " +
                "promise at a time by default. Note that this is not the same as asking for a " +
                "zone somebody already *holds*: that is allowed and simply waits for the hold to " +
                "end. A model whose closures can land on the same zone -- spills at random " +
                "locations, most obviously -- has to say what an overlap means: absorbed into the " +
                "closure already there, deferred until it ends, placed elsewhere, or genuinely " +
                "done in turn. Use tryRequestZones or tryHoldZonesFor to be answered null instead " +
                "of refused, or pass ZoneOverlap.QUEUE to take a place behind the closure already " +
                "promised this zone -- but only where serialising them is what the model means, " +
                "since one spill queued behind itself is cleaned twice."

    /**
     * Makes the reservation, having already established that it may be made.
     *
     * Split from the checks because the overlap test has to happen **before anything is reserved**,
     * and that is the point rather than tidiness: the reservations are made in a loop, so a failure
     * part way along would leave some zones of the set closed for a request that never came into
     * being -- closed to traffic for the rest of the replication with nothing holding them and
     * nothing coming to release them. A refusal has to leave the guide path exactly as it found it.
     */
    private fun requestSpace(
        holder: ZoneHolderIfc,
        zones: List<Zone>,
        holdFor: Double,
        action: ZoneHoldActionIfc,
        queued: Boolean = false
    ): ZoneRequest {
        auditFinishedInstant()
        val request = ZoneRequest(holder, zones, time, holdFor, myNextRequestSequence++, action)
        myZoneRequests[holder] = request
        myNumHoldersAwaitingSpace.value = myZoneRequests.size.toDouble()
        // A holder whose lifetime somebody else ends needs a back-pointer from here, or space it
        // asked for would never be given back. Told at the request rather than at the grant: a
        // holder killed while its aisle is still draining holds nothing yet, and the reservation it
        // leaves behind would close that aisle for the rest of the replication. It records which
        // guide path to ask and nothing else -- what is held stays this map's.
        (holder as? ZoneHolderRecordIfc)?.zoneSpaceEngaged(this)
        for (zone in zones) {
            zone.closeFor(request, queued)
        }
        myAnimationEmitter.emitClosureChanged(request, "RESERVED")
        // Nothing to drain: the grant is this instant, and takes the ordinary path rather than a
        // shortcut, so that an immediate grant and a grant after a drain are the same code.
        if (request.isDrained) {
            grantZonesTo(holder)
        }
        return request
    }

    /**
     * Takes a zone that has finished draining, on behalf of the occupier it was closing for.
     *
     * Separated from the offer by a scheduled event exactly as a woken vehicle's claim is: the zone
     * is not handed over inside the release that freed it, so the state is sound at every instant
     * the clock could be observed. Nothing can get in between, because the reservation stands until
     * this runs.
     */
    private fun grantZonesTo(holder: ZoneHolderIfc) {
        val request = myZoneRequests[holder] ?: return
        // The reservation may have been given up between the offer and this event, and on a set the
        // offer arrives as each zone drains, so most of those offers are premature: the grant is
        // all or nothing and waits for the last one.
        if (request.zones.any { it.closure !== request }) return
        if (!request.isDrained) return
        for (zone in request.zones) {
            check(zone.claim(holder)) {
                "Zone (${zone.name}) was offered to (${holder.name}) and then refused its " +
                        "claim, which cannot happen: the reservation admits the holder it is for."
            }
        }
        myZoneRequests.remove(holder)
        myNumHoldersAwaitingSpace.value = myZoneRequests.size.toDouble()
        val allocation = ZoneAllocation(request, time)
        myZoneAllocations[holder] = allocation
        request.allocation = allocation
        myClosedZoneCount += request.zones.size
        myNumZonesClosed.value = myClosedZoneCount.toDouble()
        myTimeToCloseZones.value = allocation.timeToEngage
        myNumZoneEngagements.increment()
        // A hold taken for a stated duration is given back on a clock that starts *now*, not when
        // the space was asked for. Measuring from the request would silently shorten every closure
        // by however long the drain happened to take, which depends on traffic and so differs
        // between replications -- a closure that is not the one the modeller asked for, and nowhere
        // an error.
        if (request.isTimed) {
            scheduleTimedZoneRelease(allocation, request.holdFor)
        }
        myAnimationEmitter.emitClosureChanged(request, "HELD")
        // The statistics and the release are settled before anybody is told, because an action may
        // give the space straight back -- which is legitimate, and would otherwise be recorded
        // against a hold that had not yet been counted as having started. The emission goes with
        // them: an action that releases immediately must not produce RELEASED before HELD.
        allocation.action.holdBegan(allocation)
    }

    /**
     * Gives back exactly the space this allocation covers, and complains if it is not current.
     *
     * **The form to prefer.** [releaseZones] taking a holder is keyed on object identity, and a
     * holder is minted during the run -- so releasing the wrong instance of a crew, or a crew whose
     * space has already gone back, is an easy slip that does nothing at all and says nothing about
     * it. The zone stays closed for the rest of the replication and the model quietly stops being
     * the one that was written.
     *
     * An allocation cannot be got wrong in that way. It is handed to
     * [ZoneHoldActionIfc.holdBegan] at the moment the hold began, it names one hold rather than one
     * holder, and releasing it twice raises instead of passing silently.
     *
     * ```
     * override fun holdBegan(allocation: ZoneAllocation) {
     *     mine = allocation                       // hold on to it
     * }
     * fun cleanupFinished() {
     *     space.releaseZones(mine)                // and give back exactly that
     * }
     * ```
     *
     * @param allocation the grant to give back, as handed to [ZoneHoldActionIfc.holdBegan]
     * @throws IllegalStateException if it has already been released, or is not the holder's current
     *   grant on this guide path
     */
    fun releaseZones(allocation: ZoneAllocation) {
        model.requireNotInMovementCallback("releaseZones of guide path $name")
        val holder = allocation.holder
        val current = myZoneAllocations[holder]
        check(current != null) {
            "Allocation for holder (${holder.name}) cannot be released: it holds no space on guide " +
                    "path ($name)" +
                    if (allocation.releasedAt.isNaN()) " and this grant was never current." else
                        " -- this grant was already released at ${allocation.releasedAt}."
        }
        check(current === allocation) {
            "Allocation for holder (${holder.name}) is not its current grant on guide path " +
                    "($name). It now holds [${current.zones.joinToString { it.name }}], asked for " +
                    "at ${current.requestedAt}, not [${allocation.zones.joinToString { it.name }}] " +
                    "asked for at ${allocation.requestedAt}."
        }
        releaseZones(holder)
    }

    /**
     * Gives back whatever a holder holds, or gives up what it asked for and never got.
     *
     * Harmless when it holds and wants nothing, which is what lets a process release
     * unconditionally rather than asking first -- and that forgiveness is exactly why the
     * [releaseZones] that takes a [ZoneAllocation] is the better form for a model to use. A holder
     * is made during the run, so naming the wrong one here is silent and leaves space closed for
     * good; naming the wrong allocation raises.
     *
     * A request given up while it was **still draining** tells nobody, and that is the contract on
     * [ZoneHoldActionIfc] rather than an omission: abandonment is always the caller's own act, so
     * there is nothing the caller could learn from being told about it.
     */
    fun releaseZones(holder: ZoneHolderIfc) {
        model.requireNotInMovementCallback("releaseZones of guide path $name")
        auditFinishedInstant()
        myZoneRequests.remove(holder)?.let { request ->
            // Asked for, still draining, and no longer wanted: the aisle was going to be closed
            // and now is not. The zones reopen without ever having been held.
            request.isAbandoned = true
            myNumHoldersAwaitingSpace.value = myZoneRequests.size.toDouble()
            // A reservation that is given up must not stay shaded on a canvas: it never became a
            // hold, so RELEASED here is the only event that will ever follow its RESERVED.
            myAnimationEmitter.emitClosureChanged(request, "RELEASED")
            (holder as? ZoneHolderRecordIfc)?.zoneSpaceFinished(this)
            // Giving up the head of a zone's queue promotes whoever was behind it, and that
            // closure may now have everything it asked for. Collected rather than acted on here,
            // because the offer below has to wait until every one of this request's reservations
            // is gone -- promoting on one zone while another is still reserved would grant a
            // closure space it does not yet hold everywhere.
            val promoted = mutableListOf<ZoneHolderIfc>()
            for (zone in request.zones) {
                zone.abandonReservation(request)?.let { promoted.add(it.holder) }
            }
            // Offered only after every reservation is gone, so that a vehicle woken for one zone
            // does not find the next one still closed and go straight back to waiting.
            for (zone in request.zones) {
                handOver(zone.reopen(zoneContentionRule))
            }
            // A promoted closure whose zones are all empty is granted through the same handover a
            // woken vehicle uses, and one that is not simply keeps waiting.
            for (holderPromoted in promoted.distinct()) {
                if (myZoneRequests[holderPromoted]?.isDrained == true) {
                    handOver(holderPromoted)
                }
            }
            return
        }
        val allocation = myZoneAllocations.remove(holder) ?: return
        allocation.releasedAt = time
        myClosedZoneCount -= allocation.zones.size
        myNumZonesClosed.value = myClosedZoneCount.toDouble()
        myAnimationEmitter.emitClosureChanged(allocation.request, "RELEASED")
        (holder as? ZoneHolderRecordIfc)?.zoneSpaceFinished(this)
        for (zone in allocation.zones) {
            handOver(zone.release(holder, zoneContentionRule))
        }
        // Told last, so that an action sees a settled state: the allocation is released, the zones
        // are open, and whoever was waiting has already been chosen and scheduled. An action that
        // runs mid-release would see a zone that is neither held nor handed on.
        //
        // It does *not* give the waiting vehicles a turn, and that is worth being plain about. A
        // reservation beats a waiting vehicle by design -- without that, a closure on a busy aisle
        // would never happen at all -- and an action that asks again here makes an ordinary
        // reservation, which wins as any other would. A closure re-taken every time it ends
        // therefore holds the zone indefinitely. That is a modelling error rather than a mechanism
        // defect, and it reports itself: the zone shows as closed for the whole run in
        // numZonesClosed, the vehicle behind it in numBlockedByOccupier, and the end-of-replication
        // report names both.
        allocation.action.holdEnded(allocation)
    }

    private inner class ZoneGrantAction : EventActionIfc<ZoneHolderIfc> {
        override fun action(event: KSLEvent<ZoneHolderIfc>) {
            auditFinishedInstant()
            grantZonesTo(event.message!!)
        }
    }

    private val myZoneGrantAction = ZoneGrantAction()

    /** Schedules a holder's taking of space that has finished draining. */
    private fun scheduleZoneGrant(holder: ZoneHolderIfc) {
        // The offer came from a zone that is closing, and a zone closes only for a request, so the
        // request is there. Asserting it is what lets handOver treat every non-vehicle holder
        // alike instead of enumerating the kinds it knows how to notify.
        check(isWaitingForZones(holder)) {
            "Zone offered to (${holder.name}) on guide path (${this.name}), which has asked for " +
                    "no space, so there is no way to tell it that it may take the zone."
        }
        myNumEventsScheduled.increment()
        schedule(
            myZoneGrantAction, 0.0, holder, ProcessModel.ZONE_CLAIM_PRIORITY,
            "${holder.name}:takeZones"
        )
    }

    private inner class ZoneTimedReleaseAction : EventActionIfc<ZoneAllocation> {
        override fun action(event: KSLEvent<ZoneAllocation>) {
            val allocation = event.message!!
            // Tied to the allocation it was scheduled for, not merely to its holder. A hold may
            // already have been given back by hand, or by the action that was told of its
            // beginning, and a *second* hold may since have begun -- in which case a release
            // guarded only on "this holder still holds something" would end the wrong one, early,
            // and silently.
            if (myZoneAllocations[allocation.holder] === allocation) {
                releaseZones(allocation.holder)
            }
        }
    }

    private val myZoneTimedReleaseAction = ZoneTimedReleaseAction()

    /** Schedules the giving back of space taken for a stated duration. */
    private fun scheduleTimedZoneRelease(allocation: ZoneAllocation, holdFor: Double) {
        myNumEventsScheduled.increment()
        schedule(
            myZoneTimedReleaseAction, holdFor, allocation,
            name = "${allocation.holder.name}:releaseZones"
        )
    }

    /** Schedules a transporter's arrival in the zone it is travelling into. */
    internal fun scheduleTraversal(transporter: GuidedTransporter, zone: Zone, delay: Double) {
        myNumEventsScheduled.increment()
        schedule(
            myTraversalAction, delay, transporter to zone, ProcessModel.MOVE_PRIORITY,
            "${transporter.name}:enter:${zone.name}"
        )
    }

    /**
     * Schedules a waiting transporter's fresh attempt at what it was waiting for.
     *
     * Scheduled rather than called directly, so that its order against everything else happening at
     * that instant is explicit, and so that one release cannot set off an unbounded chain of
     * wake-ups inside a single event. The priority puts the attempt ahead of other transporters'
     * arrivals at the same instant and behind a process resumption already in flight.
     */
    internal fun scheduleClaimRetry(transporter: GuidedTransporter) {
        myNumEventsScheduled.increment()
        schedule(
            myClaimRetryAction, 0.0, transporter, ProcessModel.ZONE_CLAIM_PRIORITY,
            "${transporter.name}:retryClaim"
        )
    }

    /**
     * Schedules the release of the zone behind, for a control rule that gives it up part way into
     * the zone ahead rather than at one end or the other.
     */
    internal fun scheduleRearRelease(transporter: GuidedTransporter, delay: Double) {
        myNumEventsScheduled.increment()
        schedule(
            myRearReleaseAction, delay, transporter, ProcessModel.MOVE_PRIORITY,
            "${transporter.name}:releaseRear"
        )
    }

    /**
     * Clears the guide path and places the transporters before any element is initialized, so that space
     * another element asks for in its `initialize()` is kept whichever of the two is initialized first.
     */
    override fun beforeReplication() {
        super.beforeReplication()
        myDeadlockTime = Double.NaN
        // Nothing is owed from the previous replication: its last instant was audited by
        // checkClosing, and the state it left is about to be thrown away.
        myUnauditedInstant = Double.NaN
        // The space's own belief about what holders hold, which is a separate copy from the zones'
        // and would otherwise describe the previous replication for the whole of the next. This is
        // the only copy there is: a holder keeps none, so there is nothing else to clear.
        myNextRequestSequence = 0L
        myZoneRequests.clear()
        myZoneAllocations.clear()
        myClosedZoneCount = 0
        for (zone in network.zones) {
            zone.resetZone()
        }
        for (link in network.links) {
            link.resetLink()
        }
        myAnimationEmitter.beginReplication()
        for (transporter in myTransporters) {
            transporter.placeAtInitialPosition()
            // Nothing is owed yet, so this audits nothing; what it does is record that placement
            // happened in this instant, which makes the first instant there is anything to audit
            // about. Going through the gate rather than setting the field keeps one mechanism.
            auditFinishedInstant()
            engine.acquirePlacementHolds(transporter)
        }
    }

    override fun initialize() {
        super.initialize()
        refreshFleetCounts()
        // Emitted every replication rather than once per run, so that a viewer joining at any
        // replication boundary has the structure before anything moves on it.
        myAnimationEmitter.ensureGuidedPathDefined()
        for (transporter in myTransporters) {
            transporter.frontZone?.let { myAnimationEmitter.emitTransporterMoved(transporter, it) }
            myAnimationEmitter.emitTransporterState(transporter, transporter.transporterState)
        }
    }

    /** The transporters currently unable to proceed, with what each is waiting for. */
    val blockedTransporters: List<GuidedTransporter>
        get() = myTransporters.filter { it.transporterState == TransporterState.BLOCKED }

    /**
     * The requests that have asked for space and not yet been granted it, oldest first.
     *
     * The holder-side counterpart of [blockedTransporters], and public for the same reason: a
     * diagnosis a model can read is worth more than one it can only print. A sweep that must not
     * silently drop a closure asserts on this, or on [numRequestsUnfilled], rather than parsing a
     * log; a modeller debugging one replication reads it after `simulate()` returns and sees which
     * zone of which request never drained.
     *
     * Oldest first, ordered by the request sequence rather than by the instant asked: two closures
     * asked for in the same instant have the same [ZoneRequest.requestedAt] and would sort
     * arbitrarily, and the map behind this keeps no order of its own.
     */
    val waitingRequests: List<ZoneRequest>
        get() = myZoneRequests.values.filter { it.isWaiting }.sortedBy { it.sequence }

    /**
     * Reports any transporter still waiting when a replication ends.
     *
     * A waiting transporter schedules nothing, so a guide path that has stopped moving does not
     * announce itself: the clock simply runs on to the end of the replication with nobody going
     * anywhere, and the output looks like a system that merely had no work to do. This is the point
     * at which that becomes visible, and it names what each transporter holds and what it is
     * waiting for, which is what a modeler needs in order to see the cycle or the obstruction.
     *
     * The report is a snapshot of one instant, and on a busy guide path some vehicle is usually
     * waiting for the zone ahead. So a warning is kept for a wait that looks like a stall, and any
     * other is logged at INFO, as unfinished work is. See [classifyWait].
     */
    override fun replicationEnded() {
        if (deadlockPolicy == GuidedPathDeadlockPolicy.END_REPLICATION) {
            myTimeToDeadlock?.value = if (myDeadlockTime.isNaN()) time else myDeadlockTime
        }
        if (auditAtReplicationEnd) {
            myInvariantChecker.checkClosing(myUnauditedInstant)
        }
        val traversals = myNumZoneTraversals.value
        if (traversals > 0.0) {
            myEventsPerTraversal.value = myNumEventsScheduled.value / traversals
        }
        // The same derivation a conveyor uses for cell utilization: the time-weighted average
        // number of zones covered, over how many zones the link has.
        for ((link, coverage) in myLinkCoverage) {
            myLinkUtilization[link]?.value =
                coverage.withinReplicationStatistic.weightedAverage / link.numZones
        }
        reportUnfilledRequests()
        reportWorkInFlight()
        // a transporter waiting in a staging queue at the end of a run is where the staging rule put it
        val waiting = blockedTransporters.filterNot { isInStagingQueue(it) }.map { it to classifyWait(it) }
        val (stalled, queueing) = waiting.partition { (_, kind) -> kind.looksStalled }
        // a deadlock that ended the replication has already been reported, when it formed
        if (stalled.isNotEmpty() && myDeadlockTime.isNaN()) {
            logger.warn {
                // Named by whatever the element actually is, so an active model's diagnostic does
                // not tell its reader to look for a transport system that is not in the model.
                "${this@GuidedPathSpace::class.simpleName} ($name): ${stalled.size} transporter(s) were " +
                        "still waiting when replication ${model.currentReplicationNumber} ended. " +
                        "The guide path may have stopped moving rather than run out of work." +
                        describeWaits(stalled)
            }
        }
        if (queueing.isNotEmpty()) {
            logger.info {
                "${this@GuidedPathSpace::class.simpleName} ($name): ${queueing.size} transporter(s) were " +
                        "still queueing when replication ${model.currentReplicationNumber} ended, " +
                        "which is what a busy guide path does." + describeWaits(queueing)
            }
        }
    }

    /** What a wait at the end of a replication amounts to. */
    private enum class WaitKind(val looksStalled: Boolean, val description: String) {
        CYCLE(true, "a circular wait"),
        BEHIND_PARKED_VEHICLE(true, "behind a parked vehicle"),
        LONG(true, "a long wait"),
        BEHIND_MOVING_VEHICLE(false, "behind a moving vehicle"),
        SHORT(false, "a short wait")
    }

    /**
     * Follows a wait to where it ends: who holds what this transporter wants, what that holder is
     * waiting for, and so on.
     *
     * A moving holder frees its zone by itself, so a wait behind one is queueing however long it has
     * lasted, and a slow vehicle can make that a large part of a short run. A parked holder or a
     * cycle will not resolve itself. Anything else, such as a holder stopped while busy or a reserved
     * zone, can't be told apart from its state alone, so it is judged by how long it has lasted
     * against the replication so far.
     */
    private fun classifyWait(transporter: GuidedTransporter): WaitKind {
        if (myDetector.findCycle(transporter) != null) return WaitKind.CYCLE
        val seen: MutableSet<GuidedTransporter> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
        seen.add(transporter)
        var holder = heldUpBy(transporter)
        while (holder != null) {
            if (!seen.add(holder)) return WaitKind.CYCLE
            if (holder.isPermanentlyStationary) return WaitKind.BEHIND_PARKED_VEHICLE
            if (holder.transporterState != TransporterState.BLOCKED) {
                if (holder.isMoving) return WaitKind.BEHIND_MOVING_VEHICLE
                break
            }
            holder = heldUpBy(holder)
        }
        return if (transporter.currentWaitTime >= LONG_WAIT_FRACTION * time) WaitKind.LONG else WaitKind.SHORT
    }

    /** The transporter in the way of this one, when what is in the way is a transporter. */
    private fun heldUpBy(transporter: GuidedTransporter): GuidedTransporter? =
        transporter.awaitedLink?.spurReservation ?: (transporter.awaitedZone?.holder as? GuidedTransporter)

    /** One line for each waiting transporter: what it holds, what it waits for, and for how long. */
    private fun describeWaits(waits: List<Pair<GuidedTransporter, WaitKind>>): String = buildString {
        for ((t, kind) in waits) {
            append(System.lineSeparator())
            append("  (${t.name}) holds [${t.heldZones.joinToString { z -> z.name }}] ")
            append("and waits for ")
            val link = t.awaitedLink
            if (link != null) {
                append("link (${link.name})")
            } else {
                val zone = t.awaitedZone
                append("zone (${zone?.name})")
                // Why the zone is unavailable, not merely which zone it is. A vehicle behind
                // another vehicle and a vehicle waiting for a crossing to clear are
                // different situations with different remedies, and the reader cannot tell
                // them apart from the zone's name.
                val holder = zone?.holder
                val occupants = zone?.numPresent ?: 0
                // The same order the blocked-cause decomposition buckets by, so the two
                // readings of one instant cannot disagree: what is standing in the zone
                // refuses the claim first, then a population, and a reservation last --
                // that one being the case where the zone is free and still says no.
                when {
                    holder != null -> append(", which is held by (${holder.name})")
                    occupants > 0 -> append(", which has $occupants occupant(s) in it")
                    zone?.closingFor != null ->
                        append(", which is free but reserved for (${zone.closingFor!!.name})")
                }
            }
            append(" -- ${kind.description}, after ${t.currentWaitTime}")
        }
    }

    /**
     * Counts the work this subsystem still had in hand when the horizon fell, and says so once.
     *
     * At INFO rather than WARN, deliberately. Every terminating run that does not drain ends in
     * this state, and the fleet subsystem reports the identical condition on the identical model --
     * so a warning would make a normal fact look like a fault, and would do it in exactly the
     * comparison where the two paradigms are supposed to agree.
     */
    private fun reportWorkInFlight() {
        val waitingForOne = myPools.sumOf { it.waitingQ.size }
        val onAJourney = awaitingPickupHoldQ.size + ridingHoldQ.size + drivingHoldQ.size
        myNumTransportsNeverStarted.value = waitingForOne.toDouble()
        myNumTransportsUnfinished.value = onAJourney.toDouble()
        if (waitingForOne + onAJourney == 0) return
        logger.info {
            "${this::class.simpleName} ($name): ${waitingForOne + onAJourney} entit(ies) were " +
                    "still suspended when replication ${model.currentReplicationNumber} ended -- " +
                    "$waitingForOne waiting for a transporter, $onAJourney part-way through a " +
                    "journey. Their waits are not observations and are not in the statistics."
        }
    }

    /**
     * Reports any request still waiting for its space when a replication ends, and counts it.
     *
     * This is the quiet failure the subsystem had no answer for. A waiting transporter at least
     * holds a zone and names what it wants, and the report above finds it. A **holder** waiting for
     * a grant holds nothing, schedules nothing and is queued on nothing a vehicle would notice: the
     * clock runs to the horizon, [ZoneHoldActionIfc.holdBegan] never fires, and the replication
     * looks exactly like one in which no closure was ever asked for. The maintenance window, the
     * spill, the crossing -- whatever the hold stood for -- is simply missing from the run, and
     * every statistic around it is a plausible number for a model the modeller did not write.
     *
     * So each one is named here, with what it asked for, when, and which zone has not drained
     * together with what is in that zone. The last clause is the one that decides the remedy: space
     * a moving vehicle is crossing drains on its own and the request was merely cut short by the
     * horizon, whereas space a parked vehicle sits on
     * ([GuidedTransporter.isPermanentlyStationary]) was never going to drain at all, and that is
     * said in those words rather than left for the reader to work out.
     */
    private fun reportUnfilledRequests() {
        val waiting = waitingRequests
        if (waiting.isEmpty()) return
        repeat(waiting.size) { myNumRequestsUnfilled.increment() }
        logger.warn {
            buildString {
                append("${this@GuidedPathSpace::class.simpleName} ($name): ${waiting.size} ")
                append("request(s) for space were still waiting when replication ")
                append("${model.currentReplicationNumber} ended. Space asked for and never granted ")
                append("means the hold never began, so whatever it stood for is absent from this ")
                append("replication.")
                for (request in waiting) {
                    append(System.lineSeparator())
                    append("  (${request.holder.name}) asked at ${request.requestedAt} for ")
                    append("[${request.zones.joinToString { z -> z.name }}]")
                    append(whyNotDrained(request))
                }
            }
        }
    }

    /**
     * Why one waiting request has not been granted, in the words that decide the remedy.
     *
     * The distinction that matters is between space that is draining and space that is not going
     * to. A zone a moving vehicle is crossing empties by itself, so a request still waiting at the
     * horizon was merely cut short and the model is sound. A zone a **parked** vehicle sits on --
     * [GuidedTransporter.isPermanentlyStationary], the same judgement the deadlock detector uses to
     * tell an obstruction from a cycle -- will never empty on its own, and a closure asked for over
     * it can never begin. That is a modelling fault, and saying "has not drained" for it would be
     * true and useless.
     */
    private fun whyNotDrained(request: ZoneRequest): String {
        val undrained = request.zones.firstOrNull { !it.isDrained }
        // Drained but not yet taken up: the handover is scheduled and the horizon came first.
        // Worth separating, because nothing is wrong with the model in this case.
            ?: return " -- every zone has drained; the grant had not yet been taken up"
        val holder = undrained.holder
        val occupants = undrained.numPresent
        val because = when {
            holder is GuidedTransporter && holder.isPermanentlyStationary ->
                "and never will: (${holder.name}) is parked in it, carrying nothing and with no " +
                        "route under way, so nothing in the model will move it"
            holder != null -> "-- it is held by (${holder.name})"
            occupants > 0 -> "-- it has $occupants occupant(s) in it"
            undrained.closingFor != null ->
                "-- it is free but reserved for (${undrained.closingFor!!.name})"
            else -> "-- the reason is no longer visible, which should not happen"
        }
        return "; zone (${undrained.name}) has not drained $because"
    }

    companion object {
        /**
         * The part of the replication so far that a wait must last to be reported as long, where its
         * cause doesn't settle whether it is a stall. A judgement, not a derived value.
         */
        private const val LONG_WAIT_FRACTION = 0.10

        val logger: KLogger = KotlinLogging.logger {}

        /**
         * The system property that switches [checkInvariants] on for every guide path built in this
         * JVM: `-Dksl.guidedpath.checkInvariants=true`.
         *
         * It exists because continuous checking is worth most exactly where it is least likely to be
         * asked for -- every model in a test suite, including the ones written after whoever decided
         * to check has stopped looking. Setting one flag on the command line covers models that do
         * not exist yet, which no amount of editing existing tests can do.
         */
        const val CHECK_INVARIANTS_PROPERTY: String = "ksl.guidedpath.checkInvariants"

        internal fun defaultCheckInvariants(): Boolean =
            System.getProperty(CHECK_INVARIANTS_PROPERTY)?.toBooleanStrictOrNull() ?: false
    }

    override fun toString(): String = buildString {
        // The subclass's own name, so a passive system does not describe itself as a bare space.
        appendLine("${this@GuidedPathSpace::class.simpleName} : $name")
        appendLine("network = ${network.name}")
        appendLine("transporters:")
        for (t in myTransporters) appendLine("  $t")
    }
}

/** Assigns [newValue] only when it differs from the current value; see `refreshFleetCounts`. */
private fun TWResponse.assignIfChanged(newValue: Double) {
    if (value != newValue) value = newValue
}
