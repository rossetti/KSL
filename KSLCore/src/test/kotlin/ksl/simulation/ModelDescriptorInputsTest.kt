/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2026  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.simulation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The model descriptor carries the inputs listing, and descriptors written before it existed still read. */
class ModelDescriptorInputsTest {

    private val json = Json { allowSpecialFloatingPointValues = true; ignoreUnknownKeys = true }

    @Test
    @DisplayName("The descriptor carries the inputs listing, array parameters included")
    fun descriptorCarriesTheListing() {
        val m = Model("Described", autoCSVReports = false)
        InputsListingStation(m)
        val d = m.modelDescriptor()
        assertEquals(m.modelInputs(), d.inputs)
        assertTrue(d.inputs!!.any { it.kind == ModelInputKind.DOUBLE_ARRAY_PARAMETER })
        assertEquals(d, json.decodeFromString<ModelDescriptor>(d.toJson()))
    }

    @Test
    @DisplayName("A model with no inputs has an empty listing, not none")
    fun noInputsIsEmpty() {
        val d = Model("Empty", autoCSVReports = false).modelDescriptor()
        assertNotNull(d.inputs)
        assertTrue(d.inputs!!.isEmpty())
        assertEquals(emptyList(), d.conditionalResponses)
    }

    @Test
    @DisplayName("A descriptor written without the listing reads with it null, and one with a later field still reads")
    fun olderAndNewerDescriptorsRead() {
        val m = Model("Described", autoCSVReports = false)
        InputsListingStation(m)
        val full = json.parseToJsonElement(m.modelDescriptor().toJson()).jsonObject
        val older = JsonObject(full - "inputs" - "conditionalResponses")
        val read = json.decodeFromString<ModelDescriptor>(older.toString())
        assertNull(read.inputs)
        assertNull(read.conditionalResponses)
        val newer = JsonObject(full + ("addedLater" to json.parseToJsonElement("{\"x\": 1}")))
        assertEquals(m.modelDescriptor(), json.decodeFromString<ModelDescriptor>(newer.toString()))
    }
}
