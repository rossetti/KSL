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
import ksl.app.config.optimization.CESamplerSpec
import ksl.app.config.optimization.SolverSpec
import ksl.app.validation.ValidationFeedbackBus
import ksl.simopt.solvers.SolverAlgorithm

/** The cross-entropy card: the replications per evaluation and the sampler, with the elite fraction and the
 *  sample size under Advanced. A blank elite fraction or sample size leaves the choice to KSLCore. */
class CrossEntropyEditor(errors: ValidationFeedbackBus, scope: CoroutineScope) :
    SolverSpecEditor<SolverSpec.CrossEntropy>(
        SolverAlgorithm.CROSS_ENTROPY, SolverSpec.CrossEntropy::class, errors, scope
    ) {

    private val replicationsField = committedField()
    private val samplerEditor = CeSamplerEditor(onChanged = { fieldsChanged() })
    private val eliteField = committedField()
    private val sampleSizeField = committedField()

    init {
        layOut(
            stacked(
                form(Triple("Replications/eval:", marked(replicationsField, "replicationsPerEvaluation"), null)),
                titled("Sampler (multivariate normal)", samplerEditor)
            ),
            form(
                Triple("Elite fraction:", marked(eliteField, "elitePct"), BLANK_NOTE),
                Triple("Sample size:", marked(sampleSizeField, "ceSampleSize"), BLANK_NOTE)
            )
        )
    }

    override fun showSpec(spec: SolverSpec.CrossEntropy) {
        show(replicationsField, spec.replicationsPerEvaluation.toString())
        val sampler = spec.sampler as? CESamplerSpec.Normal
        if (sampler != null && samplerEditor.value != sampler) samplerEditor.setValue(sampler)
        show(eliteField, spec.elitePct?.toString().orEmpty())
        show(sampleSizeField, spec.ceSampleSize?.toString().orEmpty())
    }

    override fun readSpec(base: SolverSpec.CrossEntropy): SolverSpec.CrossEntropy? {
        val elite = if (eliteField.text.isBlank()) null else eliteField.doubleValue() ?: return null
        val sampleSize = if (sampleSizeField.text.isBlank()) null else sampleSizeField.intValue() ?: return null
        return base.copy(
            replicationsPerEvaluation = replicationsField.intValue() ?: return null,
            sampler = samplerEditor.value ?: return null,
            elitePct = elite,
            ceSampleSize = sampleSize
        )
    }

    override fun summary(): String {
        val spec = spec()
        val elite = spec.elitePct?.toString() ?: "default"
        val size = spec.ceSampleSize?.toString() ?: "default"
        return "elite fraction $elite, sample size $size"
    }

    private companion object {
        const val BLANK_NOTE = "(blank = KSL default)"
    }
}
