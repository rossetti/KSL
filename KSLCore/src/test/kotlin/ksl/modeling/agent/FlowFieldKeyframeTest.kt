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
import ksl.animation.CaptureWindow
import ksl.animation.OverlaySpec
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A capture window's opening keyframe restates the attached flow fields when the flow-field overlay is on. */
class FlowFieldKeyframeTest {

    private val window = CaptureWindow(2.0, 3.0)

    @Test
    @DisplayName("A windowed trace restates a 2D and a 3D flow field at the window's start when the overlay is on")
    fun restatedWhenOn() {
        val flat = OverlayFixtures.capture(OverlaySpec(flowField = true), window) { OverlayFixtures.Floor(it) }
            .filterIsInstance<AnimationEvent.FlowFieldDefined>()
        assertEquals(listOf(2.0), flat.map { it.simTime })
        assertEquals("floor", flat.single().spaceName)
        val layered = OverlayFixtures.capture(OverlaySpec(flowField = true), window) { OverlayFixtures.Volume(it) }
            .filterIsInstance<AnimationEvent.FlowFieldDefined>()
        assertEquals(listOf(2.0), layered.map { it.simTime })
        assertEquals(3, layered.single().layers)
    }

    @Test
    @DisplayName("A windowed trace writes no flow field when the overlay is off")
    fun absentWhenOff() {
        val events = OverlayFixtures.capture(OverlaySpec.OFF, window) { OverlayFixtures.Volume(it) }
        assertTrue(events.none { it is AnimationEvent.FlowFieldDefined })
    }
}
