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
package ksl.app.animation.scene

import ksl.animation.AnimationEvent
import ksl.animation.AnimationTraceHeader
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.replay.ReplayModel
import ksl.app.animation.style.VisualStyle
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FleetStateMarkTest {

    private fun markAt(state: String): StateMark? {
        val events = listOf(
            AnimationEvent.FleetVehicleStateChanged(1.0, "Fleet", "Van", bodyName = "Van:Body", state = state)
        )
        val model = ReplayModel.build(AnimationSource(null, AnimationTraceHeader(), events))
        return VehicleSceneParts(model, VisualStyle(null)).fleetStateMark("Van:Body", 2.0)
    }

    @Test
    @DisplayName("A vehicle halted by a movement gate is drawn with the halted ring")
    fun haltedVehicleGetsTheHaltedRing() {
        val mark = markAt("HALTED")
        assertEquals(ObjectState.HALTED, mark?.state)
        assertEquals(markAt("OUT_OF_SERVICE")?.color, mark?.color, "the halted ring is the grey one")
    }

    @Test
    @DisplayName("An available vehicle carries no fleet mark")
    fun availableVehicleHasNoMark() {
        assertNull(markAt("AVAILABLE"))
    }
}
