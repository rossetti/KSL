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

import ksl.app.config.optimization.ConfirmationSpec
import ksl.app.config.optimization.EvaluationSpec
import ksl.app.config.optimization.LinearConstraintSpec
import ksl.app.config.optimization.OptimizationInputSpec
import ksl.app.config.optimization.OptimizationProblemSpec
import ksl.app.config.optimization.OptimizationRunConfiguration
import ksl.app.config.optimization.OptimizationSolverFactory
import ksl.app.config.optimization.ResponseConstraintSpec
import ksl.app.config.optimization.SolverRegistry
import ksl.app.config.optimization.SolverSpec
import ksl.app.config.optimization.toProblemDefinition
import ksl.simulation.Model
import ksl.simulation.ModelProviderIfc
import ksl.simopt.solvers.concurrent.ConcurrentRunOptions

/**
 * Pre-run validator for [OptimizationRunConfiguration].
 *
 * Companion to [RunConfigurationValidator].  The problem and evaluation
 * sections check their own single fields when they are constructed; the
 * solver section does not, so this validator checks it:
 *
 * - every solver field's range, each reported at its path, through the
 *   algorithm's [SolverRegistry] entry,
 * - what the algorithm requires of the problem, asked of KSLCore,
 * - concurrent restarts against parallel evaluation, by KSLCore's rule,
 * - decision-variable references in starting points and constraints,
 * - response-name references in response constraints,
 * - model-resolution and key-existence checks against a built probe model,
 * - control-vs-decision-variable name conflicts on the model.
 *
 * [validate] performs document-only checks and never builds a model.
 *
 * [validateForRun] runs [validate] first; if those pass, it builds a
 * short-lived probe model from [OptimizationRunConfiguration.model] (via
 * [RunConfigurationValidator.resolveProbeModel]) and runs the model-aware
 * checks.  If document-level errors exist, runtime checks are skipped to
 * avoid building models from a configuration that is already known to be
 * invalid and to prevent duplicate errors.
 *
 * The validator does **not** call
 * [ksl.simopt.problem.ProblemDefinition.validateProblemDefinition].  Its
 * own checks cover the same ground (objective response, decision-variable
 * names, response-constraint names) without depending on engine internals;
 * `OptimizationSolverFactory` invokes the engine validator at
 * solver-build time.
 */
object OptimizationConfigurationValidator {

    /**
     * Validates fields that can be checked from the spec alone.
     *
     * In-progress draft documents (where
     * [OptimizationRunConfiguration.problem] or
     * [OptimizationRunConfiguration.solver] is `null`) are rejected
     * here with `MISSING_SECTION` errors; the cross-reference checks
     * downstream are vacuous for a missing section and would otherwise
     * mask the real issue.
     */
    fun validate(config: OptimizationRunConfiguration): ValidationResult {
        val builder = RunConfigurationValidator.ValidationResultBuilder()
        val problem = config.problem
        val solver = config.solver

        if (problem == null) {
            builder.error(
                path = "problem",
                code = "MISSING_SECTION",
                message = "problem section must be set before running the optimization " +
                    "(in-progress drafts may omit this; the GUI editor authors it on Step ② Problem)."
            )
        }
        if (solver == null) {
            builder.error(
                path = "solver",
                code = "MISSING_SECTION",
                message = "solver section must be set before running the optimization " +
                    "(in-progress drafts may omit this; the GUI editor authors it on Step ③ Algorithm)."
            )
        }
        if (problem == null || solver == null) return builder.build()

        val inputNames: Set<String> = problem.inputs.map { it.name }.toSet()
        val declaredResponseNames: Set<String> = problem.responseNames.toSet()

        validateStartingPoint(solver, problem.inputs, inputNames, builder)
        validateLinearConstraints(problem.linearConstraints, inputNames, builder)
        validateResponseConstraintsDocument(
            problem.responseConstraints,
            declaredResponseNames,
            builder
        )
        validateSolver(solver, problem, config.evaluation, builder)
        return builder.build()
    }

