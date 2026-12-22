package ksl.utilities.io.dbutil

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Saving an H2 database to a file: an exact copy that reopens as a results database, stores its tables on disk
 * rather than in the heap, and continues its identity keys; other engines are refused.
 */
class SaveToFileTest {

    @TempDir
    lateinit var dir: Path

    @Test
    @DisplayName("An in-memory results database saved to a file reopens with the same results and continues its keys")
    fun savedReopensEqual() {
        val memory = KSLDatabase.createInMemoryKSLDatabase("saved")
        ResultsFixture.run(memory)
        val file = memory.saveToFile(dir.resolve("saved"))
        assertEquals(dir.resolve("saved.mv.db").toAbsolutePath().normalize(), file)
        assertFalse(H2Db.isOpen(file), "a saved file is closed once written")
        val reopened = KSLDatabase.openH2KSLDatabase(file)
        ResultsFixture.assertSameResults(memory, reopened)
        reopened.close()
        assertFalse(H2Db.isOpen(file), "a reopened saved file closes with its database")
        val again = KSLDatabase.openH2KSLDatabase(file)
        ResultsFixture.run(again, experimentName = "secondExperiment")
        again.close()
        val plain = H2Db.openDatabase(file)
        val ids = plain.getConnection().use { con ->
            con.createStatement().use { st ->
                st.executeQuery("select exp_id from KSL_DB.EXPERIMENT order by exp_id").use { rs ->
                    buildList { while (rs.next()) add(rs.getInt(1)) }
                }
            }
        }
        assertEquals(listOf(1, 2), ids)
        plain.close()
        memory.close()
    }

    @Test
    @DisplayName("Every table of a saved file is stored on disk, not in the heap")
    fun savedTablesAreCached() {
        val memory = KSLDatabase.createInMemoryKSLDatabase("cached")
        val file = memory.saveToFile(dir.resolve("cached"))
        memory.close()
        val db = H2Db.openDatabase(file)
        val types = db.getConnection().use { con ->
            con.createStatement().use { st ->
                st.executeQuery(
                    "select distinct storage_type from information_schema.tables where table_schema = 'KSL_DB' " +
                            "and table_type = 'BASE TABLE'"
                ).use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
            }
        }
        assertEquals(setOf("CACHED"), types)
        db.close()
    }

    @Test
    @DisplayName("A target path containing a quote is written")
    fun quoteInPath() {
        val memory = KSLDatabase.createInMemoryKSLDatabase("quoted")
        val target = Files.createDirectories(dir.resolve("it's here")).resolve("results")
        val file = memory.saveToFile(target)
        assertTrue(Files.exists(file))
        memory.close()
        KSLDatabase.openH2KSLDatabase(file).close()
    }

    @Test
    @DisplayName("An existing database is refused unless replaced, and a file database saves too")
    fun existingRefusedUnlessReplaced() {
        val memory = KSLDatabase.createInMemoryKSLDatabase("twice")
        memory.saveToFile(dir.resolve("twice"))
        assertThrows(IllegalArgumentException::class.java) { memory.saveToFile(dir.resolve("twice")) }
        memory.saveToFile(dir.resolve("twice"), replace = true)
        memory.close()
        val onFile = KSLDatabase.createH2KSLDatabase("fileSource", dir)
        val copy = onFile.saveToFile(dir.resolve("fileCopy"))
        assertTrue(Files.exists(copy))
        onFile.close()
    }

    @Test
    @DisplayName("SQLite and Derby databases cannot be saved to a file")
    @Suppress("DEPRECATION")
    fun otherEnginesRefused() {
        val sqlite = KSLDatabase(KSLDatabase.createSQLiteKSLDatabase("lite.db", dir))
        assertFalse(sqlite.canSaveToFile)
        assertThrows(IllegalArgumentException::class.java) { sqlite.saveToFile(dir.resolve("fromLite")) }
        sqlite.close()
        val derby = DerbyDb.createDatabase("derbyDb", dir)
        assertFalse(derby.canSaveToFile)
        assertThrows(IllegalArgumentException::class.java) { derby.saveToFile(dir.resolve("fromDerby")) }
        derby.close()
    }
}
