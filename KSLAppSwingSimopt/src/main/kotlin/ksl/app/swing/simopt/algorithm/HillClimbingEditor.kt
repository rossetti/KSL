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

/** The stochastic hill climbing card: the replications per evaluation. */
class HillClimbingEditor(errors: ValidationFeedbackBus, scope: CoroutineScope) :
    SolverSpecEditor<SolverSpec.StochasticHillClimbing>(
        SolverAlgorithm.STOCHASTIC_HILL_CLIMBING, SolverSpec.StochasticHillClimbing::class, errors, scope
    ) {

    private val replicationsField = committedField()

    init {
        layOut(form(Triple("Replications/eval:", marked(replicationsField, "replicationsPerEvaluation"), null)), null)
    }

    override fun showSpec(spec: SolverSpec.StochasticHillClimbing) {
        show(replicationsField, spec.replicationsPerEvaluation.toString())
    }

    override fun readSpec(base: SolverSpec.StochasticHillClimbing): SolverSpec.StochasticHillClimbing? {
        val replications = replicationsField.intValue() ?: return null
        return base.copy(replicationsPerEvaluation = replications)
    }

    override fun summary(): String = "${spec().replicationsPerEvaluation} replications per evaluation"
}
