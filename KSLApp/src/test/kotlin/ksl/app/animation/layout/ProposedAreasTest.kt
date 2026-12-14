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
import ksl.animation.ValueDisplayElement
import ksl.examples.book.chapter8.TestAndRepairShopWithMovableResources
import ksl.app.animation.replay.buildAutoLayout
import ksl.simulation.Model
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProposedAreasTest {

    private fun q(name: String) = QueueLayoutElement(name, LayoutPoint(0.0, 0.0))
    private fun r(name: String) = ResourceLayoutElement(name, LayoutPoint(0.0, 0.0))

    /*
     * Model
     *   Plant                 (holds Lines only)
     *     Lines               (holds two cells)
     *       CellA: Drill (a resource with its queue Drill:Q), WIP (a response)
     *       CellB: Paint, Paint:Q
     *   Office: Clerk, Clerk:Q
     */
    private val parents = mapOf(
        "Plant" to "Model", "Lines" to "Plant", "CellA" to "Lines", "CellB" to "Lines", "Office" to "Model",
        "Drill" to "CellA", "Drill:Q" to "Drill", "WIP" to "CellA",
        "Paint" to "CellB", "Paint:Q" to "CellB",
        "Clerk" to "Office", "Clerk:Q" to "Office",
    )
    private val layout = AnimationLayout(
        queues = listOf(q("Drill:Q"), q("Paint:Q"), q("Clerk:Q")),
        resources = listOf(r("Drill"), r("Paint"), r("Clerk"), r("Unknown")),
        values = listOf(ValueDisplayElement("WIP", LayoutPoint(0.0, 0.0))),
    )

    @Test
    @DisplayName("an area for each part that holds drawn things, nested as the parts are")
    fun nestedAsTheModel() {
        val areas = proposedAreas(layout) { parents[it] }.associateBy { it.name }
        assertEquals(setOf("Lines", "CellA", "CellB", "Office"), areas.keys, "Plant holds only Lines, so it is passed over")
        assertEquals(null, areas.getValue("Lines").parent)
        assertEquals("Lines", areas.getValue("CellA").parent)
        assertEquals(
            setOf(MemberRef(MemberKind.RESOURCE, "Drill"), MemberRef(MemberKind.QUEUE, "Drill:Q"), MemberRef(MemberKind.VALUE, "WIP")),
            areas.getValue("CellA").members.toSet(),
            "a resource's own queue goes with the resource's part"
        )
        assertTrue(areas.values.none { a -> a.members.any { it.name == "Unknown" } }, "a name the model does not have is in no area")
        assertEquals(emptyList(), LayoutPresentation(areas = areas.values.toList()).validate(layout).filter {
            it.problem != PresentationProblem.UNKNOWN_MEMBER
        })
    }

    @Test
    @DisplayName("a real model's areas name its parts and validate")
    fun aRealModel() {
        val model = Model("TR")
        TestAndRepairShopWithMovableResources(model, "Shop")
        val scaffold = model.buildAutoLayout(source = ksl.app.animation.replay.AutoLayoutSource.MODEL)
        val areas = model.proposedAreas(scaffold)
        assertTrue(areas.isNotEmpty())
        assertEquals(emptyList(), LayoutPresentation(areas = areas).validate(scaffold))
    }
}
