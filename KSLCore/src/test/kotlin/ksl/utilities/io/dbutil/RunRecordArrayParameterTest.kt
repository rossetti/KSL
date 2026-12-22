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

package ksl.utilities.io.dbutil

import ksl.modeling.variable.RandomVariable
import ksl.modeling.variable.Response
import ksl.simulation.InMemorySnapshotCollector
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.DEmpiricalRV
import ksl.utilities.random.rvariable.ExponentialRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A run records the double-array parameter values it used, and a database made before that table existed still works. */
class RunRecordArrayParameterTest {

    @TempDir
    lateinit var dir: Path

    private class Station(parent: ModelElement, withArray: Boolean) : ModelElement(parent, "Station") {
        val service = RandomVariable(this, ExponentialRV(1.0, 1), "Service")
        val sizes = if (withArray) RandomVariable(this, DEmpiricalRV(doubleArrayOf(1.0, 2.0), doubleArrayOf(0.5, 1.0), 2), "Sizes") else null
        val draw = Response(this, "Draw")
        override fun replicationEnded() {
            draw.value = service.value + (sizes?.value ?: 0.0)
        }
    }

    /** Runs a small model into [db]; with [withArray], the sizes' values are set to 3, 4, 5 through the setter. */
    private fun run(db: KSLDatabase, experiment: String, withArray: Boolean) {
        val m = Model("ArrayRecords", autoCSVReports = false)
        Station(m, withArray)
        m.experimentName = experiment
        m.numberOfReplications = 2
        m.lengthOfReplication = 1.0
        if (withArray) {
            m.rvParameterSetter.rvParameters("Sizes").changeDoubleArrayParameter("values", doubleArrayOf(3.0, 4.0, 5.0))
            m.rvParameterSetter.rvParameters("Sizes").changeDoubleArrayParameter("cdf", doubleArrayOf(0.2, 0.7, 1.0))
        } else {
            m.rvParameterSetter.changeParameter("Service", "mean", 2.0)
        }
        KSLDatabaseObserver(m, db)
        m.simulate()
    }

    private fun hasTable(db: Database): Boolean = db.containsTable("rv_array_parameter", db.defaultSchemaName)

    /** An H2 KSL database as an earlier release made it: no array-parameter table. */
    private fun olderH2(name: String): H2Db {
        val db = H2Db.createDatabase(name, dir)
        KSLDatabase.executeKSLDbCreationScriptOnDatabase(db)
        db.defaultSchemaName = KSLDatabase.SCHEMA_NAME
        db.executeCommand("drop table KSL_DB.RV_ARRAY_PARAMETER")
        return db
    }

    @Test
    @DisplayName("A run's array values are read back in order, on SQLite and H2, and the scalar records are unchanged")
    fun arrayValuesRecorded() {
        for (kdb in listOf(KSLDatabase.createKSLDatabase("arrays.db", dir), KSLDatabase.createH2KSLDatabase("arrays", dir))) {
            run(kdb, "withArray", withArray = true)
            assertEquals(
                mapOf("Sizes" to mapOf("values" to listOf(3.0, 4.0, 5.0), "cdf" to listOf(0.2, 0.7, 1.0))),
                kdb.rvArrayParameterDataFor("withArray")
            )
            val scalars = kdb.rvParameterDataFor("withArray")
            assertTrue(scalars.none { it.rv_name == "Sizes" }, "the scalar table holds scalar parameters only")
            assertEquals(listOf("mean"), scalars.filter { it.rv_name == "Service" }.map { it.param_name })
            kdb.close()
        }
    }

