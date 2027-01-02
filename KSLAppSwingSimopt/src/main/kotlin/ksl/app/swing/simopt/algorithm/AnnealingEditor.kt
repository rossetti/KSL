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

/** The simulated annealing card: the replications per evaluation, the temperature, the cooling schedule and the
 *  stopping temperature. */
class AnnealingEditor(errors: ValidationFeedbackBus, scope: CoroutineScope) :
    SolverSpecEditor<SolverSpec.SimulatedAnnealing>(
        SolverAlgorithm.SIMULATED_ANNEALING, SolverSpec.SimulatedAnnealing::class, errors, scope
    ) {

    private val replicationsField = committedField()
    private val temperatureEditor = TemperatureSpecEditor(onChanged = { fieldsChanged() })
    private val coolingEditor = CoolingScheduleEditor(onChanged = { fieldsChanged() })
    private val stoppingField = committedField()

    init {
        layOut(
            stacked(
                form(Triple("Replications/eval:", marked(replicationsField, "replicationsPerEvaluation"), null)),
                titled("Initial temperature", temperatureEditor),
                titled("Cooling schedule", coolingEditor),
                form(Triple("Stopping temperature:", marked(stoppingField, "stoppingTemperature"), null))
            ),
            null
        )
    }

    override fun showSpec(spec: SolverSpec.SimulatedAnnealing) {
        show(replicationsField, spec.replicationsPerEvaluation.toString())
        if (temperatureEditor.value != spec.temperature) temperatureEditor.setValue(spec.temperature)
        if (coolingEditor.value != spec.coolingSchedule) coolingEditor.setValue(spec.coolingSchedule)
        show(stoppingField, spec.stoppingTemperature.toString())
    }

    override fun readSpec(base: SolverSpec.SimulatedAnnealing): SolverSpec.SimulatedAnnealing? {
        return base.copy(
            replicationsPerEvaluation = replicationsField.intValue() ?: return null,
            temperature = temperatureEditor.value ?: return null,
            coolingSchedule = coolingEditor.value ?: return null,
            stoppingTemperature = stoppingField.doubleValue() ?: return null
        )
    }

    override fun summary(): String = "stopping temperature ${spec().stoppingTemperature}"
}
