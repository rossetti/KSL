package ksl.utilities.io.dbutil

import ksl.utilities.io.KSL
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager

/**
 * H2 as an embedded database: creating, opening, finding, checking and deleting H2 files, files held open by this JVM
 * or by another, and table classes whose property names H2 does not allow.
 */
@Suppress("DEPRECATION") // a Derby directory is one of the files H2 must refuse
class H2DbTest {

    @TempDir
    lateinit var dir: Path

    data class YearData(var id: Int = 0, var year: Int = 0) : DbTableData("tblYear", keyFields = listOf("id"))

    data class ValueTableData(var id: Int = 0, var value: Double = 0.0, var count: Double = 0.0) :
        DbTableData("tblValue", keyFields = listOf("id"))

    @Test
    @DisplayName("A created database is a single .mv.db file that opens, exists and is deleted")
    fun createOpenExistsDelete() {
        val db = H2Db.createDatabase("life", dir)
        db.executeCommand("create table t (x integer)")
        db.executeCommand("insert into t (x) values (7)")
        assertEquals(dir.resolve("life.mv.db"), db.pathToDbFile)
        assertTrue(Files.isRegularFile(dir.resolve("life.mv.db")))
        db.close()
        assertTrue(H2Db.databaseExists("life", dir))
        assertTrue(H2Db.databaseExists("life.mv.db", dir))
        val again = H2Db.openDatabase("life", dir)
        assertTrue(again.containsTable("T", "PUBLIC"))
        again.close()
        H2Db.deleteDatabase("life", dir)
        assertFalse(H2Db.databaseExists("life", dir))
        assertFalse(Files.exists(dir.resolve("life.mv.db")))
    }

    @Test
    @DisplayName("The file check accepts H2 files and refuses trace, SQLite, text and Derby files")
    @Suppress("DEPRECATION")
    fun isDatabaseByHeader() {
        H2Db.createDatabase("h2", dir).use { it.executeCommand("create table t (x integer)") }
        val sqlite = SQLiteDb.createDatabase("lite.db", dir)
        sqlite.executeCommand("create table t (x integer)")
        sqlite.close()
        val text = Files.writeString(dir.resolve("notes.txt"), "H:1, not an H2 file")
        val trace = Files.writeString(dir.resolve("h2.trace.db"), "a trace")
        val derby = DerbyDb.createDatabase("derbyDb", dir)
        derby.close()
        assertTrue(H2Db.isDatabase(dir.resolve("h2.mv.db")))
        for (path in listOf(trace, dir.resolve("lite.db"), text, dir.resolve("derbyDb"))) {
            assertFalse(H2Db.isDatabase(path), "$path")
        }
    }

    @Test
    @DisplayName("A file open in this JVM is open, refuses deletion, and is still a database")
    fun openInThisJvm() {
        val db = H2Db.createDatabase("held", dir)
        db.executeCommand("create table t (x integer)")
        assertTrue(H2Db.isOpen(dir.resolve("held")))
        assertTrue(H2Db.isOpen(dir.resolve("held.mv.db")))
        assertTrue(H2Db.isDatabase(dir.resolve("held.mv.db")))
        assertThrows(IllegalStateException::class.java) { H2Db.deleteDatabase("held", dir) }
        db.close()
        assertFalse(H2Db.isOpen(dir.resolve("held")))
        H2Db.deleteDatabase("held", dir)
    }

    @Test
    @DisplayName("A file held by another JVM is open, a database, and cannot be re-created; checking it here keeps its lock")
    fun openInAnotherJvm() {
        H2Db.createDatabase("shared", dir).close()
        val base = dir.resolve("shared")
        H2LockHolder.hold(base).use {
            assertTrue(H2Db.isOpen(base))
            assertTrue(H2Db.isDatabase(dir.resolve("shared.mv.db")))
            assertThrows(IllegalStateException::class.java) { H2Db.createDatabase("shared", dir) }
            assertThrows(IllegalStateException::class.java) { H2Db.deleteDatabase("shared", dir) }
            val e = assertThrows(IllegalStateException::class.java) { H2Db.openDatabase(base) }
            assertTrue(e.message!!.contains("in use"), e.message)
            assertThrows(IllegalStateException::class.java) { H2Db.openDatabaseReadOnly(base) }
            // the checks above must not have released the other JVM's lock
            assertTrue(H2Db.isOpen(base))
        }
        assertFalse(H2Db.isOpen(base))
    }

    @Test
    @DisplayName("After the checks run on a file open in this JVM, another JVM still finds it locked")
    fun checksKeepThisJvmsLock() {
        val db = H2Db.createDatabase("mine", dir)
        db.executeCommand("create table t (x integer)")
        assertTrue(H2Db.isOpen(dir.resolve("mine")))
        assertTrue(H2Db.isDatabase(dir.resolve("mine.mv.db")))
        val failure = runCatching { H2LockHolder.hold(dir.resolve("mine")).close() }
        assertTrue(failure.isFailure, "another JVM opened a file this JVM holds")
        db.close()
    }

