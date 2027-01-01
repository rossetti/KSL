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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import ksl.app.config.experiment.ExperimentConfiguration
import ksl.service.capability.results.ResultRead
import ksl.service.store.CachedResult
import ksl.service.store.ResultKind

// The results and databases tools: their registration, their handlers and the helpers only they use.

/**
 * Registers the results and databases tools: `get_result`, `list_responses`, `get_response`, `get_artifacts`,
 * `list_results`, `get_artifact`, `db_open_external`, `db_status`, `db_experiments`, `db_summary`, `db_compare`,
 * `db_views`, `db_view`, `db_compare_report`, `db_export`, `db_summary_report`, `experiment_regression`,
 * `get_design_point`.
 */
internal fun McpToolAdder.registerResultTools(tools: KslMcpTools) {
    val resultIdOnly = ToolSchema(
        properties = buildJsonObject { putJsonObject("resultId") { put("type", "string") } },
        required = listOf("resultId"),
    )

    add(
        name = "get_result",
        description = "Fetch a retained result by resultId (no re-run), projected back through the SAME " +
            "envelope its run/fit tool used: structuredContent with the full result plus a complete " +
            "summary. Report it exactly as you would the original run or fit.",
        inputSchema = resultIdOnly,
        outputSchema = McpResultSchemas.projection,
    ) { request -> tools.getResult(request.arguments) }

    add(
        name = "list_responses",
        description = "List the response names available in a retained result (structuredContent " +
            "{responses:[...]}); present the full list, don't truncate.",
        inputSchema = resultIdOnly,
        outputSchema = McpResultSchemas.responseNames,
    ) { request -> tools.listResponses(request.arguments) }

    add(
        name = "get_response",
        description = "Get one response's statistics from a retained result, by name. Returns " +
            "structuredContent with the response object; report its average, standard error, and 95% CI " +
            "half-width.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("resultId") { put("type", "string") }
                putJsonObject("name") { put("type", "string") }
            },
            required = listOf("resultId", "name"),
        ),
        outputSchema = McpResultSchemas.response,
    ) { request -> tools.getResponse(request.arguments) }

    add(
        name = "get_artifacts",
        description = "List the rendered artifacts (reports, plot images, exports) retained for a result " +
            "(structuredContent {artifacts:[{name, mediaType, path, url}]}). Present the full list with " +
            "each url, so the user can open them; fetch one with get_artifact.",
        inputSchema = resultIdOnly,
        outputSchema = McpResultSchemas.artifacts,
    ) { request -> tools.getArtifacts(request.arguments) }

    add(
        name = "list_results",
        description = "List every result the server has retained (its runs, experiments, optimizations, " +
            "and fits) with its id, kind, and artifact names — so you can find and fetch earlier work in a " +
            "new session. Fetch one with get_result / get_artifact, or analyze its database with the db_* tools.",
        inputSchema = ToolSchema(properties = buildJsonObject {}, required = emptyList()),
        outputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("results") { put("type", "array"); put("description", "{resultId, kind, artifacts:[name]}.") }
            },
            required = listOf("results"),
        ),
    ) { request -> tools.listResults(request.arguments) }

    add(
        name = "get_artifact",
        description = "Fetch one artifact by name. Text artifacts (HTML/Markdown/text/CSV/JSON/SVG) come " +
            "back inline as the text content; structuredContent carries {name, mediaType, path, url, " +
            "content?}. Give the user the url — a rendered report is meant to be opened, and the path " +
            "only works on the server's own machine. (If the server is token-gated, the url needs the " +
            "same Authorization header as every other request.)",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("resultId") { put("type", "string") }
                putJsonObject("name") { put("type", "string") }
            },
            required = listOf("resultId", "name"),
        ),
        outputSchema = McpResultSchemas.artifact,
    ) { request -> tools.getArtifact(request.arguments) }

    add(
        name = "db_open_external",
        description = "Open a pre-existing KSL database the server did not produce — a SQLite .db file, an H2 " +
            ".mv.db file, or an embedded Derby directory, or a directory holding a SQLite or H2 file — so the db_* " +
            "tools can analyze it. Opening validates the KSL schema (a non-KSL file is refused). Returns structuredContent {resultId, path, experiments}; pass the " +
            "resultId to db_status / db_experiments / db_summary / db_compare / db_view like any other result.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("path") {
                    put("type", "string")
                    put("description", "Filesystem path to the KSL database (a SQLite .db file, an H2 .mv.db file, or an embedded Derby directory), or to a directory holding a SQLite or H2 file.")
                }
            },
            required = listOf("path"),
        ),
        outputSchema = McpResultSchemas.externalDb,
    ) { request -> tools.dbOpenExternal(request.arguments) }

    add(
        name = "db_status",
        description = "Report whether a result has an analyzable KSL database (structuredContent " +
            "{present, experimentCount, message}). A run produces one only when it enabled the database " +
            "option; when absent, the message tells the user how to re-run. Always succeeds.",
        inputSchema = resultIdOnly,
        outputSchema = McpResultSchemas.dbStatus,
    ) { request -> tools.dbStatus(request.arguments) }

    add(
        name = "db_experiments",
        description = "List the experiments recorded in a result's database (structuredContent " +
            "{experiments:[{name, modelIdentifier, numReplications, responses}]}). Returns guidance when " +
            "the result has no database.",
        inputSchema = resultIdOnly,
        outputSchema = McpResultSchemas.dbExperiments,
    ) { request -> tools.dbExperiments(request.arguments) }

    add(
        name = "db_summary",
        description = "Across-replication summary statistics for one experiment in a result's database, " +
            "as JSON in structuredContent.summary (average, std error, CI half-width, count, min/max per " +
            "response). Guidance when there is no database.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("resultId") { put("type", "string") }
                putJsonObject("experimentName") { put("type", "string") }
            },
            required = listOf("resultId", "experimentName"),
        ),
        outputSchema = McpResultSchemas.dbJson,
    ) { request -> tools.dbSummary(request.arguments) }

    add(
        name = "db_compare",
        description = "Multiple-comparison (MCB) analysis of a response across the database's experiments, " +
            "as JSON in structuredContent.comparison {response, delta, level, results, intervals, screening}. " +
            "Needs >=2 experiments recording the response with equal replication counts; otherwise returns a " +
            "clear precondition message. Guidance when there is no database.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("resultId") { put("type", "string") }
                putJsonObject("responseName") { put("type", "string") }
                putJsonObject("experiments") { put("type", "array"); putJsonObject("items") { put("type", "string") } }
                putJsonObject("delta") { put("type", "number") }
                putJsonObject("level") { put("type", "number") }
            },
            required = listOf("resultId", "responseName"),
        ),
        outputSchema = McpResultSchemas.dbJson,
    ) { request -> tools.dbCompare(request.arguments) }

    add(
        name = "db_views",
        description = "List the statistical DataFrame views available for a result's database " +
            "(structuredContent {views:[...]}): across-replication, within-replication, time-series " +
            "(across-rep per-period summary), histograms, frequencies, batch-statistics, and more. " +
            "Fetch one with db_view.",
        inputSchema = resultIdOnly,
        outputSchema = McpResultSchemas.dbViews,
    ) { request -> tools.dbViews(request.arguments) }

    add(
        name = "db_view",
        description = "Fetch one named statistical view as JSON in structuredContent.view, a row-capped " +
            "envelope {view, total, returned, truncated, rows}. Optional 'experiment' filter and 'limit'. " +
            "For whole-table bulk use db_export instead.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("resultId") { put("type", "string") }
                putJsonObject("view") { put("type", "string") }
                putJsonObject("experiment") { put("type", "string") }
                putJsonObject("limit") { put("type", "integer") }
            },
            required = listOf("resultId", "view"),
        ),
        outputSchema = McpResultSchemas.dbJson,
    ) { request -> tools.dbView(request.arguments) }

    add(
        name = "db_compare_report",
        description = "Render a multiple-comparison (MCB) report — intervals plus confidence-interval and " +
            "box plots — as a downloadable artifact (structuredContent {artifacts:[...]}; fetch with " +
            "get_artifact). Same preconditions as db_compare. Optional 'formats' (HTML default), and " +
            "optional 'direction' — MIN when smaller is better (a time in system, a cost), MAX when " +
            "larger is better (a throughput, a fill rate), BOTH (the default) to render both halves " +
            "and choose yourself.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("resultId") { put("type", "string") }
                putJsonObject("responseName") { put("type", "string") }
                putJsonObject("experiments") { put("type", "array"); putJsonObject("items") { put("type", "string") } }
                putJsonObject("delta") { put("type", "number") }
                putJsonObject("level") { put("type", "number") }
                putJsonObject("formats") { put("type", "array"); putJsonObject("items") { put("type", "string") } }
                putJsonObject("direction") {
                    put("type", "string")
                    putJsonArray("enum") { add("MIN"); add("MAX"); add("BOTH") }
                    put(
                        "description",
                        "MIN when smaller is better, MAX when larger is better, BOTH to render both " +
                            "(default). Naming it saves reading the wrong half of the report.",
                    )
                }
            },
            required = listOf("resultId", "responseName"),
        ),
        outputSchema = McpResultSchemas.artifacts,
    ) { request -> tools.dbCompareReport(request.arguments) }

    add(
        name = "db_export",
        description = "Export the result's database tables as downloadable artifacts: 'format' CSV (one file " +
            "per table) or EXCEL (a single workbook). Returns structuredContent {artifacts:[...]}; fetch with " +
            "get_artifact.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("resultId") { put("type", "string") }
                putJsonObject("format") { put("type", "string"); put("description", "CSV or EXCEL (default CSV).") }
            },
            required = listOf("resultId"),
        ),
        outputSchema = McpResultSchemas.artifacts,
    ) { request -> tools.dbExport(request.arguments) }

    add(
        name = "db_summary_report",
        description = "Render a single-experiment summary report — across-replication statistics plus " +
            "embedded histograms and frequency distributions — as a downloadable artifact " +
            "(structuredContent {artifacts:[...]}; fetch with get_artifact). Optional 'level', 'showPlots', " +
            "'formats' (HTML default).",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("resultId") { put("type", "string") }
                putJsonObject("experimentName") { put("type", "string") }
                putJsonObject("level") { put("type", "number") }
                putJsonObject("showPlots") { put("type", "boolean") }
                putJsonObject("formats") { put("type", "array"); putJsonObject("items") { put("type", "string") } }
            },
            required = listOf("resultId", "experimentName"),
        ),
        outputSchema = McpResultSchemas.artifacts,
    ) { request -> tools.dbSummaryReport(request.arguments) }

    add(
        name = "experiment_regression",
        description = "Fit a factor-effects regression — main effects plus optional interactions, with " +
            "ANOVA, coefficients, p-values and R² — to a designed experiment that was run with the " +
            "database enabled (run_experiment enableKSLDatabase=true, or an ExperimentConfiguration whose " +
            "OutputConfig sets enableKSLDatabase). Answers \"which factors matter, and by how much\" " +
            "(distinct from db_summary_report's per-point means). Renders a downloadable HTML report " +
            "(structuredContent {artifacts:[...]}; fetch with get_artifact). 'effects' are the control keys " +
            "to regress on; 'interactions' are '*'-joined products like \"A*B\"; 'coded' (default true) uses " +
            "±1-coded factor levels. Without a database it guides you to re-run with one enabled.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("resultId") { put("type", "string") }
                putJsonObject("responseName") { put("type", "string") }
                putJsonObject("effects") {
                    put("type", "array")
                    put("description", "Control keys to regress on (the experiment's factors).")
                    putJsonObject("items") { put("type", "string") }
                }
                putJsonObject("interactions") {
                    put("type", "array")
                    put("description", "Optional interaction terms as '*'-joined products of effects, e.g. \"A*B\".")
                    putJsonObject("items") { put("type", "string") }
                }
                putJsonObject("coded") { put("type", "boolean") }
                putJsonObject("level") { put("type", "number") }
            },
            required = listOf("resultId", "responseName", "effects"),
        ),
        outputSchema = McpResultSchemas.artifacts,
    ) { request -> tools.experimentRegression(request.arguments) }

    add(
        name = "get_design_point",
        description = "Get one scenario/design-point result from a retained batch result, by index. " +
            "Returns structuredContent with the design point (its factor settings and per-response " +
            "statistics); report every response, not just the objective.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("resultId") { put("type", "string") }
                putJsonObject("index") { put("type", "integer") }
            },
            required = listOf("resultId", "index"),
        ),
        outputSchema = McpResultSchemas.projection,
    ) { request -> tools.getDesignPoint(request.arguments) }
}

