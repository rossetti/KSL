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

package ksl.app.settings

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.peanuuutz.tomlkt.Toml
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val logger = KotlinLogging.logger {}

/**
 * Per-user persistence for `~/.ksl/settings.toml`.
 *
 * Loads eagerly at construction so the first observer of [settings] sees
 * real state immediately.  Mutation methods write the file
 * synchronously; failures (read-only `~/.ksl/`, locked file, etc.) are
 * logged and absorbed, and the in-memory flow still reflects the user's
 * latest action when persistence is unavailable.
 *
 * Several apps and servers share the file, so each change reads it first and
 * writes only its own edit over what the file holds, keeping what the others
 * wrote. The file is replaced whole, through a temporary file, so a reader
 * never sees half of it. A file that cannot be read, or a store whose last
 * write failed, changes from the copy in memory instead. The workspace is the
 * exception: a store keeps its own [UserSettings] workspace choice in memory
 * until it is changed through this store, so another app's choice reaches a
 * running app only when it next starts.
 *
 * Constructor injection of [settingsDir] lets tests redirect the
 * settings location to a temporary directory.  Production code uses the
 * no-arg `UserSettingsStore()` which resolves to `~/.ksl/`.
 *
 * Thread-safety: the underlying [MutableStateFlow] is safe for concurrent
 * updates from any thread; mutation methods are `@Synchronized` so the
 * file write and the flow update happen atomically.
 *
 * @param settingsDir directory containing `settings.toml`; defaults to
 *   `~/.ksl/`.
 * @param userHome the user's home directory, used to resolve the
 *   default workspace path and as the last-resort fallback for
 *   stale-path recovery.  Defaults to the JVM's `user.home` system
 *   property.
 * @param defaultWorkspaceProvider resolves the "out-of-the-box"
 *   workspace location when the user has not yet set one via
 *   [setCurrentDirectory] (and when a previously-saved path has gone
 *   stale).  Defaults to [resolveDefaultWorkspace], which prefers
 *   `<userHome>/Documents/KSLWork` and falls back to
 *   `<userHome>/KSLWork` on systems without a `Documents` folder.
 *   Tests can inject a temp-dir-based provider to stay isolated.
 */
