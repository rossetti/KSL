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

package ksl.server.rest

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import ksl.app.dist.catalog.FittingCatalog
import ksl.app.dist.config.DataSourceReference
import ksl.app.dist.config.DistributionKind
import ksl.app.dist.config.FitConfiguration
import ksl.app.dist.config.FitSpec
import ksl.app.dist.result.FitResultData
import ksl.app.config.RunConfigurationJson
import ksl.app.config.optimization.OptimizationInputSpec
import ksl.app.dist.session.FitResult
import ksl.app.validation.ValidationResult
import ksl.service.capability.run.RunTemplates
import ksl.app.session.RunEvent
import ksl.app.session.RunResult
import ksl.service.capability.fit.FitDocuments
import ksl.service.capability.fit.FitService
import ksl.service.capability.run.BundleRegistry
import ksl.service.capability.run.ExperimentFactorSpec
import ksl.service.capability.run.RunInputs
import ksl.app.config.ModelReference
import ksl.app.config.experiment.ExperimentConfiguration
import ksl.service.capability.run.ExperimentDocuments
import ksl.service.capability.run.RunService
import ksl.service.capability.run.RunApplicationService
import ksl.service.capability.run.RunResultOutcome
import ksl.service.capability.run.RunSubmitOutcome
import ksl.service.capability.run.RunWork
import ksl.service.job.JobAtCapacityException
import ksl.app.config.ReportFormat
import ksl.service.capability.dbanalysis.DEFAULT_VIEW_ROW_LIMIT
import ksl.service.capability.dbanalysis.DbExportFormat
import ksl.service.capability.dbanalysis.DbQueryResult
import ksl.service.capability.dbanalysis.DbReportResult
import ksl.service.capability.dbanalysis.DbStatusDto
import ksl.service.capability.dbanalysis.ExperimentInfoDto
import ksl.service.capability.dbanalysis.ResultDatabaseService
import ksl.service.capability.report.ReportArtifactService
import ksl.service.capability.run.dto.ArtifactRef
import ksl.service.capability.run.dto.RunResultDto
import ksl.service.config.ConfigDocuments
import ksl.service.preview.DocumentPreview
import ksl.service.capability.run.schema.SchemaTranslator
import ksl.service.job.JobManager
import ksl.service.job.JobStatus
import ksl.service.store.ArtifactStore
import ksl.service.store.ResultKind
import ksl.service.store.ResultStore
import ksl.app.moda.toDTO
import java.nio.file.Path

/**
 * The transport-agnostic application service behind the REST routes: it holds
 * the run capability's [RunService] + [JobManager] (so runs stream through the
 * replayable journal) and the [FitService], over a shared [BundleRegistry]. The
 * Ktor module ([kslRestModule]) is a thin serialization layer over this.
 */
