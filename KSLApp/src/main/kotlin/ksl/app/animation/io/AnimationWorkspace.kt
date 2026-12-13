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

package ksl.app.animation.io

import ksl.app.session.AppWorkspacePaths
import ksl.app.single.results.SingleAppPaths
import java.nio.file.Path

/**
 * Where the animation app keeps a model's files in a workspace: `<workspace>/KSLAnimation/<Model>/`, with its
 * layouts in `layouts/`. The app and the server both find a model's layouts here, so a layout the server edits
 * is the one the app has open.
 */
object AnimationWorkspace {

    /** The animation app's folder under a workspace. */
    const val APP_FOLDER: String = "KSLAnimation"

    /** The folder name a model's files are kept under: its name with unsafe characters replaced, and never only dots. */
    fun modelFolderName(modelName: String): String =
        modelName.ifBlank { SingleAppPaths.UNTITLED }.replace(Regex("[^A-Za-z0-9-_.]"), "_")
            .let { if (it.all { c -> c == '.' }) it.replace('.', '_') else it }

    /** `<workspace>/KSLAnimation/<Model>/`. */
    fun modelDir(workspace: Path, modelName: String): Path =
        AppWorkspacePaths.appWorkspaceDir(workspace, APP_FOLDER).resolve(modelFolderName(modelName))

    /** `<workspace>/KSLAnimation/<Model>/layouts/`. */
    fun layoutsDir(workspace: Path, modelName: String): Path = modelDir(workspace, modelName).resolve("layouts")
}