/** `get_result` — the full retained result by id (no re-run). Projected back through
 *  the SAME envelope the run/fit tools use, so the agent gets the complete summary +
 *  structuredContent it would have on the original call. */
fun KslMcpTools.getResult(arguments: JsonObject?): CallToolResult {
    val id = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val stored = results.stored(id) ?: return toolError("no retained result '$id'")
    return when (stored.kind) {
        ResultKind.FIT -> fitResult(CachedResult(stored, fromCache = true))
        else -> runResult(stored, fromCache = true)
    }
}

/** `list_responses` — the response names available in a retained result. */
fun KslMcpTools.listResponses(arguments: JsonObject?): CallToolResult {
    val id = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val names = when (val read = results.responseNames(id)) {
        is ResultRead.Found -> read.value
        is ResultRead.Missing -> return toolError(read.message)
    }
    val payload = buildJsonObject { putJsonArray("responses") { names.forEach { add(it) } } }
    val summary = if (names.isEmpty()) {
        "No responses in result '$id'."
    } else {
        "${names.size} response(s): ${names.joinToString(", ")}"
    }
    return result(summary, payload)
}

/** `get_artifacts` — the rendered artifacts (reports, plot images, exports) retained for a result. */
fun KslMcpTools.getArtifacts(arguments: JsonObject?): CallToolResult {
    val resultId = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val refs = artifactStore.list(resultId)
    val structured = buildJsonObject { putJsonArray("artifacts") { refs.forEach { add(artifactJson(it)) } } }
    val summary = if (refs.isEmpty()) {
        "No artifacts for result '$resultId'."
    } else {
        buildString {
            appendLine("${refs.size} artifact(s) for $resultId:")
            // Lead with the URL when there is one: it is the part worth handing to the user.
            refs.forEach { appendLine("  - ${it.name} (${it.mediaType})" + (it.url?.let { u -> " -> $u" } ?: "")) }
        }.trimEnd()
    }
    return result(summary, structured)
}

