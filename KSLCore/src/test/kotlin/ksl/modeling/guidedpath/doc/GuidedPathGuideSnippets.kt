package ksl.modeling.guidedpath.doc

import ksl.modeling.entity.ProcessModel
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.guidedpath.GuidedPathTransportSystem
import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.guidedpath.GuidedTransporterPoolWithQ
import ksl.modeling.guidedpath.Zone
import ksl.modeling.guidedpath.ZoneAllocation
import ksl.modeling.guidedpath.ZoneHoldActionIfc
import ksl.modeling.guidedpath.ZoneHolderIfc
import ksl.modeling.guidedpath.ZoneRefusal
import ksl.modeling.variable.RandomVariable
import ksl.utilities.random.rvariable.ExponentialRV
import ksl.modeling.guidedpath.ZoneCrossing
import ksl.modeling.guidedpath.rules.BoundedBatchArbiter
import ksl.modeling.guidedpath.LinkType
import ksl.modeling.guidedpath.TransporterPlacement
import ksl.modeling.guidedpath.GuidedPathDeadlockPolicy
import ksl.modeling.guidedpath.exceptions.DeadlockReport
import ksl.modeling.guidedpath.exceptions.GuidedPathDeadlockException
import ksl.modeling.guidedpath.rules.GuidedTransporterAllocationRuleIfc
import ksl.modeling.guidedpath.rules.LeastUsedTransporterRule
import ksl.modeling.guidedpath.rules.ReturnToHomeBaseRule
import ksl.modeling.guidedpath.rules.StartOfZoneControl
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV

/**
 * Compile-only host for every code snippet in `docs/guides/ksl-guidedpath.md`.
 * Each `fun` body is a verbatim snippet (or its body); compiling this file
 * proves every example in the guide references real public APIs.
 *
 * This file is not run as a test — the build only needs to compile it.
 */
@Suppress("UNUSED_VARIABLE", "UNUSED_PARAMETER", "unused")
private object GuidedPathGuideSnippets {

    // -- §3 Quick start: the network -------------------------------------

    fun buildNetwork(): GuidedPathNetwork = GuidedPathNetwork.builder("SimpleAgv")
        .intersection("I1").intersection("I2").intersection("I3").intersection("I4")
        .intersection("I5").intersection("I6").intersection("I7")
        // The main loop, clockwise and one way.
        .link("Link1", "I1", "I2", length = 48.0, zoneLength = 12.0)
        .link("Link2", "I2", "I3", length = 72.0, zoneLength = 12.0)
        .link("Link3", "I3", "I4", length = 48.0, zoneLength = 12.0)
        .link("Link4", "I4", "I1", length = 72.0, zoneLength = 12.0)
        // The spur down to the exit station.
        .link("Spur", "I4", "I5", length = 36.0, zoneLength = 12.0, type = LinkType.SPUR)
        // A parking spur per cart, each one cart long.
        .link("Link5", "I2", "I6", length = 6.0, zoneLength = 6.0, type = LinkType.SPUR)
        .link("Link6", "I3", "I7", length = 6.0, zoneLength = 6.0, type = LinkType.SPUR)
        .station("EntryStation", "I1")
        .station("ExitStation", "I5")
        .build()

    // -- §3 Quick start: the model ---------------------------------------

    class AgvShop(parent: ModelElement) : ProcessModel(parent, "AgvShop") {

        val network = buildNetwork()

        init {
            spatialModel = network
        }

        val system = GuidedPathTransportSystem(this, network, name = "AgvSystem")

        val cart1 = GuidedTransporter(
            system, TransporterPlacement.At("I6"), ConstantRV(10.0), name = "Cart1"
        ).apply { homeBase = "I6" }

        val cart2 = GuidedTransporter(
            system, TransporterPlacement.At("I7"), ConstantRV(10.0), name = "Cart2"
        ).apply { homeBase = "I7" }

        val carts = GuidedTransporterPoolWithQ(
            this, system, listOf(cart1, cart2),
            idleDispositionRule = ReturnToHomeBaseRule(), name = "Carts"
        )

        inner class Part : Entity() {
            val delivery = process(isDefaultProcess = true) {
                currentLocation = network.requireLocation("EntryStation")
                guidedTransport(
                    carts,
                    destination = "ExitStation",
                    pickupLocation = "EntryStation",
                    loadingDelay = ConstantRV(0.5),
                    unLoadingDelay = ConstantRV(0.5)
                )
            }
        }
    }

    // -- §4 How do I…? ----------------------------------------------------

