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
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import ksl.app.config.ModelReference
import ksl.app.config.RunConfiguration
import ksl.app.config.RunConfigurationJson
import ksl.app.config.experiment.ExperimentConfiguration
import ksl.app.config.experiment.ExperimentConfigurationJson
import ksl.app.document.Decoded
import ksl.app.session.RunEvent
import ksl.service.capability.run.ExperimentDocuments
import ksl.service.capability.run.ExperimentFactorSpec
import ksl.service.capability.run.RunCancelOutcome
import ksl.service.capability.run.RunInputs
import ksl.service.capability.run.RunResultOutcome
import ksl.service.capability.run.RunService
import ksl.service.capability.run.RunSubmitOutcome
import ksl.service.capability.run.RunTemplates
import ksl.service.capability.run.RunWork
import ksl.service.job.JobStatus
import ksl.service.preview.DocumentPreview

// The runs and experiments tools: their registration, their handlers and the helpers only they use.

/**
 * Registers the runs and experiments tools: `run_model`, `submit_run`, `get_run_events`, `get_run_result`,
 * `cancel_run`, `run_experiment`, `run_config`, `experiment_template`, `experiment_config`,
 * `validate_experiment_config`, `run_template`, `validate_run_config`, `preview_run_config`,
 * `preview_experiment_config`.
 */
