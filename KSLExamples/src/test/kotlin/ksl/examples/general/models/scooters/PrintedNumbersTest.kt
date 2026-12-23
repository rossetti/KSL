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

import ksl.controls.experiments.ScenarioRunner
import ksl.utilities.random.rvariable.ConstantRV
import ksl.utilities.random.rvariable.ExponentialRV
import ksl.utilities.statistic.Statistic
import ksl.utilities.statistic.StatisticIfc
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 *  Pins a computed value to a published number: the expected value is given as the string printed, such as
 *  `"0.1174"` or `"966.1"`, and the computed value must round to it, differing by at most half a unit in the last
 *  printed digit.
 */
internal fun assertPrinted(where: String, printed: String, actual: Double) {
    val text = printed.replace(",", "")
    val decimals = text.substringAfter('.', "").length
    val tolerance = 0.5 * 10.0.pow(-decimals) + 1e-9
    assertTrue(abs(actual - text.toDouble()) <= tolerance,
        "$where: the published value is $printed, but the model now gives $actual")
}

/**
 *  The scooter model on resource depots against the numbers published for the same model built with a count of
 *  docks in place of the depots: the verification tests, the base case, demand raised, the checks of the extended
 *  model, and its study's tables. Each label names the table or section where the number is printed. The cases
 *  without the van reproduce the published numbers to every printed digit; the scenario with the van, where the
 *  order of events at an instant may differ, is checked against the published confidence intervals.
 */
class PrintedNumbersTest {

    @Test
    @DisplayName("The one-hub loss system against Erlang B, and the unconstrained hubs against Little's law")
    fun verificationTests() {
        val printed = mapOf(6 to listOf("0.1131", "0.0095", "0.1172"), 8 to listOf("0.0287", "0.0065", "0.0304"))
        for ((n, p) in printed) {
            val s = runOneHub(n, replications = 30).lostRideProportionOverall.acrossReplicationStatistic
            assertPrinted("tbl-ch02-vt3, n = $n, model", p[0], s.average)
            assertPrinted("tbl-ch02-vt3, n = $n, 99% half-width", p[1], s.halfWidth(0.99))
            assertPrinted("tbl-ch02-vt3, n = $n, Erlang B", p[2], erlangB(n, 4.0))
        }
        val u = runUnconstrained(replications = 30).inUseDuringDay.acrossReplicationStatistic
        val where = "VT2, sec-ch02-build"
        assertPrinted("$where, number in use", "6.588", u.average)
        assertPrinted("$where, 99% half-width", "0.107", u.halfWidth(0.99))
        assertPrinted("$where, 99% lower limit", "6.481", u.average - u.halfWidth(0.99))
        assertPrinted("$where, 99% upper limit", "6.696", u.average + u.halfWidth(0.99))
        assertPrinted("$where, Little's law", "6.7", expectedInUse())
        assertPrinted("$where, shortfall over a day", "0.0235", expectedInUse() - expectedInUseOverDay())
        assertPrinted("$where, expected average over a day", "6.6765", expectedInUseOverDay())
    }

    @Test
    @DisplayName("The base case, the end of the day, and the fewest and most docked")
    fun baseCase() {
        val r = runScooterProgram(replications = 30)
        val where = "tbl-ch02-base"
        fun row(label: String, stat: StatisticIfc, average: String, halfWidth: String) {
            assertPrinted("$where, $label", average, stat.average)
            assertPrinted("$where, $label, 95% half-width", halfWidth, stat.halfWidth)
        }
        row("PM1 overall", r.lostRideProportionOverall.acrossReplicationStatistic, "0.0371", "0.0047")
        row("PM1 Residence Commons", r.lostRideProportion[0].acrossReplicationStatistic, "0.0774", "0.0113")
        row("PM1 Library", r.lostRideProportion[1].acrossReplicationStatistic, "0.0055", "0.0040")
        row("PM1 Engineering Quad", r.lostRideProportion[2].acrossReplicationStatistic, "0.0187", "0.0081")
        row("PM2", r.fullDockProportion.acrossReplicationStatistic, "0.0408", "0.0045")
        row("PM3", r.fleetUtilization.acrossReplicationStatistic, "0.1631", "0.0022")
        assertPrinted("sec-ch02-day, end of the last replication", "966.1", r.lastReplicationEndTime)
        assertPrinted("VS3, fewest docked at Residence Commons", "0.13",
            r.stations[0].minDockedDuringDay.acrossReplicationStatistic.average)
        assertPrinted("VS3, most docked at the Library", "20.0",
            r.stations[1].maxDockedDuringDay.acrossReplicationStatistic.average)
    }

