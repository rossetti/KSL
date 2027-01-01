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
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.json.Json
import ksl.app.dist.config.DistributionKind

/**
 * The fitting routes: `/preview/fit`, `/fit-template`, `/validate/fit`, `/fit-configs`, `/fits`.
 */
fun Route.fitRoutes(service: KslRestService) {
    post("/preview/fit") {
        val preview = try {
            service.previewFitDocument(call.receiveText())
        } catch (e: Exception) {
            return@post call.badRequest(e, "invalid document")
        }
        call.respondText(preview.toString(), ContentType.Application.Json)
    }

    // ----- fit authoring + document submission -----
    get("/fit-template") {
        val kind = when (call.request.queryParameters["kind"]?.uppercase()) {
            null, "CONTINUOUS" -> DistributionKind.CONTINUOUS
            "DISCRETE" -> DistributionKind.DISCRETE
            else -> return@get call.respond(HttpStatusCode.BadRequest, StatusResponse("kind must be CONTINUOUS or DISCRETE"))
        }
        call.respondText(service.fitTemplateDocument(kind), ContentType.Application.Json)
    }

    post("/validate/fit") {
        val report = try {
            service.validateFitDocument(call.receiveText())
        } catch (e: IllegalArgumentException) {
            return@post call.badRequest(e, "invalid document")
        }
        call.respond(report)
    }

    post("/fit-configs") {
        val card = try {
            service.submitFitDocument(call.receiveText())
        } catch (e: IllegalArgumentException) {
            return@post call.badRequest(e, "invalid document")
        } catch (e: Exception) {
            return@post call.respond(HttpStatusCode.BadRequest, StatusResponse("fit failed: ${e.message}"))
        }
        call.respond(if (card.cached) HttpStatusCode.OK else HttpStatusCode.Created, card)
    }

    // ----- fits (awaited) -----
    post("/fits") {
        val request = call.receiveRequest(FitRequest.serializer()) ?: return@post
        if (request.data.size < 2) {
            return@post call.respond(HttpStatusCode.BadRequest, StatusResponse("'data' needs at least two values"))
        }
        val kind = when (request.kind.uppercase()) {
            "CONTINUOUS" -> DistributionKind.CONTINUOUS
            "DISCRETE" -> DistributionKind.DISCRETE
            else -> return@post call.respond(
                HttpStatusCode.BadRequest,
                StatusResponse("kind must be CONTINUOUS or DISCRETE"),
            )
        }
        try {
            call.respond(service.fit(request.data.toDoubleArray(), request.name, kind))
        } catch (e: Exception) {
            call.respond(HttpStatusCode.BadRequest, StatusResponse("fit failed: ${e.message}"))
        }
    }
}
