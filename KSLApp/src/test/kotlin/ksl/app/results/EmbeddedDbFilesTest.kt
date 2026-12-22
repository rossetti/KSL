package ksl.app.results

import ksl.app.results.EmbeddedDbFiles.Kind
import ksl.utilities.io.dbutil.H2Db
import ksl.utilities.io.dbutil.SQLiteDb
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

/**
 * Each kind of embedded database is recognized by what is on disk, whatever the file is named.
 */
class EmbeddedDbFilesTest {

    @TempDir
    lateinit var dir: Path

    @Test
    @DisplayName("A SQLite file, an H2 file and a Derby directory are each recognized, whatever their names")
    fun eachKindByContent() {
        SQLiteDb.createDatabase("lite.bin", dir).use { it.executeCommand("create table t (x integer)") }
        H2Db.createDatabase("h2db", dir).use { it.executeCommand("create table t (x integer)") }
        val derby = Files.createDirectories(dir.resolve("derbyDir"))
        Files.writeString(derby.resolve("service.properties"), "derby.serviceProtocol=org.apache.derby.database.Database\n")
        assertEquals(Kind.SQLITE, EmbeddedDbFiles.kindOf(dir.resolve("lite.bin")))
        assertEquals(Kind.H2, EmbeddedDbFiles.kindOf(dir.resolve("h2db.mv.db")))
        assertEquals(Kind.DERBY, EmbeddedDbFiles.kindOf(derby))
    }

    @Test
    @DisplayName("A trace file, a text file, an empty file, a plain directory and a missing path are none")
    fun othersAreNone() {
        val trace = Files.writeString(dir.resolve("h2db.trace.db"), "2026-12-22 trace line\n")
        val text = Files.writeString(dir.resolve("notes.db"), "not a database\n")
        val empty = Files.createFile(dir.resolve("empty.db"))
        val plain = Files.createDirectories(dir.resolve("plain"))
        for (path in listOf(trace, text, empty, plain, dir.resolve("missing.db"))) {
            assertEquals(Kind.NONE, EmbeddedDbFiles.kindOf(path), path.fileName.toString())
        }
    }
}
