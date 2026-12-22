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

import ksl.utilities.random.rvariable.AR1NormalRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** The AR(1) normal parameters build their random variable with each value in its own place. */
class AR1NormalRVParametersTest {

    @Test
    @DisplayName("The correlation is read from its own parameter, not from the variance")
    fun correlationIsItsOwnParameter() {
        val p = AR1NormalRVParameters()
        p.changeDoubleParameter("mean", 2.0)
        p.changeDoubleParameter("variance", 4.0)
        p.changeDoubleParameter("correlation", 0.5)
        val rv = p.createRVariable(1) as AR1NormalRV
        assertEquals(2.0, rv.mean)
        assertEquals(4.0, rv.variance)
        assertEquals(0.5, rv.lag1Corr)
    }
}
