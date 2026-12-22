package ksl.utilities.io.dbutil

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Each embedded engine's file check answers for its own engine: SQLite's by SQLite's file header, H2's by H2's,
 * and Derby's by Derby's directory layout, through both the path and the file forms.
 */
@Suppress("DEPRECATION") // Derby is one of the engines whose files are told apart
class EmbeddedDbIsDatabaseTest {

    @TempDir
    lateinit var dir: Path

    private fun sqliteFile(): Path {
        val db = SQLiteDb.createDatabase("real.db", dir)
        db.executeCommand("create table t (x integer)")
        db.close()
        return dir.resolve("real.db")
    }

    @Suppress("DEPRECATION")
    private fun derbyDirectory(): Path {
        val db = DerbyDb.createDatabase("derbyDb", dir)
        db.executeCommand("create table t (x integer)")
        db.close()
        return dir.resolve("derbyDb")
    }

    private fun h2File(): Path {
        val db = H2Db.createDatabase("h2File", dir)
        db.executeCommand("create table t (x integer)")
        db.close()
        return dir.resolve("h2File.mv.db")
    }

    @Test
    @DisplayName("SQLite's check accepts a SQLite file and a zero-length file")
    fun sqliteAcceptsItsOwnFiles() {
        val real = sqliteFile()
        val empty = Files.createFile(dir.resolve("empty.db"))
        assertTrue(SQLiteDb.isDatabase(real))
        assertTrue(SQLiteDb.isDatabase(real.toFile()))
        assertTrue(SQLiteDb.isDatabase(empty))
        assertTrue(SQLiteDb.isDatabase(empty.toFile()))
    }

    @Test
    @DisplayName("SQLite's check refuses a text file, an H2 file and a Derby directory")
    fun sqliteRefusesOtherFiles() {
        val text = Files.writeString(dir.resolve("notes.txt"), "This is not a database, but it is long enough. ".repeat(10))
        val h2 = h2File()
        val derby = derbyDirectory()
        for (path in listOf(text, h2, derby)) {
            assertFalse(SQLiteDb.isDatabase(path), "path $path")
            assertFalse(SQLiteDb.isDatabase(path.toFile()), "file $path")
        }
    }

    @Test
    @DisplayName("Derby's and H2's checks refuse a SQLite file through the file form")
    @Suppress("DEPRECATION")
    fun otherEnginesRefuseSqliteFile() {
        val real = sqliteFile()
        assertFalse(DerbyDb.isDatabase(real.toFile()))
        assertFalse(H2Db.isDatabase(real.toFile()))
        assertTrue(DerbyDb.isDatabase(derbyDirectory().toFile()))
    }
}
