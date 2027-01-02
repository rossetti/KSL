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

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import ksl.app.animation.layout.validate
import ksl.app.config.RunConfiguration
import ksl.app.document.Decoded
import ksl.app.validation.ValidationResult
import ksl.service.capability.run.RunCompletion
import ksl.service.store.CachedResult
import ksl.service.store.StoredResult
import ksl.service.usage.ToolUsageRecorder

// What the tool files share: the registration wrapper, the schema fragments and the result, error and argument
// helpers more than one capability uses.

/**
 * Registers a tool on the server, annotated with its behaviour, and records each call of it for the usage study
 * (with the default `ToolUsageRecorder.NONE`, as the standalone server and the tests use, it records nothing).
 * Every tool registers through [add].
 */
internal class McpToolAdder(
    private val server: Server,
    private val recorder: ToolUsageRecorder,
    private val session: ksl.service.usage.ToolCallSession?,
) {
    fun add(
        name: String,
        description: String,
        inputSchema: ToolSchema,
        outputSchema: ToolSchema,
        handler: suspend (CallToolRequest) -> CallToolResult,
    ) {
        server.addTool(
            name = name, description = description, inputSchema = inputSchema, outputSchema = outputSchema,
            toolAnnotations = McpToolBehaviour.of(name),
        ) { request ->
            val start = System.currentTimeMillis()
            var ok = false
            var errorClass: String? = null
            var errorSummary: String? = null
            try {
                handler(request).also {
                    ok = it.isError != true
                    if (!ok) errorClass = "INVALID_INPUT" // a tool error result is usually bad input; refined later
                }
            } catch (t: Throwable) {
                errorClass = ksl.service.usage.UsageErrors.classify(t)
                errorSummary = t.message?.take(200)
                throw t
            } finally {
                val a = request.arguments
                recorder.record(
                    name, System.currentTimeMillis() - start, ok,
                    ksl.service.usage.UsageDetails(
                        sessionId = session?.sessionId, client = session?.client?.invoke(),
                        errorClass = errorClass, errorSummary = errorSummary,
                        target = simArg(a, "modelId") ?: simArg(a, "bundleId"),
                        paramsDigest = simParamsDigest(a),
                        intent = simArg(a, "intent"),
                    ),
                )
            }
        }
    }
}

/** A string/number argument value from a tool's JSON arguments, or null (for the usage study). */
internal fun simArg(args: kotlinx.serialization.json.JsonObject?, key: String): String? {
    val p = args?.get(key) as? kotlinx.serialization.json.JsonPrimitive ?: return null
    return if (p is kotlinx.serialization.json.JsonNull) null else p.content
}

/** A compact, PII-free digest of a run's replication controls (e.g. `numberOfReplications=30`). */
internal fun simParamsDigest(args: kotlinx.serialization.json.JsonObject?): String? =
    listOf("numberOfReplications", "lengthOfReplication", "replicationSet")
        .mapNotNull { k -> simArg(args, k)?.let { "$k=$it" } }
        .joinToString(",").ifBlank { null }


internal val modelArgsSchema = ToolSchema(
    properties = buildJsonObject {
        putJsonObject("bundleId") { put("type", "string") }
        putJsonObject("modelId") { put("type", "string") }
    },
    required = listOf("bundleId", "modelId"),
)

/** A config-document scaffold result: the raw document as text (to edit and submit) plus
 *  the same parsed into `structuredContent` for typed access. */
internal fun KslMcpTools.documentResult(
    documentType: String,
    encoded: String,
    inputsExample: JsonObject? = null,
): CallToolResult {
    val parsed = runCatching { json.parseToJsonElement(encoded) }.getOrNull()?.let(::sanitizeNonFinite)
    val structured = buildJsonObject {
        put("documentType", documentType)
        if (parsed is JsonObject) put("document", parsed)
        if (inputsExample != null && inputsExample.isNotEmpty()) {
            put("inputs", sanitizeNonFinite(inputsExample))
        }
    }
    // The text body stays *exactly* the encoded document and nothing else. Callers pipe it straight
    // back into validate_run_config / validate_experiment_config, so it has to parse as JSON on its
    // own -- two tests re-ingest it, and they caught an earlier version of this that appended an
    // explanation after the closing brace. The inputs example therefore lives in structuredContent,
    // where a client can read it without the document ceasing to be a document.
    return result(encoded, structured)
}

