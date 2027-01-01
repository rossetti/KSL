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


package ksl.app.swing.common.validation

import ksl.app.validation.FieldError
import ksl.app.validation.ValidationResult
import java.nio.file.Path

/** The most errors [openFailureMessage] lists before it counts the rest. */
const val OPEN_FAILURE_LISTED_ERRORS: Int = 3

/**
 * What a desktop app tells the user when the file at [path] does not open as a document: the file's name, then
 * each of the first [OPEN_FAILURE_LISTED_ERRORS] errors of [validation] as its field path, message and code, then
 * how many more there are. For example, `Could not open run.toml: analysisName: expected a string (code
 * wrongType)`.
 */
fun openFailureMessage(path: Path, validation: ValidationResult): String {
    val errors = validation.errors
    val listed = errors.take(OPEN_FAILURE_LISTED_ERRORS).joinToString("; ") { it.describe() }
    val more = errors.size - OPEN_FAILURE_LISTED_ERRORS
    val rest = if (more > 0) "; and $more more" else ""
    return "Could not open ${path.fileName}: $listed$rest"
}

private fun FieldError.describe(): String =
    (if (path.isEmpty()) message else "$path: $message") + " (code $code)"
