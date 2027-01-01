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

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import ksl.service.store.ResultStore
import org.junit.jupiter.api.DisplayName
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A request body that does not read is refused with a JSON report of why: the reader's message and the path of the
 * field, in the validation report's shape, never in the web framework's words.
 */
class RestRequestBodyTest {

    private fun freshService(registry: ksl.service.capability.run.BundleRegistry) =
        KslRestService(registry, resultStore = ResultStore(Files.createTempDirectory("rest-body")))

    /** The first error of a validation report [body], after checking the report says the request is not valid. */
    private fun firstError(body: String): Map<String, String> {
        val report = Json.parseToJsonElement(body).jsonObject
        assertEquals("false", report["valid"]?.jsonPrimitive?.content, "not a validation report: $body")
        val error = report["errors"]!!.jsonArray.first().jsonObject
        return error.mapValues { it.value.jsonPrimitive.content }
    }

    @Test
    @DisplayName("each request route answers a malformed body with a validation report")
    fun requestRoutesReportMalformedBodies() = testApplication {
        val registry = TestBundles.registry()
        val service = freshService(registry)
        application { kslRestModule(service) }
        try {
            for (route in listOf("/runs", "/optimizations", "/experiments", "/fits")) {
                val response = client.post(route) {
                    contentType(ContentType.Application.Json)
                    setBody("{")
                }
                val body = response.bodyAsText()
                assertEquals(HttpStatusCode.BadRequest, response.status, "$route answered $body")
                assertFalse("ksl.server.rest" in body, "$route names an internal class: $body")
                assertEquals("unreadable", firstError(body)["code"], "$route: $body")
            }
        } finally {
            service.close()
            registry.close()
        }
    }

    @Test
    @DisplayName("a request field of the wrong type is reported at its path")
    fun wrongTypeIsReportedAtItsPath() = testApplication {
        val registry = TestBundles.registry()
        val service = freshService(registry)
        application { kslRestModule(service) }
        try {
            val response = client.post("/runs") {
                contentType(ContentType.Application.Json)
                setBody("""{"bundleId": "ksl.examples.mm1", "modelId": "MM1", "numberOfReplications": "many"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("numberOfReplications", firstError(response.bodyAsText())["path"])
        } finally {
            service.close()
            registry.close()
        }
    }

    @Test
    @DisplayName("the summary report refuses a malformed body and takes an empty one as the defaults")
    fun summaryReportBody() = testApplication {
        val registry = TestBundles.registry()
        val service = freshService(registry)
        application { kslRestModule(service) }
        try {
            val route = "/results/no-such-result/database/experiments/e/report"
            val malformed = client.post(route) {
                contentType(ContentType.Application.Json)
                setBody("""{"level": "high"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, malformed.status, malformed.bodyAsText())
            assertEquals("level", firstError(malformed.bodyAsText())["path"])
            val empty = client.post(route)
            assertNotEquals(HttpStatusCode.BadRequest, empty.status, "an empty body was refused: ${empty.bodyAsText()}")
            assertTrue(empty.status == HttpStatusCode.NotFound, "an unknown result answered ${empty.status}")
        } finally {
            service.close()
            registry.close()
        }
    }
}
