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

package ksl.server.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import ksl.app.config.optimization.OptimizationInputSpec
import ksl.app.config.optimization.OptimizationRunConfiguration
import ksl.app.config.optimization.OptimizationRunConfigurationJson
import ksl.service.capability.run.RunWork
import ksl.service.preview.DocumentPreview
import ksl.service.capability.run.OptimizationAlgorithms
import ksl.simopt.solvers.SolverAlgorithm
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.putJsonArray

// The optimization tools: their registration, their handlers and the helpers only they use.

/**
 * Registers the optimization tools: `run_optimization`, `run_optimization_config`, `optimization_template`,
 * `validate_optimization_config`, `preview_optimization_config`.
 */
internal fun McpToolAdder.registerOptimizationTools(tools: KslMcpTools) {
    add(
        name = "run_optimization",
        description = "Run a simulation-optimization over a bundled model: minimize/maximize a response " +
            "over numeric decision variables with one algorithm's default settings. `algorithm` is one of " +
            "$ALGORITHM_LABELS (default stochasticHillClimbing). R-SPLINE takes its replications from its " +
            "growth schedule, not replicationsPerEvaluation. R-SPLINE and ISC need integer-ordered inputs " +
            "(granularity 1); other inputs get the validator's error. Returns structuredContent " +
            "with the recommended solution, the best observed and the iteration trace. When reporting, give " +
            "the recommended decision-variable values and objective (with its interval when there is one), " +
            "say so when it differs from the best observed, the iterations evaluated, and the direction. " +
            "For full control (the solver family, cooling schedules, penalties, stopping rules), author an " +
            "OptimizationRunConfiguration for run_optimization_config; optimization_template scaffolds one.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("bundleId") { put("type", "string") }
                putJsonObject("modelId") { put("type", "string") }
                putJsonObject("objectiveResponse") {
                    put("type", "string")
                    put("description", "The model response to optimize.")
                }
                putJsonObject("inputs") {
                    put("type", "array")
                    put("description", "Decision variables: {name, lowerBound, upperBound, granularity}.")
                    putJsonObject("items") {
                        put("type", "object")
                        putJsonObject("properties") {
                            putJsonObject("name") { put("type", "string") }
                            putJsonObject("lowerBound") { put("type", "number") }
                            putJsonObject("upperBound") { put("type", "number") }
                            putJsonObject("granularity") { put("type", "number") }
                        }
                    }
                }
                algorithmProperty()
                putJsonObject("maxIterations") { put("type", "integer") }
                putJsonObject("replicationsPerEvaluation") { put("type", "integer") }
                putJsonObject("maximize") { put("type", "boolean") }
            },
            required = listOf("bundleId", "modelId", "objectiveResponse", "inputs"),
        ),
        outputSchema = McpResultSchemas.run,
    ) { request -> tools.runOptimization(request.arguments) }

    add(
        name = "run_optimization_config",
        description = "Run a complete OptimizationRunConfiguration document as authored, validated first. " +
            "Returns structuredContent with the recommended solution, the best observed and the iteration " +
            "trace; report the recommended inputs and objective (with its interval when there is one), say " +
            "so when it differs from the best observed, and give the iteration count.",
        inputSchema = KslMcpServer.configDocumentInputSchema("OptimizationRunConfiguration"),
        outputSchema = McpResultSchemas.run,
    ) { request -> tools.runOptimizationConfig(request.arguments) }

    add(
        name = "optimization_template",
        description = "Get a ready-to-edit OptimizationRunConfiguration document scaffold for a model " +
            "(a placeholder single decision variable over its first numeric control, minimizing its " +
            "first response). `algorithm` is one of $ALGORITHM_LABELS (default stochasticHillClimbing); " +
            "the document holds every setting of that algorithm at its default. The bounds are a finite " +
            "placeholder: edit them, the objective, the solver, and the budget, then submit to " +
            "run_optimization_config. The text is the document; structuredContent.document is the same parsed.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("bundleId") { put("type", "string") }
                putJsonObject("modelId") { put("type", "string") }
                algorithmProperty()
            },
            required = listOf("bundleId", "modelId"),
        ),
        outputSchema = McpResultSchemas.document,
    ) { request -> tools.optimizationTemplate(request.arguments) }

    add(
        name = "validate_optimization_config",
        description = "Validate an OptimizationRunConfiguration document without running it. Returns " +
            "structuredContent {valid, errors[], warnings[]}. Report the verdict: state VALID, or list " +
            "EVERY error with its field path; never silently pass.",
        inputSchema = KslMcpServer.configDocumentInputSchema("OptimizationRunConfiguration"),
        outputSchema = McpResultSchemas.validation,
    ) { request -> tools.validateOptimization(request.arguments) }

    add(
        name = "preview_optimization_config",
        description = "Preview an OptimizationRunConfiguration: structuredContent with the canonical " +
            "document and its cost — solver, max iterations, replications per evaluation, decision " +
            "variables, and a lower-bound replication estimate. Report the cost before running.",
        inputSchema = KslMcpServer.configDocumentInputSchema("OptimizationRunConfiguration"),
        outputSchema = McpResultSchemas.preview,
    ) { request -> tools.previewOptimization(request.arguments) }
}

