package ksl.utilities.io.dbutil

import ksl.utilities.io.KSLFileUtil
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KSLDatabaseCloseTest {

    @TempDir lateinit var dir: Path

    @Test
    @DisplayName("Closing an SQLite database closes its connection and releases the file")
    fun closingSQLiteReleasesTheFile() {
        val db = KSLDatabase.createSQLiteKSLDatabase("sqliteClose", dir)
        KSLDatabase(db)                                   // exercises the real schema path
        assertFalse(db.longLastingConnection.isClosed, "the connection is open before close()")
        db.close()
        assertTrue(db.longLastingConnection.isClosed, "the connection is closed after close()")   // all platforms
        assertTrue(Files.deleteIfExists(dir.resolve("sqliteClose")), "the file is deletable after close()") // Windows
    }

    @Test
    @DisplayName("Closing a Derby database stops its engine and releases its files")
    @Suppress("DEPRECATION")
    fun closingDerbyStopsTheEngine() {
        val db = KSLDatabase.createEmbeddedDerbyKSLDatabase("derbyClose", dir)
        KSLDatabase(db)
        val dbDir = dir.resolve("derbyClose")             // Derby stores a database as a directory
        assertTrue(Files.exists(dbDir.resolve("db.lck")), "a booted Derby database holds db.lck")
        db.close()
        assertFalse(Files.exists(dbDir.resolve("db.lck")), "Derby removes db.lck when the database shuts down")
        // Shutting down a database that is not booted is refused as not found (XJ004), while a booted one
        // shuts down (08006): so this asks Derby whether close() really stopped it.
        val e = assertFailsWith<SQLException> { DriverManager.getConnection("jdbc:derby:$dbDir;shutdown=true") }
        assertEquals("XJ004", e.sqlState, "Derby reports the database not booted")
        KSLFileUtil.deleteDirectory(dbDir.toFile())
        assertTrue(!Files.exists(dbDir), "the Derby database dir is removable after close()")
    }

    @Test
    @DisplayName("Closing an H2 file database releases its file")
    fun closingH2ReleasesTheFile() {
        val kdb = KSLDatabase.createH2KSLDatabase("h2Close", dir)
        val file = dir.resolve("h2Close.mv.db")
        assertTrue(H2Db.isOpen(file), "the file is open before close()")
        kdb.close()
        assertTrue(kdb.isClosed)
        assertFalse(H2Db.isOpen(file), "the file is released after close()")
        assertTrue(Files.deleteIfExists(file), "the file is deletable after close()")
    }

    @Test
    @DisplayName("Closing an in-memory database frees it")
    fun closingInMemoryFreesIt() {
        val kdb = KSLDatabase.createInMemoryKSLDatabase("memClose")
        val url = kdb.dbURL!!
        kdb.close()
        assertTrue(kdb.isClosed)
        // IFEXISTS keeps the connection from creating a new, empty database under the same name
        assertFailsWith<SQLException> { DriverManager.getConnection("$url;IFEXISTS=TRUE", "sa", "").close() }
    }

    @Test
    @DisplayName("Close is idempotent and reachable through the KSLDatabase delegate")
    fun closeIsIdempotent() {
        val kdb = KSLDatabase(KSLDatabase.createSQLiteKSLDatabase("idem", dir))
        kdb.close()   // KSLDatabase.close() delegates to the underlying Database via DatabaseIOIfc
        kdb.close()   // second call must be a no-op, not throw
    }
}
