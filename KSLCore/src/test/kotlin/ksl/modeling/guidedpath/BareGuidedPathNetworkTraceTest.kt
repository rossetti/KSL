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

package ksl.modeling.guidedpath

import java.nio.file.Files
import java.nio.file.Path
import ksl.animation.AnimationCapture
import ksl.animation.AnimationEvent
import ksl.animation.AnimationInventory
import ksl.animation.CaptureSpec
import ksl.animation.CaptureWindow
import ksl.animation.ElementKind
import ksl.animation.ElementSelector
import ksl.animation.JsonLinesAnimationOutput
import ksl.animation.animationInventory
import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.StringWriter
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 *  A guide-path network that no guide-path space uses is a guide path of its own, keyed by the
 *  network's name: the trace defines it and the inventory lists it, and its key must not clash.
 */
class BareGuidedPathNetworkTraceTest {

    private fun network(name: String): GuidedPathNetwork = GuidedPathNetwork.builder(name)
        .intersection("A", x = 0.0, y = 0.0)
        .intersection("B", x = 30.0, y = 0.0)
        .intersection("C", x = 30.0, y = 40.0)
        .link("AB", "A", "B", length = 30.0, zoneLength = 10.0)
        .link("BC", "B", "C", length = 40.0, zoneLength = 10.0)
        .build()

    /** An entity walks over the bare network [net] from A to C. */
    private class Walkers(parent: ModelElement, val net: GuidedPathNetwork, name: String = "Walkers") : ProcessModel(parent, name) {
        init {
            spatialModel = net
        }

        private inner class Walker : Entity() {
            val walk: KSLProcess = process {
                currentLocation = net.requireLocation("A")
                moveTo(net.requireLocation("C"), 10.0)
            }
        }

        override fun initialize() {
            activate(Walker().walk)
        }
    }

    private fun capture(model: Model, spec: CaptureSpec = CaptureSpec()): List<AnimationEvent> {
        model.numberOfReplications = 2
        model.lengthOfReplication = 20.0
        val text = StringWriter()
        AnimationCapture(model, JsonLinesAnimationOutput(text), capturedReplications = null, captureSpec = spec).use { model.simulate() }
        return text.toString().lines().drop(1).filter { it.isNotBlank() }.map { AnimationEvent.decodeFromLine(it) }
    }

    @Test
    @DisplayName("A bare network is defined as a guide path with no space at each replication's start and a window's start")
    fun aBareNetworkIsDefined() {
        val m = Model("Bare", autoCSVReports = false)
        Walkers(m, network("Floor"))
        val defs = capture(m).filterIsInstance<AnimationEvent.GuidedPathDefined>()
        assertEquals(2, defs.size, "once per replication")
        for (d in defs) {
            assertEquals("Floor", d.networkName)
            assertNull(d.spaceName)
            assertEquals(listOf("A", "B", "C"), d.intersections.map { it.name })
            assertEquals(listOf("AB", "BC"), d.links.map { it.name })
            assertTrue(d.transporters.isEmpty())
        }
        val w = Model("BareWindow", autoCSVReports = false)
        Walkers(w, network("Floor"))
        val windowed = capture(w, CaptureSpec(captureWindow = CaptureWindow(5.0, 20.0)))
            .filterIsInstance<AnimationEvent.GuidedPathDefined>()
        assertTrue(windowed.isNotEmpty() && windowed.all { it.simTime >= 5.0 && it.spaceName == null })
    }

    @Test
    @DisplayName("A capture that leaves out the bare network's key writes no guide path for it")
    fun anExcludedBareNetworkIsNotDefined() {
        val m = Model("BareExcluded", autoCSVReports = false)
        Walkers(m, network("Floor"))
        val events = capture(m, CaptureSpec(exclude = listOf(ElementSelector(ElementKind.GUIDED_PATH, "Floor"))))
        assertTrue(events.none { it is AnimationEvent.GuidedPathDefined })
        assertTrue(events.any { it is AnimationEvent.SpatialModelDefined && it.name == "Floor" })
    }