/**
 * JSON — and the MCP transport's response serializer — cannot represent the
 * non-finite doubles (±Infinity, NaN) that a model's unbounded `ControlData`
 * bounds carry (a control with no upper limit reports `upperBound = +∞`).
 * Left in `structuredContent`, such a value makes the SDK's stricter
 * serializer throw while writing the reply, so no response is ever sent and
 * the call hangs. Map every non-finite numeric primitive to null — the same
 * "±∞ → null" convention the database-analysis path uses — so the structured
 * payload is always wire-serializable.
 */
internal fun sanitizeNonFinite(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.mapValues { sanitizeNonFinite(it.value) })
    is JsonArray -> JsonArray(element.map(::sanitizeNonFinite))
    is JsonPrimitive ->
        if (!element.isString && element.doubleOrNull?.isFinite() == false) JsonNull else element
}

/** Preview envelope: the canonical document + workload as `structuredContent`, with a
 *  human-readable workload digest in the text so the agent can report the cost before running. */
internal fun previewResult(preview: JsonObject): CallToolResult =
    result(previewSummary(preview), preview)

internal fun previewSummary(preview: JsonObject): String = buildString {
    val type = preview["documentType"]?.jsonPrimitive?.contentOrNull ?: "document"
    appendLine("Preview of $type — workload (not run):")
    preview["workload"]?.jsonObject?.forEach { (k, v) ->
        val rendered = when (v) {
            is JsonArray -> "[${v.size} item(s)]"
            is JsonObject -> "{…}"
            else -> (v as? JsonPrimitive)?.contentOrNull ?: v.toString()
        }
        appendLine("  - $k: $rendered")
    }
}.trimEnd()

/** Validation envelope: a one-line verdict + field-level errors/warnings as `structuredContent`. */
internal fun validationResult(validation: ValidationResult): CallToolResult =
    result(validationSummary(validation), validationStructured(validation))

internal fun validationStructured(validation: ValidationResult): JsonObject =
    buildJsonObject {
        put("valid", validation.isValid)
        putJsonArray("errors") {
            validation.errors.forEach { add(buildJsonObject { put("path", it.path); put("message", it.message); put("code", it.code) }) }
        }
        putJsonArray("warnings") {
            validation.warnings.forEach { add(buildJsonObject { put("path", it.path); put("message", it.message); put("code", it.code) }) }
        }
    }

internal fun validationSummary(validation: ValidationResult): String = buildString {
    if (validation.isValid) {
        append("VALID")
        if (validation.warnings.isEmpty()) append(" — no errors.") else appendLine(" — ${validation.warnings.size} warning(s):")
    } else {
        appendLine("INVALID — ${validation.errors.size} error(s):")
        validation.errors.forEach { appendLine("  - ${it.path}: ${it.message}") }
        if (validation.warnings.isNotEmpty()) appendLine("${validation.warnings.size} warning(s):")
    }
    validation.warnings.forEach { appendLine("  - ${it.path}: ${it.message}") }
}.trimEnd()

/** The card for a blocking run's completion: the stored result, or an error when it did not run. */
internal fun KslMcpTools.completionResult(
    completion: RunCompletion,
    failMessage: String,
    warnings: List<ksl.app.validation.FieldError> = emptyList(),
    invalid: Pair<String, String?> = "configuration" to null,
): CallToolResult = when (completion) {
    is RunCompletion.Ready -> runResult(completion.cached, warnings)
    is RunCompletion.AtCapacity -> toolError("server is at capacity (${completion.limit} concurrent jobs); try again shortly")
    is RunCompletion.Failed -> toolError("$failMessage: ${completion.message}")
    is RunCompletion.Invalid -> invalidDocument(invalid.first, completion.validation, invalid.second)
}

