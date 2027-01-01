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
import ksl.app.validation.ValidationSeverity
import org.junit.jupiter.api.DisplayName
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class OpenFailureMessageTest {

    private fun error(path: String, message: String, code: String) = FieldError(path, message, ValidationSeverity.ERROR, code)

    @Test
    @DisplayName("an open failure names the file and each error's path, message and code")
    fun namesTheFileAndEachError() {
        val validation = ValidationResult(
            errors = listOf(error("scenarios[0].name", "expected a string", "wrongType"), error("", "not TOML", "unreadable")),
        )
        assertEquals(
            "Could not open run.toml: scenarios[0].name: expected a string (code wrongType); not TOML (code unreadable)",
            openFailureMessage(Path.of("/work/configs/run.toml"), validation),
        )
    }

    @Test
    @DisplayName("an open failure lists the first errors and counts the rest")
    fun listsTheFirstErrorsAndCountsTheRest() {
        val validation = ValidationResult(errors = (1..5).map { error("f$it", "bad", "wrongType") })
        assertEquals(
            "Could not open a.toml: f1: bad (code wrongType); f2: bad (code wrongType); f3: bad (code wrongType); " +
                "and 2 more",
            openFailureMessage(Path.of("a.toml"), validation),
        )
    }
}