internal fun McpToolAdder.registerRunTools(tools: KslMcpTools) {
    add(
        name = "run_model",
        description = "Run a single simulation of a bundled model. Returns structuredContent with the " +
            "full result and a text summary. When reporting, present EVERY response in the `responses` " +
            "array — name, average, standard error, and 95% CI half-width — plus the replication count " +
            "and status; do not omit responses or replace the statistics with prose. Identical calls " +
            "reproduce by design; to get a different, independent random realization set replicationSet " +
            "(0 = the standard run; 1, 2, … give independent runs), or set antithetic for variance reduction. " +
            "For full control (scenario batches, output/tracing, stream policy), author a RunConfiguration for " +
            "run_config; run_template scaffolds one.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("bundleId") { put("type", "string") }
                putJsonObject("modelId") { put("type", "string") }
                putJsonObject("numberOfReplications") {
                    put("type", "integer")
                    put("description", "Optional; overrides the model's default replication count.")
                }
                putJsonObject("lengthOfReplication") {
                    put("type", "number")
                    put("description", "Optional; overrides the model's default run length.")
                }
                putJsonObject("inputs") {
                    put("type", "object")
                    put(
                        "description",
                        "Optional model inputs as {inputKey: value}, using keys from " +
                            "describe_model's inputSchema (numeric controls and RV parameters).",
                    )
                }
                putJsonObject("replicationSet") {
                    put("type", "integer")
                    put(
                        "description",
                        "Optional (default 0). Selects an independent, reproducible random realization: 0 is " +
                            "the standard run, and each different value reuses a non-overlapping block of random " +
                            "substreams. Identical calls reproduce by design, so increment this (1, 2, …) to get " +
                            "a genuinely different run.",
                    )
                }
                putJsonObject("antithetic") {
                    put("type", "boolean")
                    put("description", "Optional. Run with antithetic variates (a variance-reduction technique).")
                }
                putJsonObject("enableKSLDatabase") {
                    put("type", "boolean")
                    put(
                        "description",
                        "Optional (default false). Capture a KSL SQLite database for this run so the db_* tools " +
                            "(db_status, db_summary, db_export, …) can analyze it. Writes a database file under the " +
                            "result's output directory; leave off unless you intend to run database analysis.",
                    )
                }
                putJsonObject("tracing") {
                    put("type", "boolean")
                    put(
                        "description",
                        "Optional (default false). Capture an animation trace (.atf) for this run and register it " +
                            "as a downloadable artifact (get_artifacts / get_artifact). The trace records the " +
                            "run's events for replay / layout work; leave off for a plain statistical run.",
                    )
                }
            },
            required = listOf("bundleId", "modelId"),
        ),
        outputSchema = McpResultSchemas.run,
    ) { request -> tools.runModel(request.arguments) }

    val runArgsSchema = ToolSchema(
        properties = buildJsonObject {
            putJsonObject("bundleId") { put("type", "string") }
            putJsonObject("modelId") { put("type", "string") }
            putJsonObject("numberOfReplications") {
                put("type", "integer")
                put("description", "Optional; overrides the model's default replication count.")
            }
            putJsonObject("lengthOfReplication") {
                put("type", "number")
                put("description", "Optional; overrides the model's default run length.")
            }
            putJsonObject("inputs") {
                put("type", "object")
                put(
                    "description",
                    "Optional model inputs as {inputKey: value}, using keys from " +
                        "describe_model's inputSchema (numeric controls and RV parameters).",
                )
            }
            putJsonObject("replicationSet") {
                put("type", "integer")
                put(
                    "description",
                    "Optional (default 0). Selects an independent, reproducible random realization: 0 is the " +
                        "standard run, and each different value reuses a non-overlapping block of random " +
                        "substreams. Increment this (1, 2, …) to get a genuinely different run.",
                )
            }
            putJsonObject("antithetic") {
                put("type", "boolean")
                put("description", "Optional. Run with antithetic variates (a variance-reduction technique).")
            }
        },
        required = listOf("bundleId", "modelId"),
    )

    add(
        name = "submit_run",
        description = "Start a run without waiting; returns structuredContent with the jobId, status, " +
            "resultId, and cache disposition. When reporting, give the user the status and jobId, then " +
            "poll get_run_events for progress and get_run_result for the final result. Supports the same " +
            "replicationSet / antithetic random-stream controls as run_model.",
        inputSchema = runArgsSchema,
        outputSchema = McpResultSchemas.job,
    ) { request -> tools.submitRun(request.arguments) }

    add(
        name = "get_run_events",
        description = "Snapshot a run's progress events from fromOffset (the journal retains " +
            "every event, so any offset replays). Returns at most 500 events per call, in structuredContent " +
            "with the next offset, the status and, when more are waiting, moreEvents; report the status and " +
            "use nextOffset for the following poll.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("jobId") { put("type", "string") }
                putJsonObject("fromOffset") {
                    put("type", "integer")
                    put("description", "First event index to return (default 0).")
                }
            },
            required = listOf("jobId"),
        ),
        outputSchema = McpResultSchemas.events,
    ) { request -> tools.getRunEvents(request.arguments) }

    add(
        name = "get_run_result",
        description = "The result of a run once it has finished (structuredContent with the full result, " +
            "reported exactly like run_model — every response with average, standard error, and 95% CI " +
            "half-width), or a RUNNING marker while still in flight.",
        inputSchema = ToolSchema(
            properties = buildJsonObject { putJsonObject("jobId") { put("type", "string") } },
            required = listOf("jobId"),
        ),
        outputSchema = McpResultSchemas.projection,
    ) { request -> tools.getRunResult(request.arguments) }

    add(
        name = "cancel_run",
        description = "Request cancellation of a still-running job started by submit_run. Returns " +
            "structuredContent {jobId, cancelled, message}: cancelled=true when a cancel was issued to a " +
            "running job, false when it was already finished, unknown, or evicted — so it is safe to call " +
            "idempotently.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("jobId") { put("type", "string") }
                putJsonObject("reason") { put("type", "string"); put("description", "Optional human-readable cancellation reason.") }
            },
            required = listOf("jobId"),
        ),
        outputSchema = McpResultSchemas.cancel,
    ) { request -> tools.cancelRun(request.arguments) }

    add(
        name = "run_experiment",
        description = "Run a two-level factorial designed experiment over a bundled model. " +
            "Each factor binds a model control key to low/high levels; needs at least two factors. " +
            "Returns structuredContent with per-design-point results. When reporting, present EVERY " +
            "design point — its factor settings and the resulting response means — and state the design. " +
            "For full control (fractional or central-composite designs, replication policies), author an " +
            "ExperimentConfiguration for experiment_config; experiment_template scaffolds one. " +
            "Set enableKSLDatabase=true to retain the design in a database so experiment_regression " +
            "(factor-effects / ANOVA) and the db_* analysis tools can run against this result.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("bundleId") { put("type", "string") }
                putJsonObject("modelId") { put("type", "string") }
                putJsonObject("factors") {
                    put("type", "array")
                    put("description", "Factors: {name, controlKey, low, high} (>= 2 required).")
                    putJsonObject("items") {
                        put("type", "object")
                        putJsonObject("properties") {
                            putJsonObject("name") { put("type", "string") }
                            putJsonObject("controlKey") { put("type", "string") }
                            putJsonObject("low") { put("type", "number") }
                            putJsonObject("high") { put("type", "number") }
                        }
                    }
                }
                putJsonObject("numRepsPerDesignPoint") { put("type", "integer") }
                putJsonObject("enableKSLDatabase") {
                    put("type", "boolean")
                    put("description", "Retain the experiment in a KSL database (default false) so " +
                        "experiment_regression and db_* tools can analyze it. Off = results only.")
                }
            },
            required = listOf("bundleId", "modelId", "factors"),
        ),
        outputSchema = McpResultSchemas.run,
    ) { request -> tools.runExperiment(request.arguments) }

    add(
        name = "run_config",
        description = "Run a complete RunConfiguration document (single run or scenario batch) as " +
            "authored. The full-fidelity path; the document is validated before running. Returns " +
            "structuredContent with the full result; report every response (or design point) with its statistics.",
        inputSchema = KslMcpServer.configDocumentInputSchema("RunConfiguration"),
        outputSchema = McpResultSchemas.run,
    ) { request -> tools.runConfig(request.arguments) }

    add(
        name = "experiment_template",
        description = "Get a ready-to-edit ExperimentConfiguration document scaffold for a model " +
            "(a two-level factorial over its first two numeric controls). The text is the document to " +
            "edit; structuredContent.document is the same parsed. Edit it and submit to experiment_config.",
        inputSchema = modelArgsSchema,
        outputSchema = McpResultSchemas.document,
    ) { request -> tools.experimentTemplate(request.arguments) }

    add(
        name = "experiment_config",
        description = "Run a complete ExperimentConfiguration document (factors + design) as authored, " +
            "validated first. Returns structuredContent with per-design-point results; when reporting, " +
            "present every design point with its response means (deeper detail via get_design_point).",
        inputSchema = KslMcpServer.configDocumentInputSchema("ExperimentConfiguration"),
        outputSchema = McpResultSchemas.run,
    ) { request -> tools.experimentConfig(request.arguments) }

    add(
        name = "validate_experiment_config",
        description = "Validate an ExperimentConfiguration document without running it. Returns " +
            "structuredContent {valid, errors[], warnings[]}. Report the verdict: state VALID, or list " +
            "EVERY error with its field path; never silently pass.",
        inputSchema = KslMcpServer.configDocumentInputSchema("ExperimentConfiguration"),
        outputSchema = McpResultSchemas.validation,
    ) { request -> tools.validateExperiment(request.arguments) }

    add(
        name = "run_template",
        description = "Get a ready-to-edit RunConfiguration document scaffold for a model " +
            "(controls and run parameters pre-filled at defaults). The text is the document to edit; " +
            "structuredContent.document is the same parsed. Edit it and submit to run_config.",
        inputSchema = modelArgsSchema,
        outputSchema = McpResultSchemas.document,
    ) { request -> tools.runTemplate(request.arguments) }

    add(
        name = "validate_run_config",
        description = "Validate a RunConfiguration document without running it. Returns structuredContent " +
            "{valid, errors[], warnings[]}. Report the verdict: state VALID, or list EVERY error with its " +
            "field path; never silently pass.",
        inputSchema = KslMcpServer.configDocumentInputSchema("RunConfiguration"),
        outputSchema = McpResultSchemas.validation,
    ) { request -> tools.validateRun(request.arguments) }

    add(
        name = "preview_run_config",
        description = "Preview a RunConfiguration without running it: structuredContent with the canonical " +
            "(normalized) document and its workload — scenario count and replication budget. Report the " +
            "cost before running.",
        inputSchema = KslMcpServer.configDocumentInputSchema("RunConfiguration"),
        outputSchema = McpResultSchemas.preview,
    ) { request -> tools.previewRun(request.arguments) }

    add(
        name = "preview_experiment_config",
        description = "Preview an ExperimentConfiguration: structuredContent with the canonical document " +
            "and its cost — factor count, design type, design-point count (the 2^k blow-up), and total " +
            "replications. Report the cost before running.",
        inputSchema = KslMcpServer.configDocumentInputSchema("ExperimentConfiguration"),
        outputSchema = McpResultSchemas.preview,
    ) { request -> tools.previewExperiment(request.arguments) }
}

