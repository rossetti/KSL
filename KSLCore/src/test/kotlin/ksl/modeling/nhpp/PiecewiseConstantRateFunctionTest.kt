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

package ksl.modeling.nhpp

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 *  A piecewise constant rate function treats its upper time limit as inside its range, as the
 *  piecewise linear function does: the cumulative rate there is the pattern's total, and the rate
 *  there is the last segment's rate.
 */
class PiecewiseConstantRateFunctionTest {

    // Rate 2 on [0, 10), rate 4 on [10, 20); the total over [0, 20] is 60.
    private val f = PiecewiseConstantRateFunction(doubleArrayOf(10.0, 10.0), doubleArrayOf(2.0, 4.0))

    @Test
    fun theUpperLimitIsInsideTheRange() {
        assertEquals(20.0, f.timeRangeUpperLimit)
        assertTrue(f.contains(20.0))
        assertEquals(60.0, f.cumulativeRate(20.0), 1e-12)
        assertEquals(4.0, f.rate(20.0))
    }

    @Test
    fun theCumulativeRateInvertsAtBothEnds() {
        for (c in listOf(0.0, 25.0, 60.0)) {
            assertEquals(c, f.cumulativeRate(f.inverseCumulativeRate(c)), 1e-12)
        }
    }

    @Test
    fun interiorValuesAreUnchanged() {
        assertEquals(2.0, f.rate(0.0))
        assertEquals(2.0, f.rate(9.999))
        assertEquals(4.0, f.rate(10.0))
        assertEquals(20.0, f.cumulativeRate(10.0), 1e-12)
        assertEquals(40.0, f.cumulativeRate(15.0), 1e-12)
        assertEquals(-1, f.findTimeInterval(20.0001))
    }
}
