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

import ksl.modeling.variable.ResponseCIfc
import ksl.modeling.variable.ResponseInterval
import ksl.modeling.variable.TWResponse
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.math.abs

/**
 * The scooter model's verification tests, each a case with a known answer: one hub as a loss system, hubs
 * that never empty or fill, one rider through a full hub, and every scooter accounted for at the depots; and the
 * operating-day interval, the end of each replication, and that no student waits when waits are off.
 */
class ScooterProgramTest {

    private fun ResponseCIfc.covers(exact: Double, level: Double = 0.99): Boolean {
        val s = acrossReplicationStatistic
        return abs(s.average - exact) <= s.halfWidth(level)
    }

    private fun ResponseCIfc.describe(level: Double = 0.99): String {
        val s = acrossReplicationStatistic
        return "%.5f +/- %.5f (%d%%)".format(s.average, s.halfWidth(level), (level * 100).toInt())
    }

    // ---- One hub, every ride returns to it ----

    @Test
    @DisplayName("One hub whose rides all return to it is a loss system: Erlang B, with every scooter accounted for")
    fun oneHubMatchesErlangB() {
        assertEquals(4.0, 0.4 * 10.0, 1e-12) // offered load: 24 per hour times a mean ride of 10 minutes
        for ((scooters, exact) in listOf(6 to 0.1172, 8 to 0.0304)) {
            assertEquals(exact, erlangB(scooters, 4.0), 5e-5)
            val h = runOneHub(scooters, replications = 30, checkConservation = true)
            val lost = h.lostRideProportionOverall
            assertTrue(lost.covers(erlangB(scooters, 4.0)),
                "n = $scooters: ${lost.describe()} should cover ${erlangB(scooters, 4.0)}")
            assertEquals(0, h.conservationViolations, "conservation on one hub, n = $scooters")
        }
    }

    // ---- Three hubs, no hub empties or fills ----

    @Test
    @DisplayName("Hubs that never empty or fill: the number in use follows Little's law")
    fun unconstrainedHubsFollowLittlesLaw() {
        assertEquals(402.0 / 60.0, expectedInUse(), 1e-12)
        val h = runUnconstrained(replications = 30, checkConservation = true)
        assertEquals(0.0, h.lostRideProportionOverall.acrossReplicationStatistic.max, "no lost rides")
        assertEquals(0.0, h.fullDockProportion.acrossReplicationStatistic.max, "no full docks")
        // Each day starts with no scooter in use, so the day's average falls short of Little's
        // law's 6.7 by a start-up deficit of about 0.025; the expected value is about 6.68, and the test
        // uses the day's exact value.
        val exact = expectedInUseOverDay()
        assertEquals(6.6765, exact, 1e-4)
        assertTrue(h.inUseDuringDay.covers(exact), "${h.inUseDuringDay.describe()} should cover $exact")
        assertEquals(0, h.conservationViolations, "conservation on unconstrained hubs")
    }

    // ---- The base case, with finite docks and the full-dock rule ----

    @Test
    @DisplayName("A rider who finds the hub full rides on to the nearest hub with a free dock")
    fun oneRiderThroughAFullHub() {
        // Hub 0 has a scooter; hub 1 is full (1 dock, 1 scooter); hub 2 is empty (1 dock).
        val model = Model("OneRiderThroughAFullHub", autoCSVReports = false)
        val h = ScooterProgram(model, generateArrivals = false)
        for ((s, d, n) in listOf(Triple(0, 2, 1), Triple(1, 1, 1), Triple(2, 1, 0))) {
            h.stations[s].docks = d
            h.stations[s].placement = n
        }
        h.checkConservation = true
        h.scheduleRider(origin = 0, time = 1.0, to = 1)
        model.numberOfReplications = 1
        model.simulate()
        // The rider reaches two hubs, hub 1 (full) and then hub 2, so R counts 2 and F counts 1,
        // as expected: R counts a ride once at each hub it reaches.
        assertEquals(2.0, h.ridesReaching.value, "R: once at each hub reached")
        assertEquals(1.0, h.fullDocks.value, "F: once, at the full hub")
        // From hub 1 the nearest hub by mean ride time is hub 2 (4.33 minutes against 6.33).
        assertEquals(listOf(0, 1, 1), h.stations.map { it.countAtEnd }, "the scooter docks at hub 2")
        assertEquals(0, h.conservationViolations, "conservation through a full hub")
    }

    @Test
    @DisplayName("Every placed scooter is docked or held throughout the base case")
    fun conservationOnTheBaseCase() {
        val h = runScooterProgram(replications = 10, checkConservation = true)
        assertEquals(0, h.conservationViolations)
    }

    @Test
    @DisplayName("Without waits no student waits for a scooter")
    fun noStudentWaitsWithoutWaits() {
        val h = runScooterProgram(replications = 10)
        for (s in h.stations) {
            assertEquals(0.0, s.depot.takeQueue.timeInQ.acrossReplicationStatistic.max, "${s.name}: nobody waits")
        }
    }

    @Test
    @DisplayName("Each day ends when the last ride ends")
    fun eachDayEndsWhenTheLastRideEnds() {
        val h = runScooterProgram(replications = 5)
        val end = h.lastReplicationEndTime
        assertTrue(end > h.dayLength && end < h.dayLength + 60.0,
            "the replication ended at $end; it should end soon after the day's end, ${h.dayLength}")
    }

    // ---- The operating-day interval ----

    /** A level that is 0 on [0, 2), 3 on [2, 5), 1 on [5, 12), then 0, observed over [0, 10]. */
    private class IntervalScript(parent: ModelElement) : ModelElement(parent, "Script") {
        val level = TWResponse(this, "Level")
        val interval = ResponseInterval(this, 10.0, "Window").apply { startTime = 0.0 }
        val levelInWindow = interval.addResponseToInterval(level)

        override fun initialize() {
            schedule(this::set, 2.0, message = 3.0)
            schedule(this::set, 5.0, message = 1.0)
            schedule(this::set, 12.0, message = 0.0)
        }

        private fun set(event: KSLEvent<Double>) {
            level.value = event.message!!
        }
    }

    @Test
    @DisplayName("The operating-day interval averages over the day only")
    fun theIntervalAveragesOverTheDayOnly() {
        val model = Model("IntervalCheck", autoCSVReports = false)
        val script = IntervalScript(model)
        model.numberOfReplications = 1
        model.simulate()
        // (0 x 2 + 3 x 3 + 1 x 5) / 10 = 1.4; over the whole run to 12 it would be 1.6.
        assertEquals(1.4, script.levelInWindow.acrossReplicationStatistic.average, 1e-12)
    }
}
