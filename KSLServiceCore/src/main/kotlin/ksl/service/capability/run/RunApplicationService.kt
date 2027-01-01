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

package ksl.service.capability.run

import ksl.app.config.experiment.ExperimentConfigurationJson
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import ksl.app.config.OutputConfig
import ksl.app.validation.ValidationSeverity
import ksl.app.validation.ValidationResult
import ksl.app.validation.FieldError
import ksl.app.validation.ExperimentConfigurationValidator
import ksl.app.document.Decoded
import ksl.app.config.optimization.OptimizationRunConfigurationDocuments
import ksl.app.config.optimization.OptimizationRunConfiguration
import ksl.app.config.experiment.ExperimentConfigurationDocuments
import ksl.app.config.experiment.ExperimentConfiguration
import ksl.app.config.RunConfigurationDocuments
import ksl.app.config.RunConfiguration
import ksl.app.config.ModelReference
import ksl.app.config.RunConfigurationJson
import ksl.app.config.optimization.OptimizationRunConfigurationJson
import ksl.app.session.RunEvent
import ksl.app.session.RunResult
import ksl.service.capability.dbanalysis.ResultDatabaseService
import ksl.service.capability.report.ReportArtifactService
import ksl.service.capability.report.ReportRequest
import ksl.service.capability.report.TraceReport
import ksl.service.capability.report.WelchReport
import ksl.service.capability.run.dto.RunResultDto
import ksl.service.capability.run.dto.mapping.toDto
import ksl.service.capability.run.dto.mapping.withArtifacts
import ksl.service.job.JobAtCapacityException
import ksl.service.job.JobHandleView
import ksl.service.job.JobManager
import ksl.service.job.JobStatus
import ksl.service.store.ArtifactStore
import ksl.service.store.CachedResult
import ksl.service.store.ResultKind
import ksl.service.store.ResultStore
import ksl.service.store.StoredResult
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private val logger = KotlinLogging.logger {}

/** The outcome of an asynchronous submission. */
sealed interface RunSubmitOutcome {
    /** An identical request's result is stored and servable; its content key is the resultId. */
    data class AlreadyCached(val resultId: String) : RunSubmitOutcome

    /**
     * A job is producing the result; poll [RunApplicationService.getRunResult] with [jobId].
     *
     * @param reusedReplications the replications reused from a stored shorter run, when the job runs only the rest
     * @param joined true when an identical request was already running and this one shares its job
     */
    data class Started(
        val jobId: String,
        val resultId: String,
        val reusedReplications: Int?,
        val joined: Boolean = false,
    ) : RunSubmitOutcome

    /** The job manager is at its concurrency [limit]; nothing was begun. */
    data class AtCapacity(val limit: Int) : RunSubmitOutcome

    /** The work could not be started, with a diagnostic [message] and the [cause] when one was thrown. */
    data class Failed(val message: String, val cause: Throwable? = null) : RunSubmitOutcome

    /** The document given as text did not read or did not validate; nothing was begun. */
    data class Invalid(val validation: ValidationResult) : RunSubmitOutcome
}

/** The outcome of fetching a job's result. */
sealed interface RunResultOutcome {
    /** Still in flight; [status] is the live job status name. */
    data class Running(val status: String) : RunResultOutcome

    /** Finished; the stored result (its [CachedResult.fromCache] distinguishes a job's result from a stored id). */
    data class Ready(val cached: CachedResult) : RunResultOutcome

    /** No such job and nothing stored under that id. */
    data object Unknown : RunResultOutcome

    /** The job finished but its result could not be stored. */
    data object Unavailable : RunResultOutcome
}

/** The outcome of a cancel request. */
sealed interface RunCancelOutcome {
    data object Cancelled : RunCancelOutcome
    data class NotRunning(val why: String) : RunCancelOutcome
}

/** A non-blocking snapshot of a run's journaled events. */
data class EventsSnapshot(
    val jobId: String,
    val fromOffset: Int,
    val nextOffset: Int,
    val status: String,
    val events: List<RunEvent>,
)