// ─── document persistence (save/reload authored configs + layouts) + result discovery ───

/** `list_results` — every retained result the server produced (id, kind, outcome, artifacts), so a returning
 *  user can find and fetch their runs / reports / databases / traces / images. */
fun KslMcpTools.listResults(arguments: JsonObject?): CallToolResult {
    data class Row(val id: String, val kind: String, val outcome: String, val artifacts: List<String>)
    // A retained failure is reviewable here but was never served as a cache hit.
    val rows = results.results().map { Row(it.resultId, it.kind.name, if (it.succeeded) "ok" else "failed", it.artifacts) }
    val structured = buildJsonObject {
        putJsonArray("results") {
            rows.forEach { row ->
                add(buildJsonObject {
                    put("resultId", row.id); put("kind", row.kind); put("outcome", row.outcome)
                    putJsonArray("artifacts") { row.artifacts.forEach { add(it) } }
                })
            }
        }
    }
    val summary = if (rows.isEmpty()) "No retained results yet." else buildString {
        appendLine("${rows.size} retained result(s):")
        rows.forEach { row ->
            val failedTag = if (row.outcome == "failed") " (failed)" else ""
            appendLine("  - ${row.id} [${row.kind}]$failedTag${if (row.artifacts.isNotEmpty()) " — ${row.artifacts.joinToString(", ")}" else ""}")
        }
        append("Fetch one with get_result(resultId) / get_artifact(resultId, name), or analyze a database with the db_* tools.")
    }.trimEnd()
    return result(summary, structured)
}

