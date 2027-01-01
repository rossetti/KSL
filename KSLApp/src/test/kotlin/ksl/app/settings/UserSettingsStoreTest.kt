package ksl.app.settings

import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.FileSystems
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behavioural tests for [UserSettingsStore].  All instances are
 * redirected at `@TempDir` directories so the user's real `~/.ksl/` is
 * untouched.
 */
class UserSettingsStoreTest {

    @Test
    fun `fresh store with no settings file uses defaults`(@TempDir tempDir: Path) {
        val store = UserSettingsStore(settingsDir = tempDir.resolve("settings"), userHome = tempDir.resolve("home"))
        assertEquals(UserSettings(), store.settings.value)
    }

    @Test
    fun `setCurrentDirectory persists to disk and updates the flow`(@TempDir tempDir: Path) {
        val settingsDir = tempDir.resolve("settings")
        val home = tempDir.resolve("home").also { it.createDirectories() }
        val workspace = tempDir.resolve("ws").also { it.createDirectories() }

        val store = UserSettingsStore(settingsDir = settingsDir, userHome = home)
        store.setCurrentDirectory(workspace)

        val settingsFile = settingsDir.resolve(UserSettingsStore.SETTINGS_FILENAME)
        assertTrue(settingsFile.exists(), "settings file should be written")
        assertEquals(workspace.toAbsolutePath().normalize().toString(), store.settings.value.workspace.currentDirectory)
        assertEquals(listOf(workspace.toAbsolutePath().normalize().toString()), store.settings.value.workspace.recent.directories)
    }

    @Test
    fun `setCurrentDirectory survives a store reload`(@TempDir tempDir: Path) {
        val settingsDir = tempDir.resolve("settings")
        val home = tempDir.resolve("home").also { it.createDirectories() }
        val workspace = tempDir.resolve("ws").also { it.createDirectories() }

        UserSettingsStore(settingsDir = settingsDir, userHome = home).setCurrentDirectory(workspace)
        val reloaded = UserSettingsStore(settingsDir = settingsDir, userHome = home)
        assertEquals(workspace.toAbsolutePath().normalize().toString(), reloaded.settings.value.workspace.currentDirectory)
    }

    @Test
    fun `setCurrentDirectory dedups recent list and bumps to front`(@TempDir tempDir: Path) {
        val settingsDir = tempDir.resolve("settings")
        val home = tempDir.resolve("home").also { it.createDirectories() }
        val a = tempDir.resolve("a").also { it.createDirectories() }
        val b = tempDir.resolve("b").also { it.createDirectories() }

        val store = UserSettingsStore(settingsDir = settingsDir, userHome = home)
        store.setCurrentDirectory(a)
        store.setCurrentDirectory(b)
        store.setCurrentDirectory(a)

        val recent = store.settings.value.workspace.recent.directories
        assertEquals(2, recent.size)
        assertEquals(a.toAbsolutePath().normalize().toString(), recent[0])
        assertEquals(b.toAbsolutePath().normalize().toString(), recent[1])
    }

    @Test
    fun `recent list is capped at RECENT_LIMIT entries`(@TempDir tempDir: Path) {
        val settingsDir = tempDir.resolve("settings")
        val home = tempDir.resolve("home").also { it.createDirectories() }
        val store = UserSettingsStore(settingsDir = settingsDir, userHome = home)

        for (i in 1..(UserSettingsStore.RECENT_LIMIT + 3)) {
            val dir = tempDir.resolve("ws$i").also { it.createDirectories() }
            store.setCurrentDirectory(dir)
        }
        assertEquals(UserSettingsStore.RECENT_LIMIT, store.settings.value.workspace.recent.directories.size)
    }

    @Test
    fun `addRecentDirectory does not change currentDirectory`(@TempDir tempDir: Path) {
        val settingsDir = tempDir.resolve("settings")
        val home = tempDir.resolve("home").also { it.createDirectories() }
        val current = tempDir.resolve("current").also { it.createDirectories() }
        val other = tempDir.resolve("other").also { it.createDirectories() }

        val store = UserSettingsStore(settingsDir = settingsDir, userHome = home)
        store.setCurrentDirectory(current)
        store.addRecentDirectory(other)

        assertEquals(current.toAbsolutePath().normalize().toString(), store.settings.value.workspace.currentDirectory)
        assertEquals(
            listOf(other.toAbsolutePath().normalize().toString(), current.toAbsolutePath().normalize().toString()),
            store.settings.value.workspace.recent.directories
        )
    }

