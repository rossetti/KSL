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
import ksl.simulation.Model
import ksl.utilities.random.rvariable.ConstantRV
import ksl.utilities.random.rvariable.ExponentialRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.math.abs

/**
 * The verification tests of the extensions (waits, breakdowns and the van): each by a special case with a
 * known answer.
 */
class Version2Test {

    private fun ResponseCIfc.covers(exact: Double, level: Double = 0.99): Boolean {
        val s = acrossReplicationStatistic
        return abs(s.average - exact) <= s.halfWidth(level)
    }

    private fun ResponseCIfc.describe(level: Double = 0.99): String {
        val s = acrossReplicationStatistic
        return "%.5f +/- %.5f".format(s.average, s.halfWidth(level))
    }

    // ---- With every wait set to zero, the extended model is the base case ----

    @Test
    @DisplayName("With every wait zero, the extended model gives the base case")
    fun zeroWaitsGiveTheBaseCase() {
        val v3 = runScooterProgram(replications = 10)
        val zero = runScooterProgram(replications = 10) {
            studentsWait = true
            ridersWaitForDocks = true
            dockWait = 0.0
            for (i in hubNames.indices) patienceRV(i).initialRandomSource = ConstantRV(0.0)
        }
        for (i in v3.lostRideProportion.indices) {
            assertEquals(v3.lostRideProportion[i].acrossReplicationStatistic.average,
                zero.lostRideProportion[i].acrossReplicationStatistic.average, 1e-12, "lost-ride proportion at hub $i")
        }
        assertEquals(v3.fullDockProportion.acrossReplicationStatistic.average,
            zero.fullDockProportion.acrossReplicationStatistic.average, 1e-12, "full-dock proportion")
        assertEquals(v3.inUseDuringDay.acrossReplicationStatistic.average,
            zero.inUseDuringDay.acrossReplicationStatistic.average, 1e-12, "number in use")
    }

    // ---- Students who wait: one hub with exponential rides and exponential patience is an Erlang A system ----

    @Test
    @DisplayName("Students who wait on one hub with exponential rides cover Erlang A")
    fun waitingStudentsCoverErlangA() {
        for (scooters in listOf(4, 6)) {
            // 24 per hour, rides of mean 10 minutes, patience of mean 3 minutes. The test replaces
            // the ride time's source with an exponential one on the same stream; the model has no
            // special mode for it.
            val exact = ErlangA(lambda = 0.4, mu = 0.1, theta = 1.0 / 3.0, c = scooters)
            val h = runOneHub(scooters, replications = 50, checkConservation = true) {
                studentsWait = true
                rideTimeRV(0, 0).initialRandomSource = ExponentialRV(10.0, streamNum = 20)
            }
            assertTrue(h.lostRideProportionOverall.covers(exact.probAbandon),
                "n = $scooters: ${h.lostRideProportionOverall.describe()} should cover ${exact.probAbandon}")
            assertEquals(0, h.conservationViolations)
        }
    }

    @Test
    @DisplayName("Erlang A tends to Erlang B as patience vanishes")
    fun erlangAReducesToErlangBAsPatienceVanishes() {
        // As patience goes to 0, abandoning is the same as being lost on arrival.
        val a = ErlangA(lambda = 0.4, mu = 0.1, theta = 1.0e6, c = 6)
        assertEquals(erlangB(6, 4.0), a.probAbandon, 1e-5)
    }

    // ---- Riders who wait for a dock: a rider at a full hub waits up to 2 minutes for a dock ----

    /** Hub 0 has a scooter; hub 1 is full (1 dock, 1 scooter); hub 2 is empty. Rides from 0 to 1 take 5 minutes. */
    private fun fullHubCase(model: Model): ScooterProgram =
        ScooterProgram(
            model,
            rideTimes = mapOf(
                (0 to 1) to Triangular(4.999, 5.0, 5.001),
                (0 to 2) to SSU.rideTime(SSU.RIDE_TIMES, 0, 2),
                (1 to 2) to SSU.rideTime(SSU.RIDE_TIMES, 1, 2)
            ),
            docks = listOf(2, 1, 1), placement = listOf(1, 1, 0),
            generateArrivals = false
        ).apply {
            ridersWaitForDocks = true
            dockWait = 2.0
        }

