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


package ksl.app.config.optimization

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.solvers.algorithms.bo.AcquisitionFunctionIfc
import ksl.simopt.solvers.algorithms.bo.BestObservedIncumbent
import ksl.simopt.solvers.algorithms.bo.BestPosteriorMeanIncumbent
import ksl.simopt.solvers.algorithms.bo.ExpectedImprovement
import ksl.simopt.solvers.algorithms.bo.FixedHyperparameters
import ksl.simopt.solvers.algorithms.bo.GaussianProcessModel
import ksl.simopt.solvers.algorithms.bo.HyperparameterFitterIfc
import ksl.simopt.solvers.algorithms.bo.IncumbentRuleIfc
import ksl.simopt.solvers.algorithms.bo.InitialDesignIfc
import ksl.simopt.solvers.algorithms.bo.LatinHyperCubeDesign
import ksl.simopt.solvers.algorithms.bo.LowerConfidenceBound
import ksl.simopt.solvers.algorithms.bo.Matern52Kernel
import ksl.simopt.solvers.algorithms.bo.MleHyperparameterFitter
import ksl.simopt.solvers.algorithms.bo.ProbabilityOfImprovement
import ksl.simopt.solvers.algorithms.bo.RBFKernel
import ksl.simopt.solvers.algorithms.bo.RandomFeasibleDesign
import ksl.simopt.solvers.algorithms.bo.SampledAcquisitionOptimizer
import ksl.simopt.solvers.algorithms.bo.SurrogateModelIfc
import ksl.simopt.solvers.algorithms.genetic.BlendCrossover
import ksl.simopt.solvers.algorithms.genetic.CrossoverOperatorIfc
import ksl.simopt.solvers.algorithms.genetic.GaussianMutation
import ksl.simopt.solvers.algorithms.genetic.MutationOperatorIfc
import ksl.simopt.solvers.algorithms.genetic.RankSelection
import ksl.simopt.solvers.algorithms.genetic.RouletteWheelSelection
import ksl.simopt.solvers.algorithms.genetic.SelectionOperatorIfc
import ksl.simopt.solvers.algorithms.genetic.SinglePointCrossover
import ksl.simopt.solvers.algorithms.genetic.TournamentSelection
import ksl.simopt.solvers.algorithms.genetic.UniformCrossover
import ksl.simopt.solvers.algorithms.genetic.UniformResetMutation
import ksl.simopt.solvers.algorithms.pso.BoundaryHandlerIfc
import ksl.simopt.solvers.algorithms.pso.ClampToBounds
import ksl.simopt.solvers.algorithms.pso.ConstantInertia
import ksl.simopt.solvers.algorithms.pso.InertiaWeightScheduleIfc
import ksl.simopt.solvers.algorithms.pso.LinearDecreasingInertia
import ksl.simopt.solvers.algorithms.pso.ReflectAtBounds
import ksl.simopt.solvers.algorithms.pso.UniformRandomVelocity
import ksl.simopt.solvers.algorithms.pso.VelocityInitializerIfc
import ksl.simopt.solvers.algorithms.pso.ZeroVelocity
import net.peanuuutz.tomlkt.TomlComment

// The strategies of the genetic algorithm, particle swarm and Bayesian optimization, each named by its
// parameters. Concurrent restarts share the strategies a build makes, which hold only fixed settings and draw
// their random numbers from the solver that uses them; the Bayesian surrogate, which holds run state, is made
// once per restart.

// ── Genetic algorithm ────────────────────────────────────────────────────────

/** How the genetic algorithm picks parents; the `type` is `tournament`, `rank` or `rouletteWheel`. */
@Serializable
sealed class SelectionSpec {

    /** Tournament selection: the best of [tournamentSize] members drawn at random. */
    @Serializable
    @SerialName("tournament")
    data class Tournament(
        @TomlComment("Integer. Members drawn per tournament.  Must be >= 1.  Default: 3.")
        val tournamentSize: Int = 3
    ) : SelectionSpec()

    /** Linear rank selection with the given [selectionPressure]. */
    @Serializable
    @SerialName("rank")
    data class Rank(
        @TomlComment("Number. Selection pressure, from 1 (none) to 2.  Default: 1.5.")
        val selectionPressure: Double = 1.5
    ) : SelectionSpec()