/** `validate_optimization_config` — validates an OptimizationRunConfiguration without running. */
fun KslMcpTools.validateOptimization(arguments: JsonObject?): CallToolResult {
    val (text, argErr) = configDocText(arguments, "OptimizationRunConfiguration")
    if (argErr != null) return argErr
    return runApp.validateOptimizationDocument(text!!)
        .orInvalid("OptimizationRunConfiguration", "optimization_template", structured = true) { validationResult(it) }
}

// ----- preview: canonical echo + workload/cost -----

/** `preview_optimization_config` — the canonical document + its iteration/replication budget. */
fun KslMcpTools.previewOptimization(arguments: JsonObject?): CallToolResult {
    val (text, argErr) = configDocText(arguments, "OptimizationRunConfiguration")
    if (argErr != null) return argErr
    return DocumentPreview.optimization(text!!)
        .orInvalid("OptimizationRunConfiguration", "optimization_template") { previewResult(it) }
}

/**
 * `run_optimization_config` — the document-centric path for optimization:
 * runs a complete `OptimizationRunConfiguration` document as authored,
 * validated first.
 */
suspend fun KslMcpTools.runOptimizationConfig(arguments: JsonObject?): CallToolResult {
    val (text, argErr) = configDocText(arguments, "OptimizationRunConfiguration")
    if (argErr != null) return argErr
    return completionResult(
        runApp.runOptimizationDocument(text!!, useCache(arguments)),
        "optimization failed",
        invalid = "OptimizationRunConfiguration" to "optimization_template",
    )
}

/**
 * `run_optimization`: runs a simulation-optimization over a bundled model with the default settings of the
 * algorithm `algorithm` names (stochastic hill climbing when it names none), and returns the recommended
 * solution, the best observed and the iteration history. `inputs` are decision variables
 * `{name, lowerBound, upperBound, granularity}`; discover valid control keys and response names first via
 * `describe_model`.
 */
