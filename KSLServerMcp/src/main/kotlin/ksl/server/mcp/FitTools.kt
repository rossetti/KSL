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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import ksl.app.dist.catalog.DistributionFamilyDescriptor
import ksl.app.dist.catalog.FittingCatalog
import ksl.app.dist.config.DataSourceReference
import ksl.app.dist.config.DistributionKind
import ksl.app.dist.config.FitConfiguration
import ksl.app.dist.config.FitConfigurationJson
import ksl.app.dist.config.FitSpec
import ksl.app.dist.reporting.toDocument
import ksl.app.dist.result.FitResultData
import ksl.app.dist.session.FitResult
import ksl.service.capability.fit.FitDocuments
import ksl.service.capability.fit.FitService
import ksl.service.preview.DocumentPreview
import ksl.service.store.ResultKind
import ksl.utilities.io.report.toHtml

// The fitting and data tools: their registration, their handlers and the helpers only they use.

/**
 * Registers the fitting and data tools: `preview_fit_config`, `fit_dataset`, `fit_template`, `fit_config`,
 * `get_fit_scoring`, `get_fit_report`, `validate_fit_config`, `summarize_data`, `acf_analysis`, `shift_analysis`,
 * `family_frequency_bootstrap`, `get_fit_data_summary`, `list_distributions`, `generate_variates`.
 */
internal fun McpToolAdder.registerFitTools(tools: KslMcpTools) {
    add(
        name = "preview_fit_config",
        description = "Preview a FitConfiguration: structuredContent with the canonical document and its " +
            "cost — distribution kind, data source, dataset and estimator counts, and whether bootstrap " +
            "is enabled. Report the cost before running.",
        inputSchema = KslMcpServer.configDocumentInputSchema("FitConfiguration"),
        outputSchema = McpResultSchemas.preview,
    ) { request -> tools.previewFit(request.arguments) }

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
        inputSchema = KslMcpServer.configDocumentInputSchema("FitConfiguration"),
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
        inputSchema = KslMcpServer.configDocumentInputSchema("FitConfiguration"),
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
}

/** `preview_fit_config` — the canonical document + the dataset/estimator counts. */
fun KslMcpTools.previewFit(arguments: JsonObject?): CallToolResult {
    val (text, argErr) = configDocText(arguments, "FitConfiguration")
    if (argErr != null) return argErr
    return DocumentPreview.fit(text!!).orInvalid("FitConfiguration", "fit_template") { previewResult(it) }
}

/**
 * `fit_dataset` — capability B's quick path: fits candidate distributions to
 * an inline numeric dataset. Builds the `FitConfiguration` from the flat
 * arguments and runs it through the *same* cached fit path as `fit_config`,
 * returning a compact card with a `resultId` (the full ranked fits are
 * retrievable via `get_result`). Estimators/scoring default to the catalog.
 */
