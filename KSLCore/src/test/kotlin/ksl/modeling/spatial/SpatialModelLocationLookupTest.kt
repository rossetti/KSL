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

package ksl.modeling.spatial

import ksl.modeling.guidedpath.GuidedPathNetwork
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Every spatial model looks a location up by name, and says what it knows when it has none. */
class SpatialModelLocationLookupTest {

    @Test
    fun aDistancesModelResolvesItsNames() {
        val dm = DistancesModel().apply { addDistance("A", "B", 3.0, symmetric = true) }
        val model: SpatialModel = dm
        assertSame(dm.location("B"), model.requireLocation("B"))
    }

    @Test
    fun aNetworkResolvesItsIntersectionsAndStationAliases() {
        val net = GuidedPathNetwork.builder("Aliases")
            .intersection("A").intersection("B")
            .link("AB", "A", "B", length = 10.0, zoneLength = 10.0)
            .station("Dock", "B")
            .build()
        val model: SpatialModel = net
        assertSame(net.requireLocation("B"), model.requireLocation("Dock"))
        assertEquals("A", model.location("A")?.name)
    }

    @Test
    fun aModelWithNoNamedLocationsSaysSo() {
        val plane = Euclidean2DPlane()
        val e = assertFailsWith<IllegalArgumentException> { plane.requireLocation("Dock") }
        assertTrue("Dock" in e.message!! && "none" in e.message!!, e.message)
    }
}
