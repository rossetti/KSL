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

import ksl.app.validation.OptimizationCheckContext
import ksl.controls.experiments.ExperimentRunParameters
import ksl.simopt.cache.SimulationRunCacheIfc
import ksl.simopt.cache.SolutionCacheIfc
import ksl.simopt.evaluator.ParallelEvaluationOptions
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.solvers.FixedGrowthRateReplicationSchedule
import ksl.simopt.solvers.Solver
import ksl.simopt.solvers.SolverAlgorithm
import ksl.simopt.solvers.algorithms.CENormalSampler
import ksl.simopt.solvers.algorithms.CESampler
import ksl.simopt.solvers.algorithms.CoolingScheduleIfc
import ksl.simopt.solvers.algorithms.CrossEntropySolver
import ksl.simopt.solvers.algorithms.ExponentialCoolingSchedule
import ksl.simopt.solvers.algorithms.LinearCoolingSchedule
import ksl.simopt.solvers.algorithms.LogarithmicCoolingSchedule
import ksl.simopt.solvers.algorithms.RSplineSolver
import ksl.simopt.solvers.algorithms.SimulatedAnnealing
import ksl.simopt.solvers.algorithms.TemperatureConfiguration
import ksl.simulation.ModelBuilderIfc
import kotlin.reflect.KClass

/**
 * What the solver factory prepares before an entry builds its solver: the problem, the model builder, the
 * caches, the run parameters of the model template and the parallel-evaluation options.
 */
class SolverBuildContext(
    val problem: ProblemDefinition,
    val modelBuilder: ModelBuilderIfc,
    val solutionCache: SolutionCacheIfc,
    val simulationRunCache: SimulationRunCacheIfc?,
    val experimentRunParameters: ExperimentRunParameters,
    val parallelOptions: ParallelEvaluationOptions
)

/**
 * Everything the suite knows about one solver specification: the KSLCore algorithm it builds, its label, its
 * default specification, how it builds and configures its solver, and the validator's checks of it.
 *
 * Each function that takes a [SolverSpec] requires one of this entry's own class; [SolverRegistry.entryFor]
 * gives the entry of a specification.
 *
 * @param S the specification class of this entry
 * @property algorithm the KSLCore algorithm the specification builds
 * @property label the serial name of the specification, which is also the default stem of its trace file
 * @property specClass the specification class
 */
class SolverRegistryEntry<S : SolverSpec>(
    val algorithm: SolverAlgorithm,
    val label: String,
    val specClass: KClass<S>,
    private val defaults: (maxIterations: Int, replicationsPerEvaluation: Int) -> S,
    private val replications: (S) -> Int?,
    private val builder: (S, SolverBuildContext) -> Solver,
    private val configurer: (S, Solver) -> Unit,
    private val checker: (S, OptimizationCheckContext) -> Unit
) {

    /**
     * A specification with every default, for templates, the quick tool and a new document in the app.
     *
     * @param maxIterations the iteration limit of the specification
     * @param replicationsPerEvaluation the replications per evaluation, for an algorithm that has the setting
     */
    fun defaultSpec(maxIterations: Int, replicationsPerEvaluation: Int): S =
        defaults(maxIterations, replicationsPerEvaluation)

    /**
     * The replications per evaluation of [spec], or null when the algorithm sets its own, as R-SPLINE does
     * through its growth schedule.
     */
    fun replicationsPerEvaluation(spec: SolverSpec): Int? = replications(own(spec))

    /**
     * Builds the solver of [spec], plain or restarting, with KSLCore's model-builder factories.
     *
     * @param spec the specification
     * @param context what the factory prepared for the build
     */
    fun build(spec: SolverSpec, context: SolverBuildContext): Solver = builder(own(spec), context)

    /**
     * Applies the settings KSLCore takes after construction to one solver that will run: the plain solver,
     * the restarting solver of sequential restarts, or each concurrent restart's solver.
     */
    fun configure(spec: SolverSpec, solver: Solver) = configurer(own(spec), solver)

    /** Makes the validator's checks of the algorithm's own settings, reporting through [context]. */
    fun check(spec: SolverSpec, context: OptimizationCheckContext) = checker(own(spec), context)

    /** True when [spec] is of this entry's class. */
    fun accepts(spec: SolverSpec): Boolean = specClass.isInstance(spec)

    private fun own(spec: SolverSpec): S {
        require(accepts(spec)) {
            "The ${algorithm.displayName} entry takes a ${specClass.simpleName}, not a ${spec::class.simpleName}."
        }
        return specClass.java.cast(spec)
    }
}

