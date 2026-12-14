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

package ksl.service.store

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tests for the per-result [ArtifactStore] (Phase A artifact substrate). */
class ArtifactStoreTest {

    @Test
    @DisplayName("list returns sorted refs with correct media types, including nested files")
    fun listsArtifactsWithMediaTypes(@TempDir root: Path) {
        val store = ArtifactStore(root)
        val dir = store.dirFor("res1")
        dir.resolve("welch.html").writeText("<html></html>")
        dir.resolve("plots").createDirectories()
        dir.resolve("plots").resolve("welch.png").writeText("PNGDATA")

        val refs = store.list("res1")
        assertEquals(listOf("plots/welch.png", "welch.html"), refs.map { it.name },
            "refs should be sorted by name with nested paths relativized")
        assertEquals("image/png", refs.first { it.name == "plots/welch.png" }.mediaType)
        assertEquals("text/html", refs.first { it.name == "welch.html" }.mediaType)
        assertTrue(refs.all { Files.exists(Path.of(it.path)) }, "each ref path must exist on disk")
    }

    @Test
    @DisplayName("list is empty for an unknown result")
    fun emptyForUnknownResult(@TempDir root: Path) {
        assertTrue(ArtifactStore(root).list("nope").isEmpty())
    }

    @Test
    @DisplayName("resolve returns the file for a valid name and round-trips a nested path")
    fun resolvesValidAndNested(@TempDir root: Path) {
        val store = ArtifactStore(root)
        val dir = store.dirFor("res1")
        dir.resolve("plots").createDirectories()
        dir.resolve("plots").resolve("x.png").writeText("bytes")

        val resolved = store.resolve("res1", "plots/x.png")
        assertTrue(resolved != null && Files.isRegularFile(resolved), "nested artifact must resolve")
    }

    @Test
    @DisplayName("resolve rejects path traversal and missing files")
    fun rejectsTraversalAndMissing(@TempDir root: Path) {
        val store = ArtifactStore(root)
        store.dirFor("res1")
        // Plant a secret beside the artifacts dir to prove it can't be escaped to.
        root.resolve("res1").resolve("result.json").writeText("secret")

        assertNull(store.resolve("res1", "../result.json"), "must not escape the artifacts dir")
        assertNull(store.resolve("res1", "missing.html"), "missing file resolves to null")
    }

    @Test
    @DisplayName("a store whose root follows the workspace writes new runs there and still finds earlier ones")
    fun followsAChangingRoot(@TempDir base: Path) {
        val first = base.resolve("a").createDirectories()
        val second = base.resolve("b").createDirectories()
        var current = first
        val store = ArtifactStore({ current })
        store.dirFor("old").resolve("report.html").writeText("<html></html>")

        current = second
        store.dirFor("new").resolve("report.html").writeText("<html></html>")
        assertTrue(Files.exists(second.resolve("new")), "a run after the change writes into the new root")
        assertTrue(Files.notExists(second.resolve("old")), "an earlier run is not moved or copied")
        assertEquals(listOf("report.html"), store.list("old").map { it.name }, "an earlier run's artifacts are still listed")
        assertTrue(store.resolve("old", "report.html")!!.startsWith(first), "and served from where they were written")
        assertTrue(store.outputDirFor("old").startsWith(first), "its output folder is still found")
        assertTrue(store.outputDirFor("unknown").startsWith(second), "a result not yet written goes to the current root")

        // The earlier run executed again after the change (ids are content hashes, so it has the same id): its
        // folders are in the new root, not written back into the old one.
        store.beginRun("old")
        assertTrue(store.outputDirFor("old").startsWith(second), "a rerun's output goes to the new root")
        assertTrue(store.dirFor("old").startsWith(second), "and so do its artifacts")
    }

    @Test
    @DisplayName("a run that did not start does not hide where its result already is")
    fun anAbandonedRunHidesNothing(@TempDir base: Path) {
        val first = base.resolve("a").createDirectories()
        val second = base.resolve("b").createDirectories()
        // Written in an earlier session, before this store existed.
        ArtifactStore(first).dirFor("x").resolve("report.html").writeText("<html></html>")
        var current = first
        val store = ArtifactStore({ current })
        current = second
        store.beginRun("x")
        store.abandonRun("x")
        assertEquals(listOf("report.html"), store.list("x").map { it.name }, "the earlier copy is found again")
        assertTrue(store.resolve("x", "report.html")!!.startsWith(first))
    }
}