/**
 * `get_artifact` — one artifact by name. Text artifacts (HTML/Markdown/text/
 * CSV/JSON/SVG) are returned inline as the text content; every artifact also
 * carries the on-disk `path` (usable by an agent on this machine) and, when
 * the server knows its own address, an openable `url` to hand to the user.
 */
fun KslMcpTools.getArtifact(arguments: JsonObject?): CallToolResult {
    val resultId = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val name = arguments.string("name") ?: return toolError("missing required argument 'name'")
    val file = artifactStore.resolve(resultId, name)
        ?: return toolError("no artifact '$name' for result '$resultId'")
    val ref = artifactStore.list(resultId).firstOrNull { it.name == name }
    val mediaType = ref?.mediaType ?: "application/octet-stream"
    val isText = mediaType.startsWith("text/") || mediaType == "application/json" || mediaType == "image/svg+xml"
    val content = if (isText) runCatching { java.nio.file.Files.readString(file) }.getOrNull() else null
    val structured = buildJsonObject {
        put("name", name)
        put("mediaType", mediaType)
        put("path", file.toString())
        ref?.url?.let { put("url", it) }
        if (content != null) put("content", content)
    }
    // Even when the content is returned inline, name the link — the user usually wants to open
    // the rendered report, not read its markup.
    val location = ref?.url?.let { "Open it at: $it" } ?: "It is at: $file"
    val summary = content?.let { "$it\n\n$location" } ?: "Artifact '$name' ($mediaType). $location"
    return result(summary, structured)
}

