/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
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


package ksl.app.swing.animation.app

import ksl.modeling.entity.ResourceWithQ
import ksl.modeling.variable.Response
import ksl.simulation.ExperimentRunParametersIfc
import ksl.simulation.Model
import ksl.simulation.ModelBuilderIfc
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnimationAppOpenFailureTest {

    @TempDir
    lateinit var tempRoot: Path

    private val builder = object : ModelBuilderIfc {
        override fun build(
            modelConfiguration: Map<String, String>?,
            experimentRunParameters: ExperimentRunParametersIfc?
        ): Model {
            val m = Model("AnimOpenModel", autoCSVReports = false)
            ResourceWithQ(m, "Worker")
            Response(m, "SystemTime")
            return m
        }
    }

    private var controller: AnimationAppController? = null

    private fun fresh(): AnimationAppController =
        AnimationAppController("AnimOpenApp", builder).apply { workspaceOverride = tempRoot.resolve("ws") }
            .also { controller = it }

    @AfterTest
    fun tearDown() {
        controller?.close(); controller = null
    }

    private fun file(name: String, text: String): Path = tempRoot.resolve(name).also { Files.writeString(it, text) }

    @Test
    @DisplayName("a shipped layout that does not read is reported, not thrown, and the layout is kept")
    fun unreadableShippedLayoutIsReported() {
        val c = fresh()
        c.newBlankLayout()
        val before = c.layout.value
        val dirtyBefore = c.layoutDirty.value
        val path = file("Shipped.lay.toml", "title = [1, 2]\n")
        val outcome = runCatching { c.useShippedLayoutAt(path) }
        assertTrue(outcome.isSuccess, "a shipped layout that does not read must not throw: ${outcome.exceptionOrNull()}")
        val unreadable = assertIs<AnimationAppController.ShippedLayout.Unreadable>(outcome.getOrThrow())
        assertEquals(path, unreadable.path)
        assertFalse(unreadable.validation.isValid)
        assertTrue(unreadable.validation.errors.all { it.code.isNotBlank() }, "errors: ${unreadable.validation.errors}")
        assertNotNull(before)
        assertEquals(before, c.layout.value, "the current layout is kept")
        assertEquals(dirtyBefore, c.layoutDirty.value)
    }

    @Test
    @DisplayName("a layout file that does not read is reported with its errors, and the open layout is kept")
    fun unreadableLayoutFileIsReported() {
        val c = fresh()
        c.newBlankLayout()
        val good = tempRoot.resolve("Good.lay.toml")
        c.saveLayout(good)
        val before = c.layout.value
        val failure = c.loadLayout(file("Broken.lay.toml", "title = [1, 2]\n"))
        assertFalse(failure.isValid, "a malformed layout must report why")
        assertEquals(good, c.layoutFile.value, "the open layout stays bound to its file")
        assertEquals(before, c.layout.value)
        assertFalse(c.layoutDirty.value)
    }

    @Test
    @DisplayName("a configuration file that does not read is unreadable, and the open document is kept")
    fun unreadableConfigurationIsReported() {
        val c = fresh()
        val good = tempRoot.resolve("good.toml")
        c.saveConfiguration(good)
        val before = c.currentConfiguration()
        val outcome = c.openConfiguration(file("Broken.toml", "scenarios = \"not a list\"\n"))
        val unreadable = assertIs<AnimationAppController.LoadResult.Unreadable>(outcome)
        assertFalse(unreadable.validation.isValid)
        assertEquals(good, c.currentFile.value, "the open document stays bound to its file")
        assertEquals(before, c.currentConfiguration())
        assertFalse(c.isDirty.value)
    }

    @Test
    @DisplayName("a configuration file that cannot be read is unreadable, coded so")
    fun missingConfigurationIsUnreadable() {
        val c = fresh()
        val outcome = c.openConfiguration(tempRoot.resolve("absent.toml"))
        val unreadable = assertIs<AnimationAppController.LoadResult.Unreadable>(outcome)
        assertEquals(listOf("unreadable"), unreadable.validation.errors.map { it.code })
    }
}
