package ksl.utilities.io.dbutil

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * The schema drop script removes the KSL schema, views and tables, from H2 and Derby databases; other databases are
 * refused.
 */
class DropScriptTest {

    @TempDir
    lateinit var dir: Path

    @Test
    @DisplayName("The drop script removes the KSL schema from an H2 database")
    fun dropsFromH2() {
        val inner = H2Db.createDatabase("dropH2", dir)
        KSLDatabase.executeKSLDbCreationScriptOnDatabase(inner)
        assertTrue(KSLDatabase.canDropKSLSchema(inner))
        KSLDatabase.dropKSLSchema(inner)
        assertFalse(inner.containsSchema(KSLDatabase.SCHEMA_NAME))
        assertFalse(KSLDatabase.canDropKSLSchema(inner))
        inner.close()
    }

    @Test
    @DisplayName("The drop script removes the KSL schema from a Derby database")
    @Suppress("DEPRECATION")
    fun dropsFromDerby() {
        val db = KSLDatabase.createEmbeddedDerbyKSLDatabase("dropDerby", dir)
        assertTrue(KSLDatabase.canDropKSLSchema(db))
        KSLDatabase.dropKSLSchema(db)
        assertFalse(db.containsSchema(KSLDatabase.SCHEMA_NAME))
        db.close()
    }

    @Test
    @DisplayName("SQLite and a database without the schema are refused")
    fun othersRefused() {
        val sqlite = KSLDatabase.createSQLiteKSLDatabase("lite.db", dir)
        assertFalse(KSLDatabase.canDropKSLSchema(sqlite))
        assertThrows(IllegalArgumentException::class.java) { KSLDatabase.dropKSLSchema(sqlite) }
        sqlite.close()
        val plain = H2Db.createDatabase("plain", dir)
        assertFalse(KSLDatabase.canDropKSLSchema(plain))
        assertThrows(IllegalArgumentException::class.java) { KSLDatabase.dropKSLSchema(plain) }
        plain.close()
    }
}
