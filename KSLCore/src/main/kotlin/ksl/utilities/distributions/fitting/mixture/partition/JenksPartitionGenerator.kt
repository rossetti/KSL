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
package ksl.utilities.distributions.fitting.mixture.partition

import ksl.utilities.distributions.fitting.mixture.AdmissibilityCertificate
import ksl.utilities.distributions.fitting.mixture.DataPartition
import ksl.utilities.distributions.fitting.mixture.MixtureFitMonitor

/**
 *  Produces the contiguous partition of sorted data that minimizes the total within-group sum
 *  of squared deviations, by the exact dynamic program of Fisher (1958), popularized in
 *  cartography as Jenks natural breaks.
 *
 *  With prefix sums the sum of squared deviations of any index range is available in constant
 *  time, so the recursion
 *
 *      D(i, g) = min over t of { D(t, g-1) + SS(t, i) }
 *
 *  is evaluated in O(n^2 k) time using O(n k) space.
 *
 *  **`generate` partitions the data it is given.** It computes the prefix sums of that data on
 *  each call and runs its own program over the admissible cuts, so one generator partitions any
 *  sample, and a diagnostic can repeat a fit with it on simulated or resampled data. The data a
 *  generator is built on is used only by `classify`, `totalWithinGroupSumOfSquares` and
 *  `sumOfSquares`, whose tables are built on first use; a generator built with no data has none
 *  (`hasTables`), and those three refuse on it.
 *
 *  Two departures from the prototype this replaces are deliberate. There is no `optimize`
 *  function that selects a number of groups by minimizing the objective: the total within-group
 *  sum of squares is non-increasing in the number of groups, so such a function always returns
 *  the largest number offered, which is not a model selection procedure. Choosing the number of
 *  components is a model selection question addressed by the scoring layer. Second, cuts are
 *  restricted to positions that do not split a run of equal values, so the result is always a
 *  partition by value rather than by index.
 *
 *  The objective is squared error on the raw scale. On a right-skewed sample that is cheapest to
 *  reduce in the tail, so the cuts go there and a structural break low in the body can be missed at
 *  every count: on 10,000 production lead times the k = 2 cut left 91.8% of the sample in one group.
 *  See the scale note on `PartitionGeneratorIfc`.
 *
 *  A generator built with data answers `classify`, `totalWithinGroupSumOfSquares` and
 *  `sumOfSquares` for that data, with tables supporting up to `maximumGroups` groups.
 */
