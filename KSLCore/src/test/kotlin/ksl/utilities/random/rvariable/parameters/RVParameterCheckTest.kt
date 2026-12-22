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
import ksl.utilities.random.rvariable.DEmpiricalRV
import ksl.utilities.random.rvariable.ExponentialRV
import ksl.utilities.random.rvariable.KSLRandom
import ksl.utilities.random.rvariable.RVType
import ksl.utilities.random.rvariable.TriangularRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Random-variable parameters say whether a variable can be built from them, without touching the default streams. */
class RVParameterCheckTest {

    @Test
    @DisplayName("A bad value gives the distribution's message and a good one gives none")
    fun badValuesAreReported() {
        val exp = ExponentialRVParameters()
        assertNull(exp.validationMessage())
        assertTrue(exp.isValid())
        exp.changeDoubleParameter("mean", -1.0)
        assertTrue(exp.validationMessage()!!.contains("mean"), exp.validationMessage())
        assertFalse(exp.isValid())
        val tri = TriangularRVParameters()
        tri.changeDoubleParameter("mode", 5.0)
        assertTrue(tri.validationMessage()!!.contains("mode"), tri.validationMessage())
        val de = DEmpiricalRVParameters()
        de.changeDoubleArrayParameter("cdf", doubleArrayOf(0.7, 0.2))
        assertTrue(de.validationMessage()!!.contains("cdf"), de.validationMessage())
    }

    @Test
    @DisplayName("No family's check takes a stream from the default provider")
    fun checksLeaveTheDefaultProviderAlone() {
        val provider = KSLRandom.DefaultRNStreamProvider
        val before = provider.lastRNStreamNumber()
        for (type in RVType.entries) {
            type.rvParameters.validationMessage()
            assertEquals(before, provider.lastRNStreamNumber(), "the check of ${type.name} took a default stream")
        }
        // a constant is bound to the provider it is built with, not to the default provider
        val own = ksl.utilities.random.rng.RNStreamProvider()
        val constant = ConstantRVParameters().createRVariable(1, own) as ksl.utilities.random.rvariable.ConstantRV
        assertTrue(constant.streamProvider === own, "the constant is bound to the default provider")
    }

    private class Inputs(parent: ModelElement) : ModelElement(parent, "Inputs") {
        val service = RandomVariable(this, ExponentialRV(1.0, 1), "Service")
        val sizes = RandomVariable(this, DEmpiricalRV(doubleArrayOf(1.0, 2.0), doubleArrayOf(0.5, 1.0), 2), "Sizes")
        val other = RandomVariable(this, TriangularRV(0.0, 1.0, 2.0, 3), "Other")
    }

    @Test
    @DisplayName("The setter's messages cover the staged changes, by random variable")
    fun setterMessagesCoverStagedChanges() {
        val m = Model("Checks", autoCSVReports = false)
        Inputs(m)
        val s = m.rvParameterSetter
        assertTrue(s.validationMessages().isEmpty())
        s.changeParameter("Service", "mean", 0.0)
        s.rvParameters("Sizes").changeDoubleArrayParameter("cdf", doubleArrayOf(0.5, 0.9))
        assertEquals(setOf("Service", "Sizes"), s.validationMessages().keys)
    }
}
