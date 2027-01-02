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


package ksl.app.validation

import ksl.app.config.optimization.EvaluationSpec
import ksl.app.config.optimization.OptimizationProblemSpec

/**
 * What a solver registry entry's checks see and report through: the problem and evaluation sections of the
 * document, and the validator's result. Every field name it is given is relative to the `solver` section, so
 * `"temperature.sampleSize"` reports at `solver.temperature.sampleSize`.
 *
 * @property problem the problem section the specification is to solve
 * @property evaluation the evaluation section
 */
class OptimizationCheckContext internal constructor(
    val problem: OptimizationProblemSpec,
    val evaluation: EvaluationSpec,
    private val builder: RunConfigurationValidator.ValidationResultBuilder
) {

    /** Reports an error with [code] at the solver field [field]. */
    fun error(field: String, code: String, message: String) =
        builder.error(path = pathOf(field), code = code, message = message)

    /** Reports a warning with [code] at the solver field [field]. */
    fun warning(field: String, code: String, message: String) =
        builder.warning(path = pathOf(field), code = code, message = message)

    /** Reports `OUT_OF_RANGE` at the solver field [field] unless [inRange]. */
    fun range(inRange: Boolean, field: String, message: String) {
        if (!inRange) error(field, OUT_OF_RANGE, message)
    }

    /** Reports `OUT_OF_RANGE` at the solver field [field] unless [value] is at least 1. */
    fun atLeastOne(value: Int, field: String) =
        range(value >= 1, field, "${leaf(field)} must be at least 1; it is $value.")

    /** Reports `OUT_OF_RANGE` at the solver field [field] unless [value] is finite and above 0. */
    fun positiveFinite(value: Double, field: String) =
        range(value > 0.0 && value.isFinite(), field, "${leaf(field)} must be finite and above 0; it is $value.")

    /** Reports `OUT_OF_RANGE` at the solver field [field] unless [value] lies from 0 to 1. */
    fun probability(value: Double, field: String) =
        range(value in 0.0..1.0, field, "${leaf(field)} must lie from 0 to 1; it is $value.")

    /** Reports `OUT_OF_RANGE` at the solver field [field] unless [value] is finite and at least 0. */
    fun nonNegativeFinite(value: Double, field: String) =
        range(value.isFinite() && value >= 0.0, field, "${leaf(field)} must be finite and >= 0; it is $value.")

    /** Reports `OUT_OF_RANGE` at the solver field [field] unless [value] is finite. */
    fun finite(value: Double, field: String) =
        range(value.isFinite(), field, "${leaf(field)} must be finite; it is $value.")

    private fun pathOf(field: String) = "solver.$field"

    private fun leaf(field: String) = field.substringAfterLast('.')

    companion object {
        /** The code of a value outside the range its field allows. */
        const val OUT_OF_RANGE = "OUT_OF_RANGE"
    }
}
