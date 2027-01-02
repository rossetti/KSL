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
import ksl.simopt.solvers.Solver
import ksl.simopt.solvers.SolverAlgorithm
import ksl.simopt.solvers.algorithms.bo.BayesianOptimizationSolver
import ksl.simopt.solvers.algorithms.genetic.GeneticAlgorithmSolver
import ksl.simopt.solvers.algorithms.pso.ParticleSwarmSolver
import ksl.simopt.solvers.concurrent.ConcurrentRunOptions
import ksl.simopt.solvers.concurrent.ConfirmationOptions

// The registry entries of the genetic algorithm, particle swarm, Bayesian optimization and ISC. Each builds its
// strategies from the specification; a strategy that holds run state (the Bayesian surrogate) is made once per
// restart through the factory KSLCore takes for it.

/** The concurrent-run options of a restart run: its substream block and its confirmation, if any. */
internal fun RandomRestartSpec.toConcurrentOptions(): ConcurrentRunOptions = ConcurrentRunOptions(
    substreamBlockSize = substreamBlockSize,
    confirmation = confirmation?.let {
        ConfirmationOptions(
            topK = it.topK,
            replicationsPerCandidate = it.replicationsPerCandidate,
            recommendationCILevel = it.recommendationCILevel,
            screenK = it.screenK,
            screeningReplications = it.screeningReplications
        )
    }
)

// ── Genetic algorithm ────────────────────────────────────────────────────────