/** The optional `useCache` flag (default true); `false` forces a re-run. */
internal fun useCache(arguments: JsonObject?): Boolean =
    arguments?.get("useCache")?.jsonPrimitive?.booleanOrNull ?: true

/**
 * Extracts the configuration-document text from the `config` argument, which may be
 * either a JSON document object (back-compat) or a string carrying the document as
 * JSON **or TOML** text. The capability service decodes either format, so an agent can pass a `.toml` file's contents verbatim,
 * for example a scenario file saved by the KSL desktop app, without converting it to JSON.
 */
internal fun configDocText(arguments: JsonObject?, docType: String): Pair<String?, CallToolResult?> =
    when (val element = arguments?.get("config")) {
        null -> null to toolError("missing required argument 'config' (a $docType document object, or a JSON/TOML string)")
        is JsonObject -> element.toString() to null
        is JsonPrimitive ->
            if (element.isString) element.content to null
            else null to toolError("'config' must be a $docType document object or a JSON/TOML string")
        else -> null to toolError("'config' must be a $docType document object or a JSON/TOML string")
    }

/**
 * The structured-output envelope for an execution result: the text content is a
 * **complete, presentation-ready summary** (every response with its full
 * statistics, every design point, the optimization best), and
 * [CallToolResult.structuredContent] carries the **full** result payload — so
 * the agent has the exact data without a second `get_result` round-trip and an
 * ad-hoc parse. The projection tools ([getResult] / [getResponse] /
 * [getDesignPoint]) remain for deep drill-down on very large retained results.
 */
internal fun KslMcpTools.runResult(
    stored: StoredResult,
    fromCache: Boolean,
    reused: Int = 0,
    warnings: List<ksl.app.validation.FieldError> = emptyList(),
): CallToolResult {
    val full = runStructured(stored, fromCache, reused, warnings)
    if (full.toString().length <= KslMcpTools.MAX_INLINE_RESULT_CHARS) {
        return result(runSummary(stored, fromCache, warnings), full)
    }
    // Too large to deliver whole: a ten-scenario batch with hundreds of responses is megabytes of
    // statistics, and a reply that size is one the connection does not survive. The outline names every
    // part, links the files, and leaves the statistics to the drill-down tools.
    val outlined = result(outlineSummary(stored, fromCache, warnings), outline(full))
    return outlined.copy(content = outlined.content + artifactLinks(full))
}

/** [full] with every list of statistics replaced by its size, marked `truncated`. */
internal fun outline(full: JsonObject): JsonObject {
    fun counted(o: JsonObject): JsonObject = buildJsonObject {
        o.forEach { (k, v) ->
            when {
                k in KslMcpTools.OUTLINED_LISTS && v is JsonArray -> put("${k}Count", v.size)
                else -> put(k, v)
            }
        }
    }
    val items = full["items"] as? JsonArray
    return buildJsonObject {
        counted(full).forEach { (k, v) -> if (k != "items") put(k, v) }
        if (items != null) put("items", JsonArray(items.map { (it as? JsonObject)?.let(::counted) ?: it }))
        put("truncated", true)
    }
}

/** A resource link to each of a result's artifacts that the server serves at a URL. */
internal fun artifactLinks(full: JsonObject): List<io.modelcontextprotocol.kotlin.sdk.types.ResourceLink> =
    (full["artifacts"] as? JsonArray).orEmpty().mapNotNull { a ->
        val o = a as? JsonObject ?: return@mapNotNull null
        val url = o["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        io.modelcontextprotocol.kotlin.sdk.types.ResourceLink(
            name = o["name"]?.jsonPrimitive?.contentOrNull ?: url,
            uri = url,
            mimeType = o["mediaType"]?.jsonPrimitive?.contentOrNull,
        )
    }

