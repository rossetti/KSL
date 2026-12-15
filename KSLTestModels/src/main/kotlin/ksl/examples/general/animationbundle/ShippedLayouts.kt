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

package ksl.examples.general.animationbundle

import ksl.app.animation.layout.AnimationLayout
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Reads the layouts that ship with the suite, from the repository's `docs/animations/layouts` folder, so a test
 * can draw an example model with its real layout.
 *
 * The folder is the `layouts` system property when set, else the first `docs/animations/layouts` found walking
 * up from the working directory (a module's test task runs in the module's folder).
 */
object ShippedLayouts {

    /** The bundle id of the animation examples, the folder their layouts ship in. */
    const val ANIMATION_EXAMPLES: String = "edu.uark.ksl.animation-examples"

    /** The bundle id of the vehicle examples. */
    const val VEHICLE_EXAMPLES: String = "edu.uark.ksl.vehicle-examples"

    /** The folder holding one sub-folder of `.lay.toml` files per bundle id. */
    val root: Path by lazy {
        System.getProperty("layouts")?.let { return@lazy Paths.get(it) }
        var dir: Path? = Paths.get("").toAbsolutePath()
        while (dir != null) {
            val candidate = dir.resolve("docs/animations/layouts")
            if (Files.isDirectory(candidate)) return@lazy candidate
            dir = dir.parent
        }
        error("no docs/animations/layouts above ${Paths.get("").toAbsolutePath()}; set -Dlayouts")
    }

    /** The shipped layout file of [modelName] in bundle [bundleId]. */
    fun file(modelName: String, bundleId: String = ANIMATION_EXAMPLES): Path =
        root.resolve(bundleId).resolve("$modelName.lay.toml")

    /** The shipped layout of [modelName] in bundle [bundleId]. */
    fun read(modelName: String, bundleId: String = ANIMATION_EXAMPLES): AnimationLayout =
        AnimationLayout.read(file(modelName, bundleId))
}