/**
 * `run_template` — a ready-to-edit `RunConfiguration` document scaffold for a
 * model (controls and run parameters pre-filled at defaults). The agent edits
 * the values it wants and submits the document to `run_config`.
 */
fun KslMcpTools.runTemplate(arguments: JsonObject?): CallToolResult {
    val bundleId = arguments.string("bundleId") ?: return toolError("missing required argument 'bundleId'")
    val modelId = arguments.string("modelId") ?: return toolError("missing required argument 'modelId'")
    val descriptor = registry.describeModel(bundleId, modelId)
        ?: return toolError("no model '$modelId' in bundle '$bundleId'")
    // The template also advertises the short form, with one entry per input at its current value.
    // Discoverability is the point: an rvOverrides entry's {rvName, paramName, value} shape appears
    // nowhere a caller would look, and the report's author reached it only by reading the source.
    // A filled-in example beside the document is where they looked first.
    val inputs = buildJsonObject {
        descriptor.controls.numericControls.forEach { put(it.keyName, it.value) }
        descriptor.controls.stringControls.forEach { put(it.keyName, it.value) }
        descriptor.rvParameterData.forEach {
            put(
                it.rvName + ksl.utilities.random.rvariable.parameters.RVParameterSetter.rvParamConCatChar +
                    it.paramName,
                it.paramValue,
            )
        }
    }
    return documentResult(
        "RunConfiguration",
        RunConfigurationJson.encode(RunTemplates.runDocument(descriptor, modelId)),
        inputsExample = inputs,
    )
}