suspend fun KslMcpTools.fitDataset(arguments: JsonObject?): CallToolResult {
    val dataArray = arguments?.get("data") as? JsonArray
        ?: return toolError("missing required argument 'data' (an array of numbers)")
    val data = dataArray.map { it.jsonPrimitive.doubleOrNull ?: return toolError("'data' must contain only numbers") }
        .toDoubleArray()
    if (data.size < 2) return toolError("'data' must contain at least two values")

    val name = arguments.string("name") ?: "dataset"
    val kind = when (arguments.string("kind")?.uppercase()) {
        null, "CONTINUOUS" -> DistributionKind.CONTINUOUS
        "DISCRETE" -> DistributionKind.DISCRETE
        else -> return toolError("'kind' must be CONTINUOUS or DISCRETE")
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
suspend fun KslMcpTools.fitConfig(arguments: JsonObject?): CallToolResult {
    val (text, argErr) = configDocText(arguments, "FitConfiguration")
    if (argErr != null) return argErr
    return FitDocuments.check(text!!).orInvalid("FitConfiguration", "fit_template") { cachedFit(it, useCache(arguments)) }
}

/** `validate_fit_config` — validates a FitConfiguration document without running it. */
fun KslMcpTools.validateFit(arguments: JsonObject?): CallToolResult {
    val (text, argErr) = configDocText(arguments, "FitConfiguration")
    if (argErr != null) return argErr
    return FitDocuments.validateDocument(text!!).orInvalid("FitConfiguration", "fit_template", structured = true) { validationResult(it) }
}

/**
 * `fit_template` — a ready-to-edit `FitConfiguration` scaffold for a kind
 * (CONTINUOUS or DISCRETE): an inline data source to fill with observations
 * plus the catalog-default estimators/scoring. Edit and submit to `fit_config`.
 */
fun KslMcpTools.fitTemplate(arguments: JsonObject?): CallToolResult {
    val kind = when (arguments.string("kind")?.uppercase()) {
        null, "CONTINUOUS" -> DistributionKind.CONTINUOUS
        "DISCRETE" -> DistributionKind.DISCRETE
        else -> return toolError("'kind' must be CONTINUOUS or DISCRETE")
    }
    return documentResult("FitConfiguration", FitConfigurationJson.encode(FitDocuments.template(kind)))
}

/** The one cached fit-and-card path `fit_dataset` and `fit_config` share. */
private suspend fun KslMcpTools.cachedFit(config: FitConfiguration, useCache: Boolean, rawData: DoubleArray? = null): CallToolResult {
    val cached = try {
        resultStore.cachedRun(
            key = FitDocuments.key(config),
            kind = ResultKind.FIT,
            request = json.parseToJsonElement(FitConfigurationJson.encode(config)),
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
        return toolError("fit failed: ${e.message}")
    }
    // Retain the raw observations (session-scoped) so get_fit_report can render the
    // diagnostic plots, which need the data the fit result itself does not keep.
    if (rawData != null) recentFitData[cached.stored.resultId] = rawData
    return fitResult(cached)
}

/**
 * `get_fit_scoring` — the full MODA scoring for a retained continuous fit: the
 * metrics (with weights), each candidate's scaled score per metric, and the
 * per-metric ranks (the scaled-scores matrix behind the ranking).
 */
fun KslMcpTools.getFitScoring(arguments: JsonObject?): CallToolResult {
    val id = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val stored = resultStore.get(id) ?: return toolError("no retained result '$id'")
    val scoring = stored.payload.jsonObject["scoring"] as? JsonObject
        ?: return toolError("result '$id' has no MODA scoring (continuous fits only)")
    return result(fitScoringSummary(scoring), scoring)
}

/**
 * `get_fit_report` — render the full HTML report for a retained fit (data
 * summary, shift analysis, ranked fits, MODA scoring, goodness-of-fit, and the
 * diagnostic plots **when a graphical display is available**) to
 * `~/.ksl/reports/<resultId>.html`, returning its path. Plot rendering needs a
 * display; in a headless environment it degrades to the tables-only report.
 */
fun KslMcpTools.getFitReport(arguments: JsonObject?): CallToolResult {
    val id = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val stored = resultStore.get(id) ?: return toolError("no retained result '$id'")
    if (stored.kind != ResultKind.FIT) return toolError("result '$id' is not a distribution fit")
    val fitData = try {
        json.decodeFromJsonElement(FitResultData.serializer(), stored.payload)
    } catch (e: Exception) {
        return toolError("could not read the fit result '$id': ${e.message}")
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
            .getOrElse { return toolError("failed to render the fit report: ${it.message}") }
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
        toolError("failed to write the fit report: ${e.message}")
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
fun KslMcpTools.listDistributions(): CallToolResult {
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
fun KslMcpTools.generateVariates(arguments: JsonObject?): CallToolResult {
    val familyId = arguments.string("familyId")
        ?: return toolError("missing required argument 'familyId'")
    val n = arguments.int("n")
        ?: return toolError("missing required argument 'n'")
    if (n < 1) return toolError("'n' must be at least 1")
    if (n > MAX_VARIATES) return toolError("'n' must be <= $MAX_VARIATES; requested $n")

    val family = FittingCatalog.familyOrNull(familyId)
        ?: return toolError("unknown familyId '$familyId' — call list_distributions for available families")

    val rvParams = family.rvType.rvParameters
    if (rvParams.hasDoubleArrayParameter()) {
        return toolError("'$familyId' requires array parameters and is not supported by generate_variates")
    }

    val suppliedParams = arguments?.get("parameters") as? JsonObject
    if (suppliedParams != null) {
        for ((key, value) in suppliedParams) {
            val dbl = (value as? JsonPrimitive)?.doubleOrNull
                ?: return toolError("parameter '$key' must be a number, got: $value")
            if (!rvParams.containsParameter(key)) {
                val valid = (rvParams.doubleParameterNames + rvParams.integerParameterNames).joinToString(", ")
                return toolError("unknown parameter '$key' for '$familyId' — valid parameters: $valid")
            }
            rvParams.changeParameter(key, dbl)
        }
    }

    val values = try {
        rvParams.createRVariable().sample(n)
    } catch (e: Exception) {
        return toolError("failed to generate variates for '$familyId': ${e.message}")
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
            return toolError("failed to write the variate sample file: ${e.message}")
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
private fun KslMcpTools.writeVariatesCsv(name: String, values: DoubleArray): java.nio.file.Path {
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
fun KslMcpTools.summarizeData(arguments: JsonObject?): CallToolResult {
    val dataArray = arguments?.get("data") as? JsonArray
        ?: return toolError("missing required argument 'data' (an array of numbers)")
    val data = dataArray.map { it.jsonPrimitive.doubleOrNull ?: return toolError("'data' must contain only numbers") }
        .toDoubleArray()
    if (data.isEmpty()) return toolError("'data' must contain at least one value")
    val name = arguments.string("name") ?: "data"
    val level = arguments.double("confidenceLevel") ?: 0.95
    if (level <= 0.0 || level >= 1.0) return toolError("'confidenceLevel' must be between 0 and 1 (exclusive)")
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
fun KslMcpTools.acfAnalysis(arguments: JsonObject?): CallToolResult {
    val data = dataArg(arguments) ?: return toolError("missing or invalid 'data' (a non-empty array of numbers)")
    if (data.size < 3) return toolError("need at least 3 values to estimate autocorrelation; got ${data.size}")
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
fun KslMcpTools.shiftAnalysis(arguments: JsonObject?): CallToolResult {
    val data = dataArg(arguments) ?: return toolError("missing or invalid 'data' (a non-empty array of numbers)")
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
fun KslMcpTools.familyFrequencyBootstrap(arguments: JsonObject?): CallToolResult {
    val data = dataArg(arguments) ?: return toolError("missing or invalid 'data' (a non-empty array of numbers)")
    val name = arguments.string("name") ?: "data"
    val numSamples = arguments.int("numSamples") ?: 100
    if (numSamples < 1) return toolError("'numSamples' must be >= 1")
    val streamNumber = arguments.int("streamNumber") ?: 0
    val bootstrapResult = try {
        ksl.app.dist.runner.FittingRunner.familyFrequencyBootstrap(
            dataset = ksl.app.dist.data.NamedDataset(name, data),
            config = ksl.app.dist.config.FamilyBootstrapConfig(numSamples = numSamples, streamNumber = streamNumber),
        )
    } catch (e: Exception) {
        return toolError("family-frequency bootstrap failed: ${e.message}")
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
fun KslMcpTools.getFitDataSummary(arguments: JsonObject?): CallToolResult {
    val id = arguments.string("resultId") ?: return toolError("missing required argument 'resultId'")
    val stored = resultStore.get(id) ?: return toolError("no retained result '$id'")
    if (stored.kind != ResultKind.FIT) return toolError("result '$id' is not a distribution fit")
    val payload = stored.payload.jsonObject
    val dataSummary = payload["dataSummary"] as? JsonObject
        ?: return toolError("fit result '$id' has no data summary")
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
