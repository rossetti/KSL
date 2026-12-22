package ksl.utilities.io.dbutil

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * An H2 database lists only its own tables and views, not H2's system tables.
 */
class MetadataSystemTablesTest {

    @Test
    @DisplayName("An H2 database lists only its own tables and views")
    fun onlyOwnTables() {
        val db = H2Db.createInMemoryDatabase("meta")
        db.executeCommand("create table t (x integer)")
        db.executeCommand("create view v as select x from t")
        val tables = DatabaseIfc.dbTablesFromMetaData(db.longLastingConnection).map { it.schemaName to it.tableName }
        val views = DatabaseIfc.dbViewsFromMetaData(db.longLastingConnection).map { it.schemaName to it.tableName }
        assertEquals(listOf("PUBLIC" to "T"), tables)
        assertEquals(listOf("PUBLIC" to "V"), views)
        assertEquals(mapOf<String?, List<String>>("PUBLIC" to listOf("T")), db.userDefinedTables)
        db.close()
    }
}