/**
 * The one place that knows each solver specification. The factory builds through it, the validator checks
 * through it, and the paths, names, previews, tools and the simopt app read it, so nothing else switches on
 * the specification classes.
 *
 * Adding an algorithm takes a `SolverSpec` variant and its entry here, beside KSLCore's solver, its
 * `SolverAlgorithm` entry and its factories.
 */
object SolverRegistry {

    /** One entry per specification class, in `SolverAlgorithm` order. */
    val entries: List<SolverRegistryEntry<*>> = listOf(
        stochasticHillClimbing(),
        simulatedAnnealing(),
        crossEntropy(),
        rSpline(),
        geneticAlgorithmEntry(),
        particleSwarmEntry(),
        bayesianOptimizationEntry(),
        iscEntry()
    )

    /** The algorithms the suite offers, in `SolverAlgorithm` order. */
    val algorithms: List<SolverAlgorithm> = entries.map { it.algorithm }

    /** The entry of [spec]. */
    fun entryFor(spec: SolverSpec): SolverRegistryEntry<*> =
        entries.first { it.accepts(spec) }

    /** The entry of [algorithm], or null when the suite does not offer it. */
    fun entryFor(algorithm: SolverAlgorithm): SolverRegistryEntry<*>? =
        entries.firstOrNull { it.algorithm == algorithm }

    /** The entry whose label is [label], or null when no entry has it. */
    fun entryForLabel(label: String): SolverRegistryEntry<*>? =
        entries.firstOrNull { it.label == label }

    // ── Stochastic hill climbing ─────────────────────────────────────────────

    private fun stochasticHillClimbing() = SolverRegistryEntry(
        algorithm = SolverAlgorithm.STOCHASTIC_HILL_CLIMBING,
        label = "stochasticHillClimbing",
        specClass = SolverSpec.StochasticHillClimbing::class,
        defaults = { maxIterations, reps ->
            SolverSpec.StochasticHillClimbing(maxIterations = maxIterations, replicationsPerEvaluation = reps)
        },
        replications = { it.replicationsPerEvaluation },
        builder = { spec, c ->
            val restart = spec.randomRestart
            if (restart == null)
                Solver.createStochasticHillClimberSolver(
                    problemDefinition         = c.problem,
                    modelBuilder              = c.modelBuilder,
                    startingPoint             = spec.startingPoint?.toMutableMap(),
                    maxIterations             = spec.maxIterations,
                    replicationsPerEvaluation = spec.replicationsPerEvaluation,
                    solutionCache             = c.solutionCache,
                    simulationRunCache        = c.simulationRunCache,
                    experimentRunParameters   = c.experimentRunParameters,
                    streamNum                 = spec.streamNum,
                    name                      = spec.name,
                    parallelOptions           = c.parallelOptions
                )
            else
                Solver.createRandomRestartStochasticHillClimberSolver(
                    problemDefinition         = c.problem,
                    modelBuilder              = c.modelBuilder,
                    maxNumRestarts            = restart.maxNumRestarts,
                    startingPoint             = spec.startingPoint?.toMutableMap(),
                    maxIterations             = spec.maxIterations,
                    replicationsPerEvaluation = spec.replicationsPerEvaluation,
                    solutionCache             = c.solutionCache,
                    simulationRunCache        = c.simulationRunCache,
                    experimentRunParameters   = c.experimentRunParameters,
                    streamNum                 = spec.streamNum,
                    name                      = spec.name,
                    parallelOptions           = c.parallelOptions,
                    concurrentRestarts        = restart.concurrentRestarts,
                    concurrentOptions         = restart.toConcurrentOptions()
                )
        },
        configurer = { _, _ -> },
        checker = { spec, c -> c.atLeastOne(spec.replicationsPerEvaluation, "replicationsPerEvaluation") }
    )

    // ── Simulated annealing ──────────────────────────────────────────────────

