package ksl.utilities.io.dbutil

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * A closed database refuses new connections, and says that it is closed.
 */
class DatabaseClosedTest {

    @TempDir
    lateinit var dir: Path

    @Test
    @DisplayName("A closed SQLite database refuses new connections")
    fun closedSQLiteRefusesConnections() {
        val db = SQLiteDb.createDatabase("closed", dir)
        assertFalse(db.isClosed)
        db.getConnection().use { }
        db.close()
        assertTrue(db.isClosed)
        assertThrows(IllegalStateException::class.java) { db.getConnection() }
    }

    @Test
    @DisplayName("A KSL database reports that its database is closed")
    fun kslDatabaseReportsClosed() {
        val kdb = KSLDatabase(KSLDatabase.createSQLiteKSLDatabase("closedKsl", dir))
        assertFalse(kdb.isClosed)
        kdb.close()
        assertTrue(kdb.isClosed)
    }
}