    @Test
    fun `activeWorkspace falls back to the resolved default when no currentDirectory is set`(@TempDir tempDir: Path) {
        val home = tempDir.resolve("home").also { it.createDirectories() }
        val expectedFallback = home.resolve("test-workspace")
        val store = UserSettingsStore(
            settingsDir = tempDir.resolve("settings"),
            userHome = home,
            defaultWorkspaceProvider = { _ -> expectedFallback }
        )
        // First call returns the resolved default and materializes the directory.
        assertEquals(expectedFallback, store.activeWorkspace())
        assertTrue(expectedFallback.exists() && expectedFallback.isDirectory())
        // currentDirectory is intentionally NOT promoted — the saved
        // state stays empty so a future change in default resolution is
        // transparent for first-run users.
        assertNull(store.settings.value.workspace.currentDirectory)
    }

    @Test
    fun `activeWorkspace evicts a stale currentDirectory and falls back to the default`(@TempDir tempDir: Path) {
        val settingsDir = tempDir.resolve("settings").also { it.createDirectories() }
        val home = tempDir.resolve("home").also { it.createDirectories() }
        val stale = tempDir.resolve("stale-ws")  // never created
        val fallback = home.resolve("test-workspace")

        settingsDir.resolve(UserSettingsStore.SETTINGS_FILENAME).writeText(
            """
            [workspace]
            currentDirectory = "${stale.toAbsolutePath().normalize()}"
            [workspace.recent]
            directories = ["${stale.toAbsolutePath().normalize()}"]
            """.trimIndent()
        )

        val store = UserSettingsStore(
            settingsDir = settingsDir,
            userHome = home,
            defaultWorkspaceProvider = { _ -> fallback }
        )
        assertEquals(fallback, store.activeWorkspace())
        assertNull(store.settings.value.workspace.currentDirectory)
        assertTrue(store.settings.value.workspace.recent.directories.none { it.contains("stale-ws") })
    }

    @Test
    fun `resolveDefaultWorkspace prefers Documents subfolder when it exists`(@TempDir tempDir: Path) {
        val home = tempDir.resolve("home").also { it.createDirectories() }
        home.resolve("Documents").createDirectories()
        val resolved = UserSettingsStore.resolveDefaultWorkspace(home)
        assertEquals(home.resolve("Documents").resolve(UserSettingsStore.WORKSPACE_FOLDER_NAME), resolved)
    }

    @Test
    fun `resolveDefaultWorkspace falls back to home when Documents does not exist`(@TempDir tempDir: Path) {
        val home = tempDir.resolve("home").also { it.createDirectories() }
        // Documents intentionally not created.
        val resolved = UserSettingsStore.resolveDefaultWorkspace(home)
        assertEquals(home.resolve(UserSettingsStore.WORKSPACE_FOLDER_NAME), resolved)
    }

    @Test
    fun `unwritable settings dir does not throw and retains in-memory state`(@TempDir tempDir: Path) {
        // Use a settingsDir that cannot be created (a path under a file, not a directory).
        val blocker = tempDir.resolve("blocker").also { it.writeText("not a directory") }
        val settingsDir = blocker.resolve("settings")  // cannot be created — blocker is a file
        val home = tempDir.resolve("home").also { it.createDirectories() }
        val workspace = tempDir.resolve("ws").also { it.createDirectories() }

        val store = UserSettingsStore(settingsDir = settingsDir, userHome = home)
        store.setCurrentDirectory(workspace)   // must not throw
        assertEquals(workspace.toAbsolutePath().normalize().toString(), store.settings.value.workspace.currentDirectory)
    }

    @Test
    fun `corrupt settings file falls back to defaults`(@TempDir tempDir: Path) {
        val settingsDir = tempDir.resolve("settings").also { it.createDirectories() }
        settingsDir.resolve(UserSettingsStore.SETTINGS_FILENAME).writeText("this is not [toml")
        val home = tempDir.resolve("home").also { it.createDirectories() }

        val store = UserSettingsStore(settingsDir = settingsDir, userHome = home)
        assertEquals(UserSettings(), store.settings.value)
    }

