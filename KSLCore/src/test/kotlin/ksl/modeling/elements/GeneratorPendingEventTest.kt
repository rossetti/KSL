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

package ksl.modeling.elements

import ksl.modeling.nhpp.NHPPPiecewiseRateFunctionEventGenerator
import ksl.modeling.nhpp.PiecewiseConstantRateFunction
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import ksl.utilities.random.rvariable.ExponentialRV
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 *  What suspending, resuming, turning off and a changed ending time do to a generator's next event.
 *
 *  A generator's pending event is the one it scheduled last, not only its first: suspending or turning
 *  off the generator cancels it, and `isEventPending` reports it, after the first event as before it.
 */
class GeneratorPendingEventTest {

    private class Arrivals(parent: ModelElement, nhpp: Boolean) : ModelElement(parent, "Arrivals") {
        val times = mutableListOf<Double>()
        val pendingAt = mutableMapOf<Double, Boolean>()

        val generator: EventGeneratorIfc = if (nhpp) {
            // a very high constant rate, so the arrivals come quickly
            NHPPPiecewiseRateFunctionEventGenerator(
                this, { times.add(time) },
                PiecewiseConstantRateFunction(doubleArrayOf(100.0), doubleArrayOf(20.0)), 3, name = "Gen"
            )
        } else {
            EventGenerator(this, { times.add(time) }, ConstantRV(1.0), ConstantRV(1.0), name = "Gen")
        }

        override fun initialize() {
            times.clear()
            schedule(::look, 0.5)
            schedule(::look, 1.5)
            schedule(::suspend, 2.5)
            schedule(::resume, 5.5)
            schedule(::turnOff, 7.7)
        }

        private fun look(e: KSLEvent<Nothing>) {
            pendingAt[time] = generator.isEventPending
        }

        private fun suspend(e: KSLEvent<Nothing>) {
            generator.suspend()
            pendingAt[time] = generator.isEventPending
        }

        private fun resume(e: KSLEvent<Nothing>) {
            generator.resume()
        }

        private fun turnOff(e: KSLEvent<Nothing>) {
            generator.turnOffGenerator()
            pendingAt[time] = generator.isEventPending
        }
    }

