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

package ksl.modeling.guidedpath

import ksl.simulation.Model
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The `TimeToDeadlock` response follows the deadlock policy both ways, as the statistics switches do. */
class GuidedPathDeadlockResponseTest {

    private fun system(m: Model): GuidedPathTransportSystem {
        val network = GuidedPathNetwork.builder("Line")
            .link("AB", "A", "B", length = 24.0, zoneLength = 12.0)
            .build()
        return GuidedPathTransportSystem(m, network, name = "Sys")
    }

    @Test
    @DisplayName("Setting the policy back to THROW, as a run configuration can, discards TimeToDeadlock")
    fun throwDiscardsTheResponse() {
        val m = Model("DeadlockResponse", autoCSVReports = false)
        val sys = system(m)
        sys.deadlockPolicy = GuidedPathDeadlockPolicy.END_REPLICATION
        assertTrue("Sys:TimeToDeadlock" in m.responseNames)
        m.controls().stringControl("Sys.deadlockPolicyName")!!.value = "THROW"
        assertFalse("Sys:TimeToDeadlock" in m.responseNames, "the response goes with its policy")
        assertNull(sys.timeToDeadlock)
        sys.deadlockPolicyName = "END_REPLICATION"
        assertTrue("Sys:TimeToDeadlock" in m.responseNames, "and comes back with it")
    }
}
