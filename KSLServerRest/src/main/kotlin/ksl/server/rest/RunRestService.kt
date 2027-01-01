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

import io.ktor.server.request.path
import io.ktor.server.sse.SSE
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ksl.app.config.RunConfigurationJson
import ksl.app.config.experiment.ExperimentConfiguration
import ksl.app.config.experiment.ExperimentConfigurationJson
import ksl.app.session.RunEvent
import ksl.service.capability.run.ExperimentDocuments
import ksl.service.capability.run.ExperimentFactorSpec
import ksl.service.capability.run.RunInputs
import ksl.service.capability.run.RunService
import ksl.service.capability.run.RunTemplates
import ksl.service.capability.run.RunWork
import ksl.service.job.JobAtCapacityException
import ksl.service.job.JobManager
import ksl.service.preview.DocumentPreview
import ksl.service.store.ResultStore

// The runs and experiments operations of the REST service, with the helpers only they use.

/** A ready-to-edit RunConfiguration scaffold document (JSON), or null if unknown. */
fun KslRestService.runTemplateDocument(bundleId: String, modelId: String): String? {
    val descriptor = registry.describeModel(bundleId, modelId) ?: return null
    return RunConfigurationJson.encode(RunTemplates.runDocument(descriptor, modelId))
}

/** Validates a RunConfiguration document; throws [InvalidDocumentException] if it does not read. */
fun KslRestService.validateRunDocument(documentText: String): ValidationReport =
    runApp.validateRunDocument(documentText).orThrow().toReport()

/**
 * Registers a single run; returns its job id. [inputs] (the keys
 * `describe_model` advertises) are routed to control / RV overrides via
 * [RunInputs]. Throws [IllegalArgumentException] on an unknown input key and
 * [ksl.service.job.JobAtCapacityException] at capacity.
 */
fun KslRestService.submitRun(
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
 * Registers a designed-experiment run in the same run JobManager. No
 * serializable document backs an experiment, so it keys on a canonical
 * request (model + rep count + name-sorted factors). Result/progress flow
 * through the `/runs/{id}/...` endpoints.
 */
fun KslRestService.submitExperiment(
    modelId: String,
    factors: List<ExperimentFactorSpec>,
    numRepsPerDesignPoint: Int?,
): RunSubmission {
    return accept(RunWork.Experiment(modelId, factors, numRepsPerDesignPoint))
}

// ----- experiment documents -----

/** A ready-to-edit ExperimentConfiguration scaffold (JSON), or null if the model is unknown. */
fun KslRestService.experimentTemplateDocument(bundleId: String, modelId: String): String? {
    val descriptor = registry.describeModel(bundleId, modelId) ?: return null
    // template() throws IllegalArgumentException for < 2 numeric controls (→ 400).
    return ExperimentConfigurationJson.encode(ExperimentDocuments.template(descriptor, modelId))
}

/**
 * Validates an ExperimentConfiguration document against the model it names; throws [InvalidDocumentException]
 * if it does not read. An unknown model is an error of the report.
 */
fun KslRestService.validateExperimentDocument(documentText: String): ValidationReport =
    runApp.validateExperimentDocument(documentText).orThrow().toReport()

/** Document-centric experiment submit (job-shaped; result/progress via `/runs/{id}/...`). */
fun KslRestService.submitExperimentDocument(documentText: String): RunSubmission =
    accepted(runApp.submitExperimentDocument(documentText, useCache = true))

// ----- preview: canonical echo + workload/cost -----

/** Canonical RunConfiguration + workload; throws [InvalidDocumentException] if it does not read. */
fun KslRestService.previewRunDocument(documentText: String): JsonObject = DocumentPreview.run(documentText).orThrow()

/** Canonical ExperimentConfiguration + its design-point/replication count. */
fun KslRestService.previewExperimentDocument(documentText: String): JsonObject = DocumentPreview.experiment(documentText).orThrow()

/** Replayable event flow for SSE (from offset 0; completes when the run ends). */
fun KslRestService.runEvents(jobId: String): Flow<RunEvent>? = runJobs.events(jobId)

fun KslRestService.cancelRun(jobId: String, reason: String) {
    runApp.cancelRun(jobId, reason)
}

/** One run event as a small JSON object for an SSE `data:` payload. */
fun KslRestService.runEventJson(event: RunEvent): JsonObject = buildJsonObject {
    put("type", event::class.simpleName ?: "RunEvent")
    put("detail", event.toString())
}

// ----- fits (awaited; ResultStore-backed for caching + projection) -----
