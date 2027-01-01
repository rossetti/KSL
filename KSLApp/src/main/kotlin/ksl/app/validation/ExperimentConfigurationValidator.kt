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

import ksl.app.config.experiment.ControlBinding
import ksl.app.config.experiment.ExperimentConfiguration
import ksl.simulation.ModelDescriptor
import ksl.utilities.random.rvariable.parameters.RVParameterSetter

/**
 * The experiment configuration's validator. The document's structure (at least one factor, unique factor names, a
 * design consistent with its levels) is checked as the document is built, so a document that breaks it does not
 * decode. This adds the check that needs the model: every factor binds to a control or random-variable parameter
 * the model has.
 */
object ExperimentConfigurationValidator {

    /** The code of a factor whose binding names no input of the model. */
    const val UNKNOWN_INPUT = "unknownInput"

    /** Checks [config] against the model [descriptor] describes. */
    fun validate(config: ExperimentConfiguration, descriptor: ModelDescriptor): ValidationResult {
        val errors = mutableListOf<FieldError>()
        config.factors.forEachIndexed { i, factor ->
            val key = when (val binding = factor.binding) {
                is ControlBinding.Control -> binding.controlKey
                is ControlBinding.RVParameter ->
                    "${binding.rvName}${RVParameterSetter.rvParamConCatChar}${binding.paramName}"
            }
            if (key !in descriptor.inputNames) {
                errors.add(
                    FieldError(
                        path = "factors[$i].binding",
                        message = "input key '$key' is not a control or RV parameter of model '${descriptor.modelIdentifier}'",
                        severity = ValidationSeverity.ERROR,
                        code = UNKNOWN_INPUT,
                    ),
                )
            }
        }
        return ValidationResult(errors = errors)
    }
}
