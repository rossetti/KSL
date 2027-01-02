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

import ksl.app.config.ModelReference
import ksl.app.config.ModelRunTemplate
import ksl.app.validation.OptimizationConfigurationValidator
import ksl.examples.book.appendixD.GIGcQueue
import ksl.simopt.solvers.Solver
import ksl.simopt.solvers.algorithms.RandomRestartSolver
import ksl.simopt.solvers.algorithms.bo.BayesianOptimizationSolver
import ksl.simopt.solvers.algorithms.bo.SurrogateModelIfc
import ksl.simopt.solvers.algorithms.genetic.GeneticAlgorithmSolver
import ksl.simopt.solvers.algorithms.isc.ISCSolver
import ksl.simopt.solvers.algorithms.pso.ParticleSwarmSolver
import ksl.simulation.ExperimentRunParametersIfc
import ksl.simulation.MapModelProvider
import ksl.simulation.Model
import ksl.simulation.ModelBuilderIfc
import ksl.simulation.ModelProviderIfc
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The genetic algorithm, particle swarm, Bayesian optimization and ISC specifications, and the restart options:
 * their codecs, defaults, checks and builds, and a short run of each.
 */
class PopulationSolverSpecsTest {

    private fun mm1Model(): Model {
        val model = Model(MODEL_ID, autoCSVReports = false)
        GIGcQueue(model, numServers = 1, name = "MM1Queue")
        model.numberOfReplications = 3
        model.lengthOfReplication = 50.0
        return model
    }

    private val provider: ModelProviderIfc = MapModelProvider(
        MODEL_ID,
        object : ModelBuilderIfc {
            override fun build(
                modelConfiguration: Map<String, String>?,
                experimentRunParameters: ExperimentRunParametersIfc?
            ): Model = mm1Model()
        }
    )

    /** A one-input problem; ISC needs integer-ordered inputs, so every problem here has them. */
    private fun config(solver: SolverSpec): OptimizationRunConfiguration {
        val model = mm1Model()
        return OptimizationRunConfiguration(
            model = ModelRunTemplate(modelReference = ModelReference.ByProviderId(MODEL_ID), runParameters = model.extractRunParameters()),
            problem = OptimizationProblemSpec(
                modelIdentifier = MODEL_ID,
                objectiveResponseName = model.responseNames.first(),
                inputs = listOf(
                    OptimizationInputSpec(model.inputKeys().first(), lowerBound = 1.0, upperBound = 9.0, granularity = 1.0)
                )
            ),
            solver = solver
        )
    }

    private val changed: List<SolverSpec> = listOf(
        SolverSpec.GeneticAlgorithm(
            maxIterations = 7, replicationsPerEvaluation = 4, populationSize = 6,
            selection = SelectionSpec.Rank(1.8), crossover = CrossoverSpec.Uniform(0.3),
            mutation = MutationSpec.UniformReset(0.2), crossoverRate = 0.7, mutationRate = 0.25, eliteCount = 2
        ),
        SolverSpec.ParticleSwarm(
            maxIterations = 7, replicationsPerEvaluation = 4, swarmSize = 5, inertia = InertiaSpec.Constant(0.6),
            cognitiveCoefficient = 1.2, socialCoefficient = 1.7, boundary = BoundarySpec.REFLECT,
            velocityInitializer = VelocityInitializerSpec.UNIFORM_RANDOM, vMaxFraction = 0.4,
            diameterStopping = false, diameterThreshold = 0.01, commonRandomNumbersWithinIteration = true
        ),
        SolverSpec.BayesianOptimization(
            maxIterations = 7, replicationsPerEvaluation = 4, initialDesignSize = 3,
            initialDesign = InitialDesignSpec.RANDOM_FEASIBLE,
            surrogate = SurrogateSpec.GaussianProcess(KernelSpec.MATERN52, 2.0, 5.0, 1e-6),
            hyperparameters = HyperparameterSpec.MaximumLikelihood(3, 0.1, 3.0),
            acquisition = AcquisitionSpec.LowerConfidenceBound(1.5),
            acquisitionOptimizer = AcquisitionOptimizerSpec(64, 2, 0.2),
            incumbent = IncumbentSpec.BEST_OBSERVED, refitEvery = 2, maxArchiveSize = 40
        ),
        SolverSpec.Isc(
            maxIterations = 7, replicationsPerEvaluation = 4, deltaC = 0.5, deltaL = 0.25, skipGlobalPhase = true,
            globalBudget = 20, maxLocalPhaseReplications = 900, maxCleanUpReplicationsPerSystem = 800
        )
    )

