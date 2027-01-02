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
import ksl.app.config.optimization.CrossoverSpec
import ksl.app.config.optimization.MutationSpec
import ksl.app.config.optimization.SelectionSpec
import ksl.app.config.optimization.SolverSpec
import ksl.app.validation.ValidationFeedbackBus
import ksl.simopt.solvers.SolverAlgorithm
import kotlin.reflect.KClass

/**
 * The genetic algorithm card: the replications per evaluation, the population size and the three operators, with each
 * operator's parameter, the crossover and mutation rates and the elite count under Advanced. An operator's parameter
 * field is enabled only while that operator is chosen.
 */
class GeneticAlgorithmEditor(errors: ValidationFeedbackBus, scope: CoroutineScope) :
    SolverSpecEditor<SolverSpec.GeneticAlgorithm>(
        SolverAlgorithm.GENETIC_ALGORITHM, SolverSpec.GeneticAlgorithm::class, errors, scope
    ) {

    private val replicationsField = committedField()
    private val populationField = committedField()
    private val selectionBox = ChoiceBox<KClass<out SelectionSpec>>(
        listOf(
            "Tournament" to SelectionSpec.Tournament::class,
            "Rank" to SelectionSpec.Rank::class,
            "Roulette wheel" to SelectionSpec.RouletteWheel::class
        ),
        onChanged = ::choiceChanged
    )
    private val crossoverBox = ChoiceBox<KClass<out CrossoverSpec>>(
        listOf(
            "Blend" to CrossoverSpec.Blend::class,
            "Uniform" to CrossoverSpec.Uniform::class,
            "Single point" to CrossoverSpec.SinglePoint::class
        ),
        onChanged = ::choiceChanged
    )
    private val mutationBox = ChoiceBox<KClass<out MutationSpec>>(
        listOf(
            "Gaussian" to MutationSpec.Gaussian::class,
            "Uniform reset" to MutationSpec.UniformReset::class
        ),
        onChanged = ::choiceChanged
    )
    private val tournamentSizeField = committedField()
    private val selectionPressureField = committedField()
    private val blendAlphaField = committedField()
    private val swapProbabilityField = committedField()
    private val perGeneRateField = committedField()
    private val sigmaFactorField = committedField()
    private val crossoverRateField = committedField()
    private val mutationRateField = committedField()
    private val eliteCountField = committedField()

    init {
        layOut(
            form(
                Triple("Replications/eval:", marked(replicationsField, "replicationsPerEvaluation"), null),
                Triple("Population size:", marked(populationField, "populationSize"), null),
                Triple("Selection:", selectionBox, null),
                Triple("Crossover:", crossoverBox, null),
                Triple("Mutation:", mutationBox, null)
            ),
            form(
                Triple("Tournament size:", marked(tournamentSizeField, "selection.tournamentSize"), null),
                Triple("Selection pressure:", marked(selectionPressureField, "selection.selectionPressure"), null),
                Triple("Blend alpha:", marked(blendAlphaField, "crossover.alpha"), null),
                Triple("Swap probability:", marked(swapProbabilityField, "crossover.swapProbability"), null),
                Triple("Per-gene rate:", marked(perGeneRateField, "mutation.perGeneRate"), null),
                Triple("Sigma factor:", marked(sigmaFactorField, "mutation.sigmaFactor"), null),
                Triple("Crossover rate:", marked(crossoverRateField, "crossoverRate"), null),
                Triple("Mutation rate:", marked(mutationRateField, "mutationRate"), null),
                Triple("Elite count:", marked(eliteCountField, "eliteCount"), null)
            )
        )
        // Each operator's parameter starts at its default, so a newly chosen operator reads.
        tournamentSizeField.text = SelectionSpec.Tournament().tournamentSize.toString()
        selectionPressureField.text = SelectionSpec.Rank().selectionPressure.toString()
        blendAlphaField.text = CrossoverSpec.Blend().alpha.toString()
        swapProbabilityField.text = CrossoverSpec.Uniform().swapProbability.toString()
        perGeneRateField.text = MutationSpec.Gaussian().perGeneRate.toString()
        sigmaFactorField.text = MutationSpec.Gaussian().sigmaFactor.toString()
        enableOperatorFields()
    }

    override fun showSpec(spec: SolverSpec.GeneticAlgorithm) {
        show(replicationsField, spec.replicationsPerEvaluation.toString())
        show(populationField, spec.populationSize.toString())
        selectionBox.select(spec.selection::class)
        crossoverBox.select(spec.crossover::class)
        mutationBox.select(spec.mutation::class)
        when (val s = spec.selection) {
            is SelectionSpec.Tournament -> show(tournamentSizeField, s.tournamentSize.toString())
            is SelectionSpec.Rank -> show(selectionPressureField, s.selectionPressure.toString())
            SelectionSpec.RouletteWheel -> Unit
        }
        when (val c = spec.crossover) {
            is CrossoverSpec.Blend -> show(blendAlphaField, c.alpha.toString())
            is CrossoverSpec.Uniform -> show(swapProbabilityField, c.swapProbability.toString())
            CrossoverSpec.SinglePoint -> Unit
        }
        when (val m = spec.mutation) {
            is MutationSpec.Gaussian -> {
                show(perGeneRateField, m.perGeneRate.toString())
                show(sigmaFactorField, m.sigmaFactor.toString())
            }
            is MutationSpec.UniformReset -> show(perGeneRateField, m.perGeneRate.toString())
        }
        show(crossoverRateField, spec.crossoverRate.toString())
        show(mutationRateField, spec.mutationRate.toString())
        show(eliteCountField, spec.eliteCount.toString())
        enableOperatorFields()
    }

    override fun readSpec(base: SolverSpec.GeneticAlgorithm): SolverSpec.GeneticAlgorithm? {
        val selection = when (selectionBox.value) {
            SelectionSpec.Tournament::class -> SelectionSpec.Tournament(tournamentSizeField.intValue() ?: return null)
            SelectionSpec.Rank::class -> SelectionSpec.Rank(selectionPressureField.doubleValue() ?: return null)
            else -> SelectionSpec.RouletteWheel
        }
        val crossover = when (crossoverBox.value) {
            CrossoverSpec.Blend::class -> CrossoverSpec.Blend(blendAlphaField.doubleValue() ?: return null)
            CrossoverSpec.Uniform::class -> CrossoverSpec.Uniform(swapProbabilityField.doubleValue() ?: return null)
            else -> CrossoverSpec.SinglePoint
        }
        val perGeneRate = perGeneRateField.doubleValue() ?: return null
        val mutation = when (mutationBox.value) {
            MutationSpec.Gaussian::class -> MutationSpec.Gaussian(perGeneRate, sigmaFactorField.doubleValue() ?: return null)
            else -> MutationSpec.UniformReset(perGeneRate)
        }
        return base.copy(
            replicationsPerEvaluation = replicationsField.intValue() ?: return null,
            populationSize = populationField.intValue() ?: return null,
            selection = selection,
            crossover = crossover,
            mutation = mutation,
            crossoverRate = crossoverRateField.doubleValue() ?: return null,
            mutationRate = mutationRateField.doubleValue() ?: return null,
            eliteCount = eliteCountField.intValue() ?: return null
        )
    }

    override fun summary(): String {
        val spec = spec()
        val operators = "${selectionBox.nameOf(spec.selection::class)} selection, " +
            "${crossoverBox.nameOf(spec.crossover::class)} crossover, ${mutationBox.nameOf(spec.mutation::class)} mutation"
        return "population ${spec.populationSize}, " + operators.lowercase().replace("gaussian", "Gaussian")
    }

    private fun choiceChanged() {
        enableOperatorFields()
        fieldsChanged()
    }

    private fun enableOperatorFields() {
        tournamentSizeField.isEnabled = selectionBox.value == SelectionSpec.Tournament::class
        selectionPressureField.isEnabled = selectionBox.value == SelectionSpec.Rank::class
        blendAlphaField.isEnabled = crossoverBox.value == CrossoverSpec.Blend::class
        swapProbabilityField.isEnabled = crossoverBox.value == CrossoverSpec.Uniform::class
        sigmaFactorField.isEnabled = mutationBox.value == MutationSpec.Gaussian::class
    }
}