    /** Fitness-proportional selection. */
    @Serializable
    @SerialName("rouletteWheel")
    data object RouletteWheel : SelectionSpec()
}

/** How the genetic algorithm combines two parents; the `type` is `blend`, `uniform` or `singlePoint`. */
@Serializable
sealed class CrossoverSpec {

    /** Blend crossover, spreading children [alpha] beyond the parents' interval. */
    @Serializable
    @SerialName("blend")
    data class Blend(
        @TomlComment("Number. How far children may fall outside the parents' interval.  Must be > 0.  Default: 0.5.")
        val alpha: Double = 0.5
    ) : CrossoverSpec()

    /** Uniform crossover, swapping each gene with probability [swapProbability]. */
    @Serializable
    @SerialName("uniform")
    data class Uniform(
        @TomlComment("Number. Probability a gene is swapped, from 0 to 1.  Default: 0.5.")
        val swapProbability: Double = 0.5
    ) : CrossoverSpec()

    /** Single-point crossover. */
    @Serializable
    @SerialName("singlePoint")
    data object SinglePoint : CrossoverSpec()
}

/** How the genetic algorithm mutates a child; the `type` is `gaussian` or `uniformReset`. */
@Serializable
sealed class MutationSpec {

    /** Each gene mutated with probability [perGeneRate], by a normal step of [sigmaFactor] times its range. */
    @Serializable
    @SerialName("gaussian")
    data class Gaussian(
        @TomlComment("Number. Probability each gene mutates, from 0 to 1.  Default: 0.1.")
        val perGeneRate: Double = 0.1,
        @TomlComment("Number. Step standard deviation as a fraction of the input's range.  Must be > 0.  Default: 0.1.")
        val sigmaFactor: Double = 0.1
    ) : MutationSpec()

    /** Each gene reset to a uniform draw over its range with probability [perGeneRate]. */
    @Serializable
    @SerialName("uniformReset")
    data class UniformReset(
        @TomlComment("Number. Probability each gene is reset, from 0 to 1.  Default: 0.1.")
        val perGeneRate: Double = 0.1
    ) : MutationSpec()
}

internal fun SelectionSpec.toEngine(): SelectionOperatorIfc = when (this) {
    is SelectionSpec.Tournament -> TournamentSelection(tournamentSize)
    is SelectionSpec.Rank -> RankSelection(selectionPressure)
    SelectionSpec.RouletteWheel -> RouletteWheelSelection()
}

internal fun CrossoverSpec.toEngine(): CrossoverOperatorIfc = when (this) {
    is CrossoverSpec.Blend -> BlendCrossover(alpha)
    is CrossoverSpec.Uniform -> UniformCrossover(swapProbability)
    CrossoverSpec.SinglePoint -> SinglePointCrossover()
}

internal fun MutationSpec.toEngine(problem: ProblemDefinition): MutationOperatorIfc = when (this) {
    is MutationSpec.Gaussian -> GaussianMutation(problem, perGeneRate, sigmaFactor)
    is MutationSpec.UniformReset -> UniformResetMutation(problem, perGeneRate)
}

// ── Particle swarm ───────────────────────────────────────────────────────────

/** How the particle swarm's inertia changes; the `type` is `linearDecreasing` or `constant`. */
@Serializable
sealed class InertiaSpec {

    /** Inertia falling linearly from [initialInertia] to [finalInertia] over the solver's iterations. */
    @Serializable
    @SerialName("linearDecreasing")
    data class LinearDecreasing(
        @TomlComment("Number. Inertia at the first iteration.  Must be > 0.  Default: 0.9.")
        val initialInertia: Double = 0.9,
        @TomlComment("Number. Inertia at the last iteration.  Must be > 0 and not above initialInertia.  Default: 0.4.")
        val finalInertia: Double = 0.4
    ) : InertiaSpec()

    /** The same [inertia] at every iteration. */
    @Serializable
    @SerialName("constant")
    data class Constant(
        @TomlComment("Number. The inertia.  Must be > 0.  Default: 0.9.")
        val inertia: Double = 0.9
    ) : InertiaSpec()
}