    /**
     * Validates fields that require runtime context in addition to document
     * checks.  If document-level errors exist, runtime checks are skipped.
     */
    fun validateForRun(
        config: OptimizationRunConfiguration,
        provider: ModelProviderIfc? = null
    ): ValidationResult {
        val documentResult = validate(config)
        if (!documentResult.isValid) return documentResult

        val builder = RunConfigurationValidator.ValidationResultBuilder(documentResult)
        val model = RunConfigurationValidator.resolveProbeModel(
            config.model.modelReference,
            provider,
            "model.modelReference",
            builder
        ) ?: return builder.build()

        RunConfigurationValidator.validateControlsAgainstModel(
            config.model.controls,
            "model.controls",
            model,
            builder
        )
        RunConfigurationValidator.validateRvOverridesAgainstModel(
            config.model.rvOverrides,
            "model.rvOverrides",
            model,
            builder
        )
        // Cross-reference checks against the model.  Skip silently when
        // the problem section is missing; the document-only pass above
        // has already recorded a MISSING_SECTION error for that case.
        val problem = config.problem
        if (problem != null) {
            validateInputsAgainstModel(problem.inputs, model, builder)
            validateObjectiveResponseAgainstModel(problem.objectiveResponseName, model, builder)
            validateResponseConstraintsAgainstModel(problem.responseConstraints, model, builder)
            validateInputControlConflict(config, model, builder)
        }

        return builder.build()
    }

    // ── Document-only checks ─────────────────────────────────────────────────

    private fun validateStartingPoint(
        solver: SolverSpec,
        declaredInputs: List<OptimizationInputSpec>,
        inputNames: Set<String>,
        builder: RunConfigurationValidator.ValidationResultBuilder
    ) {
        val startingPoint = solver.startingPoint ?: return
        val inputByName = declaredInputs.associateBy { it.name }

        for ((key, value) in startingPoint) {
            val keyPath = "solver.startingPoint.$key"
            if (key !in inputNames) {
                builder.error(
                    path = keyPath,
                    code = "STARTING_POINT_UNKNOWN_INPUT",
                    message = "Starting-point key '$key' is not a declared decision variable."
                )
                continue
            }
            val input = inputByName.getValue(key)
            if (value < input.lowerBound || value > input.upperBound) {
                builder.error(
                    path = keyPath,
                    code = "STARTING_POINT_OUT_OF_BOUNDS",
                    message = "Starting-point value $value for '$key' is outside [${input.lowerBound}, ${input.upperBound}]."
                )
            }
        }
    }

    private fun validateLinearConstraints(
        constraints: List<LinearConstraintSpec>,
        inputNames: Set<String>,
        builder: RunConfigurationValidator.ValidationResultBuilder
    ) {
        for ((index, constraint) in constraints.withIndex()) {
            for (key in constraint.coefficients.keys) {
                if (key !in inputNames) {
                    builder.error(
                        path = "problem.linearConstraints[$index].coefficients.$key",
                        code = "LINEAR_CONSTRAINT_UNKNOWN_INPUT",
                        message = "Linear-constraint coefficient key '$key' is not a declared decision variable."
                    )
                }
            }
        }
    }

    private fun validateResponseConstraintsDocument(
        constraints: List<ResponseConstraintSpec>,
        declaredResponseNames: Set<String>,
        builder: RunConfigurationValidator.ValidationResultBuilder
    ) {
        for ((index, constraint) in constraints.withIndex()) {
            if (constraint.name !in declaredResponseNames) {
                builder.error(
                    path = "problem.responseConstraints[$index].name",
                    code = "RESPONSE_CONSTRAINT_NAME_UNDECLARED",
                    message = "Response-constraint name '${constraint.name}' is not declared in problem.responseNames."
                )
            }
        }
    }

