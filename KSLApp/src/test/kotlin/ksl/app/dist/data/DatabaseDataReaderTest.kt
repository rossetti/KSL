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

package ksl.app.dist.data

import ksl.app.dist.config.DataSourceReference
import ksl.app.dist.config.DatabaseConnectionRef
import ksl.app.dist.config.DatasetLayout
import ksl.app.dist.config.DbSource
import ksl.app.dist.config.DbType
import ksl.app.dist.config.CredentialSource
import ksl.utilities.io.dbutil.H2Db
import ksl.utilities.io.dbutil.SQLiteDb
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DatabaseDataReaderTest {

    /** Creates a temp SQLite db with a WIDE table and a LONG table; returns the db file path. */
    private fun createDb(): Path {
        val dir = Files.createTempDirectory("dbreader")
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
                "INSERT INTO long_t VALUES ('red', 2.0)",
                "INSERT INTO long_t VALUES ('blue', 8.0)",
                "INSERT INTO long_t VALUES ('red', 3.0)"
            )
        )
        return dir.resolve("t.db")
    }

    private fun connection(path: Path) = DatabaseConnectionRef(dbType = DbType.SQLITE, location = path.toString())

    @Test
    fun `a DECIMAL column is read as numeric`() {
        val dir = Files.createTempDirectory("dbreader_decimal")
        val db = SQLiteDb("d.db", dir, deleteIfExists = true)
        db.executeCommand("CREATE TABLE costs (amount DECIMAL(10,2), label TEXT)")
        db.executeCommands(listOf("INSERT INTO costs VALUES (1.25, 'x')", "INSERT INTO costs VALUES (2.50, 'y')"))
        val ref = DataSourceReference.Database(
            connection = connection(dir.resolve("d.db")),
            source = DbSource.Table("costs"),
            layout = DatasetLayout.WIDE
        )
        val result = DatasetImporter.default.import(ref)
        assertEquals(listOf("amount"), result.map { it.name })
        assertContentEquals(doubleArrayOf(1.25, 2.5), result.first().data)
    }

    @Test
    fun `wide table yields one dataset per numeric column and skips text`() {
        val ref = DataSourceReference.Database(
            connection = connection(createDb()),
            source = DbSource.Table("wide"),
            layout = DatasetLayout.WIDE
        )
        val result = DatasetImporter.default.import(ref)
        assertEquals(listOf("a", "b"), result.map { it.name }) // 'label' (TEXT) skipped
        assertContentEquals(doubleArrayOf(1.5, 2.5, 3.5), result.first { it.name == "a" }.data)
        // INTEGER column converted to Double
        assertContentEquals(doubleArrayOf(10.0, 20.0, 30.0), result.first { it.name == "b" }.data)
    }

    @Test
    fun `wide datasetColumns filter selects a subset in order`() {
        val ref = DataSourceReference.Database(
            connection = connection(createDb()),
            source = DbSource.Table("wide"),
            layout = DatasetLayout.WIDE,
            datasetColumns = listOf("b", "a")
        )
        val result = DatasetImporter.default.import(ref)
        assertEquals(listOf("b", "a"), result.map { it.name })
    }

    @Test
    fun `wide filter naming a non-numeric column is rejected`() {
        val ref = DataSourceReference.Database(
            connection = connection(createDb()),
            source = DbSource.Table("wide"),
            layout = DatasetLayout.WIDE,
            datasetColumns = listOf("a", "label")
        )
        assertThrows<ImportException> { DatasetImporter.default.import(ref) }
    }

    @Test
    fun `long table groups by id column in first-seen order`() {
        val ref = DataSourceReference.Database(
            connection = connection(createDb()),
            source = DbSource.Table("long_t"),
            layout = DatasetLayout.LONG,
            idColumn = "grp",
            valueColumn = "value"
        )
        val result = DatasetImporter.default.import(ref)
        assertEquals(listOf("red", "blue"), result.map { it.name })
        assertContentEquals(doubleArrayOf(1.0, 2.0, 3.0), result[0].data)
        assertContentEquals(doubleArrayOf(9.0, 8.0), result[1].data)
    }

    @Test
    fun `query source reads selected columns`() {
        val ref = DataSourceReference.Database(
            connection = connection(createDb()),
            source = DbSource.Query("SELECT a FROM wide"),
            layout = DatasetLayout.WIDE
        )
        val result = DatasetImporter.default.import(ref)
        assertEquals(listOf("a"), result.map { it.name })
        assertContentEquals(doubleArrayOf(1.5, 2.5, 3.5), result[0].data)
    }

    @Test
    fun `long layout requires id and value columns`() {
        val ref = DataSourceReference.Database(
            connection = connection(createDb()),
            source = DbSource.Table("long_t"),
            layout = DatasetLayout.LONG,
            valueColumn = "value" // missing idColumn
        )
        assertThrows<ImportException> { DatasetImporter.default.import(ref) }
    }

    // --- credential-resolver wiring (no network) ------------------------

    private class ResolverCalled : RuntimeException()

    @Test
    fun `credential resolver is consulted for a server database`() {
        // A Postgres source must resolve credentials before connecting; a
        // throwing resolver proves it is reached (deterministically, no socket).
        val importer = DefaultDatasetImporter(CredentialResolver { throw ResolverCalled() })
        val ref = DataSourceReference.Database(
            connection = DatabaseConnectionRef(
                dbType = DbType.POSTGRES, location = "mydb", serverName = "localhost", portNumber = 5432
            ),
            source = DbSource.Table("t")
        )
        assertThrows<ResolverCalled> { importer.import(ref) }
    }

    @Test
    fun `credential resolver is not consulted for an embedded database`() {
        val importer = DefaultDatasetImporter(CredentialResolver { throw ResolverCalled() })
        val ref = DataSourceReference.Database(
            connection = connection(createDb()),     // SQLite, embedded
            source = DbSource.Table("wide")
        )
        val result = importer.import(ref) // must not throw — resolver never consulted
        assertTrue(result.isNotEmpty())
    }

    /** Creates an H2 file with the WIDE table, made under [user] when given; returns the `.mv.db` path. */
    private fun createH2Db(user: String? = null, password: String = ""): Path {
        val dir = Files.createTempDirectory("dbreaderh2")
        val base = dir.resolve("t")
        val url = "jdbc:h2:$base"
        java.sql.DriverManager.getConnection(url, user ?: "sa", password).use { con ->
            con.createStatement().use { st ->
                st.execute("CREATE TABLE wide (a DOUBLE PRECISION, b INTEGER, label VARCHAR(10))")
                st.execute("INSERT INTO wide VALUES (1.5, 10, 'x'), (2.5, 20, 'y'), (3.5, 30, 'z')")
            }
        }
        return dir.resolve("t.mv.db")
    }

    @Test
    @DisplayName("An H2 table is read, and the file is released afterwards")
    fun h2TableIsReadAndReleased() {
        val file = createH2Db()
        val ref = DataSourceReference.Database(
            connection = DatabaseConnectionRef(dbType = DbType.H2, location = file.toString()),
            source = DbSource.Table("wide")
        )
        val result = DefaultDatasetImporter(CredentialResolver { throw ResolverCalled() }).import(ref)
        assertEquals(listOf("A", "B"), result.map { it.name })
        assertContentEquals(doubleArrayOf(1.5, 2.5, 3.5), result[0].data)
        assertFalse(H2Db.isOpen(file), "the reader closes the database it opened")
    }

    @Test
    @DisplayName("An H2 file made under another user is read with the reference's credentials")
    fun h2CredentialsAreUsed() {
        val file = createH2Db(user = "analyst", password = "secret")
        val ref = DataSourceReference.Database(
            connection = DatabaseConnectionRef(
                dbType = DbType.H2, location = file.toString(),
                credentials = CredentialSource.Environment("U", "P")
            ),
            source = DbSource.Table("wide")
        )
        val result = DefaultDatasetImporter(CredentialResolver { DbCredentials("analyst", "secret") }).import(ref)
        assertEquals(2, result.size)
        assertFalse(H2Db.isOpen(file))
    }

    @Test
    @DisplayName("A table is found whatever its case and schema: a quoted mixed-case name, and SCHEMA.TABLE")
    fun h2TableNamesAreResolved() {
        val dir = Files.createTempDirectory("dbreadernames")
        val base = dir.resolve("n")
        java.sql.DriverManager.getConnection("jdbc:h2:$base", "sa", "").use { con ->
            con.createStatement().use { st ->
                st.execute("CREATE TABLE \"tblValue\" (\"x\" DOUBLE PRECISION)")
                st.execute("INSERT INTO \"tblValue\" VALUES (1.0), (2.0)")
                st.execute("CREATE SCHEMA RESULTS")
                st.execute("CREATE TABLE RESULTS.OBS (Y DOUBLE PRECISION)")
                st.execute("INSERT INTO RESULTS.OBS VALUES (3.0), (4.0), (5.0)")
            }
        }
        val file = dir.resolve("n.mv.db")
        val importer = DefaultDatasetImporter(CredentialResolver { throw ResolverCalled() })
        fun read(table: String) = importer.import(
            DataSourceReference.Database(
                connection = DatabaseConnectionRef(dbType = DbType.H2, location = file.toString()),
                source = DbSource.Table(table)
            )
        )
        assertContentEquals(doubleArrayOf(1.0, 2.0), read("tblValue").single().data)
        assertContentEquals(doubleArrayOf(1.0, 2.0), read("TBLVALUE").single().data)
        assertContentEquals(doubleArrayOf(3.0, 4.0, 5.0), read("results.obs").single().data)
        assertFalse(H2Db.isOpen(file))
    }

    @Test
    @DisplayName("A relative H2 location is read from the working directory, as for SQLite")
    fun relativeH2LocationIsTheWorkingDirectory() {
        val dir = Path.of("build", "tmp", "dbreader_rel_${System.nanoTime()}")
        Files.createDirectories(dir)
        try {
            java.sql.DriverManager.getConnection("jdbc:h2:${dir.toAbsolutePath().resolve("r")}", "sa", "").use { con ->
                con.createStatement().use { st ->
                    st.execute("CREATE TABLE wide (a DOUBLE PRECISION)")
                    st.execute("INSERT INTO wide VALUES (7.0)")
                }
            }
            val ref = DataSourceReference.Database(
                connection = DatabaseConnectionRef(dbType = DbType.H2, location = dir.resolve("r.mv.db").toString()),
                source = DbSource.Table("wide")
            )
            val result = DefaultDatasetImporter(CredentialResolver { throw ResolverCalled() }).import(ref)
            assertContentEquals(doubleArrayOf(7.0), result.single().data)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    @DisplayName("H2 credentials that cannot be resolved are reported, not replaced by the default user")
    fun unresolvedH2CredentialsAreReported() {
        val file = createH2Db(user = "analyst", password = "secret")
        val ref = DataSourceReference.Database(
            connection = DatabaseConnectionRef(
                dbType = DbType.H2, location = file.toString(),
                credentials = CredentialSource.Environment("U", "P")
            ),
            source = DbSource.Table("wide")
        )
        val e = assertThrows<ImportException> { DefaultDatasetImporter(CredentialResolver { null }).import(ref) }
        assertTrue(e.message!!.contains("could not be resolved"), e.message)
        assertFalse(H2Db.isOpen(file))
    }
}
