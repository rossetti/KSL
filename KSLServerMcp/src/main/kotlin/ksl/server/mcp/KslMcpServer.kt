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
        val adder = McpToolAdder(server, recorder, session)
        adder.registerGettingStartedTools(tools)
        adder.registerModelTools(tools)
        adder.registerRunTools(tools)
        adder.registerOptimizationTools(tools)
        adder.registerResultTools(tools)
        adder.registerFitTools(tools)
        adder.registerModaTools(tools)
        adder.registerAnimationTools(tools)
        adder.registerWorkspaceTools(tools)

        // Guided-workflow prompts over the same live catalog.
        KslMcpPrompts.register(server, tools)
    }
}
