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
import ksl.app.animation.layout.AnimationLayout
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.replay.ReplayModel
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals

class ResourceValueLabelTest {

    @Test
    @DisplayName("A resource's value label gives the capacity in force, 0 while it is off shift")
    fun theLabelGivesTheCapacityInForce() {
        val events = listOf(
            AnimationEvent.ResourceStateChanged(1.0, "Clerk", "Busy", busyUnits = 1, capacity = 1),
            AnimationEvent.ResourceStateChanged(2.0, "Clerk", "Busy", busyUnits = 1, capacity = 0),
            AnimationEvent.ResourceStateChanged(3.0, "Clerk", "Inactive", busyUnits = 0, capacity = 0)
        )
        val layout = AnimationLayout(resources = listOf(ResourceLayoutElement("Clerk", LayoutPoint(0.0, 0.0), showValue = true)))
        val builder = SceneBuilder(ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), events)))
        fun label(t: Double) = builder.labels(t, false).single { it.isValue }.text.text
        assertEquals(listOf("1/1", "1/0", "0/0"), listOf(1.5, 2.5, 3.5).map(::label))
    }
}
