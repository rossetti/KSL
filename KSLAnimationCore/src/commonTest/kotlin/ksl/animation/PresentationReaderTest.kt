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

package ksl.animation

import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.layout.MemberKind
import ksl.app.animation.layout.MemberRef
import ksl.app.animation.layout.WorldRect
import ksl.app.animation.layout.regionOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The player reads a layout file's layers, areas and views, and its layout reader passes over them. */
class PresentationReaderTest {

    private val file = """
        {
          "title": "Clinic",
          "queues": [ { "queueName": "Triage:Q", "position": { "x": 100.0, "y": 200.0 } } ],
          "resources": [ { "resourceName": "Triage", "position": { "x": 140.0, "y": 200.0 }, "size": 20.0 } ],
          "layers": [ { "name": "Front", "members": [ { "kind": "QUEUE", "name": "Triage:Q" } ] } ],
          "areas": [ { "name": "Triage", "members": [ { "kind": "RESOURCE", "name": "Triage" } ], "outlined": true } ],
          "views": [ { "name": "Home" }, { "name": "Triage", "area": "Triage", "collapsedAreas": [ "Triage" ] } ]
        }
    """.trimIndent()

    @Test
    fun readsTheThreeTables() {
        val p = LayoutPresentation.fromLayoutJson(file)
        assertEquals(listOf("Front"), p.layers.map { it.name })
        assertEquals(MemberRef(MemberKind.QUEUE, "Triage:Q"), p.layers.single().members.single())
        assertTrue(p.areas.single().outlined)
        assertEquals("Home", p.homeView?.name)
        assertEquals(listOf("Triage"), p.view("Triage")?.collapsedAreas)
    }

    @Test
    fun theLayoutReaderPassesOverThem() {
        val layout = AnimationLayout.fromJson(file)
        assertEquals("Clinic", layout.title)
        assertEquals(1, layout.resources.size)
        val region = LayoutPresentation.fromLayoutJson(file).regionOf("Triage", layout)
        assertEquals(WorldRect(110.0, 170.0, 170.0, 230.0), region)
    }

    @Test
    fun aFileWithoutThemHasNone() {
        assertTrue(LayoutPresentation.fromLayoutJson("""{ "title": "Plain" }""").isEmpty)
    }
}
