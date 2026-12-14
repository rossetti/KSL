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
import ksl.animation.LayoutPoint
import ksl.animation.QueueLayoutElement
import ksl.animation.ResourceLayoutElement
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PresentationValidationTest {

    private val layout = AnimationLayout(
        queues = listOf(QueueLayoutElement("A:Q", LayoutPoint(100.0, 100.0)), QueueLayoutElement("B:Q", LayoutPoint(400.0, 300.0))),
        resources = listOf(ResourceLayoutElement("A", LayoutPoint(140.0, 100.0), size = 20.0)),
    )
    private val aq = MemberRef(MemberKind.QUEUE, "A:Q")
    private val a = MemberRef(MemberKind.RESOURCE, "A")
    private val bq = MemberRef(MemberKind.QUEUE, "B:Q")

    @Test
    @DisplayName("a region is the boundary, else the box round the members and sub-areas with a margin")
    fun regions() {
        val p = LayoutPresentation(
            areas = listOf(
                LayoutArea("All"),
                LayoutArea("A", parent = "All", members = listOf(aq, a)),
                LayoutArea("B", parent = "All", members = listOf(bq), boundary = WorldRect(350.0, 250.0, 450.0, 350.0)),
            )
        )
        val m = AREA_MARGIN
        assertEquals(WorldRect(100.0 - m, 90.0 - m, 150.0 + m, 110.0 + m), p.regionOf("A", layout))
        assertEquals(WorldRect(350.0, 250.0, 450.0, 350.0), p.regionOf("B", layout))
        assertEquals(WorldRect(100.0 - m, 90.0 - m, 450.0, 350.0), p.regionOf("All", layout))
        assertNull(p.regionOf("Nowhere", layout))
    }

    @Test
    @DisplayName("a well-formed presentation has no issues")
    fun clean() {
        val p = LayoutPresentation(
            layers = listOf(LayoutLayer("Front", members = listOf(aq))),
            areas = listOf(LayoutArea("A", members = listOf(aq, a))),
            views = listOf(LayoutView("Home"), LayoutView("A only", area = "A", collapsedAreas = listOf("A"), hiddenLayers = listOf("Front"))),
        )
        assertEquals(emptyList(), p.validate(layout))
    }

    @Test
    @DisplayName("validation reports what the plan names: unknown members, double listing, parent cycles, and the rest")
    fun issues() {
        val p = LayoutPresentation(
            layers = listOf(
                LayoutLayer("L1", members = listOf(aq, MemberRef(MemberKind.RESOURCE, "Ghost"))),
                LayoutLayer("L2", members = listOf(aq)),
                LayoutLayer("L2"),
            ),
            areas = listOf(
                LayoutArea("X", parent = "Y", members = listOf(a)),
                LayoutArea("Y", parent = "X", members = listOf(a)),
                LayoutArea("Z", parent = "Missing", boundary = WorldRect(0.0, 0.0, 0.0, 10.0)),
            ),
            views = listOf(
                LayoutView("V", area = "Q", frame = WorldRect(0.0, 0.0, 10.0, 10.0), hiddenLayers = listOf("L9"),
                    collapsedAreas = listOf("W"), timeWindow = TimeWindow(5.0, 1.0)),
            ),
        )
        val found = p.validate(layout).groupBy { it.problem }
        assertEquals(1, found[PresentationProblem.DUPLICATE_NAME]?.size)
        assertEquals(1, found[PresentationProblem.UNKNOWN_MEMBER]?.size)
        assertEquals(2, found[PresentationProblem.LISTED_TWICE]?.size, "the queue in two layers, the resource in two areas")
        assertEquals(1, found[PresentationProblem.UNKNOWN_PARENT]?.size)
        assertEquals(1, found[PresentationProblem.PARENT_CYCLE]?.size)
        assertEquals(3, found[PresentationProblem.UNKNOWN_IN_VIEW]?.size)
        assertEquals(3, found[PresentationProblem.BAD_EXTENT]?.size, "the empty boundary, frame with area, reversed window")
        assertTrue(found.getValue(PresentationProblem.UNKNOWN_MEMBER).single().message.contains("resource Ghost"))
    }

    @Test
    @DisplayName("an appearance names a thing the layout holds, once, with values its kind takes and in range")
    fun appearance() {
        val shapes = layout.copy(
            background = listOf(
                ksl.animation.BackgroundElement(ksl.animation.BackgroundKind.IMAGE, listOf(LayoutPoint(0.0, 0.0), LayoutPoint(10.0, 10.0)), imageRef = "floor.png"),
                ksl.animation.BackgroundElement(ksl.animation.BackgroundKind.RECT, listOf(LayoutPoint(0.0, 0.0), LayoutPoint(10.0, 10.0))),
            )
        )
        val good = LayoutPresentation(
            appearance = listOf(
                ElementAppearance(MemberKind.RESOURCE, "A", height = 2.0, rotation = 90.0, asset = "lathe", busyAsset = "lathe-on"),
                ElementAppearance(MemberKind.BACKGROUND, "0", rotation = 15.0),
            ),
            worldScale = 0.5,
        )
        assertEquals(emptyList(), good.validate(shapes))
        val bad = LayoutPresentation(
            appearance = listOf(
                ElementAppearance(MemberKind.RESOURCE, "A", height = 0.0),
                ElementAppearance(MemberKind.RESOURCE, "A", rotation = Double.NaN, asset = " "),
                ElementAppearance(MemberKind.RESOURCE, "Ghost", asset = "x"),
                ElementAppearance(MemberKind.QUEUE, "A:Q", height = 1.0),
                ElementAppearance(MemberKind.QUEUE, "B:Q", busyAsset = "x"),
                ElementAppearance(MemberKind.BACKGROUND, "1", rotation = 10.0),
                ElementAppearance(MemberKind.BACKGROUND, "0", asset = "tile"),
            ),
            worldScale = -1.0,
        )
        val found = bad.validate(shapes).groupBy { it.problem }
        assertEquals(1, found[PresentationProblem.LISTED_TWICE]?.size, "resource A given two appearances")
        assertEquals(1, found[PresentationProblem.UNKNOWN_MEMBER]?.size, found.toString())
        assertEquals(4, found[PresentationProblem.NOT_TAKEN]?.size, "height on a queue, a state asset on a queue, a turn on a rectangle, an asset on a shape")
        assertEquals(4, found[PresentationProblem.BAD_VALUE]?.size, "zero height, NaN turn, blank asset, negative scale")
    }

    @Test
    @DisplayName("every thing a layout holds can be named, and the names are found again")
    fun everyMemberIsHeld() {
        val refs = layout.memberRefs()
        assertEquals(setOf(aq, a, bq), refs.toSet())
        assertTrue(refs.all { layout.pointsOf(it).isNotEmpty() })
    }
}
