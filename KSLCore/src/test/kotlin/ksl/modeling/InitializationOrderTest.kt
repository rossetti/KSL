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

package ksl.modeling

import ksl.modeling.entity.BatchQueue
import ksl.modeling.entity.ProcessModel
import ksl.modeling.entity.Resource
import ksl.modeling.entity.ResourcePool
import ksl.modeling.entity.ResourceSelectionRule
import ksl.modeling.entity.TaskProcessingSystem
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.guidedpath.GuidedPathTransportSystem
import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.guidedpath.TransporterPlacement
import ksl.modeling.guidedpath.Zone
import ksl.modeling.guidedpath.ZoneAllocation
import ksl.modeling.guidedpath.ZoneHoldActionIfc
import ksl.modeling.guidedpath.ZoneHolderIfc
import ksl.modeling.queue.Queue
import ksl.modeling.queue.Queue.Discipline
import ksl.modeling.spatial.DistancesModel
import ksl.modeling.spatial.MovableResource
import ksl.modeling.spatial.SpatialElementIfc
import ksl.modeling.station.GateStation
import ksl.modeling.station.SResource
import ksl.modeling.station.SResourceWithFailures
import ksl.modeling.station.SResourceWithSchedule
import ksl.modeling.station.SingleQStation
import ksl.modeling.variable.AggregateTWResponse
import ksl.modeling.variable.Counter
import ksl.modeling.variable.LevelResponse
import ksl.modeling.variable.Response
import ksl.modeling.variable.TWResponse
import ksl.modeling.variable.Variable
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.observers.ObserverIfc
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 *  What an element does to another in its `initialize()` has the same effect whichever of the two is initialized
 *  first, and lasts only for the replication.
 */
class InitializationOrderTest {

    /**
     *  What [read] gives at the end of each of three replications of 10, when an element created before [create]'s
     *  elements, or after them, does [ask] to them in `initialize()` of the first and third replications.
     */
    private fun <T> results(
        askedFirst: Boolean, create: (ModelElement) -> T, ask: ModelElement.(T) -> Unit, read: (T) -> List<Double>
    ): List<List<Double>> {
        val m = Model("Order$askedFirst", autoCSVReports = false)
        val all = mutableListOf<List<Double>>()
        var created: T? = null
        if (!askedFirst) created = create(m)
        object : ModelElement(m, "Asker") {
            override fun initialize() {
                if (model.currentReplicationNumber != 2) ask(created!!)
            }
        }
        if (askedFirst) created = create(m)
        object : ModelElement(m, "Reader") {
            override fun replicationEnded() {
                all.add(read(created!!))
            }
        }
        m.numberOfReplications = 3
        m.lengthOfReplication = 10.0
        m.simulate()
        return all
    }

    private fun <T> check(
        expected: List<Double>, untouched: List<Double>,
        create: (ModelElement) -> T, ask: ModelElement.(T) -> Unit, read: (T) -> List<Double>
    ) {
        for (askedFirst in listOf(false, true)) {
            assertEquals(listOf(expected, untouched, expected), results(askedFirst, create, ask, read), "asked first: $askedFirst")
        }
    }

    @Test
    fun aVariableKeepsAValueAssignedDuringInitialization() =
        check(listOf(7.0), listOf(2.0), { Variable(it, 2.0, name = "V") }, { it.value = 7.0 }, { listOf(it.value) })

    @Test
    fun aResponseKeepsAValueAssignedDuringInitialization() =
        check(listOf(7.0), listOf(0.0), { Response(it, "R") }, { it.value = 7.0 }, { listOf(it.value) })

    @Test
    fun aTimeWeightedResponseKeepsAValueAssignedDuringInitialization() =
        check(
            listOf(7.0, 7.0), listOf(2.0, 2.0), { TWResponse(it, "TW", initialValue = 2.0) }, { it.value = 7.0 },
            { listOf(it.value, it.withinReplicationStatistic.weightedAverage) }
        )

    @Test
    fun aCounterKeepsWhatIsCountedDuringInitialization() =
        check(listOf(3.0), listOf(0.0), { Counter(it, "C") }, { it.increment(3.0) }, { listOf(it.value) })

