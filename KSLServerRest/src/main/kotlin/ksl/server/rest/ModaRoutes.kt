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

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import ksl.service.job.JobAtCapacityException
import ksl.service.job.JobStatus

/**
 * The multi-objective decision studies routes: `/moda/value-functions`, `/moda/validate`, `/moda/studies`,
 * `/moda/studies/{jobId}/result`, `/moda/studies/{jobId}`, `/moda/studies/{jobId}/events`.
 */
fun Route.modaRoutes(service: KslRestService) {
    // ----- multi-objective decision studies -----

    // What a study may name for turning scores into values, so a caller can
    // find out what is on offer rather than guess and be corrected later.
    get("/moda/value-functions") { call.respond(service.modaValueFunctions()) }

    // Checking without running. A study that is merely unwise still reports
    // as valid, with the remarks as warnings.
    post("/moda/validate") {
        val text = call.receiveText()
        val report = try {
            service.checkModaDocument(text)
        } catch (e: IllegalArgumentException) {
            return@post call.badRequest(e, "invalid document")
        }
        call.respond(report)
    }

    post("/moda/studies") {
        val text = call.receiveText()
        val submission = try {
            service.submitModaDocument(text)
        } catch (e: JobAtCapacityException) {
            return@post call.respond(HttpStatusCode.ServiceUnavailable, StatusResponse("at capacity (${e.limit})"))
        } catch (e: IllegalArgumentException) {
            return@post call.badRequest(e, "invalid document")
        }
        call.respond(HttpStatusCode.Accepted, submission)
    }

    get("/moda/studies/{jobId}/result") {
        val jobId = call.parameters["jobId"]!!
        when (service.modaStatus(jobId)) {
            null -> call.respond(HttpStatusCode.NotFound, StatusResponse("unknown studyId"))
            JobStatus.RUNNING -> call.respond(HttpStatusCode.Accepted, StatusResponse("RUNNING"))
            JobStatus.TERMINAL -> service.modaResult(jobId)?.let { call.respond(it) }
                ?: call.respond(HttpStatusCode.NotFound, StatusResponse("unknown studyId"))
        }
    }

    delete("/moda/studies/{jobId}") {
        val jobId = call.parameters["jobId"]!!
        if (service.modaStatus(jobId) == null) {
            return@delete call.respond(HttpStatusCode.NotFound, StatusResponse("unknown studyId"))
        }
        service.cancelModa(jobId, "cancelled via REST")
        call.respond(HttpStatusCode.Accepted, StatusResponse("CANCELLING"))
    }

    sse("/moda/studies/{jobId}/events") {
        val jobId = call.parameters["jobId"]!!
        val events = service.modaEvents(jobId)
        if (events == null) {
            send(ServerSentEvent(data = """{"error":"unknown studyId"}""", event = "error"))
            return@sse
        }
        events.collect { event ->
            send(ServerSentEvent(data = service.modaEventJson(event).toString(), event = "moda-event"))
        }
        send(ServerSentEvent(data = """{"done":true}""", event = "done"))
    }
}
