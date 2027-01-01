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
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.json.Json
import ksl.app.config.ReportFormat
import ksl.service.capability.dbanalysis.DbExportFormat
import ksl.service.capability.dbanalysis.DbQueryResult
import ksl.service.capability.dbanalysis.DbReportResult
import ksl.service.capability.results.ResultRead
import ksl.service.capability.results.ResultReadService

/**
 * The results and databases routes: `/results/{resultId}`, `/results/{resultId}/responses`,
 * `/results/{resultId}/responses/{name}`, `/results/{resultId}/design-points/{index}`,
 * `/results/{resultId}/artifacts`, `/results/{resultId}/artifacts/{name...}`, `/results/{resultId}/database`,
 * `/results/{resultId}/database/experiments`, `/results/{resultId}/database/views`,
 * `/results/{resultId}/database/views/{view}`, `/results/{resultId}/database/experiments/{exp}/summary`,
 * `/results/{resultId}/database/compare`, `/results/{resultId}/database/compare/report`,
 * `/results/{resultId}/database/export`, `/results/{resultId}/database/experiments/{exp}/report`.
 */
fun Route.resultRoutes(service: KslRestService) {
    // ----- retained-result projection -----
    get("/results/{resultId}") {
        val fields = call.request.queryParameters["fields"]
            ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
        when (val read = service.storedResult(call.parameters["resultId"]!!, fields)) {
            is ResultRead.Found -> call.respondText(read.value.toString(), ContentType.Application.Json)
            is ResultRead.Missing -> call.respond(HttpStatusCode.NotFound, StatusResponse(read.message))
        }
    }

    get("/results/{resultId}/responses") {
        when (val read = service.storedResponseNames(call.parameters["resultId"]!!)) {
            is ResultRead.Found -> call.respond(read.value)
            is ResultRead.Missing -> call.respond(HttpStatusCode.NotFound, StatusResponse(read.message))
        }
    }

    get("/results/{resultId}/responses/{name}") {
        when (val read = service.storedResponse(call.parameters["resultId"]!!, call.parameters["name"]!!)) {
            is ResultRead.Found -> call.respondText(read.value.toString(), ContentType.Application.Json)
            is ResultRead.Missing -> call.respond(HttpStatusCode.NotFound, StatusResponse(read.message))
        }
    }

    get("/results/{resultId}/design-points/{index}") {
        val index = call.parameters["index"]!!.toIntOrNull()
            ?: return@get call.respond(HttpStatusCode.BadRequest, StatusResponse("index must be an integer"))
        when (val read = service.storedDesignPoint(call.parameters["resultId"]!!, index)) {
            is ResultRead.Found -> call.respondText(read.value.toString(), ContentType.Application.Json)
            is ResultRead.Missing -> call.respond(HttpStatusCode.NotFound, StatusResponse(read.message))
        }
    }

    get("/results/{resultId}/artifacts") {
        call.respond(service.artifacts(call.parameters["resultId"]!!))
    }

    get("/results/{resultId}/artifacts/{name...}") {
        val name = call.parameters.getAll("name")?.joinToString("/").orEmpty()
        val file = service.artifactFile(call.parameters["resultId"]!!, name)
            ?: return@get call.respond(HttpStatusCode.NotFound, StatusResponse("no such artifact"))
        call.respondFile(file.toFile())
    }

    // ----- result database analysis -----
    get("/results/{resultId}/database") {
        call.respond(service.dbStatus(call.parameters["resultId"]!!))
    }

    get("/results/{resultId}/database/experiments") {
        val id = call.parameters["resultId"]!!
        val experiments = service.dbExperiments(id)
            ?: return@get call.respond(HttpStatusCode.NotFound, StatusResponse(service.noDatabaseMessage(id)))
        call.respond(experiments)
    }

    get("/results/{resultId}/database/views") {
        val id = call.parameters["resultId"]!!
        val names = service.dbViewNames(id)
            ?: return@get call.respond(HttpStatusCode.NotFound, StatusResponse(service.noDatabaseMessage(id)))
        call.respond(ViewsResponse(names))
    }

    get("/results/{resultId}/database/views/{view}") {
        val experiment = call.request.queryParameters["experiment"]
        val limit = call.request.queryParameters["limit"]?.toIntOrNull()
        val id = call.parameters["resultId"]!!
        respondDbJson(call, service, id, service.dbView(id, call.parameters["view"]!!, experiment, limit))
    }

    get("/results/{resultId}/database/experiments/{exp}/summary") {
        val id = call.parameters["resultId"]!!
        respondDbJson(call, service, id, service.dbSummary(id, call.parameters["exp"]!!))
    }

    post("/results/{resultId}/database/compare") {
        val req = try {
            call.receive<CompareRequest>()
        } catch (e: Exception) {
            return@post call.respond(HttpStatusCode.BadRequest, StatusResponse("invalid compare request: ${e.message}"))
        }
        if (req.direction != null) {
            return@post call.respond(
                HttpStatusCode.BadRequest,
                StatusResponse("'direction' applies only to the comparison report (.../compare/report)"),
            )
        }
        val id = call.parameters["resultId"]!!
        respondDbJson(
            call, service, id,
            service.dbCompare(id, req.response, req.experiments, req.delta ?: 0.0, req.level ?: 0.95),
        )
    }

    post("/results/{resultId}/database/compare/report") {
        val id = call.parameters["resultId"]!!
        val req = try {
            call.receive<CompareRequest>()
        } catch (e: Exception) {
            return@post call.respond(HttpStatusCode.BadRequest, StatusResponse("invalid compare request: ${e.message}"))
        }
        val direction = ResultReadService.directionOf(req.direction)
            ?: return@post call.respond(
                HttpStatusCode.BadRequest,
                StatusResponse(
                    "unknown direction '${req.direction}'; valid values are MAX (larger is better), " +
                        "MIN (smaller is better), or BOTH",
                ),
            )
        respondDbReport(
            call, service, id,
            service.dbCompareReport(
                id, req.response, req.experiments, req.delta ?: 0.0, req.level ?: 0.95,
                parseReportFormats(req.formats), direction,
            ),
        )
    }

    post("/results/{resultId}/database/export") {
        val id = call.parameters["resultId"]!!
        val req = try {
            call.receive<ExportRequest>()
        } catch (e: Exception) {
            return@post call.respond(HttpStatusCode.BadRequest, StatusResponse("invalid export request: ${e.message}"))
        }
        val format = DbExportFormat.entries.firstOrNull { it.name.equals(req.format, ignoreCase = true) }
            ?: return@post call.respond(HttpStatusCode.BadRequest, StatusResponse("format must be CSV or EXCEL"))
        respondDbReport(call, service, id, service.dbExport(id, format))
    }

    post("/results/{resultId}/database/experiments/{exp}/report") {
        val id = call.parameters["resultId"]!!
        val exp = call.parameters["exp"]!!
        // An empty body asks for the defaults; a body that does not read is refused.
        val req = call.receiveRequest(SummaryReportRequest.serializer(), empty = SummaryReportRequest()) ?: return@post
        respondDbReport(
            call, service, id,
            service.dbSummaryReport(id, exp, req.level ?: 0.95, req.showPlots ?: true, parseReportFormats(req.formats)),
        )
    }
}

