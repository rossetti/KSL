package ksl.utilities.moda

import ksl.utilities.io.dbutil.WithinRepViewData
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class MODAAnalyzerReplicationsTest {

    private fun records(alternative: String, values: List<Double>): List<WithinRepViewData> =
        values.mapIndexed { i, v ->
            WithinRepViewData(
                exp_name = alternative, run_name = alternative, num_reps = values.size, start_rep_id = 1,
                last_rep_id = values.size, stat_name = "Cost", rep_id = i + 1, rep_value = v
            )
        }

    @Test
    @DisplayName("An alternative run for more replications than the fewest is scored on its first replications, not left out")
    fun alternativesAreTrimmedToTheCommonReplications() {
        val data = records("A", listOf(1.0, 2.0, 3.0, 40.0, 50.0)) + records("B", listOf(4.0, 5.0, 6.0))
        val analyzer = MODAAnalyzer(setOf("A", "B"), setOf(MODAAnalyzerData("Cost")), data)
        val performance = analyzer.replicationPerformance()
        assertEquals(setOf("A", "B"), performance.keys)
        assertArrayEquals(doubleArrayOf(1.0, 2.0, 3.0), performance.getValue("A").getValue("Cost"))
        assertArrayEquals(doubleArrayOf(4.0, 5.0, 6.0), performance.getValue("B").getValue("Cost"))
        assertEquals(3, analyzer.replicationsScored)
    }
}
