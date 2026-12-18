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
    private fun stateEvents(build: (Model, StationNetwork) -> Unit): List<AnimationEvent.ResourceStateChanged> {
        val model = Model("StationResourceStates", autoCSVReports = false)
        val net = StationNetwork(model, "Net")
        build(model, net)
        model.numberOfReplications = 1
        model.lengthOfReplication = 20.0
        val text = StringWriter()
        AnimationCapture(model, JsonLinesAnimationOutput(text)).use { model.simulate() }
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
        val states = stateEvents(build).map { "${it.simTime} ${it.state}" }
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
}
