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
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.json.Json
import ksl.service.job.JobAtCapacityException
import ksl.service.capability.run.OptimizationAlgorithms

/**
 * The optimization routes: `/validate/optimization`, `/preview/optimization`, `/optimization-configs`,
 * `/optimizations`.
 */
fun Route.optimizationRoutes(service: KslRestService) {
    post("/validate/optimization") {
        val report = try {
            service.validateOptimizationDocument(call.receiveText())
        } catch (e: IllegalArgumentException) {
            return@post call.badRequest(e, "invalid document")
        }
        call.respond(report)
    }

    post("/preview/optimization") {
        val preview = try {
            service.previewOptimizationDocument(call.receiveText())
        } catch (e: Exception) {
            return@post call.badRequest(e, "invalid document")
        }
        call.respondText(preview.toString(), ContentType.Application.Json)
    }

    post("/optimization-configs") {
        val submission = try {
            service.submitOptimizationDocument(call.receiveText())
        } catch (e: JobAtCapacityException) {
            return@post call.respond(HttpStatusCode.ServiceUnavailable, StatusResponse("at capacity (${e.limit})"))
        } catch (e: IllegalArgumentException) {
            return@post call.badRequest(e, "invalid document")
        }
        call.respond(submission.httpStatus(), submission.toAccepted())
    }

    // ----- optimization (job-shaped; shares the /runs/{id} endpoints) -----
    post("/optimizations") {
        val request = call.receiveRequest(OptimizationRequest.serializer()) ?: return@post
        if (!service.modelExists(request.bundleId, request.modelId)) {
            return@post call.respond(
                HttpStatusCode.BadRequest,
                StatusResponse("no model '${request.modelId}' in bundle '${request.bundleId}'"),
            )
        }
        if (request.inputs.isEmpty()) {
            return@post call.respond(HttpStatusCode.BadRequest, StatusResponse("'inputs' must not be empty"))
        }
        val algorithm = OptimizationAlgorithms.forLabel(request.algorithm)
            ?: return@post call.respond(
                HttpStatusCode.BadRequest,
                StatusResponse(OptimizationAlgorithms.unknown(request.algorithm)),
            )
        val submission = try {
            service.submitOptimization(
                request.modelId, request.objectiveResponse, request.inputs,
                request.maxIterations, request.replicationsPerEvaluation, request.maximize, algorithm,
            )
        } catch (e: JobAtCapacityException) {
            return@post call.respond(HttpStatusCode.ServiceUnavailable, StatusResponse("at capacity (${e.limit})"))
        }
        call.respond(submission.httpStatus(), submission.toAccepted())
    }
}