    /**
     * The solver section's checks: the fields every specification has, the algorithm's own checks from its
     * registry entry, what KSLCore's algorithm requires of the problem, and KSLCore's rule for concurrent
     * restarts. Each value out of range is its own `OUT_OF_RANGE` error at its path, so a document with
     * several faults reports every one.
     */
    private fun validateSolver(
        solver: SolverSpec,
        problem: OptimizationProblemSpec,
        evaluation: EvaluationSpec,
        builder: RunConfigurationValidator.ValidationResultBuilder
    ) {
        val context = OptimizationCheckContext(problem, evaluation, builder)
        context.atLeastOne(solver.maxIterations, "maxIterations")
        context.range(
            solver.streamNum >= 0, "streamNum",
            "streamNum must be at least 0; it is ${solver.streamNum}."
        )
        solver.randomRestart?.let { restart ->
            context.atLeastOne(restart.maxNumRestarts, "randomRestart.maxNumRestarts")
            context.atLeastOne(restart.concurrentRestarts, "randomRestart.concurrentRestarts")
            context.atLeastOne(restart.substreamBlockSize, "randomRestart.substreamBlockSize")
            restart.confirmation?.let { checkConfirmation(it, context) }
            // KSLCore reads these options only when restarts run concurrently.
            if (restart.concurrentRestarts == 1) {
                if (restart.substreamBlockSize != ConcurrentRunOptions.DEFAULT_SUBSTREAM_BLOCK_SIZE) {
                    context.error(
                        "randomRestart.substreamBlockSize", "CONCURRENT_OPTIONS_REQUIRE_CONCURRENT_RESTARTS",
                        "The substream block size applies only to concurrent restarts; set concurrentRestarts " +
                            "above 1 or remove it."
                    )
                }
                if (restart.confirmation != null) {
                    context.error(
                        "randomRestart.confirmation", "CONCURRENT_OPTIONS_REQUIRE_CONCURRENT_RESTARTS",
                        "Confirmation applies only to concurrent restarts; set concurrentRestarts above 1 or " +
                            "remove it."
                    )
                }
            }
        }
        SolverRegistry.entryFor(solver).check(solver, context)
        validateAlgorithmRequirement(solver, problem, builder)
        validateConcurrentRestarts(solver, evaluation, builder)
    }

    /**
     * Asks KSLCore whether the algorithm can solve the problem, against the problem definition the solver
     * factory would build. When the problem section cannot be built its own errors are reported elsewhere,
     * and this check is skipped.
     */
    private fun validateAlgorithmRequirement(
        solver: SolverSpec,
        problem: OptimizationProblemSpec,
        builder: RunConfigurationValidator.ValidationResultBuilder
    ) {
        val definition = runCatching { problem.toProblemDefinition() }.getOrNull() ?: return
        val message = solver.algorithm.problemRequirementMessage(definition) ?: return
        builder.error(
            path = "problem.inputs",
            code = "ALGORITHM_REQUIRES_INTEGER_ORDERED",
            message = message
        )
    }

    /**
     * Concurrent restarts spend the cores at the restart level, so KSLCore refuses them together with
     * parallel evaluation; `ParallelEvaluationOptions.canCombineWithConcurrentRestarts` gives its rule.
     */
    private fun validateConcurrentRestarts(
        solver: SolverSpec,
        evaluation: EvaluationSpec,
        builder: RunConfigurationValidator.ValidationResultBuilder
    ) {
        val restart = solver.randomRestart ?: return
        val options = OptimizationSolverFactory.makeParallelOptions(evaluation)
        if (!options.canCombineWithConcurrentRestarts(restart.concurrentRestarts)) {
            builder.error(
                path = "solver.randomRestart.concurrentRestarts",
                code = "CONCURRENT_RESTARTS_PARALLEL_EVALUATION_CONFLICT",
                message = "Concurrent restarts and parallel evaluation cannot both be enabled; " +
                    "disable one: set Concurrent restarts to 1 (Algorithm step, Random restart " +
                    "panel; TOML key solver.randomRestart.concurrentRestarts), or untick 'Run " +
                    "evaluations in parallel' (Run Setup step, Evaluation settings; TOML key " +
                    "evaluation.parallelEvaluation).  Running the restarts concurrently is itself " +
                    "a way to use several cores."
            )
        }
    }

    // ── Runtime checks ───────────────────────────────────────────────────────

    private fun validateInputsAgainstModel(
        inputs: List<OptimizationInputSpec>,
        model: Model,
        builder: RunConfigurationValidator.ValidationResultBuilder
    ) {
        val modelInputKeys: Set<String> = model.inputKeys().toSet()
        for ((index, input) in inputs.withIndex()) {
            if (input.name !in modelInputKeys) {
                builder.error(
                    path = "problem.inputs[$index].name",
                    code = "INPUT_NOT_ON_MODEL",
                    message = "Decision-variable name '${input.name}' is not a recognized input on model '${model.name}'."
                )
            }
        }
    }

