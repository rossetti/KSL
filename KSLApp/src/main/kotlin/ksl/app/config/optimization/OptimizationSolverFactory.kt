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

import ksl.simopt.cache.MemorySimulationRunCache
import ksl.simopt.cache.MemorySolutionCache
import ksl.simopt.cache.SimulationRunCacheIfc
import ksl.simopt.cache.SolutionCacheIfc
import ksl.simopt.evaluator.ParallelEvaluationOptions
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.solvers.Solver
import ksl.simopt.solvers.algorithms.RandomRestartSolver
import ksl.simulation.ModelProviderIfc

/**
 * Builds a runnable [Solver] from an [OptimizationRunConfiguration].
 *
 * `OptimizationSolverFactory` is the runtime translation layer from the
 * persisted, app-layer optimization spec to live engine objects.  It:
 *
 * 1. constructs a [ProblemDefinition] from
 *    [OptimizationRunConfiguration.problem], including penalty-function
 *    defaults and per-constraint overrides;
 * 2. wraps [OptimizationRunConfiguration.model] in a
 *    [ConfiguredModelBuilder] that applies the template's controls and
 *    RV overrides at evaluator-build time;
 * 3. creates a [SolutionCacheIfc] and (optional) [SimulationRunCacheIfc]
 *    from [OptimizationRunConfiguration.evaluation];
 * 4. builds the solver through the specification's [SolverRegistry] entry,
 *    plain or restarting;
 * 5. prepares every solver that will run with the entry's settings and the
 *    [EvaluationSpec] settings: the plain solver, the restarting solver that
 *    sequential restarts reuse, or each concurrent restart's solver through
 *    `RandomRestartSolver.innerSolverDecorator`, and the outer solver too.
 *
 * Validate with [ksl.app.validation.OptimizationConfigurationValidator]
 * before calling [build]: the factory does not repeat its checks, and KSLCore
 * throws [IllegalArgumentException] or [IllegalStateException] for a
 * configuration it refuses.
 *
 * @property provider model provider required when
 *           [ksl.app.config.ModelReference.ByProviderId] is used; unused
 *           for [ksl.app.config.ModelReference.ByJar]
 */
class OptimizationSolverFactory(
    private val provider: ModelProviderIfc? = null
) {

    /**
     * Build a runnable [Solver] from [config].  See class KDoc for the
     * translation pipeline.
     *
     * Rejects in-progress draft documents with a clear error:
     * [OptimizationRunConfiguration.problem] and
     * [OptimizationRunConfiguration.solver] are nullable to support
     * partial saves from GUI editors, but the live runtime requires
     * both sections present.  When either is null, this factory throws
     * [IllegalStateException] naming the missing section(s).
     */
    fun build(config: OptimizationRunConfiguration): Solver {
        val problemSpec = config.problem
        val solverSpec = config.solver
        val missing = buildList {
            if (problemSpec == null) add("problem")
            if (solverSpec == null) add("solver")
        }
        if (missing.isNotEmpty()) {
            throw IllegalStateException(
                "Cannot build solver: in-progress draft document is missing required " +
                    "section(s): ${missing.joinToString(", ")}.  Author the section(s) " +
                    "in the editor (or hand-author the TOML) before submitting the run."
            )
        }
        val context = SolverBuildContext(
            problem = problemSpec!!.toProblemDefinition(),
            modelBuilder = ConfiguredModelBuilder(config.model, provider),
            solutionCache = makeSolutionCache(config.evaluation),
            simulationRunCache = makeSimulationRunCache(config.evaluation),
            experimentRunParameters = config.model.runParameters,
            parallelOptions = makeParallelOptions(config.evaluation)
        )
        val entry = SolverRegistry.entryFor(solverSpec!!)
        val solver = entry.build(solverSpec, context)
        val prepare = { running: Solver ->
            entry.configure(solverSpec, running)
            applyEvaluationSettings(running, config.evaluation)
        }
        if (solver is RandomRestartSolver) {
            if (solver.isConcurrentMode) {
                solver.innerSolverDecorator = { restart, _ -> prepare(restart) }
            } else {
                prepare(solver.restartingSolver)
            }
        } else {
            prepare(solver)
        }
        // The outer solver of restarts takes the same settings, since it reports the run.
        applyEvaluationSettings(solver, config.evaluation)
        return solver
    }

    // ── Apply cross-cutting EvaluationSpec settings ─────────────────────────

    private fun applyEvaluationSettings(solver: Solver, eval: EvaluationSpec) {
        solver.snapShotFrequency = eval.snapshotFrequency
        solver.ensureProblemFeasibleRequests = eval.ensureProblemFeasibleRequests
        eval.maxFeasibleSamplingIterations?.let { solver.maxFeasibleSamplingIterations = it }
        eval.solutionPrecision?.let { solver.solutionPrecision = it }
    }

    companion object {

        /**
         * Builds the [SolutionCacheIfc] for an evaluator from [eval].
         *
         * The engine factories don't accept a null [SolutionCacheIfc], so a
         * "disabled" solution cache is implemented by toggling
         * `allowCacheLookups` and `allowCachePuts` to `false` on a
         * [MemorySolutionCache].
         *
         * Exposed (rather than kept private) so module-external tests can
         * verify the spec → engine cache mapping without needing a public
         * accessor on `Evaluator`.
         */
        fun makeSolutionCache(eval: EvaluationSpec): SolutionCacheIfc {
            val cache = MemorySolutionCache()
            if (!eval.useSolutionCache) {
                cache.allowCacheLookups = false
                cache.allowCachePuts = false
            }
            return cache
        }

        /**
         * Builds the optional [SimulationRunCacheIfc] for an evaluator from
         * [eval].  Returns `null` when [EvaluationSpec.useSimulationRunCache]
         * is `false`, mirroring the engine's "no cache" convention.
         *
         * Exposed (rather than kept private) so module-external tests can
         * verify the spec → engine cache mapping; `Evaluator` does not
         * publicly expose its simulation-run cache, so this is the only
         * direct point of inspection.
         */
        fun makeSimulationRunCache(eval: EvaluationSpec): SimulationRunCacheIfc? =
            if (eval.useSimulationRunCache) MemorySimulationRunCache() else null

        /**
         * Maps the parallel-evaluation settings of [eval] to a [ParallelEvaluationOptions].
         * Exposed so module-external tests can verify the spec → engine mapping without
         * observing the constructed `Evaluator`'s (private) oracle.
         */
        fun makeParallelOptions(eval: EvaluationSpec): ParallelEvaluationOptions =
            ParallelEvaluationOptions(
                enabled = eval.parallelEvaluation,
                numWorkers = eval.numEvaluationWorkers
            )
    }
}