/** The text of an outlined result: what it holds, and how to reach the statistics it leaves out. */
internal fun outlineSummary(
    stored: StoredResult,
    fromCache: Boolean,
    warnings: List<ksl.app.validation.FieldError>,
): String {
    val p = stored.payload.jsonObject
    val items = p["items"] as? JsonArray
    return buildString {
        appendLine("Result ${stored.resultId}${if (fromCache) " (cached)" else ""} — status: ${p.str("type")}")
        if (warnings.isNotEmpty()) {
            appendLine()
            appendLine("${warnings.size} warning(s) — this run did NOT use every value as written:")
            warnings.forEach { appendLine("  - ${it.path}: ${it.message}") }
        }
        appendLine()
        appendLine("The full statistics are too large to return in one reply, so this is the result's outline.")
        if (items != null) {
            appendLine("Batch of ${items.size} design-point/scenario result(s):")
            items.forEachIndexed { i, item ->
                val o = item.jsonObject
                appendLine("  $i. ${o.str("itemName")} — ${(o["responses"] as? JsonArray)?.size ?: 0} response(s)")
            }
            appendLine()
            appendLine(
                "Fetch one design point or scenario with get_design_point(resultId, index), one response with " +
                    "get_response(resultId, name), or rank the scenarios with db_compare."
            )
        } else if (p["iterations"] is JsonArray) {
            val recommended = p["recommended"]?.takeIf { it !is JsonNull } ?: p["best"]
            recommended?.let { appendLine("Recommended solution: $it") }
            appendLine("${(p["iterations"] as JsonArray).size} iteration(s); inspect the search with get_design_point / get_run_events.")
        } else {
            appendLine("${(p["responses"] as? JsonArray)?.size ?: 0} response(s); fetch one with get_response(resultId, name).")
        }
    }.trimEnd()
}

internal fun KslMcpTools.runResult(
    cached: CachedResult,
    warnings: List<ksl.app.validation.FieldError> = emptyList(),
): CallToolResult =
    runResult(cached.stored, cached.fromCache, cached.reusedReplications, warnings)

/**
 * Pre-run validation warnings, in the shape `validate_run_config` already reports them, so a
 * caller reads one form whether it validated first or not.
 *
 * These used to be computed and dropped. A run whose control value was out of bounds completed
 * normally, reported numbers for the clamped setting, and said nothing — and `validate_run_config`
 * is optional, so an agent that skipped it had no way to know. Warnings do not block a run; being
 * invisible is what made them dangerous.
 */
internal fun warningsArray(warnings: List<ksl.app.validation.FieldError>): JsonArray =
    buildJsonArray {
        warnings.forEach {
            add(buildJsonObject { put("path", it.path); put("message", it.message); put("code", it.code) })
        }
    }

/** Full result payload + run metadata as one object (conforms to the run outputSchema). */
internal fun runStructured(
    stored: StoredResult,
    fromCache: Boolean,
    reused: Int,
    warnings: List<ksl.app.validation.FieldError> = emptyList(),
): JsonObject =
    buildJsonObject {
        put("resultId", stored.resultId)
        put("cached", fromCache)
        if (reused > 0) put("reusedReplications", reused)
        if (warnings.isNotEmpty()) put("warnings", warningsArray(warnings))
        // The full payload (type, summary, responses, items, best, iterations, …) wins on key conflicts.
        stored.payload.jsonObject.forEach { (k, v) -> put(k, v) }
    }