    private fun simulatedAnnealing() = SolverRegistryEntry(
        algorithm = SolverAlgorithm.SIMULATED_ANNEALING,
        label = "simulatedAnnealing",
        specClass = SolverSpec.SimulatedAnnealing::class,
        defaults = { maxIterations, reps ->
            SolverSpec.SimulatedAnnealing(
                maxIterations = maxIterations,
                replicationsPerEvaluation = reps,
                coolingSchedule = CoolingScheduleSpec.Exponential(
                    initialTemperature = SimulatedAnnealing.defaultInitialTemperature,
                    coolingRate = SimulatedAnnealing.defaultCoolingRate
                ),
                stoppingTemperature = SimulatedAnnealing.defaultStoppingTemperature
            )
        },
        replications = { it.replicationsPerEvaluation },
        builder = { spec, c ->
            val restart = spec.randomRestart
            if (restart == null)
                Solver.createSimulatedAnnealingSolver(
                    problemDefinition         = c.problem,
                    modelBuilder              = c.modelBuilder,
                    startingPoint             = spec.startingPoint?.toMutableMap(),
                    temperatureConfiguration  = spec.temperature.toEngine(),
                    coolingSchedule           = spec.coolingSchedule.toEngine(),
                    stoppingTemperature       = spec.stoppingTemperature,
                    maxIterations             = spec.maxIterations,
                    replicationsPerEvaluation = spec.replicationsPerEvaluation,
                    solutionCache             = c.solutionCache,
                    simulationRunCache        = c.simulationRunCache,
                    experimentRunParameters   = c.experimentRunParameters,
                    streamNum                 = spec.streamNum,
                    name                      = spec.name,
                    parallelOptions           = c.parallelOptions
                )
            else
                Solver.createRandomRestartSimulatedAnnealingSolver(
                    problemDefinition         = c.problem,
                    modelBuilder              = c.modelBuilder,
                    maxNumRestarts            = restart.maxNumRestarts,
                    startingPoint             = spec.startingPoint?.toMutableMap(),
                    temperatureConfiguration  = spec.temperature.toEngine(),
                    coolingSchedule           = spec.coolingSchedule.toEngine(),
                    stoppingTemperature       = spec.stoppingTemperature,
                    maxIterations             = spec.maxIterations,
                    replicationsPerEvaluation = spec.replicationsPerEvaluation,
                    solutionCache             = c.solutionCache,
                    simulationRunCache        = c.simulationRunCache,
                    experimentRunParameters   = c.experimentRunParameters,
                    streamNum                 = spec.streamNum,
                    name                      = spec.name,
                    parallelOptions           = c.parallelOptions,
                    concurrentRestarts        = restart.concurrentRestarts,
                    concurrentOptions         = restart.toConcurrentOptions()
                )
        },
        configurer = { _, _ -> },
        checker = { spec, c -> checkAnnealing(spec, c) }
    )

    private fun checkAnnealing(spec: SolverSpec.SimulatedAnnealing, c: OptimizationCheckContext) {
        c.atLeastOne(spec.replicationsPerEvaluation, "replicationsPerEvaluation")
        c.positiveFinite(spec.stoppingTemperature, "stoppingTemperature")
        when (val t = spec.temperature) {
            is TemperatureSpec.Fixed -> c.positiveFinite(t.temperature, "temperature.temperature")
            is TemperatureSpec.AutoCalibrate -> {
                c.range(
                    t.targetProbability > 0.0 && t.targetProbability < 1.0, "temperature.targetProbability",
                    "targetProbability must lie strictly between 0 and 1; it is ${t.targetProbability}."
                )
                c.atLeastOne(t.sampleSize, "temperature.sampleSize")
            }
        }
        when (val s = spec.coolingSchedule) {
            is CoolingScheduleSpec.Linear -> {
                c.positiveFinite(s.initialTemperature, "coolingSchedule.initialTemperature")
                c.positiveFinite(s.stoppingTemperature, "coolingSchedule.stoppingTemperature")
                if (s.stoppingTemperature.isFinite() && s.stoppingTemperature > 0.0) {
                    c.range(
                        s.stoppingTemperature < s.initialTemperature, "coolingSchedule.stoppingTemperature",
                        "The schedule's stoppingTemperature (${s.stoppingTemperature}) must be below its " +
                            "initialTemperature (${s.initialTemperature})."
                    )
                }
                c.atLeastOne(s.maxIterations, "coolingSchedule.maxIterations")
            }
            is CoolingScheduleSpec.Exponential -> {
                c.positiveFinite(s.initialTemperature, "coolingSchedule.initialTemperature")
                c.range(
                    s.coolingRate > 0.0 && s.coolingRate < 1.0, "coolingSchedule.coolingRate",
                    "coolingRate must lie strictly between 0 and 1; it is ${s.coolingRate}."
                )
            }
            is CoolingScheduleSpec.Logarithmic ->
                c.positiveFinite(s.initialTemperature, "coolingSchedule.initialTemperature")
        }
        val fixed = spec.temperature as? TemperatureSpec.Fixed ?: return
        if (spec.stoppingTemperature >= fixed.temperature) {
            c.error(
                field = "stoppingTemperature",
                code = "SA_STOPPING_NOT_BELOW_INITIAL",
                message = "stoppingTemperature (${spec.stoppingTemperature}) must be strictly less than the " +
                    "fixed initial temperature (${fixed.temperature})."
            )
        }
        val scheduleInitial = when (val s = spec.coolingSchedule) {
            is CoolingScheduleSpec.Linear -> s.initialTemperature
            is CoolingScheduleSpec.Exponential -> s.initialTemperature
            is CoolingScheduleSpec.Logarithmic -> s.initialTemperature
        }
        if (scheduleInitial != fixed.temperature) {
            c.warning(
                field = "coolingSchedule.initialTemperature",
                code = "SA_COOLING_INITIAL_TEMP_MISMATCH",
                message = "Cooling-schedule initialTemperature ($scheduleInitial) does not match the fixed " +
                    "initial temperature (${fixed.temperature}); the engine will overwrite the schedule's " +
                    "value at runtime."
            )
        }
    }