internal fun geneticAlgorithmEntry() = SolverRegistryEntry(
    algorithm = SolverAlgorithm.GENETIC_ALGORITHM,
    label = "geneticAlgorithm",
    specClass = SolverSpec.GeneticAlgorithm::class,
    defaults = { maxIterations, reps ->
        SolverSpec.GeneticAlgorithm(maxIterations = maxIterations, replicationsPerEvaluation = reps)
    },
    replications = { it.replicationsPerEvaluation },
    builder = { spec, c ->
        val restart = spec.randomRestart
        if (restart == null)
            Solver.createGeneticAlgorithmSolver(
                problemDefinition         = c.problem,
                modelBuilder              = c.modelBuilder,
                populationSize            = spec.populationSize,
                selectionOperator         = spec.selection.toEngine(),
                crossoverOperator         = spec.crossover.toEngine(),
                mutationOperator          = spec.mutation.toEngine(c.problem),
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
            Solver.createRandomRestartGeneticAlgorithmSolver(
                problemDefinition         = c.problem,
                modelBuilder              = c.modelBuilder,
                maxNumRestarts            = restart.maxNumRestarts,
                startingPoint             = spec.startingPoint?.toMutableMap(),
                populationSize            = spec.populationSize,
                selectionOperator         = spec.selection.toEngine(),
                crossoverOperator         = spec.crossover.toEngine(),
                mutationOperator          = spec.mutation.toEngine(c.problem),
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
    configurer = { spec, solver ->
        val ga = solver as GeneticAlgorithmSolver
        ga.crossoverRate = spec.crossoverRate
        ga.mutationRate = spec.mutationRate
        ga.eliteCount = spec.eliteCount
    },
    checker = { spec, c -> checkGeneticAlgorithm(spec, c) }
)

private fun checkGeneticAlgorithm(spec: SolverSpec.GeneticAlgorithm, c: OptimizationCheckContext) {
    c.atLeastOne(spec.replicationsPerEvaluation, "replicationsPerEvaluation")
    c.range(spec.populationSize >= 4, "populationSize", "populationSize must be at least 4; it is ${spec.populationSize}.")
    when (val s = spec.selection) {
        is SelectionSpec.Tournament -> c.atLeastOne(s.tournamentSize, "selection.tournamentSize")
        is SelectionSpec.Rank -> c.range(
            s.selectionPressure in 1.0..2.0, "selection.selectionPressure",
            "selectionPressure must lie between 1 and 2; it is ${s.selectionPressure}."
        )
        SelectionSpec.RouletteWheel -> {}
    }
    when (val x = spec.crossover) {
        is CrossoverSpec.Blend -> c.positiveFinite(x.alpha, "crossover.alpha")
        is CrossoverSpec.Uniform -> c.probability(x.swapProbability, "crossover.swapProbability")
        CrossoverSpec.SinglePoint -> {}
    }
    when (val m = spec.mutation) {
        is MutationSpec.Gaussian -> {
            c.probability(m.perGeneRate, "mutation.perGeneRate")
            c.positiveFinite(m.sigmaFactor, "mutation.sigmaFactor")
        }
        is MutationSpec.UniformReset -> c.probability(m.perGeneRate, "mutation.perGeneRate")
    }
    c.probability(spec.crossoverRate, "crossoverRate")
    c.probability(spec.mutationRate, "mutationRate")
    c.range(spec.eliteCount >= 0, "eliteCount", "eliteCount must be at least 0; it is ${spec.eliteCount}.")
}

// ── Particle swarm ───────────────────────────────────────────────────────────

internal fun particleSwarmEntry() = SolverRegistryEntry(
    algorithm = SolverAlgorithm.PARTICLE_SWARM,
    label = "particleSwarm",
    specClass = SolverSpec.ParticleSwarm::class,
    defaults = { maxIterations, reps ->
        SolverSpec.ParticleSwarm(maxIterations = maxIterations, replicationsPerEvaluation = reps)
    },
    replications = { it.replicationsPerEvaluation },
    builder = { spec, c ->
        val restart = spec.randomRestart
        // The document's evaluation section decides parallel evaluation, as for every algorithm.
        if (restart == null)
            Solver.createParticleSwarmSolver(
                problemDefinition         = c.problem,
                modelBuilder              = c.modelBuilder,
                swarmSize                 = spec.swarmSize,
                inertiaSchedule           = spec.inertia.toEngine(spec.maxIterations),
                cognitiveCoefficient      = spec.cognitiveCoefficient,
                socialCoefficient         = spec.socialCoefficient,
                boundaryHandler           = spec.boundary.toEngine(),
                startingPoint             = spec.startingPoint?.toMutableMap(),
                maxIterations             = spec.maxIterations,
                replicationsPerEvaluation = spec.replicationsPerEvaluation,
                solutionCache             = c.solutionCache,
                simulationRunCache        = c.simulationRunCache,
                experimentRunParameters   = c.experimentRunParameters,
                streamNum                 = spec.streamNum,
                name                      = spec.name,
                parallelOptions           = c.parallelOptions,
                velocityInitializer       = spec.velocityInitializer.toEngine()
            )
        else
            Solver.createRandomRestartParticleSwarmSolver(
                problemDefinition         = c.problem,
                modelBuilder              = c.modelBuilder,
                maxNumRestarts            = restart.maxNumRestarts,
                startingPoint             = spec.startingPoint?.toMutableMap(),
                swarmSize                 = spec.swarmSize,
                inertiaSchedule           = spec.inertia.toEngine(spec.maxIterations),
                cognitiveCoefficient      = spec.cognitiveCoefficient,
                socialCoefficient         = spec.socialCoefficient,
                boundaryHandler           = spec.boundary.toEngine(),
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
                velocityInitializer       = spec.velocityInitializer.toEngine()
            )
    },
    configurer = { spec, solver ->
        val pso = solver as ParticleSwarmSolver
        pso.vMaxFraction = spec.vMaxFraction
        pso.diameterBasedStoppingEnabled = spec.diameterStopping
        pso.diameterThreshold = spec.diameterThreshold
        pso.useCRNWithinIteration = spec.commonRandomNumbersWithinIteration
    },
    checker = { spec, c -> checkParticleSwarm(spec, c) }
)

private fun checkParticleSwarm(spec: SolverSpec.ParticleSwarm, c: OptimizationCheckContext) {
    c.atLeastOne(spec.replicationsPerEvaluation, "replicationsPerEvaluation")
    c.range(spec.swarmSize >= 2, "swarmSize", "swarmSize must be at least 2; it is ${spec.swarmSize}.")
    when (val i = spec.inertia) {
        is InertiaSpec.LinearDecreasing -> {
            c.positiveFinite(i.initialInertia, "inertia.initialInertia")
            c.positiveFinite(i.finalInertia, "inertia.finalInertia")
            c.range(
                i.finalInertia <= i.initialInertia, "inertia.finalInertia",
                "finalInertia (${i.finalInertia}) must not be above initialInertia (${i.initialInertia})."
            )
        }
        is InertiaSpec.Constant -> c.positiveFinite(i.inertia, "inertia.inertia")
    }
    c.nonNegativeFinite(spec.cognitiveCoefficient, "cognitiveCoefficient")
    c.nonNegativeFinite(spec.socialCoefficient, "socialCoefficient")
    c.range(
        spec.vMaxFraction > 0.0 && spec.vMaxFraction <= 1.0, "vMaxFraction",
        "vMaxFraction must be above 0 and at most 1; it is ${spec.vMaxFraction}."
    )
    c.positiveFinite(spec.diameterThreshold, "diameterThreshold")
}

// ── Bayesian optimization ────────────────────────────────────────────────────

internal fun bayesianOptimizationEntry() = SolverRegistryEntry(
    algorithm = SolverAlgorithm.BAYESIAN_OPTIMIZATION,
    label = "bayesianOptimization",
    specClass = SolverSpec.BayesianOptimization::class,
    defaults = { maxIterations, reps ->
        SolverSpec.BayesianOptimization(maxIterations = maxIterations, replicationsPerEvaluation = reps)
    },
    replications = { it.replicationsPerEvaluation },
    builder = { spec, c ->
        val restart = spec.randomRestart
        if (restart == null)
            Solver.createBayesianOptimizationSolver(
                problemDefinition         = c.problem,
                modelBuilder              = c.modelBuilder,
                initialDesignSize         = spec.initialDesignSize,
                acquisition               = spec.acquisition.toEngine(),
                startingPoint             = spec.startingPoint?.toMutableMap(),
                maxIterations             = spec.maxIterations,
                replicationsPerEvaluation = spec.replicationsPerEvaluation,
                solutionCache             = c.solutionCache,
                simulationRunCache        = c.simulationRunCache,
                experimentRunParameters   = c.experimentRunParameters,
                streamNum                 = spec.streamNum,
                name                      = spec.name,
                parallelOptions           = c.parallelOptions,
                surrogate                 = spec.surrogate.toEngine(c.problem),
                acquisitionOptimizer      = spec.acquisitionOptimizer.toEngine(),
                hyperparameterFitter      = spec.hyperparameters.toEngine(),
                initialDesign             = spec.initialDesign.toEngine(),
                incumbentRule             = spec.incumbent.toEngine()
            )
        else
            Solver.createRandomRestartBayesianOptimizationSolver(
                problemDefinition         = c.problem,
                modelBuilder              = c.modelBuilder,
                maxNumRestarts            = restart.maxNumRestarts,
                startingPoint             = spec.startingPoint?.toMutableMap(),
                initialDesignSize         = spec.initialDesignSize,
                acquisition               = spec.acquisition.toEngine(),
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
                acquisitionOptimizer      = spec.acquisitionOptimizer.toEngine(),
                hyperparameterFitter      = spec.hyperparameters.toEngine(),
                initialDesign             = spec.initialDesign.toEngine(),
                incumbentRule             = spec.incumbent.toEngine(),
                // The surrogate holds run state, so each restart makes its own.
                surrogateFactory          = { problem -> spec.surrogate.toEngine(problem) }
            )
    },
    configurer = { spec, solver ->
        val bo = solver as BayesianOptimizationSolver
        bo.refitEvery = spec.refitEvery
        bo.maxArchiveSize = spec.maxArchiveSize
    },
    checker = { spec, c -> checkBayesianOptimization(spec, c) }
)

private fun checkBayesianOptimization(spec: SolverSpec.BayesianOptimization, c: OptimizationCheckContext) {
    c.atLeastOne(spec.replicationsPerEvaluation, "replicationsPerEvaluation")
    c.range(
        spec.initialDesignSize >= 2, "initialDesignSize",
        "initialDesignSize must be at least 2; it is ${spec.initialDesignSize}."
    )
    when (val g = spec.surrogate) {
        is SurrogateSpec.GaussianProcess -> {
            c.positiveFinite(g.signalVariance, "surrogate.signalVariance")
            c.positiveFinite(g.jitter, "surrogate.jitter")
            g.constantMean?.let { c.finite(it, "surrogate.constantMean") }
        }
    }
    when (val h = spec.hyperparameters) {
        is HyperparameterSpec.Fixed -> c.positiveFinite(h.lengthScaleFactor, "hyperparameters.lengthScaleFactor")
        is HyperparameterSpec.MaximumLikelihood -> {
            c.atLeastOne(h.numStarts, "hyperparameters.numStarts")
            c.positiveFinite(h.lengthScaleLowFactor, "hyperparameters.lengthScaleLowFactor")
            c.range(
                h.lengthScaleHighFactor.isFinite() && h.lengthScaleHighFactor > h.lengthScaleLowFactor,
                "hyperparameters.lengthScaleHighFactor",
                "lengthScaleHighFactor (${h.lengthScaleHighFactor}) must be above lengthScaleLowFactor " +
                    "(${h.lengthScaleLowFactor})."
            )
        }
    }
    when (val a = spec.acquisition) {
        is AcquisitionSpec.ExpectedImprovement -> c.finite(a.xi, "acquisition.xi")
        is AcquisitionSpec.ProbabilityOfImprovement -> c.finite(a.xi, "acquisition.xi")
        is AcquisitionSpec.LowerConfidenceBound -> c.range(
            a.beta.isFinite() && a.beta >= 0.0, "acquisition.beta", "beta must be at least 0; it is ${a.beta}."
        )
    }
    val o = spec.acquisitionOptimizer
    c.atLeastOne(o.numCandidates, "acquisitionOptimizer.numCandidates")
    c.range(
        o.numLocalRestarts >= 0, "acquisitionOptimizer.numLocalRestarts",
        "numLocalRestarts must be at least 0; it is ${o.numLocalRestarts}."
    )
    c.positiveFinite(o.localFraction, "acquisitionOptimizer.localFraction")
    c.atLeastOne(spec.refitEvery, "refitEvery")
    spec.maxArchiveSize?.let {
        c.range(it >= 2, "maxArchiveSize", "maxArchiveSize must be at least 2 when set; it is $it.")
    }
}

// ── ISC ──────────────────────────────────────────────────────────────────────

internal fun iscEntry() = SolverRegistryEntry(
    algorithm = SolverAlgorithm.ISC,
    label = "isc",
    specClass = SolverSpec.Isc::class,
    defaults = { maxIterations, reps ->
        SolverSpec.Isc(maxIterations = maxIterations, replicationsPerEvaluation = reps)
    },
    replications = { it.replicationsPerEvaluation },
    builder = { spec, c ->
        val restart = spec.randomRestart
        val deltaC = spec.deltaC ?: c.problem.indifferenceZoneParameter
        val deltaL = spec.deltaL ?: deltaC
        if (restart == null)
            Solver.createISCSolver(
                problemDefinition               = c.problem,
                modelBuilder                    = c.modelBuilder,
                deltaC                          = deltaC,
                deltaL                          = deltaL,
                skipGlobalPhase                 = spec.skipGlobalPhase,
                globalBudget                    = spec.globalBudget,
                startingPoint                   = spec.startingPoint?.toMutableMap(),
                maxIterations                   = spec.maxIterations,
                replicationsPerEvaluation       = spec.replicationsPerEvaluation,
                solutionCache                   = c.solutionCache,
                simulationRunCache              = c.simulationRunCache,
                experimentRunParameters         = c.experimentRunParameters,
                streamNum                       = spec.streamNum,
                name                            = spec.name,
                parallelOptions                 = c.parallelOptions,
                maxLocalPhaseReplications       = spec.maxLocalPhaseReplications,
                maxCleanUpReplicationsPerSystem = spec.maxCleanUpReplicationsPerSystem
            )
        else
            Solver.createRandomRestartISCSolver(
                problemDefinition               = c.problem,
                modelBuilder                    = c.modelBuilder,
                maxNumRestarts                  = restart.maxNumRestarts,
                deltaC                          = deltaC,
                deltaL                          = deltaL,
                skipGlobalPhase                 = spec.skipGlobalPhase,
                globalBudget                    = spec.globalBudget,
                startingPoint                   = spec.startingPoint?.toMutableMap(),
                maxIterations                   = spec.maxIterations,
                replicationsPerEvaluation       = spec.replicationsPerEvaluation,
                solutionCache                   = c.solutionCache,
                simulationRunCache              = c.simulationRunCache,
                experimentRunParameters         = c.experimentRunParameters,
                streamNum                       = spec.streamNum,
                name                            = spec.name,
                parallelOptions                 = c.parallelOptions,
                concurrentRestarts              = restart.concurrentRestarts,
                concurrentOptions               = restart.toConcurrentOptions(),
                maxLocalPhaseReplications       = spec.maxLocalPhaseReplications,
                maxCleanUpReplicationsPerSystem = spec.maxCleanUpReplicationsPerSystem
            )
    },
    configurer = { _, _ -> },
    checker = { spec, c -> checkIsc(spec, c) }
)

private fun checkIsc(spec: SolverSpec.Isc, c: OptimizationCheckContext) {
    c.atLeastOne(spec.replicationsPerEvaluation, "replicationsPerEvaluation")
    spec.deltaC?.let { c.range(it.isFinite() && it >= 0.0, "deltaC", "deltaC must be at least 0; it is $it.") }
    spec.deltaL?.let { c.range(it.isFinite() && it >= 0.0, "deltaL", "deltaL must be at least 0; it is $it.") }
    spec.globalBudget?.let { c.atLeastOne(it, "globalBudget") }
    c.atLeastOne(spec.maxLocalPhaseReplications, "maxLocalPhaseReplications")
    c.atLeastOne(spec.maxCleanUpReplicationsPerSystem, "maxCleanUpReplicationsPerSystem")
}
