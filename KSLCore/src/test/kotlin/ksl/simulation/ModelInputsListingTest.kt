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
import ksl.controls.ControlType
import ksl.controls.Controls
import ksl.controls.KSLControl
import ksl.controls.KSLJsonControl
import ksl.controls.KSLStringControl
import ksl.modeling.elements.EventGenerator
import ksl.modeling.variable.RandomVariable
import ksl.modeling.variable.Response
import ksl.utilities.random.rvariable.ConstantRV
import ksl.utilities.random.rvariable.DEmpiricalRV
import ksl.utilities.random.rvariable.DUniformRV
import ksl.utilities.random.rvariable.ExponentialRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A model element with one control of each family and three kinds of random-variable parameter. */
class InputsListingStation(parent: ModelElement) : ModelElement(parent, "Station") {
    @set:KSLControl(controlType = ControlType.INTEGER, lowerBound = 1.0, upperBound = 10.0)
    var capacity: Int = 3

    @set:KSLControl(controlType = ControlType.BOOLEAN)
    var expedite: Boolean = false

    @set:KSLStringControl(allowedValues = ["FCFS", "PRIORITY"])
    var policy: String = "FCFS"

    @set:KSLJsonControl(comment = "Per-class weights")
    var weights: List<Double> = listOf(1.0, 2.0, 3.0)

    val service = RandomVariable(this, ExponentialRV(2.0, 1), "ServiceRV")
    val batch = RandomVariable(this, DEmpiricalRV(doubleArrayOf(1.0, 2.0), doubleArrayOf(0.4, 1.0), 2), "BatchRV")
    val lane = RandomVariable(this, DUniformRV(1, 4, 3), "LaneRV")
    val draw = Response(this, "ServiceDraw")

    override fun replicationEnded() {
        draw.value = service.value
    }
}

/**
 *  `Model.modelInputs` lists every input an experiment can set, controls and random-variable
 *  parameters, array parameters included, each with a key its own mechanism accepts.
 */
class ModelInputsListingTest {

    private fun model(): Pair<Model, InputsListingStation> {
        val m = Model("Inputs", autoCSVReports = false)
        val s = InputsListingStation(m)
        m.numberOfReplications = 20
        m.lengthOfReplication = 1.0
        return m to s
    }

    @Test
    fun everyKindOfInputIsListed() {
        val (m, _) = model()
        val byKey = m.modelInputs().associateBy { it.key }
        val capacity = byKey.getValue("Station.capacity")
        assertEquals(ModelInputKind.NUMERIC_CONTROL, capacity.kind)
        assertEquals(3.0, capacity.value)
        assertEquals(1.0, capacity.lowerBound)
        assertEquals(10.0, capacity.upperBound)
        assertEquals(ModelInputKind.BOOLEAN_CONTROL, byKey.getValue("Station.expedite").kind)
        val policy = byKey.getValue("Station.policy")
        assertEquals(ModelInputKind.STRING_CONTROL, policy.kind)
        assertEquals("FCFS", policy.text)
        assertEquals(listOf("FCFS", "PRIORITY"), policy.allowedValues)
        val weights = byKey.getValue("Station.weights")
        assertEquals(ModelInputKind.JSON_CONTROL, weights.kind)
        assertEquals(listOf(1.0, 2.0, 3.0), Json.decodeFromString<List<Double>>(weights.text!!))
        assertEquals(ModelInputKind.DOUBLE_PARAMETER, byKey.getValue("ServiceRV.mean").kind)
        assertEquals(2.0, byKey.getValue("ServiceRV.mean").value)
        assertEquals("ServiceRV", byKey.getValue("ServiceRV.mean").elementName)
        val values = byKey.getValue("BatchRV.values")
        assertEquals(ModelInputKind.DOUBLE_ARRAY_PARAMETER, values.kind)
        assertEquals(listOf(1.0, 2.0), values.values)
        assertEquals(listOf(0.4, 1.0), byKey.getValue("BatchRV.cdf").values)
        assertEquals(ModelInputKind.INTEGER_PARAMETER, byKey.getValue("LaneRV.min").kind)
        assertEquals(4.0, byKey.getValue("LaneRV.max").value)
    }

    @Test
    @DisplayName("Each parameter names the element that owns its random variable and its distribution; controls name neither")
    fun parametersNameTheirOwnerAndDistribution() {
        val (m, _) = model()
        val byKey = m.modelInputs().associateBy { it.key }
        val mean = byKey.getValue("ServiceRV.mean")
        assertEquals("Station", mean.ownerName)
        assertEquals("ExponentialRV", mean.distribution)
        // a family with array parameters only
        val values = byKey.getValue("BatchRV.values")
        assertEquals("Station", values.ownerName)
        assertEquals("DEmpiricalRV", values.distribution)
        assertEquals("DUniformRV", byKey.getValue("LaneRV.min").distribution)
        val capacity = byKey.getValue("Station.capacity")
        assertEquals(null, capacity.ownerName)
        assertEquals(null, capacity.distribution)
    }

    @Test
    fun everyListedKeyIsAcceptedByItsMechanism() {
        val (m, _) = model()
        val controls = m.controls()
        val setter = ksl.utilities.random.rvariable.parameters.RVParameterSetter(m)
        for (input in m.modelInputs()) {
            when (input.kind) {
                ModelInputKind.NUMERIC_CONTROL, ModelInputKind.BOOLEAN_CONTROL ->
                    assertTrue(controls.hasControl(input.key), input.key)
                ModelInputKind.STRING_CONTROL -> assertTrue(controls.hasStringControl(input.key), input.key)
                ModelInputKind.JSON_CONTROL -> assertTrue(controls.hasJsonControl(input.key), input.key)
                else -> {
                    val (rv, param) = input.key.split('.')
                    assertTrue(setter.containsParameter(rv, param), input.key)
                }
            }
        }
        // the numeric views list the same numeric inputs
        val numeric = m.modelInputs().filter {
            it.kind != ModelInputKind.STRING_CONTROL && it.kind != ModelInputKind.JSON_CONTROL &&
                    it.kind != ModelInputKind.DOUBLE_ARRAY_PARAMETER
        }.map { it.key }.toSet()
        assertEquals(numeric, m.inputKeys().toSet())
    }

    @Test
    fun theListingSerializesWithItsInfiniteValues() {
        val (m, s) = model()
        // an event generator's ending time is a control whose value is infinite by default
        EventGenerator(s, { }, ConstantRV(1.0), ConstantRV(1.0), name = "Arrivals")
        val inputs = m.modelInputs()
        assertTrue(inputs.any { it.value == Double.POSITIVE_INFINITY }, "no infinite value to carry")
        val json = Controls.exportJson.encodeToString(inputs)
        assertEquals(inputs, Controls.exportJson.decodeFromString<List<ModelInput>>(json))
    }

    @Test
    fun readingTheListingLeavesASourceSetByHandInPlace() {
        val (m, s) = model()
        m.modelInputs()
        assertFalse(m.hasParameterSetter())
        s.service.initialRandomSource = ConstantRV(7.0)
        m.simulate()
        assertEquals(7.0, s.draw.acrossReplicationStatistic.average)
        assertEquals(7.0, m.modelInputs().single { it.key == "ServiceRV.value" }.value)
    }
}