/** `validate_run_config` — validates a RunConfiguration document without running it. */
fun KslMcpTools.validateRun(arguments: JsonObject?): CallToolResult {
    val (text, argErr) = configDocText(arguments, "RunConfiguration")
    if (argErr != null) return argErr
    return runApp.validateRunDocument(text!!).orInvalid("RunConfiguration", "run_template", structured = true) { validationResult(it) }
}

/** `preview_run_config` — the canonical RunConfiguration + its workload (no run). */
fun KslMcpTools.previewRun(arguments: JsonObject?): CallToolResult {
    val (text, argErr) = configDocText(arguments, "RunConfiguration")
    if (argErr != null) return argErr
    return DocumentPreview.run(text!!).orInvalid("RunConfiguration", "run_template") { previewResult(it) }
}

/** `preview_experiment_config` — the canonical document + the design-point/replication count. */
fun KslMcpTools.previewExperiment(arguments: JsonObject?): CallToolResult {
    val (text, argErr) = configDocText(arguments, "ExperimentConfiguration")
    if (argErr != null) return argErr
    val preview = try {
        DocumentPreview.experiment(text!!)
    } catch (e: Exception) {
        return toolError("cannot preview experiment: ${e.message}")
    }
    return preview.orInvalid("ExperimentConfiguration", "experiment_template") { previewResult(it) }
}

/** submit_run envelope: the job's identity + cache disposition as `structuredContent`. */
private fun jobResult(payload: JsonObject): CallToolResult = result(jobSummary(payload), payload)

private fun jobSummary(payload: JsonObject): String = buildString {
    val status = payload.str("status")
    append("Job ${payload.str("jobId")} — status: $status")
    if (payload["cached"]?.jsonPrimitive?.booleanOrNull == true) append(" (cached)")
    append("; resultId: ${payload.str("resultId")}.")
    payload["reusedReplications"]?.jsonPrimitive?.intOrNull
        ?.let { append(" Reused $it replication(s) from a cached shorter run.") }
    if (payload["joined"]?.jsonPrimitive?.booleanOrNull == true) append(" An identical request was already running; this shares its job.")
    if (status == JobStatus.RUNNING.name) append(" Poll get_run_events for progress and get_run_result for the result.")
}

/** get_run_events envelope: the journaled-progress snapshot as `structuredContent`. */
private fun eventsResult(payload: JsonObject): CallToolResult = result(eventsSummary(payload), payload)

private fun eventsSummary(payload: JsonObject): String {
    val events = payload["events"]?.jsonArray ?: JsonArray(emptyList())
    return buildString {
        appendLine(
            "Run ${payload.str("jobId")} — status: ${payload.str("status")}; " +
                "${events.size} new event(s) (nextOffset ${payload.str("nextOffset")}).",
        )
        events.forEach { e -> appendLine("  - ${e.jsonObject.str("type")}: ${e.jsonObject.str("detail")}") }
    }.trimEnd()
}

/**
 * `run_model` — the blocking convenience: builds the single-run document from
 * flattened arguments and runs it through the *same* cached document path as
 * `run_config`, returning a compact result card with a `resultId`.
 * Because it keys on the built `RunConfiguration`, an identical run authored
 * either way shares one cache entry. Optional `numberOfReplications` /
 * `lengthOfReplication` override the model defaults; `inputs` is a
 * `{inputKey: value}` map; `useCache` (default true) can force a re-run.
 */
suspend fun KslMcpTools.runModel(arguments: JsonObject?): CallToolResult {
    val (built, argError) = buildRun(arguments)
    if (argError != null) return argError
    built!!
    return incrementalRunConfig(built.config, useCache(arguments))
}

/**
 * The single-run path shared by `run_model` and `run_config`: the run lifecycle serves it from the store, joins
 * an identical running request, or runs it (a top-up of a stored shorter run when only the replication count
 * grew), and the stored result comes back as a card with the configuration's warnings.
 */
private suspend fun KslMcpTools.incrementalRunConfig(config: ksl.app.config.RunConfiguration, useCache: Boolean): CallToolResult {
    // Validated here rather than only in `run_config`, because this is the one path both document
    // and flattened runs funnel through. Errors are left to the callers that already reject on them;
    // taking warnings here changes no run's outcome, only what the result admits to.
    val warnings = runCatching { runService.validateRunConfig(config).warnings }.getOrDefault(emptyList())
    return completionResult(runApp.run(RunWork.Run(config), useCache), "run failed", warnings)
}