    @Test
    @DisplayName("A rider waiting at a full hub gets the dock freed 1.5 minutes later")
    fun riderGetsADockAfterWaiting() {
        val model = Model("RiderGetsADock", autoCSVReports = false)
        val h = fullHubCase(model)
        h.checkConservation = true
        h.scheduleRider(origin = 0, time = 1.0, to = 1)   // reaches the full hub 1 at about 6.0
        h.scheduleRider(origin = 1, time = 7.5, to = 2)   // a student takes hub 1's scooter 1.5 minutes later
        model.numberOfReplications = 1
        model.simulate()
        assertEquals(1.0, h.fullDocks.value, "F: the rider found hub 1 full")
        assertEquals(0.0, h.ridersSentOn.value, "the rider docked at hub 1 and was not sent on")
        // The full-dock proportion counts riders sent on: one hub reached, not sent on, so it is 0 for the day.
        assertEquals(0.0, h.fullDockProportion.acrossReplicationStatistic.average, 1e-12)
        assertEquals(listOf(0, 1, 1), h.stations.map { it.countAtEnd })
        val waited = h.stations[1].depot.returnQueue.timeInQ.acrossReplicationStatistic.average
        assertEquals(1.5, waited, 0.01, "the rider waited about 1.5 minutes")
        assertEquals(0, h.conservationViolations)
    }

    @Test
    @DisplayName("A rider waiting at a full hub rides on after two minutes")
    fun riderRidesOnAfterTwoMinutes() {
        val model = Model("RiderRidesOn", autoCSVReports = false)
        val h = fullHubCase(model)
        h.checkConservation = true
        h.scheduleRider(origin = 0, time = 1.0, to = 1)
        model.numberOfReplications = 1
        model.simulate()
        assertEquals(1.0, h.fullDocks.value)
        assertEquals(1.0, h.ridersSentOn.value, "no dock came free, so the rider was sent on")
        // Two hubs reached: sent on from hub 1, docked at hub 2, so the full-dock proportion is 1/2 for the day.
        assertEquals(0.5, h.fullDockProportion.acrossReplicationStatistic.average, 1e-12)
        assertEquals(listOf(0, 1, 1), h.stations.map { it.countAtEnd }, "the scooter docks at hub 2")
        val waited = h.stations[1].depot.returnQueue.timeInQ.acrossReplicationStatistic.average
        assertEquals(2.0, waited, 1e-9, "the rider waited the full 2 minutes")
        assertEquals(0, h.conservationViolations)
    }

    // ---- Breakdowns on riding time ----

    @Test
    @Tag("slow")
    @DisplayName("Failures per day equal the scooter-minutes ridden divided by the mean")
    fun failuresMatchTheBusyTime() {
        // With failures on busy time, a scooter's failures form a Poisson process in its own riding
        // time, stopped at its first failure (it is out until the day ends). So the expected number of
        // failures in a day is the expected scooter-minutes in use divided by the mean, exactly. The
        // mean is cut to 20 hours so that a day has about 5 failures; no hub empties or fills.
        val mean = 20.0
        val h = runScooterProgram(replications = 100, checkConservation = true,
            build = { ScooterProgram(it, maxFleet = 600, scootersCanFail = true, ridingHoursBetweenFailures = mean) }) {
            for (s in stations) {
                s.docks = 1000
                s.placement = 200
            }
        }
        val busy = h.scooterMinutesInUse.acrossReplicationStatistic.average
        val failures = h.scooterFailures.acrossReplicationStatistic
        assertTrue(abs(failures.average - busy / (mean * 60.0)) <= failures.halfWidth(0.99),
            "failures per day %.3f +/- %.3f should cover %.3f".format(failures.average, failures.halfWidth(0.99), busy / (mean * 60.0)))
        assertEquals(failures.average, h.ridesBrokenDown.acrossReplicationStatistic.average, 1e-12,
            "with no waits, every failure ends a ride")
        assertEquals(0, h.conservationViolations)
    }

    @Test
    @DisplayName("A scooter that is never ridden never fails")
    fun aScooterThatNeverRidesNeverFails() {
        // Failures are so frequent that any ride breaks down, but with no riders nothing fails.
        val model = Model("NeverRidden", autoCSVReports = false)
        val h = ScooterProgram(model, scootersCanFail = true, ridingHoursBetweenFailures = 0.001, generateArrivals = false)
        model.numberOfReplications = 1
        model.simulate()
        assertEquals(0.0, h.scooterFailures.value, "busy-time failures need riding")
    }

