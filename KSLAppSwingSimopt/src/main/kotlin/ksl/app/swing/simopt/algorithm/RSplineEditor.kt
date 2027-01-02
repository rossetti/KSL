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


package ksl.app.swing.simopt.algorithm

import kotlinx.coroutines.CoroutineScope
import ksl.app.config.optimization.SolverSpec
import ksl.app.validation.ValidationFeedbackBus
import ksl.simopt.solvers.SolverAlgorithm

/** The R-SPLINE card: the replication schedule, which sets the replications per evaluation. */
class RSplineEditor(errors: ValidationFeedbackBus, scope: CoroutineScope) :
    SolverSpecEditor<SolverSpec.RSpline>(SolverAlgorithm.R_SPLINE, SolverSpec.RSpline::class, errors, scope) {

    private val initialField = committedField()
    private val growthField = committedField()
    private val maximumField = committedField()

    init {
        layOut(
            stacked(
                form(
                    Triple("Initial replications:", marked(initialField, "initialNumReps"), null),
                    Triple("Growth rate:", marked(growthField, "sampleSizeGrowthRate"), null),
                    Triple("Maximum replications:", marked(maximumField, "maxNumReplications"), null)
                ),
                noteLabel("R-SPLINE sets the replications per evaluation by this schedule.")
            ),
            null
        )
    }

    override fun showSpec(spec: SolverSpec.RSpline) {
        show(initialField, spec.initialNumReps.toString())
        show(growthField, spec.sampleSizeGrowthRate.toString())
        show(maximumField, spec.maxNumReplications.toString())
    }

    override fun readSpec(base: SolverSpec.RSpline): SolverSpec.RSpline? {
        return base.copy(
            initialNumReps = initialField.intValue() ?: return null,
            sampleSizeGrowthRate = growthField.doubleValue() ?: return null,
            maxNumReplications = maximumField.intValue() ?: return null
        )
    }

    override fun summary(): String {
        val spec = spec()
        return "replications from ${spec.initialNumReps}, growth ${spec.sampleSizeGrowthRate}, at most ${spec.maxNumReplications}"
    }
}
