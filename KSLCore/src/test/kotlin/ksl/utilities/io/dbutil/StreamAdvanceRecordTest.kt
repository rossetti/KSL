/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.utilities.io.dbutil

import ksl.modeling.variable.RandomVariable
import ksl.modeling.variable.Response
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ExponentialRV
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The number of sub-streams a run advances before it starts is recorded with its experiment,
 * including counts beyond the Int range, in both the Derby and the SQLite schema.
 */
@Suppress("DEPRECATION") // an earlier release's Derby results file is the fixture
class StreamAdvanceRecordTest {

    @Test
    fun derbyRecordsAnAdvanceBeyondTheIntRange() {
        val dir = Files.createTempDirectory("ksl_stream_advance_derby")
        val db = KSLDatabase(KSLDatabase.createEmbeddedDerbyKSLDatabase("advance_derby", dir))
        assertRecorded(db, "Derby")
    }

    @Test
    fun sqliteRecordsAnAdvanceBeyondTheIntRange() {
        val dir = Files.createTempDirectory("ksl_stream_advance_sqlite")
        val db = KSLDatabase.createKSLDatabase("advance_sqlite", dir)
        assertRecorded(db, "SQLite")
    }

    @Test
    fun aDatabaseWithTheEarlierIntegerColumnKeepsWorkingWithinItsRange() {
        val db = earlierDerbyDatabase("advance_earlier_ok")
        val model = oneDrawModel("EarlierOk")
        model.numberOfStreamAdvancesPriorToRunning = Int.MAX_VALUE.toLong()
        model.experimentName = "EarlierOk"
        KSLDatabaseObserver(model, db)
        model.simulate()
        assertEquals(Int.MAX_VALUE.toLong(), assertNotNull(db.fetchExperimentData("EarlierOk")).num_stream_advances)
    }

    @Test
    fun aDatabaseWithTheEarlierIntegerColumnRefusesALargerAdvanceClearly() {
        val db = earlierDerbyDatabase("advance_earlier_refused")
        val model = oneDrawModel("EarlierRefused")
        model.numberOfStreamAdvancesPriorToRunning = ADVANCE
        model.experimentName = "EarlierRefused"
        KSLDatabaseObserver(model, db)
        val e = assertFailsWith<IllegalStateException> { model.simulate() }
        assertTrue(e.message!!.contains("BIGINT"), e.message)
    }

    /** A Derby KSL database whose experiment table stores the stream advance as INTEGER, as earlier releases made it. */
    private fun earlierDerbyDatabase(name: String): KSLDatabase {
        val dir = Files.createTempDirectory("ksl_stream_advance_earlier")
        val derby = DerbyDb.createDatabase(name, dir)
        val script = KSLDatabase::class.java.classLoader.getResourceAsStream("KSL_Db.sql")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
            .replace("NUM_STREAM_ADVANCES        BIGINT", "NUM_STREAM_ADVANCES        INTEGER")
        assertTrue(script.contains("NUM_STREAM_ADVANCES        INTEGER"))
        assertTrue(derby.executeCommands(DatabaseIfc.parseQueriesInString(script)))
        // opening it as the current release does leaves the existing schema as it is
        KSLDatabase.executeKSLDbCreationScriptOnDatabase(derby)
        derby.defaultSchemaName = KSLDatabase.SCHEMA_NAME
        return KSLDatabase(derby)
    }

    private fun oneDrawModel(label: String): Model {
        val model = Model("StreamAdvanceRecord_$label", autoCSVReports = false)
        OneDraw(model)
        model.numberOfReplications = 1
        model.lengthOfReplication = 1.0
        return model
    }

    private fun assertRecorded(db: KSLDatabase, label: String) {
        val model = Model("StreamAdvanceRecord_$label", autoCSVReports = false)
        OneDraw(model)
        model.numberOfReplications = 1
        model.lengthOfReplication = 1.0
        model.experimentName = "Advanced_$label"
        model.numberOfStreamAdvancesPriorToRunning = ADVANCE
        KSLDatabaseObserver(model, db)
        model.simulate()
        val record = assertNotNull(db.fetchExperimentData("Advanced_$label"))
        assertEquals(ADVANCE, record.num_stream_advances)
    }

    private class OneDraw(parent: ModelElement) : ModelElement(parent, "OneDraw") {
        private val rv = RandomVariable(this, ExponentialRV(1.0, streamNum = 1))
        private val response = Response(this, "Draw")
        override fun initialize() {
            response.value = rv.value
        }
    }

    companion object {
        private const val ADVANCE = 3_000_000_000L
    }
}
