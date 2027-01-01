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
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.request.path
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import kotlinx.serialization.json.Json
import ksl.service.job.JobAtCapacityException
import ksl.service.job.JobStatus

/**
 * The runs and experiments routes: `/bundles/{bundleId}/models/{modelId}/template`, `/validate/run`, `/preview/run`,
 * `/preview/experiment`, `/runs`, `/runs/{jobId}/result`, `/runs/{jobId}`, `/runs/{jobId}/events`, `/run-configs`,
 * `/experiments`, `/bundles/{bundleId}/models/{modelId}/experiment-template`, `/validate/experiment`,
 * `/experiment-configs`.
 */
fun Route.runRoutes(service: KslRestService) {
    // ----- authoring help -----
    get("/bundles/{bundleId}/models/{modelId}/template") {
        val document = service.runTemplateDocument(call.parameters["bundleId"]!!, call.parameters["modelId"]!!)
            ?: return@get call.respondText(
                """{"error":"unknown model"}""", ContentType.Application.Json, HttpStatusCode.NotFound,
            )
        call.respondText(document, ContentType.Application.Json)
    }

    post("/validate/run") {
        val report = try {
            service.validateRunDocument(call.receiveText())
        } catch (e: IllegalArgumentException) {
            return@post call.badRequest(e, "invalid document")
        }
        call.respond(report)
    }

    // ----- preview: canonical echo + workload/cost -----
    post("/preview/run") {
        val preview = try {
            service.previewRunDocument(call.receiveText())
        } catch (e: Exception) {
            return@post call.badRequest(e, "invalid document")
        }
        call.respondText(preview.toString(), ContentType.Application.Json)
    }

    post("/preview/experiment") {
        val preview = try {
            service.previewExperimentDocument(call.receiveText())
        } catch (e: Exception) {
            return@post call.badRequest(e, "invalid document")
        }
        call.respondText(preview.toString(), ContentType.Application.Json)
    }

    // ----- runs (job-shaped, SSE progress) -----
    post("/runs") {
        val request = call.receiveRequest(RunRequest.serializer()) ?: return@post
        if (!service.modelExists(request.bundleId, request.modelId)) {
            return@post call.respond(
                HttpStatusCode.BadRequest,
                StatusResponse("no model '${request.modelId}' in bundle '${request.bundleId}'"),
            )
        }
        val submission = try {
            service.submitRun(
                request.bundleId, request.modelId,
                request.numberOfReplications, request.lengthOfReplication, request.inputs,
                request.replicationSet, request.antithetic,
            )
        } catch (e: JobAtCapacityException) {
            return@post call.respond(HttpStatusCode.ServiceUnavailable, StatusResponse("at capacity (${e.limit})"))
        } catch (e: IllegalArgumentException) {
            return@post call.badRequest(e, "invalid inputs")
        }
        call.respond(submission.httpStatus(), submission.toAccepted())
    }

    get("/runs/{jobId}/result") {
        val jobId = call.parameters["jobId"]!!
        when (service.runStatus(jobId)) {
            null -> call.respond(HttpStatusCode.NotFound, StatusResponse("unknown jobId"))
            JobStatus.RUNNING -> call.respond(HttpStatusCode.Accepted, StatusResponse("RUNNING"))
            JobStatus.TERMINAL -> service.runResult(jobId)?.let { call.respond(it) }
                ?: call.respond(HttpStatusCode.InternalServerError, StatusResponse("the job's result could not be stored"))
        }
    }

    delete("/runs/{jobId}") {
        val jobId = call.parameters["jobId"]!!
        if (service.runStatus(jobId) == null) {
            return@delete call.respond(HttpStatusCode.NotFound, StatusResponse("unknown jobId"))
        }
        service.cancelRun(jobId, "cancelled via REST")
        call.respond(HttpStatusCode.Accepted, StatusResponse("CANCELLING"))
    }

    sse("/runs/{jobId}/events") {
        val jobId = call.parameters["jobId"]!!
        val events = service.runEvents(jobId)
        if (events == null) {
            send(ServerSentEvent(data = """{"error":"unknown jobId"}""", event = "error"))
            return@sse
        }
        events.collect { event ->
            send(ServerSentEvent(data = service.runEventJson(event).toString(), event = "run-event"))
        }
        send(ServerSentEvent(data = """{"done":true}""", event = "done"))
    }

    // ----- document-centric submission (the full-fidelity path) -----
    post("/run-configs") {
        val submission = try {
            service.submitRunDocument(call.receiveText())
        } catch (e: JobAtCapacityException) {
            return@post call.respond(HttpStatusCode.ServiceUnavailable, StatusResponse("at capacity (${e.limit})"))
        } catch (e: IllegalArgumentException) {
            return@post call.badRequest(e, "invalid document")
        }
        call.respond(submission.httpStatus(), submission.toAccepted())
    }

    // ----- designed experiments (job-shaped; shares the /runs/{id} endpoints) -----
    post("/experiments") {
        val request = call.receiveRequest(ExperimentRequest.serializer()) ?: return@post
        if (!service.modelExists(request.bundleId, request.modelId)) {
            return@post call.respond(
                HttpStatusCode.BadRequest,
                StatusResponse("no model '${request.modelId}' in bundle '${request.bundleId}'"),
            )
        }
        if (request.factors.size < 2) {
            return@post call.respond(
                HttpStatusCode.BadRequest,
                StatusResponse("a factorial experiment needs at least two factors"),
            )
        }
        val submission = try {
            service.submitExperiment(request.modelId, request.factors, request.numRepsPerDesignPoint)
        } catch (e: JobAtCapacityException) {
            return@post call.respond(HttpStatusCode.ServiceUnavailable, StatusResponse("at capacity (${e.limit})"))
        }
        call.respond(submission.httpStatus(), submission.toAccepted())
    }

    // ----- experiment authoring + document submission -----
    get("/bundles/{bundleId}/models/{modelId}/experiment-template") {
        val document = try {
            service.experimentTemplateDocument(call.parameters["bundleId"]!!, call.parameters["modelId"]!!)
        } catch (e: IllegalArgumentException) {
            return@get call.respond(HttpStatusCode.BadRequest, StatusResponse(e.message ?: "cannot scaffold"))
        } ?: return@get call.respond(HttpStatusCode.NotFound, StatusResponse("unknown model"))
        call.respondText(document, ContentType.Application.Json)
    }

    post("/validate/experiment") {
        val report = try {
            service.validateExperimentDocument(call.receiveText())
        } catch (e: IllegalArgumentException) {
            return@post call.badRequest(e, "invalid document")
        }
        call.respond(report)
    }

    post("/experiment-configs") {
        val submission = try {
            service.submitExperimentDocument(call.receiveText())
        } catch (e: JobAtCapacityException) {
            return@post call.respond(HttpStatusCode.ServiceUnavailable, StatusResponse("at capacity (${e.limit})"))
        } catch (e: IllegalArgumentException) {
            return@post call.badRequest(e, "invalid document")
        }
        call.respond(submission.httpStatus(), submission.toAccepted())
    }
}
