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

package ksl.modeling.guidedpath.guiderules

import ksl.animation.AnimationCapture
import ksl.animation.AnimationEvent
import ksl.animation.JsonLinesAnimationOutput
import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.guidedpath.GuidedPathTransportSystem
import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.Test
import java.io.StringWriter
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 *  Rules stated in the guided-path guide (`ksl-guidedpath.md`, "...animate it?"):
 *
 *  - an entity's own `moveTo` over a guide-path network records the intersections it passes through
 *    (`waypoints` on `MoveStarted`), so it is drawn along the path;
 *  - positions laid out from link lengths are marked as proposed (`positionsProposed`), and given
 *    coordinates are not.
 */
class GuidedPathGuideRulesTest {

    /** A walker goes from A to C over A-B-C on [network], which a transport system also uses. */
    private class Walk(parent: ModelElement, val network: GuidedPathNetwork) : ProcessModel(parent, "Walk") {
        init {
            spatialModel = network
        }

        val system = GuidedPathTransportSystem(this, network, name = "Sys")

        private inner class Walker : Entity() {
            val p: KSLProcess = process {
                currentLocation = network.requireLocation("A")
                moveTo(network.requireLocation("C"), 1.0)
            }
        }

        override fun initialize() {
            activate(Walker().p)
        }
    }

    private fun capture(network: GuidedPathNetwork): List<AnimationEvent> {
        val model = Model("GuidedPathGuideRules", autoCSVReports = false)
        Walk(model, network)
        model.numberOfReplications = 1
        model.lengthOfReplication = 100.0
        val text = StringWriter()
        AnimationCapture(model, JsonLinesAnimationOutput(text)).use { model.simulate() }
        return text.toString().lines().drop(1).filter { it.isNotBlank() }.map { AnimationEvent.decodeFromLine(it) }
    }

    private fun line(withCoordinates: Boolean): GuidedPathNetwork {
        val b = GuidedPathNetwork.builder("Line")
        if (withCoordinates) {
            b.intersection("A", x = 0.0, y = 0.0).intersection("B", x = 10.0, y = 0.0).intersection("C", x = 10.0, y = 20.0)
        }
        return b.link("AB", "A", "B", length = 10.0, zoneLength = 5.0)
            .link("BC", "B", "C", length = 20.0, zoneLength = 5.0)
            .build()
    }

    @Test
    fun aMoveToOverAGuidePathRecordsTheIntersectionsItPasses() {
        val move = capture(line(withCoordinates = true)).filterIsInstance<AnimationEvent.MoveStarted>().single()
        assertEquals(listOf("B"), move.waypoints.map { it.name })
        assertEquals(10.0, move.waypoints.single().distance)
    }

    @Test
    fun laidOutPositionsAreMarkedProposedAndGivenOnesAreNot() {
        val laidOut = capture(line(withCoordinates = false)).filterIsInstance<AnimationEvent.GuidedPathDefined>().single()
        assertTrue(laidOut.positionsProposed)
        val given = capture(line(withCoordinates = true)).filterIsInstance<AnimationEvent.GuidedPathDefined>().single()
        assertFalse(given.positionsProposed)
    }
}
