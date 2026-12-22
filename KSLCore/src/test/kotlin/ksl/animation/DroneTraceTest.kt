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

import ksl.examples.general.agent.DroneDeliveryExample
import ksl.simulation.Model
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.StringWriter
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The drone example's trace and inventory carry its third dimension. */
class DroneTraceTest {

    private val model = Model("Drones", autoCSVReports = false)
    private val drones = DroneDeliveryExample(model, "drones")

    private val events: List<AnimationEvent> by lazy {
        model.numberOfReplications = 1
        model.lengthOfReplication = 150.0
        val text = StringWriter()
        AnimationCapture(model, JsonLinesAnimationOutput(text), overlays = OverlaySpec(markerPulses = true)).use { model.simulate() }
        text.toString().lines().drop(1).filter { it.isNotBlank() }.map { AnimationEvent.decodeFromLine(it) }
    }

    @Test
    @DisplayName("The volume's space states its height range")
    fun theVolumeStatesItsHeight() {
        val space = events.filterIsInstance<AnimationEvent.SpaceDefined>().single { it.name == drones.space.name }
        assertEquals(Pair(0.0, drones.worldZSize), Pair(space.zMin, space.zMax))
        assertEquals(drones.space.name, model.animationInventory().spaces.single { it.zMax != null }.name)
    }

    @Test
    @DisplayName("The airspace's layers and towers reach the inventory as runs, with their footprints for 2D players")
    fun theAirspaceReachesTheInventory() {
        val info = model.animationInventory().spaces.single { it.name == drones.space.name }
        val voxels = assertNotNull(info.voxelGeometry)
        assertEquals(drones.gridLayers, voxels.layers)
        assertEquals(drones.voxelSize, voxels.cellSize)
        assertEquals(drones.airspace.toSpec(drones.space.name).blockedRuns, voxels.blockedRuns)
        // every blocked column is one run from the ground, whose top layer is the tower's height
        assertTrue(voxels.blockedRuns.all { it.fromLayer == 0 && it.toLayer in setOf(7, 8) })
        assertEquals(drones.airspace.toFlattenedGridGraph().toSpec(drones.space.name), info.geometry)
    }

    @Test
    @DisplayName("The depot and drop-off locations keep their heights, and a marker pulse is written at its drop's height")
    fun locationsAndPulsesKeepTheirHeights() {
        val infos = model.animationInventory().locationInfos.associateBy { it.name }
        assertEquals(drones.voxelCenter(drones.depot).z, infos.getValue("Depot").z)
        drones.deliveryPoints.forEachIndexed { i, v -> assertEquals(drones.voxelCenter(v).z, infos.getValue("Drop ${i + 1}").z) }
        val pulses = events.filterIsInstance<AnimationEvent.MarkerPulsed>()
        assertTrue(pulses.isNotEmpty(), "a delivery completes within the run")
        val dropHeights = drones.deliveryPoints.map { drones.voxelCenter(it).z }.toSet()
        assertTrue(pulses.all { it.z in dropHeights && it.z > 0.0 })
    }
}