    @Test
    fun anAggregateFollowsASourceChangedDuringInitialization() =
        check(
            listOf(3.0, 3.0), listOf(5.0, 5.0),
            { parent ->
                val source = TWResponse(parent, "Source", initialValue = 5.0)
                source to AggregateTWResponse(parent, "Sum").also { it.observe(source) }
            },
            { it.first.decrement(2.0) },
            { listOf(it.second.value, it.second.withinReplicationStatistic.weightedAverage) }
        )

    @Test
    fun aLevelResponseStartsFromTheValueAssignedDuringInitialization() =
        check(
            // above the level over [0,5] and [8,10], or only over [8,10]
            listOf(0.7), listOf(0.2),
            { parent ->
                val v = Variable(parent, name = "Watched")
                object : ModelElement(parent, "Changer") {
                    override fun initialize() {
                        schedule({ _: KSLEvent<Nothing> -> v.value = 0.0 }, 5.0)
                        schedule({ _: KSLEvent<Nothing> -> v.value = 6.0 }, 8.0)
                    }
                }
                v to LevelResponse(v, 4.0, theName = "Level")
            },
            { it.first.value = 6.0 },
            { listOf(it.second.percentTimeAboveLevel.withinReplicationStatistic.weightedAverage) }
        )

    private class Site(val station: SingleQStation, val resource: SResource, val done: MutableList<Double>)

    private fun site(parent: ModelElement, resource: SResource): Site {
        val done = mutableListOf<Double>()
        val station = SingleQStation(parent, ConstantRV(2.0), resource = resource, nextReceiver = { done.add(parent.model.time) }, name = "Station")
        return Site(station, resource, done)
    }

    private fun takeResults(s: Site, vararg more: Double): List<Double> {
        val r = s.done + listOf(
            s.resource.numBusyUnits.withinReplicationStatistic.weightedAverage, s.resource.numTimesSeized.toDouble(),
            s.station.numAtStation.withinReplicationStatistic.weightedAverage
        ) + more.toList()
        s.done.clear()
        return r
    }

    @Test
    fun aStationServesWorkReceivedDuringInitialization() =
        check(
            listOf(2.0, 4.0, 0.4, 2.0, 0.6), listOf(0.0, 0.0, 0.0),
            { site(it, SResource(it, name = "Server")) },
            { s -> repeat(2) { s.station.receive(QObject()) } }, { takeResults(it) }
        )

    @Test
    fun aCapacityChangedDuringInitializationHolds() =
        check(
            listOf(2.0, 2.0, 0.4, 2.0, 0.4, 2.0), listOf(0.0, 0.0, 0.0, 1.0),
            { site(it, SResourceWithSchedule(it, name = "Server")) },
            { s ->
                (s.resource as SResourceWithSchedule).changeCapacity(2)
                repeat(2) { s.station.receive(QObject()) }
            },
            { takeResults(it, (it.resource as SResourceWithSchedule).capacityResponse.withinReplicationStatistic.weightedAverage) }
        )

    @Test
    fun aFailureInterruptsWorkReceivedDuringInitialization() =
        // fails at 1, is repaired at 4 and finishes the unit's last time unit at 5
        check(
            listOf(5.0, 0.2, 2.0, 0.5), listOf(0.0, 0.0, 0.0),
            { p -> site(p, SResourceWithFailures(p, name = "Server").also { it.useTimeBasedFailures(ConstantRV(1.0), ConstantRV(3.0)) }) },
            { s -> s.station.receive(QObject()) },
            { s -> takeResults(s).let { if (it.size > 3) it else listOf(0.0, 0.0, 0.0) } }
        )

    @Test
    fun workReceivedDuringInitializationCountsTowardAFailure() {
        // busy time: fails after 1.5 busy, is repaired 3 later, and finishes the remaining 0.5 at 5
        check(
            listOf(5.0, 0.2, 2.0, 0.5), listOf(0.0, 0.0, 0.0),
            { p -> site(p, SResourceWithFailures(p, name = "Server").also { it.useOperatingTimeBasedFailures(ConstantRV(1.5), ConstantRV(3.0)) }) },
            { s -> s.station.receive(QObject()) }, { takeResults(it) }
        )
        // completions: fails after the first of two, and serves the second from 5 to 7
        check(
            listOf(2.0, 7.0, 0.4, 2.0, 0.9), listOf(0.0, 0.0, 0.0),
            { p -> site(p, SResourceWithFailures(p, name = "Server").also { it.useCountBasedFailures(ConstantRV(1.0), ConstantRV(3.0)) }) },
            { s -> repeat(2) { s.station.receive(QObject()) } }, { takeResults(it) }
        )
    }