    @Test
    @DisplayName("Re-creating a file held by an earlier database in this JVM closes that one and succeeds")
    fun recreateHeldInThisJvm() {
        val first = H2Db.createDatabase("again", dir)
        first.executeCommand("create table t (x integer)")
        val second = H2Db.createDatabase("again", dir)
        assertTrue(first.isClosed)
        assertFalse(second.isClosed)
        assertFalse(second.containsTable("T", "PUBLIC"))
        second.close()
    }

    @Test
    @DisplayName("A relative path resolves against the KSL database directory")
    fun relativePath() {
        val name = "h2_relative_${System.nanoTime()}"
        val db = H2Db.createDatabase(name, Path.of("."))
        try {
            assertEquals(KSL.dbDir.resolve(name).toAbsolutePath().normalize().resolveSibling("$name.mv.db"), db.pathToDbFile)
        } finally {
            db.close()
            H2Db.deleteDatabase(name, KSL.dbDir)
        }
    }

    @Test
    @DisplayName("A path containing a semicolon is refused")
    fun semicolonRefused() {
        assertFalse(H2Db.isValidPath(dir.resolve("a;b")))
        assertTrue(H2Db.isValidPath(dir.resolve("ab")))
        assertThrows(IllegalArgumentException::class.java) { H2Db.createDatabase("a;b", dir) }
    }

    @Test
    @DisplayName("A file made by another tool under another user opens with that user's credentials")
    fun otherUser() {
        val base = dir.resolve("tool").toAbsolutePath()
        DriverManager.getConnection("jdbc:h2:$base", "analyst", "secret").use { con ->
            con.createStatement().use { it.execute("create table t (x integer)") }
        }
        assertTrue(H2Db.isDatabase(dir.resolve("tool.mv.db")))
        val db = H2Db.openDatabase(base, "analyst", "secret")
        assertTrue(db.containsTable("T", "PUBLIC"))
        db.close()
    }

    @Test
    @DisplayName("Property names H2 does not allow are listed and refused; value and count are allowed")
    fun reservedPropertyNames() {
        val reserved = H2Db.reservedPropertyNames(setOf(YearData(), ValueTableData()))
        assertEquals(mapOf("tblYear" to listOf("year")), reserved)
        val db = H2Db.createDatabase("names", dir)
        val e = assertThrows(IllegalArgumentException::class.java) { db.createSimpleDbTables(setOf(YearData())) }
        assertTrue(e.message!!.contains("year"))
        db.createSimpleDbTables(setOf(ValueTableData()))
        db.insertDbDataIntoTable(ValueTableData(1, 2.5, 3.0))
        assertTrue(db.containsTable("tblValue", "PUBLIC"))
        db.close()
    }

    @Test
    @DisplayName("A simple database of type H2 is an H2 file")
    fun simpleDbOfTypeH2() {
        val db = Database.createSimpleDb(setOf(ValueTableData()), "simple", dir, dbType = EmbeddedDbType.H2)
        assertTrue(db is H2Db)
        assertTrue(Files.exists(dir.resolve("simple.mv.db")))
        db.close()
    }

    @Test
    @DisplayName("A simple H2 database whose tables cannot be made is closed, not left holding its file")
    fun simpleDbFailureReleasesFile() {
        assertThrows(IllegalArgumentException::class.java) {
            Database.createSimpleDb(setOf(YearData()), "refused", dir, dbType = EmbeddedDbType.H2)
        }
        assertFalse(H2Db.isOpen(dir.resolve("refused")), "the file is released")
        H2Db.deleteDatabase("refused", dir)
    }

    @Test
    @DisplayName("Replacing a saved file leaves only the new database, with no staging files")
    fun replaceLeavesNoStagingFiles() {
        val first = H2Db.createInMemoryDatabase("first")
        first.executeCommand("create table t (x integer)")
        first.executeCommand("insert into t values (1)")
        first.saveToFile(dir.resolve("kept"))
        first.close()
        val second = H2Db.createInMemoryDatabase("second")
        second.executeCommand("create table t (x integer)")
        second.executeCommand("insert into t values (2)")
        second.saveToFile(dir.resolve("kept"), replace = true)
        second.close()
        val names = Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList() }
        assertEquals(listOf("kept.mv.db"), names.filter { it.startsWith("kept") })
        val reopened = H2Db.openDatabase(dir.resolve("kept"))
        val x = reopened.getConnection().use { c -> c.createStatement().use { st ->
            st.executeQuery("select x from t").use { rs -> rs.next(); rs.getInt(1) } } }
        assertEquals(2, x)
        reopened.close()
    }
}
