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
package ksl.modeling.agv

import ksl.modeling.fleet.Battery
import ksl.modeling.fleet.FailureModel
import ksl.modeling.fleet.FleetVehicle
import ksl.modeling.fleet.Interruption
import ksl.modeling.fleet.VehicleBodyIfc

import ksl.modeling.entity.HoldQueue
import ksl.modeling.entity.ProcessModel
import ksl.modeling.guidedpath.GuidedMovementListenerIfc
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.guidedpath.GuidedStep
import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.guidedpath.HolderAhead
import ksl.modeling.guidedpath.Link
import ksl.modeling.guidedpath.MovementWait
import ksl.modeling.guidedpath.TransporterPlacement
import ksl.modeling.guidedpath.Zone
import ksl.modeling.guidedpath.VelocitySampling
import ksl.modeling.guidedpath.rules.EndOfZoneControl
import ksl.modeling.guidedpath.rules.ZoneControlRuleIfc
import ksl.modeling.spatial.MovePurpose
import ksl.modeling.spatial.SpeedPolicyIfc
import ksl.utilities.random.rvariable.RVariableIfc

/**
 * A fleet vehicle that runs on a guide path.
 *
 * The binding: it composes a `GuidedTransporter` for its physical presence and supplies it to
 * [FleetVehicle] as a body. Everything else a modeller uses -- assignments, batteries, failures,
 * the manifest, every statistic -- is on the base class and is the same whatever the vehicle runs
 * on.
 *
 * What is left here is exactly what only a guide path has: zones, a physical length measured
 * against them, a velocity that may be redrawn at each one, and a tow that is a journey along a
 * route.
 *
 * @property battery the vehicle's energy store, or null for a vehicle whose charge is not modelled.
 * A vehicle with no battery reports no charging statistics, because a row that measures something
 * the model does not have is a question its reader has to answer for themselves every time.
 * @property failureModel when the vehicle breaks down and how long it takes to repair, or null for
 * a vehicle that does not fail.
 * @param loadCapacity how many loads the vehicle can carry at once. A vehicle given more than one
 * task in a dispatching pass plans a single tour over all of them, in an order the dispatcher's
 * tour policy chooses. The capacity statistics are registered only when this is above one.
 */