    private fun TemperatureSpec.toEngine(): TemperatureConfiguration = when (this) {
        is TemperatureSpec.Fixed         -> TemperatureConfiguration.Fixed(temperature)
        is TemperatureSpec.AutoCalibrate -> TemperatureConfiguration.AutoCalibrate(targetProbability, sampleSize)
    }

    private fun CoolingScheduleSpec.toEngine(): CoolingScheduleIfc = when (this) {
        is CoolingScheduleSpec.Linear ->
            LinearCoolingSchedule(initialTemperature, stoppingTemperature, maxIterations)
        is CoolingScheduleSpec.Exponential ->
            ExponentialCoolingSchedule(initialTemperature, coolingRate)
        is CoolingScheduleSpec.Logarithmic ->
            LogarithmicCoolingSchedule(initialTemperature)
    }

    // ── Cross-entropy ────────────────────────────────────────────────────────

    private fun crossEntropy() = SolverRegistryEntry(
        algorithm = SolverAlgorithm.CROSS_ENTROPY,
        label = "crossEntropy",
        specClass = SolverSpec.CrossEntropy::class,
        defaults = { maxIterations, reps ->
            SolverSpec.CrossEntropy(maxIterations = maxIterations, replicationsPerEvaluation = reps)
        },
        replications = { it.replicationsPerEvaluation },
        builder = { spec, c ->
            val restart = spec.randomRestart
            if (restart == null)
                Solver.createCrossEntropySolver(
                    problemDefinition         = c.problem,
                    modelBuilder              = c.modelBuilder,
                    ceSampler                 = spec.sampler.toEngine(c.problem),
                    startingPoint             = spec.startingPoint?.toMutableMap(),
                    maxIterations             = spec.maxIterations,
                    replicationsPerEvaluation = spec.replicationsPerEvaluation,
                    solutionCache             = c.solutionCache,
                    simulationRunCache        = c.simulationRunCache,
                    experimentRunParameters   = c.experimentRunParameters,
                    streamNum                 = spec.streamNum,
                    name                      = spec.name,
                    parallelOptions           = c.parallelOptions
                )
            else
                // A sampler holds the state of one run, so each restart builds its own.
                Solver.createRandomRestartCrossEntropySolver(
                    problemDefinition         = c.problem,
                    modelBuilder              = c.modelBuilder,
                    maxNumRestarts            = restart.maxNumRestarts,
                    startingPoint             = spec.startingPoint?.toMutableMap(),
                    maxIterations             = spec.maxIterations,
                    replicationsPerEvaluation = spec.replicationsPerEvaluation,
                    solutionCache             = c.solutionCache,
                    simulationRunCache        = c.simulationRunCache,
                    experimentRunParameters   = c.experimentRunParameters,
                    streamNum                 = spec.streamNum,
                    name                      = spec.name,
                    parallelOptions           = c.parallelOptions,
                    concurrentRestarts        = restart.concurrentRestarts,
                    concurrentOptions         = restart.toConcurrentOptions(),
                    ceSamplerFactory          = { problem -> spec.sampler.toEngine(problem) }
                )
        },
        configurer = { spec, solver ->
            val ce = solver as? CrossEntropySolver
            if (ce != null) {
                spec.elitePct?.let { ce.elitePct = it }
                spec.ceSampleSize?.let { ce.ceSampleSize = it }
            }
        },
        checker = { spec, c ->
            c.atLeastOne(spec.replicationsPerEvaluation, "replicationsPerEvaluation")
            when (val s = spec.sampler) {
                is CESamplerSpec.Normal -> {
                    c.range(
                        s.meanSmoother > 0.0 && s.meanSmoother <= 1.0, "sampler.meanSmoother",
                        "meanSmoother must be above 0 and at most 1; it is ${s.meanSmoother}."
                    )
                    c.range(
                        s.sdSmoother > 0.0 && s.sdSmoother <= 1.0, "sampler.sdSmoother",
                        "sdSmoother must be above 0 and at most 1; it is ${s.sdSmoother}."
                    )
                    c.positiveFinite(s.coefficientOfVariationThreshold, "sampler.coefficientOfVariationThreshold")
                }
            }
            spec.elitePct?.let {
                c.range(it > 0.0 && it < 1.0, "elitePct", "elitePct must lie strictly between 0 and 1; it is $it.")
            }
            spec.ceSampleSize?.let {
                val minimum = CrossEntropySolver.defaultMinCESampleSize
                c.range(it >= minimum, "ceSampleSize", "ceSampleSize must be at least $minimum; it is $it.")
            }
        }
    )

