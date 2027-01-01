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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import ksl.app.animation.io.load
import ksl.app.animation.layout.validate
import ksl.app.document.Decoded
import ksl.service.capability.run.schema.SchemaTranslator

// The models and bundles tools: their registration, their handlers and the helpers only they use.

/**
 * Registers the models and bundles tools: `list_bundles`, `list_models`, `describe_model`,
 * `bundle_authoring_candidates`, `preview_bundle_authoring`, `assemble_bundle`.
 */
internal fun McpToolAdder.registerModelTools(tools: KslMcpTools) {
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
}

/** `list_bundles` — every bundle the server makes available. */
fun KslMcpTools.listBundles(): CallToolResult {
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

/** `list_models` — the models a bundle provides. */
fun KslMcpTools.listModels(arguments: JsonObject?): CallToolResult {
    val bundleId = arguments.string("bundleId")
        ?: return toolError("missing required argument 'bundleId'")
    val models = registry.listModels(bundleId)
    if (models.isEmpty()) return toolError("no bundle '$bundleId', or it provides no models")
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
fun KslMcpTools.describeModel(arguments: JsonObject?): CallToolResult {
    val bundleId = arguments.string("bundleId") ?: return toolError("missing required argument 'bundleId'")
    val modelId = arguments.string("modelId") ?: return toolError("missing required argument 'modelId'")
    val descriptor = try {
        registry.describeModel(bundleId, modelId)
    } catch (e: Exception) {
        return toolError("failed to describe model '$modelId' in bundle '$bundleId': ${e.message}")
    } ?: return toolError("no model '$modelId' in bundle '$bundleId'")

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
fun KslMcpTools.bundleAuthoringCandidates(arguments: JsonObject?): CallToolResult {
    val path = bundleJarArg(arguments) ?: return toolError("missing required argument 'buildersJarPath'")
    val candidates = try {
        bundleAuthoring.candidates(path)
    } catch (e: Exception) {
        return toolError("could not read the builders JAR '$path': ${e.message}")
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
fun KslMcpTools.previewBundleAuthoring(arguments: JsonObject?): CallToolResult {
    val path = bundleJarArg(arguments) ?: return toolError("missing required argument 'buildersJarPath'")
    val request = parseAuthoring(arguments) { return it }
    val report = try {
        bundleAuthoring.preview(path, request)
    } catch (e: Exception) {
        return toolError("preview failed: ${e.message}")
    }
    return bundleFindingsResult("Preview of ${request.identity.bundleId}", report, written = null)
}

/** `assemble_bundle` — apply an authoring payload, validate, and (only if there are no errors) assemble
 *  a runnable bundle JAR whose catalog/classification/identity carry the LLM's authoring. */
fun KslMcpTools.assembleBundle(arguments: JsonObject?): CallToolResult {
    val path = bundleJarArg(arguments) ?: return toolError("missing required argument 'buildersJarPath'")
    val request = parseAuthoring(arguments) { return it }
    val output = arguments.string("outputPath")?.let { java.nio.file.Path.of(it) }
    val force = arguments.string("force")?.toBooleanStrictOrNull() ?: false
    val outcome = try {
        bundleAuthoring.assemble(path, request, output, force)
    } catch (e: Exception) {
        return toolError("assemble failed: ${e.message}")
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

/**
 * The `authoring` argument (a JSON object, or a JSON string) read as a request by the authoring service, or the
 * tool's error: a missing argument, or the reader's reasons when it does not read.
 */
private inline fun KslMcpTools.parseAuthoring(
    arguments: JsonObject?,
    onError: (CallToolResult) -> Nothing,
): ksl.service.capability.authoring.BundleAuthoringRequest {
    val text = when (val e = arguments?.get("authoring")) {
        is JsonObject -> e.toString()
        is JsonPrimitive -> if (e.isString) e.content else null
        else -> null
    } ?: onError(toolError("missing required argument 'authoring' (a bundle-authoring payload with at least identity.bundleId)"))
    return when (val read = bundleAuthoring.decodeRequest(text)) {
        is Decoded.Invalid -> onError(invalidDocument("bundle-authoring", read.validation, "bundle_authoring_candidates"))
        is Decoded.Document -> read.value
    }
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