    @Test
    @DisplayName("A database made before the table is unchanged by opening it and by a run without arrays, and gains it at the first array")
    fun olderDatabaseGainsTheTableWhenNeeded() {
        val raw = olderH2("older")
        val kdb = KSLDatabase(raw)
        assertTrue(KSLDatabase.hasKSLSchema(raw))
        assertFalse(hasTable(raw), "opening adds nothing")
        run(kdb, "scalarOnly", withArray = false)
        assertFalse(hasTable(raw), "a run without array parameters adds nothing")
        assertEquals(emptyMap(), kdb.rvArrayParameterDataFor("scalarOnly"))
        run(kdb, "withArray", withArray = true)
        assertTrue(hasTable(raw), "the first array-parameter row makes the table")
        assertEquals(listOf(3.0, 4.0, 5.0), kdb.rvArrayParameterDataFor("withArray")["Sizes"]!!["values"])
        kdb.close()
    }

    @Test
    @DisplayName("A database opened read-only without the table reads an empty listing")
    fun readOnlyWithoutTheTable() {
        val raw = olderH2("readonly")
        val kdb = KSLDatabase(raw)
        run(kdb, "scalarOnly", withArray = false)
        kdb.close()
        val ro = KSLDatabase.openH2KSLDatabaseReadOnly(dir.resolve("readonly.mv.db"))
        assertEquals(emptyMap(), ro.rvArrayParameterDataFor("scalarOnly"))
        ro.close()
    }

    @Test
    @DisplayName("Clearing and deleting an experiment work without the table, and remove its rows with it")
    fun clearAndDeleteWithAndWithoutTheTable() {
        val raw = olderH2("clearing")
        val kdb = KSLDatabase(raw)
        run(kdb, "first", withArray = false)
        kdb.deleteExperimentWithNameCascading("first")
        assertTrue(kdb.experimentNames.isEmpty(), "deleting works without the table")
        run(kdb, "second", withArray = false)
        kdb.clearAllData()
        assertTrue(kdb.experimentNames.isEmpty(), "clearing works without the table")
        run(kdb, "third", withArray = true)
        run(kdb, "fourth", withArray = true)
        kdb.deleteExperimentWithNameCascading("third")
        assertEquals(emptyMap(), kdb.rvArrayParameterDataFor("third"))
        assertEquals(6, raw.selectAll("rv_array_parameter")?.let { rs -> var n = 0; while (rs.next()) n++; n }, "the other experiment's rows stay")
        kdb.clearAllData()
        assertEquals(0, raw.selectAll("rv_array_parameter")?.let { rs -> var n = 0; while (rs.next()) n++; n })
        kdb.close()
    }

    @Test
    @DisplayName("A source set by hand after the setter exists is what the run records, as for scalar parameters")
    fun handSetSourceIsRecorded() {
        val kdb = KSLDatabase.createKSLDatabase("handset.db", dir)
        val m = Model("ArrayRecords", autoCSVReports = false)
        val s = Station(m, withArray = true)
        m.experimentName = "hand"
        m.numberOfReplications = 1
        m.lengthOfReplication = 1.0
        m.rvParameterSetter
        s.sizes!!.initialRandomSource = DEmpiricalRV(doubleArrayOf(9.0, 10.0, 11.0), doubleArrayOf(0.3, 0.6, 1.0), 2)
        KSLDatabaseObserver(m, kdb)
        m.simulate()
        assertEquals(listOf(9.0, 10.0, 11.0), kdb.rvArrayParameterDataFor("hand")["Sizes"]!!["values"])
        kdb.close()
    }

    @Test
    @DisplayName("The snapshot writer records the array values too")
    fun snapshotWriterRecordsArrays() {
        val kdb = KSLDatabase.createKSLDatabase("snapshots.db", dir)
        val m = Model("ArrayRecords", autoCSVReports = false)
        Station(m, withArray = true)
        m.experimentName = "snap"
        m.numberOfReplications = 2
        m.lengthOfReplication = 1.0
        m.rvParameterSetter.rvParameters("Sizes").changeDoubleArrayParameter("values", doubleArrayOf(7.0, 8.0))
        InMemorySnapshotCollector(m.lifeCycleEmitters).use { collector ->
            m.simulate()
            SnapshotBatchWriter(kdb).write(collector.drain())
        }
        assertEquals(listOf(7.0, 8.0), kdb.rvArrayParameterDataFor("snap")["Sizes"]!!["values"])
        kdb.close()
    }
}