/**
 * `submit_run` — starts a run and returns its job id immediately (does not
 * wait). Poll [getRunEvents] for journaled progress and [getRunResult] for
 * the terminal result. Like the blocking tools it is cache-aware: an
 * identical request already retained returns `cached:true` with a terminal
 * `jobId` (the content key) — no new run — and the live path records the key
 * the result will be stored under on completion. The response carries the
 * `resultId` so the caller can project the result either way.
 */
fun KslMcpTools.submitRun(arguments: JsonObject?): CallToolResult {
    val (built, argError) = buildRun(arguments)
    if (argError != null) return argError
    built!!
    // The submit path returns before the run finishes, so a warning reported only on the terminal
    // result would reach the caller long after they could act on it -- and a caller that polls
    // `get_run_result` may never read this envelope again. Report it here as well as there.
    val warnings = runCatching { runService.validateRunConfig(built.config).warnings }.getOrDefault(emptyList())
    return when (val outcome = runApp.submit(RunWork.Run(built.config), useCache(arguments))) {
        is RunSubmitOutcome.AlreadyCached -> jobResult(buildJsonObject {
            put("jobId", outcome.resultId)
            put("status", JobStatus.TERMINAL.name)
            put("resultId", outcome.resultId)
            put("cached", true)
            if (warnings.isNotEmpty()) put("warnings", warningsArray(warnings))
        })
        is RunSubmitOutcome.Started -> jobResult(buildJsonObject {
            put("jobId", outcome.jobId)
            put("status", JobStatus.RUNNING.name)
            put("resultId", outcome.resultId)
            put("cached", false)
            outcome.reusedReplications?.let { put("reusedReplications", it) }
            if (outcome.joined) put("joined", true)
            if (warnings.isNotEmpty()) put("warnings", warningsArray(warnings))
        })
        is RunSubmitOutcome.AtCapacity ->
            toolError("server is at capacity (${outcome.limit} concurrent runs); try again shortly")
        is RunSubmitOutcome.Failed -> toolError("could not start run: ${outcome.message}")
        is RunSubmitOutcome.Invalid -> invalidDocument("RunConfiguration", outcome.validation)
    }
}

/**
 * `get_run_events` — a non-blocking snapshot of a run's journaled events
 * from `fromOffset`. The journal retains every event, so a late or
 * reconnecting caller replays from any offset. Returns the events, the next
 * offset to poll from, and the job's status.
 */
fun KslMcpTools.getRunEvents(arguments: JsonObject?): CallToolResult {
    val jobId = arguments.string("jobId") ?: return toolError("missing required argument 'jobId'")
    val fromOffset = (arguments.int("fromOffset") ?: 0).coerceAtLeast(0)
    val snapshot = runApp.eventsSnapshot(jobId, fromOffset) ?: return toolError("unknown jobId '$jobId'")
    // A page at a time: a batch journals two events per replication, so a long batch's journal is tens of
    // thousands of events, and a scenario's completion event carries every statistic it collected.
    val page = snapshot.events.take(KslMcpTools.MAX_EVENTS_PER_CALL)
    return eventsResult(buildJsonObject {
        put("jobId", snapshot.jobId)
        put("fromOffset", snapshot.fromOffset)
        put("nextOffset", snapshot.fromOffset + page.size)
        put("status", snapshot.status)
        if (page.size < snapshot.events.size) put("moreEvents", snapshot.events.size - page.size)
        putJsonArray("events") {
            page.forEach { event ->
                add(buildJsonObject {
                    put("type", event::class.simpleName ?: "RunEvent")
                    put("detail", event.toString().let { if (it.length > KslMcpTools.MAX_EVENT_DETAIL_CHARS) it.take(KslMcpTools.MAX_EVENT_DETAIL_CHARS) + "…" else it })
                })
            }
        }
    })
}

/**
 * `get_run_result` — once the run has finished, a compact result card with a
 * `resultId` (the full payload is retrievable via `get_result`); a
 * `{status: RUNNING}` marker while still in flight. The result is stored
 * under its content key when the job ends, so it is projectable and an
 * identical future submit is a cache hit. A cached / content-key `jobId`
 * resolves straight from the store.
 */
suspend fun KslMcpTools.getRunResult(arguments: JsonObject?): CallToolResult {
    val jobId = arguments.string("jobId") ?: return toolError("missing required argument 'jobId'")
    return when (val outcome = runApp.getRunResult(jobId)) {
        is RunResultOutcome.Running -> result(
            "Run status: ${outcome.status} — not finished; poll get_run_result again.",
            buildJsonObject { put("status", outcome.status) },
        )
        is RunResultOutcome.Ready -> runResult(outcome.cached)
        RunResultOutcome.Unavailable -> toolError("result for '$jobId' is unavailable")
        RunResultOutcome.Unknown -> toolError("unknown jobId '$jobId'")
    }
}

