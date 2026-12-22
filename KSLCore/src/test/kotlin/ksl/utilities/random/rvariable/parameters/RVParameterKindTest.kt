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

package ksl.utilities.random.rvariable.parameters

import ksl.modeling.variable.RandomVariable
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.simulation.ModelInputKind
import ksl.utilities.random.rvariable.DEmpiricalRV
import ksl.utilities.random.rvariable.ExponentialRV
import ksl.utilities.random.rvariable.DUniformRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A scalar value sent to an array parameter is refused, and the setter says what kind each parameter is. */
class RVParameterKindTest {

    private class Inputs(parent: ModelElement) : ModelElement(parent, "Inputs") {
        val service = RandomVariable(this, ExponentialRV(1.0, 1), "Service")
        val count = RandomVariable(this, DUniformRV(1, 6, 2), "Count")
        val sizes = RandomVariable(this, DEmpiricalRV(doubleArrayOf(1.0, 2.0), doubleArrayOf(0.5, 1.0), 3), "Sizes")
    }

    private fun setter(): RVParameterSetter {
        val m = Model("KindModel", autoCSVReports = false)
        Inputs(m)
        return m.rvParameterSetter
    }

    @Test
    @DisplayName("A scalar sent to an array parameter through changeParameter is refused, naming the parameter")
    fun scalarToArrayRefused() {
        val s = setter()
        val e = assertThrows<IllegalArgumentException> { s.changeParameter("Sizes", "values", 3.0) }
        assertTrue(e.message!!.contains("Sizes") && e.message!!.contains("values"), e.message)
    }

    @Test
    @DisplayName("A scalar sent to an array parameter through changeParameters is refused; unknown names stay ignored")
    fun bulkScalarToArrayRefused() {
        val s = setter()
        s.changeParameters(mapOf("Nobody" to mapOf("mean" to 2.0), "Service" to mapOf("nothing" to 2.0)))
        assertThrows<IllegalArgumentException> { s.changeParameters(mapOf("Sizes" to mapOf("cdf" to 1.0))) }
    }

    @Test
    @DisplayName("parameterKind names each parameter's kind, and null for one that does not exist")
    fun parameterKinds() {
        val s = setter()
        assertEquals(ModelInputKind.DOUBLE_PARAMETER, s.parameterKind("Service", "mean"))
        assertEquals(ModelInputKind.INTEGER_PARAMETER, s.parameterKind("Count", "max"))
        assertEquals(ModelInputKind.DOUBLE_ARRAY_PARAMETER, s.parameterKind("Sizes", "values"))
        assertNull(s.parameterKind("Sizes", "nothing"))
        assertNull(s.parameterKind("Nobody", "mean"))
        assertFalse(s.changeParameter("Nobody", "mean", 1.0))
    }

    @Test
    @DisplayName("An array parameter's key is not a valid input key, since an experiment sets inputs to single values")
    fun arrayKeysAreNotInputKeys() {
        val m = Model("KindModel", autoCSVReports = false)
        Inputs(m)
        assertTrue(m.validateInputKeys(setOf("Service.mean", "Count.max")))
        assertFalse(m.validateInputKeys(setOf("Sizes.values")))
        assertFalse(m.validateInputKeys(setOf("Service.mean", "Sizes.cdf")))
    }
}
