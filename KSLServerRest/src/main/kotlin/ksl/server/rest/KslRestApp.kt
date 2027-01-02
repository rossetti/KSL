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

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.path
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import ksl.app.config.optimization.OptimizationInputSpec
import ksl.app.document.Decoded
import ksl.app.validation.ValidationResult
import ksl.service.capability.run.ExperimentFactorSpec
import ksl.service.config.ServerAuth
import ksl.service.document.RequestBodies
import ksl.service.capability.run.OptimizationAlgorithms


/** `POST /runs` body. */
/** Body of `POST /results/{id}/database/compare` and `.../compare/report` — the
 *  MCB analysis request. [formats] and [direction] apply only to the report variant;
 *  [direction] is BOTH (the default), MAX (larger is better) or MIN (smaller is better). */
@Serializable
data class CompareRequest(
    val response: String,
    val experiments: List<String>? = null,
    val delta: Double? = null,
    val level: Double? = null,
    val formats: List<String>? = null,
    val direction: String? = null,
)

/** Body of `POST /results/{id}/database/export` — `format` is "CSV" or "EXCEL". */
@Serializable
data class ExportRequest(val format: String = "CSV")

/** Body of `POST /results/{id}/database/experiments/{exp}/report` — all optional. */
@Serializable
data class SummaryReportRequest(
    val level: Double? = null,
    val showPlots: Boolean? = null,
    val formats: List<String>? = null,
)

/** Response of `GET /results/{id}/database/views` — the available statistical view names. */
@Serializable
data class ViewsResponse(val views: List<String>)

@Serializable
data class RunRequest(
    val bundleId: String,
    val modelId: String,
    val numberOfReplications: Int? = null,
    val lengthOfReplication: Double? = null,
    /** Model inputs as `inputKey -> value` (keys from `describe_model`'s input schema). */
    val inputs: Map<String, Double> = emptyMap(),
    /**
     * Optional (default 0). Independent random-realization selector: 0 is the standard run,
     * and each different value reuses a non-overlapping block of random substreams, so distinct
     * values give independent yet reproducible results. Identical requests reproduce by design.
     */
    val replicationSet: Int? = null,
    /** Optional. Run with antithetic variates (variance reduction). */
    val antithetic: Boolean? = null,
)

/** `POST /fits` body. */
@Serializable
data class FitRequest(
    val data: List<Double>,
    val name: String = "dataset",
    val kind: String = "CONTINUOUS",
)

/** `POST /optimizations` body. */
@Serializable
data class OptimizationRequest(
    val bundleId: String,
    val modelId: String,
    val objectiveResponse: String,
    val inputs: List<OptimizationInputSpec>,
    val maxIterations: Int = 20,
    val replicationsPerEvaluation: Int = 10,
    val maximize: Boolean = false,
    /** The algorithm's label, as a document's solver `type` names it. */
    val algorithm: String = OptimizationAlgorithms.DEFAULT_LABEL,
)

/** `POST /experiments` body. */
@Serializable
data class ExperimentRequest(
    val bundleId: String,
    val modelId: String,
    val factors: List<ExperimentFactorSpec>,
    val numRepsPerDesignPoint: Int? = null,
)

/**
 * Returned by `POST /runs`, `/optimizations`, `/experiments`, and the
 * `*-configs` endpoints. [resultId] is the content-addressed id the result is
 * (or will be) retained under — fetch projections at `/results/{resultId}`.
 * [cached] is true when an identical request was already retained (no run); the
 * [jobId] then equals [resultId] and `/runs/{jobId}/result` serves it immediately.
 */
@Serializable
data class JobAccepted(
    val jobId: String,
    val status: String,
    val resultId: String = "",
    val cached: Boolean = false,
    val reusedReplications: Int = 0,
)

internal fun RunSubmission.toAccepted(): JobAccepted = JobAccepted(jobId, status.name, resultId, cached, reusedReplications)

internal fun RunSubmission.httpStatus(): HttpStatusCode =
    if (cached) HttpStatusCode.OK else HttpStatusCode.Accepted