/**
 * `cancel_run` — requests cancellation of a still-running job started by
 * `submit_run`. Reports `cancelled:true` only when the job was running and a
 * cancel was issued; an unknown, already-terminal, or evicted job is a clean
 * `cancelled:false` (not an error), so an agent can cancel idempotently.
 */
fun KslMcpTools.cancelRun(arguments: JsonObject?): CallToolResult {
    val jobId = arguments.string("jobId") ?: return toolError("missing required argument 'jobId'")
    val reason = arguments.string("reason") ?: "Cancelled by user"
    return when (val outcome = runApp.cancelRun(jobId, reason)) {
        is RunCancelOutcome.NotRunning -> result(
            "No running job '$jobId' to cancel (${outcome.why}).",
            buildJsonObject { put("jobId", jobId); put("cancelled", false); put("message", outcome.why) },
        )
        RunCancelOutcome.Cancelled -> result(
            "Cancellation requested for job '$jobId'.",
            buildJsonObject { put("jobId", jobId); put("cancelled", true); put("message", "cancellation requested: $reason") },
        )
    }
}

/**
 * Expands an `inputs` argument into the control and RV overrides a `RunConfiguration` carries, so a
 * document-centric run can be written the way `run_model` already accepts — `{keyName: value}`,
 * keyed exactly as `describe_model` advertises.
 *
 * Why this is an argument and not a field of the document. Two things were awkward to author: an
 * `rvOverrides` entry whose `{rvName, paramName, value}` shape appears in no template and no tool
 * description, and a control override that demands the whole ~14-field `ControlData` descriptor —
 * about 2 KB of copied boilerplate for a two-scenario comparison that differs in one number.
 * `RunInputs.bind` already resolves both from a flat map, against the model's own descriptors, and
 * `run_model` already routes through it; only the document path did not.
 *
 * Putting `inputs` in the document instead would mean adding a field to `ScenarioSpec` — a format
 * four consumers read. A document could then be saved with `inputs` and silently ignored by the
 * desktop apps, which is worse than the boilerplate. As an argument it is expanded here and what
 * reaches `RunConfiguration` is exactly what reaches it today: no format change, KSLCore's
 * `ControlData` untouched, and the strict decoder's precise errors preserved.
 *
 * Two shapes are accepted: keyed by scenario name, `{"TwoPharmacists": {"Pharmacy.numPharmacists": 2}}`,
 * or a flat map applied to every scenario for the single-scenario case. Existing
 * `controlOverrides` / `rvOverrides` in the document are kept; expanded entries are appended, so
 * the two ways of saying it compose rather than conflict.
 *
 * @return the config with inputs applied, or a fatal error in the second slot
 */
private fun KslMcpTools.applyInputs(
    config: RunConfiguration,
    arguments: JsonObject?,
): Pair<RunConfiguration?, CallToolResult?> {
    val element = arguments?.get("inputs") ?: return config to null
    val outer = element as? JsonObject
        ?: return null to toolError("'inputs' must be an object of {inputKey: value}, optionally keyed by scenario name")
    if (outer.isEmpty()) return config to null

    // Keyed-by-scenario when every value is itself an object; otherwise a flat map for all scenarios.
    val perScenario = outer.values.all { it is JsonObject }
    val names = config.scenarios.map { it.name }
    if (perScenario) {
        val unknown = outer.keys.filterNot { it in names }
        if (unknown.isNotEmpty()) {
            return null to toolError(
                "'inputs' names scenario(s) " + unknown.joinToString(", ") { "'" + it + "'" } +
                    " that are not in this configuration; it has " + names.joinToString(", ") { "'" + it + "'" },
            )
        }
    }

    val updated = mutableListOf<ksl.app.config.ScenarioSpec>()
    for (scenario in config.scenarios) {
        val inputs: Map<String, JsonElement> = if (perScenario) {
            (outer[scenario.name] as? JsonObject) ?: emptyMap()
        } else {
            outer
        }
        if (inputs.isEmpty()) {
            updated.add(scenario)
            continue
        }
        // Bound against whichever reference the scenario carries. Both forms reach a descriptor:
        // a bundle-and-model id names one exactly, and a provider id is enough on its own.
        val descriptor = when (val ref = scenario.modelReference) {
            is ksl.app.config.ModelReference.ByBundleAndModelId ->
                registry.describeModel(ref.bundleId, ref.modelId)
                    ?: return null to toolError("no model '" + ref.modelId + "' in bundle '" + ref.bundleId + "'")
            is ksl.app.config.ModelReference.ByProviderId ->
                registry.descriptorForModelId(ref.providerId)
                    ?: return null to toolError("no model '" + ref.providerId + "' is known to this server")
            else -> return null to toolError(
                "scenario '" + scenario.name + "' names its model in a form whose descriptor this " +
                    "server cannot resolve (" + ref::class.simpleName + "), so 'inputs' cannot be " +
                    "bound; write controlOverrides / rvOverrides directly, or reference the model " +
                    "by provider id or by bundle and model id",
            )
        }
        val bound = try {
            RunInputs.bind(descriptor, inputs)
        } catch (e: IllegalArgumentException) {
            return null to toolError("scenario '" + scenario.name + "': " + (e.message ?: "invalid inputs"))
        }
        val existing = scenario.controlOverrides
        updated.add(
            scenario.copy(
                controlOverrides = existing.copy(
                    modelName = existing.modelName.ifBlank { bound.controlOverrides.modelName },
                    numericControls = existing.numericControls + bound.controlOverrides.numericControls,
                    stringControls = existing.stringControls + bound.controlOverrides.stringControls,
                    jsonControls = existing.jsonControls + bound.controlOverrides.jsonControls,
                ),
                rvOverrides = scenario.rvOverrides + bound.rvOverrides,
            ),
        )
    }
    return config.copy(scenarios = updated) to null
}