open class AgvVehicle @JvmOverloads constructor(
    /** The fleet this vehicle belongs to, as the guide path knows it. */
    val agvSystem: AgvSystem,
    initialPlacement: TransporterPlacement,
    velocity: RVariableIfc,
    lengthInZones: Int = 1,
    zoneControlRule: ZoneControlRuleIfc = EndOfZoneControl(),
    name: String? = null,
    physicalLength: Double? = null,
    loadCapacity: Int = 1,
    battery: Battery? = null,
    failureModel: FailureModel? = null
) : FleetVehicle(agvSystem, name, loadCapacity, battery, failureModel) {

    /**
     * The physical presence on the guide path: zone occupancy, movement, and the utilization
     * statistics that go with them. Composed rather than inherited, for the reason in
     * [FleetVehicle]'s class comment. A modeller never names this.
     */
    internal val transporter: GuidedTransporter = GuidedTransporter(
        agvSystem.spaceSystem, initialPlacement, velocity, lengthInZones, zoneControlRule,
        "${this.name}:Body", physicalLength, loadCapacity
    ).also {
        it.vehicleName = this.name
        // so that a halt by a modeler's gate reaches the fleet
        it.fleetOwner = bodyOwner
    }

    /**
     * The same thing, as the fleet's machinery sees it.
     *
     * Everything above the substrate -- the control loop, the tour, the manifest, the statistics --
     * goes through this, and nothing above the substrate names a transporter. What is left naming
     * one is what only a guide path has, and it is all in this file.
     */
    override val body: VehicleBodyIfc = GuidedPathBody(
        transporter, agvSystem.spaceSystem.holdQueueFor(MovementWait.DRIVING)
    )

    /**
     * How much of the guide path the vehicle covers, in the network's own length units, when it is
     * sized by length rather than by whole zones. Null means it is sized in zones.
     *
     * Passed straight through to the body. It is here for the same reason the passive transporter
     * has it -- a vehicle that fits inside a zone gets its own length back when it reverses out of a
     * dead end -- and it is here at all so that the two paradigms can model the same vehicle. A
     * feature only one of them had would make any comparison between them a comparison of the
     * feature.
     */
    val physicalLength: Double?
        get() = transporter.physicalLength

    /** The zone at the vehicle's leading edge, or null before it has been placed. */
    val frontZone: Zone?
        get() = transporter.frontZone

    /** The direction it faces on a link zone. Ignored at an intersection. */
    val travellingForward: Boolean
        get() = transporter.travellingForward

    /** Every zone it denies to others: the ones it covers, plus the one it is entering. */
    val heldZones: List<Zone>
        get() = transporter.heldZones

    /**
     * How often the velocity is drawn when it is random: once per movement, or once per zone.
     *
     * Delegated to the body, which owns the movement. `PER_MOVE` by default, matching the passive
     * transporter and `MovableResource`.
     */
    var velocitySampling: VelocitySampling
        get() = transporter.velocitySampling
        set(value) {
            transporter.velocitySampling = value
        }

    /**
     * A tow along the guide path: the same routing, zone claiming and blocking an ordinary journey
     * has, at whatever speed somebody is pushing it.
     */
    override fun towJourney(location: String, waiter: ProcessModel.Entity): HoldQueue? =
        agvSystem.spaceSystem.beginJourney(
            transporter, location, MovePurpose.TOW, waiter, MovementWait.DRIVING
        )

    /**
     * Answered from the guide path: a blocked vehicle records the zone or the link it is waiting
     * for, so being in the way is a fact about what this vehicle holds rather than a guess.
     */
    override fun vehiclesObstructed(): List<FleetVehicle> {
        val bodies = agvSystem.spaceSystem.transportersHeldUpBy(transporter)
        if (bodies.isEmpty()) return emptyList()
        return agvSystem.vehicles.filterIsInstance<AgvVehicle>()
            .filter { v -> bodies.any { it === v.transporter } }
    }

    // ---- speed policy, movement listeners and gates ---------------------------------------------

    private var mySpeedPolicy: SpeedPolicyIfc<GuidedStep<AgvVehicle>>? = null

    /**
     * Sets the velocity of each zone from the state of the model, or null, the default, to travel at the vehicle's
     * own draw: asked once for each zone the vehicle claims, with the zone described in a [GuidedStep] that names
     * this vehicle, and never while it is towed. The fleet keeps quoting completion times from [nominalVelocity],
     * the vehicle's own speed. A policy must not command a vehicle or draw from a random stream.
     */
    var speedPolicy: SpeedPolicyIfc<GuidedStep<AgvVehicle>>?
        get() = mySpeedPolicy
        set(value) {
            mySpeedPolicy = value
            transporter.speedPolicy = if (value == null) null else SpeedPolicyIfc { step ->
                value.velocity(GuidedStep(this, step.zone, step.route, step.sampledVelocity))
            }
        }

    private var myMovementListeners: List<GuidedMovementListenerIfc<AgvVehicle>> = emptyList()

    // told by the transporter, and passing each call on with this vehicle in its place
    private val myListenerAdapter = object : GuidedMovementListenerIfc<GuidedTransporter> {
        private fun tell(call: (GuidedMovementListenerIfc<AgvVehicle>) -> Unit) {
            for (l in myMovementListeners) call(l)
        }
        override fun journeyStarted(vehicle: GuidedTransporter, destination: GuidedPathNetwork.Intersection) =
            tell { it.journeyStarted(this@AgvVehicle, destination) }
        override fun zoneClaimed(vehicle: GuidedTransporter, zone: Zone, velocity: Double) =
            tell { it.zoneClaimed(this@AgvVehicle, zone, velocity) }
        override fun zoneEntered(vehicle: GuidedTransporter, zone: Zone) = tell { it.zoneEntered(this@AgvVehicle, zone) }
        override fun blocked(vehicle: GuidedTransporter, awaitedZone: Zone, awaitedLink: Link?) =
            tell { it.blocked(this@AgvVehicle, awaitedZone, awaitedLink) }
        override fun unblocked(vehicle: GuidedTransporter) = tell { it.unblocked(this@AgvVehicle) }
        override fun halted(vehicle: GuidedTransporter, zone: Zone, gateName: String?) =
            tell { it.halted(this@AgvVehicle, zone, gateName) }
        override fun resumed(vehicle: GuidedTransporter) = tell { it.resumed(this@AgvVehicle) }
        override fun arrived(vehicle: GuidedTransporter) = tell { it.arrived(this@AgvVehicle) }
    }

    /**
     * Tells [listener] how this vehicle moves, zone by zone, from now on. A listener observes: commanding a vehicle,
     * or taking or giving back zones, from it throws.
     */
    fun attachMovementListener(listener: GuidedMovementListenerIfc<AgvVehicle>) {
        if (myMovementListeners.any { it === listener }) return
        myMovementListeners = myMovementListeners + listener
        transporter.attachMovementListener(myListenerAdapter)
    }

    /** Stops telling [listener]. */
    fun detachMovementListener(listener: GuidedMovementListenerIfc<AgvVehicle>) {
        myMovementListeners = myMovementListeners.filter { it !== listener }
        if (myMovementListeners.isEmpty()) transporter.detachMovementListener(myListenerAdapter)
    }

    /**
     * Adds [gate] under [name], asked at every zone boundary whether this vehicle may go on, after the fleet's own
     * check and any earlier gate; a gate already under [name] is replaced and keeps its place. A refusal halts the
     * vehicle where it stands: it takes no new work, counts as out of service, and stays there until
     * `resumeHalted` is called, with its journey kept. Not asked while the vehicle is towed. A gate decides; it must
     * not command a vehicle, which throws.
     */
    fun addMovementGate(name: String, gate: (AgvVehicle, Zone) -> Boolean) {
        transporter.addMovementGate(name) { _, zone -> gate(this, zone) }
    }

    /** Removes the gate under [name]; false when there is none. */
    fun removeMovementGate(name: String): Boolean = transporter.removeMovementGate(name)

    /** The names of the modeler's movement gates, in the order they are asked. */
    val movementGateNames: List<String>
        get() = transporter.movementGateNames

    // ---- what is ahead ----------------------------------------------------------------------------

    /**
     * What holds a zone on this vehicle's remaining route within [withinDistance] of its leading edge, nearest
     * first: other vehicles, crossings, closures and crowds. See `GuidedPathSpace.holdersAhead` for how the walk
     * measures.
     */
    fun holdersAhead(withinDistance: Double): List<HolderAhead> =
        agvSystem.spaceSystem.holdersAhead(transporter, withinDistance)

    /** The other vehicles of this fleet holding a zone on this vehicle's remaining route within [withinDistance]. */
    fun vehiclesAhead(withinDistance: Double): List<VehicleAhead> {
        val ahead = agvSystem.spaceSystem.transportersAhead(transporter, withinDistance)
        if (ahead.isEmpty()) return emptyList()
        val byBody = agvSystem.vehicles.filterIsInstance<AgvVehicle>().associateBy { it.transporter }
        return ahead.mapNotNull { h -> byBody[h.holder]?.let { VehicleAhead(it, h.distance) } }
    }

    /**
     * How far along this vehicle's remaining route the nearest other vehicle of its fleet is, or
     * `Double.POSITIVE_INFINITY` when none holds a zone of the route.
     */
    val distanceToVehicleAhead: Double
        get() = vehiclesAhead(Double.MAX_VALUE).firstOrNull()?.distance ?: Double.POSITIVE_INFINITY

    override fun failureInterruption(failureNumber: Int, repairTime: Double): Interruption.Failed =
        Interruption.Failed(
            this, time, currentLocationName, transporter.heldZones, transporter.transporterState,
            currentAssignment?.task, isCarryingALoad,
            failureNumber = failureNumber,
            repairTime = repairTime
        )

    override fun outOfChargeInterruption(): Interruption.OutOfCharge =
        Interruption.OutOfCharge(
            this, time, currentLocationName, transporter.heldZones, transporter.transporterState,
            currentAssignment?.task, isCarryingALoad
        )
}

/**
 * Another vehicle of the fleet holding a zone on a vehicle's remaining route.
 *
 * @property vehicle the vehicle ahead
 * @property distance how far along the route the nearest zone it holds starts, from the leading edge
 */
class VehicleAhead(val vehicle: AgvVehicle, val distance: Double) {
    override fun toString(): String = "VehicleAhead(vehicle=${vehicle.name}, distance=$distance)"
}

/**
 * The name of the element that physically moves for [vehicle]: its guided transporter for an AGV, its
 * movable resource for a free-path vehicle. It is the name the vehicle's movement events carry.
 */
internal fun bodyNameOf(vehicle: ksl.modeling.fleet.FleetVehicle): String? = when (vehicle) {
    is AgvVehicle -> vehicle.transporter.name
    is ksl.modeling.fleet.FreePathVehicle -> vehicle.resource.name
    else -> null
}
