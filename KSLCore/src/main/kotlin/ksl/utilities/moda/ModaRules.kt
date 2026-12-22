/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.utilities.moda

import ksl.utilities.Interval
import ksl.utilities.statistic.Statistic.Companion.Ranking
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 *  A domain recommended from data by [recommendDomain]: the [interval], and whether every value tied, in which case
 *  [tiedValue] is the common value the interval is centred on.
 */
internal class DomainRecommendation(val interval: Interval, val tied: Boolean, val tiedValue: Double)

/**
 *  The one rule by which MODA recommends a domain from data, used by [MODAModel] when it fits a metric's domain and
 *  by [MODAAnalyzer] when it completes an open one. Non-finite values are left out, and n is the number left.
 *
 *  - No finite value: null, since nothing can be recommended.
 *  - All values tie (their spread is at most [MODAModel.tiedScoreRelativeTolerance] times the largest magnitude
 *    among them, so all zero counts as tied): an interval centred on the smallest value, of half-width the larger of
 *    [MODAModel.tiedScoreHalfWidth] and that value's magnitude times the tolerance.
 *  - Otherwise: the realized range, widened at each end by the smaller of 1/(n - 1) and
 *    [MODAModel.maximumDomainMarginFraction] of its spread, with no rounding.
 */
internal fun recommendDomain(values: DoubleArray): DomainRecommendation? {
    var n = 0
    var low = Double.POSITIVE_INFINITY
    var high = Double.NEGATIVE_INFINITY
    var scale = 0.0
    for (v in values) {
        if (!v.isFinite()) continue
        n++
        low = min(low, v)
        high = max(high, v)
        scale = max(scale, abs(v))
    }
    if (n == 0) return null
    val tolerance = MODAModel.tiedScoreRelativeTolerance
    val spread = high - low
    if (spread <= tolerance * scale) {
        val halfWidth = max(MODAModel.tiedScoreHalfWidth, abs(low) * tolerance)
        return DomainRecommendation(Interval(low - halfWidth, low + halfWidth), tied = true, tiedValue = low)
    }
    val margin = min(1.0 / (n - 1.0), MODAModel.maximumDomainMarginFraction) * spread
    return DomainRecommendation(Interval(low - margin, high + margin), tied = false, tiedValue = Double.NaN)
}

/**
 *  The alternatives of one metric, or of the overall values, in tie groups from best to worst, by the one tie test
 *  MODA uses for ranks, first-rank counts, the order of results and the tied-scores flag. Each group holds the
 *  alternatives' indices in declaration order.
 *
 *  Alternatives are ordered by value, larger first. A group starts at the best alternative not yet grouped and takes
 *  in every later one whose score lies within [MODAModel.tiedScoreRelativeTolerance] times the scale (the largest
 *  magnitude among the finite scores) of that first score, or whose value equals the first's exactly. Anchoring each
 *  group on its first member makes the grouping definite; it is not chained. An alternative whose score or value is
 *  not finite ranks after every finite one, and all such alternatives form one group, the last; it is never the
 *  [best] group, so when no alternative is finite there is no best group.
 */
internal class TieGroups(val groups: List<List<Int>>, val best: List<Int>?) {

    /** Whether every one of the [size] alternatives is in the best group. */
    fun allTied(size: Int): Boolean = best != null && best.size == size

    /**
     *  Each alternative's rank by [method], indexed as the alternatives were given. Competition gives a group the
     *  first position it occupies, Fractional the mean of its positions, Dense the group's number, and Ordinal each
     *  member its own position in declaration order.
     */
    fun ranks(size: Int, method: Ranking): DoubleArray {
        val ranks = DoubleArray(size)
        var position = 1
        for ((g, group) in groups.withIndex()) {
            val m = group.size
            for ((k, index) in group.withIndex()) {
                ranks[index] = when (method) {
                    Ranking.Competition -> position.toDouble()
                    Ranking.Fractional -> position + (m - 1) / 2.0
                    Ranking.Dense -> g + 1.0
                    Ranking.Ordinal -> position + k.toDouble()
                }
            }
            position += m
        }
        return ranks
    }

    companion object {

        /** Groups alternatives by their [values] (larger better), testing closeness on their [scores]. */
        fun of(values: List<Double>, scores: List<Double>): TieGroups {
            require(values.size == scores.size) { "Each alternative needs a value and a score" }
            val finite = values.indices.filter { values[it].isFinite() && scores[it].isFinite() }
            val others = values.indices.filter { it !in finite.toSet() }
            val scale = finite.maxOfOrNull { abs(scores[it]) } ?: 0.0
            val tolerance = MODAModel.tiedScoreRelativeTolerance * scale
            // larger value first; equal values keep declaration order
            val ordered = finite.sortedWith(compareByDescending<Int> { values[it] }.thenBy { it })
            val grouped = BooleanArray(values.size)
            val groups = mutableListOf<List<Int>>()
            for (anchor in ordered) {
                if (grouped[anchor]) continue
                val group = mutableListOf<Int>()
                for (other in ordered) {
                    if (grouped[other]) continue
                    val tied = other == anchor || values[other] == values[anchor] ||
                        abs(scores[other] - scores[anchor]) <= tolerance
                    if (tied) {
                        grouped[other] = true
                        group.add(other)
                    }
                }
                groups.add(group.sorted())
            }
            val best = groups.firstOrNull()
            if (others.isNotEmpty()) groups.add(others)
            return TieGroups(groups, best)
        }

        /** Groups alternatives by their overall [values], which serve as their own scores. */
        fun ofOverall(values: List<Double>): TieGroups = of(values, values)
    }
}