/**
 * The one run lifecycle both servers use, for runs, optimizations and designed experiments alike: a transport
 * describes the work ([RunWork]) and this service keys it, serves it from the store, or runs it as one job and
 * stores its result.
 *
 * **Serving.** A stored result is served only when it is a success and holds the captures its request asked for:
 * the database when the request enables one, and the animation trace when it names one. Otherwise the request runs
 * and its result replaces the stored one.
 *
 * **One request at a time per result.** A request identical to one running joins it ([RunSubmitOutcome.Started]
 * with `joined`), so one job produces one result. A request that refuses the cache (`useCache = false`) never
 * joins: its job waits for the running one to end, then runs.
 *
 * **The job.** Each job begins its result in both stores and clears the result's folders, so the result lists only
 * its own files. It sends the run's output (reports' data, the database) to the result's output folder and its
 * animation trace to the result's artifacts, runs, combines a top-up with the stored shorter run it extends (read
 * when the work was submitted), renders the requested reports, and stores the result under its own kind. The
 * result is stored when the job ends, whether or not anyone fetches it; a job the job manager reads as terminal has
 * been through its finishing step (unless the service was closed while it ran), and when storing failed its result
 * reads as unavailable. A failed or cancelled result is stored for diagnosis, replacing what was stored, and never
 * served. A job cancelled while it waited for an identical one began nothing: its own cancelled result is served
 * to its caller from memory, and the result stays with the job it waited for.
 *
 * **Top-ups.** A single run with an explicit replication count, shaped as [IncrementalRunCache.eligible] requires,
 * runs only the replications a stored shorter run of the same identity lacks, and the two are combined exactly. A
 * run that captures output (reports' data, a database or a trace) always runs whole, since its captures would
 * otherwise hold only the added replications.
 */