    @Test
    @DisplayName("A network a guide-path space uses is never bare, even when that space is left out of the capture")
    fun aSpacesNetworkIsNotBare() {
        val m = Model("Spaced", autoCSVReports = false)
        val walkers = Walkers(m, network("Floor"))
        GuidedPathTransportSystem(m, walkers.net, name = "Sys")
        val events = capture(m, CaptureSpec(exclude = listOf(ElementSelector(ElementKind.GUIDED_PATH, "Sys"))))
        assertTrue(events.none { it is AnimationEvent.GuidedPathDefined })
        assertTrue(m.animationInventory().guidedPaths.none { it.bare })
    }

    @Test
    @DisplayName("The inventory lists a bare network keyed by its own name")
    fun theInventoryListsABareNetwork() {
        val m = Model("BareInventory", autoCSVReports = false)
        Walkers(m, network("Floor"))
        val info = m.animationInventory().guidedPaths.single()
        assertTrue(info.bare)
        assertEquals("Floor", info.spaceName)
        assertEquals("Floor", info.networkName)
        assertEquals(3, info.intersections.size)
        assertTrue(info.transporters.isEmpty())
    }

    @Test
    @DisplayName("A bare network named like a guide-path space, or like another bare network, is left out of the inventory and refused for capture")
    fun clashingKeysAreRefusedForCapture() {
        val m = Model("Clash", autoCSVReports = false)
        Walkers(m, network("Floor"))
        GuidedPathTransportSystem(m, network("Other"), name = "Floor")
        assertEquals(1, AnimationInventory.guidedPathKeyConflicts(m).size)
        assertEquals(listOf("Floor"), m.animationInventory().guidedPaths.map { it.spaceName }, "only the space's guide path")
        m.modelDescriptor() // the model can still be described, loaded and run
        assertThrows<IllegalArgumentException> { AnimationCapture(m, JsonLinesAnimationOutput(StringWriter())) }

        val two = Model("TwoBare", autoCSVReports = false)
        Walkers(two, network("Floor"), "First")
        Walkers(two, network("Floor"), "Second")
        assertEquals(1, AnimationInventory.guidedPathKeyConflicts(two).size)
        assertTrue(two.animationInventory().guidedPaths.isEmpty())
        two.numberOfReplications = 1
        two.lengthOfReplication = 20.0
        two.simulate() // runs without animation
        assertThrows<IllegalArgumentException> { AnimationCapture(two, JsonLinesAnimationOutput(StringWriter())) }

        val fine = Model("Fine", autoCSVReports = false)
        Walkers(fine, network("Floor"))
        assertTrue(AnimationInventory.guidedPathKeyConflicts(fine).isEmpty())
    }

    @Test
    @DisplayName("A capture refused for clashing guide paths leaves an existing trace file as it was and starts no writer")
    fun aRefusedCaptureTouchesNoFile(@TempDir dir: Path) {
        val m = Model("ClashToFile", autoCSVReports = false)
        Walkers(m, network("Floor"))
        GuidedPathTransportSystem(m, network("Other"), name = "Floor")
        fun writers() = Thread.getAllStackTraces().keys.filter { it.name == "ksl-animation-writer" }.toSet()
        val before = writers()
        val file = dir.resolve("run.atf")
        Files.writeString(file, "an earlier trace")
        assertThrows<IllegalArgumentException> { AnimationCapture.toFile(m, file, AnimationCapture.Mode.ASYNC) }
        assertEquals("an earlier trace", Files.readString(file))
        assertTrue((writers() - before).isEmpty())
        val text = StringWriter()
        assertThrows<IllegalArgumentException> { AnimationCapture(m, JsonLinesAnimationOutput(text)) }
        assertEquals("", text.toString(), "no header is written")
    }

    @Test
    @DisplayName("A capture refused for its queue capacity leaves an existing trace file as it was")
    fun aCaptureWithNoQueueCapacityTouchesNoFile(@TempDir dir: Path) {
        val file = dir.resolve("run.atf")
        Files.writeString(file, "an earlier trace")
        val m = Model("NoCapacity", autoCSVReports = false)
        assertThrows<IllegalArgumentException> { AnimationCapture.toFile(m, file, AnimationCapture.Mode.ASYNC, asyncCapacity = 0) }
        assertEquals("an earlier trace", Files.readString(file))
        AnimationCapture.toFile(m, file, AnimationCapture.Mode.MEMORY, asyncCapacity = 0).close() // not used by this mode
    }
}
