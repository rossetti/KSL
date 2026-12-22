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

package ksl.app.swing.results

import ksl.utilities.io.dbutil.ExperimentTableData
import ksl.utilities.io.dbutil.H2Db
import ksl.utilities.io.dbutil.KSLDatabase
import ksl.utilities.io.dbutil.SimulationRunTableData
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The results app opens H2 results files, read-only, and releases each file when another database replaces it or
 * the app closes.
 */
class ResultsAppControllerH2Test {

    @TempDir
    lateinit var tempDir: Path

    private val openCloseables = mutableListOf<AutoCloseable>()

    @AfterEach
    fun closeOpened() {
        openCloseables.forEach { runCatching { it.close() } }
        openCloseables.clear()
    }

    /** Creates an H2 KSL database `<name>.mv.db` holding one experiment named [experiment], and closes it. */
    private fun createH2(name: String, experiment: String): File {
        H2Db.createDatabase(name, tempDir).use { db ->
            KSLDatabase.executeKSLDbCreationScriptOnDatabase(db)
            db.defaultSchemaName = KSLDatabase.SCHEMA_NAME
            val expRecord = ExperimentTableData().apply {
                sim_name = "Sim"; model_name = "Model"; exp_name = experiment
            }
            db.insertDbDataIntoTable(expRecord)
            db.insertDbDataIntoTable(SimulationRunTableData().apply {
                exp_id_fk = expRecord.exp_id; run_name = "${experiment}_run"; num_reps = 1
                start_rep_id = 1; last_rep_id = 1
            })
        }
        return File(tempDir.toFile(), "$name.mv.db")
    }

    @Test
    @DisplayName("Opens an H2 KSL database file read-only")
    fun opensH2File() {
        val file = createH2("first", "E")
        val controller = ResultsAppController("test").also { openCloseables += it }
        controller.openDatabase(file)
        assertTrue(controller.isDatabaseOpen)
        assertEquals("H2", controller.databaseKind)
        assertEquals(listOf("E"), controller.experiments().map { it.name })
        assertTrue(controller.database!!.isReadOnly, "the results app opens an H2 file read-only")
        controller.close()
        assertFalse(H2Db.isOpen(file.toPath()), "closing the app releases the file")
    }

    @Test
    @DisplayName("Opening another database releases the one it replaces")
    fun openingAnotherReleasesThePrevious() {
        val first = createH2("first", "E1")
        val second = createH2("second", "E2")
        val controller = ResultsAppController("test").also { openCloseables += it }
        controller.openDatabase(first)
        controller.openDatabase(second)
        assertEquals(listOf("E2"), controller.experiments().map { it.name })
        assertFalse(H2Db.isOpen(first.toPath()), "the replaced database is closed")
        assertTrue(H2Db.isOpen(second.toPath()))
    }

}