    class DecomposedShop(parent: ModelElement) : ProcessModel(parent, "DecomposedShop") {
        val network = buildNetwork()

        init {
            spatialModel = network
        }

        val system = GuidedPathTransportSystem(this, network, name = "Sys")
        val cart1 = GuidedTransporter(system, TransporterPlacement.At("I6"), ConstantRV(10.0), name = "Cart1")
        val cart2 = GuidedTransporter(system, TransporterPlacement.At("I7"), ConstantRV(10.0), name = "Cart2")

        // …decide which cart gets sent?
        val carts = GuidedTransporterPoolWithQ(
            this, system, listOf(cart1, cart2),
            allocationRule = LeastUsedTransporterRule(),
            idleDispositionRule = ReturnToHomeBaseRule(),
            name = "Carts"
        )

        inner class Part : Entity() {
            // …decompose the transport?
            val decomposed = process("decomposed") {
                val request = requestGuidedTransporter(carts, pickupLocation = "EntryStation")
                delay(1.0)                                        // load by hand, say
                val result = transportBy(request, destination = "ExitStation")
                delay(2.0)                                        // unload
                releaseGuidedTransporter(request, carts)
            }

            // …find out what a journey cost?
            val measured = process("measured") {
                val result = guidedTransport(carts, destination = "ExitStation")
                val lost = result.blockedTime      // time unable to claim the space ahead
                val far = result.routeLength
                val zones = result.zonesTraversed
            }
        }
    }

    // …decide which cart gets sent? — writing your own
    class AlphabeticalDispatchRule : GuidedTransporterAllocationRuleIfc {
        override fun selectTransporter(
            network: GuidedPathNetwork,
            pickup: GuidedPathNetwork.Intersection,
            candidates: List<GuidedTransporter>
        ): GuidedTransporter = candidates.minByOrNull { it.name }!!
    }

    // …model a system on more than one floor?
    fun twoFloors(): GuidedPathNetwork = GuidedPathNetwork.builder("Hospital")
        // Ground floor, one way round.
        .link("G1", "Ground1", "Ground2", length = 60.0, zoneLength = 10.0, beginDirection = 0.0)
        .link("G2", "Ground2", "Ground3", length = 60.0, zoneLength = 10.0, beginDirection = 0.0)
        // First floor, one way round.
        .link("F1", "First1", "First2", length = 60.0, zoneLength = 10.0, beginDirection = 0.0)
        .link("F2", "First2", "First3", length = 60.0, zoneLength = 10.0, beginDirection = 0.0)
        // Two shafts joining the floors, each one zone long. The rest of the builder is ordinary
        // corridors.
        .link("ShaftUp", "Ground3", "First1", length = 40.0, zoneLength = 40.0, beginDirection = 90.0)
        .link("ShaftDown", "First3", "Ground1", length = 40.0, zoneLength = 40.0, beginDirection = 270.0)
        .build()

    // …give a vehicle a physical length?
    fun sizedByLength(system: GuidedPathTransportSystem) {
        GuidedTransporter(
            system, TransporterPlacement.At("I6"), ConstantRV(10.0),
            zoneControlRule = StartOfZoneControl(), name = "Cart", physicalLength = 6.0
        )
    }

    // …find out who is suspended in the middle of a journey?
    fun whoIsSuspended(system: GuidedPathTransportSystem) {
        system.awaitingPickupHoldQ   // standing where they are, while a transporter comes for them
        system.ridingHoldQ           // aboard one
        system.drivingHoldQ          // driving one -- always empty under this paradigm; see below

        system.statisticalReportingForHoldQueues(true)   // for debugging a model that stopped moving
    }

    // …check the subsystem's own bookkeeping?
    fun audit(system: GuidedPathTransportSystem) {
        system.checkInvariants = true          // every clock advance; expensive, for development
        system.auditAtReplicationEnd = true    // once per replication; on by default
    }

    // …change how closely carts may follow one another?
    fun followingClosely(system: GuidedPathTransportSystem) {
        GuidedTransporter(
            system, TransporterPlacement.At("I6"), ConstantRV(10.0),
            lengthInZones = 1, zoneControlRule = StartOfZoneControl(), name = "Cart"
        )
    }

    // …collect congestion statistics per link or per zone?
    class InstrumentedShop(parent: ModelElement) : ModelElement(parent, "InstrumentedShop") {
        val network = buildNetwork()
        val system = GuidedPathTransportSystem(
            this, network, collectLinkStatistics = true, name = "Sys"
        )
    }

