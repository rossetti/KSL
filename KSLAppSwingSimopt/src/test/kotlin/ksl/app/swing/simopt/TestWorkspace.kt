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

package ksl.app.swing.simopt

import ksl.app.settings.UserSettingsStore
import java.nio.file.Files
import java.nio.file.Path

/**
 * A settings store for tests whose settings file and workspace sit in a new temporary folder, so a test
 * controller writes its run folders there and never into the user's own workspace.
 */
internal fun testSettingsStore(): UserSettingsStore {
    val root: Path = Files.createTempDirectory("simopt-test").toRealPath()
    root.toFile().deleteOnExit()
    return UserSettingsStore(
        settingsDir = root.resolve("settings"),
        userHome = root,
        defaultWorkspaceProvider = { root.resolve("KSLWork") }
    )
}