/** A complete, lossless human summary of a run / experiment / optimization result. */
internal fun runSummary(
    stored: StoredResult,
    fromCache: Boolean,
    warnings: List<ksl.app.validation.FieldError> = emptyList(),
): String {
    val p = stored.payload.jsonObject
    val type = p["type"]?.jsonPrimitive?.contentOrNull
    return buildString {
        appendLine("Result ${stored.resultId}${if (fromCache) " (cached)" else ""} — status: ${type ?: "unknown"}")
        if (warnings.isNotEmpty()) {
            appendLine()
            appendLine("${warnings.size} warning(s) — this run did NOT use every value as written:")
            warnings.forEach { appendLine("  - ${it.path}: ${it.message}") }
            appendLine()
        }
        when (type) {
            "completed" -> {
                p["summary"]?.jsonObject?.let { s ->
                    appendLine(
                        "Model ${s.str("modelIdentifier")} — replications " +
                            "${s.str("completedReplications")}/${s.str("requestedReplications")} (${s.str("endingStatus")})",
                    )
                }
                appendLine()
                appendLine("| Response | Average | Std Err | 95% CI half-width | Count |")
                appendLine("|---|---|---|---|---|")
                p["responses"]?.jsonArray?.forEach { r ->
                    val o = r.jsonObject
                    appendLine("| ${o.str("name")} | ${o.str("average")} | ${o.str("stdErr")} | ${o.str("halfWidth")} | ${o.str("count")} |")
                }
            }
            "batch" -> {
                val items = p["items"]?.jsonArray ?: JsonArray(emptyList())
                appendLine("Batch of ${items.size} design-point/scenario result(s):")
                items.forEach { item ->
                    val o = item.jsonObject
                    appendLine("- ${o["itemName"]?.jsonPrimitive?.contentOrNull ?: "(item)"}")
                    o["responses"]?.jsonArray?.forEach { r ->
                        appendLine("    ${r.jsonObject.str("name")} = ${r.jsonObject.str("average")}")
                    }
                }
            }
            "optimization" -> {
                p["algorithm"]?.jsonPrimitive?.contentOrNull?.let { appendLine("Algorithm: $it") }
                val recommended = p["recommended"]?.takeIf { it !is JsonNull }
                val interval = p["recommendedInterval"]?.takeIf { it !is JsonNull }?.jsonObject
                if (recommended == null) {
                    // A result stored before the recommended answer was kept: its best observed is the answer.
                    p["best"]?.let { appendLine("Recommended solution: $it") }
                } else {
                    appendLine("Recommended solution: $recommended")
                    interval?.let { appendLine("Confidence interval on its objective: [${it.str("lower")}, ${it.str("upper")}]") }
                    val best = p["best"]
                    val differs = recommended.jsonObject["inputs"] != best?.jsonObject?.get("inputs")
                    if (differs && best != null) {
                        appendLine("The solver recommends a solution other than the best it observed during the search.")
                        appendLine("Best observed: $best")
                    }
                }
                appendLine("Iterations evaluated: ${p["iterations"]?.jsonArray?.size ?: 0}")
            }
            "failed" -> appendLine("Error: ${p.str("message")}")
            "cancelled" -> appendLine("Cancelled: ${p.str("reason")}")
        }
        nextSteps(type).takeIf { it.isNotBlank() }?.let { appendLine(); append(it) }
    }.trimEnd()
}

/** A short "what to do next" line appended to heavy result summaries (signposting) so the
 *  model keeps moving without re-deriving the workflow. The batch line also carries the
 *  database-gate note: headless comparison works, but reports + experiment_regression
 *  need the run's database (enableKSLDatabase). */
internal fun nextSteps(type: String?): String = when (type) {
    "completed" -> "Next steps: compare settings with a scenario batch (run_config) · optimize " +
        "inputs (run_optimization) · drill into one response (get_response)."
    "batch" -> "Next steps: rank the configurations with db_compare (works headless) · if this was " +
        "a designed experiment, find which factors matter with experiment_regression · render a " +
        "report with db_compare_report / db_summary_report. Reports and experiment_regression need " +
        "the run's database — set enableKSLDatabase on the run."
    "optimization" -> "Next steps: refine by tightening the decision-variable bounds or raising " +
        "replicationsPerEvaluation (for R-SPLINE, its growth schedule) · inspect the search with get_design_point / get_run_events."
    else -> ""
}

internal fun JsonObject.str(key: String): String = this[key]?.jsonPrimitive?.contentOrNull ?: ""

/** A p-value cell: the number, or "not available" when the test could not be done (stored as NaN or null). */
internal fun JsonObject.pValueText(key: String): String {
    val v = this[key] as? JsonPrimitive ?: return "not available"
    return if (v is JsonNull || v.doubleOrNull?.isFinite() == false) "not available" else v.content
}

