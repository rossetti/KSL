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


package ksl.app.optimization.results

import ksl.app.config.optimization.OptimizationProblemSpec
import ksl.simopt.evaluator.Solution
import ksl.utilities.Interval
import java.nio.file.Files
import java.nio.file.Path

/**
 * Writes `recommended_solution.csv`: one row with the input columns, `est_obj`, `pen_obj`, `ci_lower` and
 * `ci_upper`. The interval columns are empty when the solver gives no interval.
 */
object RecommendedSolutionCsvWriter {

    /** The file's text for [solution], its [interval] if any, and the inputs of [problem]. */
    fun encode(solution: Solution, interval: Interval?, problem: OptimizationProblemSpec): String {
        val names = problem.inputs.map { it.name }
        val header = names.map(::quote) + listOf("est_obj", "pen_obj", "ci_lower", "ci_upper")
        val row = names.map { solution.inputMap[it]?.toString() ?: "" } + listOf(
            solution.estimatedObjFncValue.toString(),
            solution.penalizedObjFncValue.toString(),
            interval?.lowerLimit?.toString() ?: "",
            interval?.upperLimit?.toString() ?: ""
        )
        return header.joinToString(",") + "\n" + row.joinToString(",") + "\n"
    }

    /** Writes the file at [path]; returns false when it cannot be written, and never throws. */
    fun write(solution: Solution, interval: Interval?, problem: OptimizationProblemSpec, path: Path): Boolean = try {
        Files.createDirectories(path.parent)
        Files.writeString(path, encode(solution, interval, problem))
        true
    } catch (_: Throwable) {
        false
    }

    private fun quote(s: String): String =
        if (!s.contains(',') && !s.contains('"') && !s.contains('\n')) s else "\"" + s.replace("\"", "\"\"") + "\""
}
