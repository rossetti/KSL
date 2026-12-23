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

import ksl.simulation.Model
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The scooter model configured from outside, the way a scenario or an experiment does it: by control
 * key and by random-variable parameter, after the model is built. Each check compares the result
 * with the same change made directly on the model's properties.
 */
class ControlsTest {

    private val keys = listOf(
        "Residence Commons:Docks.spaces", "Residence Commons.placement",
        "Library:Docks.spaces", "Library.placement",
        "Engineering Quad:Docks.spaces", "Engineering Quad.placement",
        "ScooterProgram.studentsWait", "ScooterProgram.ridersWaitForDocks", "ScooterProgram.dockWait",
        "ScooterProgram.vanInPlay", "ScooterProgram.shiftStart", "ScooterProgram.shiftEnd"
    )

    @Test
    @DisplayName("The docks, the placements and the switches are controls")
    fun theDesignAndTheSwitchesAreControls() {
        val model = Model("ControlKeys", autoCSVReports = false)
        ScooterProgram(model)
        val found = model.controls().controlKeys()
        for (k in keys) assertTrue(k in found, "no control $k among ${found.filter { it.startsWith("Scooter") || it.contains(".spaces") }}")
    }


    @Test
    @DisplayName("A switch set by control key takes effect")
    fun aSwitchByKeyTakesEffect() {
        val v3 = runScooterProgram(replications = 5)
        val waits = runScooterProgram(replications = 5) {
            model.controls().control("ScooterProgram.ridersWaitForDocks")!!.value = 1.0
        }
        val direct = runScooterProgram(replications = 5) { ridersWaitForDocks = true }
        assertEquals(direct.ridersSentOn.acrossReplicationStatistic.average,
            waits.ridersSentOn.acrossReplicationStatistic.average, 1e-12)
        assertTrue(waits.ridersSentOn.acrossReplicationStatistic.average <
                v3.ridersSentOn.acrossReplicationStatistic.average, "waiting for a dock sends fewer riders on")
    }

    @Test
    @DisplayName("An arrival rate set by its parameters takes effect")
    fun anArrivalRateByItsParametersTakesEffect() {
        val base = runScooterProgram(replications = 5)
        val raised = runScooterProgram(replications = 5) {
            ValidationRuns.setArrivalRates(this, SSU.ARRIVALS_PER_HOUR.map { it * 1.2 })
        }
        val ratio = raised.arrivals[0].acrossReplicationStatistic.average / base.arrivals[0].acrossReplicationStatistic.average
        assertTrue(ratio in 1.1..1.3, "20% more demand should give about 20% more arrivals; the ratio was $ratio")
    }

    @Test
    @DisplayName("A larger fleet set by placement needs no new model")
    fun aLargerFleetByPlacementNeedsNoNewModel() {
        // The fleet size, P1, is the sum of the placements, so an experiment varies it by control,
        // up to the largest fleet the model was built to hold.
        val p = runScooterProgram(replications = 3, build = { ScooterProgram(it, maxFleet = 50) }) {
            stations[0].placement = 20
            stations[1].placement = 15
            stations[2].placement = 15
        }
        assertEquals(50, p.fleetSize)
    }

    @Test
    @DisplayName("The reports hold the program's measures only")
    fun theReportsHoldTheProgramsMeasuresOnly() {
        // A fleet built larger than the placement: the unused scooters must not distort the reports.
        val h = runScooterProgram(replications = 5, build = { ScooterProgram(it, maxFleet = 60) })
        val reported = h.model.listOfAcrossReplicationStatistics.map { it.name }
        val perScooter = reported.filter { Regex("^Scooter[0-9]+:").containsMatchIn(it) }
        assertTrue(perScooter.isEmpty(), "per-scooter statistics reported: ${perScooter.take(8)}")
        assertTrue("Fleet:FractionBusy" !in reported, "the pool's fraction busy counts unused scooters")
        assertTrue("FleetUtilization" in reported)
        val inUse = h.inUseDuringDay.acrossReplicationStatistic.average
        assertEquals(inUse / 40.0, h.fleetUtilization.acrossReplicationStatistic.average, 1e-12,
            "the fleet utilization is the day's average number in use divided by N = 40")
    }
}
