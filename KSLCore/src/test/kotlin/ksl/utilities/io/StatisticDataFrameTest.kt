package ksl.utilities.io

import ksl.utilities.distributions.fitting.PDFModeler
import ksl.utilities.statistic.BoxPlotSummary
import ksl.utilities.statistic.Statistic
import org.jetbrains.kotlinx.dataframe.api.toList
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 *  The two-column frames built from a statistic and from a box plot summary hold the statistic's names in the
 *  first column and its values in the second, under the column names their KDoc states.
 */
class StatisticDataFrameTest {

    private val data = doubleArrayOf(2.0, 4.0, 4.0, 5.0, 7.0, 9.0, 10.0, 12.0, 13.0, 18.0, 21.0, 25.0)

    @Test
    @DisplayName("A statistic's frame has a Statistic column and a Value column holding its statistics")
    fun statFrameWithDefaultLabel() {
        val statistic = Statistic(data)
        val expected = statistic.statisticsAsMap
        val df = statistic.toStatDataFrame()
        assertEquals(listOf("Statistic", "Value"), df.columnNames())
        assertEquals(expected.keys.toList(), df["Statistic"].toList())
        assertEquals(expected.values.toList(), df["Value"].toList())
    }

    @Test
    @DisplayName("A statistic's frame names its value column by the label given")
    fun statFrameWithCustomLabel() {
        val statistic = Statistic(data)
        val df = statistic.toStatDataFrame(valueLabel = "Time in System")
        assertEquals(listOf("Statistic", "Time in System"), df.columnNames())
        assertEquals(statistic.statisticsAsMap.values.toList(), df["Time in System"].toList())
    }

    @Test
    @DisplayName("A box plot summary's frame has a Box Plot Statistic column and a Value column")
    fun boxPlotFrame() {
        val summary = BoxPlotSummary(data)
        val expected = summary.asMap()
        val df = summary.toDataFrame()
        assertEquals(listOf("Box Plot Statistic", "Value"), df.columnNames())
        assertEquals(expected.keys.toList(), df["Box Plot Statistic"].toList())
        assertEquals(expected.values.toList(), df["Value"].toList())
    }

    @Test
    @DisplayName("The PDF modeler's statistical summary is produced")
    fun pdfModelerStatisticalSummaryRuns() {
        val html = PDFModeler(data).htmlStatisticalSummary()
        assertTrue(html.contains("Statistical Summary"))
    }
}