/**
 * The requested report formats, or an error naming a value that is not one.
 *
 * This used to be two `mapNotNull` calls, so `"PDF"` simply vanished: the tool answered with the
 * formats it *could* make, advertised a `.pdf` URL that 404s, and said nothing about the one it had
 * dropped. A caller asking for PDF wants to know it is not coming, and a dead link is the worst way
 * to find out. `ReportFormat` is the whole of what is supported — HTML, MARKDOWN, TEXT.
 *
 * @return the parsed set (defaulting to HTML when none is named), or a failure to return verbatim
 */
private fun reportFormats(arguments: JsonObject?): Pair<Set<ksl.app.config.ReportFormat>?, CallToolResult?> {
    val named = (arguments?.get("formats") as? JsonArray)
        ?.mapNotNull { it.jsonPrimitive.contentOrNull }
        ?: return setOf(ksl.app.config.ReportFormat.HTML) to null
    val valid = ksl.app.config.ReportFormat.entries
    val unknown = named.filterNot { s -> valid.any { it.name.equals(s, ignoreCase = true) } }
    if (unknown.isNotEmpty()) {
        return null to toolError(
            "unsupported report format(s) " + unknown.joinToString(", ") { "'" + it + "'" } +
                "; valid formats are " + valid.joinToString(", ") { it.name },
        )
    }
    val parsed = named.mapNotNull { s -> valid.firstOrNull { it.name.equals(s, ignoreCase = true) } }.toSet()
    return parsed.ifEmpty { setOf(ksl.app.config.ReportFormat.HTML) } to null
}

/**
 * The "this result has no database" answer, distinguishing it from "there is no such result".
 *
 * Those were the same answer — a bare `present: false` — and the guidance that came with it was
 * actively wrong for the second case: it told the caller to re-run with the database enabled when
 * the real problem was a bad id, so a typo sent them off to repeat a run they had already done.
 *
 * The message also goes in `structuredContent`, not only in the text. A client that reads the
 * structured payload (the reason `db_status` puts it there) otherwise saw `present: false` with no
 * guidance at all.
 *
 * @param extra additional structured fields a particular tool's output schema requires
 */
private fun KslMcpTools.dbUnavailable(resultId: String, extra: JsonObject = JsonObject(emptyMap())): CallToolResult {
    // Looked up rather than listed: the listing is the current workspace's, and a result from an earlier one is
    // still known.
    val known = results.isKnown(resultId)
    val message = if (known) {
        ksl.service.capability.dbanalysis.NO_DATABASE_MESSAGE
    } else {
        "No result '" + resultId + "' is known to this server, so there is no database to analyze. " +
            "Check the resultId \u2014 a run returns it as 'resultId', and list_results shows the ids " +
            "this server is holding. Re-running with the database enabled will not help if the id " +
            "is wrong."
    }
    return result(message, buildJsonObject {
        put("present", false)
        put("code", if (known) "NO_DATABASE" else "UNKNOWN_RESULT_ID")
        put("message", message)
        extra.forEach { (k, v) -> put(k, v) }
    })
}

/**
 * `db_open_external` — open a pre-existing KSL database the server did not produce (a SQLite or
 * H2 file, or an embedded Derby directory, given as the path itself; or a directory holding a
 * SQLite or H2 file) so the db_* tools can analyze it. Opening runs KSLDatabase's schema check,
 * so a non-KSL file fails fast with a clear error. Returns a `resultId` (keyed by the database's
 * path) plus the database's experiments; pass that resultId to db_status / db_experiments /
 * db_summary / db_compare / db_view like any other result. The database's own path is recorded,
 * so every later call opens that database rather than searching a directory again.
 */
