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

package ksl.app.swing.dist.panel

import ksl.app.dist.config.DatasetLayout
import ksl.app.dist.config.DbType
import ksl.app.dist.data.DatasetImporter
import ksl.utilities.io.dbutil.SQLiteDb
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.DisplayName
import ksl.utilities.io.dbutil.H2Db

/**
 * Proves the GUI database path: tables are enumerated from a real embedded
 * SQLite database (so the user selects rather than types), and the reference
 * built from the selections imports correctly through the substrate.
 */
class DatabaseSourceTest {

    private fun createDb(): Path {
        val dir = Files.createTempDirectory("dbsource")
        val db = SQLiteDb("t.db", dir, deleteIfExists = true)
        db.executeCommand("CREATE TABLE wide (a REAL, b INTEGER, label TEXT)")
        db.executeCommands(
            listOf(
                "INSERT INTO wide VALUES (1.5, 10, 'x')",
                "INSERT INTO wide VALUES (2.5, 20, 'y')",
                "INSERT INTO wide VALUES (3.5, 30, 'z')"
            )
        )
        db.executeCommand("CREATE TABLE long_t (grp TEXT, value REAL)")
        db.executeCommands(
            listOf(
                "INSERT INTO long_t VALUES ('red', 1.0)",
                "INSERT INTO long_t VALUES ('blue', 9.0)",
                "INSERT INTO long_t VALUES ('red', 2.0)"
            )
        )
        return dir.resolve("t.db")
    }

    @Test
    fun `listTablesWithColumns enumerates tables, columns, and numeric flags`() {
        val tables = DatabaseSource.listTablesWithColumns(DbType.SQLITE, createDb())
        assertTrue("wide" in tables.keys, "expected a 'wide' table; got ${tables.keys}")
        assertTrue("long_t" in tables.keys, "expected a 'long_t' table; got ${tables.keys}")
        val wide = tables["wide"]!!.associate { it.name to it.numeric }
        assertEquals(setOf("a", "b", "label"), wide.keys)
        assertTrue(wide["a"] == true, "a (REAL) should be numeric")
        assertTrue(wide["b"] == true, "b (INTEGER) should be numeric")
        assertTrue(wide["label"] == false, "label (TEXT) should not be numeric")
    }

    @Test
    fun `previewTable returns the header and first rows`() {
        val text = DatabaseSource.previewTable(DbType.SQLITE, createDb(), "wide", maxRows = 5)
        assertTrue(
            text.contains("a") && text.contains("b") && text.contains("label"),
            "preview should include the column headers; got:\n$text"
        )
        assertTrue(text.contains("1.5"), "preview should include row data; got:\n$text")
    }

    @Test
    fun `buildRef WIDE imports one dataset per numeric column`() {
        val ref = DatabaseSource.buildRef(
            DbType.SQLITE, createDb().toString(), "wide", DatasetLayout.WIDE,
            datasetColumns = null, idColumn = null, valueColumn = null
        )
        val result = DatasetImporter.default.import(ref)
        assertEquals(listOf("a", "b"), result.map { it.name }) // text column skipped
        assertContentEquals(doubleArrayOf(1.5, 2.5, 3.5), result.first { it.name == "a" }.data)
    }

    @Test
    fun `buildRef LONG groups by id column`() {
        val ref = DatabaseSource.buildRef(
            DbType.SQLITE, createDb().toString(), "long_t", DatasetLayout.LONG,
            datasetColumns = null, idColumn = "grp", valueColumn = "value"
        )
        val result = DatasetImporter.default.import(ref)
        assertEquals(listOf("red", "blue"), result.map { it.name })
        assertContentEquals(doubleArrayOf(1.0, 2.0), result[0].data)
    }

    /** Creates an H2 file `t.mv.db` holding the WIDE table, and closes it; returns the file. */
    private fun createH2Db(): Path {
        val dir = Files.createTempDirectory("dbsourceh2")
        H2Db.createDatabase("t", dir).use { db ->
            db.executeCommand("CREATE TABLE wide (a DOUBLE PRECISION, b INTEGER, label VARCHAR(10))")
            db.executeCommand("INSERT INTO wide VALUES (1.5, 10, 'x'), (2.5, 20, 'y'), (3.5, 30, 'z')")
        }
        return dir.resolve("t.mv.db")
    }

    @Test
    @DisplayName("The database type is recognized from the file, and other files are refused")
    fun dbTypeIsRecognized() {
        assertEquals(DbType.SQLITE, DatabaseSource.dbTypeOf(createDb()))
        assertEquals(DbType.H2, DatabaseSource.dbTypeOf(createH2Db()))
        val text = Files.writeString(Files.createTempDirectory("dbsourcetext").resolve("notes.db"), "text")
        assertFailsWith<IllegalArgumentException> { DatabaseSource.dbTypeOf(text) }
    }

    @Test
    @DisplayName("An H2 file is listed, previewed and imported, and released after each")
    fun h2FileIsReadAndReleased() {
        val file = createH2Db()
        val tables = DatabaseSource.listTablesWithColumns(DbType.H2, file)
        assertEquals(setOf("A", "B", "LABEL"), tables["WIDE"]!!.map { it.name }.toSet())
        assertFalse(H2Db.isOpen(file), "listing releases the file")
        val text = DatabaseSource.previewTable(DbType.H2, file, "WIDE", maxRows = 2)
        assertTrue(text.contains("1.5") && !text.contains("3.5"), "preview shows the first rows only; got:\n$text")
        assertFalse(H2Db.isOpen(file), "previewing releases the file")
        val ref = DatabaseSource.buildRef(DbType.H2, file.toString(), "WIDE", DatasetLayout.WIDE, null, null, null)
        assertEquals(listOf("A", "B"), DatasetImporter.default.import(ref).map { it.name })
        assertFalse(H2Db.isOpen(file), "importing releases the file")
    }

    @Test
    @DisplayName("A table outside the default schema is listed as SCHEMA.TABLE, and previews and imports by that name")
    fun otherSchemaTableIsUsable() {
        val dir = Files.createTempDirectory("dbsrcschema")
        java.sql.DriverManager.getConnection("jdbc:h2:${dir.resolve("s")}", "sa", "").use { con ->
            con.createStatement().use { st ->
                st.execute("CREATE SCHEMA KSL_DB")
                st.execute("CREATE TABLE KSL_DB.\"Observations\" (\"value\" DOUBLE PRECISION)")
                st.execute("INSERT INTO KSL_DB.\"Observations\" VALUES (2.5), (4.5)")
            }
        }
        val file = dir.resolve("s.mv.db")
        val tables = DatabaseSource.listTablesWithColumns(DbType.H2, file)
        assertEquals(setOf("KSL_DB.Observations"), tables.keys)
        val text = DatabaseSource.previewTable(DbType.H2, file, "KSL_DB.Observations")
        assertTrue(text.contains("2.5"), "preview reads the table; got:\n$text")
        val ref = DatabaseSource.buildRef(DbType.H2, file.toString(), "KSL_DB.Observations", DatasetLayout.WIDE, null, null, null)
        assertContentEquals(doubleArrayOf(2.5, 4.5), DatasetImporter.default.import(ref).single().data)
        assertFalse(H2Db.isOpen(file))
    }
}