    @Test
    @DisplayName("Each new specification survives the JSON and TOML codecs with every field changed")
    fun newSpecificationsRoundTrip() {
        for (spec in changed) {
            val restarted = config(
                spec.withCommonSettings(
                    7, 3, "named", mapOf("x" to 2.0),
                    RandomRestartSpec(2, 2, 5000, ConfirmationSpec(2, 10, 0.95, 3, 4))
                )
            )
            assertEquals(restarted, OptimizationRunConfigurationJson.decode(OptimizationRunConfigurationJson.encode(restarted)))
            assertEquals(restarted, OptimizationRunConfigurationToml.decode(OptimizationRunConfigurationToml.encode(restarted)))
        }
    }

    @Test
    @DisplayName("A new specification that names only its iteration limit takes the documented defaults")
    fun newSpecificationsTakeTheirDefaults() {
        val ga = decodeSolver("geneticAlgorithm") as SolverSpec.GeneticAlgorithm
        assertEquals(
            SolverSpec.GeneticAlgorithm(maxIterations = 5, replicationsPerEvaluation = 30, populationSize = 30,
                selection = SelectionSpec.Tournament(3), crossover = CrossoverSpec.Blend(0.5),
                mutation = MutationSpec.Gaussian(0.1, 0.1), crossoverRate = 0.9, mutationRate = 0.1, eliteCount = 1),
            ga
        )
        val pso = decodeSolver("particleSwarm") as SolverSpec.ParticleSwarm
        assertEquals(InertiaSpec.LinearDecreasing(0.9, 0.4), pso.inertia)
        assertEquals(30, pso.swarmSize)
        assertEquals(1.49445, pso.cognitiveCoefficient)
        assertEquals(BoundarySpec.CLAMP, pso.boundary)
        assertEquals(VelocityInitializerSpec.ZERO, pso.velocityInitializer)
        assertEquals(0.2, pso.vMaxFraction)
        assertTrue(pso.diameterStopping)
        assertFalse(pso.commonRandomNumbersWithinIteration)
        val bo = decodeSolver("bayesianOptimization") as SolverSpec.BayesianOptimization
        assertEquals(10, bo.initialDesignSize)
        assertEquals(SurrogateSpec.GaussianProcess(KernelSpec.RBF, 1.0, null, 1e-8), bo.surrogate)
        assertEquals(HyperparameterSpec.Fixed(1.0), bo.hyperparameters)
        assertEquals(AcquisitionSpec.ExpectedImprovement(0.0), bo.acquisition)
        assertEquals(AcquisitionOptimizerSpec(512, 5, 0.1), bo.acquisitionOptimizer)
        assertEquals(IncumbentSpec.BEST_POSTERIOR_MEAN, bo.incumbent)
        val isc = decodeSolver("isc") as SolverSpec.Isc
        assertEquals(SolverSpec.Isc(maxIterations = 5, replicationsPerEvaluation = 30, maxLocalPhaseReplications = 50_000,
            maxCleanUpReplicationsPerSystem = 20_000), isc)
    }

    private fun decodeSolver(type: String): SolverSpec {
        val base = OptimizationRunConfigurationToml.encode(config(SolverSpec.StochasticHillClimbing(maxIterations = 5, replicationsPerEvaluation = 1)))
        val solverSection = Regex("""(?ms)^\[solver]\n.*?(?=^\[(?!solver)|\z)""")
        val text = solverSection.replace(base, "[solver]\ntype = \"$type\"\nmaxIterations = 5\n\n")
        return assertNotNull(OptimizationRunConfigurationToml.decode(text).solver)
    }

    @Test
    @DisplayName("Each out-of-range value of a new specification is reported at its path")
    fun outOfRangeValuesAreReportedAtTheirPaths() {
        assertEquals(
            setOf("solver.populationSize", "solver.selection.selectionPressure", "solver.crossover.swapProbability",
                "solver.mutation.sigmaFactor", "solver.crossoverRate", "solver.mutationRate", "solver.eliteCount"),
            paths(SolverSpec.GeneticAlgorithm(maxIterations = 5, populationSize = 3, selection = SelectionSpec.Rank(2.5),
                crossover = CrossoverSpec.Uniform(1.5), mutation = MutationSpec.Gaussian(0.1, 0.0), crossoverRate = -0.1,
                mutationRate = 1.1, eliteCount = -1))
        )
        assertEquals(
            setOf("solver.swarmSize", "solver.inertia.finalInertia", "solver.vMaxFraction", "solver.diameterThreshold"),
            paths(SolverSpec.ParticleSwarm(maxIterations = 5, swarmSize = 1, inertia = InertiaSpec.LinearDecreasing(0.4, 0.9),
                vMaxFraction = 1.5, diameterThreshold = 0.0))
        )
        assertEquals(
            setOf("solver.initialDesignSize", "solver.surrogate.jitter", "solver.hyperparameters.lengthScaleHighFactor",
                "solver.acquisition.beta", "solver.acquisitionOptimizer.numCandidates", "solver.refitEvery",
                "solver.maxArchiveSize"),
            paths(SolverSpec.BayesianOptimization(maxIterations = 5, initialDesignSize = 1,
                surrogate = SurrogateSpec.GaussianProcess(jitter = 0.0),
                hyperparameters = HyperparameterSpec.MaximumLikelihood(lengthScaleLowFactor = 1.0, lengthScaleHighFactor = 0.5),
                acquisition = AcquisitionSpec.LowerConfidenceBound(-1.0), acquisitionOptimizer = AcquisitionOptimizerSpec(0),
                refitEvery = 0, maxArchiveSize = 1))
        )
        assertEquals(
            setOf("solver.deltaC", "solver.globalBudget", "solver.maxLocalPhaseReplications"),
            paths(SolverSpec.Isc(maxIterations = 5, deltaC = -1.0, globalBudget = 0, maxLocalPhaseReplications = 0))
        )
    }