/** Maps a [DbQueryResult] onto the HTTP response: JSON body, a 404 with guidance
 *  when there is no database, or a 422 with the precondition explanation. */
private suspend fun respondDbJson(call: ApplicationCall, service: KslRestService, resultId: String, result: DbQueryResult) {
    when (result) {
        DbQueryResult.NoDatabase ->
            call.respond(HttpStatusCode.NotFound, StatusResponse(service.noDatabaseMessage(resultId)))
        is DbQueryResult.Invalid ->
            call.respond(HttpStatusCode.UnprocessableEntity, StatusResponse(result.reason))
        is DbQueryResult.Json ->
            call.respondText(result.payload, ContentType.Application.Json)
    }
}

/** Maps a file-producing [DbReportResult] onto the response: on success, the
 *  result's full artifact list (the new report/export is downloadable via the
 *  artifacts endpoint); otherwise guidance. */
private suspend fun respondDbReport(call: ApplicationCall, service: KslRestService, resultId: String, result: DbReportResult) {
    when (result) {
        DbReportResult.NoDatabase ->
            call.respond(HttpStatusCode.NotFound, StatusResponse(service.noDatabaseMessage(resultId)))
        is DbReportResult.Invalid ->
            call.respond(HttpStatusCode.UnprocessableEntity, StatusResponse(result.reason))
        is DbReportResult.Ok ->
            call.respond(service.artifacts(resultId))
    }
}

/** Parses report-format names (default HTML) into the report-format set. */
private fun parseReportFormats(names: List<String>?): Set<ReportFormat> {
    val parsed = names.orEmpty().mapNotNull { s -> ReportFormat.entries.firstOrNull { it.name.equals(s, ignoreCase = true) } }
    return parsed.toSet().ifEmpty { setOf(ReportFormat.HTML) }
}