    // …handle a deadlock in a parameter sweep?
    fun sweep() {
        for (fleetSize in 1..12) {
            val model = Model("Sweep$fleetSize")
            val shop = buildShop(model, fleetSize)
            model.numberOfReplications = 30
            try {
                model.simulate()
                record(fleetSize, shop.systemTime.acrossReplicationStatistic.average)
            } catch (e: GuidedPathDeadlockException) {
                // A domain outcome, not a defect: this fleet size cannot run on this layout.
                recordInfeasible(fleetSize, e.report)
            }
        }
    }

    // …handle a deadlock in a parameter sweep? (counting deadlocks instead)
    fun sweepCountingDeadlocks() {
        for (fleetSize in 1..12) {
            val model = Model("Sweep$fleetSize")
            val shop = buildShop(model, fleetSize)
            shop.system.deadlockPolicy = GuidedPathDeadlockPolicy.END_REPLICATION
            model.numberOfReplications = 30
            model.simulate()
            recordDeadlocks(
                fleetSize,
                shop.system.numDeadlocksDetected.acrossReplicationStatistic.average,   // fraction deadlocked
                shop.system.timeToDeadlock!!.acrossReplicationStatistic.average
            )
        }
    }

    // -- §4 …close an aisle, model a spill, or occupy space -------------

    class CleanupCrew(id: Int) : ZoneHolderIfc {
        override val name: String = "CleanupCrew$id"
        override val awaitedZone: Zone? get() = null   // it never queues for space
    }

    /** Host for the event-view closure snippet: the element that asks is the one told. */
    class MaintainedShop(parent: ModelElement) : ModelElement(parent, "MaintainedShop"),
        ZoneHoldActionIfc {

        val network = buildNetwork()
        val space = GuidedPathTransportSystem(this, network, name = "MaintainedSystem")
        // Wrapped in a RandomVariable, which is the KSL idiom and not decoration: a bare
        // ExponentialRV as a field is outside the model, so the model cannot control its stream,
        // reset it between experiments, or report it. RandomVariable is a ModelElement and does
        // all three.
        val cleanupTime = RandomVariable(this, ExponentialRV(20.0), "CleanupTime")
        private var nextId = 1

        fun closeTheAisle() {
            space.holdZonesFor(
                CleanupCrew(nextId++), network.link("Link3")!!.zones, cleanupTime.value, this
            )
        }

        /** Checking first is what turns a hopeless closure into a decision. */
        fun closeTheAisleIfItCanDrain(crew: CleanupCrew) {
            val aisle = network.link("Link3")!!
            val parked = space.firstZoneHeldByStationaryVehicle(aisle.zones)
            if (parked != null) {
                cleanElsewhere()              // or dispatch the vehicle, or postpone
            } else {
                space.holdZonesFor(crew, aisle.zones, cleanupTime.value, this)
            }
        }

        /** The three questions a model can ask for itself. */
        fun inspect(crew: CleanupCrew) {
            val aisle = network.link("Link3")!!
            val zone = aisle.zones.first()
            val refusal: ZoneRefusal? = zone.refusalFor(crew)
            val promised: Zone? = space.firstPromisedZone(aisle.zones)
            val parked: Zone? = space.firstZoneHeldByStationaryVehicle(aisle.zones)
        }

        // -- §6 A closure must be given back, and by its allocation -----

        private var mine: ZoneAllocation? = null

        override fun holdBegan(allocation: ZoneAllocation) {
            mine = allocation
        }

        fun cleanupFinished() {
            space.releaseZones(mine!!)      // exactly that hold, and it raises if it is stale
        }

        override fun holdEnded(allocation: ZoneAllocation) = Unit

        private fun cleanElsewhere() = Unit
    }

    /** Host for the process-view closure snippet. */
    class SpillShop(parent: ModelElement) : ProcessModel(parent, "SpillShop") {

        val network = buildNetwork()
        val space = GuidedPathTransportSystem(this, network, name = "SpillSystem")
        val spillQ = ksl.modeling.entity.HoldQueue(this, "SpillQ")
        // Wrapped in a RandomVariable, which is the KSL idiom and not decoration: a bare
        // ExponentialRV as a field is outside the model, so the model cannot control its stream,
        // reset it between experiments, or report it. RandomVariable is a ModelElement and does
        // all three.
        val cleanupTime = RandomVariable(this, ExponentialRV(20.0), "CleanupTime")

        inner class Spill : Entity() {
            val cleanup = process {
                val allocation = seizeZones(space, network.link("Link3")!!.zones, spillQ)
                delay(cleanupTime.value)
                releaseZones(space)
            }
        }
    }