/** A built single-run document plus its content key and canonical request. */
private class BuiltRun(val config: RunConfiguration)

/**
 * Builds the single-run document from flattened arguments (shared by
 * `run_model` and `submit_run`). The second slot of the pair is a fatal
 * argument error when the first is null.
 */
private fun KslMcpTools.buildRun(arguments: JsonObject?): Pair<BuiltRun?, CallToolResult?> {
    val bundleId = arguments.string("bundleId") ?: return null to toolError("missing required argument 'bundleId'")
    val modelId = arguments.string("modelId") ?: return null to toolError("missing required argument 'modelId'")
    val descriptor = registry.describeModel(bundleId, modelId)
        ?: return null to toolError("no model '$modelId' in bundle '$bundleId'")
    // Route the agent's input map (the keys describe_model advertises) to
    // control / RV overrides; an unknown key is a clear error.
    val bound = try {
        RunInputs.bind(descriptor, parseInputs(arguments?.get("inputs")))
    } catch (e: IllegalArgumentException) {
        return null to toolError(e.message ?: "invalid inputs")
    }
    // Random-stream control: replicationSet selects an independent, reproducible
    // realization (0 = the canonical run); the stride is k × the effective rep
    // count so the substream blocks don't overlap. antithetic opts into antithetic
    // variates for variance reduction.
    val replicationSet = arguments.int("replicationSet")
    if (replicationSet != null && replicationSet < 0) {
        return null to toolError("'replicationSet' must be >= 0")
    }
    val antithetic = arguments?.get("antithetic")?.jsonPrimitive?.booleanOrNull
    // Opt-in KSL database capture (default off): produces the SQLite DB the db_* tools inspect.
    val enableKSLDatabase = arguments?.get("enableKSLDatabase")?.jsonPrimitive?.booleanOrNull ?: false
    // Opt-in animation trace (default off): names a trace file so the run path captures + registers
    // the .atf as an artifact (get_artifact). The server rewrites the location under the result id.
    val tracing = arguments?.get("tracing")?.jsonPrimitive?.booleanOrNull ?: false
    val numReps = arguments.int("numberOfReplications")
    val effectiveReps = numReps ?: descriptor.experimentRunDefaults.numberOfReplications
    val streamAdvances = replicationSet?.let { RunService.streamAdvancesFor(it, effectiveReps) }
    val baseConfig = runService.singleRunConfig(
        modelId,
        numReps,
        arguments.double("lengthOfReplication"),
        bound.controlOverrides,
        bound.rvOverrides,
        streamAdvances = streamAdvances,
        antithetic = antithetic,
        enableKSLDatabase = enableKSLDatabase,
    )
    val config = if (tracing) {
        baseConfig.copy(tracingConfig = ksl.app.config.TracingConfig(animationTraceFile = "animation.atf"))
    } else baseConfig
    return BuiltRun(config) to null
}

/**
 * Parses an `inputs` argument (a JSON object of input key → value) into a map that
 * preserves each value's JSON kind, so `RunInputs.bind` can route it to the matching
 * control family (numeric / string / JSON) and type-check it there. A `JsonObject`
 * already is a `Map<String, JsonElement>`, so it passes straight through.
 */
private fun parseInputs(element: JsonElement?): Map<String, JsonElement> =
    element as? JsonObject ?: emptyMap()

/**
 * `run_config` — the document-centric path: runs a complete, author-shaped
 * `RunConfiguration` document (one scenario → a single run, many → a
 * scenario batch) submitted exactly as built. The document is validated
 * before running; field errors come back without a run. This is the
 * full-fidelity counterpart to `run_model` (which is sugar over it).
 */
