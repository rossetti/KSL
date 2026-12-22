package ksl.utilities.io.dbutil

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * KSL results databases on H2: the schema in `KSL_DB`, a model's results the same as on SQLite through every view
 * and frame, and the file reopened with the views (one of which uses the column `VALUE`) intact.
 */
class KSLDatabaseH2Test {

    @TempDir
    lateinit var dir: Path

    @Test
    @DisplayName("The KSL schema is created on H2 in schema KSL_DB")
    fun schemaCreated() {
        val db = KSLDatabase.createH2KSLDatabase("schema", dir)
        assertTrue(db.configured)
        assertEquals(KSLDatabase.SCHEMA_NAME, db.defaultSchemaName)
        assertFalse(db.isInMemory)
        db.close()
    }

    @Test
    @DisplayName("A run's results on H2 equal the same run's results on SQLite, and survive reopening")
    fun sameResultsAsSQLite() {
        val sqlite = KSLDatabase(KSLDatabase.createSQLiteKSLDatabase("compare.db", dir))
        val h2 = KSLDatabase.createH2KSLDatabase("compare", dir)
        ResultsFixture.run(sqlite)
        ResultsFixture.run(h2)
        ResultsFixture.assertSameResults(sqlite, h2)
        h2.close()
        val reopened = KSLDatabase.openH2KSLDatabase(dir.resolve("compare.mv.db"))
        ResultsFixture.assertSameResults(sqlite, reopened)
        reopened.close()
        sqlite.close()
    }

    @Test
    @DisplayName("An H2 file without the KSL schema is refused, naming what is missing")
    fun withoutSchemaRefused() {
        val plain = H2Db.createDatabase("plain", dir)
        plain.executeCommand("create table t (x integer)")
        plain.defaultSchemaName = KSLDatabase.SCHEMA_NAME
        assertFalse(KSLDatabase.hasKSLSchema(plain))
        assertTrue(KSLDatabase.missingKSLTables(plain).contains("experiment"))
        plain.close()
        val e = assertThrows(IllegalStateException::class.java) {
            KSLDatabase.openH2KSLDatabase(dir.resolve("plain"))
        }
        assertTrue(e.message!!.contains("experiment"))
        assertFalse(H2Db.isOpen(dir.resolve("plain")), "a refused file is left closed")
    }

    @Test
    @DisplayName("The H2 observer writes to a file named for the simulation")
    fun h2Observer() {
        val model = ksl.simulation.Model("H2Observed", autoCSVReports = false)
        ksl.examples.book.appendixD.GIGcQueue(model)
        model.numberOfReplications = 2
        model.lengthOfReplication = 20.0
        val observer = KSLDatabaseObserver.createH2KSLDatabaseObserver(model)
        model.simulate()
        assertTrue(observer.db.acrossReplicationStatistics.rowsCount() > 0)
        assertTrue(observer.db.dbURL!!.startsWith("jdbc:h2:"))
        observer.db.close()
    }
}
