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

import ksl.app.animation.layout.LayoutDocument
import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.layout.proposedAreas
import ksl.app.animation.layout.validate
import kotlin.math.roundToInt
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.time.Clock
import kotlinx.serialization.json.Json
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
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import ksl.app.animation.layout.AnimationLayout
import ksl.animation.AnimationTraceHeader
import ksl.app.animation.web.SelfContainedHtmlExporter
import ksl.app.animation.io.load
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.replay.AutoLayoutSource
import ksl.app.animation.replay.buildAutoLayout
import ksl.app.animation.replay.autoLayout
import ksl.animation.animationInventory
import ksl.app.animation.layout.validateAgainst
import ksl.app.config.ModelReference
import ksl.app.config.RunConfiguration
import ksl.app.config.RunConfigurationJson
import ksl.app.config.optimization.OptimizationInputSpec
import ksl.app.config.optimization.OptimizationRunConfigurationJson
import ksl.app.moda.toDTO
import ksl.service.capability.run.CacheVersion
import ksl.service.capability.run.ExperimentDocuments
import ksl.service.capability.run.IncrementalCombine
import ksl.service.capability.run.IncrementalRunCache
import ksl.service.preview.DocumentPreview
import ksl.service.capability.run.ExperimentFactorSpec
import ksl.service.capability.run.ResultKeys
import ksl.service.capability.run.RunInputs
import ksl.service.capability.run.RunTemplates
import ksl.service.store.ArtifactStore
import ksl.service.store.CachedResult
import ksl.service.store.ResultKind
import ksl.service.store.ResultStore
import ksl.service.store.StoredResult
import ksl.app.validation.ValidationResult
import ksl.app.dist.catalog.DistributionFamilyDescriptor
import ksl.app.dist.catalog.FittingCatalog
import ksl.app.dist.config.DataSourceReference
import ksl.app.dist.config.DistributionKind
import ksl.app.dist.config.FitConfiguration
import ksl.app.dist.config.FitSpec
import ksl.app.dist.result.FitResultData
import ksl.app.dist.reporting.toDocument
import ksl.app.dist.session.FitResult
import ksl.app.session.RunEvent
import ksl.app.session.RunResult
import ksl.utilities.io.report.toHtml
import ksl.service.capability.fit.FitDocuments
import ksl.service.capability.fit.FitService
import ksl.service.capability.run.BundleRegistry
import ksl.service.capability.run.EventsSnapshot
import ksl.service.capability.run.RunApplicationService
import ksl.service.capability.run.RunCancelOutcome
import ksl.service.capability.run.RunResultOutcome
import ksl.service.capability.run.RunService
import ksl.service.capability.run.RunSubmitOutcome
import ksl.service.capability.run.holdsServableResult
import ksl.service.capability.run.dto.RunResultDto
import ksl.service.capability.run.dto.mapping.toDto
import ksl.service.capability.run.dto.mapping.withArtifacts
import ksl.service.capability.run.schema.SchemaTranslator
import ksl.service.config.ConfigDocuments
import ksl.service.config.ServerConfig
import ksl.service.job.JobAtCapacityException
import ksl.service.job.JobManager
import ksl.service.job.JobStatus
import java.util.concurrent.ConcurrentHashMap

/**
 * The MCP tool logic for the run capability, backed by [KSLServiceCore]'s
 * [BundleRegistry] and [SchemaTranslator]. The logic lives here as plain
 * functions returning [CallToolResult] so it can be unit-tested directly,
 * independent of the MCP transport machinery; [KslMcpServer] merely registers
 * these on a `Server`.
 *
 * Run execution is JobManager-backed: runs submit through a long-lived
 * [JobManager] whose replayable event journal lets a client poll progress from
 * any offset (`submit_run` + `get_run_events` + `get_run_result`), independent
 * of when it asks. (The MCP SDK's tool-handler API exposes no push-notification
 * channel, so streaming is delivered by journal-backed polling rather than
 * server-pushed progress notifications.)
 *
 * The logic lives here as plain functions returning [CallToolResult] so it can
 * be unit-tested directly; [KslMcpServer] merely registers them on a `Server`.
 */