/**
 * One artifact reference as wire JSON. Every tool that reports artifacts goes through here so
 * they cannot drift: `url` was originally added to `get_artifacts` alone, which left
 * `db_compare_report` — the tool most likely to produce something a user wants to OPEN —
 * still handing back a bare filesystem path.
 *
 * `url` is omitted rather than null when the store has no configured base address, so the
 * field is simply absent for an in-process or test store.
 */
internal fun artifactJson(ref: ksl.service.capability.run.dto.ArtifactRef): JsonObject =
    buildJsonObject {
        put("name", ref.name)
        put("mediaType", ref.mediaType)
        put("path", ref.path)
        ref.url?.let { put("url", it) }
    }

/**
 * A document that did not read or did not validate, as the tool's error. The text gives each problem's path,
 * message and code, and, when a key is not a field of the document, points to [template], the tool that writes
 * the document with every field.
 *
 * The validation result (valid, errors, warnings) goes in the structured content only when [structured] is
 * true, which is for the configuration validate tools alone: their output schema is that shape, and every
 * other tool's schema describes its own result, which structured content must match even on an error.
 */
internal fun invalidDocument(
    kind: String,
    validation: ValidationResult,
    template: String? = null,
    structured: Boolean = false,
): CallToolResult {
    val text = buildString {
        append("invalid $kind document: ")
        append(
            validation.errors.joinToString("; ") {
                (if (it.path.isEmpty()) it.message else "${it.path}: ${it.message}") + " (code ${it.code})"
            }
        )
        if (template != null && validation.errors.any { it.code == KslMcpTools.UNKNOWN_KEY }) {
            append(". A key is not a field of this document at that position: start from $template, which writes ")
            append("every field with its default, and edit that.")
            if (kind == "RunConfiguration") {
                append(" A scenario's control and RV overrides can also be given as a flat 'inputs' argument, ")
                append("keyed as describe_model advertises.")
            }
        }
    }
    return CallToolResult(
        content = listOf(TextContent(text)),
        structuredContent = if (structured) sanitizeNonFinite(validationStructured(validation)).jsonObject else null,
        isError = true,
    )
}

/** The tool's answer for [this] read: [onDocument] of the value, or [invalidDocument] when it did not read. */
internal inline fun <T> Decoded<T>.orInvalid(
    kind: String,
    template: String?,
    structured: Boolean = false,
    onDocument: (T) -> CallToolResult,
): CallToolResult = when (this) {
    is Decoded.Invalid -> invalidDocument(kind, validation, template, structured)
    is Decoded.Document -> onDocument(value)
}

internal fun fitResult(cached: CachedResult): CallToolResult =
    result(fitSummary(cached), fitStructured(cached))

/** Full fit payload + metadata as one object (conforms to the fit outputSchema). */
internal fun fitStructured(cached: CachedResult): JsonObject =
    buildJsonObject {
        put("resultId", cached.stored.resultId)
        put("cached", cached.fromCache)
        // The full fit payload (datasetName, kind, fits[...], recommendedFamilyId, …). The payload is
        // stored with explicit nulls, and a field that does not apply to this kind of fit (scoring, and
        // weightedValue on each candidate, for a discrete fit) would otherwise arrive as null where the
        // outputSchema declares an object or a number. Leaving it out is what the schema allows. A discrete
        // candidate with no chi-squared test (too few bins for its parameters) has a NaN p-value, which the
        // reply would turn into null, so it is left out the same way.
        cached.stored.payload.jsonObject.forEach { (k, v) ->
            when {
                v is JsonNull -> {}
                k == "fits" && v is JsonArray -> put(k, JsonArray(v.map { (it as? JsonObject)?.withoutNulls() ?: it }))
                else -> put(k, v)
            }
        }
    }

internal fun JsonObject.withoutNulls(): JsonObject = JsonObject(filterValues {
    it !is JsonNull && !(it is JsonPrimitive && !it.isString && it.doubleOrNull?.isFinite() == false)
})

