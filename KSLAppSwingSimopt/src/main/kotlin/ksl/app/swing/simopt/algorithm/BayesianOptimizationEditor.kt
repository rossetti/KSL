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
import ksl.app.config.optimization.AcquisitionOptimizerSpec
import ksl.app.config.optimization.AcquisitionSpec
import ksl.app.config.optimization.HyperparameterSpec
import ksl.app.config.optimization.IncumbentSpec
import ksl.app.config.optimization.InitialDesignSpec
import ksl.app.config.optimization.KernelSpec
import ksl.app.config.optimization.SolverSpec
import ksl.app.config.optimization.SurrogateSpec
import ksl.app.validation.ValidationFeedbackBus
import ksl.simopt.solvers.SolverAlgorithm
import kotlin.reflect.KClass

/**
 * The Bayesian optimization card: the replications per evaluation, the initial design size, the acquisition and the
 * kernel, with the acquisition's parameter, the initial design, the surrogate's parameters, the hyperparameters, the
 * acquisition optimizer, the incumbent, the refit interval and the archive size under Advanced. A parameter's field is
 * enabled only while its choice is made. A blank constant mean or archive size leaves the choice to KSLCore.
 */
class BayesianOptimizationEditor(errors: ValidationFeedbackBus, scope: CoroutineScope) :
    SolverSpecEditor<SolverSpec.BayesianOptimization>(
        SolverAlgorithm.BAYESIAN_OPTIMIZATION, SolverSpec.BayesianOptimization::class, errors, scope
    ) {

    private val replicationsField = committedField()
    private val initialDesignSizeField = committedField()
    private val acquisitionBox = ChoiceBox<KClass<out AcquisitionSpec>>(
        listOf(
            "Expected improvement" to AcquisitionSpec.ExpectedImprovement::class,
            "Probability of improvement" to AcquisitionSpec.ProbabilityOfImprovement::class,
            "Lower confidence bound" to AcquisitionSpec.LowerConfidenceBound::class
        ),
        onChanged = ::choiceChanged
    )
    private val kernelBox = ChoiceBox(
        listOf("RBF" to KernelSpec.RBF, "Matérn 5/2" to KernelSpec.MATERN52),
        onChanged = ::fieldsChanged
    )
    private val xiField = committedField()
    private val betaField = committedField()
    private val initialDesignBox = ChoiceBox(
        listOf(
            "Latin hypercube" to InitialDesignSpec.LATIN_HYPERCUBE,
            "Random feasible" to InitialDesignSpec.RANDOM_FEASIBLE
        ),
        onChanged = ::fieldsChanged
    )
    private val signalVarianceField = committedField()
    private val constantMeanField = committedField()
    private val jitterField = committedField()
    private val hyperparameterBox = ChoiceBox<KClass<out HyperparameterSpec>>(
        listOf(
            "Fixed" to HyperparameterSpec.Fixed::class,
            "Maximum likelihood" to HyperparameterSpec.MaximumLikelihood::class
        ),
        onChanged = ::choiceChanged
    )
    private val lengthScaleFactorField = committedField()
    private val numStartsField = committedField()
    private val lowFactorField = committedField()
    private val highFactorField = committedField()
    private val candidatesField = committedField()
    private val localRestartsField = committedField()
    private val localFractionField = committedField()
    private val incumbentBox = ChoiceBox(
        listOf(
            "Best posterior mean" to IncumbentSpec.BEST_POSTERIOR_MEAN,
            "Best observed" to IncumbentSpec.BEST_OBSERVED
        ),
        onChanged = ::fieldsChanged
    )
    private val refitEveryField = committedField()
    private val archiveSizeField = committedField()

    init {
        layOut(
            form(
                Triple("Replications/eval:", marked(replicationsField, "replicationsPerEvaluation"), null),
                Triple("Initial design size:", marked(initialDesignSizeField, "initialDesignSize"), null),
                Triple("Acquisition:", acquisitionBox, null),
                Triple("Kernel:", kernelBox, null)
            ),
            stacked(
                titled(
                    "Acquisition",
                    form(
                        Triple("Xi:", marked(xiField, "acquisition.xi"), "(improvement acquisitions)"),
                        Triple("Beta:", marked(betaField, "acquisition.beta"), "(lower confidence bound)")
                    )
                ),
                form(Triple("Initial design:", initialDesignBox, null)),
                titled(
                    "Gaussian process",
                    form(
                        Triple("Signal variance:", marked(signalVarianceField, "surrogate.signalVariance"), null),
                        Triple("Constant mean:", marked(constantMeanField, "surrogate.constantMean"), BLANK_NOTE),
                        Triple("Jitter:", marked(jitterField, "surrogate.jitter"), null)
                    )
                ),
                titled(
                    "Hyperparameters",
                    form(
                        Triple("Length scales:", hyperparameterBox, null),
                        Triple("Length-scale factor:", marked(lengthScaleFactorField, "hyperparameters.lengthScaleFactor"), null),
                        Triple("Starts:", marked(numStartsField, "hyperparameters.numStarts"), null),
                        Triple("Low factor:", marked(lowFactorField, "hyperparameters.lengthScaleLowFactor"), null),
                        Triple("High factor:", marked(highFactorField, "hyperparameters.lengthScaleHighFactor"), null)
                    )
                ),
                titled(
                    "Acquisition optimizer",
                    form(
                        Triple("Candidates:", marked(candidatesField, "acquisitionOptimizer.numCandidates"), null),
                        Triple("Local restarts:", marked(localRestartsField, "acquisitionOptimizer.numLocalRestarts"), null),
                        Triple("Local fraction:", marked(localFractionField, "acquisitionOptimizer.localFraction"), null)
                    )
                ),
                form(
                    Triple("Incumbent:", incumbentBox, null),
                    Triple("Refit every:", marked(refitEveryField, "refitEvery"), "(iterations)"),
                    Triple("Archive size:", marked(archiveSizeField, "maxArchiveSize"), BLANK_NOTE)
                )
            )
        )
        xiField.text = AcquisitionSpec.ExpectedImprovement().xi.toString()
        betaField.text = AcquisitionSpec.LowerConfidenceBound().beta.toString()
        lengthScaleFactorField.text = HyperparameterSpec.Fixed().lengthScaleFactor.toString()
        HyperparameterSpec.MaximumLikelihood().let {
            numStartsField.text = it.numStarts.toString()
            lowFactorField.text = it.lengthScaleLowFactor.toString()
            highFactorField.text = it.lengthScaleHighFactor.toString()
        }
        enableDependentFields()
    }

    override fun showSpec(spec: SolverSpec.BayesianOptimization) {
        show(replicationsField, spec.replicationsPerEvaluation.toString())
        show(initialDesignSizeField, spec.initialDesignSize.toString())
        acquisitionBox.select(spec.acquisition::class)
        when (val a = spec.acquisition) {
            is AcquisitionSpec.ExpectedImprovement -> show(xiField, a.xi.toString())
            is AcquisitionSpec.ProbabilityOfImprovement -> show(xiField, a.xi.toString())
            is AcquisitionSpec.LowerConfidenceBound -> show(betaField, a.beta.toString())
        }
        initialDesignBox.select(spec.initialDesign)
        val surrogate = spec.surrogate as SurrogateSpec.GaussianProcess
        kernelBox.select(surrogate.kernel)
        show(signalVarianceField, surrogate.signalVariance.toString())
        show(constantMeanField, surrogate.constantMean?.toString().orEmpty())
        show(jitterField, surrogate.jitter.toString())
        hyperparameterBox.select(spec.hyperparameters::class)
        when (val h = spec.hyperparameters) {
            is HyperparameterSpec.Fixed -> show(lengthScaleFactorField, h.lengthScaleFactor.toString())
            is HyperparameterSpec.MaximumLikelihood -> {
                show(numStartsField, h.numStarts.toString())
                show(lowFactorField, h.lengthScaleLowFactor.toString())
                show(highFactorField, h.lengthScaleHighFactor.toString())
            }
        }
        show(candidatesField, spec.acquisitionOptimizer.numCandidates.toString())
        show(localRestartsField, spec.acquisitionOptimizer.numLocalRestarts.toString())
        show(localFractionField, spec.acquisitionOptimizer.localFraction.toString())
        incumbentBox.select(spec.incumbent)
        show(refitEveryField, spec.refitEvery.toString())
        show(archiveSizeField, spec.maxArchiveSize?.toString().orEmpty())
        enableDependentFields()
    }

    override fun readSpec(base: SolverSpec.BayesianOptimization): SolverSpec.BayesianOptimization? {
        val acquisition = when (acquisitionBox.value) {
            AcquisitionSpec.ProbabilityOfImprovement::class ->
                AcquisitionSpec.ProbabilityOfImprovement(xiField.doubleValue() ?: return null)
            AcquisitionSpec.LowerConfidenceBound::class ->
                AcquisitionSpec.LowerConfidenceBound(betaField.doubleValue() ?: return null)
            else -> AcquisitionSpec.ExpectedImprovement(xiField.doubleValue() ?: return null)
        }
        val hyperparameters = when (hyperparameterBox.value) {
            HyperparameterSpec.MaximumLikelihood::class -> HyperparameterSpec.MaximumLikelihood(
                numStartsField.intValue() ?: return null,
                lowFactorField.doubleValue() ?: return null,
                highFactorField.doubleValue() ?: return null
            )
            else -> HyperparameterSpec.Fixed(lengthScaleFactorField.doubleValue() ?: return null)
        }
        val constantMean = if (constantMeanField.text.isBlank()) null else constantMeanField.doubleValue() ?: return null
        val archiveSize = if (archiveSizeField.text.isBlank()) null else archiveSizeField.intValue() ?: return null
        return base.copy(
            replicationsPerEvaluation = replicationsField.intValue() ?: return null,
            initialDesignSize = initialDesignSizeField.intValue() ?: return null,
            initialDesign = initialDesignBox.value,
            surrogate = SurrogateSpec.GaussianProcess(
                kernel = kernelBox.value,
                signalVariance = signalVarianceField.doubleValue() ?: return null,
                constantMean = constantMean,
                jitter = jitterField.doubleValue() ?: return null
            ),
            hyperparameters = hyperparameters,
            acquisition = acquisition,
            acquisitionOptimizer = AcquisitionOptimizerSpec(
                numCandidates = candidatesField.intValue() ?: return null,
                numLocalRestarts = localRestartsField.intValue() ?: return null,
                localFraction = localFractionField.doubleValue() ?: return null
            ),
            incumbent = incumbentBox.value,
            refitEvery = refitEveryField.intValue() ?: return null,
            maxArchiveSize = archiveSize
        )
    }

    override fun summary(): String {
        val spec = spec()
        val kernel = (spec.surrogate as SurrogateSpec.GaussianProcess).kernel
        return "initial design ${spec.initialDesignSize}, ${acquisitionBox.nameOf(spec.acquisition::class).lowercase()}, " +
            "${kernelBox.nameOf(kernel)} kernel"
    }

    private fun choiceChanged() {
        enableDependentFields()
        fieldsChanged()
    }

    private fun enableDependentFields() {
        val confidenceBound = acquisitionBox.value == AcquisitionSpec.LowerConfidenceBound::class
        xiField.isEnabled = !confidenceBound
        betaField.isEnabled = confidenceBound
        val fixed = hyperparameterBox.value == HyperparameterSpec.Fixed::class
        lengthScaleFactorField.isEnabled = fixed
        numStartsField.isEnabled = !fixed
        lowFactorField.isEnabled = !fixed
        highFactorField.isEnabled = !fixed
    }

    private companion object {
        const val BLANK_NOTE = "(blank = KSL default)"
    }
}
