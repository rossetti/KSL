package ksl.utilities.io.dbutil

import ksl.controls.experiments.DesignedExperiment
import ksl.controls.experiments.Factor
import ksl.controls.experiments.TwoLevelFactor
import ksl.controls.experiments.TwoLevelFactorialDesign
import ksl.examples.book.appendixD.GIGcQueue
import ksl.simulation.Model
import ksl.utilities.moda.AlternativeRankFrequencyData
import ksl.utilities.moda.ModaSnapshot
import ksl.utilities.statistic.FrequencyRecord
import ksl.utilities.statistic.MultipleComparisonAnalyzer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.sql.SQLException

/**
 * In-memory databases: they hold a run's results across the many connections KSL opens, never share tables, free
 * their memory when closed, and serve the simple-table results of the analyzers.
 */
class InMemoryDatabaseTest {

    data class FrequencyRow(var id: Int = 0, var value: Int = 0, var count: Double = 0.0) :
        DbTableData("tblCounts", keyFields = listOf("id"))

    @Test
    @DisplayName("An in-memory database holds a run's results")
    fun holdsResults() {
        val model = Model("InMemory", autoCSVReports = false)
        GIGcQueue(model)
        model.numberOfReplications = 3
        model.lengthOfReplication = 30.0
        val db = model.createInMemoryDatabase()
        model.createDatabaseObserver(db)
        model.simulate()
        assertTrue(db.isInMemory)
        assertEquals("InMemory", db.label)
        assertTrue(db.acrossReplicationViewStatistics.rowsCount() > 0)
        assertEquals(3, db.withinRepViewStatistics.rowsCount() / db.acrossReplicationViewStatistics.rowsCount())
        db.close()
    }

    @Test
    @DisplayName("Two in-memory databases with the same label do not share tables")
    fun sameLabelSeparate() {
        val a = KSLDatabase.createInMemoryKSLDatabase("same")
        val b = KSLDatabase.createInMemoryKSLDatabase("same")
        ResultsFixture.run(a)
        assertTrue(a.acrossReplicationStatistics.rowsCount() > 0)
        assertEquals(0, b.acrossReplicationStatistics.rowsCount())
        assertTrue(a.dbURL != b.dbURL)
        a.close()
        b.close()
    }

    @Test
    @DisplayName("Closing an in-memory database frees it, and nothing can reach it afterwards")
    fun closeFrees() {
        val db = KSLDatabase.createInMemoryKSLDatabase("freed")
        val url = db.dbURL!!
        assertFalse(db.isClosed)
        db.close()
        assertTrue(db.isClosed)
        val raw = H2Db.createInMemoryDatabase("raw")
        raw.close()
        assertThrows(IllegalStateException::class.java) { raw.getConnection() }
        assertThrows(SQLException::class.java) {
            DriverManager.getConnection("$url;IFEXISTS=TRUE", "sa", "").close()
        }
    }

    @Test
    @DisplayName("A label containing a semicolon works, since it never reaches the URL")
    fun semicolonLabel() {
        val db = KSLDatabase.createInMemoryKSLDatabase("a;b")
        assertEquals("a;b", db.label)
        assertFalse(db.dbURL!!.contains("a;b"))
        db.close()
    }

    @Test
    @DisplayName("A designed experiment writes its results to an in-memory database")
    fun designedExperimentInMemory() {
        val model = Model("DesignInMemory", autoCSVReports = false)
        model.numberOfReplications = 2
        model.lengthOfReplication = 20.0
        val queue = GIGcQueue(model, name = "Queue")
        val servers = TwoLevelFactor("Servers", 1.0, 2.0)
        val service = TwoLevelFactor("MeanST", 0.4, 0.5)
        val design = TwoLevelFactorialDesign(setOf(servers, service))
        val db = KSLDatabase.createInMemoryKSLDatabase("design")
        val settings = mapOf<Factor, String>(
            servers to "${queue.name}.numServers",
            service to "${model.name}:ServiceTime.mean"
        )
        val experiment = DesignedExperiment("DesignInMemory", model, settings, design, kslDb = db)
        experiment.simulateAll(numRepsPerDesignPoint = 2)
        assertTrue(db.isInMemory)
        assertEquals(4, db.experimentNames.size)
        db.close()
    }

    @Test
    @DisplayName("A simple in-memory database takes tables with a value property")
    fun simpleTablesWithValue() {
        val db = Database.createInMemorySimpleDb(
            setOf(FrequencyRow(), FrequencyRecord(), AlternativeRankFrequencyData()), "simple"
        )
        db.insertDbDataIntoTable(FrequencyRow(1, 4, 2.0))
        db.insertDbDataIntoTable(FrequencyRecord(id = 1, name = "f", cellLabel = "c", value = 3))
        assertTrue(db.isInMemory)
        val rows = db.getConnection().use { con ->
            con.createStatement().use { st ->
                st.executeQuery("select value, count from tblCounts").use { rs -> rs.next(); rs.getInt(1) to rs.getDouble(2) }
            }
        }
        assertEquals(4 to 2.0, rows)
        db.close()
    }

    @Test
    @DisplayName("Each of the four analyzers writes its results to an in-memory database")
    fun analyzersInMemory() {
        val data = mapOf(
            "A" to doubleArrayOf(1.0, 2.0, 3.0, 4.0),
            "B" to doubleArrayOf(2.0, 3.0, 4.0, 5.0),
            "C" to doubleArrayOf(3.0, 4.0, 5.0, 6.0)
        )
        val mca = MultipleComparisonAnalyzer(data, "mca")
        val mcaDb = mca.resultsAsInMemoryDatabase("mca")
        assertTrue(mcaDb.isInMemory)
        assertTrue(mcaDb.containsTable("tblObservations", "PUBLIC"))
        mcaDb.close()
        val moda = ModaFixture.additiveModel()
        val modaDb = moda.resultsAsInMemoryDatabase("moda")
        assertTrue(modaDb.containsTable("tblRankFrequency", "PUBLIC"))
        modaDb.close()
        val snapshotDb = ModaSnapshot.of(moda).resultsAsInMemoryDatabase("snapshot")
        assertTrue(snapshotDb.containsTable("tblOverall", "PUBLIC"))
        snapshotDb.close()
        val analyzerDb = ModaFixture.analyzer().resultsAsInMemoryDatabase("analyzer")
        assertTrue(analyzerDb.containsTable("tblOverallRankFrequency", "PUBLIC"))
        analyzerDb.close()
    }
}
