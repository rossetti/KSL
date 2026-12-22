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

package ksl.modeling.agent

import ksl.animation.AnimationEvent
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The overlays of a 3D agent model reach the trace with their heights; a 2D model writes the defaults. */
class Agent3DOverlayTest {

    private val volume by lazy { OverlayFixtures.capture(OverlayFixtures.ALL) { OverlayFixtures.Volume(it) } }
    private val floor by lazy { OverlayFixtures.capture(OverlayFixtures.ALL) { OverlayFixtures.Floor(it) } }

    @Test
    @DisplayName("A 3D planned path and marker pulse keep their heights")
    fun pathAndPulseHeights() {
        val path = volume.filterIsInstance<AnimationEvent.PlannedPath>().single()
        assertEquals(listOf(5.0, 15.0), path.points.map { it.z })
        assertEquals(15.0, volume.filterIsInstance<AnimationEvent.MarkerPulsed>().single().z)
        assertEquals(listOf(0.0, 0.0), floor.filterIsInstance<AnimationEvent.PlannedPath>().single().points.map { it.z })
        assertEquals(0.0, floor.filterIsInstance<AnimationEvent.MarkerPulsed>().single().z)
    }

    @Test
    @DisplayName("A 3D flow field writes each reachable voxel's distance and layer")
    fun flowFieldLayers() {
        val model = OverlayFixtures.Volume(ksl.simulation.Model("Field", autoCSVReports = false))
        val field = volume.filterIsInstance<AnimationEvent.FlowFieldDefined>().single()
        assertEquals(3, field.layers)
        assertEquals(5.0, field.originZ)
        assertEquals(27, field.cells.size, "every voxel of the open 3 by 3 by 3 grid is reachable")
        for (cell in field.cells) {
            assertEquals(model.field.distances.getValue(Voxel(cell.col, cell.row, cell.layer)), cell.distance)
        }
        val flat = floor.filterIsInstance<AnimationEvent.FlowFieldDefined>().single()
        assertEquals(0, flat.layers)
        assertTrue(flat.cells.all { it.layer == 0 })
    }

    @Test
    @DisplayName("3D velocity and force samples carry their z components, and 2D samples leave them NaN")
    fun vectorZComponents() {
        val samples = volume.filterIsInstance<AnimationEvent.AgentVectorSampled>()
        assertTrue(samples.isNotEmpty())
        val first = samples.first()
        assertEquals(3.0, first.vz)
        assertEquals(0.0, first.fz, "no forces act, so the net force is zero")
        val flat = floor.filterIsInstance<AnimationEvent.AgentVectorSampled>()
        assertTrue(flat.isNotEmpty() && flat.all { it.vz.isNaN() && it.fz.isNaN() })
    }
}