    @Test
    fun aUseCompletedDuringInitializationCountsTowardAFailure() =
        // the only use fails the resource at 0, and it is down for 3
        check(
            listOf(1.0, 0.3), listOf(0.0, 0.0),
            { p -> SResourceWithFailures(p, name = "Server").also { it.useCountBasedFailures(ConstantRV(1.0), ConstantRV(3.0)) } },
            {
                it.seize()
                it.release()
            },
            { listOf(it.numTimesFailed.value, it.failedStateProportion.withinReplicationStatistic.weightedAverage) }
        )

    @Test
    fun aGateHoldsWorkReceivedDuringInitialization() =
        check(
            listOf(2.0, 2.0), listOf(0.0, 0.0),
            { GateStation(it, initiallyOpen = false, nextReceiver = { }, name = "Gate") },
            { g -> repeat(2) { g.receive(QObject()) } },
            { listOf(it.numHeld.value, it.numHeld.withinReplicationStatistic.weightedAverage) }
        )

    private class Shop(parent: ModelElement) : ProcessModel(parent, "Shop") {
        val resource = Resource(this, "Worker", capacity = 2).also { it.collectFailureStatistics() }
    }

    @Test
    fun aResourceFailedDuringInitializationStaysFailed() =
        check(
            listOf(1.0, 1.0, 1.0), listOf(0.0, 0.0, 0.0), { Shop(it).resource }, { it.fail() },
            {
                listOf(
                    if (it.isFailed) 1.0 else 0.0, it.model.counter("Worker:NumFailures")!!.value,
                    it.model.response("Worker:PTimeFailed")!!.withinReplicationStatistic.weightedAverage
                )
            }
        )

    @Test
    fun aResourceTakenOffShiftDuringInitializationStaysOff() =
        check(
            listOf(0.0, 0.0, 1.0), listOf(2.0, 2.0, 0.0), { Shop(it).resource }, { it.goOffShift() },
            {
                listOf(
                    it.capacity.toDouble(), it.numActiveUnits.withinReplicationStatistic.weightedAverage,
                    it.proportionOfTimeInactive.withinReplicationStatistic.weightedAverage
                )
            }
        )

    @Test
    fun theCapacityStatisticStartsFromTheInitialCapacityWithoutInitialization() {
        val m = Model("NoInitialization", autoCSVReports = false)
        val resource = Resource(m, "Worker", capacity = 1)
        resource.initialCapacity = 3
        resource.initializationOption = false
        m.numberOfReplications = 2
        m.lengthOfReplication = 10.0
        m.simulate()
        assertEquals(3, resource.capacity)
        assertEquals(3.0, resource.numActiveUnits.acrossReplicationStatistic.average)
    }

    @Test
    fun anObserverOfAMoverSeesItsStartInEitherOrder() {
        for (observerFirst in listOf(false, true)) {
            val m = Model("MoverStart$observerFirst", autoCSVReports = false)
            val space = DistancesModel()
            val a = space.Location("A")
            val b = space.Location("B")
            space.addDistance(a, b, 10.0, symmetric = true)
            m.spatialModel = space
            var atA: TWResponse? = null
            if (observerFirst) atA = TWResponse(m, "AtA")
            val mover = MovableResource(m, a, ConstantRV(1.0), "Mover")
            if (!observerFirst) atA = TWResponse(m, "AtA")
            mover.attachObserver(object : ObserverIfc<SpatialElementIfc> {
                override fun onChange(newValue: SpatialElementIfc) {
                    atA!!.value = if (newValue.currentLocation === a) 1.0 else 0.0
                }
            })
            m.numberOfReplications = 2
            m.lengthOfReplication = 10.0
            m.simulate()
            assertEquals(1.0, atA!!.acrossReplicationStatistic.average, "observer first: $observerFirst")
        }
    }