fun KslMcpTools.dbOpenExternal(arguments: JsonObject?): CallToolResult {
    val pathStr = arguments.string("path") ?: return toolError("missing required argument 'path'")
    val opened = when (val outcome = results.openExternal(pathStr)) {
        is ksl.service.capability.results.ExternalOpen.Opened -> outcome
        is ksl.service.capability.results.ExternalOpen.NotOpened -> return toolError(outcome.reason)
    }
    val (resultId, database, experiments) = opened
    val element = json.encodeToJsonElement(
        kotlinx.serialization.builtins.ListSerializer(ksl.service.capability.dbanalysis.ExperimentInfoDto.serializer()),
        experiments,
    )
    val structured = buildJsonObject {
        put("resultId", resultId)
        put("path", database.toString())
        put("experiments", element)
    }
    val summary = buildString {
        appendLine("Opened external KSL database as resultId '$resultId' (${experiments.size} experiment(s)):")
        experiments.forEach { appendLine("  - ${it.name}") }
        append("Analyze it with db_status / db_experiments / db_summary / db_compare using this resultId.")
    }
    return result(summary, structured)
}

/** `db_status` — whether a result has an analyzable KSL database, with guidance when not. */
fun KslMcpTools.dbStatus(arguments: JsonObject?): CallToolResult {
    val resultId = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val status = results.dbStatus(resultId)
    val structured = buildJsonObject {
        put("present", status.present)
        put("experimentCount", status.experimentCount)
        put("message", status.message)
    }
    return result(status.message, structured)
}

/** `db_experiments` — the experiments recorded in a result's database. */
fun KslMcpTools.dbExperiments(arguments: JsonObject?): CallToolResult {
    val resultId = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val experiments = results.dbExperiments(resultId)
        ?: return dbUnavailable(resultId)
    val element = json.encodeToJsonElement(
        kotlinx.serialization.builtins.ListSerializer(ksl.service.capability.dbanalysis.ExperimentInfoDto.serializer()),
        experiments,
    )
    val structured = buildJsonObject { put("experiments", element) }
    val summary = "${experiments.size} experiment(s): " + experiments.joinToString(", ") { it.name }
    return result(summary, structured)
}

/** `db_summary` — across-replication summary statistics for one experiment, as JSON. */
fun KslMcpTools.dbSummary(arguments: JsonObject?): CallToolResult {
    val resultId = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val experiment = arguments.string("experimentName") ?: return toolError("missing required argument 'experimentName'")
    // With no database, a stored batch answers with its own across-replication statistics.
    return dbJsonResult(results.dbSummary(resultId, experiment), "summary", resultId)
}