    // -- §4 …let people cross an aisle that vehicles also use -----------

    class CrossingShop(parent: ModelElement) : ProcessModel(parent, "CrossingShop") {

        val network = buildNetwork()
        val system = GuidedPathTransportSystem(this, network, name = "CrossingSystem")
        val walkTime = RandomVariable(this, ExponentialRV(2.0), "WalkTime")

        val crossing = ZoneCrossing(
            this, system, listOf(network.zone("Link3.Zone1")!!),
            arbiter = BoundedBatchArbiter(batchSize = 3, maxWait = 5.0),
            name = "Walkway"
        )
        val walkQ = ksl.modeling.entity.HoldQueue(this, "WalkQ")

        inner class Walker : Entity() {
            val walk = process { crossOnFoot(crossing, walkTime.value, walkQ) }
        }
    }

    // -- §6 A holder is an identity, not a value ------------------------

    class ValueCrew(val id: Int) : ZoneHolderIfc {
        override val name: String = "ValueCrew$id"
        override val awaitedZone: Zone? get() = null
    }

    // Stand-ins for the study's own code, so the sweep snippet compiles as written.
    private class SweptShop(parent: ModelElement, fleetSize: Int) : ModelElement(parent, "SweptShop") {
        val systemTime = ksl.modeling.variable.Response(this, "SystemTime")
        val system = GuidedPathTransportSystem(this, buildNetwork(), name = "Sys")
    }

    private fun buildShop(model: Model, fleetSize: Int): SweptShop = SweptShop(model, fleetSize)
    private fun record(fleetSize: Int, average: Double) = Unit
    private fun recordInfeasible(fleetSize: Int, report: DeadlockReport) = Unit
    private fun recordDeadlocks(fleetSize: Int, fraction: Double, timeToDeadlock: Double) = Unit
}

/** Hosts the snippets of the speed policy, movement listener, gate and what-is-ahead recipes. */
@Suppress("UNUSED_VARIABLE", "UNUSED_PARAMETER", "unused")
private class Plant(parent: ModelElement) : ksl.modeling.entity.ProcessModel(parent, "Plant") {
    val network: GuidedPathNetwork = GuidedPathNetwork.builder("Line")
        .link("AB", "A", "B", length = 100.0, zoneLength = 25.0)
        .build()
    val system = GuidedPathTransportSystem(this, network, name = "Sys")
    val cart = ksl.modeling.guidedpath.GuidedTransporter(system, TransporterPlacement.At("A"), ConstantRV(10.0), name = "Cart")
    val blockedAt = mutableMapOf<String, Double>()

    fun outOfService(transporter: ksl.modeling.guidedpath.GuidedTransporter): Boolean = false

    // -- §4 …stop a transporter where it stands? -------------------------

    fun stop() {
        cart.addMovementGate("service") { transporter, _ -> !outOfService(transporter) }
    }

    // -- §4 …set a transporter's speed from the state of the model? ------

    fun speed() {
        cart.speedPolicy = ksl.modeling.spatial.SpeedPolicyIfc { step ->
            val gap = system.distanceToTransporterAhead(step.vehicle)
            if (gap < 50.0) step.sampledVelocity / 2.0 else step.sampledVelocity
        }
    }

    // -- §4 …watch a transporter move? -----------------------------------

    fun listen() {
        cart.attachMovementListener(object : ksl.modeling.guidedpath.GuidedMovementListenerIfc<ksl.modeling.guidedpath.GuidedTransporter> {
            override fun blocked(
                vehicle: ksl.modeling.guidedpath.GuidedTransporter,
                awaitedZone: ksl.modeling.guidedpath.Zone,
                awaitedLink: ksl.modeling.guidedpath.Link?
            ) {
                blockedAt[vehicle.name] = vehicle.model.time
            }
        })
    }

    inner class SendHomeWhenHalted : ksl.modeling.guidedpath.GuidedMovementListenerIfc<ksl.modeling.guidedpath.GuidedTransporter> {
        override fun halted(vehicle: ksl.modeling.guidedpath.GuidedTransporter, zone: ksl.modeling.guidedpath.Zone, gateName: String?) {
            schedule(this@Plant::sendHome, 0.0, message = vehicle)
        }
    }

    private fun sendHome(e: ksl.simulation.KSLEvent<ksl.modeling.guidedpath.GuidedTransporter>) {}

    // -- §4 …find what is ahead of a transporter? ------------------------

    fun ahead() {
        val ahead = system.holdersAhead(cart, withinDistance = 100.0)
        val gap = system.distanceToTransporterAhead(cart)
    }
}