    // The sampler is built with its own provider; the cross-entropy solver moves it onto the solver's provider,
    // so the single solver-level streamNum controls cross-entropy and the sampler spec has no stream of its own.
    private fun CESamplerSpec.toEngine(problem: ProblemDefinition): CESampler = when (this) {
        is CESamplerSpec.Normal -> CENormalSampler(
            problemDefinition               = problem,
            meanSmoother                    = meanSmoother,
            sdSmoother                      = sdSmoother,
            coefficientOfVariationThreshold = coefficientOfVariationThreshold
        )
    }

    // ── R-SPLINE ─────────────────────────────────────────────────────────────

    private fun rSpline() = SolverRegistryEntry(
        algorithm = SolverAlgorithm.R_SPLINE,
        label = "rSpline",
        specClass = SolverSpec.RSpline::class,
        defaults = { maxIterations, _ ->
            SolverSpec.RSpline(
                maxIterations = maxIterations,
                initialNumReps = RSplineSolver.defaultInitialSampleSize,
                sampleSizeGrowthRate = FixedGrowthRateReplicationSchedule.defaultReplicationGrowthRate,
                maxNumReplications = FixedGrowthRateReplicationSchedule.defaultMaxNumReplications
            )
        },
        replications = { null },
        builder = { spec, c ->
            val restart = spec.randomRestart
            if (restart == null)
                Solver.createRSplineSolver(
                    problemDefinition         = c.problem,
                    modelBuilder              = c.modelBuilder,
                    initialNumReps            = spec.initialNumReps,
                    sampleSizeGrowthRate      = spec.sampleSizeGrowthRate,
                    maxNumReplications        = spec.maxNumReplications,
                    startingPoint             = spec.startingPoint?.toMutableMap(),
                    maxIterations             = spec.maxIterations,
                    solutionCache             = c.solutionCache,
                    simulationRunCache        = c.simulationRunCache,
                    experimentRunParameters   = c.experimentRunParameters,
                    streamNum                 = spec.streamNum,
                    name                      = spec.name,
                    parallelOptions           = c.parallelOptions
                )
            else
                Solver.createRandomRestartRSplineSolver(
                    problemDefinition         = c.problem,
                    modelBuilder              = c.modelBuilder,
                    maxNumRestarts            = restart.maxNumRestarts,
                    startingPoint             = spec.startingPoint?.toMutableMap(),
                    initialNumReps            = spec.initialNumReps,
                    sampleSizeGrowthRate      = spec.sampleSizeGrowthRate,
                    maxNumReplications        = spec.maxNumReplications,
                    maxIterations             = spec.maxIterations,
                    solutionCache             = c.solutionCache,
                    simulationRunCache        = c.simulationRunCache,
                    experimentRunParameters   = c.experimentRunParameters,
                    streamNum                 = spec.streamNum,
                    name                      = spec.name,
                    parallelOptions           = c.parallelOptions,
                    concurrentRestarts        = restart.concurrentRestarts,
                    concurrentOptions         = restart.toConcurrentOptions()
                )
        },
        configurer = { _, _ -> },
        checker = { spec, c ->
            c.atLeastOne(spec.initialNumReps, "initialNumReps")
            c.positiveFinite(spec.sampleSizeGrowthRate, "sampleSizeGrowthRate")
            c.range(
                spec.maxNumReplications >= spec.initialNumReps && spec.maxNumReplications >= 1,
                "maxNumReplications",
                "maxNumReplications (${spec.maxNumReplications}) must be at least 1 and at least " +
                    "initialNumReps (${spec.initialNumReps})."
            )
        }
    )
}