suspend fun KslMcpTools.runOptimization(arguments: JsonObject?): CallToolResult {
    val bundleId = arguments.string("bundleId") ?: return toolError("missing required argument 'bundleId'")
    val modelId = arguments.string("modelId") ?: return toolError("missing required argument 'modelId'")
    if (registry.listModels(bundleId).none { it == modelId }) {
        return toolError("no model '$modelId' in bundle '$bundleId'")
    }
    val objective = arguments.string("objectiveResponse")
        ?: return toolError("missing required argument 'objectiveResponse'")
    val inputsArray = arguments?.get("inputs") as? JsonArray
        ?: return toolError("missing required argument 'inputs' (an array of decision variables)")
    val inputs = try {
        inputsArray.map { json.decodeFromJsonElement(OptimizationInputSpec.serializer(), it) }
    } catch (e: Exception) {
        return toolError("invalid 'inputs': ${e.message}")
    }
    if (inputs.isEmpty()) return toolError("'inputs' must list at least one decision variable")
    val algorithm = algorithmArgument(arguments) ?: return unknownAlgorithm(arguments)

    val config = runService.optimizationRunConfig(
        modelId = modelId,
        objectiveResponse = objective,
        inputs = inputs,
        maxIterations = arguments.int("maxIterations") ?: 20,
        replicationsPerEvaluation = arguments.int("replicationsPerEvaluation") ?: 10,
        maximize = arguments?.get("maximize")?.jsonPrimitive?.booleanOrNull ?: false,
        algorithm = algorithm,
    )
    return completionResult(runApp.run(RunWork.Optimization(config), useCache(arguments)), "optimization failed")
}

/**
 * `optimization_template` — a ready-to-edit `OptimizationRunConfiguration` scaffold: a
 * placeholder single-decision-variable problem over the model's first numeric control,
 * minimizing its first response with stochastic hill climbing. The bounds are a **finite
 * placeholder** (`[value, value+1]`) because `OptimizationInputSpec` forbids the ±infinity
 * a control's default bounds carry — edit them to the real search range. Submit to
 * `run_optimization_config`.
 */
fun KslMcpTools.optimizationTemplate(arguments: JsonObject?): CallToolResult {
    val bundleId = arguments.string("bundleId") ?: return toolError("missing required argument 'bundleId'")
    val modelId = arguments.string("modelId") ?: return toolError("missing required argument 'modelId'")
    val descriptor = registry.describeModel(bundleId, modelId)
        ?: return toolError("no model '$modelId' in bundle '$bundleId'")
    val control = descriptor.controls.numericControls.firstOrNull()
        ?: return toolError("model '$modelId' has no numeric controls to optimize over; optimization needs a decision variable")
    val objective = descriptor.responseNames.firstOrNull()
        ?: return toolError("model '$modelId' has no responses to use as the optimization objective")
    val base = control.value.takeIf { it.isFinite() } ?: 0.0
    val algorithm = algorithmArgument(arguments) ?: return unknownAlgorithm(arguments)
    return try {
        val input = OptimizationInputSpec(name = control.keyName, lowerBound = base, upperBound = base + 1.0, granularity = 1.0)
        val config = runService.optimizationRunConfig(
            modelId = modelId,
            objectiveResponse = objective,
            inputs = listOf(input),
            maxIterations = 50,
            replicationsPerEvaluation = 20,
            algorithm = algorithm,
        )
        documentResult("OptimizationRunConfiguration", OptimizationRunConfigurationJson.encode(config))
    } catch (e: Exception) {
        toolError(e.message ?: "cannot scaffold an optimization for '$modelId'")
    }
}

/** The solver `type` labels the suite offers, as the tool descriptions list them. */
private val ALGORITHM_LABELS: String = OptimizationAlgorithms.labels.joinToString(", ")

private fun JsonObjectBuilder.algorithmProperty() = putJsonObject("algorithm") {
    put("type", "string")
    putJsonArray("enum") { OptimizationAlgorithms.labels.forEach { add(it) } }
    put("description", "The algorithm, as a document's solver type names it. Default: stochasticHillClimbing.")
}

/** The algorithm the arguments name, hill climbing when they name none, or null when the name is unknown. */
private fun algorithmArgument(arguments: JsonObject?): SolverAlgorithm? {
    val label = arguments.string("algorithm") ?: return SolverAlgorithm.STOCHASTIC_HILL_CLIMBING
    return OptimizationAlgorithms.forLabel(label)
}

private fun unknownAlgorithm(arguments: JsonObject?): CallToolResult =
    toolError(OptimizationAlgorithms.unknown(arguments.string("algorithm") ?: ""))