    @Test
    @DisplayName("The base case with every arrival rate raised 10% and 20%")
    fun demandRaised() {
        for ((raise, p) in listOf(0.10 to listOf("0.0382", "0.0785"), 0.20 to listOf("0.0410", "0.0817"))) {
            val v = ValidationRuns.vs2(raise)
            assertPrinted("VS2, demand +${(raise * 100).toInt()}%, PM1 overall", p[0],
                v.lostRideProportionOverall.acrossReplicationStatistic.average)
            assertPrinted("VS2, demand +${(raise * 100).toInt()}%, PM1 Residence Commons", p[1],
                v.lostRideProportion[0].acrossReplicationStatistic.average)
        }
    }

    @Test
    @DisplayName("Zero waits and an empty van shift give the base case exactly")
    fun zeroWaitsAndAnEmptyShift() {
        val v3 = runScooterProgram(replications = 30)
        val zero = runScooterProgram(replications = 30) {
            studentsWait = true
            ridersWaitForDocks = true
            dockWait = 0.0
            for (i in hubNames.indices) patienceRV(i).initialRandomSource = ConstantRV(0.0)
        }
        val idle = runScooterProgram(replications = 30) {
            vanInPlay = true
            shiftStart = 180.0
            shiftEnd = 180.0
        }
        fun gap(a: ScooterProgram, b: ScooterProgram) = maxOf(
            abs(a.lostRideProportionOverall.acrossReplicationStatistic.average - b.lostRideProportionOverall.acrossReplicationStatistic.average),
            abs(a.fullDockProportion.acrossReplicationStatistic.average - b.fullDockProportion.acrossReplicationStatistic.average),
            abs(a.fleetUtilization.acrossReplicationStatistic.average - b.fleetUtilization.acrossReplicationStatistic.average)
        )
        assertEquals(0.0, gap(v3, zero), "zero waits against the base case")
        assertEquals(0.0, gap(v3, idle), "an empty van shift against the base case")
    }

    @Test
    @DisplayName("Students who wait on one hub with exponential rides, against Erlang A")
    fun studentsWaitAgainstErlangA() {
        val printed = mapOf(4 to listOf("0.2362", "0.0126", "0.2473", "0.3107"), 6 to listOf("0.0724", "0.0080", "0.0762", "0.1172"))
        for ((n, p) in printed) {
            val where = "VT6 output, n = $n"
            val h = runOneHub(n, replications = 50) {
                studentsWait = true
                rideTimeRV(0, 0).initialRandomSource = ExponentialRV(10.0, streamNum = 20)
            }
            val s = h.lostRideProportionOverall.acrossReplicationStatistic
            assertPrinted("$where, lost", p[0], s.average)
            assertPrinted("$where, 99% half-width", p[1], s.halfWidth(0.99))
            assertPrinted("$where, Erlang A", p[2], ErlangA(lambda = 0.4, mu = 0.1, theta = 1.0 / 3.0, c = n).probAbandon)
            assertPrinted("$where, Erlang B", p[3], erlangB(n, 4.0))
        }
    }

    @Test
    @Tag("slow")
    @DisplayName("Breakdowns on riding time with a mean of 20 riding hours, 600 scooters, 100 days")
    fun breakdownsOnRidingTime() {
        val mean = 20.0
        val f = runScooterProgram(replications = 100,
            build = { ScooterProgram(it, maxFleet = 600, scootersCanFail = true, ridingHoursBetweenFailures = mean) }) {
            for (s in stations) {
                s.docks = 1000
                s.placement = 200
            }
        }
        val failures = f.scooterFailures.acrossReplicationStatistic
        assertPrinted("VT8 output, failures per day", "5.740", failures.average)
        assertPrinted("VT8 output, 99% half-width", "0.655", failures.halfWidth(0.99))
        assertPrinted("VT8 output, minutes ridden / mean", "5.331",
            f.scooterMinutesInUse.acrossReplicationStatistic.average / (mean * 60.0))
    }

