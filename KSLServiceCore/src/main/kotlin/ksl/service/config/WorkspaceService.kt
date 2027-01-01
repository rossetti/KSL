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

import ksl.app.config.sanitizeAnalysisName
import ksl.app.settings.UserSettingsStore
import java.nio.file.Files
import java.nio.file.Path

/**
 * The workspace a running server works in, and the one way a server reads or changes the user's workspace settings.
 *
 * It starts as the user's active workspace and changes only when the server is asked to change it (the
 * `set_workspace` tool), so every part of the server agrees on it and a lookup costs nothing. A change made in a
 * desktop app reaches the server when it next starts. The server's folders (bundles, run output, cached results,
 * saved documents) are read from here for the current workspace.
 *
 * @param config the server's configuration, which places its folders in a workspace
 * @param settings the user's settings, shared with the desktop apps
 */
class WorkspaceService(
    private val config: ServerConfig = ServerConfig(),
    private val settings: UserSettingsStore = UserSettingsStore(),
) {

    /** The workspace now, or null until it is first asked for (the settings are read then, not at construction). */
    @Volatile
    private var myCurrent: Path? = null

    /** The workspace now. */
    fun current(): Path = myCurrent ?: synchronized(this) {
        myCurrent ?: settings.activeWorkspace().also { myCurrent = it }
    }

    /**
     * Makes [path] the workspace: checks that it is an existing folder, saves it as the user's active workspace (the
     * desktop apps see it when they next start) and moves the server to it. A refused move changes nothing; a move
     * whose choice could not be saved still moves the server (see [WorkspaceMove.Moved]).
     */
    @Synchronized
    fun moveTo(path: Path): WorkspaceMove {
        if (!Files.exists(path)) return WorkspaceMove.Missing(path)
        if (!Files.isDirectory(path)) return WorkspaceMove.NotAFolder(path)
        val previous = current()
        settings.setCurrentDirectory(path)
        val saved = !settings.lastWriteFailed
        val moved = settings.activeWorkspace()
        myCurrent = moved
        return WorkspaceMove.Moved(previous, moved, saved)
    }

    /** The server's own folder in the current workspace (`<workspace>/KSLServer`), without creating it. */
    fun serverFolder(): Path = serverFolderOf(current())

    /** The server's own folder in [workspace]. */
    fun serverFolderOf(workspace: Path): Path = workspace.resolve(ServerConfig.SERVER_APP_FOLDER)

    /** The folder [sub] of the server's folder in the current workspace, created if it is missing. */
    fun appFolder(sub: String): Path = Files.createDirectories(config.appFolder(current()).resolve(sub))

    /**
     * The workspace now, the server's folder in it, whether the server is in the default workspace, and the user's
     * recent lists as the settings file holds them now.
     */
    fun describe(): WorkspaceDescription {
        val workspace = current()
        settings.refresh()
        val now = settings.settings.value
        return WorkspaceDescription(
            workspace = workspace,
            serverFolder = serverFolderOf(workspace),
            isDefault = now.workspace.currentDirectory == null,
            recentWorkspaces = now.workspace.recent.directories,
            recentConfigurations = now.configurations.files,
        )
    }

    /** [raw] as a safe file or analysis name, the way the desktop apps name their output. */
    fun safeName(raw: String): String = sanitizeAnalysisName(raw)

    /** The bundle folders the server watches, for the current workspace. */
    fun bundleDirs(): List<Path> = config.bundleDirs(current())

    /** The result cache's folder, for the current workspace. */
    fun resultCacheDir(): Path = config.resultCacheDir(current())

    /** The root of the server's run output, for the current workspace. */
    fun outputRoot(): Path = config.outputRoot(current())

    /** The folder of the documents saved through the server, for the current workspace. */
    fun documentsDir(): Path = config.documentsDir(current())

    /** The folder of the usage log, for the current workspace. */
    fun usageDir(): Path = config.usageDir(current())

    /** The folder of the server's logs, for the current workspace. */
    fun logDir(): Path = config.logDir(current())
}

/** How a [WorkspaceService.moveTo] ended. */
sealed interface WorkspaceMove {

    /**
     * The server moved from [previous] to [current]. [saved] is false when the choice could not be written to the
     * user's settings, so only this server moved.
     */
    data class Moved(val previous: Path, val current: Path, val saved: Boolean = true) : WorkspaceMove

    /** Refused: there is nothing at [path]. */
    data class Missing(val path: Path) : WorkspaceMove

    /** Refused: [path] is a file, not a folder. */
    data class NotAFolder(val path: Path) : WorkspaceMove
}

/**
 * What a server reports about its workspace.
 *
 * @property workspace the server's workspace now
 * @property serverFolder the server's own folder in it
 * @property isDefault true when the server is in the default workspace, no workspace having been chosen
 * @property recentWorkspaces the user's recent workspaces, most recent first
 * @property recentConfigurations the user's recent configuration files, most recent first
 */
data class WorkspaceDescription(
    val workspace: Path,
    val serverFolder: Path,
    val isDefault: Boolean,
    val recentWorkspaces: List<String>,
    val recentConfigurations: List<String>,
)