/** What the particle swarm does with a particle that leaves the input bounds. */
@Serializable
enum class BoundarySpec {
    /** Moves it to the nearest bound. */
    @SerialName("clamp") CLAMP,

    /** Reflects it back inside. */
    @SerialName("reflect") REFLECT
}

/** How the particle swarm sets each particle's first velocity. */
@Serializable
enum class VelocityInitializerSpec {
    /** Every particle starts at rest. */
    @SerialName("zero") ZERO,

    /** Each velocity is drawn uniformly within the velocity limit. */
    @SerialName("uniformRandom") UNIFORM_RANDOM
}

internal fun InertiaSpec.toEngine(horizon: Int): InertiaWeightScheduleIfc = when (this) {
    is InertiaSpec.LinearDecreasing -> LinearDecreasingInertia(initialInertia, finalInertia, horizon)
    is InertiaSpec.Constant -> ConstantInertia(inertia)
}

internal fun BoundarySpec.toEngine(): BoundaryHandlerIfc = when (this) {
    BoundarySpec.CLAMP -> ClampToBounds()
    BoundarySpec.REFLECT -> ReflectAtBounds()
}

internal fun VelocityInitializerSpec.toEngine(): VelocityInitializerIfc = when (this) {
    VelocityInitializerSpec.ZERO -> ZeroVelocity()
    VelocityInitializerSpec.UNIFORM_RANDOM -> UniformRandomVelocity()
}

// ── Bayesian optimization ────────────────────────────────────────────────────

/** How Bayesian optimization picks its first points. */
@Serializable
enum class InitialDesignSpec {
    /** A Latin hypercube over the input ranges. */
    @SerialName("latinHypercube") LATIN_HYPERCUBE,

    /** Points drawn at random from the feasible inputs. */
    @SerialName("randomFeasible") RANDOM_FEASIBLE
}

/** The covariance kernel of a Gaussian process, with length scales from the input ranges. */
@Serializable
enum class KernelSpec {
    /** The squared-exponential kernel. */
    @SerialName("rbf") RBF,

    /** The Matérn 5/2 kernel. */
    @SerialName("matern52") MATERN52
}

/** The surrogate model of Bayesian optimization; the `type` is `gaussianProcess`. */
@Serializable
sealed class SurrogateSpec {

    /** A Gaussian process regression model. */
    @Serializable
    @SerialName("gaussianProcess")
    data class GaussianProcess(
        @TomlComment("String. The kernel: \"rbf\" or \"matern52\".  Default: \"rbf\".")
        val kernel: KernelSpec = KernelSpec.RBF,
        @TomlComment("Number. The kernel's signal variance.  Must be > 0.  Default: 1.0.")
        val signalVariance: Double = 1.0,
        @TomlComment("Number or omitted. A fixed prior mean; omit to use the mean of the observations.")
        val constantMean: Double? = null,
        @TomlComment("Number. Added to the covariance diagonal for numerical stability.  Must be > 0.  Default: 1e-8.")
        val jitter: Double = 1e-8
    ) : SurrogateSpec()
}

/** How the surrogate's length scales are set; the `type` is `fixed` or `maximumLikelihood`. */
@Serializable
sealed class HyperparameterSpec {

    /** Length scales fixed at [lengthScaleFactor] times each input's range. */
    @Serializable
    @SerialName("fixed")
    data class Fixed(
        @TomlComment("Number. Length scale as a multiple of the input's range.  Must be > 0.  Default: 1.0.")
        val lengthScaleFactor: Double = 1.0
    ) : HyperparameterSpec()

    /** Length scales fitted by maximum likelihood from [numStarts] starts, between the two factors of the range. */
    @Serializable
    @SerialName("maximumLikelihood")
    data class MaximumLikelihood(
        @TomlComment("Integer. Starting points of the likelihood search.  Must be >= 1.  Default: 10.")
        val numStarts: Int = 10,
        @TomlComment("Number. Smallest length scale as a multiple of the input's range.  Must be > 0.  Default: 0.05.")
        val lengthScaleLowFactor: Double = 0.05,
        @TomlComment("Number. Largest length scale as a multiple of the range.  Must be above the low factor.  Default: 2.0.")
        val lengthScaleHighFactor: Double = 2.0
    ) : HyperparameterSpec()
}

