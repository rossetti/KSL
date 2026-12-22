package ksl.utilities.statistic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class StatisticPercentileTest {

    private fun data() = doubleArrayOf(4.0, 1.0, 3.0, 2.0, 5.0)

    @Test
    @DisplayName("A probability of 0 or 1 gives the minimum or the maximum")
    fun theEndsGiveTheExtremes() {
        assertEquals(1.0, Statistic.quantile(data(), 0.0))
        assertEquals(5.0, Statistic.quantile(data(), 1.0))
        assertEquals(1.0, Statistic.percentile(data(), 0.0))
        assertEquals(5.0, Statistic.percentile(data(), 1.0))
        val sorted = data().sortedArray()
        assertEquals(5.0, Statistic.quantileFromSortedData(sorted, 1.0))
        assertEquals(listOf(1.0, 5.0), Statistic.quantiles(data(), doubleArrayOf(0.0, 1.0)).toList())
        assertEquals(listOf(1.0, 5.0), Statistic.quantilesFromSortedData(sorted, doubleArrayOf(0.0, 1.0)).toList())
        val box = BoxPlotSummary(data())
        assertEquals(1.0, box.quantile(0.0))
        assertEquals(5.0, box.quantile(1.0))
        assertEquals(1.0, box.percentile(0.0))
        assertEquals(5.0, box.percentile(1.0))
    }

    @Test
    @DisplayName("A negative, above-one or NaN probability is refused")
    fun probabilitiesOutsideTheRangeAreRefused() {
        for (p in listOf(-0.1, 1.1, Double.NaN)) {
            assertThrows<IllegalArgumentException>("quantile $p") { Statistic.quantile(data(), p) }
            assertThrows<IllegalArgumentException>("percentile $p") { Statistic.percentile(data(), p) }
            assertThrows<IllegalArgumentException>("sorted $p") { Statistic.quantileFromSortedData(data().sortedArray(), p) }
            assertThrows<IllegalArgumentException>("quantiles $p") { Statistic.quantiles(data(), doubleArrayOf(0.5, p)) }
            assertThrows<IllegalArgumentException>("sorted quantiles $p") {
                Statistic.quantilesFromSortedData(data().sortedArray(), doubleArrayOf(p))
            }
            val box = BoxPlotSummary(data())
            assertThrows<IllegalArgumentException>("box quantile $p") { box.quantile(p) }
            assertThrows<IllegalArgumentException>("box percentile $p") { box.percentile(p) }
        }
    }
}
