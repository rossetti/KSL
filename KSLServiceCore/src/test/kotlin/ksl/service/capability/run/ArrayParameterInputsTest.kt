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

package ksl.service.capability.run

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import ksl.modeling.variable.RandomVariable
import ksl.service.capability.run.schema.SchemaTranslator
import ksl.simulation.Model
import ksl.simulation.ModelCatalog
import ksl.simulation.ModelDescriptor
import ksl.simulation.NominatedInput
import ksl.simulation.NominatedInputKind
import ksl.utilities.random.rvariable.DEmpiricalRV
import ksl.utilities.random.rvariable.ExponentialRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Array parameters are described as arrays of numbers, and a run's inputs refuse them with a plain message. */
class ArrayParameterInputsTest {

    private fun descriptor(): ModelDescriptor {
        val model = Model("Arrays", autoCSVReports = false)
        RandomVariable(model, ExponentialRV(2.0, 1), "Service")
        RandomVariable(model, DEmpiricalRV(doubleArrayOf(1.0, 2.0), doubleArrayOf(0.5, 1.0), 2), "Sizes")
        return model.modelDescriptor()
    }

    @Test
    @DisplayName("The full input schema lists an array parameter as an array of numbers with its current values")
    fun fullSchemaDescribesArrays() {
        val props = SchemaTranslator.inputSchema(descriptor()).getValue("properties").jsonObject
        assertEquals("number", props.getValue("Service.mean").jsonObject.getValue("type").jsonPrimitive.content)
        val values = props.getValue("Sizes.values").jsonObject
        assertEquals("array", values.getValue("type").jsonPrimitive.content)
        assertEquals("number", values.getValue("items").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(listOf(1.0, 2.0), values.getValue("default").jsonArray.map { it.jsonPrimitive.content.toDouble() })
        assertTrue(props.containsKey("Sizes.cdf"))
    }

    @Test
    @DisplayName("A nominated array parameter is described as an array in the catalog-led schema")
    fun catalogSchemaDescribesArrays() {
        val d = descriptor().copy(
            catalog = ModelCatalog(nominatedInputs = listOf(NominatedInput("Sizes.values", NominatedInputKind.RV_PARAMETER)))
        )
        val props = SchemaTranslator.inputSchema(d).getValue("properties").jsonObject
        assertEquals("array", props.getValue("Sizes.values").jsonObject.getValue("type").jsonPrimitive.content)
    }

    @Test
    @DisplayName("The count of settable inputs leaves out the array parameters, which a run cannot set")
    fun settableCountLeavesOutArrays() {
        val schema = SchemaTranslator.inputSchema(descriptor())
        assertEquals(3, schema.getValue("properties").jsonObject.size)
        assertEquals(listOf("Service.mean"), SchemaTranslator.settableInputNames(schema))
    }

    @Test
    @DisplayName("A descriptor written before the inputs listing says its array parameters are not described")
    fun olderDescriptorSaysSo() {
        val older = descriptor().copy(inputs = null)
        val schema = SchemaTranslator.inputSchema(older)
        assertTrue(schema.getValue("description").jsonPrimitive.content.contains("array parameters"), schema.toString())
        assertTrue("description" !in SchemaTranslator.inputSchema(descriptor()))
    }

    @Test
    @DisplayName("Binding a value to an array parameter is refused, naming the parameter as an array")
    fun bindRefusesArrays() {
        val d = descriptor()
        for (value in listOf(JsonPrimitive(3.0), JsonArray(listOf(JsonPrimitive(3.0), JsonPrimitive(4.0))))) {
            val e = assertThrows<IllegalArgumentException> { RunInputs.bind(d, mapOf("Sizes.values" to value)) }
            assertTrue(e.message!!.contains("Sizes.values") && e.message!!.contains("array"), e.message)
        }
        assertEquals(3.0, RunInputs.bind(d, mapOf("Service.mean" to JsonPrimitive(3.0))).rvOverrides.single().value)
    }
}
