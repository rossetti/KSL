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

import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.routing.get
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import ksl.app.document.Decoded
import ksl.service.capability.fit.FitService
import ksl.service.capability.report.ReportArtifactService
import ksl.service.capability.results.ResultReadService
import ksl.service.capability.run.BundleRegistry
import ksl.service.capability.run.RunApplicationService
import ksl.service.capability.run.RunResultOutcome
import ksl.service.capability.run.RunService
import ksl.service.capability.run.RunSubmitOutcome
import ksl.service.capability.run.RunWork
import ksl.service.capability.run.dto.RunResultDto
import ksl.service.job.JobAtCapacityException
import ksl.service.job.JobManager
import ksl.service.job.JobStatus
import ksl.service.store.ArtifactStore
import ksl.service.store.ResultStore

/**
 * The transport-agnostic application service behind the REST routes: it holds
 * the run capability's [RunService] + [JobManager] (so runs stream through the
 * replayable journal) and the [FitService], over a shared [BundleRegistry]. The
 * Ktor module ([kslRestModule]) is a thin serialization layer over this.
 */
class KslRestService(
    internal val registry: BundleRegistry,
    maxConcurrentJobs: Int = Runtime.getRuntime().availableProcessors(),
    internal val resultStore: ResultStore = ResultStore(),
    internal val artifactStore: ArtifactStore = ArtifactStore(),
    runDeadline: kotlin.time.Duration? = null,
) : AutoCloseable {

    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val runService = RunService.fromRegistry(registry, runDeadline = runDeadline)
    internal val runJobs = RunApplicationService.jobManager(scope, maxConcurrentJobs)
    internal val fitService = FitService()
    internal val modaService = ksl.service.capability.moda.ModaService()
    internal val modaJobs = JobManager<ksl.app.moda.ModaEvent, ksl.app.moda.ModaStudyOutcome>(
        scope, maxConcurrentJobs
    )
    internal val reportArtifacts = ReportArtifactService()
    internal val json = Json {
        encodeDefaults = true
        allowSpecialFloatingPointValues = true // ControlData bounds can be ±∞
    }

    // The one run lifecycle: every run, optimization and experiment route submits through it.
    internal val runApp = RunApplicationService(registry, runService, runJobs, resultStore, artifactStore, reportArtifacts, json)

    internal val results = ResultReadService(resultStore, artifactStore, json = json)

    override fun close() {
        modaService.close()
        fitService.close()
        runApp.close()
        runService.close()
        scope.cancel()
    }
}

fun KslRestService.modelExists(bundleId: String, modelId: String): Boolean =
    registry.listModels(bundleId).any { it == modelId }

/** The document [this] read, or an [InvalidDocumentException] carrying why it did not. */
internal fun <T> Decoded<T>.orThrow(): T = when (this) {
    is Decoded.Invalid -> throw InvalidDocumentException(validation.toReport())
    is Decoded.Document -> value
}

// ----- runs (job-shaped) -----

/**
 * Submits [work] through the run lifecycle, cache-aware: a servable stored result comes back as a terminal
 * cached id (the `jobId` is the result id, which [runStatus] and [runResult] resolve from the store);
 * otherwise a job produces the result, joining an identical running request when there is one.
 *
 * @throws JobAtCapacityException at capacity
 * @throws IllegalArgumentException when the work cannot be started for a reason in the request
 */
internal fun KslRestService.accept(work: RunWork): RunSubmission = accepted(runApp.submit(work, useCache = true))

internal fun accepted(outcome: RunSubmitOutcome): RunSubmission = when (outcome) {
    is RunSubmitOutcome.AlreadyCached ->
        RunSubmission(resultId = outcome.resultId, cached = true, jobId = outcome.resultId, status = JobStatus.TERMINAL)
    is RunSubmitOutcome.Started -> RunSubmission(
        resultId = outcome.resultId, cached = false, jobId = outcome.jobId, status = JobStatus.RUNNING,
        reusedReplications = outcome.reusedReplications ?: 0,
    )
    is RunSubmitOutcome.AtCapacity -> throw JobAtCapacityException(outcome.limit)
    is RunSubmitOutcome.Failed -> throw outcome.cause ?: IllegalStateException(outcome.message)
    is RunSubmitOutcome.Invalid -> throw InvalidDocumentException(outcome.validation.toReport())
}

/**
 * Document-centric submit: reads, validates, and runs a complete
 * [ksl.app.config.RunConfiguration] document. Throws [InvalidDocumentException]
 * when the document does not read or does not validate (→ 400 with the report).
 */
fun KslRestService.submitRunDocument(documentText: String): RunSubmission =
    accepted(runApp.submitRunDocument(documentText, useCache = true))

/** Live job status, or TERMINAL for a content-key id already retained in the store. */
fun KslRestService.runStatus(jobId: String): JobStatus? =
    runApp.runStatus(jobId) ?: if (resultStore.get(jobId) != null) JobStatus.TERMINAL else null

/**
 * The terminal result as stored: a finished job's result, or the stored result for a content-key id; null
 * while the job runs, for an unknown id, or when a finished job could not store its result. The run lifecycle
 * stores a job's result when the job ends, so this only reads.
 */
fun KslRestService.runResult(jobId: String): RunResultDto? = when (val outcome = runApp.getRunResult(jobId)) {
    is RunResultOutcome.Ready -> json.decodeFromJsonElement(RunResultDto.serializer(), outcome.cached.stored.payload)
    else -> null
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
