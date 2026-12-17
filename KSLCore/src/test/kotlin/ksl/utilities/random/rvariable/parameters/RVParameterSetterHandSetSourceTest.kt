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
import ksl.modeling.variable.Response
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.BernoulliRV
import ksl.utilities.random.rvariable.ConstantRV
import ksl.utilities.random.rvariable.ExponentialRV
import ksl.utilities.random.rvariable.ShiftedRV
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 *  A model's parameter setter applies at run start only what was staged through it: a random source
 *  set by hand is kept, and staging a change on a variable whose source was also set by hand is refused.
 */
class RVParameterSetterHandSetSourceTest {

    private class Draws(parent: ModelElement) : ModelElement(parent, "Draws") {
        val a = RandomVariable(this, ExponentialRV(1.0, 1), "A")
        val b = RandomVariable(this, BernoulliRV(0.2, 2), "B")
        val c = RandomVariable(this, ShiftedRV(1.0, ExponentialRV(1.0), 3), "C")
        val aDraw = Response(this, "ADraw")
        val bDraw = Response(this, "BDraw")
        val cDraw = Response(this, "CDraw")

        override fun replicationEnded() {
            repeat(10) { aDraw.value = a.value }
            bDraw.value = b.value
            cDraw.value = c.value
        }
    }

    private fun model(): Pair<Model, Draws> {
        val m = Model("SetterRepro", autoCSVReports = false)
        val d = Draws(m)
        m.numberOfReplications = 1000
        m.lengthOfReplication = 1.0
        return m to d
    }

    private fun Draws.avg(r: Response) = r.acrossReplicationStatistic.average

    @Test
    fun aSourceSetByHandIsKeptWhenAnotherIsStaged() {
        val (m, d) = model()
        val setter = m.rvParameterSetter
        d.b.initialRandomSource = ConstantRV(1.0)
        setter.changeParameter("A", "mean", 2.0)
        m.simulate()
        assertEquals(1.0, d.avg(d.bDraw), "B keeps the source set by hand")
        assertEquals(2.0, d.avg(d.aDraw), 0.1, "A follows the staged mean")
        // a second run keeps both
        m.simulate()
        assertEquals(1.0, d.avg(d.bDraw))
        assertEquals(2.0, d.avg(d.aDraw), 0.1)
    }

    @Test
    fun readingTheDescriptorCreatesNoSetter() {
        val (m, d) = model()
        m.modelDescriptor()
        assertFalse(m.hasParameterSetter(), "reading the descriptor gave the model a setter")
        d.b.initialRandomSource = ConstantRV(1.0)
        m.simulate()
        assertEquals(1.0, d.avg(d.bDraw))
    }

    @Test
    fun stagingAndSettingTheSameVariableByHandIsRefused() {
        val (m, d) = model()
        val setter = m.rvParameterSetter
        setter.changeParameter("B", "probOfSuccess", 0.5)
        d.b.initialRandomSource = ConstantRV(1.0)
        assertFalse(setter.canApplyParameterChanges(m))
        assertEquals(listOf("B"), setter.conflictingRandomVariables(m))
        val e = assertThrows<IllegalArgumentException> { m.simulate() }
        assertTrue(e.message!!.contains("B"), e.message)
    }

    @Test
    fun aVariableGivenAParameterizedSourceLaterIsLeftAlone() {
        val (m, d) = model()
        val setter = m.rvParameterSetter
        assertFalse("C" in setter.rvParameters, "C's first source has no parameters")
        d.c.initialRandomSource = ConstantRV(4.0)
        setter.changeParameter("A", "mean", 2.0)
        m.simulate()
        assertEquals(4.0, d.avg(d.cDraw))
    }

    @Test
    fun withNothingStagedEveryVariableIsLeftAsItIs() {
        val (m, d) = model()
        val setter = m.rvParameterSetter
        d.b.initialRandomSource = ConstantRV(1.0)
        assertTrue(setter.canApplyParameterChanges(m))
        assertEquals(0, setter.applyParameterChanges(m))
        m.simulate()
        assertEquals(1.0, d.avg(d.bDraw))
        assertEquals(1.0, d.avg(d.aDraw), 0.05)
    }
}