    @Test
    fun `canonical absolute path is stored regardless of input form`(@TempDir tempDir: Path) {
        val home = tempDir.resolve("home").also { it.createDirectories() }
        val workspace = tempDir.resolve("ws").also { it.createDirectories() }
        val relative = workspace.toAbsolutePath().resolve("./../ws")  // contains a '..' segment

        val store = UserSettingsStore(settingsDir = tempDir.resolve("settings"), userHome = home)
        store.setCurrentDirectory(relative)
        assertEquals(workspace.toAbsolutePath().normalize().toString(), store.settings.value.workspace.currentDirectory)
        assertNotEquals(relative.toString(), store.settings.value.workspace.currentDirectory)
    }

    @Test
    @DisplayName("a change made through one store is kept when another store, built earlier, makes its own")
    fun aChangeIsKeptAcrossStores(@TempDir tempDir: Path) {
        val settingsDir = tempDir.resolve("settings")
        val home = tempDir.resolve("home")
        val workspace = Files.createDirectories(tempDir.resolve("ws"))
        val server = UserSettingsStore(settingsDir = settingsDir, userHome = home)
        val desktop = UserSettingsStore(settingsDir = settingsDir, userHome = home)
        val configuration = tempDir.resolve("a.toml").toAbsolutePath().normalize().toString()

        desktop.addRecentConfiguration(tempDir.resolve("a.toml"))
        server.setCurrentDirectory(workspace)

        val reread = UserSettingsStore(settingsDir = settingsDir, userHome = home).settings.value
        assertEquals(listOf(configuration), reread.configurations.files)
        assertEquals(workspace.toAbsolutePath().normalize().toString(), reread.workspace.currentDirectory)
        assertEquals(listOf(configuration), server.settings.value.configurations.files)
    }

    @Test
    @DisplayName("refresh reads the lists another store wrote and keeps this store's workspace")
    fun refreshReadsTheFile(@TempDir tempDir: Path) {
        val settingsDir = tempDir.resolve("settings")
        val home = tempDir.resolve("home")
        val workspace = Files.createDirectories(tempDir.resolve("ws"))
        val server = UserSettingsStore(settingsDir = settingsDir, userHome = home)
        UserSettingsStore(settingsDir = settingsDir, userHome = home).setCurrentDirectory(workspace)

        assertTrue(server.settings.value.workspace.recent.directories.isEmpty())
        server.refresh()
        assertEquals(listOf(canonical(workspace)), server.settings.value.workspace.recent.directories)
        assertNull(server.settings.value.workspace.currentDirectory, "the server keeps its own workspace choice")
    }

    @Test
    @DisplayName("a store whose saved workspace has gone falls back to the default and keeps another store's choice in the file")
    fun aGoneWorkspaceKeepsAnotherStoresChoice(@TempDir tempDir: Path) {
        val settingsDir = tempDir.resolve("settings")
        val home = tempDir.resolve("home")
        val gone = Files.createDirectories(tempDir.resolve("gone"))
        val chosen = Files.createDirectories(tempDir.resolve("chosen"))
        UserSettingsStore(settingsDir = settingsDir, userHome = home).setCurrentDirectory(gone)
        val stale = UserSettingsStore(settingsDir = settingsDir, userHome = home)
        UserSettingsStore(settingsDir = settingsDir, userHome = home).setCurrentDirectory(chosen)
        Files.delete(gone)

        assertEquals(UserSettingsStore.resolveDefaultWorkspace(home), stale.activeWorkspace())
        assertNull(stale.settings.value.workspace.currentDirectory)
        val reread = UserSettingsStore(settingsDir = settingsDir, userHome = home).settings.value.workspace
        assertEquals(canonical(chosen), reread.currentDirectory)
        assertFalse(canonical(gone) in reread.recent.directories)
    }