/**
 * How Bayesian optimization scores a candidate; the `type` is `expectedImprovement`, `probabilityOfImprovement` or
 * `lowerConfidenceBound`.
 */
@Serializable
sealed class AcquisitionSpec {

    /** Expected improvement over the incumbent, less [xi]. */
    @Serializable
    @SerialName("expectedImprovement")
    data class ExpectedImprovement(
        @TomlComment("Number. Exploration margin subtracted from the improvement.  Default: 0.0.")
        val xi: Double = 0.0
    ) : AcquisitionSpec()

    /** Probability of improving on the incumbent by more than [xi]. */
    @Serializable
    @SerialName("probabilityOfImprovement")
    data class ProbabilityOfImprovement(
        @TomlComment("Number. Exploration margin.  Default: 0.0.")
        val xi: Double = 0.0
    ) : AcquisitionSpec()

    /** The posterior mean less [beta] standard deviations. */
    @Serializable
    @SerialName("lowerConfidenceBound")
    data class LowerConfidenceBound(
        @TomlComment("Number. Standard deviations subtracted from the mean.  Must be >= 0.  Default: 2.0.")
        val beta: Double = 2.0
    ) : AcquisitionSpec()
}

/** How Bayesian optimization searches the acquisition function for its next point. */
@Serializable
data class AcquisitionOptimizerSpec(
    @TomlComment("Integer. Random candidates scored per search.  Must be >= 1.  Default: 512.")
    val numCandidates: Int = 512,
    @TomlComment("Integer. Local refinements from the best candidates.  Must be >= 0.  Default: 5.")
    val numLocalRestarts: Int = 5,
    @TomlComment("Number. Local search radius as a fraction of each range.  Must be > 0.  Default: 0.1.")
    val localFraction: Double = 0.1
)

/** Which point Bayesian optimization treats as the best so far. */
@Serializable
enum class IncumbentSpec {
    /** The evaluated point with the best posterior mean. */
    @SerialName("bestPosteriorMean") BEST_POSTERIOR_MEAN,

    /** The evaluated point with the best observed value. */
    @SerialName("bestObserved") BEST_OBSERVED
}

internal fun InitialDesignSpec.toEngine(): InitialDesignIfc = when (this) {
    InitialDesignSpec.LATIN_HYPERCUBE -> LatinHyperCubeDesign()
    InitialDesignSpec.RANDOM_FEASIBLE -> RandomFeasibleDesign()
}

/** A new surrogate for [problem]; each call makes its own, so no two solvers share one. */
internal fun SurrogateSpec.toEngine(problem: ProblemDefinition): SurrogateModelIfc = when (this) {
    is SurrogateSpec.GaussianProcess -> GaussianProcessModel(
        problemDefinition = problem,
        kernel = when (kernel) {
            KernelSpec.RBF -> RBFKernel(problem, signalVariance)
            KernelSpec.MATERN52 -> Matern52Kernel(problem, signalVariance)
        },
        constantMean = constantMean,
        jitter = jitter
    )
}

internal fun HyperparameterSpec.toEngine(): HyperparameterFitterIfc = when (this) {
    is HyperparameterSpec.Fixed -> FixedHyperparameters(lengthScaleFactor)
    is HyperparameterSpec.MaximumLikelihood ->
        MleHyperparameterFitter(numStarts, lengthScaleLowFactor, lengthScaleHighFactor)
}

internal fun AcquisitionSpec.toEngine(): AcquisitionFunctionIfc = when (this) {
    is AcquisitionSpec.ExpectedImprovement -> ExpectedImprovement(xi)
    is AcquisitionSpec.ProbabilityOfImprovement -> ProbabilityOfImprovement(xi)
    is AcquisitionSpec.LowerConfidenceBound -> LowerConfidenceBound(beta)
}

internal fun AcquisitionOptimizerSpec.toEngine(): SampledAcquisitionOptimizer =
    SampledAcquisitionOptimizer(numCandidates, numLocalRestarts, localFraction)

internal fun IncumbentSpec.toEngine(): IncumbentRuleIfc = when (this) {
    IncumbentSpec.BEST_POSTERIOR_MEAN -> BestPosteriorMeanIncumbent()
    IncumbentSpec.BEST_OBSERVED -> BestObservedIncumbent()
}
