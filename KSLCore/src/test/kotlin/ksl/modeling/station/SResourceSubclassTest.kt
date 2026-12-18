package ksl.modeling.station

import ksl.modeling.entity.CapacitySchedule
import ksl.simulation.Model
import ksl.utilities.random.rvariable.ConstantRV
import ksl.utilities.random.rvariable.ExponentialRV
import ksl.utilities.random.rvariable.KSLRandom
import ksl.utilities.random.rvariable.UniformRV
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The resource with a schedule and the resource with failures: utilization follows the
 * capacity, failure and repair times come from the model's own random streams, and a
 * resource that preempts its work cannot be seized by a station that cannot preempt.
 */
class SResourceSubclassTest {

    @Test
    fun utilizationFollowsACapacityChangeWhileTheNumberBusyHolds() {
        val m = Model("UtilCapacity", autoCSVReports = false)
        val net = StationNetwork(m, "Net")
        val exit = net.sink("Exit")
        val resource = SResourceWithSchedule(net, capacity = 2, name = "Net:Server:R")
        val server = net.singleQStation("Server", ConstantRV(18.0), nextReceiver = exit, resource = resource)
        val schedule = CapacitySchedule(m)
        schedule.addItem(capacity = 2, duration = 10.0)
        schedule.addItem(capacity = 1, duration = 10.0)
        resource.useSchedule(schedule)
        net.source("Arrivals", ConstantRV(1.0), firstReceiver = server, maxArrivals = 1)
        m.numberOfReplications = 1
        m.lengthOfReplication = 20.0
        m.simulate()
        // one unit busy over [1,19]: utilization 1/2 over [1,10), 1/1 over [10,19)
        assertEquals((9 * 0.5 + 9 * 1.0) / 20.0, resource.utilization.acrossReplicationStatistic.average, 1e-9)
    }

    /** A failing station run of three replications; returns the least, mean and most failures in one. */
    private fun failuresPerReplication(): List<Double> {
        val m = Model("FailureStreams", autoCSVReports = false)
        val net = StationNetwork(m, "Net")
        val exit = net.sink("Exit")
        val resource = SResourceWithFailures(net, name = "Net:Server:R")
        resource.useTimeBasedFailures(ExponentialRV(40.0, 3), UniformRV(2.0, 6.0, 4))
        val server = net.singleQStation("Server", ExponentialRV(0.8, 2), nextReceiver = exit, resource = resource)
        net.source("Arrivals", ExponentialRV(1.0, 1), firstReceiver = server)
        m.numberOfReplications = 3
        m.lengthOfReplication = 2000.0
        m.simulate()
        val across = resource.numTimesFailed.acrossReplicationStatistic
        return listOf(across.min, across.average, across.max)
    }

    @Test
    fun failureTimesComeFromTheModelsOwnStreams() {
        val first = failuresPerReplication()
        // a draw from the failure streams between the runs must not change the second run
        val provider = KSLRandom.DefaultRNStreamProvider
        repeat(1000) { provider.rnStream(3).randU01(); provider.rnStream(4).randU01() }
        val second = failuresPerReplication()
        assertEquals(first, second)
    }

    /** A machine held across a seize, a work delay and a release; fails every 5 time units for 2. */
    private fun seizedMachine(effect: FailureEffect): Pair<Model, SResourceWithFailures> {
        val m = Model("SeizeFailing", autoCSVReports = false)
        val net = StationNetwork(m, "Net")
        val exit = net.sink("Exit")
        val machine = SResourceWithFailures(net, name = "Net:Machine")
        machine.useTimeBasedFailures(ConstantRV(5.0), ConstantRV(2.0))
        machine.failureEffect = effect
        val release = net.releaseStation("Release", machine, nextReceiver = exit)
        val work = net.activityStation("Work", ConstantRV(4.0), nextReceiver = release)
        val seize = net.seizeStation("Seize", machine, nextReceiver = work)
        net.source("Arrivals", ConstantRV(3.0), firstReceiver = seize)
        m.numberOfReplications = 1
        m.lengthOfReplication = 20.0
        return m to machine
    }

    @Test
    fun aSeizeStationRefusesAResourceThatPreemptsItsWork() {
        val (m, machine) = seizedMachine(FailureEffect.PREEMPT_RESUME)
        assertTrue(machine.preemptsWorkInService)
        assertFailsWith<IllegalStateException> { m.simulate() }
    }

    @Test
    fun aSeizeStationUsesAResourceThatFinishesThenFails() {
        // finish-then-fail lets the holder finish, so a seize station can use it
        val (m, machine) = seizedMachine(FailureEffect.FINISH_THEN_FAIL)
        assertFalse(machine.preemptsWorkInService)
        m.simulate()
        assertTrue(machine.numTimesFailed.acrossReplicationStatistic.average > 0.0)
    }

    @Test
    fun aResourceWithoutFailuresDoesNotPreempt() {
        val m = Model("NoFailures", autoCSVReports = false)
        val resource = SResourceWithFailures(m, name = "R")
        assertFalse(resource.preemptsWorkInService)
        assertEquals(FailureEffect.PREEMPT_RESUME, resource.failureEffect)
    }
}
