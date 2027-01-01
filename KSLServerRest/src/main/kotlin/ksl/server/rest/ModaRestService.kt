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
import io.ktor.server.application.call
import io.ktor.server.request.path
import io.ktor.server.sse.SSE
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import ksl.app.moda.toDTO
import ksl.app.validation.ValidationResult
import ksl.service.job.JobAtCapacityException
import ksl.service.job.JobStatus

// The multi-objective decision studies operations of the REST service, with the helpers only they use.

/**
 * The value functions a study may name, so a caller can find out what is on
 * offer rather than guessing and being told afterwards that it guessed wrong.
 */
fun KslRestService.modaValueFunctions(): JsonElement = buildJsonObject {
    putJsonArray("valueFunctionIds") {
        ksl.app.moda.ValueFunctionRegistry.Default.availableIds.forEach { add(it) }
    }
}

/**
 * Checks a study document without running it, reporting everything wrong or
 * worth remarking on. Answered directly rather than as a job, because
 * checking is quick and produces nothing that needs keeping.
 *
 * @throws InvalidDocumentException if the document cannot be read at all
 */
fun KslRestService.checkModaDocument(documentText: String): JsonObject {
    val document = modaService.decode(documentText).orThrow()
    val report = validationJson(modaService.check(document))
    return buildJsonObject {
        put("name", document.name)
        report.forEach { (key, value) -> put(key, value) }
    }
}

/**
 * Submits a study document to be run, returning the id to follow it by.
 *
 * A study that does not read or does not pass its checks never becomes a job.
 *
 * @throws InvalidDocumentException if the document does not read or does not pass its checks
 * @throws ksl.service.job.JobAtCapacityException if too many jobs are running
 */
fun KslRestService.submitModaDocument(documentText: String): ModaSubmission {
    val document = modaService.checkDocument(documentText).orThrow()
    val record = modaJobs.register { modaService.submit(document) }
    return ModaSubmission(record.jobId, record.status.name)
}

/** Replayable event flow for SSE, from the beginning; completes when the study ends. */
fun KslRestService.modaEvents(jobId: String): Flow<ksl.app.moda.ModaEvent>? = modaJobs.events(jobId)

/** Live study status, or null when no such study is known. */
fun KslRestService.modaStatus(jobId: String): JobStatus? = modaJobs.status(jobId)

/**
 * How a study ended, as JSON. Only call once [modaStatus] is TERMINAL.
 *
 * A study that was refused and one that broke are reported differently,
 * because they call for different things: one is a document to correct and
 * the other a fault to report.
 */
suspend fun KslRestService.modaResult(jobId: String): JsonObject? {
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
                put("validation", validationJson(run.validation))
            }
            is ksl.app.moda.ModaRunResult.Invalid -> buildJsonObject {
                put("studyId", outcome.studyId)
                put("outcome", "REFUSED")
                put("validation", validationJson(run.validation))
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

fun KslRestService.cancelModa(jobId: String, reason: String) = modaJobs.cancel(jobId, reason)

/** One study event as a small JSON object for an SSE `data:` payload. */
fun KslRestService.modaEventJson(event: ksl.app.moda.ModaEvent): JsonObject = buildJsonObject {
    put("type", event::class.simpleName ?: "ModaEvent")
    put("studyId", event.studyId)
    put("detail", event.toString())
}

/** A validation result as the validate routes return it: valid, errors and warnings, each a path, message and code. */
private fun KslRestService.validationJson(validation: ValidationResult): JsonObject =
    json.encodeToJsonElement(ValidationReport.serializer(), validation.toReport()).jsonObject
