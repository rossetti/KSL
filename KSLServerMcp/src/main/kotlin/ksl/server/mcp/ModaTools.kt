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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import ksl.app.document.Decoded
import ksl.app.moda.ModaDocument
import ksl.app.moda.toDTO

// The multi-objective decision studies tools: their registration, their handlers and the helpers only they use.

/**
 * Registers the multi-objective decision studies tools: `list_value_functions`, `validate_moda_study`,
 * `run_moda_study`.
 */
internal fun McpToolAdder.registerModaTools(tools: KslMcpTools) {
    // ----- multi-objective decision studies -----

    add(
        name = "list_value_functions",
        description = "The value functions a MODA study may name for turning a raw score into a value in " +
            "[0,1]. Call this before writing a study, so its metrics name functions that exist rather " +
            "than plausible-sounding ones that do not.",
        inputSchema = ToolSchema(properties = buildJsonObject {}, required = emptyList()),
        outputSchema = McpResultSchemas.valueFunctions,
    ) { tools.listValueFunctions() }

    add(
        name = "validate_moda_study",
        description = "Check a MODA study document without running it. structuredContent reports whether " +
            "the study can be run (valid), its problems (errors) and its remarks (warnings), each with the " +
            "path of the part of the document it concerns and a code. A study that is merely unwise still " +
            "reports as valid, with the remarks as warnings.",
        inputSchema = KslMcpServer.configDocumentInputSchema("ModaDocument"),
        outputSchema = McpResultSchemas.modaValidation,
    ) { request -> tools.validateModaStudy(request.arguments) }

    add(
        name = "run_moda_study",
        description = "Run a MODA study: compare alternatives on several weighted metrics at once and " +
            "report which one the study points to, the order behind that, and each metric's contribution. " +
            "Answered in one call because a study over data held in the document finishes in " +
            "milliseconds. Metrics that turned out to separate nothing are flagged, since a metric every " +
            "alternative ties on carries no information and changes no order.",
        inputSchema = KslMcpServer.configDocumentInputSchema("ModaDocument"),
        outputSchema = McpResultSchemas.modaResult,
    ) { request -> tools.runModaStudy(request.arguments) }
}

/**
 * `list_value_functions` — what a study may name for turning scores into
 * values, so an agent can pick from what exists rather than guess at a name
 * and be corrected afterwards.
 */
fun KslMcpTools.listValueFunctions(): CallToolResult {
    val ids = ksl.app.moda.ValueFunctionRegistry.Default.availableIds
    val payload = buildJsonObject {
        putJsonArray("valueFunctionIds") { ids.forEach { add(it) } }
    }
    return result("Value functions a study may name: ${ids.joinToString(", ")}.", payload)
}

/**
 * `validate_moda_study` — checks a study without running it, reporting
 * everything wrong or worth remarking on, each naming the part it concerns.
 */
fun KslMcpTools.validateModaStudy(arguments: JsonObject?): CallToolResult {
    val (text, argErr) = configDocText(arguments, "ModaDocument")
    if (argErr != null) return argErr
    val document = when (val read = modaService.decode(text!!)) {
        is Decoded.Invalid -> return invalidDocument("MODA study", read.validation)
        is Decoded.Document -> read.value
    }
    val validation = modaService.check(document)
    val payload = buildJsonObject {
        put("name", document.name)
        validationStructured(validation).forEach { (key, value) -> put(key, value) }
    }
    val summary = buildString {
        if (validation.isValid) {
            appendLine("Study '${document.name}' can be run.")
        } else {
            appendLine("Study '${document.name}' cannot be run: ${validation.errors.size} problem(s).")
        }
        validation.allIssues.forEach { appendLine("  - [${it.severity}] ${it.path}: ${it.message}") }
    }.trimEnd()
    return result(summary, payload)
}

/**
 * `run_moda_study` — runs a study and returns what it concluded.
 *
 * Answered in one call rather than as a job to poll, because a study over
 * data already in hand finishes in well under a millisecond, so polling
 * would cost an agent more round trips than the work itself takes. The
 * asynchronous form, with progress and cancellation, is on the REST surface
 * where studies may be reading from somewhere slower.
 */
suspend fun KslMcpTools.runModaStudy(arguments: JsonObject?): CallToolResult {
    val (text, argErr) = configDocText(arguments, "ModaDocument")
    if (argErr != null) return argErr
    // A study that does not read or does not pass its checks never becomes a run.
    val document = when (val read = modaService.checkDocument(text!!)) {
        is Decoded.Invalid -> return invalidDocument("MODA study", read.validation)
        is Decoded.Document -> read.value
    }
    return when (val outcome = modaService.submit(document).result.await()) {
        is ksl.app.moda.ModaStudyOutcome.Finished -> when (val run = outcome.run) {
            is ksl.app.moda.ModaRunResult.Completed -> {
                val snapshot = run.snapshot
                val payload = buildJsonObject {
                    put("studyId", outcome.studyId)
                    put("outcome", "COMPLETED")
                    put(
                        "snapshot",
                        json.encodeToJsonElement(
                            ksl.app.moda.ModaSnapshotDTO.serializer(),
                            snapshot.toDTO()
                        )
                    )
                    putJsonArray("warnings") { run.snapshot.warnings.forEach { add(it.message) } }
                }
                val summary = buildString {
                    appendLine("Study '${snapshot.name}' recommends ${snapshot.primaryRecommendation}.")
                    appendLine("Ranked best first: ${snapshot.recommendationOrder.joinToString(" > ")}")
                    snapshot.metrics.forEach { metric ->
                        append("  - ${metric.name}: weight ${metric.weight}")
                        if (metric.hadTiedScores) append(" (every alternative tied on it, so it separates nothing)")
                        appendLine()
                    }
                    if (run.missing.isNotEmpty()) {
                        appendLine("Left out for want of a score: " +
                                run.missing.joinToString(", ") { "${it.alternative} on ${it.metric}" })
                    }
                }.trimEnd()
                result(summary, payload)
            }
            is ksl.app.moda.ModaRunResult.Invalid -> {
                val payload = buildJsonObject {
                    put("studyId", outcome.studyId)
                    put("outcome", "REFUSED")
                    put("validation", validationStructured(run.validation))
                }
                result(
                    buildString {
                        appendLine("Study '${document.name}' was not run:")
                        run.errors.forEach { appendLine("  - ${it.path}: ${it.message}") }
                    }.trimEnd(),
                    payload
                )
            }
        }
        is ksl.app.moda.ModaStudyOutcome.Failed -> toolError("the study stopped: ${outcome.message}")
        is ksl.app.moda.ModaStudyOutcome.Cancelled -> toolError("the study was cancelled: ${outcome.reason}")
    }
}
