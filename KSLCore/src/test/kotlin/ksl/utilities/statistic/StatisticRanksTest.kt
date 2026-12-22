package ksl.utilities.statistic

import ksl.utilities.statistic.Statistic.Companion.Ranking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class StatisticRanksTest {

    private val data = doubleArrayOf(3.0, 1.0, 3.0, 2.0, 5.0)

    private fun check(expected: DoubleArray, actual: DoubleArray) = assertArrayEquals(expected, actual, 0.0)

    @Test
    @DisplayName("Ordinal ranks break a tie by position, in both directions")
    fun ordinalRanks() {
        check(doubleArrayOf(3.0, 1.0, 4.0, 2.0, 5.0), Statistic.ranks(data, Ranking.Ordinal))
        check(doubleArrayOf(2.0, 5.0, 3.0, 4.0, 1.0), Statistic.ranks(data, Ranking.Ordinal, largestToSmallest = true))
    }

    @Test
    @DisplayName("Fractional ranks give tied values the mean of their positions, in both directions")
    fun fractionalRanks() {
        check(doubleArrayOf(3.5, 1.0, 3.5, 2.0, 5.0), Statistic.ranks(data, Ranking.Fractional))
        check(doubleArrayOf(2.5, 5.0, 2.5, 4.0, 1.0), Statistic.ranks(data, Ranking.Fractional, largestToSmallest = true))
    }

    @Test
    @DisplayName("Dense ranks give tied values one rank and the next value the next rank, in both directions")
    fun denseRanks() {
        check(doubleArrayOf(3.0, 1.0, 3.0, 2.0, 4.0), Statistic.ranks(data, Ranking.Dense))
        check(doubleArrayOf(2.0, 4.0, 2.0, 3.0, 1.0), Statistic.ranks(data, Ranking.Dense, largestToSmallest = true))
    }

    @Test
    @DisplayName("Competition ranks give tied values the best position among them and skip the shared positions")
    fun competitionRanks() {
        check(doubleArrayOf(3.0, 1.0, 3.0, 2.0, 5.0), Statistic.ranks(data, Ranking.Competition))
        check(doubleArrayOf(2.0, 5.0, 2.0, 4.0, 1.0), Statistic.ranks(data, Ranking.Competition, largestToSmallest = true))
        check(doubleArrayOf(1.0, 1.0, 3.0), Statistic.competitionRanks(doubleArrayOf(9.0, 9.0, 4.0), largestToSmallest = true))
    }

    @Test
    @DisplayName("Every method gives an empty array for empty data")
    fun emptyDataGivesNoRanks() {
        for (method in Ranking.entries) {
            for (largest in listOf(false, true)) {
                check(DoubleArray(0), Statistic.ranks(DoubleArray(0), method, largest))
            }
        }
    }

    @Test
    @DisplayName("Data containing NaN is refused by every ranking method, and canRank says so")
    fun nanIsRefused() {
        val data = doubleArrayOf(1.0, Double.NaN)
        org.junit.jupiter.api.Assertions.assertFalse(Statistic.canRank(data))
        org.junit.jupiter.api.Assertions.assertTrue(Statistic.canRank(doubleArrayOf(1.0, 2.0)))
        for (method in Ranking.entries) {
            for (direction in listOf(true, false)) {
                org.junit.jupiter.api.assertThrows<IllegalArgumentException> { Statistic.ranks(data, method, direction) }
            }
        }
    }
}
