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

package ksl.animation

import kotlin.test.assertSame
import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.guidedpath.GuidedPathTransportSystem
import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.guidedpath.GuidedTransporterPoolWithQ
import ksl.modeling.guidedpath.TransporterPlacement
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 *  A run that throws keeps its trace up to the failure in both capture modes, and the trace ends with
 *  a [AnimationEvent.RunEndedAbnormally] event. A cart rides 100 ft at 10 ft/min; the model throws at
 *  t = 5, halfway along.
 */
class AnimationCaptureFailureTest {

    private class Throws(parent: ModelElement, private val fail: Boolean) : ProcessModel(parent, "Throws") {
        private val net = GuidedPathNetwork.builder("AB")
            .intersection("A").intersection("B")
            .link("AB", "A", "B", length = 100.0, zoneLength = 10.0)
            .link("BA", "B", "A", length = 100.0, zoneLength = 10.0)
            .build()
        private val sys = GuidedPathTransportSystem(this, net, name = "Sys")
        private val cart = GuidedTransporter(sys, TransporterPlacement.At("A"), ConstantRV(10.0), name = "Cart")
        private val pool = GuidedTransporterPoolWithQ(this, sys, listOf(cart), name = "Pool")

        init {
            spatialModel = net
        }

        private inner class Part : Entity() {
            val p: KSLProcess = process {
                currentLocation = net.requireLocation("A")
                guidedTransport(pool, "B", "A")
            }
        }

        override fun initialize() {
            activate(Part().p)
            if (fail) schedule<Nothing>({ throw IllegalStateException("the model failed at t = 5") }, 5.0)
        }
    }

    /** Runs the model under a capture in [mode] and returns the trace's events. */
    private fun capture(mode: AnimationCapture.Mode, fail: Boolean): List<AnimationEvent> {
        val trace: Path = Files.createTempFile("capture-failure-$mode", ".atf")
        try {
            val model = Model("CaptureFailure$mode$fail", autoCSVReports = false)
            Throws(model, fail)
            model.numberOfReplications = 1
            model.lengthOfReplication = if (fail) 20.0 else 4.0
            AnimationCapture.toFile(model, trace, mode = mode).use {
                try {
                    model.simulate()
                } catch (_: IllegalStateException) {
                }
            }
            return TraceFileReader.readAll(trace).second
        } finally {
            Files.deleteIfExists(trace)
        }
    }

    @Test
    fun aMemoryTraceOfARunThatThrowsKeepsItsEvents() {
        val events = capture(AnimationCapture.Mode.MEMORY, fail = true)
        assertTrue(events.size > 2, "expected the run's events, got ${events.size}")
        assertTrue(events.any { it is AnimationEvent.ReplicationStarted })
        assertTrue(events.dropLast(1).last().simTime <= 5.0)
    }

    @Test
    fun aRunThatThrowsEndsWithRunEndedAbnormally() {
        for (mode in AnimationCapture.Mode.entries) {
            val events = capture(mode, fail = true)
            assertEquals(AnimationEvent.RunEndedAbnormally(5.0, 1), events.last(), "mode $mode")
            assertFalse(events.any { it is AnimationEvent.ReplicationEnded }, "mode $mode")
            assertFalse(events.any { it is AnimationEvent.ExperimentEnded }, "mode $mode")
            assertEquals(1, events.count { it is AnimationEvent.RunEndedAbnormally }, "mode $mode")
        }
    }

    @Test
    fun anAsyncTraceOfARunThatThrowsIsCompleteWhenCloseReturns() {
        // Each model gets its own experiment name, so compare the events' types and times.
        fun shape(events: List<AnimationEvent>) = events.map { it::class.simpleName to it.simTime }
        val memory = shape(capture(AnimationCapture.Mode.MEMORY, fail = true))
        repeat(5) {
            assertEquals(memory, shape(capture(AnimationCapture.Mode.ASYNC, fail = true)))
        }
    }

    @Test
    fun aNormalRunHasNoMarker() {
        for (mode in AnimationCapture.Mode.entries) {
            val events = capture(mode, fail = false)
            assertFalse(events.any { it is AnimationEvent.RunEndedAbnormally }, "mode $mode")
            assertTrue(events.last() is AnimationEvent.ExperimentEnded, "mode $mode")
        }
    }

    @Test
    fun closeTwiceDoesNotThrow() {
        val trace: Path = Files.createTempFile("capture-close-twice", ".atf")
        try {
            val model = Model("CaptureCloseTwice", autoCSVReports = false)
            Throws(model, fail = true)
            model.numberOfReplications = 1
            model.lengthOfReplication = 20.0
            val capture = AnimationCapture.toFile(model, trace)
            try {
                model.simulate()
            } catch (_: IllegalStateException) {
            }
            capture.close()
            capture.close()
            val output = JsonLinesAnimationOutput.toFile(Files.createTempFile("output-close-twice", ".atf"))
            output.close()
            output.close()
        } finally {
            Files.deleteIfExists(trace)
        }
    }

    @Test
    fun runEndedAbnormallyRoundTrips() {
        val event = AnimationEvent.RunEndedAbnormally(5.0, 1)
        assertEquals(event, AnimationEvent.decodeFromLine(AnimationEvent.encodeToLine(event)))
        assertEquals(
            AnimationEvent.RunEndedAbnormally(2.0, 0),
            AnimationEvent.decodeFromLine("""{"event":"RunEndedAbnormally","simTime":2.0}""")
        )
    }

    @Test
    fun closingOneCaptureLeavesAnotherCapturesSinkAlone() {
        val first: Path = Files.createTempFile("capture-first", ".atf")
        val second: Path = Files.createTempFile("capture-second", ".atf")
        try {
            val model = Model("CaptureTwo", autoCSVReports = false)
            Throws(model, fail = true)
            model.numberOfReplications = 1
            model.lengthOfReplication = 20.0
            val one = AnimationCapture.toFile(model, first, mode = AnimationCapture.Mode.ASYNC)
            val two = AnimationCapture.toFile(model, second, mode = AnimationCapture.Mode.ASYNC)
            try {
                model.simulate()
            } catch (_: IllegalStateException) {
            }
            val secondsSink = model.animationSink
            one.close()
            assertSame(secondsSink, model.animationSink)
            two.close()
            assertSame(NullAnimationSink, model.animationSink)
            val events = TraceFileReader.readAll(second).second
            assertTrue(events.any { it is AnimationEvent.GuidedTransporterMoved })
            assertEquals(AnimationEvent.RunEndedAbnormally(5.0, 1), events.last())
        } finally {
            Files.deleteIfExists(first)
            Files.deleteIfExists(second)
        }
    }
}