    private fun run(nhpp: Boolean): Arrivals {
        val m = Model("Pending", autoCSVReports = false)
        val a = Arrivals(m, nhpp)
        m.numberOfReplications = 1
        m.lengthOfReplication = 20.0
        m.simulate()
        return a
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun theLatestEventIsThePendingOne(nhpp: Boolean) {
        val a = run(nhpp)
        assertEquals(true, a.pendingAt[0.5], "pending before the first event")
        assertEquals(true, a.pendingAt[1.5], "pending after the first event")
        assertEquals(false, a.pendingAt[2.5], "pending after suspend")
        assertEquals(false, a.pendingAt[7.7], "pending after turning off")
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun noArrivalWhileSuspendedOrAfterTurningOff(nhpp: Boolean) {
        val a = run(nhpp)
        assertEquals(0, a.times.count { it > 2.5 && it <= 5.5 }, "arrivals while suspended: ${a.times}")
        assertEquals(0, a.times.count { it > 7.7 }, "arrivals after turning off: ${a.times}")
        if (!nhpp) assertEquals(listOf(1.0, 2.0, 6.5, 7.5), a.times)
    }

    /** The times of the events, then of the end action, for a generator ending at 10, with [actions] at their times. */
    private fun timesOf(first: Double, between: Double, vararg actions: Pair<Double, (EventGenerator) -> Unit>): List<Double> {
        val m = Model("Ending", autoCSVReports = false)
        val times = mutableListOf<Double>()
        val g = EventGenerator(
            m, { times.add(m.time) }, ConstantRV(first), ConstantRV(between), timeOfTheLastEvent = 10.0, name = "Gen"
        )
        g.endGeneratorAction = EndGeneratorActionIfc { times.add(-m.time) }
        object : ModelElement(m, "Script") {
            override fun initialize() {
                times.clear()
                for ((t, action) in actions) schedule({ _: KSLEvent<Nothing> -> action(g) }, t)
            }
        }
        m.numberOfReplications = 2
        m.lengthOfReplication = 40.0
        m.simulate()
        return times
    }

    @Test
    fun resumingRedrawsAGapThatRanPastTheEndingTime() {
        // the first event, at 20, is past 10; resumed at 2, the next is 3 later
        assertEquals(
            listOf(5.0, 8.0, -10.0),
            timesOf(20.0, 3.0, 1.0 to { it.suspend() }, 2.0 to { it.resume() })
        )
        // turned off by the modeler, it stays off
        assertEquals(
            listOf(-10.0),
            timesOf(20.0, 3.0, 0.5 to { it.turnOffGenerator() }, 1.0 to { it.suspend() }, 2.0 to { it.resume() })
        )
    }

    @Test
    fun aLaterEndingTimeExtendsTheGenerator() {
        assertEquals(listOf(4.0, 8.0, 12.0, 16.0, -18.0), timesOf(4.0, 4.0, 5.0 to { it.endingTime = 18.0 }))
        // the event at 12 had turned the generator off, and happens after all
        assertEquals(listOf(4.0, 8.0, 12.0, 16.0, -18.0), timesOf(4.0, 4.0, 9.0 to { it.endingTime = 18.0 }))
        assertEquals(listOf(4.0, 8.0, 12.0, 16.0, 20.0, 24.0, 28.0, 32.0, 36.0, 40.0),
            timesOf(4.0, 4.0, 5.0 to { it.endingTime = Double.POSITIVE_INFINITY }))
        // once it has ended, it stays ended
        assertEquals(listOf(4.0, 8.0, -10.0), timesOf(4.0, 4.0, 11.0 to { it.endingTime = 18.0 }))
    }

    @Test
    fun anEarlierEndingTimeCutsTheGeneratorShort() {
        assertEquals(listOf(4.0, -7.0), timesOf(4.0, 4.0, 5.0 to { it.endingTime = 7.0 }))
        // shortened and set back before the end, nothing is lost
        assertEquals(
            listOf(4.0, 8.0, -10.0),
            timesOf(4.0, 4.0, 5.0 to { it.endingTime = 7.0 }, 6.0 to { it.endingTime = 10.0 })
        )
    }

    /**
     *  The event times of three replications of 9, when another element, created before the generator or after it,
     *  does [action] to it in `initialize()`. The end actions are recorded as negative times.
     */
    private fun <G> timesWhenAsked(askedFirst: Boolean, create: (ModelElement, GeneratorActionIfc) -> G, action: (G) -> Unit): List<List<Double>>
            where G : ModelElement, G : EventGeneratorIfc {
        val m = Model("Asked$askedFirst", autoCSVReports = false)
        val times = mutableListOf<Double>()
        val all = mutableListOf<List<Double>>()
        lateinit var g: G
        fun createGenerator() {
            g = create(m) { times.add(m.time) }
            g.endGeneratorAction = EndGeneratorActionIfc { times.add(-m.time) }
        }
        if (!askedFirst) createGenerator()
        object : ModelElement(m, "Asker") {
            override fun initialize() {
                times.clear()
                action(g)
            }

            override fun replicationEnded() {
                all.add(times.toList())
            }
        }
        if (askedFirst) createGenerator()
        m.numberOfReplications = 3
        m.lengthOfReplication = 9.0
        m.simulate()
        return all
    }

    @Test
    fun aGeneratorDoesTheSameWhicheverIsInitializedFirst() {
        val cases = listOf<Triple<Boolean, List<Double>, (EventGenerator) -> Unit>>(
            Triple(false, listOf(1.0, 5.0, 9.0)) { it.turnOnGenerator(1.0) },
            Triple(true, listOf(4.0, 8.0)) { it.turnOnGenerator(1.0) },
            Triple(true, listOf()) { it.turnOffGenerator() },
            Triple(true, listOf()) { it.suspend() },
            Triple(true, listOf(4.0, 8.0)) { it.suspend(); it.resume() },
            Triple(true, listOf(4.0, -5.0)) { it.endingTime = 5.0 },
            Triple(true, listOf(-2.0)) { it.endingTime = 2.0 },
            Triple(true, listOf(4.0)) { it.maximumNumberOfEvents = 1 },
            Triple(true, listOf(4.0, 7.0)) { it.timeBetweenEvents = ConstantRV(3.0) }
        )
        for ((i, case) in cases.withIndex()) {
            val (starts, expected, action) = case
            for (askedFirst in listOf(true, false)) {
                val times = timesWhenAsked(askedFirst, { parent, generatorAction ->
                    EventGenerator(parent, generatorAction, ConstantRV(4.0), ConstantRV(4.0), name = "Gen")
                        .also { it.startOnInitializeOption = starts }
                }, action)
                assertEquals(List(3) { expected }, times, "case $i, asked first: $askedFirst")
            }
        }
    }

    @Test
    fun theOrderOfInitializationDoesNotChangeTheRandomNumbersUsed() {
        val actions = listOf<Triple<Boolean, Double, (EventGenerator) -> Unit>>(
            Triple(true, 100.0) { },
            Triple(true, 100.0) { it.suspend(); it.resume() },
            Triple(true, 100.0) { it.timeBetweenEvents = ConstantRV(3.0) },
            Triple(true, 0.5) { it.endingTime = 6.0 },
            Triple(false, 2.0) { it.turnOnGenerator(4.0); it.endingTime = 8.0 }
        )
        for ((i, case) in actions.withIndex()) {
            val (starts, end, action) = case
            val (first, last) = listOf(true, false).map { askedFirst ->
                timesWhenAsked(askedFirst, { parent, generatorAction ->
                    EventGenerator(parent, generatorAction, ExponentialRV(2.0, 4), ExponentialRV(2.0, 4), name = "Gen").also {
                        it.startOnInitializeOption = starts
                        it.initialEndingTime = end
                    }
                }, action)
            }
            assertEquals(last, first, "case $i")
            assertTrue(first.any { times -> times.any { it > 0.0 } }, "case $i has events")
        }
    }

    /** The event times of [reps] replications of 9 when an element created before the generator does [action] in `beforeReplication()`. */
    private fun timesWhenAskedBeforeEachReplication(
        reps: Int, rate: Double, action: (NHPPPiecewiseRateFunctionEventGenerator) -> Unit
    ): List<List<Double>> {
        val m = Model("AskedBefore", autoCSVReports = false)
        val times = mutableListOf<Double>()
        val all = mutableListOf<List<Double>>()
        lateinit var g: NHPPPiecewiseRateFunctionEventGenerator
        object : ModelElement(m, "Asker") {
            override fun beforeReplication() {
                times.clear()
                action(g)
            }

            override fun replicationEnded() {
                all.add(times.toList())
            }
        }
        g = NHPPPiecewiseRateFunctionEventGenerator(
            m, { times.add(m.time) }, PiecewiseConstantRateFunction(doubleArrayOf(100.0), doubleArrayOf(rate)), 3, name = "Gen"
        )
        m.numberOfReplications = reps
        m.lengthOfReplication = 9.0
        m.simulate()
        return all
    }

    @Test
    fun aRequestBeforeTheResetFindsNothingOfTheLastReplication() {
        // the ending time is put back to its initial value after the request, in every replication
        assertEquals(timesWhenAskedBeforeEachReplication(50, 0.5) { }, timesWhenAskedBeforeEachReplication(50, 0.5) { it.endingTime = 5.0 })
        // the multiplier holds, and one chain of events runs at ten times the rate
        assertEquals(
            timesWhenAskedBeforeEachReplication(50, 0.5) { }.map { it.size },
            timesWhenAskedBeforeEachReplication(50, 0.05) { it.rateMultiplier = 10.0 }.map { it.size }
        )
    }

    @Test
    fun aRequestToTurnOnOutsideAReplicationSchedulesNothing() {
        val m = Model("Outside", autoCSVReports = false)
        val times = mutableListOf<Double>()
        val all = mutableListOf<List<Double>>()
        lateinit var generators: List<EventGeneratorIfc>
        fun ask() = generators.forEach { it.turnOnGenerator(1.0) }
        fun asker(name: String) = object : ModelElement(m, name) {
            override fun beforeReplication() {
                if (name == "First") ask() // before the generators reset
            }

            override fun afterReplication() = ask()
        }
        asker("First")
        generators = listOf(
            EventGenerator(m, { times.add(m.time) }, ConstantRV(4.0), ConstantRV(4.0), name = "Gen"),
            NHPPPiecewiseRateFunctionEventGenerator(
                m, { times.add(m.time) }, PiecewiseConstantRateFunction(doubleArrayOf(100.0), doubleArrayOf(1.0E-9)), 3, name = "NhppGen"
            )
        )
        asker("Last")
        object : ModelElement(m, "Recorder") {
            override fun replicationEnded() {
                all.add(times.toList())
                times.clear()
            }
        }
        m.numberOfReplications = 3
        m.lengthOfReplication = 9.0
        m.simulate()
        ask()
        assertEquals(List(3) { listOf(4.0, 8.0) }, all)
    }

    @Test
    fun aMaximumOfZeroRaisedLaterDoesTheSameWhicheverIsInitializedFirst() {
        val (first, last) = listOf(true, false).map { askedFirst ->
            val m = Model("Raised$askedFirst", autoCSVReports = false)
            val times = mutableListOf<Double>()
            lateinit var g: NHPPPiecewiseRateFunctionEventGenerator
            fun createGenerator() {
                g = NHPPPiecewiseRateFunctionEventGenerator(
                    m, { times.add(m.time) }, PiecewiseConstantRateFunction(doubleArrayOf(100.0), doubleArrayOf(0.3)), 3, name = "Gen"
                )
            }
            if (!askedFirst) createGenerator()
            object : ModelElement(m, "Asker") {
                override fun initialize() {
                    g.maximumNumberOfEvents = 0
                    schedule({ _: KSLEvent<Nothing> -> g.maximumNumberOfEvents = 5 }, 1.0E-6)
                }
            }
            if (askedFirst) createGenerator()
            m.numberOfReplications = 5
            m.lengthOfReplication = 20.0
            m.simulate()
            times
        }
        assertTrue(last.isNotEmpty())
        assertEquals(last, first)
    }

    @Test
    fun aRequestAfterTheEventsOfAReplicationSchedulesNothing() {
        val m = Model("AfterEvents", autoCSVReports = false)
        var events = 0
        val gen = EventGenerator(m, { events++ }, ConstantRV(4.0), ConstantRV(4.0), name = "Gen")
        val nhpp = NHPPPiecewiseRateFunctionEventGenerator(
            m, { events++ }, PiecewiseConstantRateFunction(doubleArrayOf(100.0), doubleArrayOf(3.0)), 3, name = "NhppGen"
        )
        gen.startOnInitializeOption = false
        nhpp.startOnInitializeOption = false
        object : ModelElement(m, "Asker") {
            private fun ask() {
                for (g in listOf(gen, nhpp)) {
                    g.turnOnGenerator(1.0)
                    g.suspend()
                    g.resume()
                }
            }

            override fun replicationEnded() = ask()

            override fun afterReplication() = ask()
        }
        m.numberOfReplications = 3
        m.lengthOfReplication = 9.0
        m.simulate()
        assertEquals(0, events)
    }

    @Test
    fun aGeneratorToldNotToInitializeIsNotStartedByALaterRequest() {
        val m = Model("NotInitialized", autoCSVReports = false)
        var events = 0
        lateinit var g: EventGenerator
        object : ModelElement(m, "Asker") {
            override fun initialize() {
                g.initializationOption = false
                schedule({ _: KSLEvent<Nothing> -> g.maximumNumberOfEvents = 3 }, 5.0)
            }
        }
        g = EventGenerator(m, { events++ }, ConstantRV(1.0), ConstantRV(1.0), name = "Gen")
        g.initialEndingTime = 3.0
        m.numberOfReplications = 2
        m.lengthOfReplication = 9.0
        m.simulate()
        assertEquals(0, events)
    }

    @Test
    fun aModelThatDoesNotInitializeItsElementsStartsNoGenerator() {
        val m = Model("NoInitialize", autoCSVReports = false)
        val times = mutableListOf<Double>()
        val g = EventGenerator(m, { times.add(m.time) }, ConstantRV(1.0), ConstantRV(1.0), name = "Gen")
        g.initialEndingTime = 3.0
        object : ModelElement(m, "Asker") {
            override fun beforeReplication() {
                schedule({ _: KSLEvent<Nothing> -> g.maximumNumberOfEvents = 3 }, 5.0)
            }
        }
        m.replicationInitializationOption = false
        m.numberOfReplications = 2
        m.lengthOfReplication = 9.0
        m.simulate()
        assertEquals(listOf(), times)
    }

    @Test
    fun whetherAGeneratorStartsByItselfChangesOnlyBetweenRuns() {
        val m = Model("StartOption", autoCSVReports = false)
        var events = 0
        val gen = EventGenerator(m, { events++ }, ConstantRV(4.0), ConstantRV(4.0), name = "Gen")
        val nhpp = NHPPPiecewiseRateFunctionEventGenerator(
            m, { events++ }, PiecewiseConstantRateFunction(doubleArrayOf(100.0), doubleArrayOf(3.0)), 3, name = "NhppGen"
        )
        object : ModelElement(m, "Changer") {
            override fun initialize() {
                assertFailsWith<IllegalArgumentException> { gen.startOnInitializeOption = !gen.startOnInitializeOption }
                assertFailsWith<IllegalArgumentException> { nhpp.startOnInitializeOption = !nhpp.startOnInitializeOption }
            }
        }
        m.numberOfReplications = 2
        m.lengthOfReplication = 9.0
        m.simulate()
        assertTrue(events > 4)
        gen.startOnInitializeOption = false
        nhpp.startOnInitializeOption = false
        events = 0
        m.simulate()
        assertEquals(0, events)
    }

    @Test
    fun aRunThatFailedLeavesNoRateMultiplierToTheNext() {
        val m = Model("FailedRun", autoCSVReports = false)
        val g = NHPPPiecewiseRateFunctionEventGenerator(
            m, { }, PiecewiseConstantRateFunction(doubleArrayOf(100.0), doubleArrayOf(0.5)), 3, name = "Gen"
        )
        val seen = mutableListOf<Double>()
        var fail = true
        object : ModelElement(m, "Failing") {
            override fun initialize() {
                seen.add(g.rateMultiplier)
                if (fail) g.rateMultiplier = 2.0
            }

            override fun replicationEnded() {
                check(!fail) { "on purpose" }
            }
        }
        m.numberOfReplications = 1
        m.lengthOfReplication = 9.0
        assertFailsWith<IllegalStateException> { m.simulate() }
        m.endSimulation()
        fail = false
        m.simulate()
        assertEquals(listOf(1.0, 1.0), seen)
    }

    @Test
    fun theInitialEndingTimeChangesOnlyBetweenRuns() {
        val m = Model("InitialEndingTime", autoCSVReports = false)
        val gen = EventGenerator(m, { }, ConstantRV(4.0), ConstantRV(4.0), name = "Gen")
        val nhpp = NHPPPiecewiseRateFunctionEventGenerator(
            m, { }, PiecewiseConstantRateFunction(doubleArrayOf(100.0), doubleArrayOf(0.3)), 3, name = "NhppGen"
        )
        val atStart = mutableListOf<Double>()
        object : ModelElement(m, "Changer") {
            override fun initialize() {
                atStart.add(gen.endingTime)
                atStart.add(nhpp.endingTime)
                assertFailsWith<IllegalArgumentException> { gen.initialEndingTime = 3.0 }
                assertFailsWith<IllegalArgumentException> { nhpp.initialEndingTime = 3.0 }
                gen.endingTime = 5.0
                nhpp.endingTime = 5.0
            }
        }
        gen.initialEndingTime = 7.0
        nhpp.initialEndingTime = 7.0
        m.numberOfReplications = 2
        m.lengthOfReplication = 9.0
        m.simulate()
        // the change made in the first replication does not reach the second, or the initial value
        assertEquals(List(4) { 7.0 }, atStart)
        assertEquals(7.0, gen.initialEndingTime)
        assertEquals(7.0, nhpp.initialEndingTime)
    }

    @Test
    fun anNhppGeneratorDoesTheSameWhicheverIsInitializedFirst() {
        val actions = listOf<Pair<Boolean, (NHPPPiecewiseRateFunctionEventGenerator) -> Unit>>(
            false to { it.turnOnGenerator(1.0) },
            true to { it.turnOnGenerator(1.0) },
            true to { it.turnOffGenerator() },
            true to { it.suspend() },
            true to { it.endingTime = 5.0 },
            true to { it.maximumNumberOfEvents = 1 },
            true to { it.suspend(); it.resume() },
            true to { it.rateMultiplier = 2.0 },
            true to { it.rateMultiplier = 2.0; it.endingTime = 5.0 }
        )
        for ((i, case) in actions.withIndex()) {
            val (starts, action) = case
            val (first, last) = listOf(true, false).map { askedFirst ->
                timesWhenAsked(askedFirst, { parent, generatorAction ->
                    NHPPPiecewiseRateFunctionEventGenerator(
                        parent, generatorAction, PiecewiseConstantRateFunction(doubleArrayOf(100.0), doubleArrayOf(0.3)), 3, name = "Gen"
                    ).also { it.startOnInitializeOption = starts }
                }, action)
            }
            assertEquals(last, first, "case $i")
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun resumingInsideTheActionLeavesOneNextEvent(nhpp: Boolean) {
        val m = Model("InsideAction", autoCSVReports = false)
        val times = mutableListOf<Double>()
        val action = GeneratorActionIfc { g ->
            times.add(m.time)
            if (times.size == 1) {
                g.suspend()
                g.resume()
            }
        }
        lateinit var g: EventGeneratorIfc
        object : ModelElement(m, "Suspender") {
            override fun initialize() {
                schedule({ _: KSLEvent<Nothing> -> if (times.isNotEmpty()) g.suspend() else initialize() }, 0.01)
            }
        }
        g = if (nhpp) {
            NHPPPiecewiseRateFunctionEventGenerator(
                m, action, PiecewiseConstantRateFunction(doubleArrayOf(100.0), doubleArrayOf(1.0)), 3, name = "Gen"
            )
        } else {
            EventGenerator(m, action, ConstantRV(4.0), ConstantRV(4.0), name = "Gen")
        }
        m.numberOfReplications = 1
        m.lengthOfReplication = 40.0
        m.simulate()
        assertEquals(1, times.size, "nothing after it was suspended, soon after its first event: $times")
    }

    @Test
    fun anEndingTimeChangedWhileSuspendedAppliesWhenResumed() {
        assertEquals(
            listOf(4.0, 13.0, 17.0, -18.0),
            timesOf(4.0, 4.0, 5.0 to { it.suspend() }, 6.0 to { it.endingTime = 18.0 }, 9.0 to { it.resume() })
        )
    }
}
