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
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import ksl.service.usage.ToolUsageRecorder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import ksl.app.config.RunConfiguration
import ksl.app.config.experiment.ExperimentConfiguration
import ksl.app.config.optimization.OptimizationRunConfiguration
import ksl.app.dist.config.FitConfiguration
import ksl.app.moda.ModaDocument
import ksl.service.capability.run.schema.ConfigSchemaGenerator
import ksl.service.config.BuildInfo

/**
 * Builds an MCP [Server] that exposes KSL's bundled-model discovery and
 * description over the KSL service core. The server is transport-agnostic; the
 * entrypoint ([main]) attaches a stdio transport, and a future cut can attach
 * Streamable HTTP to the same server.
 *
 * The registered tools delegate to [KslMcpTools], which is independently
 * unit-tested against the real example bundles.
 */
object KslMcpServer {

    fun build(tools: KslMcpTools): Server {
        val server = Server(
            serverInfo = Implementation(name = "ksl-mcp", version = BuildInfo.version),
            options = ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(listChanged = true),
                    // Guided "do-X" workflows; the catalog can change at
                    // runtime, but the prompt *set* is fixed, so listChanged = false.
                    prompts = ServerCapabilities.Prompts(listChanged = false),
                ),
            ),
            // Turn-one orientation surfaced by MCP clients on connect: what the server is,
            // the scope boundary, "call get_started if unsure", and example asks. Single-sourced
            // from the same renderer the get_started tool/prompt use.
            instructions = KslMcpPrompts.serverInstructions(tools.availableBundles()),
        )
        registerKslTools(server, tools)
        return server
    }

    /** A string/number argument value from a tool's JSON arguments, or null (for the usage study). */
    private fun simArg(args: kotlinx.serialization.json.JsonObject?, key: String): String? {
        val p = args?.get(key) as? kotlinx.serialization.json.JsonPrimitive ?: return null
        return if (p is kotlinx.serialization.json.JsonNull) null else p.content
    }

    /** A compact, PII-free digest of a run's replication controls (e.g. `numberOfReplications=30`). */
    private fun simParamsDigest(args: kotlinx.serialization.json.JsonObject?): String? =
        listOf("numberOfReplications", "lengthOfReplication", "replicationSet")
            .mapNotNull { k -> simArg(args, k)?.let { "$k=$it" } }
            .joinToString(",").ifBlank { null }

    /**
     * The `config` argument schema for one document family, generated from its `@Serializable`
     * descriptor so an agent can discover the document's real shape instead of guessing against an
     * opaque blob. Sealed choices (design kinds, solver families, cooling schedules) surface as a
     * `oneOf` keyed by a `type` discriminator.
     *
     * The object and string forms are offered as `anyOf` — deliberately NOT as a `type` array
     * holding object and string with sibling `properties` and `required`. That older shape is what
     * broke the documented "paste a .toml" path: a json-schema to Zod converter mishandles a type
     * union that still carries `properties`/`required`, keeping the object branch and silently
     * dropping the other, so a TOML string was rejected by client-side input validation before it
     * ever reached the server — which has accepted strings all along (see
     * `KslMcpTools.configDocText`, and the capability services' decoders, which tell JSON from TOML).
     * This is the same converter bug `ConfigSchemaGenerator.asNullable` documents and works around
     * the same way. Do not "simplify" this back to a type array.
     */
    internal fun configDocumentInputSchema(documentType: String): ToolSchema {
        val descriptor = when (documentType) {
            "RunConfiguration" -> RunConfiguration.serializer().descriptor
            "OptimizationRunConfiguration" -> OptimizationRunConfiguration.serializer().descriptor
            "ExperimentConfiguration" -> ExperimentConfiguration.serializer().descriptor
            "FitConfiguration" -> FitConfiguration.serializer().descriptor
            "ModaDocument" -> ModaDocument.serializer().descriptor
            else -> null
        }
        val generated = descriptor?.let { ConfigSchemaGenerator.schemaFor(it) }
        return ToolSchema(
            properties = buildJsonObject {
                putJsonObject("config") {
                    put("description", configDocumentDescription(documentType))
                    putJsonArray("anyOf") {
                        add(
                            buildJsonObject {
                                put("type", "object")
                                generated?.get("properties")?.let { put("properties", it) }
                                generated?.get("required")?.let { put("required", it) }
                            },
                        )
                        add(buildJsonObject { put("type", "string") })
                    }
                }
                // Only the run document takes inputs: the other document types have no scenarios to
                // bind them against.
                if (documentType == "RunConfiguration") {
                    putJsonObject("inputs") {
                        put("type", "object")
                        put(
                            "description",
                            "Optional. Control and RV-parameter overrides as a flat {inputKey: value} " +
                                "map, keyed exactly as describe_model advertises (a control's keyName, " +
                                "or '<rvName>.<paramName>' for a random-variable parameter) — the same " +
                                "form run_model takes. Use {scenarioName: {inputKey: value}} to give " +
                                "different values per scenario, or a flat map to apply one set to every " +
                                "scenario. This is the short way to write what controlOverrides and " +
                                "rvOverrides express longhand; both may be used together, and expanded " +
                                "entries are appended to any already in the document.",
                        )
                    }
                }
            },
            required = listOf("config"),
        )
    }

    /**
     * The `config` description for a document family: what the argument accepts, and the scaffold
     * tool that produces a correct one. A MODA study has no scaffold tool, so its description points
     * at the value-function list and the study check instead.
     *
     * For run and optimization documents the scaffold advice is load-bearing, not politeness. A control override is a full
     * `ksl.controls.ControlData` — nine required fields — of which the engine reads only `keyName`
     * and `value`; the rest is descriptive metadata a hand-author cannot invent. Rather than relax
     * that published KSLCore DTO for the sake of this one use case, point authors at the template
     * that fills it in from the live model.
     */
    private fun configDocumentDescription(documentType: String): String {
        val template = when (documentType) {
            "OptimizationRunConfiguration" -> "optimization_template"
            "ExperimentConfiguration" -> "experiment_template"
            "FitConfiguration" -> "fit_template"
            "ModaDocument" -> null
            else -> "run_template"
        }
        // A MODA study has no scaffold tool: it names value functions, which list_value_functions gives.
        val start = if (template != null) {
            "Scaffold it with $template and edit that, rather than hand-authoring from scratch. "
        } else {
            "Take value-function names from list_value_functions and check the study with validate_moda_study. "
        }
        val controls = if (documentType == "RunConfiguration" || documentType == "OptimizationRunConfiguration") {
            "A control override carries the model's FULL control descriptor, so copy the scaffold's " +
                "block and change only its value; a distribution parameter (a mean, a rate) is an " +
                "rvOverride, not a control. "
        } else {
            ""
        }
        return "A complete $documentType document — an object with the fields below, or the same " +
            "document as a JSON or TOML string (e.g. paste the contents of a .toml file saved by a " +
            "KSL desktop app; the server accepts TOML directly). $start$controls" +
            "Sealed choices appear as a oneOf keyed by a type discriminator; shape guidance only — " +
            "validate_* remains the gate."
    }

    /**
     * Registers the KSL simulation tools and guided prompts onto an existing (possibly shared) MCP
     * server, so the same surface backs either the standalone `ksl` server (via `build`) or the
     * aggregated KSLMcpSuite.
     */
    fun registerKslTools(
        server: Server,
        tools: KslMcpTools,
        recorder: ToolUsageRecorder = ToolUsageRecorder.NONE,
        session: ksl.service.usage.ToolCallSession? = null,
    ) {
        // Route every tool registration through this local wrapper so each call is timed and
        // recorded (ok = the handler produced a non-error result) for the usage study. With the
        // default NONE recorder (the standalone server and tests) it is a no-op around addTool.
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
        // get_started heads the tool list on purpose — the "start here" entry point a model can
        // call when the user is vague, so orientation is reachable by push, not only by prompt.
        add(
            name = "get_started",
            description = "Start here. What this KSL server can do and how to ask — routes you to the " +
                "right workflow (run / experiment / optimize / fit / generate). Call this when the user " +
                "is unsure what to do, says 'help', or asks what's possible.",
            inputSchema = ToolSchema(properties = buildJsonObject {}, required = emptyList()),
            outputSchema = McpResultSchemas.bundles,
        ) { _ -> tools.getStarted() }

        add(
            name = "list_bundles",
            description = "List the KSL model bundles available to this server (structuredContent " +
                "{bundles:[...]} with id, display name, version, and the model ids each provides). " +
                "Present the full list; don't truncate.",
            inputSchema = ToolSchema(properties = buildJsonObject {}, required = emptyList()),
            outputSchema = McpResultSchemas.bundles,
        ) { _ -> tools.listBundles() }

        add(
            name = "list_models",
            description = "List the model ids provided by a bundle (structuredContent " +
                "{bundleId, models:[...]}). Present the full list; don't truncate.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("bundleId") {
                        put("type", "string")
                        put("description", "The bundle id, e.g. ksl.examples.mm1")
                    }
                },
                required = listOf("bundleId"),
            ),
            outputSchema = McpResultSchemas.models,
        ) { request -> tools.listModels(request.arguments) }

        add(
            name = "describe_model",
            description = "Describe a model: structuredContent with its task kinds (supportedApps), " +
                "responses, and JSON Schemas for run arguments and outputs (catalog-led when the model " +
                "nominates a curated set). When reporting, list the responses and the input keys the agent " +
                "may set; don't omit any.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("bundleId") { put("type", "string") }
                    putJsonObject("modelId") { put("type", "string") }
                },
                required = listOf("bundleId", "modelId"),
            ),
            outputSchema = McpResultSchemas.modelDescriptor,
        ) { request -> tools.describeModel(request.arguments) }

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
            name = "run_optimization",
            description = "Run a simulation-optimization (stochastic hill climbing) over a bundled " +
                "model: minimize/maximize a response over numeric decision variables. Returns structuredContent " +
                "with the best solution and iteration trace. When reporting, give the best decision-variable " +
                "values and the objective achieved, the number of iterations evaluated, and the direction. " +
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
                    putJsonObject("maxIterations") { put("type", "integer") }
                    putJsonObject("replicationsPerEvaluation") { put("type", "integer") }
                    putJsonObject("maximize") { put("type", "boolean") }
                },
                required = listOf("bundleId", "modelId", "objectiveResponse", "inputs"),
            ),
            outputSchema = McpResultSchemas.run,
        ) { request -> tools.runOptimization(request.arguments) }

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

        // The real per-field schema for each document family, including the object-or-string
        // `anyOf` that keeps the documented "paste a .toml" path working. See
        // configDocumentInputSchema for why the shape is what it is.
        val configDocSchema = { documentType: String -> configDocumentInputSchema(documentType) }

        add(
            name = "run_config",
            description = "Run a complete RunConfiguration document (single run or scenario batch) as " +
                "authored. The full-fidelity path; the document is validated before running. Returns " +
                "structuredContent with the full result; report every response (or design point) with its statistics.",
            inputSchema = configDocSchema("RunConfiguration"),
            outputSchema = McpResultSchemas.run,
        ) { request -> tools.runConfig(request.arguments) }

        add(
            name = "run_optimization_config",
            description = "Run a complete OptimizationRunConfiguration document as authored, validated first. " +
                "Returns structuredContent with the best solution and iteration trace; report the best inputs, " +
                "the objective achieved, and the iteration count.",
            inputSchema = configDocSchema("OptimizationRunConfiguration"),
            outputSchema = McpResultSchemas.run,
        ) { request -> tools.runOptimizationConfig(request.arguments) }

        val modelArgsSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("bundleId") { put("type", "string") }
                putJsonObject("modelId") { put("type", "string") }
            },
            required = listOf("bundleId", "modelId"),
        )

        add(
            name = "experiment_template",
            description = "Get a ready-to-edit ExperimentConfiguration document scaffold for a model " +
                "(a two-level factorial over its first two numeric controls). The text is the document to " +
                "edit; structuredContent.document is the same parsed. Edit it and submit to experiment_config.",
            inputSchema = modelArgsSchema,
            outputSchema = McpResultSchemas.document,
        ) { request -> tools.experimentTemplate(request.arguments) }

        add(
            name = "auto_layout",
            description = "Generate the richest available animation layout for a bundled model — the same 'Auto " +
                "Layout' the desktop animation app produces. With a run's captured trace (pass its resultId; the " +
                "run must have tracing on) it mines real positions, observed extent, flow-order placement, mover " +
                "homes, conveyor anchors and storages, and stamps the model's faithful obstacle/grid geometry and " +
                "located anchors; without a trace it returns the static model scaffold. 'source' is AUTO (default: " +
                "trace when available, else scaffold) or MODEL (force the scaffold). 'format' is json (default) or " +
                "toml. The layout comes with an area for each part of the model that holds what it draws, nested as " +
                "the parts are, for a viewer to outline or collapse. The text is the editable layout document; check " +
                "edits with validate_animation_layout and " +
                "preview with render_animation_layout, then render_animation_html to make it playable.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("bundleId") { put("type", "string") }
                    putJsonObject("modelId") { put("type", "string") }
                    putJsonObject("resultId") { put("type", "string"); put("description", "A traced run to mine (AUTO). Omit for the scaffold.") }
                    putJsonObject("source") { put("type", "string"); put("description", "AUTO (default) or MODEL (force the scaffold).") }
                    putJsonObject("format") { put("type", "string"); put("description", "json (default) or toml") }
                },
                required = listOf("bundleId", "modelId"),
            ),
            outputSchema = McpResultSchemas.document,
        ) { request -> tools.autoLayout(request.arguments) }

        add(
            name = "validate_animation_layout",
            description = "Validate a (possibly edited) animation layout against a model's structure: reports " +
                "unmatched queue / resource / movable-resource / response / selector bindings, each with a " +
                "nearest-name 'did you mean' hint, so a binding that would silently animate nothing is caught " +
                "at author time. Station and objectClass names are NOT checked here — they bind to a produced " +
                "trace, not static structure. It also checks the layout's layers, areas and views: names used twice, " +
                "a member the layout lacks or listed twice, an area held by one that is missing or that it holds, a " +
                "view naming a layer or area there is not, and an empty frame or part of the run. 'layout' is a JSON " +
                "or TOML AnimationLayout.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("bundleId") { put("type", "string") }
                    putJsonObject("modelId") { put("type", "string") }
                    putJsonObject("layout") { put("type", "string"); put("description", "A JSON or TOML AnimationLayout.") }
                },
                required = listOf("bundleId", "modelId", "layout"),
            ),
            outputSchema = McpResultSchemas.animationLayoutValidation,
        ) { request -> tools.validateAnimationLayout(request.arguments) }

        add(
            name = "render_animation_layout",
            description = "Render a proposed or edited animation layout to a static PNG preview so you can see " +
                "the placement — the propose (auto_layout) → render → look → revise " +
                "loop. Returns the image inline plus a downloadable artifact (get_artifact). Draws every placed " +
                "element at rest, as the animation app's Layout tab and the browser player draw it before a run, " +
                "with the layout's title and legend; images are not loaded, so an image is drawn as its shape or " +
                "colour. It is a static preview, not the live animation. " +
                "'layout' is a JSON or TOML AnimationLayout. The image is 1200 pixels wide with its height fitted " +
                "to the layout unless 'width' and 'height' are given. A layout styles a guide path and routes a " +
                "conveyor but does not carry the model's geometry: pass the bundleId and modelId it was made for " +
                "and the model's guide paths (with their transporters at their home bases) and conveyor cells " +
                "are drawn as a run draws them.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("layout") { put("type", "string"); put("description", "A JSON or TOML AnimationLayout.") }
                    putJsonObject("bundleId") {
                        put("type", "string"); put("description", "Optional: the model's bundle, to draw its guide paths and conveyors.")
                    }
                    putJsonObject("modelId") {
                        put("type", "string"); put("description", "Optional: the model, to draw its guide paths and conveyors.")
                    }
                    putJsonObject("width") {
                        put("type", "integer"); put("description", "Optional: the image width in pixels (200 to 4000; default 1200).")
                    }
                    putJsonObject("height") {
                        put("type", "integer"); put("description", "Optional: the image height in pixels (200 to 4000; default fitted to the layout).")
                    }
                },
                required = listOf("layout"),
            ),
            outputSchema = McpResultSchemas.artifacts,
        ) { request -> tools.renderAnimationLayout(request.arguments) }

        // ----- a model's working layouts: the file the animation app opens, edited turn by turn -----

        fun modelName(desc: String) = buildJsonObject { put("type", "string"); put("description", desc) }
        val modelAndLayout = buildJsonObject {
            put("model", modelName("The model's own name, the modelName describe_model reports (often not its id in the bundle), as the animation app names its folder: <workspace>/KSLAnimation/<model>/layouts."))
            put("name", modelName("The layout's name, without .lay.toml: one file name, not starting with '.'."))
        }

        server.addTool(
            name = "get_animation_playbook",
            description = "The guide to polishing a model's animation layout: the loop to follow with the modeler, " +
                "the defects to fix and in what order, what each fix needs from the run, and which tools do each " +
                "step. Read it before proposing a layout.",
            inputSchema = ToolSchema(properties = buildJsonObject {}, required = emptyList()),
            outputSchema = McpResultSchemas.animationPlaybook,
            toolAnnotations = McpToolBehaviour.of("get_animation_playbook"),
        ) { tools.getAnimationPlaybook() }

        add(
            name = "list_animation_layouts",
            description = "List a model's working layouts — the files the desktop animation app opens — each with " +
                "its saved versions, most recent first.",
            inputSchema = ToolSchema(
                properties = buildJsonObject { put("model", modelAndLayout["model"]!!) },
                required = listOf("model"),
            ),
            outputSchema = McpResultSchemas.animationLayouts,
        ) { request -> tools.listAnimationLayouts(request.arguments) }

        add(
            name = "open_animation_layout",
            description = "Read a model's working layout as TOML, with the path of its file. Each turn of polishing " +
                "starts from this, because the modeler may have edited it by hand in the app since.",
            inputSchema = ToolSchema(properties = modelAndLayout, required = listOf("model", "name")),
            outputSchema = McpResultSchemas.animationLayoutText,
        ) { request -> tools.openAnimationLayout(request.arguments) }

        add(
            name = "save_animation_layout",
            description = "Make a layout (JSON or TOML, e.g. from auto_layout) a model's working layout: the file " +
                "the desktop animation app opens, and reloads when it is open. Replaces a layout of that name; " +
                "save a version first (save_layout_version) to keep the old one.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    modelAndLayout.forEach { (k, v) -> put(k, v) }
                    putJsonObject("layout") { put("type", "string"); put("description", "A JSON or TOML AnimationLayout.") }
                },
                required = listOf("model", "name", "layout"),
            ),
            outputSchema = McpResultSchemas.animationLayoutSaved,
        ) { request -> tools.saveAnimationLayout(request.arguments) }

        add(
            name = "edit_animation_layout",
            description = "Change a layout one named edit at a time, all or none: a list where one edit names " +
                "something the layout lacks changes nothing. Give 'model' and 'name' to edit a working layout in " +
                "place (the app reloads it), or 'layout' text to get the edited text back. The reply lists what each " +
                "edit changed, which is the account to give the modeler. Each operation is an object with 'op':\n" +
                "- move {kind, name, x, y}; add {kind, name, x, y}; remove {kind, name}\n" +
                "- label {kind, name, text, dx, dy, visible, valueDx, valueDy, valueVisible}: retitle, nudge or hide\n" +
                "- queue {name, growthDegrees, spacing, maxShown}; resource {name, size, showValue}\n" +
                "- storage {name, style (progress_belt, packed_region, line, pile, count), width, height, " +
                "growthDegrees, spacing, maxShown, capacity, byType, label}\n" +
                "- display {name, display (value, bar, plot, summary, histogram), x, y, discrete}\n" +
                "- entityStyle {type, shape (circle, square, triangle, diamond, image), color, size, image}\n" +
                "- stateColor {state, color}; processColor {process, color}; canvas {width, height}; title {title}\n" +
                "- bar {name, maxValue, color, width, height}; plot {name, color, window, width, height}: a response " +
                "already shown that way\n" +
                "- caption {text, x, y, fontSize, color}: text drawn on the layout; clock {x, y, label, format, fontSize}\n" +
                "- mover {name, color}; transporter {name, color}; route {from, to}: a straight route between two " +
                "placed locations or stations\n" +
                "kind is queue, resource, station, location, response, counter or movable_resource; move and " +
                "remove also take storage. A field left out keeps its value. Colours are #rrggbb.\n" +
                "Layers, areas and views, for a viewer to hide, collapse and frame parts of a large layout. A member is " +
                "{kind, name} with kind queue, resource, station, location, storage, conveyor, mover, guide_path, " +
                "transporter, entity_type, route, space, background, clock, bar, plot, value, summary or histogram (a " +
                "background shape or clock is named by its place in its list, from 0); a rectangle is {minX, minY, " +
                "maxX, maxY}:\n" +
                "- layer {name, members, visible}: members join it and leave any other layer; layers draw in order\n" +
                "- area {name, members, parent, boundary, title, outlined}: likewise for areas; an area held by another " +
                "names it as parent; a collapsed area is drawn as a block with its title and entity count\n" +
                "- view {name, frame, area, hiddenLayers, collapsedAreas, start, end, projection, corner}: what a " +
                "viewer shows; it frames its frame, else its area; the first view is the home view. projection is " +
                "plan (from above, the default) or isometric (from above one corner, things standing up); corner is " +
                "south-east (the default), north-east, north-west or south-west, for an isometric view only\n" +
                "- takeOut {members}; removeLayer {name}; removeArea {name}; removeView {name}\n" +
                "- appearance {kind, name, height, rotation, asset, idleAsset, busyAsset, failedAsset, inactiveAsset}: " +
                "how tall a member is (world units), the way it faces (degrees from the x axis toward y, clockwise on " +
                "screen; the whole element turns about its position with its parts, a mover faces it until it first " +
                "moves) and the 3D model that stands for it (the per-state models are for a resource). Height: " +
                "resource, station, storage, mover, transporter, entity_type. Rotation: resource, station, storage, " +
                "mover, and a background image. Asset: resource, station, mover, transporter, entity_type. Null clears " +
                "a value\n" +
                "- worldScale {metres}: the length of one layout unit in metres; null removes it\n" +
                "Removing an element takes it out of its layer and area, and drops its appearance.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    modelAndLayout.forEach { (k, v) -> put(k, v) }
                    putJsonObject("layout") { put("type", "string"); put("description", "Instead of model and name: a JSON or TOML AnimationLayout.") }
                    putJsonObject("operations") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "object") }
                        put("description", "The edits, applied in order.")
                    }
                },
                required = listOf("operations"),
            ),
            outputSchema = McpResultSchemas.animationLayoutEdit,
        ) { request -> tools.editAnimationLayout(request.arguments) }

        val diagnosticRun = buildJsonObject {
            put("type", "string")
            put("description", "A run captured with tracing enabled (run_model with tracing=true), to judge the layout " +
                "during the run: without one only what shows at rest is checked.")
        }
        add(
            name = "check_animation_layout",
            description = "The defects in an animation layout, judged at rest and at moments across a run: elements, " +
                "displays or labels drawn over one another, a label drawn over a resource's or storage's block, a " +
                "process that reads right to left, a queue that grows into " +
                "its resource, starts under it, or is drawn shorter or far longer than it gets, a colour that means a " +
                "state, a route travelled but not drawn, elements too small for the arrangement. Each finding has a " +
                "message for the modeler and, where one can be worked out, its fix as edit_animation_layout operations, " +
                "so any one fix can be made on its own. It also finds an area's member drawn outside the area's " +
                "boundary, and a thing inside an area that the area does not hold. Give 'model' and 'name' (a working " +
                "layout) or 'layout' text.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    modelAndLayout.forEach { (k, v) -> put(k, v) }
                    putJsonObject("layout") { put("type", "string"); put("description", "Instead of model and name: a JSON or TOML AnimationLayout.") }
                    put("resultId", diagnosticRun)
                    putJsonObject("view") {
                        put("type", "string")
                        put("description", "Optional: the name of one of the layout's views, to judge the layout as that view " +
                            "shows it (its frame, its part of the run, without what it hides or collapses). Without it the " +
                            "whole layout is judged.")
                    }
                    putJsonObject("projection") {
                        put("type", "string"); put("enum", buildJsonArray { add("plan"); add("isometric") })
                        put("description", "Optional: \"isometric\" to judge the layout as the isometric view draws it, which also " +
                            "finds things hidden behind a resource's raised block; default as the view says, plan without one.")
                    }
                },
                required = emptyList(),
            ),
            outputSchema = McpResultSchemas.animationLayoutCheck,
        ) { request -> tools.checkAnimationLayout(request.arguments) }

        add(
            name = "tidy_animation_layout",
            description = "Make the fixes check_animation_layout works out for a model's working layout, one at a time, " +
                "keeping each only when its defect is gone and nothing that passed before fails, then save it (the app " +
                "reloads it). The reply lists what was changed, the account to give the modeler, and what is left for a " +
                "person to decide. Save a version first (save_layout_version) so the tidy can be undone.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    modelAndLayout.forEach { (k, v) -> put(k, v) }
                    put("resultId", diagnosticRun)
                },
                required = listOf("model", "name"),
            ),
            outputSchema = McpResultSchemas.animationLayoutTidy,
        ) { request -> tools.tidyAnimationLayout(request.arguments) }

        add(
            name = "save_layout_version",
            description = "Keep a named copy (a version) of a model's working layout, so it can be restored later " +
                "(\"I liked the previous one\"). Save one before each round of changes. Replaces a version of that name.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    modelAndLayout.forEach { (k, v) -> put(k, v) }
                    putJsonObject("version") { put("type", "string"); put("description", "The version's name: any name of one file, not starting with '.'.") }
                },
                required = listOf("model", "name", "version"),
            ),
            outputSchema = McpResultSchemas.animationLayoutVersion,
        ) { request -> tools.saveLayoutVersion(request.arguments) }

        add(
            name = "restore_layout_version",
            description = "Make a saved version a model's working layout again, replacing the working layout (the " +
                "app reloads it). Save the current one as a version first to keep it.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    modelAndLayout.forEach { (k, v) -> put(k, v) }
                    putJsonObject("version") { put("type", "string") }
                },
                required = listOf("model", "name", "version"),
            ),
            outputSchema = McpResultSchemas.animationLayoutVersion,
        ) { request -> tools.restoreLayoutVersion(request.arguments) }

        add(
            name = "get_trace_facts",
            description = "What a traced run's trace says about the run, for laying out or polishing its " +
                "animation: each resource's capacity, flow rank and queue; each queue's longest length and when " +
                "it first reached it; network stations in flow order; routes between locations; the most each " +
                "storage held; the types that move and the states agents report; and the run's span, when " +
                "something first and last happens, and its longest stretch with nothing happening. Read these " +
                "rather than guess: a machine's width follows its capacity, a queue's length its peak, and the " +
                "moments worth drawing (render_animation_frames) are when queues peak, not evenly spread times. " +
                "The run must have been captured with tracing enabled.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("resultId") { put("type", "string"); put("description", "A run captured with tracing enabled.") }
                },
                required = listOf("resultId"),
            ),
            outputSchema = McpResultSchemas.traceFacts,
        ) { request -> tools.getTraceFacts(request.arguments) }

        add(
            name = "render_animation_frames",
            description = "Draw a traced run at chosen moments, as the animation shows them: the way to see a " +
                "layout in motion (queues filling, movers travelling, displays changing) and check it without a " +
                "viewer. Give 'times' (simulated times within the run) or 'count' (default 6, at most 24, spread " +
                "evenly from start to end). Pass 'model' and 'layoutName' to draw with a working layout, or " +
                "'layout' (JSON or TOML) to draw with that; otherwise one is " +
                "proposed from the trace. The frames are saved as the run's artifacts (frames/frame-NN.png); the " +
                "first three come back inline as images and every frame as a link. Images are 1200 pixels wide " +
                "with the height fitted to the layout unless 'width' and 'height' are given. The run must have " +
                "been captured with tracing enabled.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("resultId") { put("type", "string"); put("description", "A run captured with tracing enabled.") }
                    putJsonObject("times") {
                        put("type", "array"); putJsonObject("items") { put("type", "number") }
                        put("description", "Optional: the simulated times to draw (at most 24).")
                    }
                    putJsonObject("count") {
                        put("type", "integer"); put("description", "Optional: how many evenly spread frames when no times are given (default 6).")
                    }
                    putJsonObject("layout") { put("type", "string"); put("description", "Optional: a JSON or TOML AnimationLayout.") }
                    putJsonObject("model") { put("type", "string"); put("description", "Optional, with layoutName: draw with this model's working layout; the model's own name, as describe_model reports it.") }
                    putJsonObject("layoutName") { put("type", "string"); put("description", "Optional, with model: the working layout's name.") }
                    putJsonObject("width") { put("type", "integer"); put("description", "Optional: image width in pixels (200 to 4000).") }
                    putJsonObject("height") { put("type", "integer"); put("description", "Optional: image height in pixels (200 to 4000).") }
                    putJsonObject("view") {
                        put("type", "string")
                        put("description", "Optional: the name of one of the layout's views to draw as it shows the layout: " +
                            "its frame, without its hidden layers, its collapsed areas as blocks. Default: the home view, " +
                            "the first listed, or the whole layout when it has no views.")
                    }
                    putJsonObject("projection") {
                        put("type", "string"); put("enum", buildJsonArray { add("plan"); add("isometric") })
                        put("description", "Optional: \"isometric\" to draw the frames from above one corner, with resources " +
                            "as raised blocks and moving things standing up, or \"plan\" for straight above. Default: as the " +
                            "view says, plan for a layout with no views.")
                    }
                },
                required = listOf("resultId"),
            ),
            outputSchema = McpResultSchemas.frames,
        ) { request -> tools.renderAnimationFrames(request.arguments) }

        add(
            name = "render_animation_html",
            description = "Turn a captured run into ONE self-contained web page — the animation, its layout and " +
                "the player all inside a single HTML file that plays in any browser with no server and no KSL " +
                "install, so it can be mailed, posted to a course site or kept as a record. This is the payoff " +
                "step after auto_layout → validate_animation_layout → render_animation_layout: once a layout " +
                "looks right, this makes it playable. 'resultId' is a run captured with tracing enabled (it must " +
                "have produced a .atf). 'layout' is the JSON or TOML AnimationLayout to view it through — usually " +
                "the one you just polished; omit it and a layout is scaffolded from the trace. Returns a " +
                "downloadable artifact (get_artifact, name=animation.html).",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("resultId") { put("type", "string"); put("description", "A run captured with tracing enabled.") }
                    putJsonObject("layout") { put("type", "string"); put("description", "A JSON or TOML AnimationLayout; omit to scaffold one from the trace.") }
                    putJsonObject("title") { put("type", "string"); put("description", "Page title; defaults to the resultId.") }
                    putJsonObject("autoPlay") { put("type", "string"); put("description", "\"false\" to open paused; defaults to playing.") }
                    putJsonObject("view") { put("type", "string"); put("description", "Optional: the name of the layout's view the page opens on; defaults to its home view, the first listed.") }
                    putJsonObject("projection") {
                        put("type", "string"); put("enum", buildJsonArray { add("plan"); add("isometric") })
                        put("description", "Optional: \"isometric\" or \"plan\", how the page draws the view; default as the view says, plan for a layout with no views.")
                    }
                },
                required = listOf("resultId"),
            ),
            outputSchema = McpResultSchemas.artifacts,
        ) { request -> tools.renderAnimationHtml(request.arguments) }

        add(
            name = "bundle_authoring_candidates",
            description = "Start authoring a model bundle from a builders JAR (a JAR of ModelBuilderIfc classes): " +
                "returns each discoverable model's annotatable inputs (controls + RV parameters) and outputs, " +
                "with the context you need to name them well — the @KSLControl comment, current value, bounds, " +
                "owning element, and (for an RV) its distribution class. Use this, then compose a bundle-authoring " +
                "payload (good display names, descriptions, units, ranking; a supportedApps classification; the " +
                "bundle identity) and call preview_bundle_authoring then assemble_bundle. 'buildersJarPath' is a " +
                "path on the server's filesystem.",
            inputSchema = ToolSchema(
                properties = buildJsonObject { putJsonObject("buildersJarPath") { put("type", "string") } },
                required = listOf("buildersJarPath"),
            ),
            outputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("models") { put("type", "array"); put("description", "Discoverable models: {builderClass, defaultModelId, inputs:[{key,kind,currentValue,lowerBound,upperBound,comment,element,elementPath,rvClass,…}], outputs:[name]}.") }
                    putJsonObject("discoveryErrors") { put("type", "array") }
                },
                required = listOf("models"),
            ),
        ) { request -> tools.bundleAuthoringCandidates(request.arguments) }

        val bundleAuthoringInput = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("buildersJarPath") { put("type", "string") }
                putJsonObject("authoring") {
                    put("type", "object")
                    put("description", "The authoring payload: {identity:{bundleId (required), displayName, description, " +
                        "version, author, license, tags:[…]}, models:[{builderClass (matches a candidate), modelId, " +
                        "displayName, description, include, supportedApps:[SINGLE|SCENARIO|EXPERIMENT|SIMOPT], " +
                        "catalog:{inputs:[{key,displayName,description,unit}], outputs:[{name,displayName,description,unit}]}}]}. " +
                        "Catalog list order conveys priority.")
                }
                putJsonObject("outputPath") { put("type", "string"); put("description", "Bundle JAR output path (default <stem>-bundle.jar).") }
            },
            required = listOf("buildersJarPath", "authoring"),
        )
        val bundleValidationOutput = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("ok") { put("type", "boolean") }
                putJsonObject("errorCount") { put("type", "integer") }
                putJsonObject("warningCount") { put("type", "integer") }
                putJsonObject("output") { put("type", "string"); put("description", "The assembled bundle path (assemble_bundle only, when ok).") }
                putJsonObject("findings") { put("type", "array"); put("description", "{severity (ERROR|WARNING|INFO), locus, message, suggestion?}.") }
            },
            required = listOf("ok", "findings"),
        )

        add(
            name = "preview_bundle_authoring",
            description = "Dry-run an authoring payload against a builders JAR: apply it and validate WITHOUT writing, " +
                "returning the findings (unresolved catalog keys, an invalid bundleId, a supportedApps claim the model " +
                "can't back). Fix errors, then assemble_bundle.",
            inputSchema = bundleAuthoringInput,
            outputSchema = bundleValidationOutput,
        ) { request -> tools.previewBundleAuthoring(request.arguments) }

        add(
            name = "assemble_bundle",
            description = "Assemble a runnable model bundle JAR from a builders JAR + an authoring payload — its " +
                "catalog (display names/descriptions/units), per-model supportedApps classification, and identity " +
                "become the bundle's bundle.toml + per-model catalog.toml/descriptor.json. Refuses to write if " +
                "validation finds any error (returns the findings). The result's 'output' is the bundle path.",
            inputSchema = bundleAuthoringInput,
            outputSchema = bundleValidationOutput,
        ) { request -> tools.assembleBundle(request.arguments) }

        add(
            name = "experiment_config",
            description = "Run a complete ExperimentConfiguration document (factors + design) as authored, " +
                "validated first. Returns structuredContent with per-design-point results; when reporting, " +
                "present every design point with its response means (deeper detail via get_design_point).",
            inputSchema = configDocSchema("ExperimentConfiguration"),
            outputSchema = McpResultSchemas.run,
        ) { request -> tools.experimentConfig(request.arguments) }

        add(
            name = "validate_experiment_config",
            description = "Validate an ExperimentConfiguration document without running it. Returns " +
                "structuredContent {valid, errors[], warnings[]}. Report the verdict: state VALID, or list " +
                "EVERY error with its field path; never silently pass.",
            inputSchema = configDocSchema("ExperimentConfiguration"),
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
            name = "optimization_template",
            description = "Get a ready-to-edit OptimizationRunConfiguration document scaffold for a model " +
                "(a placeholder single decision variable over its first numeric control, minimizing its " +
                "first response with stochastic hill climbing). The bounds are a finite placeholder — edit " +
                "them, the objective, the solver, and the budget, then submit to run_optimization_config. " +
                "The text is the document; structuredContent.document is the same parsed.",
            inputSchema = modelArgsSchema,
            outputSchema = McpResultSchemas.document,
        ) { request -> tools.optimizationTemplate(request.arguments) }

        add(
            name = "validate_run_config",
            description = "Validate a RunConfiguration document without running it. Returns structuredContent " +
                "{valid, errors[], warnings[]}. Report the verdict: state VALID, or list EVERY error with its " +
                "field path; never silently pass.",
            inputSchema = configDocSchema("RunConfiguration"),
            outputSchema = McpResultSchemas.validation,
        ) { request -> tools.validateRun(request.arguments) }

        add(
            name = "validate_optimization_config",
            description = "Validate an OptimizationRunConfiguration document without running it. Returns " +
                "structuredContent {valid, errors[], warnings[]}. Report the verdict: state VALID, or list " +
                "EVERY error with its field path; never silently pass.",
            inputSchema = configDocSchema("OptimizationRunConfiguration"),
            outputSchema = McpResultSchemas.validation,
        ) { request -> tools.validateOptimization(request.arguments) }

        add(
            name = "preview_run_config",
            description = "Preview a RunConfiguration without running it: structuredContent with the canonical " +
                "(normalized) document and its workload — scenario count and replication budget. Report the " +
                "cost before running.",
            inputSchema = configDocSchema("RunConfiguration"),
            outputSchema = McpResultSchemas.preview,
        ) { request -> tools.previewRun(request.arguments) }

        add(
            name = "preview_optimization_config",
            description = "Preview an OptimizationRunConfiguration: structuredContent with the canonical " +
                "document and its cost — solver, max iterations, replications per evaluation, decision " +
                "variables, and a lower-bound replication estimate. Report the cost before running.",
            inputSchema = configDocSchema("OptimizationRunConfiguration"),
            outputSchema = McpResultSchemas.preview,
        ) { request -> tools.previewOptimization(request.arguments) }

        add(
            name = "preview_experiment_config",
            description = "Preview an ExperimentConfiguration: structuredContent with the canonical document " +
                "and its cost — factor count, design type, design-point count (the 2^k blow-up), and total " +
                "replications. Report the cost before running.",
            inputSchema = configDocSchema("ExperimentConfiguration"),
            outputSchema = McpResultSchemas.preview,
        ) { request -> tools.previewExperiment(request.arguments) }

        add(
            name = "preview_fit_config",
            description = "Preview a FitConfiguration: structuredContent with the canonical document and its " +
                "cost — distribution kind, data source, dataset and estimator counts, and whether bootstrap " +
                "is enabled. Report the cost before running.",
            inputSchema = configDocSchema("FitConfiguration"),
            outputSchema = McpResultSchemas.preview,
        ) { request -> tools.previewFit(request.arguments) }

        // ----- multi-objective decision studies -----

        server.addTool(
            name = "list_value_functions",
            description = "The value functions a MODA study may name for turning a raw score into a value in " +
                "[0,1]. Call this before writing a study, so its metrics name functions that exist rather " +
                "than plausible-sounding ones that do not.",
            inputSchema = ToolSchema(properties = buildJsonObject {}, required = emptyList()),
            outputSchema = McpResultSchemas.valueFunctions,
            toolAnnotations = McpToolBehaviour.of("list_value_functions"),
        ) { tools.listValueFunctions() }

        server.addTool(
            name = "validate_moda_study",
            description = "Check a MODA study document without running it. structuredContent reports whether " +
                "the study can be run (valid), its problems (errors) and its remarks (warnings), each with the " +
                "path of the part of the document it concerns and a code. A study that is merely unwise still " +
                "reports as valid, with the remarks as warnings.",
            inputSchema = configDocSchema("ModaDocument"),
            outputSchema = McpResultSchemas.modaValidation,
            toolAnnotations = McpToolBehaviour.of("validate_moda_study"),
        ) { request -> tools.validateModaStudy(request.arguments) }

        server.addTool(
            name = "run_moda_study",
            description = "Run a MODA study: compare alternatives on several weighted metrics at once and " +
                "report which one the study points to, the order behind that, and each metric's contribution. " +
                "Answered in one call because a study over data held in the document finishes in " +
                "milliseconds. Metrics that turned out to separate nothing are flagged, since a metric every " +
                "alternative ties on carries no information and changes no order.",
            inputSchema = configDocSchema("ModaDocument"),
            outputSchema = McpResultSchemas.modaResult,
            toolAnnotations = McpToolBehaviour.of("run_moda_study"),
        ) { request -> tools.runModaStudy(request.arguments) }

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

        val documentKeySchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("kind") { put("type", "string"); put("description", "run | experiment | optimization | fit | layout") }
                putJsonObject("name") { put("type", "string") }
            },
            required = listOf("kind", "name"),
        )
        add(
            name = "save_document",
            description = "Save an authored document under a name so it persists across sessions and can be " +
                "reloaded/restarted — a run/experiment/optimization/fit config, or an animation layout. 'kind' " +
                "is run | experiment | optimization | fit | layout; 'content' is the document text.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("kind") { put("type", "string"); put("description", "run | experiment | optimization | fit | layout") }
                    putJsonObject("name") { put("type", "string") }
                    putJsonObject("content") { put("type", "string"); put("description", "The document text (JSON/TOML).") }
                },
                required = listOf("kind", "name", "content"),
            ),
            outputSchema = ToolSchema(
                properties = buildJsonObject { putJsonObject("kind") { put("type", "string") }; putJsonObject("name") { put("type", "string") }; putJsonObject("path") { put("type", "string") } },
                required = listOf("name"),
            ),
        ) { request -> tools.saveDocument(request.arguments) }

        add(
            name = "export_layout",
            description = "Write an animation layout as a .lay.toml (or .lay.json) file the desktop animation app " +
                "can open directly. Unlike save_document (server document store, bare name), this writes a proper " +
                "extension-typed layout file into 'dir' — point it at the app's " +
                "<workspace>/KSLAnimation/<ModelName>/layouts/ folder to have it auto-listed. 'format' is toml " +
                "(default, the app's convention) or json.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("layout") { put("type", "string"); put("description", "A JSON or TOML AnimationLayout.") }
                    putJsonObject("name") { put("type", "string"); put("description", "Base file name; the .lay.toml/.lay.json suffix is added.") }
                    putJsonObject("dir") { put("type", "string"); put("description", "Target directory (e.g. the app's .../KSLAnimation/<ModelName>/layouts).") }
                    putJsonObject("format") { put("type", "string"); put("description", "toml (default) or json") }
                },
                required = listOf("layout", "name", "dir"),
            ),
            outputSchema = ToolSchema(
                properties = buildJsonObject { putJsonObject("path") { put("type", "string") }; putJsonObject("format") { put("type", "string") } },
                required = listOf("path"),
            ),
        ) { request -> tools.exportLayout(request.arguments) }

        add(
            name = "load_document",
            description = "Load a previously saved document (by kind + name) back as text — ready to submit to " +
                "run_config / experiment_config / run_optimization_config, or to render/validate for a layout.",
            inputSchema = documentKeySchema,
            outputSchema = ToolSchema(
                properties = buildJsonObject { putJsonObject("kind") { put("type", "string") }; putJsonObject("name") { put("type", "string") }; putJsonObject("content") { put("type", "string") } },
                required = listOf("content"),
            ),
        ) { request -> tools.loadDocument(request.arguments) }

        add(
            name = "list_documents",
            description = "List the saved documents (configs + layouts), optionally filtered by 'kind'.",
            inputSchema = ToolSchema(
                properties = buildJsonObject { putJsonObject("kind") { put("type", "string"); put("description", "Optional filter: run | experiment | optimization | fit | layout.") } },
                required = emptyList(),
            ),
            outputSchema = ToolSchema(
                properties = buildJsonObject { putJsonObject("documents") { put("type", "array"); put("description", "{kind, name, bytes, path}.") } },
                required = listOf("documents"),
            ),
        ) { request -> tools.listDocuments(request.arguments) }

        add(
            name = "delete_document",
            description = "Delete a saved document by kind + name.",
            inputSchema = documentKeySchema,
            outputSchema = ToolSchema(
                properties = buildJsonObject { putJsonObject("deleted") { put("type", "boolean") } },
                required = listOf("deleted"),
            ),
        ) { request -> tools.deleteDocument(request.arguments) }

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

        add(
            name = "fit_dataset",
            description = "Fit candidate probability distributions to a numeric dataset. Candidates are ranked by " +
                "MODA (multi-objective) over weighted metrics. Returns structuredContent with the recommended " +
                "family and the full ranked candidates. When reporting, lead with the recommended fit, then " +
                "present the FULL ranking including each candidate's scaled MODA score (weightedValue) and " +
                "average ranking — that is the recommendation basis — plus parameters and goodness-of-fit; " +
                "preserve the numeric values, do not show only the top fit. For the full scaled per-metric MODA " +
                "matrix, call get_fit_scoring; for the full HTML report (with diagnostic plots when a display is " +
                "available), call get_fit_report — both with the resultId.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("data") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "number") }
                        put("description", "The observations to fit.")
                    }
                    putJsonObject("name") {
                        put("type", "string")
                        put("description", "Optional dataset name (default 'dataset').")
                    }
                    putJsonObject("kind") {
                        put("type", "string")
                        put("description", "CONTINUOUS (default) or DISCRETE.")
                    }
                },
                required = listOf("data"),
            ),
            outputSchema = McpResultSchemas.fit,
        ) { request -> tools.fitDataset(request.arguments) }

        val fitKindSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("kind") {
                    put("type", "string")
                    put("description", "CONTINUOUS (default) or DISCRETE.")
                }
            },
            required = emptyList(),
        )

        add(
            name = "fit_template",
            description = "Get a ready-to-edit FitConfiguration document scaffold for a kind " +
                "(CONTINUOUS/DISCRETE): an inline data source to fill plus catalog-default estimators. " +
                "The text is the document to edit; structuredContent.document is the same parsed. " +
                "Edit it and submit to fit_config.",
            inputSchema = fitKindSchema,
            outputSchema = McpResultSchemas.document,
        ) { request -> tools.fitTemplate(request.arguments) }

        add(
            name = "fit_config",
            description = "Fit candidate distributions from a complete FitConfiguration document " +
                "(any data source: inline, delimited file, generated RV, or database), validated first. " +
                "Candidates are ranked by MODA over weighted metrics. Returns structuredContent with the " +
                "recommended family and the full ranked candidates; report the recommendation and the complete " +
                "ranking including each candidate's scaled MODA score (weightedValue) and average ranking, plus " +
                "parameters and goodness-of-fit. Full scaled per-metric MODA matrix via get_fit_scoring.",
            inputSchema = configDocSchema("FitConfiguration"),
            outputSchema = McpResultSchemas.fit,
        ) { request -> tools.fitConfig(request.arguments) }

        add(
            name = "get_fit_scoring",
            description = "Get the full MODA scoring for a retained continuous fit result by resultId: the " +
                "metrics (with weights and direction), each candidate distribution's scaled score per metric, " +
                "and the per-metric ranks — the scaled-scores matrix behind the fit ranking. Continuous fits only.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("resultId") { put("type", "string"); put("description", "A retained fit result id.") }
                },
                required = listOf("resultId"),
            ),
            outputSchema = McpResultSchemas.fitScoring,
        ) { request -> tools.getFitScoring(request.arguments) }

        add(
            name = "get_fit_report",
            description = "Render the full HTML report for a retained distribution fit — data summary, shift " +
                "analysis, ranked fits, MODA scoring, goodness-of-fit, and the diagnostic plots (density, ECDF, " +
                "Q-Q, P-P) WHEN a graphical display is available — to a file, returning its path to open in a " +
                "browser. In a headless environment it degrades to the full tables/statistics report without " +
                "plots. Pass the original `data` if the server was restarted since the fit.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("resultId") { put("type", "string"); put("description", "A retained fit result id.") }
                    putJsonObject("data") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "number") }
                        put("description", "Optional: the original observations, needed for plots if not still cached.")
                    }
                },
                required = listOf("resultId"),
            ),
            outputSchema = McpResultSchemas.fitReport,
        ) { request -> tools.getFitReport(request.arguments) }

        add(
            name = "validate_fit_config",
            description = "Validate a FitConfiguration document without running it. Returns structuredContent " +
                "{valid, errors[], warnings[]}. Report the verdict: state VALID, or list EVERY error with its " +
                "field path; never silently pass.",
            inputSchema = configDocSchema("FitConfiguration"),
            outputSchema = McpResultSchemas.validation,
        ) { request -> tools.validateFit(request.arguments) }

        add(
            name = "summarize_data",
            description = "Compute the engine's full statistical summary and an equal-bin histogram over a " +
                "numeric array — without running a distribution fit. Returns structuredContent {datasetName, " +
                "dataSummary:{statistics{count, average, standardDeviation, min, max, variance, confidence " +
                "interval, skewness, kurtosis, …}, zeroCount, negativeCount, positiveCount}, histogram?}. The " +
                "histogram (bins with ranges, counts, and proportions) is included by default — pass " +
                "histogram=false to skip it, or confidenceLevel to change the CI level (default 0.95). When " +
                "reporting, present the key statistics (count, mean, std dev, min/max, the CI) and, when a " +
                "histogram is returned, its bins; preserve the numeric values rather than paraphrasing them.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("data") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "number") }
                        put("description", "The numeric observations to summarize.")
                    }
                    putJsonObject("name") {
                        put("type", "string")
                        put("description", "Optional name for the data series (default 'data').")
                    }
                    putJsonObject("confidenceLevel") {
                        put("type", "number")
                        put("description", "Optional CI level in (0,1); default 0.95.")
                    }
                    putJsonObject("histogram") {
                        put("type", "boolean")
                        put("description", "Include the histogram (default true); set false for statistics only.")
                    }
                },
                required = listOf("data"),
            ),
            outputSchema = McpResultSchemas.dataSummary,
        ) { request -> tools.summarizeData(request.arguments) }

        add(
            name = "acf_analysis",
            description = "Sample autocorrelation function of a numeric series: the correlation at each lag " +
                "1..maxLag, a white-noise significance band (±1.96/√n), and a lag-1 independence verdict — a check " +
                "of whether observations are serially dependent. Returns structuredContent {n, maxLag, " +
                "whiteNoiseBand, lag1, independentAtLag1, acf[{lag, value, significant}]}.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("data") {
                        put("type", "array"); putJsonObject("items") { put("type", "number") }
                        put("description", "The numeric observations, in order.")
                    }
                    putJsonObject("maxLag") { put("type", "integer"); put("description", "Optional highest lag; default min(20, n/4).") }
                },
                required = listOf("data"),
            ),
            outputSchema = McpResultSchemas.acf,
        ) { request -> tools.acfAnalysis(request.arguments) }

        add(
            name = "shift_analysis",
            description = "The left-shift a distribution fit would apply to a numeric series, computed standalone " +
                "(otherwise only visible inside a full fit). A positive shift means the data is offset from a lower " +
                "bound; subtract it before fitting a lower-bounded distribution. Returns structuredContent {n, " +
                "leftShift, dataMin, shiftRecommended}.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("data") {
                        put("type", "array"); putJsonObject("items") { put("type", "number") }
                        put("description", "The numeric observations.")
                    }
                },
                required = listOf("data"),
            ),
            outputSchema = McpResultSchemas.shift,
        ) { request -> tools.shiftAnalysis(request.arguments) }

        add(
            name = "family_frequency_bootstrap",
            description = "Resample a numeric series numSamples times, re-run the full distribution fit on each " +
                "resample, and tally how often each family is the recommended fit — a robustness check on a fit " +
                "recommendation. Heavier than the other analyses (it re-fits per resample); keep numSamples modest. " +
                "Returns structuredContent {datasetName, numSamples, frequency:{cells[{cellLabel, count, proportion}]}}.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("data") {
                        put("type", "array"); putJsonObject("items") { put("type", "number") }
                        put("description", "The numeric observations to fit and resample.")
                    }
                    putJsonObject("name") { put("type", "string"); put("description", "Optional data-series name (default 'data').") }
                    putJsonObject("numSamples") { put("type", "integer"); put("description", "Bootstrap resamples (default 100); higher = slower.") }
                    putJsonObject("streamNumber") { put("type", "integer"); put("description", "Optional RNG stream for reproducibility (default 0).") }
                },
                required = listOf("data"),
            ),
            outputSchema = McpResultSchemas.familyBootstrap,
        ) { request -> tools.familyFrequencyBootstrap(request.arguments) }

        add(
            name = "get_fit_data_summary",
            description = "Project the data summary (and, for a continuous fit, the histogram) that a retained " +
                "distribution fit already computed — no re-run. Returns the same structuredContent {datasetName, " +
                "dataSummary, histogram?} shape as summarize_data; the histogram is absent for a discrete fit. " +
                "When reporting, present the key statistics and, when present, the histogram bins; preserve the " +
                "numeric values.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("resultId") { put("type", "string"); put("description", "A retained fit result id.") }
                },
                required = listOf("resultId"),
            ),
            outputSchema = McpResultSchemas.dataSummary,
        ) { request -> tools.getFitDataSummary(request.arguments) }

        add(
            name = "list_distributions",
            description = "List every scalar-parameter probability distribution family the server can generate " +
                "random variates from (structuredContent {distributions:[{familyId, displayName, kind, " +
                "parameters}]}). This is the discovery step for generate_variates: each entry gives the stable " +
                "familyId to pass to it, the human-readable displayName, the kind (CONTINUOUS or DISCRETE), and " +
                "every scalar parameter with its type and catalog default value. Array-parameter families " +
                "(empirical, piecewise-constant, etc.) are excluded — they need a dataset rather than scalar " +
                "values. When reporting, present the full list grouped by kind with each family's parameters; " +
                "don't truncate.",
            inputSchema = ToolSchema(properties = buildJsonObject {}, required = emptyList()),
            outputSchema = McpResultSchemas.distributions,
        ) { _ -> tools.listDistributions() }

        add(
            name = "generate_variates",
            description = "Generate a random sample of n values from a named scalar-parameter distribution " +
                "family (discover the families and their parameters with list_distributions first). Returns " +
                "structuredContent {familyId, n, truncated, values:[...], filePath?}. Parameters default to the " +
                "catalog defaults when not supplied; pass only the {paramName: value} overrides you want to " +
                "change. n must be between 1 and 10000. The full sample is written to a CSV under the workspace " +
                "data directory whenever you pass output=true, or automatically when n exceeds 1000; in that " +
                "case `values` carries a leading preview (truncated=true) and `filePath` gives the CSV of the " +
                "complete sample. When reporting, state the family and the exact parameter values used, then " +
                "characterise the sample — its size and a few representative values or its range/mean — and give " +
                "the user the filePath when one was written. Do NOT paste the entire array into prose; the data " +
                "is in structuredContent.values / the CSV for any downstream use (e.g. fit_dataset).",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("familyId") {
                        put("type", "string")
                        put("description", "The distribution family id from list_distributions (e.g. 'exponential', 'normal').")
                    }
                    putJsonObject("n") {
                        put("type", "integer")
                        put("description", "Number of variates to generate (1–10000).")
                    }
                    putJsonObject("parameters") {
                        put("type", "object")
                        put("description", "Optional scalar parameter overrides as {paramName: value}; defaults are used for any parameter not supplied.")
                    }
                    putJsonObject("name") {
                        put("type", "string")
                        put("description", "Optional name for the sample; used (sanitized) as the CSV filename when one is written. Defaults to the familyId.")
                    }
                    putJsonObject("output") {
                        put("type", "boolean")
                        put("description", "Opt in to always write the full sample to a CSV under <workspace>/KSLServer/data/. Samples with n > 1000 are written automatically regardless.")
                    }
                },
                required = listOf("familyId", "n"),
            ),
            outputSchema = McpResultSchemas.variates,
        ) { request -> tools.generateVariates(request.arguments) }

        add(
            name = "get_workspace",
            description = "Report the active KSL workspace and the directory where this server writes its " +
                "reports and generated data. The workspace is shared with the other KSL apps (via " +
                "~/.ksl/settings.toml); the server's artifacts go under <workspace>/KSLServer/. Returns " +
                "structuredContent {workspace, appDir, isDefault}.",
            inputSchema = ToolSchema(properties = buildJsonObject {}, required = emptyList()),
            outputSchema = McpResultSchemas.workspace,
        ) { _ -> tools.getWorkspace() }

        add(
            name = "set_workspace",
            description = "Set the active KSL working directory. Persists to ~/.ksl/settings.toml, the same " +
                "setting the other KSL apps use. The directory must already exist (this does not create it). " +
                "Within a few seconds the server offers the bundles in the new workspace's bundles/ and " +
                "<appDir>/bundles/ folders instead of the old workspace's; new runs write their output, " +
                "reports and cached results under appDir, and list_results lists the new workspace's results " +
                "(a server configured with fixed bundle, output or cache folders keeps those). A run already " +
                "cached is answered from where it was first run; pass useCache=false to run it again here. " +
                "Earlier results stay in the old workspace, found by resultId until the server restarts. Returns " +
                "structuredContent {workspace, appDir, previous}. Tell the user the new location.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("path") {
                        put("type", "string")
                        put("description", "Absolute path to an existing directory to use as the workspace.")
                    }
                },
                required = listOf("path"),
            ),
            outputSchema = McpResultSchemas.workspace,
        ) { request -> tools.setWorkspace(request.arguments) }

        // Guided-workflow prompts over the same live catalog.
        KslMcpPrompts.register(server, tools)
    }
}