class JenksPartitionGenerator private constructor(
    private val myData: DoubleArray?,
    maximumGroups: Int,
    @Suppress("UNUSED_PARAMETER") marker: Unit
) : PartitionGeneratorIfc {

    /**
     *  A generator whose `classify`, `totalWithinGroupSumOfSquares` and `sumOfSquares` answer for the
     *  supplied data. `generate` partitions whatever data it is given.
     *
     *  @param sortedData the observations in non-decreasing order, must not be empty
     *  @param maximumGroups the largest number of groups the tables should support, must be positive
     */
    constructor(sortedData: DoubleArray, maximumGroups: Int) : this(checked(sortedData, maximumGroups), maximumGroups, Unit)

    /**
     *  A generator with no data of its own. It partitions any data given to `generate`;
     *  `classify`, `totalWithinGroupSumOfSquares` and `sumOfSquares` refuse on it (`hasTables` is false).
     */
    constructor() : this(null, 1, Unit)

    override val name: String = "Jenks"

    private val myNumObservations: Int = myData?.size ?: 0
    private val myMaximumGroups: Int = minOf(maximumGroups, maxOf(myNumObservations, 1))

    /** Whether this generator was built with data, so that its tables can answer. */
    val hasTables: Boolean
        get() = myData != null

    private class Tables(
        val prefixSum: DoubleArray,
        val prefixSumSquares: DoubleArray,
        /** The minimal total within-group sum of squares of partitioning the first i observations
         *  into g+1 groups, indexed by group count then observation count; Double.MAX_VALUE marks an
         *  unreachable state. */
        val cost: Array<DoubleArray>,
        /** The start index of the last group in the optimal g+1 group partition of the first i
         *  observations, indexed by group count then observation count. */
        val back: Array<IntArray>
    )

    private val myTables: Tables by lazy { buildTables(myData!!) }

    private fun tables(): Tables {
        check(hasTables) {
            "This generator was built with no data, so it has no tables; build it with the data to classify"
        }
        return myTables
    }

    /**
     *  The sum of squared deviations from the mean of the observations in the index range from
     *  `start` until `end` of this generator's data, computed in constant time from prefix sums.
     *  An empty range has zero sum of squares.
     *
     *  @param start the inclusive start index
     *  @param end the exclusive end index
     *  @throws IllegalStateException when the generator has no data (`hasTables`)
     */
    fun sumOfSquares(start: Int, end: Int): Double {
        val t = tables()
        require(start >= 0) { "The start index must be >= 0. It was $start" }
        require(end <= myNumObservations) {
            "The end index must be <= the number of observations. It was $end"
        }
        require(start <= end) { "The start ($start) must be <= the end ($end)" }
        return rangeSumOfSquares(t.prefixSum, t.prefixSumSquares, start, end)
    }

    private fun buildTables(data: DoubleArray): Tables {
        val n = data.size
        val (prefixSum, prefixSumSquares) = prefixSums(data)
        val cost = Array(myMaximumGroups) { DoubleArray(n + 1) { Double.MAX_VALUE } }
        val back = Array(myMaximumGroups) { IntArray(n + 1) { -1 } }
        for (i in 1..n) {
            cost[0][i] = rangeSumOfSquares(prefixSum, prefixSumSquares, 0, i)
            back[0][i] = 0
        }
        for (g in 1 until myMaximumGroups) {
            for (i in (g + 1)..n) {
                var best = Double.MAX_VALUE
                var bestStart = -1
                for (t in g until i) {
                    val previous = cost[g - 1][t]
                    if (previous == Double.MAX_VALUE) continue
                    val candidate = previous + rangeSumOfSquares(prefixSum, prefixSumSquares, t, i)
                    if (candidate < best) {
                        best = candidate
                        bestStart = t
                    }
                }
                cost[g][i] = best
                back[g][i] = bestStart
            }
        }
        return Tables(prefixSum, prefixSumSquares, cost, back)
    }

    /**
     *  The minimal total within-group sum of squares of this generator's data achievable with the
     *  supplied number of groups, ignoring the structural constraints of a certificate.
     *  Non-increasing in the number of groups, which is why it must not be used to select that number.
     *
     *  @param numGroups the number of groups, within 1..maximumGroups
     *  @throws IllegalStateException when the generator has no data (`hasTables`)
     */
    fun totalWithinGroupSumOfSquares(numGroups: Int): Double {
        val t = tables()
        requireValidGroupCount(numGroups)
        return t.cost[numGroups - 1][myNumObservations]
    }

    /**
     *  The unconstrained optimal partition of this generator's data into the supplied number of
     *  groups. Cuts may fall anywhere, including inside a run of equal values, so this is the
     *  classical Jenks result rather than a partition by value. Use `generate` for a partition that
     *  respects ties and the group requirements.
     *
     *  @param numGroups the number of groups, within 1..maximumGroups
     *  @throws IllegalStateException when the generator has no data (`hasTables`)
     */
    fun classify(numGroups: Int): DataPartition {
        val t = tables()
        requireValidGroupCount(numGroups)
        val cuts = IntArray(numGroups - 1)
        var end = myNumObservations
        for (g in (numGroups - 1) downTo 1) {
            val start = t.back[g][end]
            check(start >= 0) { "The dynamic program has no solution for $numGroups groups" }
            cuts[g - 1] = start
            end = start
        }
        return DataPartition(myNumObservations, cuts)
    }

    /**
     *  The optimal partition of the supplied data into the supplied number of groups subject to
     *  the certificate: cuts fall only at value-block boundaries, and every group meets the size
     *  and distinct-value requirements. Returns null when no such partition exists.
     *
     *  This is a separate dynamic program rather than a repair of the unconstrained one,
     *  because moving an unconstrained cut to the nearest admissible position does not in
     *  general yield the constrained optimum. It uses only its arguments, so it partitions any
     *  sample whatever data the generator was built with.
     *
     *  @param sortedData the observations in non-decreasing order
     *  @param numGroups the requested number of groups, must be positive
     *  @param certificate the structural constraints
     */
    override fun generate(
        sortedData: DoubleArray,
        numGroups: Int,
        certificate: AdmissibilityCertificate
    ): DataPartition? = generate(sortedData, numGroups, certificate, null)

    /**
     *  The constrained optimal partition, as the other form gives it, checking the monitor for a
     *  stop once per row of the dynamic program.
     *
     *  @param sortedData the observations in non-decreasing order
     *  @param numGroups the requested number of groups, must be positive
     *  @param certificate the structural constraints
     *  @param monitor the monitor to check for a stop, or null
     */
    override fun generate(
        sortedData: DoubleArray,
        numGroups: Int,
        certificate: AdmissibilityCertificate,
        monitor: MixtureFitMonitor?
    ): DataPartition? = constrainedPartition(sortedData, sortedData, numGroups, certificate, monitor)

    private fun requireValidGroupCount(numGroups: Int) {
        require(numGroups >= 1) { "The number of groups must be >= 1. It was $numGroups" }
        require(numGroups <= myMaximumGroups) {
            "The number of groups must be <= the maximum built ($myMaximumGroups). It was $numGroups"
        }
    }

    override fun toString(): String {
        return if (hasTables) "JenksPartitionGenerator(n=$myNumObservations, maxGroups=$myMaximumGroups)"
        else "JenksPartitionGenerator()"
    }

    internal companion object {

        private fun checked(sortedData: DoubleArray, maximumGroups: Int): DoubleArray {
            require(sortedData.isNotEmpty()) { "The data must not be empty" }
            require(maximumGroups > 0) { "The maximum number of groups must be > 0" }
            for (i in 1 until sortedData.size) {
                require(sortedData[i - 1] <= sortedData[i]) {
                    "The data must be sorted in non-decreasing order"
                }
            }
            return sortedData.copyOf()
        }

        internal fun prefixSums(values: DoubleArray): Pair<DoubleArray, DoubleArray> {
            val n = values.size
            val sum = DoubleArray(n + 1)
            val sumSquares = DoubleArray(n + 1)
            for (i in 0 until n) {
                sum[i + 1] = sum[i] + values[i]
                sumSquares[i + 1] = sumSquares[i] + values[i] * values[i]
            }
            return sum to sumSquares
        }

        internal fun rangeSumOfSquares(sum: DoubleArray, sumSquares: DoubleArray, start: Int, end: Int): Double {
            val count = end - start
            if (count <= 1) return 0.0
            val s = sum[end] - sum[start]
            val value = (sumSquares[end] - sumSquares[start]) - (s * s) / count
            // guard the tiny negative that can arise from cancellation on near-constant ranges
            return if (value < 0.0) 0.0 else value
        }

        /**
         *  The constrained Jenks program over the certificate's admissible cuts, minimizing the within-group
         *  sum of squares of `values`, which has the order of `sortedData` (the data itself, or a monotone
         *  transform of it such as its logarithms).
         */
        internal fun constrainedPartition(
            sortedData: DoubleArray,
            values: DoubleArray,
            numGroups: Int,
            certificate: AdmissibilityCertificate,
            monitor: MixtureFitMonitor?
        ): DataPartition? {
            require(sortedData.isNotEmpty()) { "The data must not be empty" }
            require(certificate.numObservations == sortedData.size) {
                "The certificate is for ${certificate.numObservations} observations but the data has ${sortedData.size}"
            }
            require(numGroups > 0) { "The number of groups must be > 0" }
            if (!certificate.isFeasible(numGroups)) return null
            val (prefixSum, prefixSumSquares) = prefixSums(values)
            val admissible = certificate.admissibleCuts
            val n = sortedData.size
            // cost[g][i] over admissible endpoints only
            val cost = Array(numGroups) { DoubleArray(n + 1) { Double.MAX_VALUE } }
            val back = Array(numGroups) { IntArray(n + 1) { -1 } }
            for (i in admissible) {
                if (i > 0 && certificate.isValidGroup(0, i)) {
                    cost[0][i] = rangeSumOfSquares(prefixSum, prefixSumSquares, 0, i)
                    back[0][i] = 0
                }
            }
            for (g in 1 until numGroups) {
                monitor?.checkStop()
                for (i in admissible) {
                    if (i == 0) continue
                    var best = Double.MAX_VALUE
                    var bestStart = -1
                    for (t in admissible) {
                        if (t >= i) break
                        if (cost[g - 1][t] == Double.MAX_VALUE) continue
                        if (!certificate.isValidGroup(t, i)) continue
                        val candidate = cost[g - 1][t] + rangeSumOfSquares(prefixSum, prefixSumSquares, t, i)
                        if (candidate < best) {
                            best = candidate
                            bestStart = t
                        }
                    }
                    cost[g][i] = best
                    back[g][i] = bestStart
                }
            }
            if (back[numGroups - 1][n] < 0) return null
            val cuts = IntArray(numGroups - 1)
            var end = n
            for (g in (numGroups - 1) downTo 1) {
                val start = back[g][end]
                if (start < 0) return null
                cuts[g - 1] = start
                end = start
            }
            return DataPartition(n, cuts)
        }
    }
}
