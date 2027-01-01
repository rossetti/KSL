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


package ksl.service.config

import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.FileSystems
import org.junit.jupiter.api.Assumptions.assumeTrue
import ksl.app.settings.UserSettingsStore
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspaceServiceTest {

    private fun store(root: Path) = UserSettingsStore(
        settingsDir = root.resolve("settings"),
        userHome = root.resolve("home"),
        defaultWorkspaceProvider = { Files.createDirectories(root.resolve("default")) },
    )

    private fun canonical(p: Path): Path = p.toAbsolutePath().normalize()

    @Test
    @DisplayName("the service starts in the user's active workspace")
    fun startsInTheActiveWorkspace(@TempDir root: Path) {
        val chosen = Files.createDirectories(root.resolve("chosen"))
        store(root).setCurrentDirectory(chosen)
        assertEquals(canonical(chosen), WorkspaceService(ServerConfig(), store(root)).current())
        assertEquals(root.resolve("other").resolve("default"), WorkspaceService(ServerConfig(), store(root.resolve("other"))).current())
    }

    @Test
    @DisplayName("a move saves the workspace for the other apps and moves the server's folders with it")
    fun aMoveSavesAndMoves(@TempDir root: Path) {
        val service = WorkspaceService(ServerConfig(), store(root))
        val before = service.current()
        val next = Files.createDirectories(root.resolve("next"))

        val moved = assertIs<WorkspaceMove.Moved>(service.moveTo(next))
        assertEquals(before, moved.previous)
        assertEquals(canonical(next), moved.current)
        assertEquals(canonical(next), service.current())
        assertEquals(canonical(next).toString(), store(root).settings.value.workspace.currentDirectory)

        val server = canonical(next).resolve(ServerConfig.SERVER_APP_FOLDER)
        assertEquals(server, service.serverFolder())
        assertEquals(server.resolve(ServerConfig.RUNS_FOLDER), service.outputRoot())
        assertEquals(server.resolve(ServerConfig.DOCUMENTS_FOLDER), service.documentsDir())
        assertTrue(Files.isDirectory(service.documentsDir()))
        if (System.getenv("KSL_RESULT_CACHE_DIR") == null) {
            assertEquals(server.resolve(ServerConfig.RESULT_CACHE_FOLDER), service.resultCacheDir())
        }
        if (System.getenv("KSL_BUNDLES_DIR") == null) {
            assertEquals(listOf(server.resolve("bundles"), canonical(next).resolve("bundles")), service.bundleDirs().take(2))
        }
    }

    @Test
    @DisplayName("a move to a missing folder or to a file is refused and changes nothing")
    fun aBadMoveIsRefused(@TempDir root: Path) {
        val service = WorkspaceService(ServerConfig(), store(root))
        val before = service.current()
        val missing = root.resolve("missing")
        val file = Files.writeString(root.resolve("file.txt"), "x")

        assertEquals(WorkspaceMove.Missing(missing), service.moveTo(missing))
        assertEquals(WorkspaceMove.NotAFolder(file), service.moveTo(file))
        assertEquals(before, service.current())
        assertNull(store(root).settings.value.workspace.currentDirectory)
    }

    @Test
    @DisplayName("describe reads the recent lists as the file holds them now, and the server's own workspace")
    fun describeReadsTheFileNow(@TempDir root: Path) {
        val service = WorkspaceService(ServerConfig(), store(root))
        assertTrue(service.describe().isDefault)

        val desktop = store(root)
        desktop.addRecentConfiguration(root.resolve("a.toml"))
        desktop.setCurrentDirectory(Files.createDirectories(root.resolve("desktop")))

        val description = service.describe()
        assertTrue(description.isDefault, "the server is still in the default workspace")
        assertEquals(listOf(canonical(root.resolve("a.toml")).toString()), description.recentConfigurations)
        assertEquals(listOf(canonical(root.resolve("desktop")).toString()), description.recentWorkspaces)
        assertEquals(root.resolve("default"), description.workspace, "the server stays where it is until it is moved")
        assertEquals(root.resolve("default").resolve(ServerConfig.SERVER_APP_FOLDER), description.serverFolder)
    }

    @Test
    @DisplayName("an app folder is made in the server's folder of the current workspace, and names are made safe")
    fun appFolderAndSafeNames(@TempDir root: Path) {
        val service = WorkspaceService(ServerConfig(), store(root))
        val data = service.appFolder("data")
        assertEquals(service.serverFolder().resolve("data"), data)
        assertTrue(Files.isDirectory(data))
        assertEquals("my_study_1", service.safeName(" my study/1 "))
        assertEquals("Untitled", service.safeName("   "))
    }

    @Test
    @DisplayName("a service reads the settings only when first asked for the workspace")
    fun readsTheSettingsWhenFirstAsked(@TempDir root: Path) {
        val service = WorkspaceService(ServerConfig(), store(root))
        assertFalse(Files.exists(root.resolve("default")), "building the service made the default workspace")
        assertEquals(root.resolve("default"), service.current())
    }

    @Test
    @DisplayName("a move whose choice cannot be saved still moves the server and says it was not saved")
    fun aMoveThatCannotBeSaved(@TempDir root: Path) {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))
        val settings = store(root).also { it.addRecentConfiguration(root.resolve("a.toml")) }
        val service = WorkspaceService(ServerConfig(), settings)
        service.current()
        val next = Files.createDirectories(root.resolve("next"))
        val settingsDir = root.resolve("settings")
        val writable = Files.getPosixFilePermissions(settingsDir)
        Files.setPosixFilePermissions(settingsDir, PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            val moved = assertIs<WorkspaceMove.Moved>(service.moveTo(next))
            assertFalse(moved.saved)
            assertEquals(canonical(next), service.current())
        } finally {
            Files.setPosixFilePermissions(settingsDir, writable)
        }
        assertNull(store(root).settings.value.workspace.currentDirectory)
        assertTrue(assertIs<WorkspaceMove.Moved>(service.moveTo(next)).saved)
    }
}
