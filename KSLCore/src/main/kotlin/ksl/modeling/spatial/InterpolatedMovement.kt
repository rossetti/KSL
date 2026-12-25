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
package ksl.modeling.spatial

import ksl.animation.geoPointOrNull
import ksl.modeling.entity.HoldQueue
import ksl.modeling.entity.ProcessModel
import ksl.simulation.KSLEvent
import ksl.simulation.ModelElement

/**
 * The geometry a journey is made through: where the vehicle is, how far things are, and how to say
 * where *between* two places is.
 *
 * The half of movement that differs between substrates. [InterpolatedMovement] is the other half --
 * the clockwork -- and it is written once because everything substrate-specific is here.
 *
 * **[positionAlong] may answer null, and that is a supported answer rather than a failure.** A plane
 * can say where a third of the way from A to B is; a table of pairwise distances cannot, and neither
 * can a great-circle model without spherical interpolation nobody has asked for. A geometry that
 * cannot say makes a journey one step: the vehicle waits out the whole leg and arrives, which is
 * exactly what a free-path move has always done.
 */
interface MovePathIfc {

    /** Where the vehicle is at this instant. */
    val positionNow: LocationIfc

    /** How far apart two places are, by this geometry's own metric. */
    fun distanceBetween(from: LocationIfc, to: LocationIfc): Double

    /** True when the vehicle could get to [destination] at all. */
    fun isReachable(destination: LocationIfc): Boolean

    /**
     * Where [fraction] of the way from [from] to [to] is, or null when this geometry cannot say.
     *
     * @param fraction between 0.0 and 1.0
     */
    fun positionAlong(from: LocationIfc, to: LocationIfc, fraction: Double): LocationIfc?

    /** Puts the vehicle at [location]. The only way this machinery moves anything. */
    fun placeAt(location: LocationIfc)
}

/**
 * The clockwork of a journey: plan a step, wait for it, advance, plan the next.
 *
 * **Below every substrate, because every substrate needs it.** A guide path discretises a journey at
 * zone boundaries, which its geometry fixes; a continuous projection and a free path discretise it
 * at interpolation steps, which the modeller chooses. The second and third are the same clockwork
 * over different geometry, and this is that clockwork, in the package both of them are already
 * above.
 *
 * **It is driven by events the vehicle owns, not by the traveller's process.** That is what
 * [VehicleMovementIfc] requires and why it could not be built on a suspending integration loop: a
 * fleet's control loop has to be able to command a vehicle from somewhere other than that vehicle's
 * process, and the two ends of a wait must not disagree about where the wake will come from. So
 * [beginTravelTo] commands and returns a queue, and whoever is waiting is resumed from it.
 *
 * **A step is planned before it is waited for.** The direction and the distance are fixed when the
 * event is scheduled and applied when it fires, so the vehicle covers the ground the elapsed time
 * paid for. A redirection arriving mid-step therefore costs the step it interrupts rather than
 * being free, and is observed at most `stepSize/velocity` later -- the same latency a guide path has
 * at its next boundary, and for the same reason: something between two places cannot stop and turn.
 *
 * @param parent the vehicle this belongs to. A model element of its own so that it can schedule
 *   its own steps and be reset between replications without the vehicle remembering to
 * @param path the geometry to move through
 * @param stepSize how far apart the decision points are, in the geometry's own distance units.
 *   Ignored where the geometry cannot interpolate, since there the whole leg is one step
 * @param velocityOf how fast the vehicle is going, asked once per step, and the answer kept for that
 *   step: the step's duration, its operating time and the credit for part of a step all use it. Asked
 *   per step so that a vehicle whose speed depends on what it is carrying answers for itself
 * @param onJourneyEnded told whenever a journey stops, by arrival or by [halt], and told before
 *   whoever was waiting is woken. For a vehicle that keeps its own flags about whether it is moving
 */