    private fun validateObjectiveResponseAgainstModel(
        objectiveResponseName: String,
        model: Model,
        builder: RunConfigurationValidator.ValidationResultBuilder
    ) {
        if (objectiveResponseName !in model.responseNames) {
            builder.error(
                path = "problem.objectiveResponseName",
                code = "OBJECTIVE_RESPONSE_UNKNOWN",
                message = "Objective response name '$objectiveResponseName' is not a response on model '${model.name}'."
            )
        }
    }

    private fun validateResponseConstraintsAgainstModel(
        constraints: List<ResponseConstraintSpec>,
        model: Model,
        builder: RunConfigurationValidator.ValidationResultBuilder
    ) {
        val modelResponseNames: Set<String> = model.responseNames.toSet()
        for ((index, constraint) in constraints.withIndex()) {
            if (constraint.name !in modelResponseNames) {
                builder.error(
                    path = "problem.responseConstraints[$index].name",
                    code = "RESPONSE_CONSTRAINT_RESPONSE_UNKNOWN",
                    message = "Response-constraint name '${constraint.name}' is not a response on model '${model.name}'."
                )
            }
        }
    }

    private fun validateInputControlConflict(
        config: OptimizationRunConfiguration,
        model: Model,
        builder: RunConfigurationValidator.ValidationResultBuilder
    ) {
        // A baseline control whose key matches a decision-variable name is
        // ambiguous: the optimizer would overwrite the fixed value on every
        // evaluation.  Called only from the validateForRun path with a
        // confirmed non-null problem section.
        val problem = config.problem ?: return
        val controlKeys: Set<String> = collectControlKeys(config)
        if (controlKeys.isEmpty()) return

        val problemInputs = problem.inputs
        for ((index, input) in problemInputs.withIndex()) {
            if (input.name in controlKeys) {
                builder.error(
                    path = "problem.inputs[$index].name",
                    code = "INPUT_CONFLICTS_WITH_CONTROL",
                    message = "Decision-variable name '${input.name}' also appears as a fixed baseline control in model.controls; a name cannot be both a fixed control and an optimizer-controlled decision variable."
                )
            }
        }
    }

    /**
     * Collects every key declared in [OptimizationRunConfiguration.model]'s
     * [ksl.controls.ModelControlsExport], across all three control families.
     */
    private fun collectControlKeys(config: OptimizationRunConfiguration): Set<String> {
        val controls = config.model.controls
        val result = mutableSetOf<String>()
        controls.numericControls.forEach { result.add(it.keyName) }
        controls.stringControls.forEach { result.add(it.keyName) }
        controls.jsonControls.forEach { result.add(it.keyName) }
        return result
    }

    private fun checkConfirmation(confirmation: ConfirmationSpec, context: OptimizationCheckContext) {
        val path = "randomRestart.confirmation"
        context.atLeastOne(confirmation.topK, "$path.topK")
        context.atLeastOne(confirmation.replicationsPerCandidate, "$path.replicationsPerCandidate")
        context.range(
            confirmation.recommendationCILevel > 0.0 && confirmation.recommendationCILevel < 1.0,
            "$path.recommendationCILevel",
            "recommendationCILevel must lie between 0 and 1; it is ${confirmation.recommendationCILevel}."
        )
        val screenK = confirmation.screenK
        val screeningReplications = confirmation.screeningReplications
        if ((screenK == null) != (screeningReplications == null)) {
            context.error(
                "$path.screenK", "CONFIRMATION_SCREENING_INCOMPLETE",
                "screenK and screeningReplications are set together or not at all; screenK is $screenK and " +
                    "screeningReplications is $screeningReplications."
            )
        }
        if (screenK != null) {
            context.range(
                screenK >= confirmation.topK, "$path.screenK",
                "screenK ($screenK) must be at least topK (${confirmation.topK})."
            )
        }
        if (screeningReplications != null) {
            context.range(
                screeningReplications >= 2, "$path.screeningReplications",
                "screeningReplications must be at least 2; it is $screeningReplications."
            )
        }
    }
}