    @Test
    @DisplayName("Each out-of-range restart option is reported at its path")
    fun outOfRangeRestartOptionsAreReported() {
        val spec = SolverSpec.StochasticHillClimbing(
            maxIterations = 5, replicationsPerEvaluation = 1,
            randomRestart = RandomRestartSpec(2, 2, 0, ConfirmationSpec(3, 0, 1.0, 2, null))
        )
        val paths = OptimizationConfigurationValidator.validate(config(spec)).errors.map { it.path }.toSet()
        assertEquals(
            setOf("solver.randomRestart.substreamBlockSize", "solver.randomRestart.confirmation.replicationsPerCandidate",
                "solver.randomRestart.confirmation.recommendationCILevel", "solver.randomRestart.confirmation.screenK"),
            paths
        )
    }

    private fun paths(spec: SolverSpec) =
        OptimizationConfigurationValidator.validate(config(spec)).errors.map { it.path }.toSet()

    @Test
    @DisplayName("Screening given by one of its two settings is incomplete, reported at screenK either way")
    fun incompleteScreeningIsReportedAtScreenK() {
        fun errorsFor(confirmation: ConfirmationSpec) = OptimizationConfigurationValidator.validate(
            config(SolverSpec.StochasticHillClimbing(maxIterations = 5, replicationsPerEvaluation = 1,
                randomRestart = RandomRestartSpec(2, 2, confirmation = confirmation)))
        ).errors.filter { it.code == "CONFIRMATION_SCREENING_INCOMPLETE" }.map { it.path }
        val path = listOf("solver.randomRestart.confirmation.screenK")
        assertEquals(path, errorsFor(ConfirmationSpec(screenK = 4)))
        assertEquals(path, errorsFor(ConfirmationSpec(screeningReplications = 10)))
        assertEquals(emptyList(), errorsFor(ConfirmationSpec(screenK = 4, screeningReplications = 10)))
    }

    @Test
    @DisplayName("A negative particle swarm coefficient is out of range, as KSLCore refuses it")
    fun negativeSwarmCoefficientsAreOutOfRange() {
        assertEquals(
            setOf("solver.cognitiveCoefficient", "solver.socialCoefficient"),
            paths(SolverSpec.ParticleSwarm(maxIterations = 5, cognitiveCoefficient = -0.1, socialCoefficient = -0.5))
        )
        assertEquals(emptySet(), paths(SolverSpec.ParticleSwarm(maxIterations = 5, cognitiveCoefficient = 0.0)))
    }

    @Test
    @DisplayName("Restart options given for restarts that run one at a time are an error, since KSLCore ignores them")
    fun restartOptionsForSequentialRestartsAreErrors() {
        fun warningsFor(restart: RandomRestartSpec) = OptimizationConfigurationValidator.validate(
            config(SolverSpec.StochasticHillClimbing(maxIterations = 5, replicationsPerEvaluation = 1, randomRestart = restart))
        ).errors.filter { it.code == "CONCURRENT_OPTIONS_REQUIRE_CONCURRENT_RESTARTS" }.map { it.path }
        assertEquals(
            listOf("solver.randomRestart.substreamBlockSize", "solver.randomRestart.confirmation"),
            warningsFor(RandomRestartSpec(2, 1, 5000, ConfirmationSpec()))
        )
        assertEquals(emptyList(), warningsFor(RandomRestartSpec(2, 2, 5000, ConfirmationSpec())))
        assertEquals(emptyList(), warningsFor(RandomRestartSpec(2, 1)))
    }

