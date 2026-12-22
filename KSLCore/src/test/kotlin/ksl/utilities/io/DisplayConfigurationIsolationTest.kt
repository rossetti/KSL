package ksl.utilities.io

import ksl.utilities.distributions.fitting.PDFModeler
import ksl.utilities.statistic.OLSRegression
import ksl.utilities.statistic.RegressionData
import org.jetbrains.kotlinx.dataframe.io.DisplayConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 *  DataFrame's `DisplayConfiguration.DEFAULT` is one shared object that every HTML table in the JVM reads, so
 *  KSL's HTML summaries must leave it as they found it.
 */
class DisplayConfigurationIsolationTest {

    private val data = doubleArrayOf(
        2.1, 4.3, 4.0, 5.2, 7.7, 9.1, 10.4, 12.0, 13.3, 18.2, 21.5, 25.0, 3.3, 6.1, 8.8, 11.9, 14.2, 16.0, 19.4, 23.1
    )

    private fun limits(): Pair<Int?, Int?> =
        DisplayConfiguration.DEFAULT.rowsLimit to DisplayConfiguration.DEFAULT.cellContentLimit

    @Test
    @DisplayName("The PDF modeler's statistical summary leaves the shared display configuration unchanged")
    fun pdfStatisticalSummary() {
        val before = limits()
        PDFModeler(data).htmlStatisticalSummary()
        assertEquals(before, limits())
    }

    @Test
    @DisplayName("The PDF modeler's scoring summary leaves the shared display configuration unchanged")
    fun pdfScoringSummary() {
        val before = limits()
        val modeler = PDFModeler(data)
        modeler.htmlScoringSummary(modeler.estimateAndEvaluateScores())
        assertEquals(before, limits())
    }

    @Test
    @DisplayName("A regression's HTML results leave the shared display configuration unchanged")
    fun regressionResults() {
        val before = limits()
        val x = Array(data.size) { i -> doubleArrayOf(i.toDouble(), (i % 3).toDouble()) }
        val y = DoubleArray(data.size) { i -> 1.0 + 2.0 * i + data[i] }
        OLSRegression(RegressionData(y, x)).htmlResults()
        assertEquals(before, limits())
    }
}
