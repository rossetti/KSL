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


package ksl.examples.general.models.scooters

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The observation of the number docked at each hub over the day. */
class ValidationTest {

    @Test
    @DisplayName("The occupancy observed at 7 a.m. is the placement")
    fun occupancyStartsAtThePlacement() {
        val p = ValidationRuns.vs3(replications = 3, every = 60.0)
        assertEquals(17, p.occupancyTimes.size, "7 a.m. to 11 p.m. on the hour")
        for (i in 0 until 3) {
            val first = p.occupancy[i].first()
            assertEquals(p.stations[i].placement.toDouble(), first.average, 1e-12)
            assertEquals(3.0, first.count, 1e-12, "one observation a day")
        }
    }
}
