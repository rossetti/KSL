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

/**
 * Sets a vehicle's velocity from the state of the model, at the boundaries its movement engine already has: each
 * zone claimed on a guide path, and each step of a journey on a free path. The speed is fixed for that zone or step.
 *
 * A policy is given the vehicle's own draw (the context's `sampledVelocity`) and answers the velocity to use. It may
 * read anything, including the proximity queries, but must not change the model: commanding a vehicle from it
 * throws (`Model.isInMovementCallback` is true while it runs). It must not draw from a random stream either, because
 * a draw here would put scenarios compared under common random numbers out of step; the vehicle's draw is given to
 * it for that reason.
 *
 * The type parameter is the context it reads, `GuidedStep` or [FreePathStep]. Both are covariant in the vehicle, so a
 * policy written for `FreePathStep<Any>` serves a movable resource and a fleet vehicle alike.
 */
fun interface SpeedPolicyIfc<in C> {

    /**
     * The velocity for the zone or step described by [context]: finite and greater than zero. Any other answer
     * throws an `IllegalStateException` naming the vehicle, the zone or step, and the value.
     */
    fun velocity(context: C): Double
}

/**
 * What a speed policy is told about a step of a free-path journey, as the step is about to be travelled.
 *
 * @param V the vehicle's type: a [MovableResource], or the fleet vehicle that owns it
 * @property vehicle the vehicle about to make the step
 * @property from where the step starts: where the vehicle was placed last
 * @property legEnd where the leg is going
 * @property stepLength how long the step is, in the spatial model's distance units
 * @property remainingOnLeg the distance from [from] to [legEnd], this step included
 * @property sampledVelocity the vehicle's own draw for this step, under its velocity sampling policy
 */
class FreePathStep<out V>(
    val vehicle: V,
    val from: LocationIfc,
    val legEnd: LocationIfc,
    val stepLength: Double,
    val remainingOnLeg: Double,
    val sampledVelocity: Double
) {
    override fun toString(): String =
        "FreePathStep(vehicle=$vehicle, from=${from.name}, legEnd=${legEnd.name}, stepLength=$stepLength, " +
            "remainingOnLeg=$remainingOnLeg, sampledVelocity=$sampledVelocity)"
}

/**
 * Told how a free-path vehicle's journeys go, through the movement seam (`beginTravelTo`). Every method does nothing
 * unless overridden, so a listener overrides only what it needs.
 *
 * A listener observes. Commanding a vehicle from it throws; schedule an event, even with no delay, and command the
 * vehicle from there. The process verbs (`move`, `moveWith`, `transportWith`) are one delay each and tell nothing.
 *
 * @param V the vehicle's type: a [MovableResource], or the fleet vehicle that owns it
 */
interface FreePathMovementListenerIfc<in V> {

    /** A journey commanded from rest begins, or a redirection takes effect at a step boundary. */
    fun journeyStarted(vehicle: V, destination: LocationIfc) {}

    /** A leg begins, from [from] to [to], at the [velocity] of its first step. */
    fun legStarted(vehicle: V, from: LocationIfc, to: LocationIfc, velocity: Double) {}

    /** A step is completed and the vehicle placed [at] its end, before the movement gates are asked. */
    fun stepCompleted(vehicle: V, at: LocationIfc) {}

    /**
     * The vehicle stopped short [at] where it stands: by the movement gate named [gateName], or, when [gateName] is
     * null, by a call to `halt` or by a fleet's own gate.
     */
    fun halted(vehicle: V, at: LocationIfc, gateName: String?) {}

    /** A halt ends and the journey goes on. A replication that ends with the vehicle halted tells nothing more. */
    fun resumed(vehicle: V) {}

    /** The journey ends with the vehicle [at] its destination. */
    fun arrived(vehicle: V, at: LocationIfc) {}
}

/**
 * A stop-or-go gate asked at every step boundary of a free-path journey: answering false stops the vehicle where it
 * stands, as a halt does. Gates are kept by name on the vehicle; the first that refuses stops it.
 *
 * A gate decides; it must not command a vehicle, which throws.
 */
fun interface FreePathMovementGateIfc {

    /** True when [resource] may go on past the step boundary [at]. */
    fun mayContinue(resource: MovableResource, at: LocationIfc): Boolean
}

/** A point on a plane, as coordinates: where a vehicle is, without making a location. */
class PlanarPosition(val x: Double, val y: Double) {

    /** The straight-line distance to ([x], [y]). */
    fun distanceTo(x: Double, y: Double): Double = kotlin.math.hypot(x - this.x, y - this.y)

    override fun toString(): String = "PlanarPosition(x=$x, y=$y)"
}

/**
 * What a fleet vehicle that owns a movable resource is told about halts by a modeler's movement gate, so that the
 * fleet treats the vehicle as out of service until the halt ends. Set by the fleet; a plain movable resource has none.
 */
internal interface FleetBodyOwner {

    /** The fleet vehicle's name, for messages. */
    val ownerName: String

    /** A modeler's gate halted the body. */
    fun gateHaltStarted()

    /** The halt by a modeler's gate ended. */
    fun gateHaltEnded()
}