class KslMcpTools(
    private val registry: BundleRegistry,
    private val resultStore: ResultStore = ResultStore(),
    private val artifactStore: ArtifactStore = ArtifactStore(),
    private val documentStore: ksl.service.store.DocumentStore = ksl.service.store.DocumentStore(),
    private val json: Json = Json {
        prettyPrint = true
        encodeDefaults = true
        allowSpecialFloatingPointValues = true // ControlData bounds can be ±∞
    },
    // The shared per-user settings store (~/.ksl/settings.toml). Resolves the
    // active workspace the same way every other KSL app does, so MCP file
    // output lands beside theirs. Injectable so tests stay off the real ~/.ksl.
    private val settingsStore: ksl.app.settings.UserSettingsStore = ksl.app.settings.UserSettingsStore(),
    maxConcurrentJobs: Int = Runtime.getRuntime().availableProcessors(),
    runDeadline: kotlin.time.Duration? = null,
    // The workspace the server works in, when it is a server: the stores and the bundle watcher follow the same
    // one, and set_workspace moves it. Without one (in-process use) the settings store's active workspace is used.
    private val workspace: ksl.service.config.ServerWorkspace? = null,
) : AutoCloseable {

    /** The workspace now: the server's, else the user's active one. */
    private fun workspaceNow(): java.nio.file.Path = workspace?.current() ?: settingsStore.activeWorkspace()

    /** Hard cap on a single variate-generation request; guards against runaway samples. */
    private val MAX_VARIATES = 10_000

    /** Above this sample size the full sample is written to a CSV and the inline `values`
     *  carry only a leading preview, so a large request never returns a giant array. */
    private val INLINE_THRESHOLD = 1_000

    /**
     * Resolves `<activeWorkspace>/KSLServer/<sub>/`, creating it on demand. Every file-writing tool routes
     * through this so the server's artifacts (reports, data) land in the SAME app folder as its bundles and run
     * outputs (`ServerConfig.SERVER_APP_FOLDER`) — not a separate one. `~/.ksl/` stays settings-only.
     */
    private fun workspaceAppDir(sub: String): java.nio.file.Path {
        val appDir = ksl.app.session.AppWorkspacePaths.appWorkspaceDir(workspaceNow(), ServerConfig.SERVER_APP_FOLDER)
        val dir = appDir.resolve(sub)
        java.nio.file.Files.createDirectories(dir)
        return dir
    }

    // Scope for the JobManager's bookkeeping coroutines (collector / awaiter /
    // TTL). The RunService owns its own KSLAppSession scope (the simulation
    // dispatcher), kept separate so runs execute off this scope.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val runService = RunService.fromRegistry(registry, runDeadline = runDeadline)
    private val runJobs = JobManager<RunEvent, RunResult>(scope, maxConcurrentJobs)
    // The async run-lifecycle orchestrator (submit / poll / cancel + store-on-completion + top-up),
    // extracted to the service layer. It shares runService/runJobs with the blocking paths below.
    private val runApp = RunApplicationService(registry, runService, runJobs, resultStore, artifactStore, json)
    private val modaService = ksl.service.capability.moda.ModaService()
    private val reportArtifacts = ksl.service.capability.report.ReportArtifactService()
    private val resultDb = ksl.service.capability.dbanalysis.ResultDatabaseService()
    private val bundleAuthoring = ksl.service.capability.authoring.BundleAuthoringService()

    // Session-scoped raw fit observations (resultId -> data), bounded LRU. The fit
    // result keeps only summary stats, so get_fit_report needs the data to render
    // the diagnostic plots; it survives the session and degrades to a re-supplied
    // `data` argument otherwise.
    private val recentFitData: MutableMap<String, DoubleArray> =
        java.util.Collections.synchronizedMap(
            object : LinkedHashMap<String, DoubleArray>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: Map.Entry<String, DoubleArray>): Boolean = size > 16
            },
        )

    /** `list_bundles` — every bundle the server makes available. */
    fun listBundles(): CallToolResult {
        val bundles = registry.listBundles()
        val skipped = registry.skipped()
        // bundleId collisions the registry resolved newest-wins (shadowed copies stay loaded,
        // inactive) — logged at startup, now surfaced so an agent can flag them to the operator.
        val conflicts = registry.conflicts()
        val structured = buildJsonObject {
            put("bundles", json.parseToJsonElement(json.encodeToString(bundles)))
            if (skipped.isNotEmpty()) {
                putJsonArray("skipped") {
                    skipped.forEach { add(buildJsonObject { put("jar", it.jar.toString()); put("reason", it.reason) }) }
                }
            }
            if (conflicts.isNotEmpty()) {
                putJsonArray("conflicts") {
                    conflicts.forEach { conflict ->
                        add(buildJsonObject {
                            put("bundleId", conflict.bundleId)
                            conflict.activeSource?.let { put("activeSource", it) }
                            putJsonArray("shadowedSources") { conflict.shadowedSources.forEach { s -> if (s != null) add(s) } }
                        })
                    }
                }
            }
        }
        val summary = buildString {
            if (bundles.isEmpty()) {
                append("No bundles available.")
            } else {
                appendLine("${bundles.size} bundle(s):")
                bundles.forEach { b ->
                    val note = b.notice?.let { " ($it)" } ?: ""
                    appendLine("  - ${b.bundleId} — models: ${b.modelIds.joinToString(", ")}$note")
                }
            }
            if (skipped.isNotEmpty()) {
                appendLine()
                appendLine()
                appendLine("Skipped ${skipped.size} JAR(s) (not loadable bundles — (re)assemble them):")
                skipped.forEach { appendLine("  - ${it.jar.fileName}: ${it.reason}") }
            }
            if (conflicts.isNotEmpty()) {
                appendLine()
                appendLine()
                appendLine("${conflicts.size} bundle-id conflict(s) (newest-wins; shadowed copies stay loaded):")
                conflicts.forEach { appendLine("  - ${it.bundleId}: active=${it.activeSource}, shadowed=${it.shadowedSources}") }
            }
        }.trimEnd()
        return result(summary, structured)
    }

    /**
     * The live bundle catalog (id + model ids), reflecting any bundles loaded at
     * runtime (Phase 8.6). Used by the guided-workflow prompts to show the agent
     * a concrete menu of what is currently available.
     */
    internal fun availableBundles(): List<ksl.service.capability.run.BundleInfo> =
        registry.listBundles()

    /** `get_started` — the turn-one orientation tool: what the server can do, how to ask, and the
     *  live catalog. The text is single-sourced from [KslMcpPrompts.getStartedGuidance] (which the
     *  get_started prompt also uses) so guidance stays consistent; structuredContent carries the
     *  catalog so a client can machine-read it too. */
    fun getStarted(): CallToolResult {
        val bundles = availableBundles()
        val structured = buildJsonObject {
            put("bundles", json.parseToJsonElement(json.encodeToString(bundles)))
        }
        return result(KslMcpPrompts.getStartedGuidance(bundles), structured)
    }

    /** `list_models` — the models a bundle provides. */
    fun listModels(arguments: JsonObject?): CallToolResult {
        val bundleId = arguments.string("bundleId")
            ?: return error("missing required argument 'bundleId'")
        val models = registry.listModels(bundleId)
        if (models.isEmpty()) return error("no bundle '$bundleId', or it provides no models")
        val structured = buildJsonObject {
            put("bundleId", bundleId)
            putJsonArray("models") { models.forEach { add(it) } }
        }
        return result("Bundle $bundleId provides ${models.size} model(s): ${models.joinToString(", ")}", structured)
    }

    /**
     * `describe_model` — the agent-tool bridge: a model's responses plus JSON
     * Schemas for its run arguments and outputs, catalog-led when the model
     * nominates a catalog (via [SchemaTranslator]).
     */
    fun describeModel(arguments: JsonObject?): CallToolResult {
        val bundleId = arguments.string("bundleId") ?: return error("missing required argument 'bundleId'")
        val modelId = arguments.string("modelId") ?: return error("missing required argument 'modelId'")
        val descriptor = try {
            registry.describeModel(bundleId, modelId)
        } catch (e: Exception) {
            return error("failed to describe model '$modelId' in bundle '$bundleId': ${e.message}")
        } ?: return error("no model '$modelId' in bundle '$bundleId'")

        val kinds = registry.modelKinds(bundleId, modelId)
        val inputSchema = SchemaTranslator.inputSchema(descriptor)
        val payload = buildJsonObject {
            put("modelIdentifier", descriptor.modelIdentifier)
            put("modelName", descriptor.modelName)
            // The model's declared task kinds — the agent's menu of intents.
            putJsonArray("supportedApps") { kinds.forEach { add(it.name) } }
            putJsonArray("responseNames") { descriptor.responseNames.forEach { add(it) } }
            put("hasCatalog", descriptor.catalog != null)
            put("inputSchema", inputSchema)
            put("outputSchema", SchemaTranslator.outputSchema(descriptor))
        }
        // array parameters are described but read-only: a run cannot set them
        val inputCount = SchemaTranslator.settableInputNames(inputSchema).size
        val summary = buildString {
            appendLine("Model ${descriptor.modelName} (${descriptor.modelIdentifier})")
            appendLine("  task kinds: ${kinds.joinToString(", ") { it.name }}")
            appendLine("  responses: ${descriptor.responseNames.joinToString(", ")}")
            append("  inputs: $inputCount (catalog-led: ${descriptor.catalog != null})")
        }
        return result(summary, payload)
    }

    /** `bundle_authoring_candidates` — the annotatable inputs/outputs of every model in a builders JAR,
     *  with the context (comments, values, bounds, element paths, RV class) an LLM needs to author a
     *  good catalog. The LLM then composes a payload for preview_bundle_authoring / assemble_bundle. */
    fun bundleAuthoringCandidates(arguments: JsonObject?): CallToolResult {
        val path = bundleJarArg(arguments) ?: return error("missing required argument 'buildersJarPath'")
        val candidates = try {
            bundleAuthoring.candidates(path)
        } catch (e: Exception) {
            return error("could not read the builders JAR '$path': ${e.message}")
        }
        val structured = json.encodeToJsonElement(
            ksl.service.capability.authoring.BundleCandidates.serializer(), candidates,
        ).jsonObject
        val summary = buildString {
            appendLine("${candidates.models.size} model(s) available to author from $path:")
            candidates.models.forEach { appendLine("  - ${it.defaultModelId} (${it.builderClass}): ${it.inputs.size} input(s), ${it.outputs.size} output(s)") }
            if (candidates.discoveryErrors.isNotEmpty()) appendLine("  ${candidates.discoveryErrors.size} builder(s) failed to load: ${candidates.discoveryErrors.joinToString("; ")}")
            append("Compose a bundle-authoring payload (identity + per-model displayName/description/supportedApps and a catalog of nominatedInputs/nominatedOutputs with displayName/description/unit), dry-run it with preview_bundle_authoring, then assemble_bundle.")
        }.trimEnd()
        return result(summary, structured)
    }

    /** `preview_bundle_authoring` — validate an authoring payload against a builders JAR WITHOUT writing:
     *  the findings (unresolved catalog keys, bad bundleId, unsupportable app claims) to fix before assembling. */
    fun previewBundleAuthoring(arguments: JsonObject?): CallToolResult {
        val path = bundleJarArg(arguments) ?: return error("missing required argument 'buildersJarPath'")
        val request = parseAuthoring(arguments) ?: return error("missing/invalid required argument 'authoring' (a bundle-authoring payload with at least identity.bundleId)")
        val report = try {
            bundleAuthoring.preview(path, request)
        } catch (e: Exception) {
            return error("preview failed: ${e.message}")
        }
        return bundleFindingsResult("Preview of ${request.identity.bundleId}", report, written = null)
    }

    /** `assemble_bundle` — apply an authoring payload, validate, and (only if there are no errors) assemble
     *  a runnable bundle JAR whose catalog/classification/identity carry the LLM's authoring. */
    fun assembleBundle(arguments: JsonObject?): CallToolResult {
        val path = bundleJarArg(arguments) ?: return error("missing required argument 'buildersJarPath'")
        val request = parseAuthoring(arguments) ?: return error("missing/invalid required argument 'authoring' (a bundle-authoring payload with at least identity.bundleId)")
        val output = arguments.string("outputPath")?.let { java.nio.file.Path.of(it) }
        val force = arguments.string("force")?.toBooleanStrictOrNull() ?: false
        val outcome = try {
            bundleAuthoring.assemble(path, request, output, force)
        } catch (e: Exception) {
            return error("assemble failed: ${e.message}")
        }
        val headline = outcome.written?.let { "Assembled bundle at $it" }
            ?: "NOT assembled — fix the ${outcome.report.errorCount} error(s) below and retry"
        return bundleFindingsResult(headline, outcome.report, outcome.written)
    }

    /** Resolves the builders-JAR path argument to an existing regular file, or null. */
    private fun bundleJarArg(arguments: JsonObject?): java.nio.file.Path? {
        val p = arguments.string("buildersJarPath")?.let { java.nio.file.Path.of(it) } ?: return null
        return if (java.nio.file.Files.isRegularFile(p)) p else null
    }

    /** Decodes the `authoring` argument (a JSON object, or a JSON/TOML string) into a request. */
    private fun parseAuthoring(arguments: JsonObject?): ksl.service.capability.authoring.BundleAuthoringRequest? {
        val element = when (val e = arguments?.get("authoring")) {
            is JsonObject -> e
            is JsonPrimitive -> if (e.isString) runCatching { json.parseToJsonElement(e.content) }.getOrNull() else null
            else -> null
        } ?: return null
        return runCatching {
            json.decodeFromJsonElement(ksl.service.capability.authoring.BundleAuthoringRequest.serializer(), element)
        }.getOrNull()
    }

    /** A validation/assemble result: a findings summary + structured {ok, errorCount, warningCount, findings, output?}. */
    private fun bundleFindingsResult(
        headline: String,
        report: ksl.app.bundle.BundleValidation.ValidationReport,
        written: java.nio.file.Path?,
    ): CallToolResult {
        val structured = buildJsonObject {
            put("ok", report.errorCount == 0)
            put("errorCount", report.errorCount)
            put("warningCount", report.warningCount)
            written?.let { put("output", it.toString()) }
            putJsonArray("findings") {
                report.findings.forEach { f ->
                    add(buildJsonObject {
                        put("severity", f.severity.name); put("locus", f.locus); put("message", f.message)
                        f.suggestion?.let { put("suggestion", it) }
                    })
                }
            }
        }
        val summary = buildString {
            appendLine("$headline — ${report.errorCount} error(s), ${report.warningCount} warning(s).")
            report.findings.forEach { f ->
                appendLine("  - [${f.severity}] ${f.locus}: ${f.message}${f.suggestion?.let { " ($it)" } ?: ""}")
            }
        }.trimEnd()
        return result(summary, structured)
    }

    /** `auto_layout` — the richest available `AnimationLayout` for a bundled model, mirroring the desktop
     *  app's "Auto Layout": with a run's captured trace (resultId, tracing on) it mines real positions,
     *  observed extent, flow-order placement, mover homes, conveyor anchors and storages and stamps the model's
     *  faithful geometry + located anchors; otherwise the static model scaffold. 'source' is AUTO (default) or
     *  MODEL (force the scaffold). The text is the editable layout document. */
    fun autoLayout(arguments: JsonObject?): CallToolResult {
        val bundleId = arguments.string("bundleId") ?: return error("missing required argument 'bundleId'")
        val modelId = arguments.string("modelId") ?: return error("missing required argument 'modelId'")
        val source = when (arguments.string("source")?.uppercase()) {
            null, "AUTO" -> AutoLayoutSource.AUTO
            "MODEL" -> AutoLayoutSource.MODEL
            else -> return error("'source' must be AUTO or MODEL")
        }
        val model = try {
            registry.modelProvider().provideModel(bundleId, modelId)
        } catch (e: Exception) {
            return error("failed to build model '$modelId' in bundle '$bundleId': ${e.message}")
        }
        // AUTO + a resultId ⇒ mine that run's captured trace; MODEL ignores it.
        val resultId = arguments.string("resultId")
        val trace = if (source == AutoLayoutSource.AUTO && resultId != null) {
            val atf = artifactStore.list(resultId).firstOrNull { it.name.endsWith(".atf") }
                ?: return error("no animation trace (.atf) for result '$resultId' — re-run with tracing on " +
                    "(run_model tracing=true), or omit resultId to get the model scaffold.")
            try {
                AnimationSource.load(null, java.nio.file.Path.of(atf.path))
            } catch (e: Exception) {
                return error("could not read the animation trace: ${e.message}")
            }
        } else {
            null
        }
        val layout = try {
            model.buildAutoLayout(trace, source)
        } catch (e: Exception) {
            return error("could not build the auto-layout for '$modelId': ${e.message}")
        }
        val toml = arguments.string("format")?.equals("toml", ignoreCase = true) == true
        // With the areas the model's structure suggests: one for each part that holds drawn things.
        val proposed = LayoutPresentation(areas = model.proposedAreas(layout))
        val encoded = LayoutDocument(layout, proposed).encode(toml)
        val structured = buildJsonObject {
            put("documentType", "AnimationLayout")
            put("source", if (trace != null) "trace" else "scaffold")
            if (toml) {
                put("format", "toml")
            } else {
                (runCatching { json.parseToJsonElement(encoded) }.getOrNull() as? JsonObject)?.let { put("document", it) }
            }
        }
        return result(encoded, structured)
    }

    /** `validate_animation_layout` — validate a (possibly LLM-edited) `AnimationLayout` against a
     *  model's structure. Reports unmatched queue / resource / movable-resource / response / selector
     *  bindings, each with a nearest-name "did you mean" hint. Station and objectClass names are NOT
     *  checked here — those bind to a produced trace, not static structure. */
    fun validateAnimationLayout(arguments: JsonObject?): CallToolResult {
        val bundleId = arguments.string("bundleId") ?: return error("missing required argument 'bundleId'")
        val modelId = arguments.string("modelId") ?: return error("missing required argument 'modelId'")
        val layoutText = arguments.string("layout")
            ?: return error("missing required argument 'layout' (a JSON or TOML AnimationLayout)")
        val model = try {
            registry.modelProvider().provideModel(bundleId, modelId)
        } catch (e: Exception) {
            return error("failed to build model '$modelId' in bundle '$bundleId': ${e.message}")
        }
        val document = try {
            parseDocument(layoutText)
        } catch (e: Exception) {
            return error("could not parse the layout (expected a JSON or TOML AnimationLayout): ${e.message}")
        }
        val layout = document.layout
        val report = layout.validateAgainst(model)
        val presentationIssues = document.presentation.validate(layout)
        val valid = report.isValid && presentationIssues.isEmpty()
        val structured = buildJsonObject {
            put("isValid", valid)
            putJsonArray("issues") {
                report.issues.forEach { issue ->
                    add(buildJsonObject {
                        put("kind", issue.kind.name); put("name", issue.name); put("message", issue.message)
                    })
                }
            }
            putJsonArray("presentationIssues") {
                presentationIssues.forEach { issue ->
                    add(buildJsonObject { put("problem", issue.problem.name); put("message", issue.message) })
                }
            }
        }
        val summary = buildString {
            if (valid) append("Animation layout is valid — every checked binding matches a model element.")
            if (!report.isValid) {
                append("Animation layout has ${report.issues.size} unmatched binding(s):\n")
                append(report.issues.joinToString("\n") { "  - [${it.kind}] ${it.message}" })
            }
            if (presentationIssues.isNotEmpty()) {
                if (!report.isValid) append("\n")
                append("Its layers, areas, views, appearances or world scale have ${presentationIssues.size} issue(s):\n")
                append(presentationIssues.joinToString("\n") { "  - ${it.message}" })
            }
        }
        return result(summary, structured)
    }

    /** `render_animation_layout` — render a (proposed or edited) AnimationLayout to a static PNG preview,
     *  returned inline as an image (so the model can see it) plus a downloadable artifact — the
     *  propose → render → look → revise loop. */
    fun renderAnimationLayout(arguments: JsonObject?): CallToolResult {
        val layoutText = arguments.string("layout")
            ?: return error("missing required argument 'layout' (a JSON or TOML AnimationLayout)")
        val document = try {
            parseDocument(layoutText)
        } catch (e: Exception) {
            return error("could not parse the layout (expected a JSON or TOML AnimationLayout): ${e.message}")
        }
        val layout = document.layout
        // A guide path's geometry and a conveyor's cells are the model's, not the layout's; with a model named,
        // draw them as a run would.
        val bundleId = arguments.string("bundleId")
        val modelId = arguments.string("modelId")
        val widthPx = arguments.double("width")?.roundToInt()
        val heightPx = arguments.double("height")?.roundToInt()
        val modelEvents = if (bundleId != null && modelId != null) {
            val model = try {
                registry.modelProvider().provideModel(bundleId, modelId)
            } catch (e: Exception) {
                return error("failed to build model '$modelId' in bundle '$bundleId': ${e.message}")
            }
            val inventory = model.animationInventory()
            ksl.app.animation.replay.conveyorDefinedEvents(inventory.conveyorInfos) +
                ksl.app.animation.replay.guidedPathPreviewEvents(inventory.guidedPaths)
        } else emptyList()
        // A standalone render (no run) — key the artifact by the layout's content hash (and the model drawn with it).
        val resultId = "layout-" + ResultStore.sha256(
            layoutText + "|" + (bundleId ?: "") + "|" + (modelId ?: "") + "|" + (widthPx ?: "") + "|" + (heightPx ?: "")
        ).take(16)
        artifactStore.beginRun(resultId) // drawn now, so into the current workspace
        val pngPath = artifactStore.dirFor(resultId).resolve("layout.png")
        try {
            ksl.service.capability.render.AnimationLayoutRenderer.renderToPng(layout, pngPath, modelEvents, widthPx, heightPx, document.presentation)
        } catch (e: Exception) {
            return error("could not render the layout: ${e.message}")
        }
        val bytes = java.nio.file.Files.readAllBytes(pngPath)
        val base64 = java.util.Base64.getEncoder().encodeToString(bytes)
        val refs = artifactStore.list(resultId)
        val structured = buildJsonObject {
            put("resultId", resultId)
            putJsonArray("artifacts") {
                refs.forEach { add(artifactJson(it)) }
            }
        }
        // Inline the image so a vision model can see the layout; the artifact, and its link when the server has
        // an address, let the user open it.
        return CallToolResult(
            content = listOf(
                ImageContent(data = base64, mimeType = "image/png"),
                TextContent(
                    "Rendered the layout to layout.png (${bytes.size} bytes). Fetch it with " +
                        "get_artifact(resultId=\"$resultId\", name=\"layout.png\").",
                ),
            ) + linkTo(refs, "layout.png"),
            structuredContent = sanitizeNonFinite(structured).jsonObject,
        )
    }

    /**
     * The 'projection' argument: plan or isometric, or null when it is not given. [fail] is called with the message
     * for a value that is neither.
     */
    private inline fun projectionArgument(arguments: JsonObject?, fail: (String) -> Nothing): ksl.app.animation.layout.ViewProjection? {
        val text = arguments.string("projection") ?: return null
        return when (text.trim().lowercase()) {
            "plan" -> ksl.app.animation.layout.ViewProjection.PLAN
            "isometric" -> ksl.app.animation.layout.ViewProjection.ISOMETRIC
            else -> fail("'projection' must be \"plan\" or \"isometric\", not \"$text\"")
        }
    }

    /** `render_animation_html` — turn a captured run into ONE self-contained web page: the animation, its
     *  layout and the player all inside a single file that opens with no server and no KSL install.
     *
     *  This is the fourth step of the animation loop the other three tools already form. `auto_layout`
     *  proposes a layout, `validate_animation_layout` checks it against the model, `render_animation_layout`
     *  shows a still of it — and this turns the polished result into something playable that can be handed
     *  to someone else. Takes the `resultId` of a run captured with tracing on, and the layout to view it
     *  through (usually the one just polished); with no layout, one is scaffolded from the trace. */
    fun renderAnimationHtml(arguments: JsonObject?): CallToolResult {
        val resultId = arguments.string("resultId")
            ?: return error("missing required argument 'resultId' (a run captured with tracing enabled)")
        val projection = projectionArgument(arguments) { return error(it) }
        // A view the page is to open on must be one the layout has, or the page would silently open on another.
        arguments.string("view")?.let { view ->
            val views = arguments.string("layout")?.let { runCatching { parseDocument(it).presentation.views }.getOrNull() }.orEmpty()
            if (views.none { it.name == view }) {
                return error("the layout has no view named '$view'" +
                    if (views.isEmpty()) "; it has no views" else "; its views are ${views.map { it.name }}")
            }
        }
        val exporter = SelfContainedHtmlExporter.bundled()
            ?: return error(SelfContainedHtmlExporter.MISSING_PLAYER_MESSAGE)

        val traceFile = artifactStore.list(resultId)
            .firstOrNull { it.name.endsWith(".atf") || it.name.endsWith(".atf.gz") }
            ?.let { java.nio.file.Path.of(it.path) }
            ?: return error(
                "run '$resultId' has no animation trace. Re-run it with tracing enabled so it produces a .atf."
            )

        // An explicit layout wins; otherwise the exporter scaffolds from the trace.
        val layoutFile = arguments.string("layout")?.let { text ->
            val document = try {
                parseDocument(text)
            } catch (e: Exception) {
                return error("could not parse the layout (expected a JSON or TOML AnimationLayout): ${e.message}")
            }
            java.nio.file.Files.createTempFile("ksl-mcp-layout-", ".lay.json").also { document.write(it) }
        }

        val out = artifactStore.dirFor(resultId).resolve("animation.html")
        val report = try {
            exporter.export(
                trace = traceFile,
                layout = layoutFile,
                out = out,
                title = arguments.string("title") ?: resultId,
                autoPlay = arguments.string("autoPlay")?.toBoolean() ?: true,
                view = arguments.string("view"),
                projection = projection,
            )
        } catch (e: Exception) {
            return error("could not export the animation: ${e.message}")
        } finally {
            layoutFile?.let { runCatching { java.nio.file.Files.deleteIfExists(it) } }
        }

        val structured = buildJsonObject {
            put("resultId", resultId)
            put("selfContained", true)
            put("totalBytes", report.totalBytes)
            putJsonArray("artifacts") {
                artifactStore.list(resultId).forEach {
                    add(artifactJson(it))
                }
            }
        }
        val page = result(
            "Exported a self-contained animation page: ${report.summary()}. It needs no server and no KSL " +
                "install. Fetch it with get_artifact(resultId=\"$resultId\", name=\"animation.html\").",
            structured
        )
        return page.copy(content = page.content + linkTo(artifactStore.list(resultId), "animation.html"))
    }

    /** A link to the artifact [name] among [refs], or none when the server has no address to link to. */
    private fun linkTo(refs: List<ksl.service.capability.run.dto.ArtifactRef>, name: String): List<ResourceLink> =
        listOfNotNull(refs.firstOrNull { it.name == name }?.let { ref ->
            ref.url?.let { ResourceLink(name = ref.name, uri = it, mimeType = ref.mediaType) }
        })

    /**
     * `render_animation_frames` — a traced run drawn at chosen moments, as the animation shows them: the way
     * to see a layout in motion without a viewer. The times are given, or spread evenly over the run. The
     * frames are saved as the run's artifacts; the first few come back inline, for the caller to look at, and
     * every one as a link.
     */
    fun renderAnimationFrames(arguments: JsonObject?): CallToolResult {
        val resultId = arguments.string("resultId")
            ?: return error("missing required argument 'resultId' (a run captured with tracing enabled)")
        val traceFile = artifactStore.list(resultId)
            .firstOrNull { it.name.endsWith(".atf") || it.name.endsWith(".atf.gz") }
            ?.let { java.nio.file.Path.of(it.path) }
            ?: return error("run '$resultId' has no animation trace. Re-run it with tracing enabled so it produces a .atf.")
        val traced = try {
            AnimationSource.load(null, traceFile)
        } catch (e: Exception) {
            return error("could not read the run's animation trace: ${e.message}")
        }
        // A model's working layout, or one given as text; otherwise one is proposed from the trace, as the
        // exported page does.
        val working = arguments.string("model")?.let { model ->
            val name = arguments.string("layoutName") ?: return error("give 'layoutName' with 'model'")
            try {
                layoutBench.readDocument(model, name)
            } catch (e: Exception) {
                return error("could not open the layout: ${e.message}")
            }
        }
        val document = working ?: arguments.string("layout")?.let { text ->
            try {
                parseDocument(text)
            } catch (e: Exception) {
                return error("could not parse the layout (expected a JSON or TOML AnimationLayout): ${e.message}")
            }
        } ?: runCatching {
            LayoutDocument(ksl.app.animation.replay.ReplayModel.build(traced).autoLayout(traced.events, traced.header.description))
        }.getOrNull()
        val source = AnimationSource(document?.layout, traced.header, traced.events, presentation = document?.presentation ?: LayoutPresentation())
        val viewName = arguments.string("view")
        val projection = projectionArgument(arguments) { return error(it) }
        if (viewName != null && source.presentation.view(viewName) == null) {
            val views = source.presentation.views.map { it.name }
            return error("the layout has no view named '$viewName'" + if (views.isEmpty()) "; it has no views" else "; its views are $views")
        }
        // The part of the run the view shows: frames are spread over it, and a time outside it is refused.
        val span = ksl.app.animation.scene.SceneBuilder(
            ksl.app.animation.replay.ReplayModel.build(source), presentation = source.presentation,
            view = viewName?.let { source.presentation.view(it) } ?: source.presentation.initialView(),
        ).viewTimeRange()

        val asked = (arguments?.get("times") as? JsonArray)?.map { it.jsonPrimitive.doubleOrNull }
        if (asked != null && (asked.isEmpty() || asked.any { it == null || !it.isFinite() })) {
            return error("'times' must be a non-empty list of numbers")
        }
        val times = asked?.filterNotNull()?.take(MAX_FRAMES)
            ?: evenlySpread(span, (arguments.int("count") ?: DEFAULT_FRAMES).coerceIn(1, MAX_FRAMES))
        val outside = times.filter { it < span.start || it > span.endInclusive }
        if (outside.isNotEmpty()) {
            return error("time(s) $outside fall outside the part of the run shown, ${span.start} to ${span.endInclusive}")
        }

        val images = try {
            ksl.service.capability.render.AnimationLayoutRenderer.renderFrames(
                source, times, arguments.double("width")?.roundToInt(), arguments.double("height")?.roundToInt(), viewName, projection
            )
        } catch (e: Exception) {
            return error("could not render the frames: ${e.message}")
        }
        // Each call replaces the previous frames, so the folder holds one set, all from the same request. Calls
        // for the same run take turns, or one could clear the folder while another is writing into it.
        val (names, refs) = try {
            synchronized(frameLocks.computeIfAbsent(resultId) { Any() }) {
                saveFrames(resultId, images) to artifactStore.list(resultId).associateBy { it.name }
            }
        } catch (e: java.io.IOException) {
            return error("could not save the frames: ${e.message}")
        }

        val structured = buildJsonObject {
            put("resultId", resultId)
            putJsonObject("timeRange") { put("start", span.start); put("end", span.endInclusive) }
            put("width", images.first().width)
            put("height", images.first().height)
            put("layoutProposed", working == null && arguments.string("layout") == null)
            putJsonArray("frames") {
                names.forEachIndexed { i, name ->
                    add(buildJsonObject {
                        put("index", i)
                        put("time", times[i])
                        put("name", name)
                        refs[name]?.url?.let { put("url", it) }
                    })
                }
            }
        }
        val summary = buildString {
            append("Rendered ${names.size} frame(s) of run '$resultId', which spans ${span.start} to ${span.endInclusive}")
            append(if (working == null && arguments.string("layout") == null) ", with a layout proposed from the trace" else "")
            appendLine(".")
            names.forEachIndexed { i, name -> appendLine("  $i. t = ${times[i]}: $name") }
            if (names.size > MAX_INLINE_FRAMES) {
                append("The first $MAX_INLINE_FRAMES are shown here; fetch any frame with get_artifact(resultId, name).")
            }
        }.trimEnd()
        val inline = images.take(MAX_INLINE_FRAMES).map { img ->
            val bytes = java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "png", it) }.toByteArray()
            ImageContent(data = java.util.Base64.getEncoder().encodeToString(bytes), mimeType = "image/png")
        }
        val links = names.flatMap { linkTo(refs.values.toList(), it) }
        val base = result(summary, structured)
        return base.copy(content = base.content + inline + links)
    }

    /**
     * `get_trace_facts` — what a traced run's trace says about the run, for laying it out: capacities, flow
     * order, how long each queue got and when, routes, storage crowds, what moves, and where the run is quiet.
     * Read in one streaming pass, so a long trace costs time, not memory.
     */
    fun getTraceFacts(arguments: JsonObject?): CallToolResult {
        val resultId = arguments.string("resultId")
            ?: return error("missing required argument 'resultId' (a run captured with tracing enabled)")
        val traceFile = artifactStore.list(resultId)
            .firstOrNull { it.name.endsWith(".atf") || it.name.endsWith(".atf.gz") }
            ?.let { java.nio.file.Path.of(it.path) }
            ?: return error("run '$resultId' has no animation trace. Re-run it with tracing enabled so it produces a .atf.")
        val facts = try {
            val input = java.nio.file.Files.newInputStream(traceFile).let {
                if (traceFile.fileName.toString().endsWith(".gz")) java.util.zip.GZIPInputStream(it) else it
            }
            ksl.animation.TraceFileReader(input.bufferedReader()).use { reader ->
                reader.readHeader()
                ksl.app.animation.replay.TraceFacts.of(reader.events())
            }
        } catch (e: Exception) {
            return error("could not read the run's animation trace: ${e.message}")
        }

        val structured = buildJsonObject {
            put("resultId", resultId)
            putJsonObject("run") {
                put("start", facts.start)
                put("end", facts.end)
                put("replications", facts.replications)
                facts.firstActivity?.let { put("firstActivity", it) }
                facts.lastActivity?.let { put("lastActivity", it) }
                facts.longestQuiet?.let { q -> putJsonObject("longestQuiet") { put("from", q.from); put("to", q.to) } }
            }
            putJsonArray("queues") {
                facts.queues.forEach { q ->
                    add(buildJsonObject { put("name", q.name); put("peak", q.peak); put("peakTime", q.peakTime) })
                }
            }
            putJsonArray("resources") {
                facts.resources.forEach { r ->
                    add(buildJsonObject {
                        put("name", r.name)
                        r.capacity?.let { put("capacity", it) }
                        r.flowRank?.let { put("flowRank", it) }
                        r.queue?.let { put("queue", it) }
                    })
                }
            }
            putJsonArray("stations") {
                facts.stations.forEach { (name, rank) -> add(buildJsonObject { put("name", name); put("flowRank", rank) }) }
            }
            putJsonArray("routes") {
                facts.routes.forEach { (from, to) -> add(buildJsonObject { put("from", from); put("to", to) }) }
            }
            putJsonArray("storages") {
                facts.storages.forEach { (name, peak) -> add(buildJsonObject { put("name", name); put("peak", peak) }) }
            }
            putJsonArray("objectTypes") { facts.objectTypes.forEach { add(it) } }
            putJsonArray("agentStates") { facts.agentStates.forEach { add(it) } }
        }
        val text = buildString {
            append("Run '$resultId' spans ${facts.start} to ${facts.end}")
            if (facts.replications > 1) append(" over ${facts.replications} replications")
            appendLine(".")
            facts.longestQuiet?.let { appendLine("Longest stretch with nothing happening: ${it.from} to ${it.to}.") }
            facts.queues.take(5).forEach { appendLine("Queue ${it.name}: at most ${it.peak}, first at t = ${it.peakTime}.") }
            if (facts.queues.size > 5) appendLine("… and ${facts.queues.size - 5} more queues in structuredContent.")
            facts.resources.forEach { r ->
                appendLine("Resource ${r.name}: capacity ${r.capacity ?: "unknown"}" +
                    (r.flowRank?.let { ", flow rank $it" } ?: "") + (r.queue?.let { ", queue $it" } ?: "") + ".")
            }
        }.trimEnd()
        return result(text, structured)
    }

    /** `get_animation_playbook` — the guide to polishing an animation layout, for an agent that cannot read prompts. */
    fun getAnimationPlaybook(): CallToolResult =
        result(KslMcpPrompts.animationPlaybook, buildJsonObject { put("playbook", KslMcpPrompts.animationPlaybook) })

    // ── a model's working layouts and their versions ──────────────────────────────────────────────

    /** A model's working layouts, in the workspace folder the animation app opens them from, and their versions. */
    private val layoutBench = ksl.service.capability.layout.LayoutWorkbench({ workspaceNow() }, documentStore)

    /** The model and layout name every working-layout tool takes, or the error to return. */
    private fun modelAndName(arguments: JsonObject?): Pair<String, String>? {
        val model = arguments.string("model")?.takeIf { it.isNotBlank() } ?: return null
        val name = arguments.string("name")?.takeIf { it.isNotBlank() } ?: return null
        return model to name
    }

    private fun parseLayout(text: String): AnimationLayout = parseDocument(text).layout

    /** A layout file's text, JSON or TOML, with its layers, areas and views. */
    private fun parseDocument(text: String): LayoutDocument = LayoutDocument.parse(text)

    /** `list_animation_layouts` — a model's working layouts, each with its saved versions. */
    fun listAnimationLayouts(arguments: JsonObject?): CallToolResult {
        val model = arguments.string("model")?.takeIf { it.isNotBlank() } ?: return error("missing required argument 'model'")
        val names = layoutBench.layouts(model)
        val structured = buildJsonObject {
            put("model", model)
            put("folder", layoutBench.layoutsDir(model).toString())
            putJsonArray("layouts") {
                names.forEach { name ->
                    add(buildJsonObject {
                        put("name", name)
                        put("path", layoutBench.fileOf(model, name).toString())
                        putJsonArray("versions") {
                            layoutBench.versions(model, name).forEach { v ->
                                add(buildJsonObject {
                                    put("name", v.name)
                                    put("savedAt", java.time.Instant.ofEpochMilli(v.savedAt).toString())
                                })
                            }
                        }
                    })
                }
            }
        }
        val text = if (names.isEmpty()) "Model '$model' has no layouts in ${layoutBench.layoutsDir(model)}."
            else "Model '$model' has ${names.size} layout(s): ${names.joinToString()}."
        return result(text, structured)
    }

    /** `open_animation_layout` — a model's working layout, as TOML text, with its file. */
    fun openAnimationLayout(arguments: JsonObject?): CallToolResult {
        val (model, name) = modelAndName(arguments) ?: return error("missing required arguments 'model' and 'name'")
        val document = try {
            layoutBench.readDocument(model, name)
        } catch (e: Exception) {
            return error("could not open the layout: ${e.message}")
        }
        val toml = document.toToml()
        return result(toml, buildJsonObject {
            put("model", model); put("name", name); put("path", layoutBench.fileOf(model, name).toString()); put("layout", toml)
        })
    }

    /** `save_animation_layout` — make a layout a model's working layout, the file the animation app opens. */
    fun saveAnimationLayout(arguments: JsonObject?): CallToolResult {
        val (model, name) = modelAndName(arguments) ?: return error("missing required arguments 'model' and 'name'")
        val text = arguments.string("layout") ?: return error("missing required argument 'layout' (a JSON or TOML AnimationLayout)")
        val document = try {
            parseDocument(text)
        } catch (e: Exception) {
            return error("could not parse the layout (expected a JSON or TOML AnimationLayout): ${e.message}")
        }
        val replaced = layoutBench.fileOf(model, name) != null
        val file = try {
            // Text without layers, areas or views keeps the ones the working layout has.
            if (document.presentation.isEmpty) layoutBench.write(model, name, document.layout)
            else layoutBench.writeDocument(model, name, document)
        } catch (e: Exception) {
            return error("could not save the layout: ${e.message}")
        }
        return result(
            (if (replaced) "Replaced" else "Saved") + " model '$model''s layout '$name' at $file. The animation app " +
                "opens it from there, and reloads it if it is open.",
            buildJsonObject { put("model", model); put("name", name); put("path", file.toString()); put("replaced", replaced) }
        )
    }

    /**
     * `edit_animation_layout` — apply a list of edit operations, all or none. Edits a model's working layout in
     * place when given `model` and `name`; edits and returns a layout given as text otherwise.
     */
    fun editAnimationLayout(arguments: JsonObject?): CallToolResult {
        val operations = arguments?.get("operations") as? JsonArray
            ?: return error("missing required argument 'operations' (a list of edit operations, each with an 'op')")
        val target = modelAndName(arguments)
        val given = arguments.string("layout")
        if ((target == null) == (given == null)) {
            return error("give either 'model' and 'name' (a working layout) or 'layout' (layout text), not both")
        }
        val document = try {
            if (target != null) layoutBench.readDocument(target.first, target.second) else parseDocument(given!!)
        } catch (e: Exception) {
            return error("could not read the layout: ${e.message}")
        }
        val outcome = try {
            ksl.service.capability.layout.LayoutEdits.apply(document, operations)
        } catch (e: ksl.service.capability.layout.LayoutEditException) {
            return error("nothing was changed: ${e.message}")
        }
        val edited = outcome.document
        val file = target?.let { (model, name) ->
            try {
                layoutBench.writeDocument(model, name, edited)
            } catch (e: Exception) {
                return error("could not save the edited layout: ${e.message}")
            }
        }
        val structured = buildJsonObject {
            putJsonArray("changes") { outcome.changes.forEach { add(it) } }
            if (file != null) put("path", file.toString()) else put("layout", edited.toToml())
        }
        val text = buildString {
            appendLine("Applied ${outcome.changes.size} edit(s)" + (file?.let { " to $it" } ?: "") + ":")
            outcome.changes.forEach { appendLine("- $it") }
            if (file == null) append(edited.toToml())
        }.trimEnd()
        return result(text, structured)
    }

    /**
     * The layout and run a check or a tidy reads: the working layout named by `model` and `name`, or layout text,
     * and the trace of the run `resultId` names, when one is given. Without a run only what shows at rest can be
     * judged.
     */
    private fun diagnosticSource(arguments: JsonObject?, document: LayoutDocument): Pair<AnimationSource?, String?> {
        val layout = document.layout
        val resultId = arguments.string("resultId")
            ?: return AnimationSource(layout, AnimationTraceHeader(), emptyList(), presentation = document.presentation) to null
        val traceFile = artifactStore.list(resultId)
            .firstOrNull { it.name.endsWith(".atf") || it.name.endsWith(".atf.gz") }
            ?.let { java.nio.file.Path.of(it.path) }
            ?: return null to "run '$resultId' has no animation trace. Re-run it with tracing enabled so it produces a .atf."
        return try {
            val traced = AnimationSource.load(null, traceFile)
            AnimationSource(layout, traced.header, traced.events, presentation = document.presentation) to null
        } catch (e: Exception) {
            null to "could not read the run's animation trace: ${e.message}"
        }
    }

    /** The findings as a reply's list, at most [MAX_FINDINGS] of them. */
    private fun findingsJson(findings: List<ksl.app.animation.diagnostics.LayoutFinding>) = buildJsonArray {
        findings.take(MAX_FINDINGS).forEach { add(ksl.service.capability.layout.LayoutFindings.toJson(it)) }
    }

    private fun findingLines(findings: List<ksl.app.animation.diagnostics.LayoutFinding>): String = buildString {
        findings.take(MAX_FINDINGS).forEach { f ->
            append("- [${f.severity.name.lowercase()}] ${f.check.id}: ${f.message}")
            f.fix?.let { append(" Fix: ${it.description}.") }
            appendLine()
        }
        if (findings.size > MAX_FINDINGS) appendLine("(${findings.size - MAX_FINDINGS} more not listed; fix these and check again)")
    }.trimEnd()

    /**
     * `check_animation_layout` — the defects in a layout, judged against a run: overlaps, a process drawn backwards,
     * queues drawn too short or under their resource, colours that mean a state, routes not drawn. Each finding
     * comes with its fix, as edit operations, where one can be worked out.
     */
    fun checkAnimationLayout(arguments: JsonObject?): CallToolResult {
        val projection = projectionArgument(arguments) { return error(it) }
        val target = modelAndName(arguments)
        val given = arguments.string("layout")
        if ((target == null) == (given == null)) {
            return error("give either 'model' and 'name' (a working layout) or 'layout' (layout text), not both")
        }
        val document = try {
            if (target != null) layoutBench.readDocument(target.first, target.second) else parseDocument(given!!)
        } catch (e: Exception) {
            return error("could not read the layout: ${e.message}")
        }
        val (source, problem) = diagnosticSource(arguments, document)
        if (source == null) return error(problem!!)
        val findings = try {
            ksl.app.animation.diagnostics.LayoutDiagnostics.check(source, arguments.string("view"), projection)
        } catch (e: Exception) {
            return error("could not check the layout: ${e.message}")
        }
        val withRun = arguments.string("resultId") != null
        val structured = buildJsonObject {
            put("count", findings.size)
            put("withRun", withRun)
            put("findings", findingsJson(findings))
        }
        val text = buildString {
            append(if (findings.isEmpty()) "No defects found" else "${findings.size} defect(s) found")
            appendLine(if (withRun) " across the run." else " at rest (give 'resultId' to judge the layout during the run).")
            append(findingLines(findings))
        }.trimEnd()
        return result(text, structured)
    }

    /**
     * `tidy_animation_layout` — makes the fixes the checks work out, one at a time, keeping each only when its defect
     * is gone and nothing that passed before fails; saves the working layout and lists what it changed and what is
     * left for a person to decide.
     */
    fun tidyAnimationLayout(arguments: JsonObject?): CallToolResult {
        val (model, name) = modelAndName(arguments) ?: return error("missing required arguments 'model' and 'name'")
        val document = try {
            layoutBench.readDocument(model, name)
        } catch (e: Exception) {
            return error("could not read the layout: ${e.message}")
        }
        val (source, problem) = diagnosticSource(arguments, document)
        if (source == null) return error(problem!!)
        val outcome = try {
            ksl.app.animation.diagnostics.LayoutDiagnostics.tidy(source)
        } catch (e: Exception) {
            return error("could not tidy the layout: ${e.message}")
        }
        val file = if (outcome.applied.isEmpty()) null else try {
            layoutBench.write(model, name, outcome.layout)
        } catch (e: Exception) {
            return error("could not save the tidied layout: ${e.message}")
        }
        val structured = buildJsonObject {
            putJsonArray("changes") { outcome.applied.forEach { f -> f.fix?.let { add(it.description) } } }
            put("remaining", findingsJson(outcome.remaining))
            file?.let { put("path", it.toString()) }
        }
        val text = buildString {
            if (outcome.applied.isEmpty()) appendLine("Nothing to tidy: no fix leaves the layout better.")
            else {
                appendLine("Made ${outcome.applied.size} fix(es) to $file:")
                outcome.applied.forEach { appendLine("- ${it.fix!!.description} (${it.check.id})") }
            }
            if (outcome.remaining.isNotEmpty()) {
                appendLine("Left for a person to decide (${outcome.remaining.size}):")
                append(findingLines(outcome.remaining))
            }
        }.trimEnd()
        return result(text, structured)
    }

    /** `save_layout_version` — keep a named copy of a model's working layout. */
    fun saveLayoutVersion(arguments: JsonObject?): CallToolResult {
        val (model, name) = modelAndName(arguments) ?: return error("missing required arguments 'model' and 'name'")
        val version = arguments.string("version")?.takeIf { it.isNotBlank() } ?: return error("missing required argument 'version'")
        val saved = try {
            layoutBench.saveVersion(model, name, version)
        } catch (e: Exception) {
            return error("could not save the version: ${e.message}")
        }
        return result(
            "Saved version '${saved.name}' of model '$model''s layout '$name'. Restore it with " +
                "restore_layout_version(model=\"$model\", name=\"$name\", version=\"${saved.name}\").",
            buildJsonObject { put("model", model); put("name", name); put("version", saved.name) }
        )
    }

    /** `restore_layout_version` — make a saved version a model's working layout again. */
    fun restoreLayoutVersion(arguments: JsonObject?): CallToolResult {
        val (model, name) = modelAndName(arguments) ?: return error("missing required arguments 'model' and 'name'")
        val version = arguments.string("version")?.takeIf { it.isNotBlank() } ?: return error("missing required argument 'version'")
        val file = try {
            layoutBench.restore(model, name, version)
        } catch (e: Exception) {
            return error("could not restore the version: ${e.message}")
        }
        return result(
            "Model '$model''s layout '$name' is version '$version' again, at $file.",
            buildJsonObject { put("model", model); put("name", name); put("version", version); put("path", file.toString()) }
        )
    }

    /** Replaces [resultId]'s frames with [images], returning their artifact names in order. */
    private fun saveFrames(resultId: String, images: List<java.awt.image.BufferedImage>): List<String> {
        val dir = artifactStore.dirFor(resultId).resolve(FRAMES_FOLDER)
        if (java.nio.file.Files.isDirectory(dir)) {
            java.nio.file.Files.walk(dir).use { w ->
                w.sorted(Comparator.reverseOrder()).forEach { java.nio.file.Files.deleteIfExists(it) }
            }
        }
        java.nio.file.Files.createDirectories(dir)
        return images.mapIndexed { i, img ->
            val name = "frame-%02d.png".format(i)
            javax.imageio.ImageIO.write(img, "png", dir.resolve(name).toFile())
            "$FRAMES_FOLDER/$name"
        }
    }

    /** One lock per run, so calls drawing frames of the same run take turns with its frames folder. */
    private val frameLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** [count] times spread evenly over [span], both ends included (its start alone when [count] is 1). */
    private fun evenlySpread(span: ClosedRange<Double>, count: Int): List<Double> =
        if (count == 1) listOf(span.start)
        else List(count) { i -> span.start + (span.endInclusive - span.start) * i / (count - 1) }

    /** A config-document scaffold result: the raw document as text (to edit and submit) plus
     *  the same parsed into `structuredContent` for typed access. */
    private fun documentResult(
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
    private fun sanitizeNonFinite(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.mapValues { sanitizeNonFinite(it.value) })
        is JsonArray -> JsonArray(element.map(::sanitizeNonFinite))
        is JsonPrimitive ->
            if (!element.isString && element.doubleOrNull?.isFinite() == false) JsonNull else element
    }

    /**
     * `run_template` — a ready-to-edit `RunConfiguration` document scaffold for a
     * model (controls and run parameters pre-filled at defaults). The agent edits
     * the values it wants and submits the document to `run_config`.
     */
    fun runTemplate(arguments: JsonObject?): CallToolResult {
        val bundleId = arguments.string("bundleId") ?: return error("missing required argument 'bundleId'")
        val modelId = arguments.string("modelId") ?: return error("missing required argument 'modelId'")
        val descriptor = registry.describeModel(bundleId, modelId)
            ?: return error("no model '$modelId' in bundle '$bundleId'")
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
    fun validateRun(arguments: JsonObject?): CallToolResult {
        val (text, argErr) = configDocText(arguments, "RunConfiguration")
        if (argErr != null) return argErr
        val config = try {
            ConfigDocuments.decodeRun(text!!)
        } catch (e: Exception) {
            return error("invalid RunConfiguration document: ${e.message}")
        }
        return validationResult(runService.validateRunConfig(config))
    }

    /** `validate_optimization_config` — validates an OptimizationRunConfiguration without running. */
    fun validateOptimization(arguments: JsonObject?): CallToolResult {
        val (text, argErr) = configDocText(arguments, "OptimizationRunConfiguration")
        if (argErr != null) return argErr
        val config = try {
            ConfigDocuments.decodeOptimization(text!!)
        } catch (e: Exception) {
            return error("invalid OptimizationRunConfiguration document: ${e.message}")
        }
        return validationResult(runService.validateOptimizationConfig(config))
    }

    // ----- preview: canonical echo + workload/cost (Phase 8 Tier C) -----

    /** `preview_run_config` — the canonical RunConfiguration + its workload (no run). */
    fun previewRun(arguments: JsonObject?): CallToolResult {
        val (text, argErr) = configDocText(arguments, "RunConfiguration")
        if (argErr != null) return argErr
        val config = try {
            ConfigDocuments.decodeRun(text!!)
        } catch (e: Exception) {
            return error("invalid RunConfiguration document: ${e.message}")
        }
        return previewResult(DocumentPreview.forRun(config))
    }

    /** `preview_optimization_config` — the canonical document + its iteration/replication budget. */
    fun previewOptimization(arguments: JsonObject?): CallToolResult {
        val (text, argErr) = configDocText(arguments, "OptimizationRunConfiguration")
        if (argErr != null) return argErr
        val config = try {
            ConfigDocuments.decodeOptimization(text!!)
        } catch (e: Exception) {
            return error("invalid OptimizationRunConfiguration document: ${e.message}")
        }
        return previewResult(DocumentPreview.forOptimization(config))
    }

    /** `preview_experiment_config` — the canonical document + the design-point/replication count. */
    fun previewExperiment(arguments: JsonObject?): CallToolResult {
        val (text, argErr) = configDocText(arguments, "ExperimentConfiguration")
        if (argErr != null) return argErr
        val config = try {
            ConfigDocuments.decodeExperiment(text!!)
        } catch (e: Exception) {
            return error("invalid ExperimentConfiguration document: ${e.message}")
        }
        return try {
            previewResult(DocumentPreview.forExperiment(config))
        } catch (e: Exception) {
            error("cannot preview experiment: ${e.message}")
        }
    }

    /** `preview_fit_config` — the canonical document + the dataset/estimator counts. */
    fun previewFit(arguments: JsonObject?): CallToolResult {
        val (text, argErr) = configDocText(arguments, "FitConfiguration")
        if (argErr != null) return argErr
        val config = try {
            ConfigDocuments.decodeFit(text!!)
        } catch (e: Exception) {
            return error("invalid FitConfiguration document: ${e.message}")
        }
        return previewResult(DocumentPreview.forFit(config))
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

    /** Preview envelope: the canonical document + workload as `structuredContent`, with a
     *  human-readable workload digest in the text so the agent can report the cost before running. */
    private fun previewResult(preview: JsonObject): CallToolResult =
        result(previewSummary(preview), preview)

    private fun previewSummary(preview: JsonObject): String = buildString {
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
    private fun validationResult(validation: ValidationResult): CallToolResult =
        result(validationSummary(validation), validationStructured(validation))

    private fun validationStructured(validation: ValidationResult): JsonObject =
        buildJsonObject {
            put("valid", validation.isValid)
            putJsonArray("errors") {
                validation.errors.forEach { add(buildJsonObject { put("path", it.path); put("message", it.message); put("code", it.code) }) }
            }
            putJsonArray("warnings") {
                validation.warnings.forEach { add(buildJsonObject { put("path", it.path); put("message", it.message); put("code", it.code) }) }
            }
        }

    private fun validationSummary(validation: ValidationResult): String = buildString {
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

    /**
     * `run_model` — the blocking convenience: builds the single-run document from
     * flattened arguments and runs it through the *same* cached document path as
     * `run_config`, returning a compact result card (Phase 8.5) with a `resultId`.
     * Because it keys on the built `RunConfiguration`, an identical run authored
     * either way shares one cache entry. Optional `numberOfReplications` /
     * `lengthOfReplication` override the model defaults; `inputs` is a
     * `{inputKey: value}` map; `useCache` (default true) can force a re-run.
     */
    suspend fun runModel(arguments: JsonObject?): CallToolResult {
        val (built, argError) = buildRun(arguments)
        if (argError != null) return argError
        built!!
        return incrementalRunConfig(built.config, useCache(arguments))
    }

    /**
     * The cache-aware single-run path shared by `run_model` and `run_config`.
     * Routes through [IncrementalRunCache], so an escalated replication count
     * reuses a cached shorter run (running only the missing replications and
     * combining) instead of recomputing from scratch — exact, and bounded in
     * storage (sufficient statistics, no per-replication arrays).
     */
    private suspend fun incrementalRunConfig(config: ksl.app.config.RunConfiguration, useCache: Boolean): CallToolResult {
        // Validated here rather than only in `run_config`, because this is the one path both document
        // and flattened runs funnel through. `run_model` and `submit_run` never validated at all, so an
        // out-of-bounds control on those paths produced no warning anywhere -- a wider hole than
        // `run_config` throwing its warnings away. Errors are left to the callers that already reject
        // on them; taking warnings here changes no run's outcome, only what the result admits to.
        val warnings = runCatching { runService.validateRunConfig(config).warnings }.getOrDefault(emptyList())
        val salt = CacheVersion.forRun(registry, config)
        // resultId is keyed off the original config (matches IncrementalRunCache's
        // own exactKey), so redirecting the run's output below is an execution
        // detail that does not affect caching.
        val resultId = ResultKeys.forRunConfig(config, salt)
        val reportRequest = reportRequestFor(config.outputConfig)
        // An animation trace is requested when the config names a trace file; redirect it into the
        // result's artifact dir (preserving the chosen filename) so get_artifact returns the .atf.
        // The attachment writes animationTraceFile verbatim, so the server owns the location.
        val traceName = config.tracingConfig.animationTraceFile?.let { java.nio.file.Path.of(it).fileName.toString() }
        // Redirect output into the server-owned per-result dir when the run produces any managed
        // output: Welch/trace reports OR a KSL database (for analysis) OR an animation trace.
        val capturesOutput = reportRequest != null || config.outputConfig.enableKSLDatabase || traceName != null
        val cached = try {
            IncrementalRunCache.run(resultStore, json, config, useCache, salt) { cfg ->
                // Only a run that executes is begun, and its folders are resolved after that: a cached answer keeps
                // its folders where they were written, and a run after a change of workspace writes into the new one.
                artifactStore.beginRun(resultId)
                resultStore.beginRun(resultId)
                val traceArtifact = traceName?.let { artifactStore.dirFor(resultId).resolve(it) }
                val captureDir = if (capturesOutput) artifactStore.outputDirFor(resultId) else null
                var runCfg = if (captureDir != null) {
                    cfg.copy(outputConfig = cfg.outputConfig.copy(outputDirectory = captureDir.toString()))
                } else cfg
                if (traceArtifact != null) {
                    runCfg = runCfg.copy(tracingConfig = runCfg.tracingConfig.copy(animationTraceFile = traceArtifact.toString()))
                }
                val result = runJobs.result(runJobs.register { runService.submitRunConfig(runCfg) }.jobId)
                    ?: kotlin.error("run vanished")
                if (reportRequest != null && captureDir != null) {
                    runCatching { reportArtifacts.materialize(artifactStore.dirFor(resultId), captureDir, reportRequest) }
                }
                result.toDto().withArtifacts(artifactStore.list(resultId))
            }
        } catch (e: JobAtCapacityException) {
            abandonRun(resultId)
            return error("server is at capacity (${e.limit} concurrent jobs); try again shortly")
        } catch (e: Exception) {
            abandonRun(resultId)
            return error("run failed: ${e.message}")
        }
        if (capturesOutput) writeRunMeta(cached) // annotate the content-hash run folder (discoverability)
        return runResult(cached, warnings)
    }

    /** A run that did not start or failed: an earlier copy of its result is found again. */
    private fun abandonRun(resultId: String) {
        artifactStore.abandonRun(resultId)
        resultStore.abandonRun(resultId)
    }

    /** Writes a human-readable `meta.json` into a run's result folder so the content-hash directory is
     *  self-describing (kind / model / experiment / completion), for a user browsing the filesystem. Best-effort. */
    private fun writeRunMeta(cached: ksl.service.store.CachedResult) {
        runCatching {
            val stored = cached.stored
            val summary = stored.payload.jsonObject["summary"] as? JsonObject
            val meta = buildJsonObject {
                put("resultId", stored.resultId)
                put("kind", stored.kind.name.lowercase())
                summary?.get("modelIdentifier")?.let { put("model", it) }
                summary?.get("experimentName")?.let { put("experiment", it) }
                summary?.get("endTime")?.let { put("completedAt", it) }
                summary?.get("endingStatus")?.let { put("status", it) }
            }
            artifactStore.writeMeta(stored.resultId, json.encodeToString(JsonObject.serializer(), meta))
        }
    }

    /**
     * The reports to render for a run, derived from its capture toggles: a Welch report when Welch
     * analysis was captured, a trace report when response tracing was; null when neither (no post-run
     * reporting) — **in the formats `outputConfig.reports` names**.
     *
     * Those formats used to be ignored: both reports took their default of HTML alone, so a config
     * asking for MARKDOWN got HTML and nothing said otherwise. That is the whole of what the field can
     * mean on this path, and it now means it.
     *
     * What it does **not** mean, because its type cannot carry it: `reports` is a set of *formats*, not
     * a set of report kinds, so naming a format does not cause a report to exist. A run that captured
     * neither Welch analysis nor a response trace has nothing to render in any format, and
     * `reports = ["HTML"]` alone produces no artifact. The field's own documentation describes it as
     * driving "the Single app's pre-run auto-render workflow"; an agent reading the name as "make me a
     * report" is reading a promise it never made, which is why the tool schema now says so as well.
     */
    private fun reportRequestFor(outputConfig: ksl.app.config.OutputConfig): ksl.service.capability.report.ReportRequest? {
        // Empty is the default rather than "no formats": a config that cleared the set was asking for
        // the default, not for a report with no representation.
        val formats = outputConfig.reports.map { it.name }.ifEmpty { listOf("HTML") }
        val request = ksl.service.capability.report.ReportRequest(
            welch = if (outputConfig.enableWelchAnalysis) ksl.service.capability.report.WelchReport(formats = formats) else null,
            trace = if (outputConfig.enableResponseTrace) ksl.service.capability.report.TraceReport(formats = formats) else null,
        )
        return if (request.isEmpty) null else request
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
    fun submitRun(arguments: JsonObject?): CallToolResult {
        val (built, argError) = buildRun(arguments)
        if (argError != null) return argError
        built!!
        // The submit path returns before the run finishes, so a warning reported only on the terminal
        // result would reach the caller long after they could act on it -- and a caller that polls
        // `get_run_result` may never read this envelope again. Report it here as well as there.
        val warnings = runCatching { runService.validateRunConfig(built.config).warnings }.getOrDefault(emptyList())
        return when (val outcome = runApp.submitRun(built.config, built.key, built.request, useCache(arguments))) {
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
                if (warnings.isNotEmpty()) put("warnings", warningsArray(warnings))
            })
            is RunSubmitOutcome.AtCapacity ->
                error("server is at capacity (${outcome.limit} concurrent runs); try again shortly")
            is RunSubmitOutcome.Failed -> error("could not start run: ${outcome.message}")
        }
    }

    /**
     * `get_run_events` — a non-blocking snapshot of a run's journaled events
     * from `fromOffset`. The journal retains every event, so a late or
     * reconnecting caller replays from any offset. Returns the events, the next
     * offset to poll from, and the job's status.
     */
    fun getRunEvents(arguments: JsonObject?): CallToolResult {
        val jobId = arguments.string("jobId") ?: return error("missing required argument 'jobId'")
        val fromOffset = (arguments.int("fromOffset") ?: 0).coerceAtLeast(0)
        val snapshot = runApp.eventsSnapshot(jobId, fromOffset) ?: return error("unknown jobId '$jobId'")
        // A page at a time: a batch journals two events per replication, so a long batch's journal is tens of
        // thousands of events, and a scenario's completion event carries every statistic it collected.
        val page = snapshot.events.take(MAX_EVENTS_PER_CALL)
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
                        put("detail", event.toString().let { if (it.length > MAX_EVENT_DETAIL_CHARS) it.take(MAX_EVENT_DETAIL_CHARS) + "…" else it })
                    })
                }
            }
        })
    }

    /**
     * `get_run_result` — once the run has finished, a compact result card with a
     * `resultId` (the full payload is retrievable via `get_result`); a
     * `{status: RUNNING}` marker while still in flight. On the first terminal
     * fetch the result is stored under its content key (store-on-completion), so
     * it is projectable and an identical future submit is a cache hit. A cached /
     * content-key `jobId` resolves straight from the store.
     */
    suspend fun getRunResult(arguments: JsonObject?): CallToolResult {
        val jobId = arguments.string("jobId") ?: return error("missing required argument 'jobId'")
        return when (val outcome = runApp.getRunResult(jobId)) {
            is RunResultOutcome.Running -> result(
                "Run status: ${outcome.status} — not finished; poll get_run_result again.",
                buildJsonObject { put("status", outcome.status) },
            )
            is RunResultOutcome.Ready -> runResult(outcome.cached)
            RunResultOutcome.Unavailable -> error("result for '$jobId' is unavailable")
            RunResultOutcome.EvictedBase ->
                error("the incremental base run was evicted before completion; please re-submit")
            RunResultOutcome.Unknown -> error("unknown jobId '$jobId'")
        }
    }

    /**
     * `cancel_run` — requests cancellation of a still-running job started by
     * `submit_run`. Reports `cancelled:true` only when the job was running and a
     * cancel was issued; an unknown, already-terminal, or evicted job is a clean
     * `cancelled:false` (not an error), so an agent can cancel idempotently.
     */
    fun cancelRun(arguments: JsonObject?): CallToolResult {
        val jobId = arguments.string("jobId") ?: return error("missing required argument 'jobId'")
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
    private fun applyInputs(
        config: RunConfiguration,
        arguments: JsonObject?,
    ): Pair<RunConfiguration?, CallToolResult?> {
        val element = arguments?.get("inputs") ?: return config to null
        val outer = element as? JsonObject
            ?: return null to error("'inputs' must be an object of {inputKey: value}, optionally keyed by scenario name")
        if (outer.isEmpty()) return config to null

        // Keyed-by-scenario when every value is itself an object; otherwise a flat map for all scenarios.
        val perScenario = outer.values.all { it is JsonObject }
        val names = config.scenarios.map { it.name }
        if (perScenario) {
            val unknown = outer.keys.filterNot { it in names }
            if (unknown.isNotEmpty()) {
                return null to error(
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
                        ?: return null to error("no model '" + ref.modelId + "' in bundle '" + ref.bundleId + "'")
                is ksl.app.config.ModelReference.ByProviderId ->
                    registry.descriptorForModelId(ref.providerId)
                        ?: return null to error("no model '" + ref.providerId + "' is known to this server")
                else -> return null to error(
                    "scenario '" + scenario.name + "' names its model in a form whose descriptor this " +
                        "server cannot resolve (" + ref::class.simpleName + "), so 'inputs' cannot be " +
                        "bound; write controlOverrides / rvOverrides directly, or reference the model " +
                        "by provider id or by bundle and model id",
                )
            }
            val bound = try {
                RunInputs.bind(descriptor, inputs)
            } catch (e: IllegalArgumentException) {
                return null to error("scenario '" + scenario.name + "': " + (e.message ?: "invalid inputs"))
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

    /**
     * A document decode failure, with kotlinx's developer-facing advice replaced by something a caller
     * can act on.
     *
     * The raw message for a misspelled key reads "Encountered an unknown key 'parameters' ... Use
     * 'ignoreUnknownKeys = true' in 'Json {}' builder" — written for whoever maintains the server, and
     * it points an agent at a fix it cannot make. The key it names is the useful part, so that is kept
     * and the advice is replaced.
     */
    private fun documentError(kind: String, e: Exception): String {
        val raw = e.message ?: return "invalid $kind document"
        val unknownKey = Regex("""[Uu]nknown key '([^']+)'""").find(raw)?.groupValues?.get(1)
        return if (unknownKey != null) {
            "invalid $kind document: '$unknownKey' is not a field of this document at that position. " +
                "Start from ${if (kind == "RunConfiguration") "run_template" else "the matching *_template tool"}, " +
                "which emits every field with its default, and edit that — and note that a scenario's " +
                "control and RV overrides can be given as a flat 'inputs' argument instead, keyed as " +
                "describe_model advertises."
        } else {
            "invalid $kind document: $raw"
        }
    }

    /** A built single-run document plus its content key and canonical request. */
    private class BuiltRun(val config: RunConfiguration, val key: String, val request: JsonElement)

    /**
     * Builds the single-run document from flattened arguments (shared by
     * `run_model` and `submit_run`). The second slot of the pair is a fatal
     * argument error when the first is null.
     */
    private fun buildRun(arguments: JsonObject?): Pair<BuiltRun?, CallToolResult?> {
        val bundleId = arguments.string("bundleId") ?: return null to error("missing required argument 'bundleId'")
        val modelId = arguments.string("modelId") ?: return null to error("missing required argument 'modelId'")
        val descriptor = registry.describeModel(bundleId, modelId)
            ?: return null to error("no model '$modelId' in bundle '$bundleId'")
        // Route the agent's input map (the keys describe_model advertises) to
        // control / RV overrides; an unknown key is a clear error.
        val bound = try {
            RunInputs.bind(descriptor, parseInputs(arguments?.get("inputs")))
        } catch (e: IllegalArgumentException) {
            return null to error(e.message ?: "invalid inputs")
        }
        // Random-stream control: replicationSet selects an independent, reproducible
        // realization (0 = the canonical run); the stride is k × the effective rep
        // count so the substream blocks don't overlap. antithetic opts into antithetic
        // variates for variance reduction.
        val replicationSet = arguments.int("replicationSet")
        if (replicationSet != null && replicationSet < 0) {
            return null to error("'replicationSet' must be >= 0")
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
        return BuiltRun(
            config = config,
            key = ResultKeys.forRunConfig(config, CacheVersion.forRun(registry, config)),
            request = json.parseToJsonElement(RunConfigurationJson.encode(config)),
        ) to null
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
    suspend fun runConfig(arguments: JsonObject?): CallToolResult {
        val (text, argErr) = configDocText(arguments, "RunConfiguration")
        if (argErr != null) return argErr
        val decoded = try {
            ConfigDocuments.decodeRun(text!!)
        } catch (e: Exception) {
            return error(documentError("RunConfiguration", e))
        }
        // Applied before validation, so the validator sees the configuration that will actually run and
        // its warnings describe the effective values rather than the document's.
        val (config, inputsError) = applyInputs(decoded, arguments)
        if (inputsError != null) return inputsError
        config!!
        val validation = runService.validateRunConfig(config)
        if (!validation.isValid) return validationError(validation)
        return incrementalRunConfig(config, useCache(arguments))
    }

    /**
     * `run_optimization_config` — the document-centric path for optimization:
     * runs a complete `OptimizationRunConfiguration` document as authored,
     * validated first.
     */
    suspend fun runOptimizationConfig(arguments: JsonObject?): CallToolResult {
        val (text, argErr) = configDocText(arguments, "OptimizationRunConfiguration")
        if (argErr != null) return argErr
        val config = try {
            ConfigDocuments.decodeOptimization(text!!)
        } catch (e: Exception) {
            return error("invalid OptimizationRunConfiguration document: ${e.message}")
        }
        val validation = runService.validateOptimizationConfig(config)
        if (!validation.isValid) return validationError(validation)
        return runCached(
            key = ResultKeys.forOptimizationConfig(config, CacheVersion.forOptimization(registry, config)),
            kind = ResultKind.OPTIMIZATION,
            request = json.parseToJsonElement(OptimizationRunConfigurationJson.encode(config)),
            useCache = useCache(arguments),
            failMessage = "optimization failed",
        ) {
            runJobs.result(runJobs.register { runService.submitOptimizationConfig(config) }.jobId)
                ?: kotlin.error("optimization vanished")
        }
    }

    /**
     * The one cached run-and-card path every run tool funnels through (Phase 8
     * §4/§5): on a cache miss it runs [produce], maps the terminal result to a
     * `RunResultDto`, stores it under [key], and returns a compact card; on a hit
     * it returns the stored card without running. So caching and progressive
     * disclosure are identical across the flattened and document tools.
     */
    private suspend fun runCached(
        key: String,
        kind: ResultKind,
        request: JsonElement,
        useCache: Boolean,
        failMessage: String,
        produce: suspend () -> RunResult,
    ): CallToolResult {
        val cached = try {
            resultStore.cachedRun(key, kind, request, useCache) {
                // Only a run that executes is begun: a cached answer keeps its folders where they were written.
                artifactStore.beginRun(key)
                try {
                    json.encodeToJsonElement(
                        RunResultDto.serializer(),
                        produce().toDto().withArtifacts(artifactStore.list(key)),
                    )
                } catch (e: Throwable) {
                    artifactStore.abandonRun(key)
                    throw e
                }
            }
        } catch (e: JobAtCapacityException) {
            return error("server is at capacity (${e.limit} concurrent jobs); try again shortly")
        } catch (e: Exception) {
            return error("$failMessage: ${e.message}")
        }
        return runResult(cached)
    }

    /** The optional `useCache` flag (default true); `false` forces a re-run. */
    private fun useCache(arguments: JsonObject?): Boolean =
        arguments?.get("useCache")?.jsonPrimitive?.booleanOrNull ?: true

    /**
     * Extracts the configuration-document text from the `config` argument, which may be
     * either a JSON document object (back-compat) or a string carrying the document as
     * JSON **or TOML** text. The typed [ksl.service.config.ConfigDocuments] decoder then
     * accepts either format, so an agent can pass a `.toml` file's contents verbatim —
     * e.g. a scenario file saved by the KSL desktop app — without converting it to JSON.
     */
    private fun configDocText(arguments: JsonObject?, docType: String): Pair<String?, CallToolResult?> =
        when (val element = arguments?.get("config")) {
            null -> null to error("missing required argument 'config' (a $docType document object, or a JSON/TOML string)")
            is JsonObject -> element.toString() to null
            is JsonPrimitive ->
                if (element.isString) element.content to null
                else null to error("'config' must be a $docType document object or a JSON/TOML string")
            else -> null to error("'config' must be a $docType document object or a JSON/TOML string")
        }

    /**
     * The structured-output envelope for an execution result (structured-output
     * Phase 1): the text content is a **complete, presentation-ready summary**
     * (every response with its full statistics, every design point, the
     * optimization best), and [CallToolResult.structuredContent] carries the
     * **full** result payload — so the agent has the exact data without a second
     * `get_result` round-trip and an ad-hoc parse. The projection tools
     * ([getResult] / [getResponse] / [getDesignPoint]) remain for deep drill-down
     * on very large retained results.
     */
    private fun runResult(
        stored: StoredResult,
        fromCache: Boolean,
        reused: Int = 0,
        warnings: List<ksl.app.validation.FieldError> = emptyList(),
    ): CallToolResult {
        val full = runStructured(stored, fromCache, reused, warnings)
        if (full.toString().length <= MAX_INLINE_RESULT_CHARS) {
            return result(runSummary(stored, fromCache, warnings), full)
        }
        // Too large to deliver whole: a ten-scenario batch with hundreds of responses is megabytes of
        // statistics, and a reply that size is one the connection does not survive. The outline names every
        // part, links the files, and leaves the statistics to the drill-down tools.
        val outlined = result(outlineSummary(stored, fromCache, warnings), outline(full))
        return outlined.copy(content = outlined.content + artifactLinks(full))
    }

    /** [full] with every list of statistics replaced by its size, marked `truncated`. */
    private fun outline(full: JsonObject): JsonObject {
        fun counted(o: JsonObject): JsonObject = buildJsonObject {
            o.forEach { (k, v) ->
                when {
                    k in OUTLINED_LISTS && v is JsonArray -> put("${k}Count", v.size)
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
    private fun artifactLinks(full: JsonObject): List<io.modelcontextprotocol.kotlin.sdk.types.ResourceLink> =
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
    private fun outlineSummary(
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
                p["best"]?.let { appendLine("Best solution: $it") }
                appendLine("${(p["iterations"] as JsonArray).size} iteration(s); inspect the search with get_design_point / get_run_events.")
            } else {
                appendLine("${(p["responses"] as? JsonArray)?.size ?: 0} response(s); fetch one with get_response(resultId, name).")
            }
        }.trimEnd()
    }

    private fun runResult(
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
    private fun warningsArray(warnings: List<ksl.app.validation.FieldError>): JsonArray =
        buildJsonArray {
            warnings.forEach {
                add(buildJsonObject { put("path", it.path); put("message", it.message); put("code", it.code) })
            }
        }

    /** Full result payload + run metadata as one object (conforms to the run outputSchema). */
    private fun runStructured(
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
    private fun runSummary(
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
                    p["best"]?.let { appendLine("Best solution: $it") }
                    appendLine("Iterations evaluated: ${p["iterations"]?.jsonArray?.size ?: 0}")
                }
                "failed" -> appendLine("Error: ${p.str("message")}")
                "cancelled" -> appendLine("Cancelled: ${p.str("reason")}")
            }
            nextSteps(type).takeIf { it.isNotBlank() }?.let { appendLine(); append(it) }
        }.trimEnd()
    }

    /** A short "what to do next" line appended to heavy result summaries (B0 signposting) so the
     *  model keeps moving without re-deriving the workflow. The batch line also carries the
     *  database-gate note (4a): headless comparison works, but reports + experiment_regression
     *  need the run's database (enableKSLDatabase). */
    private fun nextSteps(type: String?): String = when (type) {
        "completed" -> "Next steps: compare settings with a scenario batch (run_config) · optimize " +
            "inputs (run_optimization) · drill into one response (get_response)."
        "batch" -> "Next steps: rank the configurations with db_compare (works headless) · if this was " +
            "a designed experiment, find which factors matter with experiment_regression · render a " +
            "report with db_compare_report / db_summary_report. Reports and experiment_regression need " +
            "the run's database — set enableKSLDatabase on the run."
        "optimization" -> "Next steps: refine by tightening the decision-variable bounds or raising " +
            "replicationsPerEvaluation · inspect the search with get_design_point / get_run_events."
        else -> ""
    }

    private fun JsonObject.str(key: String): String = this[key]?.jsonPrimitive?.contentOrNull ?: ""

    /** A p-value cell: the number, or "not available" when the test could not be done (stored as NaN or null). */
    private fun JsonObject.pValueText(key: String): String {
        val v = this[key] as? JsonPrimitive ?: return "not available"
        return if (v is JsonNull || v.doubleOrNull?.isFinite() == false) "not available" else v.content
    }

    companion object {
        /**
         * The most characters of structured result a run tool returns inline. Above it the reply is the result's
         * outline with links: a client and its connection cope with a few hundred kilobytes, not tens of
         * megabytes, and an agent cannot use statistics that do not fit its context anyway.
         */
        const val MAX_INLINE_RESULT_CHARS: Int = 256 * 1024

        /** The most events `get_run_events` returns in one call, and the longest detail it gives one. */
        const val MAX_EVENTS_PER_CALL: Int = 500
        const val MAX_EVENT_DETAIL_CHARS: Int = 2000

        /** Frames rendered when no times are given, the most one call renders, and how many come back inline. */
        const val DEFAULT_FRAMES: Int = 6
        const val MAX_FRAMES: Int = 24
        const val MAX_INLINE_FRAMES: Int = 3

        /** The artifact folder a run's frames are saved in. */
        const val FRAMES_FOLDER: String = "frames"

        /** The most layout findings one reply lists; the count says how many there are in all. */
        const val MAX_FINDINGS: Int = 60

        /** The lists of statistics an outline replaces by their sizes. */
        private val OUTLINED_LISTS = setOf("responses", "iterations")
    }

    /** `get_result` — the full retained result by id (no re-run). Projected back through
     *  the SAME envelope the run/fit tools use, so the agent gets the complete summary +
     *  structuredContent it would have on the original call. */
    fun getResult(arguments: JsonObject?): CallToolResult {
        val id = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val stored = resultStore.get(id) ?: return error("no retained result '$id'")
        return when (stored.kind) {
            ResultKind.FIT -> fitResult(CachedResult(stored, fromCache = true))
            else -> runResult(stored, fromCache = true)
        }
    }

    /** `list_responses` — the response names available in a retained result. */
    fun listResponses(arguments: JsonObject?): CallToolResult {
        val id = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val stored = resultStore.get(id) ?: return error("no retained result '$id'")
        val names = responsesFrom(stored.payload.jsonObject).map { it.jsonObject["name"]!!.jsonPrimitive.content }
        val payload = buildJsonObject { putJsonArray("responses") { names.forEach { add(it) } } }
        val summary = if (names.isEmpty()) {
            "No responses in result '$id'."
        } else {
            "${names.size} response(s): ${names.joinToString(", ")}"
        }
        return result(summary, payload)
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
    private fun artifactJson(ref: ksl.service.capability.run.dto.ArtifactRef): JsonObject =
        buildJsonObject {
            put("name", ref.name)
            put("mediaType", ref.mediaType)
            put("path", ref.path)
            ref.url?.let { put("url", it) }
        }

    /** `get_artifacts` — the rendered artifacts (reports, plot images, exports) retained for a result. */
    fun getArtifacts(arguments: JsonObject?): CallToolResult {
        val resultId = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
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

    // ─── G2: document persistence (save/reload authored configs + layouts) + result discovery ───

    private val documentKinds = setOf("run", "experiment", "optimization", "fit", "layout")

    /** `save_document` — save a config or layout document under a name so it survives across sessions
     *  and can be reloaded/restarted (the server analogue of the desktop apps' configs/ folder). */
    fun saveDocument(arguments: JsonObject?): CallToolResult {
        val kind = arguments.string("kind")?.lowercase() ?: return error("missing required argument 'kind' (one of $documentKinds)")
        if (kind !in documentKinds) return error("unknown kind '$kind'; expected one of $documentKinds")
        val name = arguments.string("name") ?: return error("missing required argument 'name'")
        val content = arguments.string("content") ?: return error("missing required argument 'content' (the document text — a run/experiment/optimization/fit config or an animation layout)")
        val path = documentStore.save(kind, name, content)
        return result(
            "Saved $kind document '$name' at $path. Reload it with load_document(kind=\"$kind\", name=\"$name\").",
            buildJsonObject { put("kind", kind); put("name", name); put("path", path.toString()) },
        )
    }

    /**
     * `export_layout` — write an animation layout as a `.lay.toml` (or `.lay.json`) file the desktop animation app
     * can open directly. Unlike save_document (which persists into the server's document store under a bare name),
     * this writes a proper extension-typed layout file into `dir` — point it at the app's
     * `<workspace>/KSLAnimation/<ModelName>/layouts/` folder to have it auto-listed.
     */
    fun exportLayout(arguments: JsonObject?): CallToolResult {
        val layoutText = arguments.string("layout")
            ?: return error("missing required argument 'layout' (a JSON or TOML AnimationLayout)")
        val name = arguments.string("name") ?: return error("missing required argument 'name'")
        val dirArg = arguments.string("dir")
            ?: return error(
                "missing required argument 'dir' (the target folder, e.g. the animation app's " +
                    "<workspace>/KSLAnimation/<ModelName>/layouts)",
            )
        val format = when (arguments.string("format")?.lowercase()) {
            null, "toml" -> "toml"
            "json" -> "json"
            else -> return error("'format' must be toml or json")
        }
        val document = try {
            parseDocument(layoutText)
        } catch (e: Exception) {
            return error("could not parse the layout (expected a JSON or TOML AnimationLayout): ${e.message}")
        }
        val base = name.removeSuffix(".lay.toml").removeSuffix(".lay.json").removeSuffix(".toml").removeSuffix(".json")
        val target = try {
            val dir = java.nio.file.Path.of(dirArg)
            java.nio.file.Files.createDirectories(dir)
            val p = dir.resolve("$base.lay.$format")
            java.nio.file.Files.writeString(p, document.encode(toml = format == "toml"))
            p
        } catch (e: Exception) {
            return error("could not write the layout file to '$dirArg': ${e.message}")
        }
        return result(
            "Exported the layout to $target. Open it in the desktop animation app (Open layout → *.lay.$format); " +
                "placed in a model's <workspace>/KSLAnimation/<ModelName>/layouts/ folder it is auto-listed.",
            buildJsonObject { put("path", target.toString()); put("format", format) },
        )
    }

    /** `load_document` — the saved content for (kind, name), ready to submit / re-render. */
    fun loadDocument(arguments: JsonObject?): CallToolResult {
        val kind = arguments.string("kind") ?: return error("missing required argument 'kind'")
        val name = arguments.string("name") ?: return error("missing required argument 'name'")
        val content = documentStore.load(kind, name) ?: return error("no $kind document named '$name' (list them with list_documents)")
        return result(content, buildJsonObject { put("kind", kind); put("name", name); put("content", content) })
    }

    /** `list_documents` — the saved documents, optionally filtered by kind. */
    fun listDocuments(arguments: JsonObject?): CallToolResult {
        val docs = documentStore.list(arguments.string("kind"))
        val structured = buildJsonObject {
            putJsonArray("documents") {
                docs.forEach { add(buildJsonObject { put("kind", it.kind); put("name", it.name); put("bytes", it.bytes); put("path", it.path) }) }
            }
        }
        val summary = if (docs.isEmpty()) "No saved documents." else
            "${docs.size} saved document(s):\n" + docs.joinToString("\n") { "  - [${it.kind}] ${it.name}" }
        return result(summary, structured)
    }

    /** `delete_document` — remove a saved document. */
    fun deleteDocument(arguments: JsonObject?): CallToolResult {
        val kind = arguments.string("kind") ?: return error("missing required argument 'kind'")
        val name = arguments.string("name") ?: return error("missing required argument 'name'")
        val removed = documentStore.delete(kind, name)
        return result(
            if (removed) "Deleted $kind document '$name'." else "No $kind document named '$name' to delete.",
            buildJsonObject { put("deleted", removed) },
        )
    }

    /** `list_results` — every retained result the server produced (id, kind, outcome, artifacts), so a returning
     *  user can find and fetch their runs / reports / databases / traces / images. */
    fun listResults(arguments: JsonObject?): CallToolResult {
        data class Row(val id: String, val kind: String, val outcome: String, val artifacts: List<String>)
        val rows = resultStore.allIds().mapNotNull { id ->
            resultStore.get(id)?.let { stored ->
                // A retained failure is reviewable here but was never served as a cache hit.
                val outcome = if (stored.holdsServableResult()) "ok" else "failed"
                Row(id, stored.kind.name, outcome, artifactStore.list(id).map { a -> a.name })
            }
        }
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
    fun getArtifact(arguments: JsonObject?): CallToolResult {
        val resultId = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val name = arguments.string("name") ?: return error("missing required argument 'name'")
        val file = artifactStore.resolve(resultId, name)
            ?: return error("no artifact '$name' for result '$resultId'")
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

    // External KSL databases opened via db_open_external: resultId -> the database's own path (a file,
    // or a Derby directory), so a foreign database (one the server did not produce) is analyzed by the
    // same db_* tools.
    private val externalDbs = ConcurrentHashMap<String, java.nio.file.Path>()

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
            return null to error(
                "unsupported report format(s) " + unknown.joinToString(", ") { "'" + it + "'" } +
                    "; valid formats are " + valid.joinToString(", ") { it.name },
            )
        }
        val parsed = named.mapNotNull { s -> valid.firstOrNull { it.name.equals(s, ignoreCase = true) } }.toSet()
        return parsed.ifEmpty { setOf(ksl.app.config.ReportFormat.HTML) } to null
    }

    /** Where the db_* tools find [resultId]'s database: a registered external database's own path, else the
     *  result's output directory, which is searched for its database. */
    private fun dbLocationFor(resultId: String): java.nio.file.Path =
        externalDbs[resultId] ?: artifactStore.outputDirFor(resultId)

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
    private fun dbUnavailable(resultId: String, extra: JsonObject = JsonObject(emptyMap())): CallToolResult {
        // Looked up rather than listed: the listing is the current workspace's, and a result from an earlier one is
        // still known.
        val known = externalDbs.containsKey(resultId) || resultStore.get(resultId) != null
        val message = if (known) {
            ksl.service.capability.dbanalysis.NO_DATABASE_MESSAGE
        } else {
            "No result '" + resultId + "' is known to this server, so there is no database to analyze. " +
                "Check the resultId — a run returns it as 'resultId', and list_results shows the ids " +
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
    fun dbOpenExternal(arguments: JsonObject?): CallToolResult {
        val pathStr = arguments.string("path") ?: return error("missing required argument 'path'")
        val path = try {
            java.nio.file.Path.of(pathStr).toAbsolutePath().normalize()
        } catch (e: Exception) {
            return error("invalid path '$pathStr': ${e.message}")
        }
        if (!java.nio.file.Files.exists(path)) return error("no database found at '$pathStr'")
        val database = resultDb.databaseAt(path)?.toAbsolutePath()?.normalize()
            ?: return error(
                "no KSL database found at '$pathStr'; pass a SQLite or H2 database file, a Derby database " +
                    "directory, or a directory holding a SQLite or H2 file",
            )
        // Opening validates the schema (KSLDatabase.init throws for a non-ksl_db file).
        val experiments = try {
            resultDb.experiments(database)
        } catch (e: IllegalStateException) {
            // an H2 file another program holds open, or a file the engine cannot open as it stands
            return error("'$pathStr' could not be opened: ${e.message}")
        } catch (e: Exception) {
            return error("'$pathStr' is not a readable KSL database: ${e.message}")
        } ?: return error("no KSL database found at '$pathStr'")
        val resultId = "external-" + ksl.service.store.ResultStore.sha256(database.toString()).take(16)
        externalDbs[resultId] = database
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
    fun dbStatus(arguments: JsonObject?): CallToolResult {
        val resultId = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val status = resultDb.status(dbLocationFor(resultId))
        val structured = buildJsonObject {
            put("present", status.present)
            put("experimentCount", status.experimentCount)
            put("message", status.message)
        }
        return result(status.message, structured)
    }

    /** `db_experiments` — the experiments recorded in a result's database. */
    fun dbExperiments(arguments: JsonObject?): CallToolResult {
        val resultId = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val experiments = resultDb.experiments(dbLocationFor(resultId))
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
    fun dbSummary(arguments: JsonObject?): CallToolResult {
        val resultId = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val experiment = arguments.string("experimentName") ?: return error("missing required argument 'experimentName'")
        val dbOutcome = resultDb.summary(dbLocationFor(resultId), experiment)
        // With no database, project the retained batch item's across-replication statistics.
        val outcome = if (dbOutcome is ksl.service.capability.dbanalysis.DbQueryResult.NoDatabase) {
            inMemorySummary(resultId, experiment) ?: dbOutcome
        } else {
            dbOutcome
        }
        return dbJsonResult(outcome, "summary", resultId)
    }

    /** `db_compare` — multiple-comparison (MCB) analysis of a response, as JSON. */
    fun dbCompare(arguments: JsonObject?): CallToolResult {
        val resultId = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val response = arguments.string("responseName") ?: return error("missing required argument 'responseName'")
        val experiments = arguments?.get("experiments")?.let { el ->
            (el as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
        }
        val delta = arguments?.get("delta")?.jsonPrimitive?.doubleOrNull ?: 0.0
        val level = arguments?.get("level")?.jsonPrimitive?.doubleOrNull ?: 0.95
        return dbJsonResult(
            resultDb.compare(
                dbLocationFor(resultId), response, experiments, delta, level,
                // With no database (a headless batch), analyze the retained per-replication
                // observations instead — same analyzer, same JSON, transparent to the caller.
                fallbackSource = { inMemoryComparisonSource(resultId) },
            ),
            "comparison",
            resultId,
        )
    }

    /** The retained result for [resultId] decoded as a batch, or null when it is not a retained batch. */
    private fun retainedBatch(resultId: String, withObservations: Boolean = false): RunResultDto.BatchCompleted? {
        // The per-replication values are kept beside the result and read only when a comparison needs them.
        val payload = (if (withObservations) resultStore.payloadWithObservations(resultId) else resultStore.get(resultId)?.payload)
            ?: return null
        val dto = runCatching { json.decodeFromJsonElement(RunResultDto.serializer(), payload) }.getOrNull()
        return dto as? RunResultDto.BatchCompleted
    }

    /** A comparison source rehydrated from a retained batch's per-replication observations (C1),
     *  or null when there is no retained batch — so the database path's NoDatabase result stands. */
    private fun inMemoryComparisonSource(resultId: String): ksl.app.comparison.ComparisonDataSourceIfc? =
        retainedBatch(resultId, withObservations = true)?.let { ksl.service.capability.dbanalysis.RunResultComparisonSource.fromBatch(it) }

    /** The retained batch item's across-replication statistics as a summary JSON — the headless
     *  counterpart to the database summary — or null when there is no matching retained item. */
    private fun inMemorySummary(resultId: String, experimentName: String): ksl.service.capability.dbanalysis.DbQueryResult? {
        val item = retainedBatch(resultId)?.items?.firstOrNull { it.itemName == experimentName } ?: return null
        val payload = json.encodeToJsonElement(
            kotlinx.serialization.builtins.ListSerializer(ksl.service.capability.run.dto.ResponseStatDto.serializer()),
            item.responses,
        )
        return ksl.service.capability.dbanalysis.DbQueryResult.Json(payload.toString())
    }

    /** `db_views` — the statistical DataFrame views available for a result's database. */
    fun dbViews(arguments: JsonObject?): CallToolResult {
        val resultId = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val names = resultDb.viewNames(dbLocationFor(resultId))
            ?: return dbUnavailable(resultId)
        val structured = buildJsonObject { putJsonArray("views") { names.forEach { add(it) } } }
        return result("${names.size} view(s): ${names.joinToString(", ")}", structured)
    }

    /** `db_view` — one named statistical view as a JSON envelope ({view,total,returned,truncated,rows}). */
    fun dbView(arguments: JsonObject?): CallToolResult {
        val resultId = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val view = arguments.string("view") ?: return error("missing required argument 'view'")
        val experiment = arguments.string("experiment")
        val limit = arguments.string("limit")?.toIntOrNull() ?: ksl.service.capability.dbanalysis.DEFAULT_VIEW_ROW_LIMIT
        return dbJsonResult(resultDb.viewJson(dbLocationFor(resultId), view, experiment, limit), "view", resultId)
    }

    /** `db_compare_report` — render a comparison (MCB) report (with plots) as an artifact. */
    fun dbCompareReport(arguments: JsonObject?): CallToolResult {
        val resultId = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val response = arguments.string("responseName") ?: return error("missing required argument 'responseName'")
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
        val direction = when (arguments.string("direction")?.uppercase()) {
            null, "BOTH" -> ksl.utilities.io.report.extensions.MCBDirection.BOTH
            "MAX", "LARGER", "LARGER_IS_BETTER" -> ksl.utilities.io.report.extensions.MCBDirection.MAX
            "MIN", "SMALLER", "SMALLER_IS_BETTER" -> ksl.utilities.io.report.extensions.MCBDirection.MIN
            else -> return error(
                "unknown 'direction' '" + arguments.string("direction") +
                    "'; valid values are MAX (larger is better), MIN (smaller is better), or BOTH",
            )
        }
        val outcome = resultDb.renderComparisonReport(
            dbLocationFor(resultId), artifactStore.dirFor(resultId),
            response, experiments, delta, level, formats, direction,
        )
        return dbReportResult(outcome, resultId)
    }

    /** `db_export` — export the result's database tables (CSV per table, or one Excel workbook). */
    fun dbExport(arguments: JsonObject?): CallToolResult {
        val resultId = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val formatName = arguments.string("format") ?: "CSV"
        val format = ksl.service.capability.dbanalysis.DbExportFormat.entries
            .firstOrNull { it.name.equals(formatName, ignoreCase = true) }
            ?: return error("format must be CSV or EXCEL")
        val outcome = resultDb.exportDatabase(dbLocationFor(resultId), artifactStore.dirFor(resultId), format)
        return dbReportResult(outcome, resultId)
    }

    /** `db_summary_report` — render a single-experiment summary report (stats + histograms/frequencies) as an artifact. */
    fun dbSummaryReport(arguments: JsonObject?): CallToolResult {
        val resultId = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val experiment = arguments.string("experimentName") ?: return error("missing required argument 'experimentName'")
        val level = arguments?.get("level")?.jsonPrimitive?.doubleOrNull ?: 0.95
        val showPlots = arguments.string("showPlots")?.toBooleanStrictOrNull() ?: true
        val (formats, formatError) = reportFormats(arguments)
        if (formatError != null) return formatError
        formats!!
        val outcome = resultDb.renderExperimentSummaryReport(
            dbLocationFor(resultId), artifactStore.dirFor(resultId),
            experiment, level, showPlots, formats,
        )
        return dbReportResult(outcome, resultId)
    }

    /** `experiment_regression` — fit a factor-effects regression to a designed experiment
     *  that was run with the database enabled, and render it as an HTML artifact. */
    fun experimentRegression(arguments: JsonObject?): CallToolResult {
        val resultId = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val responseName = arguments.string("responseName") ?: return error("missing required argument 'responseName'")
        val effects = (arguments?.get("effects") as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?: return error("missing required argument 'effects' (an array of control-key names to regress on)")
        if (effects.isEmpty()) return error("'effects' must list at least one control key to regress on")
        // Interactions are '*'-joined products of effect names, e.g. "A*B"; split into term lists.
        val interactions = (arguments?.get("interactions") as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?.map { it.split("*").map(String::trim).filter(String::isNotEmpty) }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
        val coded = arguments.string("coded")?.toBooleanStrictOrNull() ?: true
        val level = arguments?.get("level")?.jsonPrimitive?.doubleOrNull ?: 0.95
        val outcome = resultDb.renderExperimentRegressionReport(
            dbLocationFor(resultId), artifactStore.dirFor(resultId),
            responseName, effects, interactions, coded, intercept = true, level,
        )
        return dbReportResult(outcome, resultId)
    }

    /** Maps a file-producing [ksl.service.capability.dbanalysis.DbReportResult] to a
     *  tool result: on success the result's artifact list, else a guidance result. */
    private fun dbReportResult(outcome: ksl.service.capability.dbanalysis.DbReportResult, resultId: String): CallToolResult =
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
    private fun dbJsonResult(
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
    fun getResponse(arguments: JsonObject?): CallToolResult {
        val id = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val name = arguments.string("name") ?: return error("missing required argument 'name'")
        val stored = resultStore.get(id) ?: return error("no retained result '$id'")
        val match = responsesFrom(stored.payload.jsonObject)
            .firstOrNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull == name }
            ?: return error("no response '$name' in result '$id'")
        val o = match.jsonObject
        val summary = "$name — average ${o.str("average")}, std err ${o.str("stdErr")}, " +
            "95% CI half-width ${o.str("halfWidth")} (n=${o.str("count")})"
        return result(summary, o)
    }

    /** `get_design_point` — one scenario/design-point result from a batch. */
    fun getDesignPoint(arguments: JsonObject?): CallToolResult {
        val id = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val index = arguments.int("index") ?: return error("missing required argument 'index'")
        val stored = resultStore.get(id) ?: return error("no retained result '$id'")
        val items = stored.payload.jsonObject["items"]?.jsonArray
            ?: return error("result '$id' is not a batch")
        if (index !in items.indices) return error("design-point index $index out of range (0..${items.size - 1})")
        val o = items[index].jsonObject
        val responses = o["responses"]?.jsonArray
        val summary = buildString {
            append("Design point $index of result '$id'")
            responses?.let { append(" — ${it.size} response(s)") }
            append(".")
        }
        return result(summary, o)
    }

    /** The response array of a completed run, or the first item of a batch. */
    private fun responsesFrom(payload: JsonObject): List<JsonElement> =
        when (payload["type"]?.jsonPrimitive?.contentOrNull) {
            "completed" -> payload["responses"]?.jsonArray?.toList() ?: emptyList()
            "batch" -> payload["items"]?.jsonArray?.firstOrNull()?.jsonObject?.get("responses")?.jsonArray?.toList() ?: emptyList()
            else -> emptyList()
        }

    private fun validationError(validation: ksl.app.validation.ValidationResult): CallToolResult =
        error("invalid configuration: " + validation.errors.joinToString("; ") { "${it.path}: ${it.message}" })

    /**
     * `run_optimization` — runs a simulation-optimization (stochastic hill
     * climbing) over a bundled model and returns the best solution and iteration
     * history. `inputs` are decision variables `{name, lowerBound, upperBound,
     * granularity}`; discover valid control keys and response names first via
     * `describe_model`.
     */
    suspend fun runOptimization(arguments: JsonObject?): CallToolResult {
        val bundleId = arguments.string("bundleId") ?: return error("missing required argument 'bundleId'")
        val modelId = arguments.string("modelId") ?: return error("missing required argument 'modelId'")
        if (registry.listModels(bundleId).none { it == modelId }) {
            return error("no model '$modelId' in bundle '$bundleId'")
        }
        val objective = arguments.string("objectiveResponse")
            ?: return error("missing required argument 'objectiveResponse'")
        val inputsArray = arguments?.get("inputs") as? JsonArray
            ?: return error("missing required argument 'inputs' (an array of decision variables)")
        val inputs = try {
            inputsArray.map { json.decodeFromJsonElement(OptimizationInputSpec.serializer(), it) }
        } catch (e: Exception) {
            return error("invalid 'inputs': ${e.message}")
        }
        if (inputs.isEmpty()) return error("'inputs' must list at least one decision variable")

        val config = runService.optimizationRunConfig(
            modelId = modelId,
            objectiveResponse = objective,
            inputs = inputs,
            maxIterations = arguments.int("maxIterations") ?: 20,
            replicationsPerEvaluation = arguments.int("replicationsPerEvaluation") ?: 10,
            maximize = arguments?.get("maximize")?.jsonPrimitive?.booleanOrNull ?: false,
        )
        return runCached(
            key = ResultKeys.forOptimizationConfig(config, CacheVersion.forOptimization(registry, config)),
            kind = ResultKind.OPTIMIZATION,
            request = json.parseToJsonElement(OptimizationRunConfigurationJson.encode(config)),
            useCache = useCache(arguments),
            failMessage = "optimization failed",
        ) {
            runJobs.result(runJobs.register { runService.submitOptimizationConfig(config) }.jobId)
                ?: kotlin.error("optimization vanished")
        }
    }

    /**
     * `run_experiment` — runs a two-level factorial designed experiment over a
     * bundled model and returns the per-design-point results (a batch result).
     * `factors` each bind a model control key to low/high levels; a factorial
     * needs at least two factors. Discover control keys via `describe_model`.
     */
    suspend fun runExperiment(arguments: JsonObject?): CallToolResult {
        val bundleId = arguments.string("bundleId") ?: return error("missing required argument 'bundleId'")
        val modelId = arguments.string("modelId") ?: return error("missing required argument 'modelId'")
        if (registry.listModels(bundleId).none { it == modelId }) {
            return error("no model '$modelId' in bundle '$bundleId'")
        }
        val factorsArray = arguments?.get("factors") as? JsonArray
            ?: return error("missing required argument 'factors' (an array of factor bindings)")
        val factors = try {
            factorsArray.map { json.decodeFromJsonElement(ExperimentFactorSpec.serializer(), it) }
        } catch (e: Exception) {
            return error("invalid 'factors': ${e.message}")
        }
        if (factors.size < 2) return error("a factorial experiment needs at least two factors")
        val numReps = arguments.int("numRepsPerDesignPoint")
        // Opt-in: retain each design point's results in a KSL database so the
        // experiment_regression and db_* tools can analyze them afterward. Folded
        // into the cache key, so enabling it forces a fresh run that writes the DB
        // rather than returning a prior no-database result.
        val enableKSLDatabase = arguments?.get("enableKSLDatabase")?.jsonPrimitive?.booleanOrNull ?: false

        // No serializable document backs a designed experiment, so key on a
        // canonical request: the model, the rep count, and the factors in a
        // stable (name-sorted) order — everything that determines the result.
        val request = buildJsonObject {
            put("modelId", modelId)
            numReps?.let { put("numRepsPerDesignPoint", it) }
            if (enableKSLDatabase) put("enableKSLDatabase", true)
            putJsonArray("factors") {
                factors.sortedBy { it.name }.forEach { add(json.encodeToJsonElement(ExperimentFactorSpec.serializer(), it)) }
            }
        }
        val key = ResultStore.sha256("${registry.versionSaltFor(listOf(modelId))}|experiment:$request")
        return runCached(
            key = key,
            kind = ResultKind.BATCH,
            request = request,
            useCache = useCache(arguments),
            failMessage = "experiment failed",
        ) {
            // Resolved once the run is begun, so a run after a change of workspace writes into the new one.
            val captureDir = if (enableKSLDatabase) artifactStore.outputDirFor(key) else null
            runJobs.result(runJobs.register { runService.submitExperiment(modelId, factors, numReps, captureDir) }.jobId)
                ?: kotlin.error("experiment vanished")
        }
    }

    /**
     * `experiment_template` — a ready-to-edit `ExperimentConfiguration` document
     * scaffold for a model: a two-level factorial over its first two numeric
     * controls. Edit the factors/levels and submit to `experiment_config`.
     */
    fun experimentTemplate(arguments: JsonObject?): CallToolResult {
        val bundleId = arguments.string("bundleId") ?: return error("missing required argument 'bundleId'")
        val modelId = arguments.string("modelId") ?: return error("missing required argument 'modelId'")
        val descriptor = registry.describeModel(bundleId, modelId)
            ?: return error("no model '$modelId' in bundle '$bundleId'")
        return try {
            documentResult("ExperimentConfiguration", ExperimentDocuments.encode(ExperimentDocuments.template(descriptor, modelId)))
        } catch (e: IllegalArgumentException) {
            error(e.message ?: "cannot scaffold an experiment for '$modelId'")
        }
    }

    /**
     * `optimization_template` — a ready-to-edit `OptimizationRunConfiguration` scaffold: a
     * placeholder single-decision-variable problem over the model's first numeric control,
     * minimizing its first response with stochastic hill climbing. The bounds are a **finite
     * placeholder** (`[value, value+1]`) because `OptimizationInputSpec` forbids the ±infinity
     * a control's default bounds carry — edit them to the real search range. Submit to
     * `run_optimization_config`.
     */
    fun optimizationTemplate(arguments: JsonObject?): CallToolResult {
        val bundleId = arguments.string("bundleId") ?: return error("missing required argument 'bundleId'")
        val modelId = arguments.string("modelId") ?: return error("missing required argument 'modelId'")
        val descriptor = registry.describeModel(bundleId, modelId)
            ?: return error("no model '$modelId' in bundle '$bundleId'")
        val control = descriptor.controls.numericControls.firstOrNull()
            ?: return error("model '$modelId' has no numeric controls to optimize over; optimization needs a decision variable")
        val objective = descriptor.responseNames.firstOrNull()
            ?: return error("model '$modelId' has no responses to use as the optimization objective")
        val base = control.value.takeIf { it.isFinite() } ?: 0.0
        return try {
            val input = OptimizationInputSpec(name = control.keyName, lowerBound = base, upperBound = base + 1.0, granularity = 1.0)
            val config = runService.optimizationRunConfig(
                modelId = modelId,
                objectiveResponse = objective,
                inputs = listOf(input),
                maxIterations = 50,
                replicationsPerEvaluation = 20,
            )
            documentResult("OptimizationRunConfiguration", OptimizationRunConfigurationJson.encode(config))
        } catch (e: Exception) {
            error(e.message ?: "cannot scaffold an optimization for '$modelId'")
        }
    }

    /**
     * `validate_experiment_config` — validates an ExperimentConfiguration document
     * (structure + that each factor binds to a real model input) without running.
     */
    fun validateExperiment(arguments: JsonObject?): CallToolResult {
        val (text, argErr) = configDocText(arguments, "ExperimentConfiguration")
        if (argErr != null) return argErr
        val config = try {
            ConfigDocuments.decodeExperiment(text!!)
        } catch (e: Exception) {
            return error("invalid ExperimentConfiguration document: ${e.message}")
        }
        val descriptor = experimentDescriptor(config) ?: return error("the document references an unknown model")
        return validationResult(ExperimentDocuments.validate(config, descriptor))
    }

    /**
     * `experiment_config` — the document-centric experiment path: runs a complete
     * `ExperimentConfiguration` document (factors + design) as authored, validated
     * first. Returns a compact batch card; per-design-point results via
     * `get_design_point` over the retained result.
     */
    suspend fun experimentConfig(arguments: JsonObject?): CallToolResult {
        val (text, argErr) = configDocText(arguments, "ExperimentConfiguration")
        if (argErr != null) return argErr
        val config = try {
            ConfigDocuments.decodeExperiment(text!!)
        } catch (e: Exception) {
            return error("invalid ExperimentConfiguration document: ${e.message}")
        }
        val descriptor = experimentDescriptor(config) ?: return error("the document references an unknown model")
        val validation = ExperimentDocuments.validate(config, descriptor)
        if (!validation.isValid) return validationError(validation)
        val key = ExperimentDocuments.key(config, CacheVersion.forExperiment(registry, config))
        // A document that opts into a database (outputConfig.enableKSLDatabase)
        // has its per-design-point results retained under the result id so the
        // experiment_regression and db_* tools can analyze them afterward. The
        // key already reflects the flag (it hashes the whole document).
        return runCached(
            key = key,
            kind = ResultKind.BATCH,
            request = json.parseToJsonElement(ExperimentDocuments.encode(config)),
            useCache = useCache(arguments),
            failMessage = "experiment failed",
        ) {
            val captureDir = if (config.outputConfig.enableKSLDatabase) artifactStore.outputDirFor(key) else null
            runJobs.result(runJobs.register { runService.submitExperimentConfig(config, captureDir) }.jobId)
                ?: kotlin.error("experiment vanished")
        }
    }

    /** Resolves the model descriptor a document references by its provider id. */
    private fun experimentDescriptor(config: ksl.app.config.experiment.ExperimentConfiguration) =
        (config.modelReference as? ModelReference.ByProviderId)?.providerId?.let { registry.descriptorForModelId(it) }

    /**
     * `fit_dataset` — capability B's quick path: fits candidate distributions to
     * an inline numeric dataset. Builds the `FitConfiguration` from the flat
     * arguments and runs it through the *same* cached fit path as `fit_config`,
     * returning a compact card with a `resultId` (the full ranked fits are
     * retrievable via `get_result`). Estimators/scoring default to the catalog.
     */
    suspend fun fitDataset(arguments: JsonObject?): CallToolResult {
        val dataArray = arguments?.get("data") as? JsonArray
            ?: return error("missing required argument 'data' (an array of numbers)")
        val data = dataArray.map { it.jsonPrimitive.doubleOrNull ?: return error("'data' must contain only numbers") }
            .toDoubleArray()
        if (data.size < 2) return error("'data' must contain at least two values")

        val name = arguments.string("name") ?: "dataset"
        val kind = when (arguments.string("kind")?.uppercase()) {
            null, "CONTINUOUS" -> DistributionKind.CONTINUOUS
            "DISCRETE" -> DistributionKind.DISCRETE
            else -> return error("'kind' must be CONTINUOUS or DISCRETE")
        }
        val config = FitConfiguration(
            dataSource = DataSourceReference.Inline(mapOf(name to data)),
            kind = kind,
            estimatorIds = FittingCatalog.defaultEstimatorIds(kind),
            scoringModelIds = if (kind == DistributionKind.CONTINUOUS) FittingCatalog.defaultScoringModelIds() else emptySet(),
        )
        return cachedFit(config, useCache(arguments), rawData = data)
    }

    /**
     * `fit_config` — the document-centric fit path: runs a complete, author-shaped
     * `FitConfiguration` document (any data source — inline, file, generated, or
     * database) as authored. Validated before running; the result is cached and
     * a compact card is returned (full result via `get_result`).
     */
    suspend fun fitConfig(arguments: JsonObject?): CallToolResult {
        val (text, argErr) = configDocText(arguments, "FitConfiguration")
        if (argErr != null) return argErr
        val config = try {
            ConfigDocuments.decodeFit(text!!)
        } catch (e: Exception) {
            return error("invalid FitConfiguration document: ${e.message}")
        }
        val validation = FitDocuments.validate(config)
        if (!validation.isValid) return validationError(validation)
        return cachedFit(config, useCache(arguments))
    }

    /** `validate_fit_config` — validates a FitConfiguration document without running it. */
    fun validateFit(arguments: JsonObject?): CallToolResult {
        val (text, argErr) = configDocText(arguments, "FitConfiguration")
        if (argErr != null) return argErr
        val config = try {
            ConfigDocuments.decodeFit(text!!)
        } catch (e: Exception) {
            return error("invalid FitConfiguration document: ${e.message}")
        }
        return validationResult(FitDocuments.validate(config))
    }

    /**
     * `fit_template` — a ready-to-edit `FitConfiguration` scaffold for a kind
     * (CONTINUOUS or DISCRETE): an inline data source to fill with observations
     * plus the catalog-default estimators/scoring. Edit and submit to `fit_config`.
     */
    fun fitTemplate(arguments: JsonObject?): CallToolResult {
        val kind = when (arguments.string("kind")?.uppercase()) {
            null, "CONTINUOUS" -> DistributionKind.CONTINUOUS
            "DISCRETE" -> DistributionKind.DISCRETE
            else -> return error("'kind' must be CONTINUOUS or DISCRETE")
        }
        return documentResult("FitConfiguration", FitDocuments.encode(FitDocuments.template(kind)))
    }

    /** The one cached fit-and-card path `fit_dataset` and `fit_config` share. */
    private suspend fun cachedFit(config: FitConfiguration, useCache: Boolean, rawData: DoubleArray? = null): CallToolResult {
        val cached = try {
            resultStore.cachedRun(
                key = FitDocuments.key(config),
                kind = ResultKind.FIT,
                request = json.parseToJsonElement(FitDocuments.encode(config)),
                useCache = useCache,
            ) {
                val result = FitService().use { service -> service.submit(FitSpec.Single(config)).result.await() }
                when (result) {
                    is FitResult.Completed -> json.encodeToJsonElement(FitResultData.serializer(), result.report)
                    is FitResult.Failed -> kotlin.error("fit failed: ${result.error.message}")
                    is FitResult.Cancelled -> kotlin.error("fit cancelled: ${result.reason}")
                    is FitResult.BatchCompleted -> kotlin.error("unexpected batch result for a single-dataset fit")
                }
            }
        } catch (e: Exception) {
            return error("fit failed: ${e.message}")
        }
        // Retain the raw observations (session-scoped) so get_fit_report can render the
        // diagnostic plots, which need the data the fit result itself does not keep.
        if (rawData != null) recentFitData[cached.stored.resultId] = rawData
        return fitResult(cached)
    }

    private fun fitResult(cached: CachedResult): CallToolResult =
        result(fitSummary(cached), fitStructured(cached))

    /** Full fit payload + metadata as one object (conforms to the fit outputSchema). */
    private fun fitStructured(cached: CachedResult): JsonObject =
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

    private fun JsonObject.withoutNulls(): JsonObject = JsonObject(filterValues {
        it !is JsonNull && !(it is JsonPrimitive && !it.isString && it.doubleOrNull?.isFinite() == false)
    })

    /** A complete summary of a distribution fit: the recommendation plus the full ranked candidates. */
    /** A complete fit summary: the recommendation + the MODA-ranked candidates (scaled MODA score + GOF). */
    private fun fitSummary(cached: CachedResult): String {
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

    /**
     * `get_fit_scoring` — the full MODA scoring for a retained continuous fit: the
     * metrics (with weights), each candidate's scaled score per metric, and the
     * per-metric ranks (the scaled-scores matrix behind the ranking).
     */
    fun getFitScoring(arguments: JsonObject?): CallToolResult {
        val id = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val stored = resultStore.get(id) ?: return error("no retained result '$id'")
        val scoring = stored.payload.jsonObject["scoring"] as? JsonObject
            ?: return error("result '$id' has no MODA scoring (continuous fits only)")
        return result(fitScoringSummary(scoring), scoring)
    }

    /**
     * `get_fit_report` — render the full HTML report for a retained fit (data
     * summary, shift analysis, ranked fits, MODA scoring, goodness-of-fit, and the
     * diagnostic plots **when a graphical display is available**) to
     * `~/.ksl/reports/<resultId>.html`, returning its path. Plot rendering needs a
     * display; in a headless environment it degrades to the tables-only report.
     */
    fun getFitReport(arguments: JsonObject?): CallToolResult {
        val id = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val stored = resultStore.get(id) ?: return error("no retained result '$id'")
        if (stored.kind != ResultKind.FIT) return error("result '$id' is not a distribution fit")
        val fitData = try {
            json.decodeFromJsonElement(FitResultData.serializer(), stored.payload)
        } catch (e: Exception) {
            return error("could not read the fit result '$id': ${e.message}")
        }
        val data = (arguments?.get("data") as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.doubleOrNull }?.toDoubleArray()
            ?: recentFitData[id]
        // Render with plots when a display is available; fall back to the full
        // tables/stats report (no plots) on any rendering failure (e.g. headless,
        // where lets-plot throws). Catch Throwable: the failure can be an
        // ExceptionInInitializerError from the plot library's static init.
        val (html, withPlots) = try {
            fitData.toDocument(rawData = data).toHtml() to (data != null)
        } catch (t: Throwable) {
            val fallback = runCatching { fitData.toDocument(rawData = null).toHtml() }
                .getOrElse { return error("failed to render the fit report: ${it.message}") }
            fallback to false
        }
        return try {
            // Write under the shared KSL workspace (not ~/.ksl, which is settings-only),
            // beside the other apps' artifacts: <workspace>/KSLServer/reports/.
            val file = workspaceAppDir("reports").resolve("$id.html").toAbsolutePath()
            java.nio.file.Files.writeString(file, html)
            val note = if (withPlots) {
                "with diagnostic plots"
            } else {
                "without plots (no graphical display available — the full statistics report was written)"
            }
            result(
                "Fit report $note:\n$file\nOpen it in a web browser.",
                buildJsonObject {
                    put("resultId", id)
                    put("reportPath", file.toString())
                    put("includedPlots", withPlots)
                },
            )
        } catch (e: Exception) {
            error("failed to write the fit report: ${e.message}")
        }
    }

    /**
     * Renders the MODA **scaled-scores** matrix (alternatives × metric, value-function
     * outputs in [0,1], higher is better) plus the metric weights. The scaled values come
     * from `scoring.values` (value-function outputs); `scoring.scores` holds the raw metric
     * values (both are in structuredContent).
     */
    private fun fitScoringSummary(scoring: JsonObject): String {
        val metrics = scoring["metrics"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        val values = scoring["values"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        return buildString {
            appendLine("MODA scoring (${scoring.str("rankingMethod")})")
            if (metrics.isNotEmpty()) {
                appendLine("Metrics — name (weight, direction):")
                metrics.forEach { m -> appendLine("  - ${m.str("metricName")} (${m.str("weight")}, ${m.str("direction")})") }
            }
            // Pivot the value-function outputs (scaled scores) into an alternative × metric matrix.
            val cols = LinkedHashSet<String>()
            val byAlt = LinkedHashMap<String, MutableMap<String, String>>()
            values.forEach { v ->
                val name = v.str("metricName"); cols += name
                byAlt.getOrPut(v.str("alternative")) { linkedMapOf() }[name] = v.str("metricValue")
            }
            if (byAlt.isNotEmpty()) {
                appendLine()
                appendLine("Scaled scores (value-function outputs in [0,1], higher is better):")
                appendLine("| Alternative | ${cols.joinToString(" | ")} |")
                appendLine("|---${"|---".repeat(cols.size)}|")
                byAlt.forEach { (alt, m) -> appendLine("| $alt | ${cols.joinToString(" | ") { m[it] ?: "" }} |") }
            }
        }.trimEnd()
    }

    /**
     * `list_distributions` — the scalar-parameter distribution families the server can
     * generate random variates from (via `generate_variates`). Array-parameter families
     * (empirical, piecewise, etc.) are excluded; they require a dataset rather than
     * scalar values and are deferred to a future tool.
     */
    fun listDistributions(): CallToolResult {
        val families = FittingCatalog.families
            .filter { !it.rvType.rvParameters.hasDoubleArrayParameter() }
        val structured = buildJsonObject {
            putJsonArray("distributions") {
                families.forEach { f -> add(familyDescriptorJson(f)) }
            }
        }
        val continuous = families.filter { it.kind == ksl.app.dist.config.DistributionKind.CONTINUOUS }
        val discrete = families.filter { it.kind == ksl.app.dist.config.DistributionKind.DISCRETE }
        val summary = buildString {
            appendLine("${families.size} scalar-parameter distribution families available:")
            appendLine("  Continuous (${continuous.size}): ${continuous.joinToString(", ") { it.displayName }}")
            append("  Discrete (${discrete.size}): ${discrete.joinToString(", ") { it.displayName }}")
        }
        return result(summary, structured)
    }

    private fun familyDescriptorJson(f: DistributionFamilyDescriptor): JsonObject {
        val rvParams = f.rvType.rvParameters
        return buildJsonObject {
            put("familyId", f.id)
            put("displayName", f.displayName)
            put("kind", f.kind.name)
            putJsonObject("parameters") {
                rvParams.doubleParameterNames.forEach { name ->
                    putJsonObject(name) {
                        put("type", "double")
                        put("default", rvParams.doubleParameter(name))
                    }
                }
                rvParams.integerParameterNames.forEach { name ->
                    putJsonObject(name) {
                        put("type", "integer")
                        put("default", rvParams.integerParameter(name))
                    }
                }
            }
        }
    }

    /**
     * `generate_variates` — samples `n` random values from a named scalar-parameter
     * distribution family. Parameters default to the catalog's built-in defaults when
     * not supplied; only the values you want to override need to be passed. Returns the
     * sample inline as a JSON array of numbers (`structuredContent.values`). Use
     * `list_distributions` to discover available `familyId`s and their parameter names.
     */
    fun generateVariates(arguments: JsonObject?): CallToolResult {
        val familyId = arguments.string("familyId")
            ?: return error("missing required argument 'familyId'")
        val n = arguments.int("n")
            ?: return error("missing required argument 'n'")
        if (n < 1) return error("'n' must be at least 1")
        if (n > MAX_VARIATES) return error("'n' must be <= $MAX_VARIATES; requested $n")

        val family = FittingCatalog.familyOrNull(familyId)
            ?: return error("unknown familyId '$familyId' — call list_distributions for available families")

        val rvParams = family.rvType.rvParameters
        if (rvParams.hasDoubleArrayParameter()) {
            return error("'$familyId' requires array parameters and is not supported by generate_variates")
        }

        val suppliedParams = arguments?.get("parameters") as? JsonObject
        if (suppliedParams != null) {
            for ((key, value) in suppliedParams) {
                val dbl = (value as? JsonPrimitive)?.doubleOrNull
                    ?: return error("parameter '$key' must be a number, got: $value")
                if (!rvParams.containsParameter(key)) {
                    val valid = (rvParams.doubleParameterNames + rvParams.integerParameterNames).joinToString(", ")
                    return error("unknown parameter '$key' for '$familyId' — valid parameters: $valid")
                }
                rvParams.changeParameter(key, dbl)
            }
        }

        val values = try {
            rvParams.createRVariable().sample(n)
        } catch (e: Exception) {
            return error("failed to generate variates for '$familyId': ${e.message}")
        }

        // Write the full sample to a CSV when the caller opts in (output=true) or the
        // sample is large (auto, > INLINE_THRESHOLD) — so a big request never returns a
        // giant inline array. The file holds every value; the inline `values` carry at
        // most INLINE_THRESHOLD as a leading preview.
        val name = arguments.string("name") ?: familyId
        val wantsFile = (arguments?.get("output")?.jsonPrimitive?.booleanOrNull ?: false) || n > INLINE_THRESHOLD
        val filePath: java.nio.file.Path? = if (wantsFile) {
            try {
                writeVariatesCsv(name, values)
            } catch (e: Exception) {
                return error("failed to write the variate sample file: ${e.message}")
            }
        } else {
            null
        }

        val inlineCount = minOf(n, INLINE_THRESHOLD)
        val truncated = inlineCount < n
        val structured = buildJsonObject {
            put("familyId", familyId)
            put("n", n)
            put("truncated", truncated)
            filePath?.let { put("filePath", it.toString()) }
            putJsonArray("values") { for (i in 0 until inlineCount) add(values[i]) }
        }
        val paramsUsed = rvParams.asDoubleMap().entries.joinToString(", ") { "${it.key}=${it.value}" }
        val previewCount = minOf(8, n)
        val preview = (0 until previewCount).joinToString(", ") { values[it].toString() }
        val summary = buildString {
            appendLine("Generated $n variate(s) from ${family.displayName} ($familyId)")
            appendLine("  Parameters: $paramsUsed")
            filePath?.let { appendLine("  Full sample written to: $it") }
            append("  First $previewCount: $preview" + if (n > previewCount) " … (${n - previewCount} more)" else "")
            if (truncated) append("\n  (structuredContent.values holds the first $inlineCount; the complete sample is in the file)")
        }
        return result(summary, structured)
    }

    /**
     * Writes [values] as a single-column CSV (a `<name>` header then one value per line) to
     * `<workspace>/KSLServer/data/<sanitizedName>.csv`, overwriting a same-named file.
     * The name is sanitized to a filesystem-safe form; the file lands beside the other KSL
     * apps' artifacts under the shared workspace.
     */
    private fun writeVariatesCsv(name: String, values: DoubleArray): java.nio.file.Path {
        val safe = ksl.app.config.sanitizeAnalysisName(name)
        val file = workspaceAppDir("data").resolve("$safe.csv").toAbsolutePath()
        val text = buildString {
            appendLine(safe)
            values.forEach { appendLine(it.toString()) }
        }
        java.nio.file.Files.writeString(file, text)
        return file
    }

    /**
     * `summarize_data` — computes the engine's full statistical summary (count, mean,
     * std dev, min/max, variance, confidence interval, skewness, kurtosis, sign counts)
     * and an equal-bin histogram over an arbitrary numeric array. Returns the SAME
     * `DataSummaryDTO` / `HistogramDTO` shapes a distribution fit produces, so a client
     * gets the engine's exact statistics without running a fit. The histogram is included
     * by default (set `histogram=false` to skip) and omitted when it cannot be binned.
     */
    fun summarizeData(arguments: JsonObject?): CallToolResult {
        val dataArray = arguments?.get("data") as? JsonArray
            ?: return error("missing required argument 'data' (an array of numbers)")
        val data = dataArray.map { it.jsonPrimitive.doubleOrNull ?: return error("'data' must contain only numbers") }
            .toDoubleArray()
        if (data.isEmpty()) return error("'data' must contain at least one value")
        val name = arguments.string("name") ?: "data"
        val level = arguments.double("confidenceLevel") ?: 0.95
        if (level <= 0.0 || level >= 1.0) return error("'confidenceLevel' must be between 0 and 1 (exclusive)")
        val includeHistogram = arguments?.get("histogram")?.jsonPrimitive?.booleanOrNull ?: true

        val stats = ksl.utilities.statistic.Statistic(data)
        val summaryJson = json.encodeToJsonElement(
            ksl.app.dist.result.DataSummaryDTO.serializer(),
            dataSummaryDtoOf(stats, level),
        ).jsonObject

        // A histogram needs spread (at least two distinct values for break points). Build it
        // best-effort and omit it on any failure rather than failing the whole summary.
        val histogramJson = if (includeHistogram && data.size >= 2) {
            runCatching {
                json.encodeToJsonElement(
                    ksl.app.dist.result.HistogramDTO.serializer(),
                    histogramDtoOf(data),
                ).jsonObject
            }.getOrNull()
        } else {
            null
        }
        return dataSummaryResult(name, summaryJson, histogramJson)
    }

    /** Parses the required `data` argument (a non-empty array of numbers) into a DoubleArray, or null. */
    private fun dataArg(arguments: JsonObject?): DoubleArray? {
        val arr = arguments?.get("data") as? JsonArray ?: return null
        val values = arr.map { (it as? JsonPrimitive)?.doubleOrNull ?: return null }
        return values.toDoubleArray().takeIf { it.isNotEmpty() }
    }

    /**
     * `acf_analysis` — the sample autocorrelation function of a data series: the correlation at
     * each lag 1..maxLag, a white-noise significance band (±1.96/√n), and a lag-1 independence
     * verdict — a quick check of whether observations are serially dependent.
     */
    fun acfAnalysis(arguments: JsonObject?): CallToolResult {
        val data = dataArg(arguments) ?: return error("missing or invalid 'data' (a non-empty array of numbers)")
        if (data.size < 3) return error("need at least 3 values to estimate autocorrelation; got ${data.size}")
        val maxLag = (arguments.int("maxLag") ?: minOf(20, data.size / 4)).coerceIn(1, data.size - 1)
        val acf = ksl.utilities.statistic.Statistic.autoCorrelations(data, maxLag)
        val band = 1.96 / kotlin.math.sqrt(data.size.toDouble())
        val lag1 = acf.firstOrNull() ?: 0.0
        val independent = kotlin.math.abs(lag1) < band
        val structured = buildJsonObject {
            put("n", data.size)
            put("maxLag", maxLag)
            put("whiteNoiseBand", band)
            put("lag1", lag1)
            put("independentAtLag1", independent)
            putJsonArray("acf") {
                acf.forEachIndexed { i, v ->
                    add(buildJsonObject { put("lag", i + 1); put("value", v); put("significant", kotlin.math.abs(v) > band) })
                }
            }
        }
        val verdict = if (independent) "no significant lag-1 dependence" else "significant lag-1 dependence"
        // Constant (zero-variance) data yields NaN autocorrelations; keep the payload wire-safe.
        return result("ACF over $maxLag lag(s); lag-1 = $lag1 (band ±$band): $verdict.", structured)
    }

    /**
     * `shift_analysis` — the left-shift a distribution fit would apply to this data, computed
     * standalone (otherwise only visible inside a full fit). A positive shift means the data is
     * offset from a lower bound; subtract it before fitting a lower-bounded distribution.
     */
    fun shiftAnalysis(arguments: JsonObject?): CallToolResult {
        val data = dataArg(arguments) ?: return error("missing or invalid 'data' (a non-empty array of numbers)")
        val shift = ksl.utilities.distributions.fitting.PDFModeler.estimateLeftShiftParameter(data)
        val structured = buildJsonObject {
            put("n", data.size)
            put("leftShift", shift)
            put("dataMin", data.minOrNull() ?: 0.0)
            put("shiftRecommended", shift > 0.0)
        }
        val summary = if (shift > 0.0) {
            "Recommended left shift: $shift (subtract it before fitting a lower-bounded distribution)."
        } else {
            "No left shift recommended (shift is 0)."
        }
        return result(summary, structured)
    }

    /**
     * `family_frequency_bootstrap` — resamples the data `numSamples` times, re-runs the full fit
     * on each resample, and tallies how often each distribution family is the recommended fit
     * (each cell's `cellLabel` is the family, `proportion` its frequency): a robustness check on
     * a fit recommendation. Heavier than the other analyses — it re-fits per resample.
     */
    fun familyFrequencyBootstrap(arguments: JsonObject?): CallToolResult {
        val data = dataArg(arguments) ?: return error("missing or invalid 'data' (a non-empty array of numbers)")
        val name = arguments.string("name") ?: "data"
        val numSamples = arguments.int("numSamples") ?: 100
        if (numSamples < 1) return error("'numSamples' must be >= 1")
        val streamNumber = arguments.int("streamNumber") ?: 0
        val bootstrapResult = try {
            ksl.app.dist.runner.FittingRunner.familyFrequencyBootstrap(
                dataset = ksl.app.dist.data.NamedDataset(name, data),
                config = ksl.app.dist.config.FamilyBootstrapConfig(numSamples = numSamples, streamNumber = streamNumber),
            )
        } catch (e: Exception) {
            return error("family-frequency bootstrap failed: ${e.message}")
        }
        val structured = json.encodeToJsonElement(
            ksl.app.dist.result.FamilyFrequencyResult.serializer(), bootstrapResult,
        ).jsonObject
        val top = bootstrapResult.frequency.cells.maxByOrNull { it.count }
        val summary = "Family-frequency bootstrap of '$name' ($numSamples resamples): " +
            (top?.let { "'${it.cellLabel}' recommended in ${it.count.toInt()}/$numSamples resamples." } ?: "no families tallied.")
        return result(summary, structured)
    }

    /**
     * `get_fit_data_summary` — projects the data summary (and, for a continuous fit, the
     * histogram) that a retained distribution fit already computed, without re-running
     * anything. Same `DataSummaryDTO` / `HistogramDTO` shapes as `summarize_data`; the
     * histogram is absent for discrete fits.
     */
    fun getFitDataSummary(arguments: JsonObject?): CallToolResult {
        val id = arguments.string("resultId") ?: return error("missing required argument 'resultId'")
        val stored = resultStore.get(id) ?: return error("no retained result '$id'")
        if (stored.kind != ResultKind.FIT) return error("result '$id' is not a distribution fit")
        val payload = stored.payload.jsonObject
        val dataSummary = payload["dataSummary"] as? JsonObject
            ?: return error("fit result '$id' has no data summary")
        val datasetName = payload["datasetName"]?.jsonPrimitive?.contentOrNull ?: id
        // Continuous-only; null/absent for a discrete fit.
        val histogram = payload["histogram"] as? JsonObject
        return dataSummaryResult(datasetName, dataSummary, histogram)
    }

    /** Builds a [DataSummaryDTO] from a [StatisticIfc] — the same mapping the fit extractor uses. */
    private fun dataSummaryDtoOf(
        stats: ksl.utilities.statistic.StatisticIfc,
        level: Double,
    ): ksl.app.dist.result.DataSummaryDTO {
        val sd = stats.statisticData(level)
        val statsDto = ksl.app.dist.result.StatisticDataDTO(
            sd.name, sd.count, sd.average, sd.standardDeviation, sd.standardError,
            sd.halfWidth, sd.confidenceLevel, sd.lowerLimit, sd.upperLimit, sd.min, sd.max,
            sd.sum, sd.variance, sd.deviationSumOfSquares, sd.kurtosis, sd.skewness,
            sd.lag1Covariance, sd.lag1Correlation, sd.vonNeumannLag1TestStatistic, sd.numberMissing,
        )
        return ksl.app.dist.result.DataSummaryDTO(
            statistics = statsDto,
            zeroCount = stats.zeroCount.toInt(),
            negativeCount = stats.negativeCount.toInt(),
            positiveCount = stats.positiveCount.toInt(),
        )
    }

    /** Builds a [HistogramDTO] from an array using the engine's recommended binning. */
    private fun histogramDtoOf(data: DoubleArray): ksl.app.dist.result.HistogramDTO {
        val h = ksl.utilities.statistic.Histogram.create(
            data,
            ksl.utilities.statistic.Histogram.recommendBreakPoints(data),
        )
        val bins = h.histogramData().map { b ->
            ksl.app.dist.result.HistogramBinDTO(
                binNum = b.binNum,
                binLabel = b.binLabel,
                lowerLimit = b.binLowerLimit,
                upperLimit = b.binUpperLimit,
                count = b.binCount,
                cumCount = b.cumCount,
                proportion = b.proportion,
                cumProportion = b.cumProportion,
            )
        }
        return ksl.app.dist.result.HistogramDTO(bins = bins, underFlowCount = h.underFlowCount, overFlowCount = h.overFlowCount)
    }

    /** The shared envelope for `summarize_data` and `get_fit_data_summary`: identical
     *  structuredContent shape and human summary, so the two read the same either way. */
    private fun dataSummaryResult(datasetName: String, dataSummary: JsonObject, histogram: JsonObject?): CallToolResult {
        val structured = buildJsonObject {
            put("datasetName", datasetName)
            put("dataSummary", dataSummary)
            if (histogram != null) put("histogram", histogram)
        }
        return result(dataSummaryText(datasetName, dataSummary, histogram), structured)
    }

    private fun dataSummaryText(datasetName: String, dataSummary: JsonObject, histogram: JsonObject?): String {
        val s = dataSummary["statistics"]?.jsonObject ?: JsonObject(emptyMap())
        return buildString {
            appendLine("Data summary for '$datasetName':")
            appendLine("  count=${s.str("count")}, average=${s.str("average")}, std dev=${s.str("standardDeviation")}")
            appendLine("  min=${s.str("min")}, max=${s.str("max")}, variance=${s.str("variance")}")
            appendLine("  ${s.str("confidenceLevel")} CI: [${s.str("lowerLimit")}, ${s.str("upperLimit")}] (half-width ${s.str("halfWidth")})")
            appendLine("  skewness=${s.str("skewness")}, kurtosis=${s.str("kurtosis")}")
            append(
                "  sign counts — negative=${dataSummary.str("negativeCount")}, " +
                    "zero=${dataSummary.str("zeroCount")}, positive=${dataSummary.str("positiveCount")}",
            )
            val bins = histogram?.get("bins")?.jsonArray
            if (bins != null && bins.isNotEmpty()) {
                appendLine()
                appendLine()
                appendLine("Histogram (${bins.size} bins):")
                appendLine("| Bin | Range | Count | Proportion |")
                appendLine("|---|---|---|---|")
                bins.forEach { b ->
                    val o = b.jsonObject
                    appendLine("| ${o.str("binNum")} | [${o.str("lowerLimit")}, ${o.str("upperLimit")}) | ${o.str("count")} | ${o.str("proportion")} |")
                }
            }
        }.trimEnd()
    }

    /**
     * `get_workspace` — reports the active KSL workspace (shared with the other KSL
     * apps via `~/.ksl/settings.toml`) and the MCP server's app subdirectory under it,
     * where reports and generated data are written.
     */
    fun getWorkspace(): CallToolResult {
        val workspace = workspaceNow()
        val appDir = ksl.app.session.AppWorkspacePaths.appWorkspaceDir(workspace, ServerConfig.SERVER_APP_FOLDER)
        val settings = settingsStore.settings.value
        val isDefault = settings.workspace.currentDirectory == null
        // Shared with the Swing apps via ~/.ksl/settings.toml (most-recent first).
        val recentWorkspaces = settings.workspace.recent.directories
        val recentConfigurations = settings.configurations.files
        val structured = buildJsonObject {
            put("workspace", workspace.toString())
            put("appDir", appDir.toString())
            put("isDefault", isDefault)
            putJsonArray("recentWorkspaces") { recentWorkspaces.forEach { add(it) } }
            putJsonArray("recentConfigurations") { recentConfigurations.forEach { add(it) } }
        }
        val summary = buildString {
            append("Active KSL workspace: $workspace")
            if (isDefault) append(" (default — no override set)")
            appendLine()
            append("The MCP server writes reports and generated data under: $appDir")
            if (recentWorkspaces.isNotEmpty()) {
                appendLine()
                append("Recent workspaces: ${recentWorkspaces.joinToString(", ")}")
            }
            if (recentConfigurations.isNotEmpty()) {
                appendLine()
                append("Recent configurations: ${recentConfigurations.joinToString(", ")}")
            }
        }
        return result(summary, structured)
    }

    /**
     * `set_workspace` — points the active KSL workspace at `path` and persists it to
     * `~/.ksl/settings.toml` (the same file the Swing apps read, so the change is shared
     * across all KSL applications). The directory must already exist; this does not
     * create it (mirrors the Swing apps).
     */
    fun setWorkspace(arguments: JsonObject?): CallToolResult {
        val pathStr = arguments.string("path") ?: return error("missing required argument 'path'")
        val path = try {
            java.nio.file.Path.of(pathStr)
        } catch (e: Exception) {
            return error("invalid path '$pathStr': ${e.message}")
        }
        if (!java.nio.file.Files.exists(path)) {
            return error("path does not exist: '$pathStr' — create the directory first, then set it")
        }
        if (!java.nio.file.Files.isDirectory(path)) {
            return error("path is not a directory: '$pathStr'")
        }
        val previous = workspaceNow().toString()
        settingsStore.setCurrentDirectory(path)
        val workspace = settingsStore.activeWorkspace()
        // The server moves with it: its bundle folders, run output and cached results follow this.
        this.workspace?.moveTo(workspace)
        val appDir = ksl.app.session.AppWorkspacePaths.appWorkspaceDir(workspace, ServerConfig.SERVER_APP_FOLDER)
        val structured = buildJsonObject {
            put("workspace", workspace.toString())
            put("appDir", appDir.toString())
            put("previous", previous)
        }
        val summary = buildString {
            appendLine("Workspace set to: $workspace")
            appendLine("Bundles now come from ${workspace.resolve("bundles")} and ${appDir.resolve("bundles")}, picked up within a few seconds.")
            appendLine("New runs write their output, reports and cached results under: $appDir")
            appendLine("A run already cached is answered from where it was first run; useCache=false runs it again here.")
            append("(Previous workspace: $previous. Its results stay there, found by resultId until the server restarts.)")
        }
        return result(summary, structured)
    }

    /** The structured-output envelope: complete human summary in text + full data as structuredContent. */
    private fun result(summary: String, structured: JsonObject): CallToolResult =
        // Central wire-safety chokepoint: sanitize here so EVERY tool's structuredContent is valid JSON.
        // A non-finite double (a control's ±∞ bound, a NaN statistic on degenerate data, an unbounded
        // histogram edge) serializes to a bare Infinity/NaN token — invalid JSON — and the SDK's serializer
        // then fails writing the reply, so no response is sent and the call hangs (see sanitizeNonFinite).
        CallToolResult(content = listOf(TextContent(summary)), structuredContent = sanitizeNonFinite(structured).jsonObject)

    private fun text(body: String): CallToolResult =
        CallToolResult(content = listOf(TextContent(body)))

    private fun error(message: String): CallToolResult =
        CallToolResult(content = listOf(TextContent(message)), isError = true)

    private fun JsonObject?.string(key: String): String? =
        this?.get(key)?.jsonPrimitive?.contentOrNull

    private fun JsonObject?.int(key: String): Int? =
        this?.get(key)?.jsonPrimitive?.intOrNull

    private fun JsonObject?.double(key: String): Double? =
        this?.get(key)?.jsonPrimitive?.doubleOrNull

    // ----- multi-objective decision studies -----

    /**
     * `list_value_functions` — what a study may name for turning scores into
     * values, so an agent can pick from what exists rather than guess at a name
     * and be corrected afterwards.
     */
    fun listValueFunctions(): CallToolResult {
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
    fun validateModaStudy(arguments: JsonObject?): CallToolResult {
        val (text, argErr) = configDocText(arguments, "ModaDocument")
        if (argErr != null) return argErr
        val document = try {
            ksl.app.moda.ModaDocumentFormats.fromJson(text!!)
        } catch (e: Exception) {
            return error("invalid MODA study document: ${e.message}")
        }
        val issues = modaService.check(document)
        val errors = issues.filter { it.severity == ksl.app.moda.Severity.ERROR }
        val payload = buildJsonObject {
            put("name", document.name)
            put("runnable", errors.isEmpty())
            putJsonArray("issues") { issues.forEach { add(modaIssueJson(it)) } }
        }
        val summary = buildString {
            if (errors.isEmpty()) {
                appendLine("Study '${document.name}' can be run.")
            } else {
                appendLine("Study '${document.name}' cannot be run: ${errors.size} problem(s).")
            }
            issues.forEach { appendLine("  - [${it.severity}] ${it.element}: ${it.message}") }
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
    suspend fun runModaStudy(arguments: JsonObject?): CallToolResult {
        val (text, argErr) = configDocText(arguments, "ModaDocument")
        if (argErr != null) return argErr
        val document = try {
            ksl.app.moda.ModaDocumentFormats.fromJson(text!!)
        } catch (e: Exception) {
            return error("invalid MODA study document: ${e.message}")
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
                            if (metric.hadTiedScores) append(" (every alternative scored the same, so it separates nothing)")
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
                        putJsonArray("issues") { run.issues.forEach { add(modaIssueJson(it)) } }
                    }
                    result(
                        buildString {
                            appendLine("Study '${document.name}' was not run:")
                            run.errors.forEach { appendLine("  - ${it.element}: ${it.message}") }
                        }.trimEnd(),
                        payload
                    )
                }
            }
            is ksl.app.moda.ModaStudyOutcome.Failed -> error("the study stopped: ${outcome.message}")
            is ksl.app.moda.ModaStudyOutcome.Cancelled -> error("the study was cancelled: ${outcome.reason}")
        }
    }

    private fun modaIssueJson(issue: ksl.app.moda.ValidationIssue): JsonObject = buildJsonObject {
        put("severity", issue.severity.name)
        put("element", issue.element)
        put("message", issue.message)
    }

    override fun close() {
        modaService.close()
        runService.close()
        scope.cancel()
    }
}