/**
 * A complete summary of a distribution fit: the recommendation plus the full ranked candidates
 * (by scaled MODA score with goodness-of-fit for a continuous fit, by chi-squared p-value for a
 * discrete one).
 */
internal fun fitSummary(cached: CachedResult): String {
    val p = cached.stored.payload.jsonObject
    // A discrete fit has no MODA scoring: its candidates are ranked by the chi-squared p-value, and
    // the fields that do not apply are stored as explicit nulls, so every read below tolerates one.
    val discrete = p.str("kind") == "DISCRETE"
    return buildString {
        appendLine("Distribution fit ${cached.stored.resultId}${if (cached.fromCache) " (cached)" else ""} — dataset: ${p.str("datasetName")}")
        p["recommendedFamilyId"]?.jsonPrimitive?.contentOrNull?.let {
            appendLine("Recommended: $it (${if (discrete) "best chi-squared p-value" else "top MODA score"})")
        }
        (p["scoring"] as? JsonObject)?.let {
            appendLine("Ranked by MODA (${it.str("rankingMethod")}) over weighted metrics — full scaled-scores matrix via get_fit_scoring.")
        }
        if (discrete) {
            appendLine("Ranked by the chi-squared goodness-of-fit p-value, highest first; a candidate whose test is not available (too few bins for the parameters estimated) is listed last.")
            if (p["recommendedFamilyId"]?.jsonPrimitive?.contentOrNull == null && (p["fits"] as? JsonArray)?.isNotEmpty() == true) {
                appendLine("No candidate could be tested (too few observations for the parameters estimated), so none is recommended.")
            }
        }
        appendLine()
        appendLine("| Rank | Family | MODA score | Avg rank | Parameters | GOF stat | p-value |")
        appendLine("|---|---|---|---|---|---|---|")
        p["fits"]?.jsonArray?.forEach { f ->
            val o = f.jsonObject
            val gof = o["goodnessOfFit"] as? JsonObject
            val params = (o["parameters"] as? JsonObject)?.entries
                ?.joinToString(", ") { "${it.key}=${it.value.jsonPrimitive.contentOrNull}" } ?: ""
            appendLine(
                "| ${o.str("rank")} | ${o.str("familyId")} | ${o.str("weightedValue")} | ${o.str("averageRanking")} | " +
                    "$params | ${gof?.str("chiSquaredStatistic") ?: ""} | ${gof?.pValueText("chiSquaredPValue") ?: ""} |",
            )
        }
        appendLine()
        append(
            "Next steps: render the full report (get_fit_report) · " +
                (if (discrete) "" else "see the MODA scoring matrix (get_fit_scoring) · ") +
                "use the recommended distribution (its family + parameters) as a model input.",
        )
    }.trimEnd()
}

/** The structured-output envelope: complete human summary in text + full data as structuredContent. */
internal fun result(summary: String, structured: JsonObject): CallToolResult =
    // Central wire-safety chokepoint: sanitize here so EVERY tool's structuredContent is valid JSON.
    // A non-finite double (a control's ±∞ bound, a NaN statistic on degenerate data, an unbounded
    // histogram edge) serializes to a bare Infinity/NaN token — invalid JSON — and the SDK's serializer
    // then fails writing the reply, so no response is sent and the call hangs (see sanitizeNonFinite).
    CallToolResult(content = listOf(TextContent(summary)), structuredContent = sanitizeNonFinite(structured).jsonObject)

internal fun text(body: String): CallToolResult =
    CallToolResult(content = listOf(TextContent(body)))

internal fun toolError(message: String): CallToolResult =
    CallToolResult(content = listOf(TextContent(message)), isError = true)

internal fun JsonObject?.string(key: String): String? =
    this?.get(key)?.jsonPrimitive?.contentOrNull

internal fun JsonObject?.int(key: String): Int? =
    this?.get(key)?.jsonPrimitive?.intOrNull

internal fun JsonObject?.double(key: String): Double? =
    this?.get(key)?.jsonPrimitive?.doubleOrNull

// ----- multi-objective decision studies -----
