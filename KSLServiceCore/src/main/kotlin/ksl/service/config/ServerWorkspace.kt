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

import java.nio.file.Path

/**
 * The workspace a running server works in: where it finds bundles and writes run output and cached results.
 *
 * It starts as the user's active workspace when the server starts and changes only when the server is asked to
 * change it (the `set_workspace` tool). The server reads it from here rather than from the settings file, so a
 * lookup costs nothing and every part of the server agrees on it. A change made in a desktop app reaches the
 * server when it next starts.
 *
 * @param initial the workspace at startup.
 */
class ServerWorkspace(initial: Path) {

    @Volatile
    private var myPath: Path = initial

    /** The workspace now. */
    fun current(): Path = myPath

    /** Makes [path] the workspace from now on. */
    fun moveTo(path: Path) {
        myPath = path
    }
}