/** `db_compare` — multiple-comparison (MCB) analysis of a response, as JSON. */
fun KslMcpTools.dbCompare(arguments: JsonObject?): CallToolResult {
    val resultId = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val response = arguments.string("responseName") ?: return toolError("missing required argument 'responseName'")
    val experiments = arguments?.get("experiments")?.let { el ->
        (el as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
    }
    val delta = arguments?.get("delta")?.jsonPrimitive?.doubleOrNull ?: 0.0
    val level = arguments?.get("level")?.jsonPrimitive?.doubleOrNull ?: 0.95
    // With no database (a headless batch), the same analysis runs on the stored per-replication values.
    return dbJsonResult(results.dbCompare(resultId, response, experiments, delta, level), "comparison", resultId)
}

/** `db_views` — the statistical DataFrame views available for a result's database. */
fun KslMcpTools.dbViews(arguments: JsonObject?): CallToolResult {
    val resultId = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val names = results.dbViewNames(resultId)
        ?: return dbUnavailable(resultId)
    val structured = buildJsonObject { putJsonArray("views") { names.forEach { add(it) } } }
    return result("${names.size} view(s): ${names.joinToString(", ")}", structured)
}

/** `db_view` — one named statistical view as a JSON envelope ({view,total,returned,truncated,rows}). */
fun KslMcpTools.dbView(arguments: JsonObject?): CallToolResult {
    val resultId = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val view = arguments.string("view") ?: return toolError("missing required argument 'view'")
    val experiment = arguments.string("experiment")
    val limit = arguments.string("limit")?.toIntOrNull() ?: ksl.service.capability.dbanalysis.DEFAULT_VIEW_ROW_LIMIT
    return dbJsonResult(results.dbView(resultId, view, experiment, limit), "view", resultId)
}

/** `db_compare_report` — render a comparison (MCB) report (with plots) as an artifact. */
fun KslMcpTools.dbCompareReport(arguments: JsonObject?): CallToolResult {
    val resultId = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val response = arguments.string("responseName") ?: return toolError("missing required argument 'responseName'")
    val experiments = arguments?.get("experiments")?.let { el ->
        (el as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
    }
    val delta = arguments?.get("delta")?.jsonPrimitive?.doubleOrNull ?: 0.0
    val level = arguments?.get("level")?.jsonPrimitive?.doubleOrNull ?: 0.95
    val (formats, formatError) = reportFormats(arguments)
    if (formatError != null) return formatError
    formats!!
    // Which half of the MCB output the report should carry. The renderer and KSLCore have had an
    // MCBDirection all along; only the tool never exposed it, so an agent had to know that a time in
    // system is a "smaller is better" measure and read the right half of a report containing both.
    val direction = ksl.service.capability.results.ResultReadService.directionOf(arguments.string("direction"))
        ?: return toolError(
            "unknown 'direction' '" + arguments.string("direction") +
                "'; valid values are MAX (larger is better), MIN (smaller is better), or BOTH",
        )
    val outcome = results.dbCompareReport(resultId, response, experiments, delta, level, formats, direction)
    return dbReportResult(outcome, resultId)
}

/** `db_export` — export the result's database tables (CSV per table, or one Excel workbook). */
fun KslMcpTools.dbExport(arguments: JsonObject?): CallToolResult {
    val resultId = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val formatName = arguments.string("format") ?: "CSV"
    val format = ksl.service.capability.dbanalysis.DbExportFormat.entries
        .firstOrNull { it.name.equals(formatName, ignoreCase = true) }
        ?: return toolError("format must be CSV or EXCEL")
    val outcome = results.dbExport(resultId, format)
    return dbReportResult(outcome, resultId)
}

/** `db_summary_report` — render a single-experiment summary report (stats + histograms/frequencies) as an artifact. */
fun KslMcpTools.dbSummaryReport(arguments: JsonObject?): CallToolResult {
    val resultId = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val experiment = arguments.string("experimentName") ?: return toolError("missing required argument 'experimentName'")
    val level = arguments?.get("level")?.jsonPrimitive?.doubleOrNull ?: 0.95
    val showPlots = arguments.string("showPlots")?.toBooleanStrictOrNull() ?: true
    val (formats, formatError) = reportFormats(arguments)
    if (formatError != null) return formatError
    formats!!
    val outcome = results.dbSummaryReport(resultId, experiment, level, showPlots, formats)
    return dbReportResult(outcome, resultId)
}

/** `experiment_regression` — fit a factor-effects regression to a designed experiment
 *  that was run with the database enabled, and render it as an HTML artifact. */
fun KslMcpTools.experimentRegression(arguments: JsonObject?): CallToolResult {
    val resultId = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val responseName = arguments.string("responseName") ?: return toolError("missing required argument 'responseName'")
    val effects = (arguments?.get("effects") as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
        ?: return toolError("missing required argument 'effects' (an array of control-key names to regress on)")
    if (effects.isEmpty()) return toolError("'effects' must list at least one control key to regress on")
    // Interactions are '*'-joined products of effect names, e.g. "A*B"; split into term lists.
    val interactions = (arguments?.get("interactions") as? JsonArray)
        ?.mapNotNull { it.jsonPrimitive.contentOrNull }
        ?.map { it.split("*").map(String::trim).filter(String::isNotEmpty) }
        ?.filter { it.isNotEmpty() }
        ?: emptyList()
    val coded = arguments.string("coded")?.toBooleanStrictOrNull() ?: true
    val level = arguments?.get("level")?.jsonPrimitive?.doubleOrNull ?: 0.95
    val outcome = results.dbRegressionReport(resultId, responseName, effects, interactions, coded, level)
    return dbReportResult(outcome, resultId)
}

/** Maps a file-producing [ksl.service.capability.dbanalysis.DbReportResult] to a
 *  tool result: on success the result's artifact list, else a guidance result. */
private fun KslMcpTools.dbReportResult(outcome: ksl.service.capability.dbanalysis.DbReportResult, resultId: String): CallToolResult =
    when (outcome) {
        // The guidance branches carry an empty 'artifacts' array so they satisfy this tool's
        // output schema (required: ["artifacts"]); without it the SDK rejects the non-error
        // guidance result and the client sees a schema-validation error instead of the message.
        ksl.service.capability.dbanalysis.DbReportResult.NoDatabase ->
            dbUnavailable(resultId, buildJsonObject { putJsonArray("artifacts") {} })
        is ksl.service.capability.dbanalysis.DbReportResult.Invalid ->
            result(outcome.reason, buildJsonObject {
                put("analyzable", false); put("reason", outcome.reason); putJsonArray("artifacts") {}
            })
        is ksl.service.capability.dbanalysis.DbReportResult.Ok -> {
            val refs = artifactStore.list(resultId)
            val structured = buildJsonObject {
                putJsonArray("artifacts") {
                    refs.forEach { add(artifactJson(it)) }
                }
                // Normally absent: a report's file name carries the parameters identifying its
                // analysis, so two analyses are two files. Present means this render overwrote an
                // identical one — which is fine, and is reported because a URL handed out earlier
                // silently becoming a different report is the defect this naming closed.
                if (outcome.replaced.isNotEmpty()) {
                    put("replaced", true)
                    putJsonArray("replacedFiles") { outcome.replaced.forEach { add(it) } }
                }
            }
            // Name the link for the file just written: this tool's whole point is producing a
            // report someone opens, so a bare "downloadable via get_artifact" wastes a round trip.
            val written = outcome.files.mapNotNull { f -> refs.firstOrNull { it.name == f } }
            val links = written.mapNotNull { it.url }
            result(
                buildString {
                    append("Wrote ${outcome.files.size} file(s): ${outcome.files.joinToString(", ")}. ")
                    if (links.isEmpty()) {
                        append("${refs.size} artifact(s) now downloadable via get_artifact.")
                    } else {
                        appendLine("Open:")
                        links.forEach { appendLine("  $it") }
                    }
                }.trimEnd(),
                structured,
            )
        }
    }

/** Maps a [ksl.service.capability.dbanalysis.DbQueryResult] to a tool result:
 *  JSON in structuredContent on success, or a non-error guidance result when
 *  there is no database / the request is not analyzable. */
private fun KslMcpTools.dbJsonResult(
    outcome: ksl.service.capability.dbanalysis.DbQueryResult,
    key: String,
    resultId: String? = null,
): CallToolResult =
    when (outcome) {
        ksl.service.capability.dbanalysis.DbQueryResult.NoDatabase ->
            if (resultId != null) dbUnavailable(resultId)
            else result(ksl.service.capability.dbanalysis.NO_DATABASE_MESSAGE, buildJsonObject {
                put("present", false); put("code", "NO_DATABASE")
                put("message", ksl.service.capability.dbanalysis.NO_DATABASE_MESSAGE)
            })
        is ksl.service.capability.dbanalysis.DbQueryResult.Invalid ->
            result(outcome.reason, buildJsonObject { put("analyzable", false); put("reason", outcome.reason) })
        is ksl.service.capability.dbanalysis.DbQueryResult.Json -> {
            val payload = json.parseToJsonElement(outcome.payload)
            result("Returned $key as structuredContent.$key.", buildJsonObject { put(key, payload) })
        }
    }

/** `get_response` — one response's statistics from a retained result. */
fun KslMcpTools.getResponse(arguments: JsonObject?): CallToolResult {
    val id = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val name = arguments.string("name") ?: return toolError("missing required argument 'name'")
    val o = when (val read = results.response(id, name)) {
        is ResultRead.Found -> read.value
        is ResultRead.Missing -> return toolError(read.message)
    }
    val summary = "$name — average ${o.str("average")}, std err ${o.str("stdErr")}, " +
        "95% CI half-width ${o.str("halfWidth")} (n=${o.str("count")})"
    return result(summary, o)
}

/** `get_design_point` — one scenario/design-point result from a batch. */
fun KslMcpTools.getDesignPoint(arguments: JsonObject?): CallToolResult {
    val id = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val index = arguments.int("index") ?: return toolError("missing required argument 'index'")
    val o = when (val read = results.designPoint(id, index)) {
        is ResultRead.Found -> read.value
        is ResultRead.Missing -> return toolError(read.message)
    }
    val responses = o["responses"]?.jsonArray
    val summary = buildString {
        append("Design point $index of result '$id'")
        responses?.let { append(" — ${it.size} response(s)") }
        append(".")
    }
    return result(summary, o)
}
