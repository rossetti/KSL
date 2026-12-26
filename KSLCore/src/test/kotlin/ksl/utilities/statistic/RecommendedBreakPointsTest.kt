/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2026  Manuel D. Rossetti, rossetti@uark.edu
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package ksl.utilities.statistic

import ksl.utilities.distributions.fitting.PDFModeler
import ksl.utilities.distributions.fitting.estimators.NormalMLEParameterEstimator
import ksl.utilities.distributions.fitting.mixture.MixtureModeler
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The recommended break points bin every observation they were recommended for, the largest one included. */
class RecommendedBreakPointsTest {

    /** 60 recorded times in half units. The largest, 12, is a multiple of the bin width from the smallest. */
    private val times: DoubleArray = listOf(
        4.0 to 2, 4.5 to 10, 5.0 to 9, 5.5 to 8, 6.0 to 8, 6.5 to 6, 7.0 to 5, 7.5 to 4,
        8.0 to 2, 8.5 to 1, 9.0 to 1, 9.5 to 1, 10.0 to 1, 11.0 to 1, 12.0 to 1
    ).flatMap { (x, n) -> List(n) { x } }.toDoubleArray()

    private fun checkAgainstSample(data: DoubleArray, s: StatisticIfc) {
        val sample = Statistic(data)
        assertEquals(sample.count, s.count)
        assertEquals(sample.max, s.max)
        assertEquals(sample.average, s.average, 1.0e-10)
        assertEquals(sample.variance, s.variance, 1.0e-10)
    }

    @Test
    @DisplayName("a histogram bins a largest observation that ends the last bin")
    fun theLargestObservationIsBinned() {
        val h = Histogram.create(times)
        assertEquals(0.0, h.overFlowCount)
        checkAgainstSample(times, h)
        assertContentEquals(doubleArrayOf(4.0, 6.0, 8.0, 10.0, 12.0, 14.0), h.breakPoints)
    }

    @Test
    @DisplayName("the fitting classes describe and fit every observation")
    fun fittingUsesEveryObservation() {
        val modeler = PDFModeler(times)
        checkAgainstSample(times, modeler.statistics)
        checkAgainstSample(times, MixtureModeler(times).statistics)
        assertEquals(
            NormalMLEParameterEstimator.estimateParameters(times, Statistic(times)).parameters.toString(),
            NormalMLEParameterEstimator.estimateParameters(times, modeler.statistics).parameters.toString()
        )
    }

    @Test
    @DisplayName("a cached histogram keeps every observation it was configured from")
    fun aCachedHistogramKeepsItsObservations() {
        val h = CachedHistogram(times, cacheSize = times.size)
        assertEquals(0.0, h.overFlowCount)
        assertEquals(times.size.toDouble(), h.count)
    }

    @Test
    @DisplayName("break points that already end past the largest observation are unchanged")
    fun otherBreakPointsAreUnchanged() {
        val data = times.copyOf().also { it[it.lastIndex] = 11.5 }
        assertContentEquals(doubleArrayOf(4.0, 6.0, 8.0, 10.0, 12.0), Histogram.recommendBreakPoints(data))
    }

    @Test
    @DisplayName("data that span very little get a reasonable number of bins")
    fun smallValuesGetAReasonableNumberOfBins() {
        val r = Random(12345)
        val base = DoubleArray(60) { r.nextDouble() }
        for (shift in listOf(0.0, -0.5, 3.0, -250.0)) for (power in 1..5) {
            val scale = Math.pow(10.0, -power.toDouble())
            val data = DoubleArray(base.size) { shift + base[it] * scale }
            val h = Histogram.create(data)
            assertEquals(60.0, h.count, "shift $shift, scale $scale")
            assertTrue(h.bins.size in 3..30, "shift $shift, scale $scale: ${h.bins.size} bins")
            val s = Statistic(data)
            val bins = Histogram.recommendNumBins(s.count, s.min, s.max, s.standardDeviation)
            assertTrue(bins in 3..30, "shift $shift, scale $scale: $bins bins recommended")
            val manual = Histogram.create(s.min, bins, Histogram.recommendBinWidth(s.count, s.standardDeviation))
            manual.collect(data)
            assertEquals(60.0, manual.count, "number of bins, shift $shift, scale $scale")
        }
    }

    @Test
    @DisplayName("break points of data that span more than 0.1 start and end on whole numbers")
    fun otherDataKeepWholeNumbers() {
        val points = Histogram.recommendBreakPoints(doubleArrayOf(2.25, 2.3, 2.35, 2.4, 2.45))
        assertEquals(2.0, points.first())
        assertTrue(points.last() >= 3.0)
        val narrow = Histogram.recommendBreakPoints(doubleArrayOf(2.31, 2.32, 2.33, 2.34, 2.35))
        assertEquals(2.3, narrow.first())
        assertTrue(narrow.last() in 2.39..2.45)
        for (low in listOf(0.2, 0.3, 2.3, -0.4)) {
            val limit = Histogram.recommendBreakPoints(DoubleArray(11) { low + it / 100.0 })
            assertEquals(low, limit.first(), 1.0e-12)
        }
    }

    @Test
    @DisplayName("every observation is binned for whole, scaled and very large values")
    fun everyObservationIsBinned() {
        val r = Random(12345)
        var checked = 0
        for (scale in listOf(1.0e-6, 0.01, 0.1, 1.0, 10.0, 1.0e6, 1.0e15, 1.0e17)) {
            repeat(300) {
                val n = r.nextInt(2, 80)
                val shift = r.nextInt(-20, 20)
                val data = DoubleArray(n) { (shift + r.nextInt(0, 15)) * scale }
                val h = Histogram.create(data)
                assertEquals(n.toDouble(), h.count, "scale $scale: ${data.toList()}")
                val s = Statistic(data)
                if (scale in 0.01..10.0 && s.variance > 0.0) {
                    val bins = Histogram.recommendNumBins(s.count, s.min, s.max, s.standardDeviation)
                    val manual = Histogram.create(s.min, bins, Histogram.recommendBinWidth(s.count, s.standardDeviation))
                    manual.collect(data)
                    assertEquals(n.toDouble(), manual.count, "number of bins, scale $scale: ${data.toList()}")
                }
                checked++
            }
        }
        val close = doubleArrayOf(1.0e17, 1.0e17 + 16.0, 1.0e17 + 32.0)
        assertEquals(3.0, Histogram.create(close).count)
        assertTrue(checked == 2400)
    }
}
