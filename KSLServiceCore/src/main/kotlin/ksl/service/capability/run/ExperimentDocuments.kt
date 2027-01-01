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

package ksl.service.capability.run

import ksl.app.config.ModelReference
import ksl.app.config.experiment.ControlBinding
import ksl.app.config.experiment.DesignSpec
import ksl.app.config.experiment.ExperimentConfiguration
import ksl.app.config.experiment.ExperimentConfigurationJson
import ksl.app.validation.ExperimentConfigurationValidator
import ksl.app.validation.ValidationResult
import ksl.app.config.experiment.FactorSpec
import ksl.app.config.experiment.ReplicationSpec
import ksl.simulation.ModelDescriptor
import ksl.service.store.ResultStore
import ksl.utilities.random.rvariable.parameters.RVParameterSetter

/**
 * The experiment capability's service-side document surface: the content key an experiment's result is stored
 * under, and a ready-to-edit scaffold. The document's codecs, decoder and validator are in KSLApp, beside the
 * document (`ExperimentConfigurationJson`, `ExperimentConfigurationDocuments`, `ExperimentConfigurationValidator`);
 * [validate] reaches the validator for the servers.
 */
object ExperimentDocuments {

    /** The content key the batch result is cached under (the document is the request).
     *  [versionSalt] folds in the model's code version so a rebuilt model invalidates it. */
    fun key(config: ExperimentConfiguration, versionSalt: String = ""): String =
        ResultStore.sha256("$versionSalt|experiment-doc:" + ExperimentConfigurationJson.encode(config))

    /**
     * A ready-to-edit two-level factorial scaffold over the model's first two
     * numeric factors — its `@KSLControl` numeric controls first, then its random
     * variable parameters (for a queueing model the natural factors are its RV
     * means, e.g. mean service / mean time-between-arrivals). Each factor's low
     * level is the current value and the high level is +1; 10 reps per point.
     * Candidates whose current value cannot seed a strictly-increasing level pair
     * are skipped — a ±∞ "run forever" control (an EventGenerator's
     * initialEndingTime), or a value so large that value + 1 == value. The author
     * edits the levels/factors and submits. Requires ≥2 usable numeric factors
     * total — controls plus RV parameters — since a factorial needs at least two.
     */
    fun template(descriptor: ModelDescriptor, modelId: String): ExperimentConfiguration {
        // Candidate factors: @KSLControl numeric controls first, then RV distribution
        // parameters. Both are first-class factors (validate()/inputNames accept either),
        // so a model whose only tunable factors are RV means (M/M/1, etc.) still scaffolds.
        // Carry only (name, current value, binding) here and construct the FactorSpec for the
        // chosen two LAST: FactorSpec validates "levels strictly increasing" at construction,
        // so eagerly building one for an unusable candidate (e.g. initialEndingTime = +∞, whose
        // [∞, ∞+1] = [∞, ∞]) would abort the whole scaffold even though it is never selected.
        val controlCandidates: List<Triple<String, Double, ControlBinding>> =
            descriptor.controls.numericControls.map {
                Triple(it.keyName, it.value, ControlBinding.Control(it.keyName))
            }
        val rvCandidates: List<Triple<String, Double, ControlBinding>> =
            descriptor.rvParameterData.map {
                val key = "${it.rvName}${RVParameterSetter.rvParamConCatChar}${it.paramName}"
                Triple(key, it.paramValue, ControlBinding.RVParameter(it.rvName, it.paramName))
            }
        val factors = (controlCandidates + rvCandidates)
            .filter { (_, low, _) -> low.isFinite() && low + 1.0 > low }
            .take(2)
            .map { (name, low, binding) ->
                FactorSpec(name = name, levels = listOf(low, low + 1.0), binding = binding)
            }
        require(factors.size >= 2) {
            val total = descriptor.controls.numericControls.size + descriptor.rvParameterData.size
            "a factorial experiment needs at least two numeric factors (controls or RV parameters) " +
                "with usable default levels; '$modelId' has $total candidate(s)"
        }
        return ExperimentConfiguration(
            modelReference = ModelReference.ByProviderId(modelId),
            factors = factors,
            designSpec = DesignSpec.TwoLevelFactorial(),
            replications = ReplicationSpec.Uniform(10),
        )
    }

    /** The configuration checked against the model [descriptor] describes, by `ExperimentConfigurationValidator`. */
    fun validate(config: ExperimentConfiguration, descriptor: ModelDescriptor): ValidationResult =
        ExperimentConfigurationValidator.validate(config, descriptor)
}