/** A bare status marker (e.g. a run still in flight). */
@Serializable
data class StatusResponse(val status: String)

/** Compact card returned by `POST /fit-configs`: the retained result id plus a headline. */
@Serializable
data class FitCard(
    val resultId: String,
    val cached: Boolean,
    val datasetName: String? = null,
    val recommended: String? = null,
    val fitCount: Int,
)

/** Result of validating a config document without running it. */
@Serializable
data class ValidationReport(
    val valid: Boolean,
    val errors: List<ValidationIssue>,
    val warnings: List<ValidationIssue>,
)

/** One validation message. */
@Serializable
data class ValidationIssue(val path: String, val message: String, val code: String)

/** [this] as the validation report a route returns. */
fun ValidationResult.toReport(): ValidationReport = ValidationReport(
    valid = isValid,
    errors = errors.map { ValidationIssue(it.path, it.message, it.code) },
    warnings = warnings.map { ValidationIssue(it.path, it.message, it.code) },
)

/**
 * A document or request body that did not read or did not validate, refused with [report], the validation report
 * a route answers with a 400.
 */
class InvalidDocumentException(val report: ValidationReport) :
    IllegalArgumentException(report.errors.joinToString("; ") { if (it.path.isEmpty()) it.message else "${it.path}: ${it.message}" })

/** Answers a refused request with a 400: the validation report for an [InvalidDocumentException], else [e]'s message. */
internal suspend fun ApplicationCall.badRequest(e: Exception, fallback: String) =
    if (e is InvalidDocumentException) respond(HttpStatusCode.BadRequest, e.report)
    else respond(HttpStatusCode.BadRequest, StatusResponse(e.message ?: fallback))

/**
 * The request body read as [serializer]'s type, or null once the call is answered with a 400 and the validation
 * report of why it does not read. A blank body reads as [empty] when one is given.
 */
internal suspend fun <T> ApplicationCall.receiveRequest(serializer: KSerializer<T>, empty: T? = null): T? {
    val text = receiveText()
    if (text.isBlank() && empty != null) return empty
    return when (val read = RequestBodies.decode(text, serializer, restJson)) {
        is Decoded.Invalid -> {
            respond(HttpStatusCode.BadRequest, read.validation.toReport())
            null
        }
        is Decoded.Document -> read.value
    }
}

internal val restJson = Json {
    encodeDefaults = true
    allowSpecialFloatingPointValues = true // ControlData bounds can be ±∞
}

/**
 * The Ktor module exposing the service core over REST + SSE. Run execution
 * streams over Server-Sent Events — the place the journal's flow drives true
 * server-push, which the stdio MCP transport could not. The same
 * [KslRestService] backs every route.
 *
 * @param ready a readiness probe for `GET /ready` — true once the server has
 *        finished its initial bundle scan. The launcher flips it
 *        after `scanOnce`; defaults to always-ready for tests.
 * @param authToken when non-blank, every request except the `/health`, `/ready`,
 *        and `/version` probes must carry `Authorization: Bearer <token>`
 *        (otherwise 401). Null/blank = no auth (the local-trust default).
 */
fun Application.kslRestModule(
    service: KslRestService,
    ready: () -> Boolean = { true },
    authToken: String? = null,
) {
    install(SSE)
    install(ContentNegotiation) { json(restJson) }

    // Bearer-token gate (only when a token is configured). Runs before routing so
    // it covers every route uniformly; the probe paths stay public.
    if (!authToken.isNullOrBlank()) {
        intercept(ApplicationCallPipeline.Plugins) {
            val path = call.request.path()
            if (!ServerAuth.isPublicPath(path) &&
                !ServerAuth.isAuthorized(authToken, call.request.headers["Authorization"])
            ) {
                call.respondText(
                    ServerAuth.unauthorizedJson(),
                    ContentType.Application.Json,
                    HttpStatusCode.Unauthorized,
                )
                finish()
            }
        }
    }

    routing {
        healthRoutes(ready)
        modelRoutes(service)
        runRoutes(service)
        optimizationRoutes(service)
        resultRoutes(service)
        fitRoutes(service)
        modaRoutes(service)
    }
}
