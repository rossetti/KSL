/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2024  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.app.animation.layout

import ksl.animation.AnimationLayout
import ksl.animation.ElementKind
import ksl.animation.LayoutPoint
import ksl.animation.QueueLayoutElement
import ksl.animation.ResourceLayoutElement
import ksl.animation.ValueDisplayElement
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PresentationEditsTest {

    private val a = MemberRef(MemberKind.RESOURCE, "A")
    private val b = MemberRef(MemberKind.QUEUE, "A:Q")
    private val layout = AnimationLayout(
        queues = listOf(QueueLayoutElement("A:Q", LayoutPoint(100.0, 100.0))),
        resources = listOf(ResourceLayoutElement("A", LayoutPoint(150.0, 100.0))),
        values = listOf(ValueDisplayElement("WIP", LayoutPoint(0.0, 0.0))),
    )

    @Test
    @DisplayName("a thing put in a layer or area leaves the one it was in, and a new one is made at the end")
    fun oneLayerAndOneArea() {
        val p = LayoutPresentation()
            .addToLayer("Floor", listOf(a, b)).addToLayer("Staff", listOf(a))
            .addToArea("Shop", listOf(a, b)).addToArea("Bench", listOf(b), parent = "Shop")
        assertEquals(listOf("Floor" to listOf(b), "Staff" to listOf(a)), p.layers.map { it.name to it.members })
        assertEquals(listOf("Shop" to listOf(a), "Bench" to listOf(b)), p.areas.map { it.name to it.members })
        assertEquals("Shop", p.area("Bench")!!.parent)
        assertEquals(emptyList(), p.validate(layout))
        val out = p.takeOut(listOf(a))
        assertEquals(listOf(emptyList(), emptyList()), listOf(out.layer("Staff")!!.members, out.area("Shop")!!.members))
    }

    @Test
    @DisplayName("removing a layer or area leaves nothing naming it, and an area's sub-areas move up")
    fun removals() {
        val p = LayoutPresentation()
            .addToLayer("Staff", listOf(a))
            .addToArea("Shop", listOf(a)).addToArea("Bench", listOf(b), parent = "Shop")
            .putView(LayoutView("Shop", area = "Shop", hiddenLayers = listOf("Staff"), collapsedAreas = listOf("Shop")))
        val noLayer = p.removeLayer("Staff")
        assertEquals(emptyList(), noLayer.views.single().hiddenLayers)
        val noArea = p.removeArea("Shop", layout)
        assertNull(noArea.area("Bench")!!.parent)
        val view = noArea.views.single()
        assertEquals(emptyList(), view.collapsedAreas)
        assertNull(view.area)
        assertEquals(p.regionOf("Shop", layout), view.frame, "the view frames the place the area covered")
        assertEquals(emptyList(), noArea.validate(layout))
        assertEquals(emptyList(), p.removeView("Shop").views)
    }

    @Test
    @DisplayName("an appearance is put, replaced, renumbered with the background, pruned and removed")
    fun appearanceKeepsStepWithTheLayout() {
        val p = LayoutPresentation()
            .putAppearance(ElementAppearance(MemberKind.RESOURCE, "A", rotation = 90.0))
            .putAppearance(ElementAppearance(MemberKind.BACKGROUND, "2", rotation = 10.0))
            .putAppearance(ElementAppearance(MemberKind.QUEUE, "Gone:Q", height = 1.0))
        assertEquals(90.0, p.appearanceOf(a)?.rotation)
        assertEquals(45.0, p.putAppearance(ElementAppearance(MemberKind.RESOURCE, "A", rotation = 45.0)).appearanceOf(a)?.rotation, "replaced, not added")
        assertEquals(listOf("1"), p.afterIndexRemoved(MemberKind.BACKGROUND, 0).appearance.filter { it.kind == MemberKind.BACKGROUND }.map { it.name })
        assertEquals(listOf(a), p.prunedTo(layout).appearance.map { it.ref }, "what the layout lost loses its appearance")
        assertNull(p.removeAppearance(a).appearanceOf(a))
        assertNull(p.putAppearance(ElementAppearance(MemberKind.RESOURCE, "A")).appearanceOf(a), "an appearance with nothing in it is none")
    }

    @Test
    @DisplayName("an area's boundary moves when all its members move together")
    fun moveWithMembers() {
        val p = LayoutPresentation(areas = listOf(LayoutArea("Shop", members = listOf(a, b), boundary = WorldRect(0.0, 0.0, 10.0, 10.0))))
        assertEquals(WorldRect(5.0, -2.0, 15.0, 8.0), p.moveAreasWith(listOf(a, b), 5.0, -2.0).area("Shop")!!.boundary)
        assertEquals(WorldRect(0.0, 0.0, 10.0, 10.0), p.moveAreasWith(listOf(a), 5.0, -2.0).area("Shop")!!.boundary)
    }

    @Test
    @DisplayName("a selected element names its member, and a response names the display that shows it")
    fun memberOfASelection() {
        assertEquals(a, layout.memberRefOf(ElementKind.RESOURCE, "A"))
        assertEquals(MemberRef(MemberKind.VALUE, "WIP"), layout.memberRefOf(ElementKind.RESPONSE, "WIP"))
        assertNull(layout.memberRefOf(ElementKind.RESOURCE, "Nope"))
    }
}
