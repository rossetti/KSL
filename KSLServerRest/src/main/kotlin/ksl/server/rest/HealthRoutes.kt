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
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.json.Json
import ksl.service.config.HealthEndpoints

/**
 * The health and readiness routes: `/health`, `/ready`, `/version`.
 */
fun Route.healthRoutes(ready: () -> Boolean) {
    // ----- health / readiness -----
    get("/health") {
        call.respondText(HealthEndpoints.healthJson("ksl-rest"), ContentType.Application.Json)
    }
    get("/ready") {
        val isReady = ready()
        call.respondText(
            HealthEndpoints.readyJson(isReady),
            ContentType.Application.Json,
            if (isReady) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable,
        )
    }
    get("/version") {
        call.respondText(HealthEndpoints.versionJson("ksl-rest"), ContentType.Application.Json)
    }
}
