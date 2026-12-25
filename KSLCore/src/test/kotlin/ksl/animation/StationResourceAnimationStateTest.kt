package ksl.animation

import ksl.modeling.entity.CapacitySchedule
import ksl.modeling.station.FailureEffect
import ksl.modeling.station.SResourceWithFailures
import ksl.modeling.station.SResourceWithSchedule
import ksl.modeling.station.StationNetwork
import ksl.simulation.Model
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.Test
import java.io.StringWriter
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * The animation trace of a station resource follows each of its state changes: a seize or
 * release, a capacity change from a schedule (off shift shows as "Inactive"), and a failure
 * and its repair, whatever the failure's effect.
 */
class StationResourceAnimationStateTest {

    /** Runs one replication of 20 time units under capture; returns the resource's state events. */
    private fun stateEvents(
        spec: CaptureSpec = CaptureSpec(), build: (Model, StationNetwork) -> Unit
    ): List<AnimationEvent.ResourceStateChanged> {
        val model = Model("StationResourceStates", autoCSVReports = false)
        val net = StationNetwork(model, "Net")
        build(model, net)
        model.numberOfReplications = 1
        model.lengthOfReplication = 20.0
        val text = StringWriter()
        AnimationCapture(model, JsonLinesAnimationOutput(text), captureSpec = spec).use { model.simulate() }
        val states = text.toString().lines().drop(1).filter { it.isNotBlank() }
            .map { AnimationEvent.decodeFromLine(it) }
            .filterIsInstance<AnimationEvent.ResourceStateChanged>()
            .filter { it.resourceName == "Net:Server:R" }
        // no event repeats, at the same instant, the one just before it
        for (i in 1 until states.size) {
            assertNotEquals(states[i - 1], states[i], "event ${states[i]} repeats the one before it")
        }
        return states
    }

    /** The resource's (time, state) changes: an event that repeats the state just reported changes nothing on screen. */
    private fun stateChanges(build: (Model, StationNetwork) -> Unit): List<String> {
        val states = stateEvents(build = build).map { "${it.simTime} ${it.state}" }
        return states.filterIndexed { i, s -> i == 0 || s.substringAfter(' ') != states[i - 1].substringAfter(' ') }
    }

    @Test
    fun theFirstEventCarriesTheInitialCapacity() {
        val events = stateEvents { _, net ->
            val exit = net.sink("Exit")
            val server = net.singleQStation("Server", ConstantRV(2.0), capacity = 3, nextReceiver = exit)
            net.source("Arrivals", ConstantRV(5.0), firstReceiver = server, maxArrivals = 1)
        }
        assertEquals(3, events.first().capacity)
    }

    @Test
    fun offShiftShowsInactive() {
        val changes = stateChanges { model, net ->
            val exit = net.sink("Exit")
            val resource = SResourceWithSchedule(net, name = "Net:Server:R")
            val server = net.singleQStation("Server", ConstantRV(2.0), nextReceiver = exit, resource = resource)
            val schedule = CapacitySchedule(model)
            schedule.addItem(capacity = 1, duration = 10.0)  // on shift
            schedule.addItem(capacity = 0, duration = 5.0)   // off shift
            schedule.addItem(capacity = 1, duration = 5.0)   // on shift
            resource.useSchedule(schedule)
            net.source("Arrivals", ConstantRV(1.0), firstReceiver = server, maxArrivals = 1)
        }
        // one job served over [1,3]; off shift over [10,15]
        assertEquals(listOf("0.0 Idle", "1.0 Busy", "3.0 Idle", "10.0 Inactive", "15.0 Idle"), changes)
    }

    @Test
    fun failureAndRepairShowWhenIdle() {
        val changes = stateChanges { _, net ->
            val exit = net.sink("Exit")
            val resource = SResourceWithFailures(net, name = "Net:Server:R")
            resource.useTimeBasedFailures(timeToFailure = ConstantRV(5.0), timeToRepair = ConstantRV(3.0))
            resource.failureEffect = FailureEffect.FINISH_THEN_FAIL
            val server = net.singleQStation("Server", ConstantRV(2.0), nextReceiver = exit, resource = resource)
            net.source("Arrivals", ConstantRV(1.0), firstReceiver = server, maxArrivals = 1)
        }
        // one job served over [1,3]; down over [5,8], again over [13,16]
        assertEquals(
            listOf("0.0 Idle", "1.0 Busy", "3.0 Idle", "5.0 Failed", "8.0 Idle", "13.0 Failed", "16.0 Idle"),
            changes
        )
    }

    /** One job in service over (8, 12) while the capacity drops to 0 at 10. */
    private fun jobPastShiftEnd(model: Model, net: StationNetwork) {
        val exit = net.sink("Exit")
        val resource = SResourceWithSchedule(net, name = "Net:Server:R")
        val server = net.singleQStation("Server", ConstantRV(4.0), nextReceiver = exit, resource = resource)
        val schedule = CapacitySchedule(model)
        schedule.addItem(capacity = 1, duration = 10.0)
        schedule.addItem(capacity = 0, duration = 10.0)
        resource.useSchedule(schedule)
        net.source("Arrivals", ConstantRV(8.0), firstReceiver = server, maxArrivals = 1)
    }

    @Test
    fun aUnitInServicePastShiftEndIsCountedBusy() {
        val live = stateEvents(build = ::jobPastShiftEnd).filter { it.simTime in 10.0..11.0 }
        assertEquals(listOf(1 to 0), live.map { it.busyUnits to it.capacity }.distinct())
        val opening = stateEvents(CaptureSpec(captureWindow = CaptureWindow(11.0, 15.0)), ::jobPastShiftEnd).first()
        assertEquals(1 to 0, opening.busyUnits to opening.capacity)
    }

    @Test
    fun aFailedIdleResourceHasNoBusyUnits() {
        fun failing(model: Model, net: StationNetwork) {
            val exit = net.sink("Exit")
            val resource = SResourceWithFailures(net, 3, name = "Net:Server:R")
            resource.useTimeBasedFailures(timeToFailure = ConstantRV(5.0), timeToRepair = ConstantRV(30.0))
            resource.failureEffect = FailureEffect.FINISH_THEN_FAIL
            val server = net.singleQStation("Server", ConstantRV(2.0), nextReceiver = exit, resource = resource)
            net.source("Arrivals", ConstantRV(50.0), firstReceiver = server) // none before the end
        }
        val failed = stateEvents(build = ::failing).last()
        assertEquals("Failed" to 0, failed.state to failed.busyUnits)
        val opening = stateEvents(CaptureSpec(captureWindow = CaptureWindow(6.0, 10.0)), ::failing).first()
        assertEquals("Failed" to 0, opening.state to opening.busyUnits)
    }
}