    @Test
    @Tag("slow")
    @DisplayName("The study's tables: exact without the van, within the published intervals with it")
    fun version2Report() {
        val runner = ScenarioRunner("SSUVersion2", version2Scenarios(), kslDb = null)
        runner.simulate()
        val names = listOf("V3", "Version2", "Version2+Van")

        // Rows without the van must match every printed digit; a row with the van must have its average inside
        // the printed interval (lower and upper limits, the last two numbers of the row).
        fun statistics(table: String, key: String, rows: Map<String, List<String>>) {
            val data = runner.observationsAsMap(key)
            for ((name, p) in rows) {
                val s = Statistic(data.getValue(name))
                assertEquals(30.0, s.count, "$table, $name: count")
                if (name.endsWith("+Van")) {
                    assertTrue(s.average in p[3].toDouble()..p[4].toDouble(),
                        "$table, $name: average ${s.average} outside the published interval (${p[3]}, ${p[4]})")
                    continue
                }
                assertPrinted("$table, $name, average", p[0], s.average)
                assertPrinted("$table, $name, standard deviation", p[1], s.standardDeviation)
                assertPrinted("$table, $name, half-width", p[2], s.halfWidth)
                assertPrinted("$table, $name, lower limit", p[3], s.average - s.halfWidth)
                assertPrinted("$table, $name, upper limit", p[4], s.average + s.halfWidth)
            }
        }

        fun pairs(table: String, key: String, rows: List<List<String>>) {
            val data = runner.observationsAsMap(key)
            val pairs = listOf(0 to 1, 0 to 2, 1 to 2)
            for ((k, p) in rows.withIndex()) {
                val (i, j) = pairs[k]
                val a = data.getValue(names[i])
                val b = data.getValue(names[j])
                val d = Statistic(DoubleArray(a.size) { a[it] - b[it] })
                val where = "$table, ${names[i]} - ${names[j]}"
                if (j == 2) {
                    assertTrue(d.average in p[3].toDouble()..p[4].toDouble(),
                        "$where: mean difference ${d.average} outside the published interval (${p[3]}, ${p[4]})")
                    continue
                }
                assertPrinted("$where, mean difference", p[0], d.average)
                assertPrinted("$where, standard deviation", p[1], d.standardDeviation)
                assertPrinted("$where, half-width", p[2], d.halfWidth)
                assertPrinted("$where, lower limit", p[3], d.average - d.halfWidth)
                assertPrinted("$where, upper limit", p[4], d.average + d.halfWidth)
            }
        }

        statistics("tbl-ch02-pm1-stats", "LostRideProportion", mapOf(
            "V3" to listOf("0.0371", "0.0125", "0.0047", "0.0324", "0.0418"),
            "Version2" to listOf("0.0353", "0.0123", "0.0046", "0.0307", "0.0400"),
            "Version2+Van" to listOf("0.0167", "0.0099", "0.0037", "0.0130", "0.0204")))
        pairs("tbl-ch02-pm1-pairs", "LostRideProportion", listOf(
            listOf("0.0018", "0.0028", "0.0010", "0.0007", "0.0028"),
            listOf("0.0204", "0.0101", "0.0038", "0.0166", "0.0242"),
            listOf("0.0187", "0.0098", "0.0037", "0.0150", "0.0223")))
        pairs("tbl-ch02-rc-pairs", "Residence Commons:LostRideProportion", listOf(
            listOf("0.0033", "0.0037", "0.0014", "0.0019", "0.0047"),
            listOf("0.0464", "0.0268", "0.0100", "0.0364", "0.0564"),
            listOf("0.0431", "0.0270", "0.0101", "0.0331", "0.0532")))
        statistics("tbl-ch02-pm2-stats", "FullDockProportion", mapOf(
            "V3" to listOf("0.0408", "0.0121", "0.0045", "0.0363", "0.0454"),
            "Version2" to listOf("0.0375", "0.0123", "0.0046", "0.0329", "0.0421"),
            "Version2+Van" to listOf("0.0218", "0.0110", "0.0041", "0.0177", "0.0259")))
        pairs("tbl-ch02-pm2-pairs", "FullDockProportion", listOf(
            listOf("0.0034", "0.0040", "0.0015", "0.0018", "0.0049"),
            listOf("0.0190", "0.0095", "0.0036", "0.0155", "0.0226"),
            listOf("0.0157", "0.0103", "0.0039", "0.0118", "0.0195")))

        fun average(key: String, scenario: String) = Statistic(runner.observationsAsMap(key).getValue(scenario)).average
        val where = "sec-ch02-version2, other measures"
        assertPrinted("$where, scooter failures per day, Version2", "0.6333", average("ScooterFailures", "Version2"))
        assertPrinted("$where, broken-ride proportion, Version2", "0.0006", average("BrokenRideProportion", "Version2"))
        // the van's own counts have no published interval; they are printed for comparison
        for (key in listOf("LostRideProportion", "Residence Commons:LostRideProportion", "FullDockProportion",
                "UrgentJobs", "Preemptions", "ScootersMovedByVan")) {
            println("Version2+Van, $key: %.4f".format(average(key, "Version2+Van")))
        }
    }
}