class KslRestService(
    private val registry: BundleRegistry,
    maxConcurrentJobs: Int = Runtime.getRuntime().availableProcessors(),
    private val resultStore: ResultStore = ResultStore(),
    private val artifactStore: ArtifactStore = ArtifactStore(),
    runDeadline: kotlin.time.Duration? = null,
) : AutoCloseable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val runService = RunService.fromRegistry(registry, runDeadline = runDeadline)
    private val runJobs = RunApplicationService.jobManager(scope, maxConcurrentJobs)
    private val fitService = FitService()
    private val modaService = ksl.service.capability.moda.ModaService()
    private val modaJobs = JobManager<ksl.app.moda.ModaEvent, ksl.app.moda.ModaStudyOutcome>(
        scope, maxConcurrentJobs
    )
    private val reportArtifacts = ReportArtifactService()
    private val json = Json {
        encodeDefaults = true
        allowSpecialFloatingPointValues = true // ControlData bounds can be ±∞
    }

    // The one run lifecycle: every run, optimization and experiment route submits through it.
    private val runApp = RunApplicationService(registry, runService, runJobs, resultStore, artifactStore, reportArtifacts, json)

    fun listBundles() = registry.listBundles()

    /** JARs in the bundle directories refused as non-bundles or incomplete bundles,
     *  as a JSON array of {jar, reason} — so a user knows to (re)assemble them. */
    fun skippedBundles(): JsonElement = buildJsonArray {
        registry.skipped().forEach { add(buildJsonObject { put("jar", it.jar.toString()); put("reason", it.reason) }) }
    }

    fun listModels(bundleId: String): List<String> = registry.listModels(bundleId)

    fun modelExists(bundleId: String, modelId: String): Boolean =
        registry.listModels(bundleId).any { it == modelId }

    /** A model's identity plus catalog-led input/output JSON Schemas, or null. */
    fun describe(bundleId: String, modelId: String): JsonObject? {
        val descriptor = try {
            registry.describeModel(bundleId, modelId)
        } catch (e: Exception) {
            null
        } ?: return null
        return buildJsonObject {
            put("modelIdentifier", descriptor.modelIdentifier)
            put("modelName", descriptor.modelName)
            putJsonArray("supportedApps") { registry.modelKinds(bundleId, modelId).forEach { add(it.name) } }
            putJsonArray("responseNames") { descriptor.responseNames.forEach { add(it) } }
            put("hasCatalog", descriptor.catalog != null)
            put("inputSchema", SchemaTranslator.inputSchema(descriptor))
            put("outputSchema", SchemaTranslator.outputSchema(descriptor))
        }
    }

    // ----- authoring help -----

    /** A ready-to-edit RunConfiguration scaffold document (JSON), or null if unknown. */
    fun runTemplateDocument(bundleId: String, modelId: String): String? {
        val descriptor = registry.describeModel(bundleId, modelId) ?: return null
        return RunConfigurationJson.encode(RunTemplates.runDocument(descriptor, modelId))
    }

    /** Validates a RunConfiguration document; throws [IllegalArgumentException] if malformed. */
    fun validateRunDocument(documentText: String): ValidationReport {
        val config = try {
            ConfigDocuments.decodeRun(documentText)
        } catch (e: Exception) {
            throw IllegalArgumentException("invalid RunConfiguration document: ${e.message}")
        }
        return runService.validateRunConfig(config).toReport()
    }

    /** Validates an OptimizationRunConfiguration document. */
    fun validateOptimizationDocument(documentText: String): ValidationReport {
        val config = try {
            ConfigDocuments.decodeOptimization(documentText)
        } catch (e: Exception) {
            throw IllegalArgumentException("invalid OptimizationRunConfiguration document: ${e.message}")
        }
        return runService.validateOptimizationConfig(config).toReport()
    }

    private fun ValidationResult.toReport(): ValidationReport = ValidationReport(
        valid = isValid,
        errors = errors.map { ValidationIssue(it.path, it.message, it.code) },
        warnings = warnings.map { ValidationIssue(it.path, it.message, it.code) },
    )

    // ----- runs (job-shaped) -----

    /**
     * Registers a single run; returns its job id. [inputs] (the keys
     * `describe_model` advertises) are routed to control / RV overrides via
     * [RunInputs]. Throws [IllegalArgumentException] on an unknown input key and
     * [ksl.service.job.JobAtCapacityException] at capacity.
     */
    fun submitRun(
        bundleId: String,
        modelId: String,
        replications: Int?,
        length: Double?,
        inputs: Map<String, Double>,
        replicationSet: Int? = null,
        antithetic: Boolean? = null,
    ): RunSubmission {
        val descriptor = registry.describeModel(bundleId, modelId)
            ?: throw IllegalArgumentException("unknown model '$modelId' in bundle '$bundleId'")
        if (replicationSet != null) {
            require(replicationSet >= 0) { "replicationSet must be >= 0; got $replicationSet" }
        }
        // REST's flattened run path is numeric-only (its public `inputs` map is
        // Map<String,Double>); adapt to RunInputs.bind's JSON-valued signature, which
        // also routes string/JSON controls for callers that supply them (the MCP path).
        val bound = RunInputs.bind(descriptor, inputs.mapValues { JsonPrimitive(it.value) })
        // replicationSet selects an independent, reproducible realization; the stride is
        // k × the effective rep count so the substream blocks don't overlap.
        val effectiveReps = replications ?: descriptor.experimentRunDefaults.numberOfReplications
        val streamAdvances = replicationSet?.let { RunService.streamAdvancesFor(it, effectiveReps) }
        // Build the document so a flattened run shares the cache with the
        // equivalent document run (same key) — identical to the MCP path.
        val config = runService.singleRunConfig(
            modelId, replications, length, bound.controlOverrides, bound.rvOverrides,
            streamAdvances = streamAdvances, antithetic = antithetic,
        )
        return accept(RunWork.Run(config))
    }

    /**
     * Submits [work] through the run lifecycle, cache-aware: a servable stored result comes back as a terminal
     * cached id (the `jobId` is the result id, which [runStatus] and [runResult] resolve from the store);
     * otherwise a job produces the result, joining an identical running request when there is one.
     *
     * @throws JobAtCapacityException at capacity
     * @throws IllegalArgumentException when the work cannot be started for a reason in the request
     */
    private fun accept(work: RunWork): RunSubmission = when (val outcome = runApp.submit(work, useCache = true)) {
        is RunSubmitOutcome.AlreadyCached ->
            RunSubmission(resultId = outcome.resultId, cached = true, jobId = outcome.resultId, status = JobStatus.TERMINAL)
        is RunSubmitOutcome.Started -> RunSubmission(
            resultId = outcome.resultId, cached = false, jobId = outcome.jobId, status = JobStatus.RUNNING,
            reusedReplications = outcome.reusedReplications ?: 0,
        )
        is RunSubmitOutcome.AtCapacity -> throw JobAtCapacityException(outcome.limit)
        is RunSubmitOutcome.Failed -> throw outcome.cause ?: IllegalStateException(outcome.message)
    }

    /**
     * Document-centric submit: decodes, validates, and runs a complete
     * [ksl.app.config.RunConfiguration] document. Throws [IllegalArgumentException]
     * on a malformed or invalid document (→ 400).
     */
    fun submitRunDocument(documentText: String): RunSubmission {
        val config = try {
            ConfigDocuments.decodeRun(documentText)
        } catch (e: Exception) {
            throw IllegalArgumentException("invalid RunConfiguration document: ${e.message}")
        }
        val validation = runService.validateRunConfig(config)
        require(validation.isValid) {
            "invalid configuration: " + validation.errors.joinToString("; ") { "${it.path}: ${it.message}" }
        }
        return accept(RunWork.Run(config))
    }

    /** Document-centric submit for a complete optimization document. */
    fun submitOptimizationDocument(documentText: String): RunSubmission {
        val config = try {
            ConfigDocuments.decodeOptimization(documentText)
        } catch (e: Exception) {
            throw IllegalArgumentException("invalid OptimizationRunConfiguration document: ${e.message}")
        }
        val validation = runService.validateOptimizationConfig(config)
        require(validation.isValid) {
            "invalid configuration: " + validation.errors.joinToString("; ") { "${it.path}: ${it.message}" }
        }
        return accept(RunWork.Optimization(config))
    }

    /**
     * Registers an optimization run in the same run JobManager; returns its job
     * id. Progress and result are then available via the `/runs/{id}/...`
     * endpoints (an optimization is just another job on the run spine).
     */
    fun submitOptimization(
        modelId: String,
        objectiveResponse: String,
        inputs: List<OptimizationInputSpec>,
        maxIterations: Int,
        replicationsPerEvaluation: Int,
        maximize: Boolean,
    ): RunSubmission {
        val config = runService.optimizationRunConfig(
            modelId, objectiveResponse, inputs, maxIterations, replicationsPerEvaluation, maximize,
        )
        return accept(RunWork.Optimization(config))
    }

    /**
     * Registers a designed-experiment run in the same run JobManager. No
     * serializable document backs an experiment, so it keys on a canonical
     * request (model + rep count + name-sorted factors). Result/progress flow
     * through the `/runs/{id}/...` endpoints.
     */
    fun submitExperiment(
        modelId: String,
        factors: List<ExperimentFactorSpec>,
        numRepsPerDesignPoint: Int?,
    ): RunSubmission {
        return accept(RunWork.Experiment(modelId, factors, numRepsPerDesignPoint))
    }

    // ----- experiment documents -----

    /** A ready-to-edit ExperimentConfiguration scaffold (JSON), or null if the model is unknown. */
    fun experimentTemplateDocument(bundleId: String, modelId: String): String? {
        val descriptor = registry.describeModel(bundleId, modelId) ?: return null
        // template() throws IllegalArgumentException for < 2 numeric controls (→ 400).
        return ExperimentDocuments.encode(ExperimentDocuments.template(descriptor, modelId))
    }

    /** Validates an ExperimentConfiguration document; throws [IllegalArgumentException] if malformed/unknown model. */
    fun validateExperimentDocument(documentText: String): ValidationReport {
        val config = decodeExperiment(documentText)
        val descriptor = experimentDescriptor(config)
            ?: throw IllegalArgumentException("the document references an unknown model")
        return ExperimentDocuments.validate(config, descriptor).toReport()
    }

    /** Document-centric experiment submit (job-shaped; result/progress via `/runs/{id}/...`). */
    fun submitExperimentDocument(documentText: String): RunSubmission {
        val config = decodeExperiment(documentText)
        val descriptor = experimentDescriptor(config)
            ?: throw IllegalArgumentException("the document references an unknown model")
        val validation = ExperimentDocuments.validate(config, descriptor)
        require(validation.isValid) {
            "invalid configuration: " + validation.errors.joinToString("; ") { "${it.path}: ${it.message}" }
        }
        return accept(RunWork.ExperimentDocument(config))
    }

    private fun decodeExperiment(documentText: String): ExperimentConfiguration =
        try {
            ConfigDocuments.decodeExperiment(documentText)
        } catch (e: Exception) {
            throw IllegalArgumentException("invalid ExperimentConfiguration document: ${e.message}")
        }

    private fun experimentDescriptor(config: ExperimentConfiguration) =
        (config.modelReference as? ModelReference.ByProviderId)?.providerId?.let { registry.descriptorForModelId(it) }

    // ----- preview: canonical echo + workload/cost -----

    /** Canonical RunConfiguration + workload; throws [IllegalArgumentException] if malformed. */
    fun previewRunDocument(documentText: String): JsonObject =
        DocumentPreview.forRun(decodeRun(documentText))

    /** Canonical OptimizationRunConfiguration + its iteration/replication budget. */
    fun previewOptimizationDocument(documentText: String): JsonObject =
        DocumentPreview.forOptimization(decodeOptimization(documentText))

    /** Canonical ExperimentConfiguration + its design-point/replication count. */
    fun previewExperimentDocument(documentText: String): JsonObject =
        DocumentPreview.forExperiment(decodeExperiment(documentText))

    /** Canonical FitConfiguration + its dataset/estimator counts. */
    fun previewFitDocument(documentText: String): JsonObject =
        DocumentPreview.forFit(decodeFit(documentText))

    private fun decodeRun(text: String) = try {
        ConfigDocuments.decodeRun(text)
    } catch (e: Exception) {
        throw IllegalArgumentException("invalid RunConfiguration document: ${e.message}")
    }

    private fun decodeOptimization(text: String) = try {
        ConfigDocuments.decodeOptimization(text)
    } catch (e: Exception) {
        throw IllegalArgumentException("invalid OptimizationRunConfiguration document: ${e.message}")
    }

    private fun decodeFit(text: String) = try {
        ConfigDocuments.decodeFit(text)
    } catch (e: Exception) {
        throw IllegalArgumentException("invalid FitConfiguration document: ${e.message}")
    }

    /** Replayable event flow for SSE (from offset 0; completes when the run ends). */
    fun runEvents(jobId: String): Flow<RunEvent>? = runJobs.events(jobId)

    /** Live job status, or TERMINAL for a content-key id already retained in the store. */
    fun runStatus(jobId: String): JobStatus? =
        runApp.runStatus(jobId) ?: if (resultStore.get(jobId) != null) JobStatus.TERMINAL else null

    /**
     * The terminal result as stored: a finished job's result, or the stored result for a content-key id; null
     * while the job runs, for an unknown id, or when a finished job could not store its result. The run lifecycle
     * stores a job's result when the job ends, so this only reads.
     */
    fun runResult(jobId: String): RunResultDto? = when (val outcome = runApp.getRunResult(jobId)) {
        is RunResultOutcome.Ready -> json.decodeFromJsonElement(RunResultDto.serializer(), outcome.cached.stored.payload)
        else -> null
    }

    /** The artifacts (rendered reports, plot images, exports) retained for a result. */
    fun artifacts(resultId: String): List<ArtifactRef> = artifactStore.list(resultId)

    /** Resolves one artifact file by name within a result, or null if absent / escaping the dir. */
    fun artifactFile(resultId: String, name: String): Path? = artifactStore.resolve(resultId, name)

    // ----- result database analysis (by resultId, stateless) -----

    private val resultDb = ResultDatabaseService()

    /** Whether the result has an analyzable database (always succeeds). */
    fun dbStatus(resultId: String): DbStatusDto = resultDb.status(artifactStore.outputDirFor(resultId))

    /** The experiments in the result's database, or null when there is none. */
    fun dbExperiments(resultId: String): List<ExperimentInfoDto>? =
        resultDb.experiments(artifactStore.outputDirFor(resultId))

    /** Across-replication summary statistics for one experiment as JSON. */
    fun dbSummary(resultId: String, experimentName: String): DbQueryResult =
        resultDb.summary(artifactStore.outputDirFor(resultId), experimentName)

    /** Multiple-comparison analysis of a response as JSON. */
    fun dbCompare(
        resultId: String,
        responseName: String,
        experimentNames: List<String>?,
        delta: Double,
        level: Double,
    ): DbQueryResult =
        resultDb.compare(artifactStore.outputDirFor(resultId), responseName, experimentNames, delta, level)

    /** Renders a comparison (MCB) report into the result's artifact dir. */
    fun dbCompareReport(
        resultId: String,
        responseName: String,
        experimentNames: List<String>?,
        delta: Double,
        level: Double,
        formats: Set<ReportFormat>,
    ): DbReportResult =
        resultDb.renderComparisonReport(
            artifactStore.outputDirFor(resultId), artifactStore.dirFor(resultId),
            responseName, experimentNames, delta, level, formats,
        )

    /** Exports the result's database into its artifact dir. */
    fun dbExport(resultId: String, format: DbExportFormat): DbReportResult =
        resultDb.exportDatabase(artifactStore.outputDirFor(resultId), artifactStore.dirFor(resultId), format)

    /** The statistical-view names available for the result's database, or null when there is none. */
    fun dbViewNames(resultId: String): List<String>? = resultDb.viewNames(artifactStore.outputDirFor(resultId))

    /** A named statistical view as a JSON envelope. */
    fun dbView(resultId: String, viewName: String, experiment: String?, limit: Int?): DbQueryResult =
        resultDb.viewJson(artifactStore.outputDirFor(resultId), viewName, experiment, limit ?: DEFAULT_VIEW_ROW_LIMIT)

    /** Renders a single-experiment summary report into the result's artifact dir. */
    fun dbSummaryReport(
        resultId: String,
        experimentName: String,
        level: Double,
        showPlots: Boolean,
        formats: Set<ReportFormat>,
    ): DbReportResult =
        resultDb.renderExperimentSummaryReport(
            artifactStore.outputDirFor(resultId), artifactStore.dirFor(resultId),
            experimentName, level, showPlots, formats,
        )

    // ----- retained-result projection -----

    /**
     * A retained result's payload, optionally narrowed to [fields] (a set of
     * top-level keys — the REST `?fields=` projection), or null if unknown.
     */
    fun storedResult(resultId: String, fields: Set<String> = emptySet()): JsonObject? {
        val payload = resultStore.get(resultId)?.payload?.jsonObject ?: return null
        if (fields.isEmpty()) return payload
        return buildJsonObject { payload.forEach { (k, v) -> if (k in fields) put(k, v) } }
    }

    /** The response names in a retained result, or null if unknown. */
    fun storedResponseNames(resultId: String): List<String>? {
        val payload = resultStore.get(resultId)?.payload?.jsonObject ?: return null
        return responsesOf(payload).map { it.jsonObject["name"]!!.jsonPrimitive.content }
    }

    /** One response's statistics from a retained result, or null if the id/name is unknown. */
    fun storedResponse(resultId: String, name: String): JsonObject? {
        val payload = resultStore.get(resultId)?.payload?.jsonObject ?: return null
        return responsesOf(payload).firstOrNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull == name }?.jsonObject
    }

    /** One design-point/scenario result from a retained batch, or null if out of range. */
    fun storedDesignPoint(resultId: String, index: Int): JsonObject? {
        val items = resultStore.get(resultId)?.payload?.jsonObject?.get("items")?.jsonArray ?: return null
        return items.getOrNull(index)?.jsonObject
    }

    private fun responsesOf(payload: JsonObject): List<JsonElement> =
        when (payload["type"]?.jsonPrimitive?.contentOrNull) {
            "completed" -> payload["responses"]?.jsonArray?.toList() ?: emptyList()
            "batch" -> payload["items"]?.jsonArray?.firstOrNull()?.jsonObject?.get("responses")?.jsonArray?.toList() ?: emptyList()
            else -> emptyList()
        }

    fun cancelRun(jobId: String, reason: String) {
        runApp.cancelRun(jobId, reason)
    }

    /** One run event as a small JSON object for an SSE `data:` payload. */
    fun runEventJson(event: RunEvent): JsonObject = buildJsonObject {
        put("type", event::class.simpleName ?: "RunEvent")
        put("detail", event.toString())
    }

    // ----- fits (awaited; ResultStore-backed for caching + projection) -----

    /** The flat fit path: builds a FitConfiguration from data, runs it cached, returns the full result. */
    suspend fun fit(data: DoubleArray, name: String, kind: DistributionKind): FitResultData {
        val config = FitConfiguration(
            dataSource = DataSourceReference.Inline(mapOf(name to data)),
            kind = kind,
            estimatorIds = FittingCatalog.defaultEstimatorIds(kind),
            scoringModelIds = if (kind == DistributionKind.CONTINUOUS) FittingCatalog.defaultScoringModelIds() else emptySet(),
        )
        return json.decodeFromJsonElement(FitResultData.serializer(), runFit(config).stored.payload)
    }

    /** A ready-to-edit FitConfiguration scaffold (JSON) for a kind. */
    fun fitTemplateDocument(kind: DistributionKind): String =
        FitDocuments.encode(FitDocuments.template(kind))

    /** Validates a FitConfiguration document; throws [IllegalArgumentException] if malformed. */
    fun validateFitDocument(documentText: String): ValidationReport {
        val config = try {
            ConfigDocuments.decodeFit(documentText)
        } catch (e: Exception) {
            throw IllegalArgumentException("invalid FitConfiguration document: ${e.message}")
        }
        return FitDocuments.validate(config).toReport()
    }

    /**
     * Document-centric fit: decodes, validates, and runs a complete
     * [FitConfiguration] document (any data source). The result is cached and
     * retained for projection; a compact [FitCard] is returned. Throws
     * [IllegalArgumentException] on a malformed or invalid document (→ 400).
     */
    suspend fun submitFitDocument(documentText: String): FitCard {
        val config = try {
            ConfigDocuments.decodeFit(documentText)
        } catch (e: Exception) {
            throw IllegalArgumentException("invalid FitConfiguration document: ${e.message}")
        }
        val validation = FitDocuments.validate(config)
        require(validation.isValid) {
            "invalid configuration: " + validation.errors.joinToString("; ") { "${it.path}: ${it.message}" }
        }
        val cached = runFit(config)
        val payload = cached.stored.payload.jsonObject
        return FitCard(
            resultId = cached.stored.resultId,
            cached = cached.fromCache,
            datasetName = payload["datasetName"]?.jsonPrimitive?.contentOrNull,
            recommended = payload["recommendedFamilyId"]?.jsonPrimitive?.contentOrNull,
            fitCount = payload["fits"]?.jsonArray?.size ?: 0,
        )
    }

    /** Runs a single fit through the ResultStore (cache-on-miss), keyed by the document. */
    private suspend fun runFit(config: FitConfiguration) =
        resultStore.cachedRun(
            key = FitDocuments.key(config),
            kind = ResultKind.FIT,
            request = json.parseToJsonElement(FitDocuments.encode(config)),
            useCache = true,
        ) {
            when (val result = fitService.submit(FitSpec.Single(config)).result.await()) {
                is FitResult.Completed -> json.encodeToJsonElement(FitResultData.serializer(), result.report)
                is FitResult.Failed -> throw IllegalStateException(result.error.message)
                is FitResult.Cancelled -> throw IllegalStateException("fit cancelled: ${result.reason}")
                is FitResult.BatchCompleted -> throw IllegalStateException("unexpected batch result")
            }
        }

    // ----- multi-objective decision studies -----

    /**
     * The value functions a study may name, so a caller can find out what is on
     * offer rather than guessing and being told afterwards that it guessed wrong.
     */
    fun modaValueFunctions(): JsonElement = buildJsonObject {
        putJsonArray("valueFunctionIds") {
            ksl.app.moda.ValueFunctionRegistry.Default.availableIds.forEach { add(it) }
        }
    }

    /**
     * Checks a study document without running it, reporting everything wrong or
     * worth remarking on. Answered directly rather than as a job, because
     * checking is quick and produces nothing that needs keeping.
     *
     * @throws IllegalArgumentException if the document cannot be read at all
     */
    fun checkModaDocument(documentText: String): JsonObject {
        val document = decodeModa(documentText)
        val issues = modaService.check(document)
        return buildJsonObject {
            put("name", document.name)
            put("runnable", issues.none { it.severity == ksl.app.moda.Severity.ERROR })
            putJsonArray("issues") {
                issues.forEach { issue ->
                    add(buildJsonObject {
                        put("severity", issue.severity.name)
                        put("element", issue.element)
                        put("message", issue.message)
                    })
                }
            }
        }
    }

    /**
     * Submits a study document to be run, returning the id to follow it by.
     *
     * @throws IllegalArgumentException if the document cannot be read
     * @throws ksl.service.job.JobAtCapacityException if too many jobs are running
     */
    fun submitModaDocument(documentText: String): ModaSubmission {
        val document = decodeModa(documentText)
        val record = modaJobs.register { modaService.submit(document) }
        return ModaSubmission(record.jobId, record.status.name)
    }

    /** Replayable event flow for SSE, from the beginning; completes when the study ends. */
    fun modaEvents(jobId: String): Flow<ksl.app.moda.ModaEvent>? = modaJobs.events(jobId)

    /** Live study status, or null when no such study is known. */
    fun modaStatus(jobId: String): JobStatus? = modaJobs.status(jobId)

    /**
     * How a study ended, as JSON. Only call once [modaStatus] is TERMINAL.
     *
     * A study that was refused and one that broke are reported differently,
     * because they call for different things: one is a document to correct and
     * the other a fault to report.
     */
    suspend fun modaResult(jobId: String): JsonObject? {
        val outcome = modaJobs.result(jobId) ?: return null
        return when (outcome) {
            is ksl.app.moda.ModaStudyOutcome.Finished -> when (val run = outcome.run) {
                is ksl.app.moda.ModaRunResult.Completed -> buildJsonObject {
                    put("studyId", outcome.studyId)
                    put("outcome", "COMPLETED")
                    put(
                        "snapshot",
                        json.encodeToJsonElement(
                            ksl.app.moda.ModaSnapshotDTO.serializer(),
                            run.snapshot.toDTO()
                        )
                    )
                    putJsonArray("missing") {
                        run.missing.forEach { add(buildJsonObject {
                            put("alternative", it.alternative); put("metric", it.metric)
                        }) }
                    }
                    putJsonArray("rejected") {
                        run.rejected.forEach { add(buildJsonObject {
                            put("alternative", it.alternative); put("message", it.message)
                        }) }
                    }
                    putJsonArray("warnings") { run.snapshot.warnings.forEach { add(it.message) } }
                    putJsonArray("issues") { run.issues.forEach { add(issueJson(it)) } }
                }
                is ksl.app.moda.ModaRunResult.Invalid -> buildJsonObject {
                    put("studyId", outcome.studyId)
                    put("outcome", "REFUSED")
                    putJsonArray("issues") { run.issues.forEach { add(issueJson(it)) } }
                }
            }
            is ksl.app.moda.ModaStudyOutcome.Failed -> buildJsonObject {
                put("studyId", outcome.studyId)
                put("outcome", "FAILED")
                put("message", outcome.message)
            }
            is ksl.app.moda.ModaStudyOutcome.Cancelled -> buildJsonObject {
                put("studyId", outcome.studyId)
                put("outcome", "CANCELLED")
                put("reason", outcome.reason)
            }
        }
    }

    fun cancelModa(jobId: String, reason: String) = modaJobs.cancel(jobId, reason)

    /** One study event as a small JSON object for an SSE `data:` payload. */
    fun modaEventJson(event: ksl.app.moda.ModaEvent): JsonObject = buildJsonObject {
        put("type", event::class.simpleName ?: "ModaEvent")
        put("studyId", event.studyId)
        put("detail", event.toString())
    }

    private fun issueJson(issue: ksl.app.moda.ValidationIssue): JsonObject = buildJsonObject {
        put("severity", issue.severity.name)
        put("element", issue.element)
        put("message", issue.message)
    }

    private fun decodeModa(documentText: String): ksl.app.moda.ModaDocument = try {
        ConfigDocuments.decodeModa(documentText)
    } catch (e: Exception) {
        throw IllegalArgumentException("invalid MODA study document: ${e.message}")
    }

    override fun close() {
        modaService.close()
        fitService.close()
        runApp.close()
        runService.close()
        scope.cancel()
    }
}

/**
 * The outcome of submitting a decision study: the [jobId] to follow it by and
 * the status it started in.
 *
 * The status is carried as text rather than as the status type itself, so that
 * adding a status later cannot change how an existing one appears on the wire.
 */
@kotlinx.serialization.Serializable
data class ModaSubmission(
    val jobId: String,
    val status: String,
)

/**
 * The outcome of a run/optimization/experiment submission: the content-addressed
 * [resultId] the result is (or will be) retained under, whether it was already
 * [cached], the [jobId] to poll/stream (equal to [resultId] on a cache hit), and
 * the initial [status].
 */
data class RunSubmission(
    val resultId: String,
    val cached: Boolean,
    val jobId: String,
    val status: JobStatus,
    /** > 0 when this is an incremental top-up: replications reused from a cached shorter run. */
    val reusedReplications: Int = 0,
)
