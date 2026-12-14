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
import ksl.animation.BackgroundElement
import ksl.animation.BackgroundKind
import ksl.animation.LayoutPoint
import ksl.animation.QueueLayoutElement
import ksl.animation.ResourceLayoutElement
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LayoutDocumentTest {

    private val layout = AnimationLayout(
        title = "Clinic",
        queues = listOf(QueueLayoutElement("Triage:Q", LayoutPoint(100.0, 200.0))),
        resources = listOf(ResourceLayoutElement("Triage", LayoutPoint(140.0, 200.0))),
        background = listOf(BackgroundElement(BackgroundKind.TEXT, listOf(LayoutPoint(10.0, 10.0)), text = "Floor 1")),
    )

    private val presentation = LayoutPresentation(
        layers = listOf(
            LayoutLayer("Floor plan", members = listOf(MemberRef(MemberKind.BACKGROUND, "0"))),
            LayoutLayer("Statistics", visible = false, members = listOf(MemberRef(MemberKind.PLOT, "Wait"))),
        ),
        areas = listOf(
            LayoutArea("Clinic"),
            LayoutArea(
                "Triage", parent = "Clinic", title = "Triage desk", outlined = true,
                members = listOf(MemberRef(MemberKind.QUEUE, "Triage:Q"), MemberRef(MemberKind.RESOURCE, "Triage")),
                boundary = WorldRect(60.0, 150.0, 200.0, 250.0),
            ),
        ),
        views = listOf(
            LayoutView("Whole clinic"),
            LayoutView(
                "Triage close-up", area = "Triage", hiddenLayers = listOf("Statistics"),
                collapsedAreas = listOf("Clinic"), timeWindow = TimeWindow(0.0, 60.0),
                camera = ViewCamera(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 45.0),
            ),
        ),
        appearance = listOf(
            ElementAppearance(MemberKind.RESOURCE, "Triage", height = 1.2, rotation = 90.0, asset = "desk", busyAsset = "desk-busy"),
            ElementAppearance(MemberKind.OBJECT_CLASS, "Patient", height = 1.7, asset = "person"),
        ),
        worldScale = 0.05,
    )

    private val document = LayoutDocument(layout, presentation)

    @Test
    @DisplayName("layers, areas and views survive a write and a read, in JSON and in TOML")
    fun roundTrips(@TempDir dir: Path) {
        for (name in listOf("clinic.lay.json", "clinic.lay.toml")) {
            val file = dir.resolve(name)
            document.write(file)
            assertEquals(document, LayoutDocument.read(file), name)
        }
        assertEquals(document, LayoutDocument.parse(document.toToml()))
        assertEquals(document, LayoutDocument.parse(document.toJson()))
    }

    @Test
    @DisplayName("the library's own reader reads such a file and does not see the three tables")
    fun theLibraryReadsIt() {
        assertEquals(layout, AnimationLayout.fromJson(document.toJson()))
        assertEquals(layout, AnimationLayout.fromToml(document.toToml()))
    }

    @Test
    @DisplayName("a layout without layers, areas or views is written exactly as the library writes it")
    fun unchangedWithoutThem() {
        val plain = LayoutDocument(layout)
        assertEquals(layout.toJson(), plain.toJson())
        assertEquals(layout.toToml(), plain.toToml())
        assertTrue(LayoutDocument.parse(layout.toToml()).presentation.isEmpty)
        assertTrue(LayoutDocument.parse(layout.toJson()).presentation.isEmpty)
    }

    @Test
    @DisplayName("the tables are written as tables of their own, after the layout")
    fun writtenAsTables() {
        val toml = document.toToml()
        assertTrue(toml.indexOf("[[layers]]") > toml.indexOf("[[resources]]"), toml)
        assertTrue(toml.indexOf("[[appearance]]") > toml.indexOf("[[resources]]"), toml)
        assertTrue("worldScale = 0.05" in toml, toml)
        assertFalse("\"projection\"" in document.toJson(), "a default is not written to JSON")
    }
}