    @Test
    @DisplayName("a running app keeps its workspace when it records a recent file after another app chose another")
    fun anAppKeepsItsOwnWorkspace(@TempDir tempDir: Path) {
        val settingsDir = tempDir.resolve("settings")
        val home = tempDir.resolve("home")
        val mine = Files.createDirectories(tempDir.resolve("mine"))
        val theirs = Files.createDirectories(tempDir.resolve("theirs"))
        val app = UserSettingsStore(settingsDir = settingsDir, userHome = home).also { it.setCurrentDirectory(mine) }
        UserSettingsStore(settingsDir = settingsDir, userHome = home).setCurrentDirectory(theirs)

        app.addRecentConfiguration(tempDir.resolve("a.toml"))

        assertEquals(mine.toAbsolutePath().normalize(), app.activeWorkspace())
        val reread = UserSettingsStore(settingsDir = settingsDir, userHome = home).settings.value
        assertEquals(canonical(theirs), reread.workspace.currentDirectory, "the other app's choice stays in the file")
        assertEquals(listOf(canonical(tempDir.resolve("a.toml"))), reread.configurations.files)
    }

    @Test
    @DisplayName("a change while the file cannot be read keeps the settings in memory rather than the defaults")
    fun anUnreadableFileKeepsTheSettingsInMemory(@TempDir tempDir: Path) {
        val settingsDir = tempDir.resolve("settings")
        val home = tempDir.resolve("home")
        val workspace = Files.createDirectories(tempDir.resolve("ws"))
        val store = UserSettingsStore(settingsDir = settingsDir, userHome = home)
        store.setCurrentDirectory(workspace)
        store.addRecentConfiguration(tempDir.resolve("a.toml"))
        Files.writeString(settingsDir.resolve(UserSettingsStore.SETTINGS_FILENAME), "this is [ not toml")

        store.addRecentConfiguration(tempDir.resolve("b.toml"))

        val reread = UserSettingsStore(settingsDir = settingsDir, userHome = home).settings.value
        assertEquals(canonical(workspace), reread.workspace.currentDirectory)
        assertEquals(listOf(canonical(tempDir.resolve("b.toml")), canonical(tempDir.resolve("a.toml"))), reread.configurations.files)
    }

    @Test
    @DisplayName("when the settings folder cannot be made, each change keeps the ones before it in memory")
    fun failedWritesKeepEarlierChanges(@TempDir tempDir: Path) {
        val blocked = Files.writeString(tempDir.resolve("settings"), "a file where the folder should be")
        val workspace = Files.createDirectories(tempDir.resolve("ws"))
        val store = UserSettingsStore(settingsDir = blocked, userHome = tempDir.resolve("home"))

        store.setCurrentDirectory(workspace)
        store.addRecentConfiguration(tempDir.resolve("a.toml"))

        assertEquals(workspace.toAbsolutePath().normalize(), store.activeWorkspace())
        assertEquals(listOf(canonical(tempDir.resolve("a.toml"))), store.settings.value.configurations.files)
    }

    @Test
    @DisplayName("when the file still reads but cannot be written, a change keeps the earlier unsaved change")
    fun aReadableFileThatCannotBeWrittenKeepsEarlierChanges(@TempDir tempDir: Path) {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))
        val settingsDir = tempDir.resolve("settings")
        val home = tempDir.resolve("home")
        val first = Files.createDirectories(tempDir.resolve("first"))
        val second = Files.createDirectories(tempDir.resolve("second"))
        val store = UserSettingsStore(settingsDir = settingsDir, userHome = home).also { it.setCurrentDirectory(first) }
        assertFalse(store.lastWriteFailed)
        val writable = Files.getPosixFilePermissions(settingsDir)
        Files.setPosixFilePermissions(settingsDir, PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            store.setCurrentDirectory(second)
            assertTrue(store.lastWriteFailed)
            store.addRecentConfiguration(tempDir.resolve("a.toml"))

            assertEquals(second.toAbsolutePath().normalize(), store.activeWorkspace())
            assertEquals(listOf(canonical(second), canonical(first)), store.settings.value.workspace.recent.directories)
            assertEquals(listOf(canonical(tempDir.resolve("a.toml"))), store.settings.value.configurations.files)
        } finally {
            Files.setPosixFilePermissions(settingsDir, writable)
        }
        store.addRecentConfiguration(tempDir.resolve("b.toml"))
        assertFalse(store.lastWriteFailed)
        val reread = UserSettingsStore(settingsDir = settingsDir, userHome = home).settings.value
        assertEquals(canonical(second), reread.workspace.currentDirectory, "the unsaved change is written once writing works")
    }

    private fun canonical(p: Path): String = p.toAbsolutePath().normalize().toString()
}
