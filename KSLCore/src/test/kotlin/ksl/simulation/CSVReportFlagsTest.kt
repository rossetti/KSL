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

package ksl.simulation

import ksl.modeling.variable.Response
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A model with one response observed once per replication. */
private class OneResponse(parent: ModelElement) : ModelElement(parent, "OneResponse") {
    val response = Response(this, "Value")

    override fun initialize() {
        schedule(this::observe, 1.0)
    }

    private fun observe(event: KSLEvent<Nothing>) {
        response.value = 1.0
    }
}

/**
 *  The CSV report flags ([Model.autoCSVReports], [Model.autoReplicationCSVReports] and
 *  [Model.autoExperimentCSVReports]) are applied as each run starts, however the run is driven. A flag
 *  that is clear turns off only a report the flags turned on, so a report turned on in code stays on.
 */
class CSVReportFlagsTest {

    @TempDir
    lateinit var tempDir: Path

    private fun model(name: String): Model {
        val m = Model(name, pathToOutputDirectory = tempDir.resolve(name))
        OneResponse(m)
        m.numberOfReplications = 3
        m.lengthOfReplication = 10.0
        m.autoPrintSummaryReport = false
        return m
    }

    private fun replicationRows(m: Model): Int {
        val file = m.outputDirectory.csvDir.resolve("${m.name}_CSVReplicationReport.csv")
        return if (file.exists()) file.readLines().count { it.isNotBlank() } - 1 else 0
    }

    private fun runStepwise(m: Model) {
        m.initializeReplications()
        while (m.hasNextReplication()) {
            m.runNextReplication()
        }
        m.endSimulation()
    }

    @Test
    @DisplayName("a replication report turned on in code survives simulate with the flags clear")
    fun replicationReportTurnedOnInCodeSurvivesSimulate() {
        val m = model("InCode")
        m.turnOnReplicationCSVStatisticReporting()
        m.simulate()
        assertTrue(m.isReplicationCSVReportOn, "the report turned on in code was turned off by the run")
        assertEquals(3, replicationRows(m), "one row per replication for the one response")
    }

    @Test
    @DisplayName("an across-replication report turned on in code survives simulate with the flags clear")
    fun acrossReplicationReportTurnedOnInCodeSurvivesSimulate() {
        val m = model("AcrossInCode")
        m.turnOnAcrossReplicationStatisticReporting()
        m.simulate()
        assertTrue(m.isAcrossReplicationCSVReportOn, "the report turned on in code was turned off by the run")
    }

    @Test
    @DisplayName("the flags apply when the replications are run one at a time")
    fun flagsApplyOnTheStepwiseRun() {
        val m = model("Stepwise")
        m.autoReplicationCSVReports = true
        m.autoExperimentCSVReports = true
        runStepwise(m)
        assertTrue(m.isReplicationCSVReportOn)
        assertTrue(m.isAcrossReplicationCSVReportOn)
        assertEquals(3, replicationRows(m), "one row per replication for the one response")
    }

    @Test
    @DisplayName("clearing a flag turns off only a report the flags turned on")
    fun clearingAFlagTurnsOffOnlyWhatItTurnedOn() {
        val m = model("Ownership")
        m.autoReplicationCSVReports = true
        m.autoExperimentCSVReports = true
        m.simulate()
        assertTrue(m.isReplicationCSVReportOn)
        assertTrue(m.isAcrossReplicationCSVReportOn)

        m.autoReplicationCSVReports = false
        m.autoExperimentCSVReports = false
        m.simulate()
        assertFalse(m.isReplicationCSVReportOn, "a report the flags turned on stays on after its flag is cleared")
        assertFalse(m.isAcrossReplicationCSVReportOn, "a report the flags turned on stays on after its flag is cleared")

        m.turnOnReplicationCSVStatisticReporting()
        m.turnOnAcrossReplicationStatisticReporting()
        m.simulate()
        assertTrue(m.isReplicationCSVReportOn, "a report turned on in code was turned off by the run")
        assertTrue(m.isAcrossReplicationCSVReportOn, "a report turned on in code was turned off by the run")
    }

    @Test
    @DisplayName("a report the flags turned on becomes the caller's once it is turned on in code")
    fun turningOnInCodeTakesOverAFlagOwnedReport() {
        val m = model("TakeOver")
        m.autoCSVReports = true
        m.simulate()
        m.turnOnCSVStatisticalReports()
        m.autoCSVReports = false
        m.simulate()
        assertTrue(m.isReplicationCSVReportOn)
        assertTrue(m.isAcrossReplicationCSVReportOn)
    }

    @Test
    @DisplayName("the combined flag and a per-kind flag each keep the report they name")
    fun combinedAndPerKindFlagsAreIndependent() {
        val m = model("Combined")
        m.autoCSVReports = true
        m.autoReplicationCSVReports = true
        m.simulate()
        m.autoCSVReports = false
        m.simulate()
        assertTrue(m.isReplicationCSVReportOn, "the per-kind flag still names the replication report")
        assertFalse(m.isAcrossReplicationCSVReportOn, "no flag names the across-replication report now")
    }

    @Test
    @DisplayName("a set flag turns its report back on at the next run after it is turned off in code")
    fun aSetFlagWinsOverTurningOffInCode() {
        val m = model("FlagWins")
        m.autoReplicationCSVReports = true
        m.simulate()
        m.turnOffReplicationCSVStatisticReporting()
        m.simulate()
        assertTrue(m.isReplicationCSVReportOn)
        assertEquals(3, replicationRows(m), "the re-created report writes the second run's rows")
    }

    @Test
    @DisplayName("the queries predict whether the next run writes each report")
    fun queriesPredictTheNextRun() {
        val m = model("Predict")
        assertFalse(m.isReplicationCSVReportOn)
        m.autoReplicationCSVReports = true
        assertTrue(m.isReplicationCSVReportOn, "a set flag means the next run writes the report")
        m.simulate()
        m.autoReplicationCSVReports = false
        assertFalse(m.isReplicationCSVReportOn, "the next run turns off a report only the flag turned on")
        m.turnOnReplicationCSVStatisticReporting()
        assertTrue(m.isReplicationCSVReportOn, "a report turned on in code is written by the next run")

        assertFalse(m.isAcrossReplicationCSVReportOn)
        m.autoCSVReports = true
        assertTrue(m.isAcrossReplicationCSVReportOn, "the combined flag names the across-replication report")
        m.simulate()
        m.autoCSVReports = false
        assertFalse(m.isAcrossReplicationCSVReportOn, "the next run turns off a report only the flag turned on")
    }

    @Test
    @DisplayName("silencing a model's reporting also removes reports turned on in code")
    fun silencingRemovesReportsTurnedOnInCode() {
        val m = model("Silenced")
        m.turnOnCSVStatisticalReports()
        ksl.simopt.evaluator.silenceModelReporting(m)
        m.simulate()
        assertFalse(m.isReplicationCSVReportOn)
        assertFalse(m.isAcrossReplicationCSVReportOn)
    }
}