class InterpolatedMovement @JvmOverloads constructor(
    parent: ModelElement,
    private val path: MovePathIfc,
    var stepSize: Double,
    private val velocityOf: () -> Double,
    private val onJourneyEnded: (() -> Unit)? = null,
    name: String? = null
) : ModelElement(parent, name ?: "${parent.name}:Movement") {

    init {
        require(stepSize > 0.0) { "The step size must be > 0.0, but was $stepSize." }
    }

    /** Where whoever is waiting for this vehicle waits. Reports nothing; it is plumbing. */
    val travelQ: HoldQueue = HoldQueue(this, "${this.name}:TravelQ")

    init {
        travelQ.waitTimeStatOption = false
        travelQ.defaultReportingOption = false
    }

    /** Where the journey in progress is going, or null when there is none. */
    var destination: LocationIfc? = null
        private set

    private var waiter: ProcessModel.Entity? = null
    private var stepEvent: KSLEvent<Nothing>? = null

    // The leg is remade at every redirection, so a fraction is always measured from where the
    // vehicle actually set out on the leg it is making rather than from where the journey began.
    private var legFrom: LocationIfc? = null
    private var legLength: Double = 0.0
    private var travelledOnLeg: Double = 0.0
    private var plannedStep: Double = 0.0
    private var plannedTarget: LocationIfc? = null
    private var stepStartedAt: Double = Double.NaN

    /**
     * The velocity of the step in flight, as [velocityOf] answered when the step was planned; NaN
     * before the first step of a replication.
     */
    var stepVelocity: Double = Double.NaN
        private set

    /** The draw [velocityOf] answered for the step in flight, before any [stepVelocityRule]; NaN before the first step. */
    internal var stepDraw: Double = Double.NaN
        private set

    /** True while a step is scheduled: the vehicle is moving at [stepVelocity]. */
    internal val isStepInFlight: Boolean
        get() = stepEvent != null

    /**
     * Turns a step's draw into the velocity the step is travelled at, or null to travel it at the draw. Set by the
     * vehicle while it has a speed policy.
     */
    internal var stepVelocityRule: ((step: PlannedStep, sampled: Double) -> Double)? = null

    /** Told how the journey goes, while the vehicle has movement listeners. */
    internal var callbacks: MovementCallbacks? = null

    /** Asked at each step boundary whether the vehicle may go on, while the vehicle has movement gates. */
    internal var boundaryCheck: (() -> BoundaryVerdict)? = null

    // the velocity the leg's last movement event was drawn at, so that a step at another velocity is drawn too
    // a redirection asked for while a step was in flight, not yet told to the listeners
    private var myRedirectionUntold = false

    private var myLegDrawnVelocity: Double = Double.NaN

    private var myDistanceTravelled: Double = 0.0
    private var myOperatingTime: Double = 0.0
    private var myHalted: Boolean = false

    /** True while the vehicle is stopped short of where it was going, with nothing scheduled. */
    val isHalted: Boolean
        get() = myHalted

    /** True while a journey is under way, whether or not it is halted. */
    val isTravelling: Boolean
        get() = destination != null

    /**
     * A veto asked at every step boundary: may the vehicle go on past this one?
     *
     * What a guide path's movement gate is, on a substrate whose decision points are interpolation
     * steps rather than zone boundaries. Answering false stops the vehicle where it stands, exactly
     * as [halt] does -- so a flat battery or a breakdown is discovered part way through a journey
     * rather than at the end of it, which is the whole reason a substrate has decision points at
     * all. Null asks nothing, which is the default and costs nothing.
     */
    @Deprecated(
        "A movable resource keeps its stop-or-go gates by name: use MovableResource.addMovementGate.",
        level = DeprecationLevel.WARNING
    )
    var continuationGate: (() -> Boolean)?
        get() = myPublicGate
        set(value) {
            myPublicGate = value
        }

    private var myPublicGate: (() -> Boolean)? = null

    /** How far the vehicle has travelled this replication. Never decreases. */
    val distanceTravelled: Double
        get() = myDistanceTravelled

    /** How long it has spent travelling this replication. Never decreases. */
    val operatingTime: Double
        get() = myOperatingTime

    /**
     * Sends the vehicle to [to] and hands back the queue to wait in.
     *
     * A second call while a journey is under way is a **redirection**, not an error: the target
     * changes and the running step chain re-plans from wherever the vehicle is when its current step
     * completes. The odometer keeps growing across it, because a vehicle that turns round has still
     * covered the ground it covered.
     *
     * @return the queue to suspend [waitingFor] in, or null when the vehicle was already there
     */
    fun beginTravelTo(to: LocationIfc, waitingFor: ProcessModel.Entity): HoldQueue? {
        require(path.isReachable(to)) {
            "(${this.name}) cannot reach (${to.name}) through its own geometry."
        }
        val underway = isTravelling && !myHalted
        if (!underway && path.distanceBetween(path.positionNow, to) <= ARRIVAL_TOLERANCE) {
            // halted, and sent to where it stands, whether or not it was going there: the journey ends here, and
            // whoever it kept waiting is woken
            if (myHalted) {
                // told as a new journey when it is one, or when a redirection there was never told
                val redirected = myRedirectionUntold || destination?.isLocationEqualTo(to) != true
                myHalted = false
                myRedirectionUntold = false
                callbacks?.resumed()
                if (redirected) callbacks?.journeyStarted(to)
                arrive(to)
            }
            return null
        }
        val wasHalted = myHalted
        waiter = waitingFor
        destination = to
        myHalted = false
        if (wasHalted) callbacks?.resumed()
        if (underway) {
            // a redirection of a journey under way is told when it takes effect: at the next boundary, or, when a
            // halt comes first, as the resumed journey plans its leg
            myRedirectionUntold = to !== plannedTarget
        } else {
            myRedirectionUntold = false
            callbacks?.journeyStarted(to)
        }
        // A journey already stepping re-plans at its next boundary, which is what makes a second
        // call a redirection rather than a restart.
        if (stepEvent == null) planLeg()
        // a listener may have ended the journey as it began, and then there is nothing to wait for
        return if (isTravelling) travelQ else null
    }

    /**
     * Stops the vehicle where it stands and wakes whoever was waiting for it.
     *
     * Whoever called this owns starting it again, through [resumeHalted] or a fresh [beginTravelTo].
     * Harmless when no journey is under way.
     */
    fun halt() = halt(keepWaiter = false)

    /**
     * Stops the vehicle where it stands. With [keepWaiter] whoever was waiting is left waiting, to be woken when the
     * journey, resumed later, ends.
     */
    internal fun halt(keepWaiter: Boolean) {
        if (!isTravelling || myHalted) return
        cancelPendingStep()
        // The vehicle was moving right up to this instant, so it is credited with the part of the
        // step it had actually made. A *redirection* completes the step it interrupts instead,
        // because a redirection does not stop the vehicle and something between two places cannot
        // stop and turn; a halt does stop it, here, now.
        creditPartOfAStep()
        // no step is in flight now, so a journey ended while it stands halted is credited with nothing more
        stepStartedAt = Double.NaN
        myHalted = true
        emitMoveEnded(path.positionNow)
        onJourneyEnded?.invoke()
        callbacks?.halted(path.positionNow)
        if (!keepWaiter) endTheWait()
    }

    /**
     * Ends the journey under way, halted or not, where the vehicle stands, waking no one: for a vehicle whose driver
     * was terminated. A vehicle on its way is halted first, so it is credited with the ground it covered. Harmless
     * when no journey is under way.
     */
    internal fun abandonJourney() {
        if (!isTravelling) return
        halt(keepWaiter = true)
        myHalted = false
        myRedirectionUntold = false
        destination = null
        plannedTarget = null
        legFrom = null
        waiter = null
    }

    /** True when the journey under way has an entity recorded as waiting for it, terminated since or not. */
    internal val hasWaiter: Boolean
        get() = waiter != null

    /** True when an entity other than [entity], itself not terminated, is waiting for the journey under way. */
    internal fun isAwaitedByOtherThan(entity: ProcessModel.Entity): Boolean {
        val w = waiter ?: return false
        return w !== entity && w.isSuspended
    }

    /** Starts a halted vehicle again from where it stopped. Harmless on one that is not halted. */
    fun resumeHalted() {
        if (!myHalted) return
        myHalted = false
        callbacks?.resumed()
        if (isTravelling && stepEvent == null) planLeg()
    }

    /** Forgets any journey and zeroes the odometers, at the start of every replication. */
    override fun beforeReplication() {
        super.beforeReplication()
        cancelPendingStep()
        destination = null
        plannedTarget = null
        legFrom = null
        waiter = null
        myHalted = false
        myRedirectionUntold = false
        myDistanceTravelled = 0.0
        myOperatingTime = 0.0
        travelledOnLeg = 0.0
        stepVelocity = Double.NaN
        stepDraw = Double.NaN
        myLegDrawnVelocity = Double.NaN
    }

    /**
     * Records a journey this machinery did not make.
     *
     * For a substrate that also moves the same vehicle another way -- notably the free-path
     * `move()` verbs, which are one delay and have always been -- so that a vehicle's odometers
     * are about the vehicle rather than about which verb happened to move it.
     */
    fun recordExternalMove(distance: Double, duration: Double) {
        require(distance >= 0.0) { "A recorded distance cannot be negative, but was $distance." }
        require(duration >= 0.0) { "A recorded duration cannot be negative, but was $duration." }
        myDistanceTravelled += distance
        myOperatingTime += duration
    }

    /**
     * Takes the step in flight off the calendar, if there is one that is still on it.
     *
     * The guard matters at the start of a replication: a vehicle that was mid-journey when the
     * previous horizon fell still holds a reference to a step that the executive has already
     * discarded, and cancelling an event that is not scheduled raises. Found by the first study to
     * run more than one replication with a vehicle still moving at the end of it.
     */
    private fun cancelPendingStep() {
        val e = stepEvent
        stepEvent = null
        if (e != null && e.isScheduled) e.cancel = true
    }

    /** Starts a leg from wherever the vehicle is now to wherever it is now going. */
    private fun planLeg() {
        val to = destination ?: return
        if (myRedirectionUntold) {
            myRedirectionUntold = false
            callbacks?.journeyStarted(to)
            // a listener that terminated the driver has ended the journey
            if (!isTravelling) return
        }
        val from = path.positionNow
        legFrom = from
        legLength = path.distanceBetween(from, to)
        travelledOnLeg = 0.0
        if (legLength <= ARRIVAL_TOLERANCE) {
            arrive(to)
            return
        }
        myLegDrawnVelocity = Double.NaN
        planNextStep()
        // after the first step is planned, so the leg is drawn at that step's velocity
        emitMovement(from, to, stepVelocity, legLength)
        callbacks?.legStarted(from, to, stepVelocity)
    }

    /**
     * The mover this movement animates, when it is a movable resource. A movable agent-resource is
     * drawn from its agent's position events, so it is left alone here rather than drawn twice.
     */
    private val animatedMover: MovableResource?
        get() = parent as? MovableResource

    private fun moverCaptured(mover: MovableResource): Boolean =
        model.animationSink.captureSpec?.captures(ksl.animation.ElementKind.MOVABLE_RESOURCE, mover.spatialName) ?: true

    /**
     * Emits a movement from [from] to the leg's end [to], [distance] long at [velocity], the same event the classic
     * `move` verbs emit. One per leg keeps the trace small: a renderer interpolates along the leg. A step travelled at
     * another velocity than the leg was last drawn at emits another, from where that step starts, and a redirection or
     * a resume starts a new leg, and so a new event, from the position it had reached. A start part way along a leg
     * is a point the clockwork placed, so the event names no location for it.
     */
    private fun emitMovement(from: LocationIfc, to: LocationIfc, velocity: Double, distance: Double) {
        myLegDrawnVelocity = velocity
        val mover = animatedMover ?: return
        val sink = model.animationSink
        if (!sink.isActive || !moverCaptured(mover)) return
        val duration = distance / velocity
        val mode = when {
            mover.isReturningHome -> ksl.animation.MoverMode.RETURNING_HOME
            mover.isTransporting -> ksl.animation.MoverMode.TRANSPORTING
            else -> ksl.animation.MoverMode.EMPTY
        }
        sink.emit(
            ksl.animation.AnimationEvent.SpatialElementMoved(
                time, mover.spatialName,
                fromX = from.x, fromY = from.y, fromZ = from.z,
                toX = to.x, toY = to.y, toZ = to.z,
                velocity = velocity, duration = duration, arrivalTime = time + duration,
                fromLocationName = from.animationStartName, toLocationName = to.name,
                mode = mode,
                spatialModelName = from.spatialModel.name,
                fromGeo = from.geoPointOrNull(), toGeo = to.geoPointOrNull()
            )
        )
    }

    /** Emits the end of a movement at [at], whether the vehicle arrived there or stopped short. */
    private fun emitMoveEnded(at: LocationIfc) {
        val mover = animatedMover ?: return
        val sink = model.animationSink
        if (!sink.isActive || !moverCaptured(mover)) return
        sink.emit(
            ksl.animation.AnimationEvent.SpatialElementMoveCompleted(
                time, mover.spatialName, at.x, at.y, at.z, at.spatialModel.name, at.geoPointOrNull(),
                toLocationName = at.animationName
            )
        )
    }

    private fun planNextStep() {
        val to = destination ?: return
        val remaining = legLength - travelledOnLeg
        if (remaining <= ARRIVAL_TOLERANCE) {
            arrive(to)
            return
        }
        // A geometry that cannot say where between two places is makes the whole leg one step. The
        // vehicle then waits out the journey and arrives, which is what a free-path move has always
        // done -- and its position is honestly the place it set out from until it gets there.
        val canInterpolate = path.positionAlong(legFrom!!, to, 0.5) != null
        plannedStep = if (canInterpolate) minOf(stepSize, remaining) else remaining
        plannedTarget = to
        stepStartedAt = time
        val draw = velocityOf()
        require(draw > 0.0) { "(${this.name}) was given a velocity of $draw for a step; a velocity must be > 0.0." }
        stepDraw = draw
        val rule = stepVelocityRule
        val velocity = if (rule == null) draw else rule(PlannedStep(path.positionNow, to, plannedStep, remaining), draw)
        stepVelocity = velocity
        // a step at another velocity than the leg was drawn at is drawn from where it starts to the leg's end
        if (!myLegDrawnVelocity.isNaN() && velocity != myLegDrawnVelocity) {
            emitMovement(path.positionNow, to, velocity, remaining)
        }
        stepEvent = schedule(this::advance, plannedStep / velocity)
    }

    // How far the step in flight has gone by now, as the elapsed time at its velocity, at most the whole step.
    private fun coveredOfTheStepNow(): Double = minOf(plannedStep, (time - stepStartedAt) * stepVelocity)

    /**
     * Where the vehicle is along its leg at this instant: the leg's two ends and the fraction of it travelled, or
     * null when no step is in flight. The same computation as the credit for part of a step, without booking or
     * placing anything.
     */
    internal fun legProgressNow(): LegProgress? {
        val from = legFrom ?: return null
        val to = plannedTarget ?: return null
        if (stepStartedAt.isNaN() || stepEvent == null) return null
        val fraction = ((travelledOnLeg + coveredOfTheStepNow()) / legLength).coerceIn(0.0, 1.0)
        return LegProgress(from, to, fraction)
    }

    /**
     * The two ends of the leg under way, or null when none is: the vehicle's heading, readable inside a speed policy
     * or a gate, when no step is in flight.
     */
    internal fun legEndsNow(): Pair<LocationIfc, LocationIfc>? {
        val from = legFrom ?: return null
        val to = plannedTarget ?: return null
        return from to to
    }

    /**
     * Books the fraction of the step in flight that the elapsed time paid for.
     *
     * Without it a vehicle stopped between two decision points would report the position it had at
     * the last one, and its odometer would be short by however far it got after that -- which is
     * the same staleness the seam exists to prevent, arriving through the back door.
     */
    private fun creditPartOfAStep() {
        val from = legFrom ?: return
        val to = plannedTarget ?: return
        if (stepStartedAt.isNaN()) return
        val covered = coveredOfTheStepNow()
        if (covered <= 0.0) return
        travelledOnLeg += covered
        myDistanceTravelled += covered
        myOperatingTime += time - stepStartedAt
        val fraction = (travelledOnLeg / legLength).coerceIn(0.0, 1.0)
        path.positionAlong(from, to, fraction)?.let {
            markPartWay(it, from, to)
            path.placeAt(it)
        }
        plannedStep = 0.0
        stepStartedAt = Double.NaN
    }

    @Suppress("UNUSED_PARAMETER")
    private fun advance(event: KSLEvent<Nothing>) {
        stepEvent = null
        stepStartedAt = Double.NaN
        val planned = plannedTarget ?: return
        val from = legFrom ?: return
        travelledOnLeg += plannedStep
        myDistanceTravelled += plannedStep
        myOperatingTime += plannedStep / stepVelocity
        val fraction = (travelledOnLeg / legLength).coerceIn(0.0, 1.0)
        val next = if (fraction >= 1.0 - 1e-12) planned else path.positionAlong(from, planned, fraction)
        if (next != null) {
            markPartWay(next, from, planned)
            path.placeAt(next)
        }
        callbacks?.stepCompleted(path.positionNow)
        // a listener that terminated the driver has ended the journey
        if (!isTravelling) return
        // Asked here, at the step boundary, and before the next step is planned: a vehicle told it
        // may not go on stops where this step left it.
        val verdict = boundaryCheck?.invoke()
            ?: if (myPublicGate?.invoke() == false) BoundaryVerdict.HALT else BoundaryVerdict.GO
        if (verdict != BoundaryVerdict.GO) {
            halt(keepWaiter = verdict == BoundaryVerdict.HALT_KEEP_WAITER)
            return
        }
        // Re-planning from here is what observes a redirection: `destination` may no longer be the
        // target this step was planned against.
        val to = destination
        when {
            to == null -> Unit
            to !== planned -> planLeg()                     // redirected while this step was in flight; told there
            travelledOnLeg >= legLength - ARRIVAL_TOLERANCE -> arrive(to)
            else -> planNextStep()
        }
    }

    private fun arrive(at: LocationIfc) {
        path.placeAt(at)
        emitMoveEnded(at)
        destination = null
        plannedTarget = null
        legFrom = null
        onJourneyEnded?.invoke()
        callbacks?.arrived(at)
        endTheWait()
    }

    private fun endTheWait() {
        val w = waiter ?: return
        waiter = null
        if (travelQ.contains(w)) travelQ.removeAndResume(w)
    }

    companion object {
        /** Below this a vehicle is treated as being there. In the geometry's own distance units. */
        const val ARRIVAL_TOLERANCE: Double = 1e-9
    }
}

/** A step about to be travelled, as the clockwork plans it: where it starts, where its leg goes, and how far. */
internal class PlannedStep(val from: LocationIfc, val legEnd: LocationIfc, val length: Double, val remainingOnLeg: Double)

/** Where a vehicle is along a leg: its two ends and the fraction of the way travelled. */
internal class LegProgress(val from: LocationIfc, val to: LocationIfc, val fraction: Double)

/** What a step boundary decides: go on, stop, or stop and leave whoever waits waiting. */
internal enum class BoundaryVerdict { GO, HALT, HALT_KEEP_WAITER }

/** What the clockwork tells a vehicle that has movement listeners, at each point of a journey. */
internal interface MovementCallbacks {
    fun journeyStarted(destination: LocationIfc)
    fun legStarted(from: LocationIfc, to: LocationIfc, velocity: Double)
    fun stepCompleted(at: LocationIfc)
    fun halted(at: LocationIfc)
    fun resumed()
    fun arrived(at: LocationIfc)
}