    @Test
    @DisplayName("A build reaches every value of a new specification")
    fun aBuildReachesEveryValue() {
        val factory = OptimizationSolverFactory(provider)
        val ga = assertIs<GeneticAlgorithmSolver>(factory.build(config(changed[0])))
        assertEquals(0.7, ga.crossoverRate)
        assertEquals(0.25, ga.mutationRate)
        assertEquals(2, ga.eliteCount)
        val pso = assertIs<ParticleSwarmSolver>(factory.build(config(changed[1])))
        assertEquals(0.4, pso.vMaxFraction)
        assertFalse(pso.diameterBasedStoppingEnabled)
        assertEquals(0.01, pso.diameterThreshold)
        assertTrue(pso.useCRNWithinIteration)
        val bo = assertIs<BayesianOptimizationSolver>(factory.build(config(changed[2])))
        assertEquals(2, bo.refitEvery)
        assertEquals(40, bo.maxArchiveSize)
        assertIs<ISCSolver>(factory.build(config(changed[3])))
        for (spec in changed) assertEquals(7, factory.build(config(spec)).maximumNumberIterations)
    }

    @Test
    @DisplayName("The restart options reach KSLCore's concurrent-run options for every algorithm")
    fun restartOptionsReachKslCore() {
        val factory = OptimizationSolverFactory(provider)
        val restart = RandomRestartSpec(2, 2, 5000, ConfirmationSpec(2, 10, 0.95, 3, 4))
        for (entry in SolverRegistry.entries) {
            val spec = entry.defaultSpec(3, 1).withCommonSettings(3, 0, null, null, restart)
            val solver = assertIs<RandomRestartSolver>(factory.build(config(spec)), entry.label)
            assertEquals(5000, solver.concurrentOptions.substreamBlockSize, entry.label)
            val confirmation = assertNotNull(solver.concurrentOptions.confirmation, entry.label)
            assertEquals(listOf(2, 10, 3, 4), listOf(confirmation.topK, confirmation.replicationsPerCandidate,
                confirmation.screenK, confirmation.screeningReplications), entry.label)
            assertEquals(0.95, confirmation.recommendationCILevel, entry.label)
        }
    }

    @Test
    @DisplayName("Restart options left at their defaults are not written, so a saved document's key is unchanged")
    fun defaultRestartOptionsAreNotWritten() {
        val plain = config(SolverSpec.StochasticHillClimbing(maxIterations = 5, replicationsPerEvaluation = 1,
            randomRestart = RandomRestartSpec(maxNumRestarts = 2)))
        val json = OptimizationRunConfigurationJson.encode(plain)
        assertFalse(json.contains("substreamBlockSize"), json)
        assertFalse(json.contains("confirmation"), json)
        assertTrue(json.contains("\"concurrentRestarts\""), json)
    }

    @Test
    @DisplayName("A short run of each new algorithm completes with a best solution")
    fun eachNewAlgorithmRuns() {
        val factory = OptimizationSolverFactory(provider)
        val short = listOf(
            SolverSpec.GeneticAlgorithm(maxIterations = 2, replicationsPerEvaluation = 1, populationSize = 4),
            SolverSpec.ParticleSwarm(maxIterations = 2, replicationsPerEvaluation = 1, swarmSize = 3),
            SolverSpec.BayesianOptimization(maxIterations = 2, replicationsPerEvaluation = 1, initialDesignSize = 3,
                acquisitionOptimizer = AcquisitionOptimizerSpec(32, 1)),
            SolverSpec.Isc(maxIterations = 2, replicationsPerEvaluation = 1, maxLocalPhaseReplications = 50,
                maxCleanUpReplicationsPerSystem = 20)
        )
        for (spec in short) {
            val solver: Solver = factory.build(config(spec))
            solver.runAllIterations()
            assertTrue(solver.bestSolution.inputMap.isNotEmpty(), spec.algorithm.displayName)
        }
    }

    @Test
    @DisplayName("Concurrent Bayesian restarts each fit their own surrogate")
    fun concurrentBayesianRestartsShareNoSurrogate() {
        val spec = SolverSpec.BayesianOptimization(
            maxIterations = 2, replicationsPerEvaluation = 1, initialDesignSize = 3,
            acquisitionOptimizer = AcquisitionOptimizerSpec(32, 1),
            randomRestart = RandomRestartSpec(maxNumRestarts = 3, concurrentRestarts = 3)
        )
        val solver = assertIs<RandomRestartSolver>(OptimizationSolverFactory(provider).build(config(spec)))
        val surrogates: MutableSet<SurrogateModelIfc> = Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))
        val earlier = solver.innerSolverDecorator
        solver.innerSolverDecorator = { inner, index ->
            earlier?.invoke(inner, index)
            surrogates.add((inner as BayesianOptimizationSolver).surrogate)
        }
        solver.runAllIterations()
        assertEquals(3, surrogates.size)
    }

    private companion object {
        const val MODEL_ID = "PopulationSolverSpecsTest"
    }
}