    private class Aisle(parent: ModelElement) : ModelElement(parent, "Aisle") {
        val network: GuidedPathNetwork = GuidedPathNetwork.builder("Net")
            .link("L1", "A", "B", length = 48.0, zoneLength = 12.0)
            .link("L2", "B", "C", length = 24.0, zoneLength = 12.0)
            .build()
        val system = GuidedPathTransportSystem(this, network, name = "Sys")
        val cart = GuidedTransporter(system, TransporterPlacement.At("A"), ConstantRV(12.0), 1, name = "Cart")
        val crew = object : ZoneHolderIfc {
            override val name: String = "Crew"
            override val awaitedZone: Zone? get() = null
        }
        val ended = mutableListOf<Double>()
        val action = object : ZoneHoldActionIfc {
            override fun holdBegan(allocation: ZoneAllocation) = Unit
            override fun holdEnded(allocation: ZoneAllocation) {
                ended.add(allocation.releasedAt)
            }
        }
    }

    @Test
    fun spaceAskedForDuringInitializationIsHeld() =
        // four zones over [0,5]
        check(
            listOf(5.0, 2.0, 0.0), listOf(0.0, 0.0), { Aisle(it) },
            { it.system.holdZonesFor(it.crew, it.network.link("L1")!!.zones, 5.0, it.action) },
            {
                val r = it.ended + listOf(
                    it.system.numZonesClosed.withinReplicationStatistic.weightedAverage, it.system.numZonesClosed.value
                )
                it.ended.clear()
                r
            }
        )

    @Test
    fun aTransporterSentDuringInitializationArrives() {
        fun at(a: Aisle, name: String) = if (a.cart.currentLocation.name == name) 1.0 else 0.0
        check(listOf(1.0), listOf(0.0), { Aisle(it) }, { it.cart.sendTo("C") }, { listOf(at(it, "C")) })
    }

    private class Tasks(parent: ModelElement) : TaskProcessingSystem(parent, "Tasks") {
        val processor = TaskProcessor(this, name = "Processor")
        fun send() = processor.receive(WorkTask(3.0))
    }

    @Test
    fun aTaskReceivedDuringInitializationIsProcessed() =
        check(listOf(3.0, 1.0), listOf(0.0, 0.0), { Tasks(it) }, { it.send() }, { listOf(it.processor.totalBusyTime, it.processor.numTimesBusy) })

    @Test
    fun aPendingShutdownIsNotCarriedIntoTheNextReplication() =
        // the shutdown is due at 12, after each replication ends
        check(
            listOf(1.0, 0.0), listOf(0.0, 0.0), { Tasks(it) }, { it.processor.scheduleShutDown(12.0) },
            { listOf(if (it.processor.isShutdownPending) 1.0 else 0.0, if (it.processor.isShutDown()) 1.0 else 0.0) }
        )

    @Test
    fun settingsChangedDuringInitializationHoldForTheReplication() {
        val rule = ResourceSelectionRule()
        check(
            listOf(1.0), listOf(0.0),
            { p -> ResourcePool(p, listOf(Resource(p, "R")), name = "Pool") },
            { it.defaultResourceSelectionRule = rule }, { listOf(if (it.defaultResourceSelectionRule === rule) 1.0 else 0.0) }
        )
        check(listOf(5.0), listOf(2.0), { Batches(it).queue }, { it.batchSize = 5 }, { listOf(it.batchSize.toDouble()) })
        check(
            listOf(1.0), listOf(0.0), { Queue<ModelElement.QObject>(it, "Q") }, { it.currentDiscipline = Discipline.LIFO },
            { listOf(if (it.currentDiscipline == Discipline.LIFO) 1.0 else 0.0) }
        )
    }

    private class Batches(parent: ModelElement) : ProcessModel(parent, "Batches") {
        inner class Part : BatchingEntity<Part>()

        val queue = BatchQueue<Part>(this, defaultBatchSize = 2, name = "BQ")
    }

    @Test
    fun aHomeBaseChangedDuringInitializationHolds() {
        val space = DistancesModel()
        val a = space.Location("A")
        val b = space.Location("B")
        space.addDistance(a, b, 10.0, symmetric = true)
        check(
            listOf(1.0), listOf(0.0),
            { p ->
                p.spatialModel = space
                MovableResource(p, a, ConstantRV(1.0), "Mover").also { it.initialHomeBase = a }
            },
            { it.homeBase = b }, { listOf(if (it.homeBase === b) 1.0 else 0.0) }
        )
    }
}