    @Test
    @DisplayName("A broken ride ends and the scooter is locked in a dock")
    fun aBrokenRideEndsAndTheScooterIsLocked() {
        // One rider; the scooter fails within seconds of riding, so the ride breaks down at the start.
        val model = Model("BrokenRide", autoCSVReports = false)
        val h = ScooterProgram(model, scootersCanFail = true, ridingHoursBetweenFailures = 0.001, generateArrivals = false)
        h.checkConservation = true
        h.scheduleRider(origin = 0, time = 1.0, to = 1)
        model.numberOfReplications = 1
        model.simulate()
        assertEquals(1.0, h.scooterFailures.value)
        assertEquals(1.0, h.ridesBrokenDown.value)
        assertEquals(0.0, h.ridesReaching.value, "the rider never reaches hub 1")
        assertEquals(listOf(14, 13, 13), h.stations.map { it.countAtEnd }, "the broken scooter is locked back at hub 0")
        assertTrue(!h.stations[0].hasScooter() || h.stations[0].countAtEnd == 14, "a broken scooter is never offered")
        assertEquals(0, h.conservationViolations)
    }

    // ---- The rebalancing van ----

    @Test
    @DisplayName("An empty van shift gives the base case")
    fun anEmptyShiftGivesTheBaseCase() {
        val v3 = runScooterProgram(replications = 10)
        val idle = runScooterProgram(replications = 10) {
            vanInPlay = true
            shiftStart = 180.0
            shiftEnd = 180.0
        }
        assertEquals(v3.lostRideProportionOverall.acrossReplicationStatistic.average,
            idle.lostRideProportionOverall.acrossReplicationStatistic.average, 1e-12)
        assertEquals(v3.fullDockProportion.acrossReplicationStatistic.average,
            idle.fullDockProportion.acrossReplicationStatistic.average, 1e-12)
        assertEquals(0.0, idle.routineJobs.acrossReplicationStatistic.max)
    }

    @Test
    @DisplayName("An urgent job preempts a routine one, which resumes its time left")
    fun anUrgentJobPreemptsARoutineOne() {
        // Van at Residence Commons (hub 0). Mean van times: 0-1 6.33, 0-2 7.67, 1-2 4.33 minutes.
        val model = Model("UrgentPreempts", autoCSVReports = false)
        val h = ScooterProgram(model, generateArrivals = false).apply {
            vanInPlay = true
            makeUrgentJobs = false
            makeRoutineJobs = false
        }
        h.checkConservation = true
        h.scheduleJob(time = 200.0, from = 0, to = 1, amount = 3, urgent = false)  // to arrive at 206.33
        h.scheduleJob(time = 203.0, from = 1, to = 2, amount = 1, urgent = true)   // takes the van at 203
        model.numberOfReplications = 1
        model.simulate()
        assertEquals(1.0, h.preemptions.value)
        val urgent = h.jobLog.single { it.first }
        val routine = h.jobLog.single { !it.first }
        // The urgent job drives 0 to 1 and 1 to 2: 203 + 6.33 + 4.33.
        assertEquals(203.0 + 19.0 / 3.0 + 13.0 / 3.0, urgent.third, 1e-9)
        // The routine job had 19/3 - 3 minutes left when preempted, and resumes them after the urgent job.
        assertEquals(urgent.third + (19.0 / 3.0 - 3.0), routine.third, 1e-9)
        assertEquals(listOf(11, 15, 14), h.stations.map { it.countAtEnd })
        assertEquals(0, h.conservationViolations)
    }

    @Test
    @DisplayName("Every scooter is accounted for with the van moving scooters")
    fun theCrewOnTheReferenceDesign() {
        val h = runScooterProgram(replications = 10, checkConservation = true) { vanInPlay = true }
        assertEquals(0, h.conservationViolations, "conservation with scooters in the van")
        assertTrue(h.scootersMovedByVan.acrossReplicationStatistic.average > 0.0)
    }

    // ---- The builder and the scenarios ----

    @Test
    @DisplayName("A scenario built by the builder is the base case")
    fun theBuilderReproducesTheBaseCase() {
        // A scenario's model, built by ScooterProgramBuilder, is the model of the base case.
        val runner = ksl.controls.experiments.ScenarioRunner("BuilderCheck", version2Scenarios(replications = 10), kslDb = null)
        runner.simulate(0..0)
        val built = runner.observationsAsMap("LostRideProportion")["V3"]!!.average()
        val direct = runScooterProgram(replications = 10).lostRideProportionOverall.acrossReplicationStatistic.average
        assertEquals(direct, built, 1e-12)
    }

    @Test
    @DisplayName("Every scenario input is a control of the model")
    fun theScenariosInputsAreControlsOfTheModel() {
        val keys = ScooterProgramBuilder.build().controls().controlKeys()
        for (s in version2Scenarios()) for (k in s.inputs.keys) assertTrue(k in keys, "$k is not a control")
    }
}