class RunApplicationService(
    private val registry: BundleRegistry,
    private val runService: RunService,
    private val runJobs: JobManager<RunEvent, RunResult>,
    private val resultStore: ResultStore,
    private val artifactStore: ArtifactStore,
    private val reportArtifacts: ReportArtifactService,
    private val json: Json,
) : AutoCloseable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val resultDatabases = ResultDatabaseService()

    // Guards the decision to join, serve or start, and the in-flight entries it reads.
    private val submitLock = Any()

    // resultId -> the job producing that result now.
    private val inFlight = ConcurrentHashMap<String, InFlight>()

    // jobId -> where the job's result is stored, kept while the job manager still knows the job.
    private val finished = ConcurrentHashMap<String, Finished>()

    /**
     * A job producing a result. [predecessor] is the running job this one waits for, if any; [began] turns true
     * when this job begins the result, after which its result is the result's latest attempt.
     */
    private class InFlight(val jobId: String, val reusedReplications: Int?, val predecessor: InFlight?) {
        val done = CompletableDeferred<Unit>()

        @Volatile
        var began = false
    }

    /**
     * A finished job's result: the id it is stored under and the replications it reused from a stored shorter run,
     * or, for a job that ended before it began (cancelled while it waited), its own result, which is not stored.
     */
    private class Finished(val resultId: String, val reusedReplications: Int, val unstored: StoredResult? = null)

    /** What a submission runs and how its result is keyed, captured and stored. */
    private class Plan(
        val resultId: String,
        val kind: ResultKind,
        val request: JsonElement,
        val reportRequest: ReportRequest?,
        val traceName: String?,
        val wantsDatabase: Boolean,
        val capturesOutput: Boolean,
        val identity: String?,
        val replications: Int?,
        val start: (Launch) -> JobHandleView<RunEvent, RunResult>,
    )

    /** Where a starting job sends its output and trace, and the stored run it tops up, if any. */
    private class Launch(val captureDir: Path?, val traceFile: Path?, val topUp: TopUp?)

    /** A stored shorter run to extend: its result, read at submission, and its replication count. */
    private class TopUp(val base: RunResultDto.Completed, val reuseN: Int)

    /**
     * Submits [work] and returns at once: [RunSubmitOutcome.AlreadyCached] when its result is stored and servable
     * (and [useCache] allows it), [RunSubmitOutcome.Started] when a job produces it (a new job, or a running
     * identical one, `joined`), [RunSubmitOutcome.AtCapacity] when the job manager refuses it, and
     * [RunSubmitOutcome.Failed] when the work cannot be started, which includes a closed service ([isClosed]).
     */
    fun submit(work: RunWork, useCache: Boolean): RunSubmitOutcome {
        if (closed) return RunSubmitOutcome.Failed("the run service is closed", null)
        val plan = try {
            plan(work, useCache)
        } catch (e: Exception) {
            return RunSubmitOutcome.Failed(e.message ?: "the work could not be planned", e)
        }
        synchronized(submitLock) {
            if (closed) return RunSubmitOutcome.Failed("the run service is closed", null)
            pruneFinished()
            val running = inFlight[plan.resultId]
            if (useCache) {
                if (running != null) {
                    return RunSubmitOutcome.Started(running.jobId, plan.resultId, running.reusedReplications, joined = true)
                }
                if (servable(plan)) return RunSubmitOutcome.AlreadyCached(plan.resultId)
            }
            // Read now and held with the job, so the base cannot be evicted before the combine.
            val topUp = plan.identity?.let { identity -> planTopUp(identity, plan.replications!!) }
            val entry = InFlight(UUID.randomUUID().toString(), topUp?.reuseN, predecessor = running)
            val job = RunLifecycleJob(
                jobId = entry.jobId,
                scope = scope,
                // Started at once, a failure to start reaches the submitter and no job ends, so begin stores it;
                // started after a predecessor, the job ends failed and its finishing step stores it.
                start = { begin(plan, topUp, entry, storesStartFailure = running == null) },
                finish = { outcome -> finish(plan, entry, topUp, outcome) },
            )
            inFlight[plan.resultId] = entry
            try {
                runJobs.register {
                    if (running == null) job.startNow() else job.startAfter(running.done)
                    job
                }
            } catch (e: Throwable) {
                // Nothing was begun: the capacity check refuses before the job starts, and a job that fails to
                // start abandons what it began.
                if (running != null && !running.done.isCompleted) inFlight[plan.resultId] = running
                else inFlight.remove(plan.resultId, entry)
                return if (e is JobAtCapacityException) RunSubmitOutcome.AtCapacity(e.limit)
                else RunSubmitOutcome.Failed(e.message ?: "the run could not be started", e)
            }
            return RunSubmitOutcome.Started(entry.jobId, plan.resultId, topUp?.reuseN, joined = false)
        }
    }

    /**
     * Submits [work] and waits for its result: the stored result when it is servable, else the result of the job
     * that produces it. [RunCompletion.AtCapacity] and [RunCompletion.Failed] report a submission that did not run.
     */
    suspend fun run(work: RunWork, useCache: Boolean): RunCompletion =
        when (val submitted = submit(work, useCache)) {
            is RunSubmitOutcome.AlreadyCached -> resultStore.get(submitted.resultId)
                ?.let { RunCompletion.Ready(CachedResult(it, fromCache = true)) }
                ?: RunCompletion.Failed("the stored result ${submitted.resultId} could not be read")
            is RunSubmitOutcome.Started -> {
                runJobs.result(submitted.jobId)
                finishedResult(submitted.jobId)?.let { RunCompletion.Ready(it) }
                    ?: RunCompletion.Failed("the result of job ${submitted.jobId} could not be stored")
            }
            is RunSubmitOutcome.AtCapacity -> RunCompletion.AtCapacity(submitted.limit)
            is RunSubmitOutcome.Failed -> RunCompletion.Failed(submitted.message, submitted.cause)
            is RunSubmitOutcome.Invalid -> RunCompletion.Invalid(submitted.validation)
        }

    // ----- documents given as text -----

    /** The run document in [text], or why it does not read. */
    fun decodeRunDocument(text: String): Decoded<RunConfiguration> = RunConfigurationDocuments.decode(text)

    /** The optimization document in [text], or why it does not read. */
    fun decodeOptimizationDocument(text: String): Decoded<OptimizationRunConfiguration> =
        OptimizationRunConfigurationDocuments.decode(text)

    /** The experiment document in [text], or why it does not read. */
    fun decodeExperimentDocument(text: String): Decoded<ExperimentConfiguration> =
        ExperimentConfigurationDocuments.decode(text)

    /**
     * The run document in [text] validated against the models this server provides: [Decoded.Invalid] when the text
     * does not read, otherwise the whole validation result, warnings included.
     */
    fun validateRunDocument(text: String): Decoded<ValidationResult> =
        decodeRunDocument(text).map { runService.validateRunConfig(it) }

    /** The optimization document in [text] validated, as [validateRunDocument] describes. */
    fun validateOptimizationDocument(text: String): Decoded<ValidationResult> =
        decodeOptimizationDocument(text).map { runService.validateOptimizationConfig(it) }

    /** The experiment document in [text] validated against the model it names, as [validateRunDocument] describes. */
    fun validateExperimentDocument(text: String): Decoded<ValidationResult> =
        decodeExperimentDocument(text).map { validateExperiment(it) }

    /**
     * [config] checked against the model it names. A model no loaded bundle provides, or a reference other than by
     * provider id, is an error at `modelReference` with code `unknownModel`.
     */
    fun validateExperiment(config: ExperimentConfiguration): ValidationResult {
        val providerId = (config.modelReference as? ModelReference.ByProviderId)?.providerId
        val descriptor = providerId?.let { registry.descriptorForModelId(it) }
            ?: return ValidationResult(
                errors = listOf(
                    FieldError(
                        "modelReference",
                        if (providerId == null) "an experiment names its model by provider id (byProviderId)"
                        else "no loaded bundle provides the model '$providerId'",
                        ValidationSeverity.ERROR,
                        UNKNOWN_MODEL,
                    )
                )
            )
        return ExperimentConfigurationValidator.validate(config, descriptor)
    }

    /** Submits the run document in [text], as [submit] does, after it reads and validates; else [RunSubmitOutcome.Invalid]. */
    fun submitRunDocument(text: String, useCache: Boolean): RunSubmitOutcome =
        checked(decodeRunDocument(text), runService::validateRunConfig) { submit(RunWork.Run(it), useCache) }

    /** Submits the optimization document in [text], as [submitRunDocument] describes. */
    fun submitOptimizationDocument(text: String, useCache: Boolean): RunSubmitOutcome =
        checked(decodeOptimizationDocument(text), runService::validateOptimizationConfig) {
            submit(RunWork.Optimization(it), useCache)
        }

    /** Submits the experiment document in [text], as [submitRunDocument] describes. */
    fun submitExperimentDocument(text: String, useCache: Boolean): RunSubmitOutcome =
        checked(decodeExperimentDocument(text), ::validateExperiment) { submit(RunWork.ExperimentDocument(it), useCache) }

    /** Runs the optimization document in [text] and waits, as [run] does, or [RunCompletion.Invalid]. */
    suspend fun runOptimizationDocument(text: String, useCache: Boolean): RunCompletion =
        when (val outcome = decodeOptimizationDocument(text).validatedBy(runService::validateOptimizationConfig)) {
            is Decoded.Invalid -> RunCompletion.Invalid(outcome.validation)
            is Decoded.Document -> run(RunWork.Optimization(outcome.value), useCache)
        }

    /** Runs the experiment document in [text] and waits, as [run] does, or [RunCompletion.Invalid]. */
    suspend fun runExperimentDocument(text: String, useCache: Boolean): RunCompletion =
        when (val outcome = decodeExperimentDocument(text).validatedBy(::validateExperiment)) {
            is Decoded.Invalid -> RunCompletion.Invalid(outcome.validation)
            is Decoded.Document -> run(RunWork.ExperimentDocument(outcome.value), useCache)
        }

    private fun <T> checked(
        decoded: Decoded<T>,
        check: (T) -> ValidationResult,
        submitValid: (T) -> RunSubmitOutcome,
    ): RunSubmitOutcome = when (val outcome = decoded.validatedBy(check)) {
        is Decoded.Invalid -> RunSubmitOutcome.Invalid(outcome.validation)
        is Decoded.Document -> submitValid(outcome.value)
    }

    /** The live job status, or null if there is no live job with that id. */
    fun runStatus(jobId: String): JobStatus? = runJobs.status(jobId)

    /**
     * A non-blocking snapshot of a run's journaled events from [fromOffset], or null when the id is
     * unknown. A cached/content-key id (already completed, no live journal) yields an empty terminal
     * snapshot.
     */
    fun eventsSnapshot(jobId: String, fromOffset: Int): EventsSnapshot? {
        val from = fromOffset.coerceAtLeast(0)
        val events = runJobs.eventsNow(jobId, from)
            ?: return if (resultStore.get(jobId) != null) {
                EventsSnapshot(jobId, from, from, JobStatus.TERMINAL.name, emptyList())
            } else {
                null
            }
        return EventsSnapshot(jobId, from, from + events.size, runJobs.status(jobId)?.name ?: "UNKNOWN", events)
    }

    /**
     * A finished job's stored result, or [RunResultOutcome.Running] while it is in flight. A content-key id
     * resolves straight from the store.
     */
    fun getRunResult(jobId: String): RunResultOutcome {
        val liveStatus = runJobs.status(jobId)
        if (liveStatus != null) {
            if (liveStatus != JobStatus.TERMINAL) return RunResultOutcome.Running(liveStatus.name)
            return finishedResult(jobId)?.let { RunResultOutcome.Ready(it) } ?: RunResultOutcome.Unavailable
        }
        val stored = resultStore.get(jobId) ?: return RunResultOutcome.Unknown
        return RunResultOutcome.Ready(CachedResult(stored, fromCache = true))
    }

    /** Request cancellation; [RunCancelOutcome.NotRunning] (not an error) for an unknown/terminal job. */
    fun cancelRun(jobId: String, reason: String): RunCancelOutcome {
        val status = runJobs.status(jobId)
        if (status != JobStatus.RUNNING) {
            val why = if (status == JobStatus.TERMINAL) "already finished" else "unknown or evicted"
            return RunCancelOutcome.NotRunning(why)
        }
        runJobs.cancel(jobId, reason)
        return RunCancelOutcome.Cancelled
    }

    companion object {
        /** The code of an experiment document naming a model no loaded bundle provides. */
        const val UNKNOWN_MODEL = "unknownModel"

        /**
         * The job manager for this service's jobs: it reads each job's events up to the event that ends the run, so
         * a journal keeps every event the buffers hold.
         */
        fun jobManager(scope: CoroutineScope, maxConcurrent: Int): JobManager<RunEvent, RunResult> =
            JobManager(scope, maxConcurrent, isTerminal = ::endsRun)
    }

    /** Stops the jobs' relays and finishing steps; the run service and job manager belong to the caller. */
    override fun close() {
        synchronized(submitLock) { closed = true }
        scope.cancel()
    }

    @Volatile
    private var closed = false

    /** True once [close] has been called; a closed service starts no work. */
    val isClosed: Boolean get() = closed

    // ----- planning -----

    private fun plan(work: RunWork, useCache: Boolean): Plan = when (work) {
        is RunWork.Run -> {
            val config = work.config
            val salt = CacheVersion.forRun(registry, config)
            val reportRequest = reportRequestFor(config.outputConfig)
            // The file name the request chose; the job writes the trace under that name in the result's artifacts.
            val traceName = config.tracingConfig.animationTraceFile?.let { Path.of(it).fileName.toString() }
            val wantsDatabase = config.outputConfig.enableKSLDatabase
            val captures = reportRequest != null || wantsDatabase || traceName != null
            val replications = IncrementalRunCache.replications(config)
            val identity = if (useCache && replications != null && !captures && IncrementalRunCache.eligible(config)) {
                IncrementalRunCache.runIdentity(config, salt)
            } else {
                null
            }
            Plan(
                resultId = ResultKeys.forRunConfig(config, salt),
                kind = ResultKind.RUN,
                request = json.parseToJsonElement(RunConfigurationJson.encode(config)),
                reportRequest = reportRequest,
                traceName = traceName,
                wantsDatabase = wantsDatabase,
                capturesOutput = captures,
                identity = identity,
                replications = replications,
            ) { launch ->
                var runConfig = launch.topUp?.let { IncrementalRunCache.topUpConfig(config, it.reuseN) } ?: config
                launch.captureDir?.let { dir ->
                    runConfig = runConfig.copy(outputConfig = runConfig.outputConfig.copy(outputDirectory = dir.toString()))
                }
                launch.traceFile?.let { file ->
                    runConfig = runConfig.copy(tracingConfig = runConfig.tracingConfig.copy(animationTraceFile = file.toString()))
                }
                runService.submitRunConfig(runConfig)
            }
        }
        is RunWork.Optimization -> Plan(
            resultId = ResultKeys.forOptimizationConfig(work.config, CacheVersion.forOptimization(registry, work.config)),
            kind = ResultKind.OPTIMIZATION,
            request = json.parseToJsonElement(OptimizationRunConfigurationJson.encode(work.config)),
            reportRequest = null,
            traceName = null,
            wantsDatabase = false,
            capturesOutput = false,
            identity = null,
            replications = null,
        ) { runService.submitOptimizationConfig(work.config) }
        is RunWork.ExperimentDocument -> {
            val wantsDatabase = work.config.outputConfig.enableKSLDatabase
            Plan(
                resultId = ExperimentDocuments.key(work.config, CacheVersion.forExperiment(registry, work.config)),
                kind = ResultKind.BATCH,
                request = json.parseToJsonElement(ExperimentConfigurationJson.encode(work.config)),
                reportRequest = null,
                traceName = null,
                wantsDatabase = wantsDatabase,
                capturesOutput = wantsDatabase,
                identity = null,
                replications = null,
            ) { launch -> runService.submitExperimentConfig(work.config, launch.captureDir) }
        }
        is RunWork.Experiment -> {
            // No document backs the flattened experiment, so it keys on a canonical request: the model, the
            // replications, the database flag when set, and the factors in name order.
            val request = buildJsonObject {
                put("modelId", work.modelId)
                work.numRepsPerDesignPoint?.let { put("numRepsPerDesignPoint", it) }
                if (work.enableKSLDatabase) put("enableKSLDatabase", true)
                putJsonArray("factors") {
                    work.factors.sortedBy { it.name }
                        .forEach { add(json.encodeToJsonElement(ExperimentFactorSpec.serializer(), it)) }
                }
            }
            Plan(
                resultId = ResultStore.sha256("${registry.versionSaltFor(listOf(work.modelId))}|experiment:$request"),
                kind = ResultKind.BATCH,
                request = request,
                reportRequest = null,
                traceName = null,
                wantsDatabase = work.enableKSLDatabase,
                capturesOutput = work.enableKSLDatabase,
                identity = null,
                replications = null,
            ) { launch ->
                runService.submitExperiment(work.modelId, work.factors, work.numRepsPerDesignPoint, launch.captureDir)
            }
        }
    }

    /** Whether the stored result for [plan] is a success that holds every capture the request asked for. */
    private fun servable(plan: Plan): Boolean {
        val stored = resultStore.get(plan.resultId) ?: return false
        if (!stored.holdsServableResult()) return false
        if (plan.wantsDatabase && resultDatabases.locate(artifactStore.outputDirFor(plan.resultId)) == null) return false
        if (plan.traceName != null && artifactStore.resolve(plan.resultId, plan.traceName) == null) return false
        return true
    }

    /** The largest stored shorter run (with sufficient statistics) to extend, or null. */
    private fun planTopUp(identity: String, target: Int): TopUp? {
        val best = resultStore.familyMembers(identity).filterKeys { it < target }.maxByOrNull { it.key } ?: return null
        val dto = resultStore.get(best.value)?.payload
            ?.let { runCatching { json.decodeFromJsonElement(RunResultDto.serializer(), it) }.getOrNull() }
        val usable = dto is RunResultDto.Completed && dto.responses.all { it.sum != null && it.deviationSumOfSquares != null }
        return if (usable) TopUp(dto as RunResultDto.Completed, best.key) else null
    }

    // ----- the job -----

    /**
     * The job's start: begins the result in both stores under the current workspace, clears what an earlier
     * attempt left in its folders, and starts the run with its output and trace sent to those folders. When the run
     * cannot start and [storesStartFailure] is set, the failure is stored if a result was stored (its folders were
     * just cleared), else the result is abandoned in both stores.
     */
    private fun begin(plan: Plan, topUp: TopUp?, entry: InFlight, storesStartFailure: Boolean): JobHandleView<RunEvent, RunResult> {
        val id = plan.resultId
        resultStore.beginRun(id)
        artifactStore.beginRun(id)
        entry.began = true
        try {
            artifactStore.clearRun(id)
            val launch = Launch(
                captureDir = if (plan.capturesOutput) artifactStore.outputDirFor(id) else null,
                traceFile = plan.traceName?.let { artifactStore.dirFor(id).resolve(it) },
                topUp = topUp,
            )
            return plan.start(launch)
        } catch (e: Throwable) {
            if (!storesStartFailure) throw e
            if (resultStore.get(id) != null) {
                // This attempt cleared the stored result's folders, so the stored result no longer matches them:
                // store why the attempt could not start in its place.
                val failed = RunResultDto.Failed(e::class.simpleName ?: "Error", e.message ?: "the run could not be started")
                runCatching { resultStore.put(storedResult(plan, failed)) }
            } else {
                resultStore.abandonRun(id)
                artifactStore.abandonRun(id)
            }
            throw e
        }
    }

    /**
     * The job's end: combines a top-up, renders the requested reports, stores the result under its kind (a failure
     * too, replacing what was stored: the attempt cleared its folders), indexes a single run's family, describes the folder, and releases the result
     * for the next request.
     */
    private fun finish(plan: Plan, entry: InFlight, topUp: TopUp?, outcome: RunResult) {
        val id = plan.resultId
        try {
            val dto = outcome.toDto()
            if (!entry.began) {
                // Cancelled while it waited: it cleared nothing and ran nothing, so the result is not its to store.
                val own = StoredResult(id, plan.kind, Clock.System.now(), plan.request, json.encodeToJsonElement(RunResultDto.serializer(), dto))
                finished[entry.jobId] = Finished(id, 0, unstored = own)
                return
            }
            val combined = topUp != null && dto is RunResultDto.Completed
            val full = if (combined) IncrementalCombine.completed(topUp!!.base, dto as RunResultDto.Completed) else dto
            val reportRequest = plan.reportRequest
            if (reportRequest != null && plan.capturesOutput) {
                runCatching { reportArtifacts.materialize(artifactStore.dirFor(id), artifactStore.outputDirFor(id), reportRequest) }
            }
            // Identical requests never run at once (they join or wait), so this attempt's result is the latest
            // and the folders hold only its files: store it, a failure included.
            val kept = resultStore.put(storedResult(plan, full))
            if (full is RunResultDto.Completed && plan.identity != null) {
                resultStore.indexFamily(plan.identity, plan.replications!!, id)
            }
            if (plan.capturesOutput) writeMeta(kept)
            val reused = if (combined) topUp!!.reuseN else 0
            finished[entry.jobId] = Finished(kept.resultId, reused)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // The job still ends; its caller is told the result could not be stored.
            logger.error(e) { "run lifecycle: the result of job ${entry.jobId} for $id could not be stored" }
        } finally {
            release(id, entry)
        }
    }

    /**
     * Releases [entry]'s hold on result [id]. A job that never began hands the result back to the job it waited
     * for, while that one runs: it becomes the in-flight job again, and requests waiting on this job wait for it.
     */
    private fun release(id: String, entry: InFlight) {
        synchronized(submitLock) {
            val predecessor = entry.predecessor
            if (!entry.began && predecessor != null && !predecessor.done.isCompleted) {
                inFlight.replace(id, entry, predecessor)
                predecessor.done.invokeOnCompletion { entry.done.complete(Unit) }
            } else {
                inFlight.remove(id, entry)
                entry.done.complete(Unit)
            }
        }
    }

    private fun storedResult(plan: Plan, dto: RunResultDto): StoredResult = StoredResult(
        resultId = plan.resultId,
        kind = plan.kind,
        createdAt = Clock.System.now(),
        request = plan.request,
        payload = json.encodeToJsonElement(RunResultDto.serializer(), dto.withArtifacts(artifactStore.list(plan.resultId))),
    )

    /**
     * Writes `meta.json` into the result's folder so the content-hash folder describes itself to someone browsing
     * the file system: the result id, kind, model, experiment, completion time and ending status. Best-effort.
     */
    private fun writeMeta(stored: StoredResult) {
        runCatching {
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

    /** The stored result a finished job produced, or null when it stored none. */
    private fun finishedResult(jobId: String): CachedResult? {
        val done = finished[jobId] ?: return null
        val stored = done.unstored ?: resultStore.get(done.resultId) ?: return null
        return CachedResult(stored, fromCache = false, reusedReplications = done.reusedReplications)
    }

    /** Forgets what finished jobs stored once the job manager has forgotten the jobs. */
    private fun pruneFinished() {
        finished.keys.removeIf { runJobs.status(it) == null }
    }

    /**
     * The reports to render for a run, from its capture toggles: a Welch report when Welch analysis is captured
     * and a trace report when response tracing is, in the formats `outputConfig.reports` names (HTML when it names
     * none); null when neither is captured.
     *
     * `reports` is a set of formats, not of report kinds: naming a format does not make a report exist. A run that
     * captures neither Welch analysis nor a response trace has nothing to render in any format.
     */
    private fun reportRequestFor(outputConfig: OutputConfig): ReportRequest? {
        val formats = outputConfig.reports.map { it.name }.ifEmpty { listOf("HTML") }
        val request = ReportRequest(
            welch = if (outputConfig.enableWelchAnalysis) WelchReport(formats = formats) else null,
            trace = if (outputConfig.enableResponseTrace) TraceReport(formats = formats) else null,
        )
        return if (request.isEmpty) null else request
    }
}