suspend fun KslMcpTools.runConfig(arguments: JsonObject?): CallToolResult {
    val (text, argErr) = configDocText(arguments, "RunConfiguration")
    if (argErr != null) return argErr
    val decoded = when (val read = runApp.decodeRunDocument(text!!)) {
        is Decoded.Invalid -> return invalidDocument("RunConfiguration", read.validation, "run_template")
        is Decoded.Document -> read.value
    }
    // Applied before validation, so the validator sees the configuration that will actually run and
    // its warnings describe the effective values rather than the document's.
    val (config, inputsError) = applyInputs(decoded, arguments)
    if (inputsError != null) return inputsError
    config!!
    val validation = runService.validateRunConfig(config)
    if (!validation.isValid) return invalidDocument("RunConfiguration", validation, "run_template")
    return incrementalRunConfig(config, useCache(arguments))
}

/**
 * `run_experiment` — runs a two-level factorial designed experiment over a
 * bundled model and returns the per-design-point results (a batch result).
 * `factors` each bind a model control key to low/high levels; a factorial
 * needs at least two factors. Discover control keys via `describe_model`.
 */
suspend fun KslMcpTools.runExperiment(arguments: JsonObject?): CallToolResult {
    val bundleId = arguments.string("bundleId") ?: return toolError("missing required argument 'bundleId'")
    val modelId = arguments.string("modelId") ?: return toolError("missing required argument 'modelId'")
    if (registry.listModels(bundleId).none { it == modelId }) {
        return toolError("no model '$modelId' in bundle '$bundleId'")
    }
    val factorsArray = arguments?.get("factors") as? JsonArray
        ?: return toolError("missing required argument 'factors' (an array of factor bindings)")
    val factors = try {
        factorsArray.map { json.decodeFromJsonElement(ExperimentFactorSpec.serializer(), it) }
    } catch (e: Exception) {
        return toolError("invalid 'factors': ${e.message}")
    }
    if (factors.size < 2) return toolError("a factorial experiment needs at least two factors")
    val numReps = arguments.int("numRepsPerDesignPoint")
    // Opt-in: retain each design point's results in a KSL database so the experiment_regression and db_*
    // tools can analyze them afterward. Part of the result key, so enabling it runs afresh rather than
    // serving a result without a database.
    val enableKSLDatabase = arguments?.get("enableKSLDatabase")?.jsonPrimitive?.booleanOrNull ?: false
    return completionResult(
        runApp.run(RunWork.Experiment(modelId, factors, numReps, enableKSLDatabase), useCache(arguments)),
        "experiment failed",
    )
}

/**
 * `experiment_template` — a ready-to-edit `ExperimentConfiguration` document
 * scaffold for a model: a two-level factorial over its first two numeric
 * controls. Edit the factors/levels and submit to `experiment_config`.
 */
fun KslMcpTools.experimentTemplate(arguments: JsonObject?): CallToolResult {
    val bundleId = arguments.string("bundleId") ?: return toolError("missing required argument 'bundleId'")
    val modelId = arguments.string("modelId") ?: return toolError("missing required argument 'modelId'")
    val descriptor = registry.describeModel(bundleId, modelId)
        ?: return toolError("no model '$modelId' in bundle '$bundleId'")
    return try {
        documentResult("ExperimentConfiguration", ExperimentConfigurationJson.encode(ExperimentDocuments.template(descriptor, modelId)))
    } catch (e: IllegalArgumentException) {
        toolError(e.message ?: "cannot scaffold an experiment for '$modelId'")
    }
}

/**
 * `validate_experiment_config` — validates an ExperimentConfiguration document
 * (structure + that each factor binds to a real model input) without running.
 */
fun KslMcpTools.validateExperiment(arguments: JsonObject?): CallToolResult {
    val (text, argErr) = configDocText(arguments, "ExperimentConfiguration")
    if (argErr != null) return argErr
    return runApp.validateExperimentDocument(text!!)
        .orInvalid("ExperimentConfiguration", "experiment_template", structured = true) { validationResult(it) }
}

/**
 * `experiment_config` — the document-centric experiment path: runs a complete
 * `ExperimentConfiguration` document (factors + design) as authored, validated
 * first. Returns a compact batch card; per-design-point results via
 * `get_design_point` over the retained result.
 */
suspend fun KslMcpTools.experimentConfig(arguments: JsonObject?): CallToolResult {
    val (text, argErr) = configDocText(arguments, "ExperimentConfiguration")
    if (argErr != null) return argErr
    // A document that opts into a database (outputConfig.enableKSLDatabase) keeps its per-design-point results
    // under the result id, for the experiment_regression and db_* tools.
    return completionResult(
        runApp.runExperimentDocument(text!!, useCache(arguments)),
        "experiment failed",
        invalid = "ExperimentConfiguration" to "experiment_template",
    )
}