class UserSettingsStore(
    private val settingsDir: Path = defaultSettingsDir(),
    private val userHome: Path = Path(System.getProperty("user.home")),
    private val defaultWorkspaceProvider: (Path) -> Path = ::resolveDefaultWorkspace
) {

    private val settingsFile: Path = settingsDir.resolve(SETTINGS_FILENAME)
    private val toml = Toml { ignoreUnknownKeys = true }

    private val mySettings: MutableStateFlow<UserSettings> =
        MutableStateFlow(loadOrDefault())

    /** Observable settings state.  Read-only; mutate via the public methods. */
    val settings: StateFlow<UserSettings> = mySettings.asStateFlow()

    /**
     * Resolves the active workspace path.  Returns the saved
     * `currentDirectory` when it exists on disk; otherwise resolves
     * the default workspace via [defaultWorkspaceProvider] and
     * materializes the directory if it does not yet exist (so
     * downstream consumers like file choosers always see a valid
     * starting point).  Stale saved paths are evicted on first read.
     *
     * The materialized default — typically `~/Documents/KSLWork` —
     * is *not* automatically promoted to the saved
     * `currentDirectory`; that requires an explicit
     * [setCurrentDirectory] call, normally from a user action
     * (*File ▸ Set Working Directory…* or saving a configuration
     * file into a new workspace).  Keeping the saved state empty
     * for first-run users means an upgrade that changes the default
     * location is transparent — there's no stale saved path to
     * migrate.
     */
    @Synchronized
    fun activeWorkspace(): Path {
        val current = mySettings.value.workspace.currentDirectory
        if (current != null) {
            val asPath = Path(current)
            if (asPath.exists() && asPath.isDirectory()) {
                return asPath
            }
            logger.warn { "Saved workspace '$current' no longer exists; falling back to default." }
            change(ownDirectory = null) { s ->
                s.copy(
                    workspace = s.workspace.copy(
                        // another app may have chosen a workspace since this store last read the file
                        currentDirectory = s.workspace.currentDirectory.takeIf { it != current },
                        recent = s.workspace.recent.copy(
                            directories = s.workspace.recent.directories - current
                        )
                    )
                )
            }
        }
        val fallback = defaultWorkspaceProvider(userHome)
        return try {
            if (!fallback.exists()) fallback.createDirectories()
            fallback
        } catch (t: Throwable) {
            logger.warn(t) { "Could not create default workspace '$fallback'; falling back to $userHome." }
            userHome
        }
    }

    /**
     * Sets the active workspace to [path] and bumps it to the front of
     * the recent-directories list (dedup, cap at [RECENT_LIMIT]).
     */
    @Synchronized
    fun setCurrentDirectory(path: Path) {
        val canonical = path.toAbsolutePath().normalize().toString()
        change(ownDirectory = canonical) { s ->
            val newRecent = (listOf(canonical) + s.workspace.recent.directories.filter { it != canonical })
                .take(RECENT_LIMIT)
            s.copy(
                workspace = s.workspace.copy(
                    currentDirectory = canonical,
                    recent = s.workspace.recent.copy(directories = newRecent)
                )
            )
        }
    }

    /**
     * Adds [path] to the recent-directories list without changing the
     * current directory.  Used when the user saves a file to a directory
     * other than the workspace.  Saving a file normally makes its parent
     * directory the new workspace, but consumers
     * may also want to record a directory as recently used without
     * promoting it.
     */
    @Synchronized
    fun addRecentDirectory(path: Path) {
        val canonical = path.toAbsolutePath().normalize().toString()
        change { s ->
            val newRecent = (listOf(canonical) + s.workspace.recent.directories.filter { it != canonical })
                .take(RECENT_LIMIT)
            s.copy(workspace = s.workspace.copy(recent = s.workspace.recent.copy(directories = newRecent)))
        }
    }

    /**
     * Promote [path] to the front of the recent-configurations list
     * (dedup, cap at [RECENT_LIMIT]).  Mirrors [addRecentDirectory] but
     * targets the configurations submenu rather than the workspace
     * submenu.  Called after a successful Save or Open of a TOML
     * configuration file, so reopening a recent document is one click
     * regardless of which workspace folder the user is currently in.
     */
    @Synchronized
    fun addRecentConfiguration(path: Path) {
        val canonical = path.toAbsolutePath().normalize().toString()
        change { s ->
            val newRecent = (listOf(canonical) + s.configurations.files.filter { it != canonical })
                .take(RECENT_LIMIT)
            s.copy(configurations = s.configurations.copy(files = newRecent))
        }
    }

    /**
     * Reads the settings file again, so [settings] shows the recent lists and other settings another app or server
     * wrote since this store read it. This store's own workspace choice is kept. A missing or unreadable file, or a
     * store whose last write failed, keeps the copy in memory.
     */
    @Synchronized
    fun refresh() {
        mySettings.value = withOwnDirectory(base(), mySettings.value.workspace.currentDirectory)
    }

    /** True when this store's last write failed, so the file may not hold its latest change. */
    private var myWriteFailed = false

    /**
     * True when this store's last change could not be written to the settings file (a read-only `~/.ksl`, for
     * example), so it is held only in memory and the other apps will not see it.
     */
    val lastWriteFailed: Boolean
        @Synchronized get() = myWriteFailed

    /**
     * Applies [edit] to the settings as the file holds them now (see [base]), writes the result, and keeps it in
     * memory with [ownDirectory] as this store's workspace choice.
     */
    private fun change(
        ownDirectory: String? = mySettings.value.workspace.currentDirectory,
        edit: (UserSettings) -> UserSettings,
    ) {
        val edited = edit(base())
        persist(edited)
        mySettings.value = withOwnDirectory(edited, ownDirectory)
    }

    /** What a change starts from: the file, unless it cannot be read or this store's last write failed. */
    private fun base(): UserSettings = if (myWriteFailed) mySettings.value else readFile() ?: mySettings.value

    private fun withOwnDirectory(settings: UserSettings, ownDirectory: String?): UserSettings =
        if (settings.workspace.currentDirectory == ownDirectory) settings
        else settings.copy(workspace = settings.workspace.copy(currentDirectory = ownDirectory))

    /** The file's settings, or null when there is no file or it cannot be read. */
    private fun readFile(): UserSettings? =
        try {
            if (settingsFile.exists()) toml.decodeFromString(UserSettings.serializer(), settingsFile.readText())
            else null
        } catch (t: Throwable) {
            logger.warn(t) { "Could not read $settingsFile; keeping the settings in memory." }
            null
        }

    private fun loadOrDefault(): UserSettings = readFile() ?: UserSettings()

    /** Replaces the file with [settings], through a temporary file, so a reader never sees half a file. */
    private fun persist(settings: UserSettings) {
        var temporary: Path? = null
        try {
            if (!settingsDir.exists()) settingsDir.createDirectories()
            val text = toml.encodeToString(UserSettings.serializer(), settings)
            temporary = Files.createTempFile(settingsDir, SETTINGS_FILENAME, ".tmp").also { it.writeText(text) }
            try {
                Files.move(temporary, settingsFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(temporary, settingsFile, StandardCopyOption.REPLACE_EXISTING)
            }
            myWriteFailed = false
        } catch (t: Throwable) {
            myWriteFailed = true
            temporary?.let { runCatching { Files.deleteIfExists(it) } }
            logger.warn(t) { "Could not write $settingsFile; in-memory state retained." }
        }
    }

    companion object {
        const val SETTINGS_FILENAME: String = "settings.toml"
        const val RECENT_LIMIT: Int = 8

        /** Default settings directory: `~/.ksl/`. */
        fun defaultSettingsDir(): Path =
            Path(System.getProperty("user.home")).resolve(".ksl")

        /**
         * Default out-of-the-box workspace location for KSL apps.
         *
         * Preference order:
         *  1. `<userHome>/Documents/KSLWork` — when `Documents`
         *     exists.  Standard on macOS and Windows; also present
         *     on most desktop Linux distributions.
         *  2. `<userHome>/KSLWork` — fallback for systems without a
         *     `Documents` folder.
         *
         * Either path is created on demand by [activeWorkspace] when
         * it is selected.  The "KSLWork" subdirectory keeps the
         * app's `configs/` and `output/` folders contained, so KSL
         * does not pollute a user's general-purpose Documents tree.
         */
        fun resolveDefaultWorkspace(userHome: Path): Path {
            val documents = userHome.resolve("Documents")
            val base = if (documents.exists() && documents.isDirectory()) documents else userHome
            return base.resolve(WORKSPACE_FOLDER_NAME)
        }

        /** Name of the per-user workspace folder ("KSLWork"). */
        const val WORKSPACE_FOLDER_NAME: String = "KSLWork"
    }
}
