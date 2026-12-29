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

package ksl.service.store

import kotlinx.coroutines.runBlocking
import kotlin.time.Clock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.DisplayName
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ResultStoreTest {

    private fun result(id: String) = StoredResult(
        resultId = id,
        kind = ResultKind.RUN,
        createdAt = Clock.System.now(),
        request = buildJsonObject { put("model", "MM1") },
        payload = buildJsonObject { put("type", "completed") },
    )

    @Test
    fun `a stored result survives a new store reading the same directory`() {
        val dir = Files.createTempDirectory("rs-persist")
        ResultStore(dir).put(result("abc123"))

        // A fresh store (cold memory tier) finds it on disk.
        val reopened = ResultStore(dir).get("abc123")
        assertNotNull(reopened, "expected the result to persist to disk")
        assertEquals("MM1", (reopened.request as kotlinx.serialization.json.JsonObject)["model"].let { (it as JsonPrimitive).content })
    }

    @Test
    fun `cachedRun produces once then serves the cache for the same key`() = runBlocking {
        val store = ResultStore(Files.createTempDirectory("rs-cache"))
        var productions = 0
        val produce: suspend () -> kotlinx.serialization.json.JsonElement = {
            productions++
            buildJsonObject { put("type", "completed") }
        }

        val first = store.cachedRun("key-1", ResultKind.RUN, buildJsonObject { }, useCache = true, produce = produce)
        val second = store.cachedRun("key-1", ResultKind.RUN, buildJsonObject { }, useCache = true, produce = produce)

        assertEquals(false, first.fromCache, "first call is a miss")
        assertEquals(true, second.fromCache, "second call (same key) is a hit")
        assertEquals(1, productions, "the work ran only once")
    }

    @Test
    @DisplayName("a stored result the caller's check rejects is not a hit: the work runs again and replaces it")
    fun rejectedStoredResultRunsAgain() = runBlocking {
        val store = ResultStore(Files.createTempDirectory("rs-serves"))
        var productions = 0
        val produce: suspend () -> kotlinx.serialization.json.JsonElement = {
            productions++; buildJsonObject { put("n", productions) }
        }
        val onlySecond: (StoredResult) -> Boolean = { it.payload.toString().contains("\"n\":2") }
        store.cachedRun("k", ResultKind.RUN, buildJsonObject { }, useCache = true, serves = onlySecond, produce = produce)
        val rerun = store.cachedRun("k", ResultKind.RUN, buildJsonObject { }, useCache = true, serves = onlySecond, produce = produce)
        assertEquals(false, rerun.fromCache, "a rejected stored result is a miss")
        val hit = store.cachedRun("k", ResultKind.RUN, buildJsonObject { }, useCache = true, serves = onlySecond, produce = produce)
        assertEquals(true, hit.fromCache, "the replacement is accepted and served")
        assertEquals(2, productions, "the work ran twice, then was served")
    }

    @Test
    fun `useCache false re-runs even on a present key`() = runBlocking {
        val store = ResultStore(Files.createTempDirectory("rs-fresh"))
        var productions = 0
        val produce: suspend () -> kotlinx.serialization.json.JsonElement = {
            productions++; buildJsonObject { put("n", productions) }
        }
        store.cachedRun("k", ResultKind.RUN, buildJsonObject { }, useCache = true, produce = produce)
        store.cachedRun("k", ResultKind.RUN, buildJsonObject { }, useCache = false, produce = produce)
        assertEquals(2, productions, "useCache=false should re-run")
    }

    @Test
    fun `a store that follows the workspace writes new results there and still finds earlier ones`() {
        val first = Files.createTempDirectory("rs-workspace-a")
        val second = Files.createTempDirectory("rs-workspace-b")
        var current = first
        // A result from an earlier session, already in the starting folder.
        ResultStore(first).put(result("earlier"))
        val store = ResultStore({ current })
        store.put(result("before"))

        current = second
        store.put(result("after"))
        assertTrue(Files.exists(second.resolve("after").resolve("result.json")), "a result after the change is in the new folder")
        assertNotNull(store.get("before"), "a result from before the change is still found")
        assertNotNull(store.get("earlier"), "and so is one the starting folder held before this store existed")
        assertEquals(listOf("after"), store.allIds(), "the results listed are the current workspace's")

        // The same id run again after the change (ids are content hashes) goes to the new folder.
        store.beginRun("before")
        store.put(result("before"))
        assertTrue(Files.exists(second.resolve("before").resolve("result.json")), "a rerun writes into the new folder")
    }
}
