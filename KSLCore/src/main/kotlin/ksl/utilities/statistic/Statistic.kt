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
package ksl.utilities.statistic

import ksl.simopt.evaluator.EstimatedResponseIfc
import ksl.utilities.*
import ksl.utilities.distributions.*
import ksl.utilities.distributions.fitting.PDFModeler
import ksl.utilities.math.KSLMath
import org.hipparchus.distribution.continuous.FDistribution
import org.hipparchus.stat.correlation.Covariance
import kotlin.collections.component1
import kotlin.collections.component2
import kotlin.collections.iterator
import kotlin.collections.max
import kotlin.math.*

private var StatCounter: Int = 0

enum class EmpDistType {
    Base, Continuity1, Continuity2
}

enum class OptimizationType {
    MAXIMIZE, MINIMIZE
}

/**
 * The Statistic class allows the collection of summary statistics on data via
 * the collect() methods.  The primary statistical summary is for the statistical moments.
 * Creates a Statistic with the given name
 *
 * @param name an optional String representing the name of the statistic
 * @param values an optional array of values to collect on
 */
class Statistic @JvmOverloads constructor(name: String? = "Statistic_${++StatCounter}", values: DoubleArray? = null) :
    AbstractStatistic(name) {

    /**
     * Holds the first 4 statistical central moments
     */
    private var myMoments: DoubleArray = DoubleArray(5)

    /**
     * Holds the number of observations observed
     */
    private var myNum = 0.0

    /**
     * Holds the last value observed
     */
    private var myValue = 0.0

    /**
     * Holds the sum the lag-1 data, i.e. from the second data point on variable
     * for collecting lag1 covariance
     */
    private var mySumXX = 0.0

    /**
     * Holds the first observed data point, needed for von-neuman statistic
     */
    private var myFirstX = 0.0

    /**
     * Holds sum = sum + j*x
     */
    private var myJsum = 0.0

    private var myMin = Double.POSITIVE_INFINITY

    private var myMax = Double.NEGATIVE_INFINITY

    override var negativeCount: Double = 0.0
        private set

    override var zeroCount: Double = 0.0
        private set

    init {
        if (values != null) {
            for (x in values) {
                collect(x)
            }
        }
    }

    /**
     * Creates a Statistic based on the provided array
     *
     * @param values an array of values to collect statistics on
     */
    constructor(values: DoubleArray?) : this("Statistic_${++StatCounter}", values)

    override val count: Double
        get() = myMoments[0]

    override val sum: Double
        get() = myMoments[1] * myMoments[0]

    override val average: Double
        get() = if (myMoments[0] < 1.0) {
            Double.NaN
        } else myMoments[1]

    override val deviationSumOfSquares: Double
        get() = myMoments[2] * myMoments[0]

    override val variance: Double
        get() = if (myMoments[0] < 2.0) {
            Double.NaN
        } else deviationSumOfSquares / (myMoments[0] - 1.0)

    override val min: Double
        get() = myMin

    override val max: Double
        get() = myMax

    override val kurtosis: Double
        get() {
            if (myMoments[0] < 4.0) {
                return Double.NaN
            }
            val n = myMoments[0]
            val n1 = n - 1.0
            val v = variance
            val d = (n - 1.0) * (n - 2.0) * (n - 3.0) * v * v
            val t = n * (n + 1.0) * n * myMoments[4] - 3.0 * n1 * n1 * n1 * v * v
            return t / d
        }

    override val skewness: Double
        get() {
            if (myMoments[0] < 3.0) {
                return Double.NaN
            }
            val n = myMoments[0]
            val v = variance
            val s = sqrt(v)
            val d = (n - 1.0) * (n - 2.0) * v * s
            val t = n * n * myMoments[3]
            return t / d
        }

    override val lag1Covariance: Double
        get() = if (myNum > 2.0) {
            val c1 = mySumXX - (myNum + 1.0) * myMoments[1] * myMoments[1] + myMoments[1] * (myFirstX + myValue)
            c1 / myNum
        } else {
            Double.NaN
        }

    override val lag1Correlation: Double
        get() = if (myNum > 2.0) {
            lag1Covariance / myMoments[2]
        } else {
            Double.NaN
        }

    override val vonNeumannLag1TestStatistic: Double
        get() = if (myNum > 2.0) {
            val r1 = lag1Correlation
            val t =
                (myFirstX - myMoments[1]) * (myFirstX - myMoments[1]) + (myValue - myMoments[1]) * (myValue - myMoments[1])
            val b = 2.0 * myNum * myMoments[2]
            val v = sqrt((myNum * myNum - 1.0) / (myNum - 2.0)) * (r1 + t / b)
            v
        } else {
            Double.NaN
        }

    /**
     * Creates an instance of Statistic that is a copy of the supplied Statistic
     * All internal state is the same. The only exception is for the id of the returned Statistic.
     *
     * @return a copy of the supplied Statistic
     */
    fun instance(): Statistic {
        val s = Statistic(name)
        s.numberMissing = numberMissing
        s.myFirstX = myFirstX
        s.myMax = myMax
        s.myMin = myMin
        s.confidenceLevel = confidenceLevel
        s.myJsum = myJsum
        s.myValue = myValue
        s.myNum = myNum
        s.mySumXX = mySumXX
        s.myMoments = myMoments.copyOf()
        s.lastValue = lastValue
        s.negativeCount = negativeCount
        s.zeroCount = zeroCount
        return s
    }

    override fun copyOfAsStatistic(): Statistic {
        return instance()
    }

    /**
     * Returns the 2nd statistical central moment
     *
     * @return the 2nd statistical central moment
     */
    @Suppress("unused")
    val centralMoment2 = myMoments[2]

    /**
     * Returns the 3rd statistical central moment
     *
     * @return the 3rd statistical central moment
     */
    val centralMoment3 = myMoments[3]

    /**
     * Returns the 4th statistical central moment
     *
     * @return the 4th statistical central moment
     */
    val centralMoment4 = myMoments[4]

    /**
     * The 0th moment is the count, the 1st central moment zero,
     * the 2nd, 3rd, and 4th central moments
     *
     * @return an array holding the central moments, 0, 1, 2, 3, 4
     */
    @Suppress("unused")
    val centralMoments: DoubleArray
        get() = myMoments.copyOf()

    /**
     * Returns the 2nd statistical raw moment (about zero)
     *
     * @return the 2nd statistical raw moment (about zero)
     */
    val rawMoment2: Double = myMoments[2] + average * average

    /**
     * Returns the 3rd statistical raw moment (about zero)
     *
     * @return the 3rd statistical raw moment (about zero)
     */
    val rawMoment3: Double
        get() {
            val m3 = centralMoment3
            val mr2 = rawMoment2
            val mu = average
            return m3 + 3.0 * mu * mr2 - 2.0 * mu * mu * mu
        }

    /**
     * Returns the 4th statistical raw moment (about zero)
     *
     * @return the 4th statistical raw moment (about zero)
     */
    @Suppress("unused")
    val rawMoment4: Double
        get() {
            val m4 = centralMoment4
            val mr3 = rawMoment3
            val mr2 = rawMoment2
            val mu = average
            return m4 + 4.0 * mu * mr3 - 6.0 * mu * mu * mr2 + 3.0 * mu * mu * mu * mu
        }

    /**
     * Checks if the supplied value falls within getAverage() +/- getHalfWidth()
     *
     * @param mean the value to check
     * @return true if the supplied value falls within getAverage() +/-
     * getHalfWidth()
     */
    fun checkMean(mean: Double): Boolean {
        val a = average
        val hw = halfWidth
        val ll = a - hw
        val ul = a + hw
        return mean in ll..ul
    }

    /**
     * @return the p-value associated with the current Von Neumann Lag 1 Test Statistic, or Double.NaN
     */
    @Suppress("unused")
    fun vonNeumannLag1TestStatisticPValue(): Double {
        if (vonNeumannLag1TestStatistic.isNaN()) {
            return Double.NaN
        }
        return Normal.stdNormalComplementaryCDF(vonNeumannLag1TestStatistic)
    }

    /**
     * Returns the observation weighted sum of the data i.e. sum = sum + j*x
     * where j is the observation number and x is jth observation
     *
     * @return the observation weighted sum of the data
     */
    @Suppress("unused")
    val obsWeightedSum: Double = myJsum

    override var value: Double
        get() = lastValue
        set(value) {
            collect(value)
        }

    override fun collect(obs: Double) {
        if (obs.isMissing()) {
            numberMissing++
            return
        }
        if (obs < 0.0) {
            negativeCount++
        }
        if (obs == 0.0) {
            zeroCount++
        }
        // update moments
        myNum = myNum + 1
        myJsum = myJsum + myNum * obs
        val n = myMoments[0]
        val n1 = n + 1.0
        val n2 = n * n
        val delta = (myMoments[1] - obs) / n1
        val d2 = delta * delta
        val d3 = delta * d2
        val r1 = n / n1
        myMoments[4] = (1.0 + n * n2) * d2 * d2 + 6.0 * myMoments[2] * d2 + 4.0 * myMoments[3] * delta + myMoments[4]
        myMoments[4] *= r1
        myMoments[3] = (1.0 - n2) * d3 + 3.0 * myMoments[2] * delta + myMoments[3]
        myMoments[3] *= r1
        myMoments[2] = (1.0 + n) * d2 + myMoments[2]
        myMoments[2] *= r1
        myMoments[1] = myMoments[1] - delta
        myMoments[0] = n1

        // to collect lag 1 cov, we need x(1)
        if (myNum == 1.0) {
            myFirstX = obs
        }

        // to collect lag 1 cov, we must provide new x and previous x
        // to collect lag 1 cov, we must sum x(i) and x(i+1)
        if (myNum >= 2.0) {
            mySumXX = mySumXX + obs * myValue
        }

        // update min, max, current value
        if (obs > myMax) {
            myMax = obs
        }
        if (obs < myMin) {
            myMin = obs
        }
        myValue = obs
        lastValue = obs
        notifyObservers(lastValue)
        emitter.emit(lastValue)
    }

    override fun reset() {
        super.reset()
        myValue = Double.NaN
//        myValue = 0.0
        myMin = Double.POSITIVE_INFINITY
        myMax = Double.NEGATIVE_INFINITY
        myNum = 0.0
        myJsum = 0.0
        mySumXX = 0.0
        for (i in myMoments.indices) {
            myMoments[i] = 0.0
        }
        zeroCount = 0.0
        negativeCount = 0.0
    }

    fun asString(): String {
        val sb = StringBuilder("Statistic{")
        sb.append("name='").append(name).append('\'')
        sb.append(", n=").append(count)
        sb.append(", avg=").append(average)
        sb.append(", sd=").append(standardDeviation)
        sb.append(", ci=").append(confidenceInterval.toString())
        sb.append('}')
        return sb.toString()
    }

    override fun toString(): String {
        val sb = StringBuilder()
        sb.append("ID ")
        sb.append(id)
        sb.appendLine()
        sb.append("Name ")
        sb.append(name)
        sb.appendLine()
        sb.append("Number ")
        sb.append(count)
        sb.appendLine()
        sb.append("Average ")
        sb.append(average)
        sb.appendLine()
        sb.append("Standard Deviation ")
        sb.append(standardDeviation)
        sb.appendLine()
        sb.append("Standard Error ")
        sb.append(standardError)
        sb.appendLine()
        sb.append("Half-width ")
        sb.append(halfWidth)
        sb.appendLine()
        sb.append("Confidence Level ")
        sb.append(confidenceLevel)
        sb.appendLine()
        sb.append("Confidence Interval ")
        sb.append(confidenceInterval)
        sb.appendLine()
        sb.append("Minimum ")
        sb.append(min)
        sb.appendLine()
        sb.append("Maximum ")
        sb.append(max)
        sb.appendLine()
        sb.append("Sum ")
        sb.append(sum)
        sb.appendLine()
        sb.append("Variance ")
        sb.append(variance)
        sb.appendLine()
        sb.append("Deviation Sum of Squares ")
        sb.append(deviationSumOfSquares)
        sb.appendLine()
        sb.append("Last value collected ")
        sb.append(lastValue)
        sb.appendLine()
        sb.append("Kurtosis ")
        sb.append(kurtosis)
        sb.appendLine()
        sb.append("Skewness ")
        sb.append(skewness)
        sb.appendLine()
        sb.append("Lag 1 Covariance ")
        sb.append(lag1Covariance)
        sb.appendLine()
        sb.append("Lag 1 Correlation ")
        sb.append(lag1Correlation)
        sb.appendLine()
        sb.append("Von Neumann Lag 1 Test Statistic ")
        sb.append(vonNeumannLag1TestStatistic)
        sb.appendLine()
        sb.append("Number of missing observations ")
        sb.append(numberMissing)
        sb.appendLine()
        sb.append("Lead-Digit Rule(1) ")
        sb.append(leadingDigitRule(1.0))
        sb.appendLine()
        return sb.toString()
    }

    /**
     * Returns the summary statistics values Name Count Average Std. Dev.
     *
     * @return the string of summary statistics
     */
    @Suppress("unused")
    val summaryStatistics: String
        get() {
            val format = "%-50s \t %12d \t %12f \t %12f"
            val n = count.toInt()
            val avg = average
            val std = standardDeviation
            val name = name
            return String.format(format, name, n, avg, std)
        }

    /**
     * Returns the header for the summary statistics Name Count Average Std.
     * Dev.
     *
     * @return the header
     */
    @Suppress("unused")
    val summaryStatisticsHeader: String
        get() = String.format("%-50s \t %12s \t %12s \t %12s", "Name", "Count", "Average", "Std. Dev.")

    companion object {

        /**
         *  The types of ranking methods for the ranks() function. Each judges ties by exact equality.
         *
         *  - Dense: tied values share a rank and the next value takes the next rank (1, 1, 2).
         *  - Fractional: tied values share the mean of the positions they occupy (1.5, 1.5, 3).
         *  - Ordinal: every value gets its own position; a tie is broken by the values' order in the data (1, 2, 3).
         *  - Competition: tied values share the best position among them, and the next value's rank skips the shared
         *    positions (1, 1, 3).
         */
        enum class Ranking {
            Dense, Fractional, Ordinal, Competition
        }

        /**
         * Whether [p] is a probability a quantile or percentile accepts: from 0 to 1 inclusive, so not NaN.
         */
        @JvmStatic
        fun isValidProbability(p: Double): Boolean = p in 0.0..1.0

        /**
         * Whether [data] can be ranked by [ranks] and the ranking functions: true when no element is NaN, which has
         * no place in an order.
         */
        @JvmStatic
        fun canRank(data: DoubleArray): Boolean = data.none { it.isNaN() }

        private fun requireRankable(data: DoubleArray) {
            require(canRank(data)) { "The data to rank must not contain NaN; it does at index ${data.indexOfFirst { it.isNaN() }}" }
        }

        private fun requireProbability(p: Double) {
            require(isValidProbability(p)) { "The probability must be from 0 to 1 inclusive, but was $p" }
        }

        /**
         * Uses definition 7, as per R definitions
         *
         * @param unsortedData the array of data. The data will be sorted as a side effect of the call
         * @param p the probability, from 0 to 1 inclusive; 0 gives the minimum and 1 the maximum
         * @return the quantile
         */
        @JvmStatic
        fun quantile(unsortedData: DoubleArray, p: Double): Double {
            requireProbability(p)
            val n = unsortedData.size
            if (n == 1) {
                return unsortedData[0]
            }
            unsortedData.sort()
            return quantileFromSortedData(unsortedData, p)
        }

        /**
         * Uses definition 7, as per R definitions
         *
         * @param unsortedData the array of data. The data will be sorted as a side effect of the call
         * @param p the probabilities, each from 0 to 1 inclusive
         * @return the quantiles associated with each value of [p]. The default values for p
         * are 0.05, 0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9, 0.95
         */
        @JvmStatic
        @JvmOverloads
        fun quantiles(
            unsortedData: DoubleArray,
            p: DoubleArray = doubleArrayOf(0.05, 0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9, 0.95)
        ): DoubleArray {
            require(p.isNotEmpty()) { "The array of requested percentiles was empty!" }
            p.forEach { requireProbability(it) }
            unsortedData.sort()
            return DoubleArray(p.size) { quantileFromSortedData(unsortedData, p[it]) }
        }

        /**
         * Uses definition 7, as per R definitions
         *
         * @param sortedData the array of data. It is assumed that the data is already sorted. This
         * requirement is not checked!
         * @param p the probabilities, each from 0 to 1 inclusive
         * @return the quantiles associated with each value of [p]. The default values for p
         * are 0.05, 0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9, 0.95
         */
        @JvmStatic
        @JvmOverloads
        fun quantilesFromSortedData(
            sortedData: DoubleArray,
            p: DoubleArray = doubleArrayOf(0.05, 0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9, 0.95)
        ): DoubleArray {
            require(p.isNotEmpty()) { "The array of requested percentiles was empty!" }
            p.forEach { requireProbability(it) }
            return DoubleArray(p.size) { quantileFromSortedData(sortedData, p[it]) }
        }

        /**
         * Uses definition 7, as per R definitions
         *
         * @param sortedData the array of data. It is assumed that the data is already sorted. This
         * requirement is not checked!
         * @param p the probability, from 0 to 1 inclusive; 0 gives the minimum and 1 the maximum
         * @return the quantile associated with the value of [p]
         */
        @JvmStatic
        fun quantileFromSortedData(sortedData: DoubleArray, p: Double): Double {
            require(sortedData.isNotEmpty()) { "There were no observations in the provided data. The array was empty" }
            requireProbability(p)
            val n = sortedData.size
            if (n == 1) {
                return sortedData[0]
            }
            val index = 1 + (n - 1) * p
            if (index < 1.0) {
                return sortedData[0]
            }
            if (index >= n) {
                return sortedData[n - 1]
            }
            var lo = floor(index).toInt()
            var hi = ceil(index).toInt()
            val h = index - lo
            // correct for 0 based arrays
            lo = lo - 1
            hi = hi - 1
            return (1.0 - h) * sortedData[lo] + h * sortedData[hi]
        }

        /**
         * As per Apache Math commons definition
         *
         * @param data the array of data. will be sorted
         * @param p the probability, from 0 to 1 inclusive; 0 gives the minimum and 1 the maximum
         * @return the percentile
         */
        @JvmStatic
        fun percentile(data: DoubleArray, p: Double): Double {
            require(data.isNotEmpty()) { "There were no observations in the provided data. The array was empty" }
            requireProbability(p)
            val n = data.size
            if (n == 1) {
                return data[0]
            }
            data.sort()
            val pos = p * (n + 1)
            return if (pos < 1.0) {
                data[0]
            } else if (pos >= n) {
                data[n - 1]
            } else {
                val d = pos - floor(pos)
                val fpos = floor(pos).toInt() - 1 // correct for 0 based arrays
                val lower = data[fpos]
                val upper = data[fpos + 1]
                lower + d * (upper - lower)
            }
        }

        /**
         * Returns the median of the data. The array is sorted
         *
         * @param data the array of data
         * @return the median of the data
         */
        @JvmStatic
        fun median(data: DoubleArray): Double {
            require(data.isNotEmpty()) { "There were no observations in the provided data. The array was empty" }
            if (data.size == 1) {
                return data[0]
            }
            data.sort()
            val size = data.size
            val median = if (size % 2 == 0) { //even
                val firstIndex = size / 2 - 1
                val secondIndex = firstIndex + 1
                val firstValue = data[firstIndex]
                val secondValue = data[secondIndex]
                (firstValue + secondValue) / 2.0
            } else { //odd
                // Integer division truncates, which is what the middle index of a zero-based array
                // needs: (size - 1) / 2. The previous ceil(size / 2.0) returned (size + 1) / 2, one
                // position too high for every odd size, so a five-element sample reported its fourth
                // smallest value and a three-element sample reported its largest.
                val index = size / 2
                data[index]
            }
            return median
        }

        /**
         * Estimate the sample size for a proportion based on a normal approximation: the smallest whole n
         * with z(1-alpha/2)*sqrt(p(1-p)/n) <= desiredHW, and never less than 1.
         *
         * @param desiredHW the desired half-width (must be bigger than 0)
         * @param pEst    an estimate of the proportion (must be between 0 and 1)
         * @param level     the confidence level (must be between 0 and 1)
         * @return the estimated sample size
         */
        @JvmStatic
        @Suppress("unused")
        @JvmOverloads
        fun estimateProportionSampleSize(desiredHW: Double, pEst: Double = 0.5, level: Double = 0.95): Long {
            require(desiredHW > 0.0) { "The desired half-width must be > 0" }
            require(!(pEst <= 0.0 || pEst >= 1.0)) { "Estimated proportion must be (0,1)" }
            require(!(level <= 0.0 || level >= 1.0)) { "Confidence Level must be (0,1)" }
            val a = 1.0 - level
            val a2 = a / 2.0
            val z = Normal.stdNormalInvCDF(1.0 - a2)
            val m = (z / desiredHW) * (z / desiredHW) * pEst * (1.0 - pEst)
            // The smallest whole n with n >= m. Rounding m + 0.5 gave one too many when m was whole.
            return maxOf(1L, ceil(m).toLong())
        }

        /**
         * Estimate the sample size based on a normal approximation: the smallest whole n with
         * z(1-alpha/2)*s/sqrt(n) <= desiredHW, and never less than 2, since a half-width needs at
         * least two observations.
         *
         * @param desiredHW the desired half-width (must be bigger than 0)
         * @param stdDev    the standard deviation (must be bigger than or equal to 0)
         * @param level     the confidence level (must be between 0 and 1)
         * @return the estimated sample size
         */
        @JvmStatic
        fun estimateSampleSize(desiredHW: Double, stdDev: Double, level: Double = 0.95): Long {
            require(desiredHW > 0.0) { "The desired half-width must be > 0" }
            require(stdDev >= 0.0) { "The desired std. dev. must be >= 0" }
            require(!(level <= 0.0 || level >= 1.0)) { "Confidence Level must be (0,1)" }
            val a = 1.0 - level
            val a2 = a / 2.0
            val z = Normal.stdNormalInvCDF(1.0 - a2)
            val m = z * stdDev / desiredHW * (z * stdDev / desiredHW)
            // The smallest whole n with n >= m, and never fewer than the two observations a
            // half-width needs.
            return maxOf(2L, ceil(m).toLong())
        }

        /**
         * Estimate the sample size based on iterating the half-width equation based on the
         * Student-T distribution: the smallest n >= 2 with t(1-alpha/2, n-1)*s/sqrt(n) <= desiredHW.
         *
         * The search starts at the normal-approximation answer from `estimateSampleSize`. Any n that
         * meets the Student-T condition also meets the normal one, because t(1-alpha/2, n-1) exceeds
         * the normal quantile for every finite degrees of freedom, so no smaller n can qualify. The
         * Student-T half-width also falls strictly as n grows, so counting up from there stops at the
         * smallest n that does.
         *
         * @param desiredHW the desired half-width (must be bigger than 0)
         * @param initStdDevEst  an initial estimate of the standard deviation (must be bigger than or equal to 0)
         * @param level     the confidence level (must be between 0 and 1)
         * @return the estimated sample size
         */
        @JvmStatic
        fun estimateSampleSizeViaStudentT(desiredHW: Double, initStdDevEst: Double, level: Double = 0.95): Long {
            require(desiredHW > 0.0) { "The desired half-width must be > 0" }
            require(initStdDevEst >= 0.0) { "The desired std. dev. must be >= 0" }
            require(!(level <= 0.0 || level >= 1.0)) { "Confidence Level must be (0,1)" }
            val p = 1.0 - (1.0 - level) / 2.0
            var n = estimateSampleSize(desiredHW, initStdDevEst, level)
            while (StudentT.invCDF(n - 1.0, p) * initStdDevEst / sqrt(n.toDouble()) > desiredHW) {
                n++
            }
            return n
        }

        /**
         *  Computes the empirical probabilities based on [n] order statistics using
         *  one of the three types:
         *  Base: i/n
         *  Continuity1: (i-0.5)/n
         *  Continuity2: (i-0.375)/(n + 0.25)
         *  The default [type] is Continuity1.
         *  @return the empirical probabilities
         */
        @JvmStatic
        @JvmOverloads
        fun empiricalProbabilities(n: Int, type: EmpDistType = EmpDistType.Continuity1): DoubleArray {
            require(n >= 1) { "The number of observations must be >=1" }
            return when (type) {
                EmpDistType.Base -> DoubleArray(n) { i -> ((i + 1.0) / n) }
                EmpDistType.Continuity1 -> DoubleArray(n) { i -> (i + 1.0 - 0.5) / n }
                EmpDistType.Continuity2 -> DoubleArray(n) { i -> (i + 1.0 - 0.375) / (n + 0.25) }
            }
        }

        /**
         *  Computes the empirical quantiles based on the empirical probabilities for
         *  a data set of size [n] using the supplied [quantileFunction] inverse
         *  CDF. The [type] represents the continuity type as per the empiricalProbabilities()
         *  function.
         */
        @JvmStatic
        @Suppress("unused")
        @JvmOverloads
        fun empiricalQuantiles(
            n: Int,
            quantileFunction: InverseCDFIfc,
            type: EmpDistType = EmpDistType.Continuity1
        ): DoubleArray {
            val p = empiricalProbabilities(n, type)
            return DoubleArray(p.size) { i -> quantileFunction.invCDF(p[i]) }
        }

        /**
         *  Computes the proportion of the observations that are less than
         *  or equal to the supplied value of x. If the array is empty,
         *  then 0.0 is returned.
         */
        @JvmStatic
        fun empiricalCDF(data: DoubleArray, x: Double): Double {
            if (data.isEmpty())
                return 0.0
            val n = data.size.toDouble()
            return data.countLessEqualTo(x) / n
        }

        /**
         *  Computes the box plot summaries for the data within the map
         */
        @JvmStatic
        fun boxPlotSummaries(dataMap: Map<String, DoubleArray>): Map<String, BoxPlotSummary> {
            val m = mutableMapOf<String, BoxPlotSummary>()
            for ((name, data) in dataMap) {
                m[name] = BoxPlotSummary(data, name)
            }
            return m
        }

        /**
         *  Computes the statistical summaries for the data within the map
         */
        @JvmStatic
        fun statisticalSummaries(dataMap: Map<String, DoubleArray>): Map<String, StatisticIfc> {
            val m = mutableMapOf<String, StatisticIfc>()
            for ((name, data) in dataMap) {
                m[name] = Statistic(name, data)
            }
            return m
        }

        /**
         *  Computes the confidence intervals for the data in the map
         */
        @JvmStatic
        @JvmOverloads
        fun confidenceIntervals(dataMap: Map<String, DoubleArray>, level: Double = 0.95): Map<String, Interval> {
            val m = mutableMapOf<String, Interval>()
            val s = statisticalSummaries(dataMap)
            for ((name, stat) in s) {
                m[name] = stat.confidenceInterval(level)
            }
            return m
        }

        /**
         * Gets an array of the partial sum process for the provided data Based on
         * page 2575 Chapter 102 Nelson Handbook of Industrial Engineering,
         * Quantitative Methods in Simulation for producing a partial sum plot The
         * batch means array is used as the data
         *
         * @param bm The BatchStatistic
         * @return n array of the partial sums
         */
        @JvmStatic
        fun partialSums(bm: BatchStatistic): DoubleArray {
            val avg: Double = bm.average
            val data: DoubleArray = bm.batchMeans
            return partialSums(avg, data)
        }

        /**
         * Gets an array of the partial sum process for the provided data Based on
         * page 2575 Chapter 102 Nelson Handbook of Industrial Engineering,
         * Quantitative Methods in Simulation for producing a partial sum plot
         *
         * @param avg the average of the supplied data array
         * @param data the data
         * @return the array of partial sums
         */
        @JvmStatic
        fun partialSums(avg: Double, data: DoubleArray): DoubleArray {
            val n = data.size
            val s = DoubleArray(n + 1)
            if (n == 1) {
                s[0] = 0.0
                s[1] = 0.0
                return s
            }
            // first pass computes cum sums
            s[0] = 0.0
            for (j in 1..n) {
                s[j] = s[j - 1] + data[j - 1]
            }
            // second pass computes partial sums
            for (j in 1..n) {
                s[j] = j * avg - s[j]
            }
            return s
        }

        /**
         * Uses the batch means array from the BatchStatistic to compute the
         * positive bias test statistic
         *
         * @param bm the BatchStatistic
         * @return the positive bias test statistic
         */
        @JvmStatic
        @Suppress("unused")
        fun positiveBiasTestStatistic(bm: BatchStatistic): Double {
            val data: DoubleArray = bm.batchMeans
            return positiveBiasTestStatistic(data)
        }

        /**
         * Computes initialization bias (positive) test statistic based on algorithm
         * on page 2580 Chapter 102 Nelson Handbook of Industrial Engineering,
         * Quantitative Methods in Simulation
         *
         * @param data the data
         * @return test statistic to be compared with F distribution
         */
        @JvmStatic
        fun positiveBiasTestStatistic(data: DoubleArray): Double {
            val n = data.size / 2
            val x1 = data.copyOfRange(0, n)
            val x2 = data.copyOfRange(n, 2 * n)       // FIX: was n+1
            val s = Statistic()
            s.collect(x1); val a1 = s.average
            s.reset()
            s.collect(x2); val a2 = s.average
            val ps1 = partialSums(a1, x1)
            val ps2 = partialSums(a2, x2)
            val mi1 = KSLArrays.indexOfMin(ps1)        // FIX: was indexOfMax
            val min1 = KSLArrays.min(ps1)              // FIX: was max
            val mi2 = KSLArrays.indexOfMin(ps2)        // FIX: was indexOfMax
            val min2 = KSLArrays.min(ps2)              // FIX: was max
            if (min2 == 0.0) return Double.NaN
            val num = mi2 * (n - mi2) * min1 * min1
            val denom = mi1 * (n - mi1) * min2 * min2
            return if (denom == 0.0) Double.NaN else num / denom
        }

        /**
         * Uses the batch means array from the BatchStatistic to compute the
         * negative bias test statistic
         *
         * @param bm the BatchStatistic
         * @return the computed test statistic
         */
        @JvmStatic
        @Suppress("unused")
        fun negativeBiasTestStatistic(bm: BatchStatistic): Double {
            val data: DoubleArray = bm.batchMeans
            return negativeBiasTestStatistic(data)
        }

        /**
         * Computes initialization bias (negative) test statistic based on algorithm
         * on page 2580 Chapter 102 Nelson Handbook of Industrial Engineering,
         * Quantitative Methods in Simulation
         *
         * @param data the data to test
         * @return test statistic to be compared with F distribution
         */
        @JvmStatic
        fun negativeBiasTestStatistic(data: DoubleArray): Double {
            val n = data.size / 2
            val x1 = data.copyOfRange(0, n)
            val x2 = data.copyOfRange(n, 2 * n)       // FIX: was n+1
            val s = Statistic()
            s.collect(x1); val a1 = s.average
            s.reset()
            s.collect(x2); val a2 = s.average
            val ps1 = partialSums(a1, x1)
            val ps2 = partialSums(a2, x2)
            val mi1 = KSLArrays.indexOfMax(ps1)        // FIX: was indexOfMin
            val max1 = KSLArrays.max(ps1)              // FIX: was min
            val mi2 = KSLArrays.indexOfMax(ps2)        // FIX: was indexOfMin
            val max2 = KSLArrays.max(ps2)              // FIX: was min
            if (max2 == 0.0) return Double.NaN
            val num = mi2 * (n - mi2) * max1 * max1
            val denom = mi1 * (n - mi1) * max2 * max2
            return if (denom == 0.0) Double.NaN else num / denom
        }

        /**
         * Returns the p-value for the Schruben initialization bias test.
         * The test statistic [f] is compared against an F(3,3) distribution.
         * The null hypothesis is no initialization bias (positive or negative,
         * depending on which test statistic was computed).
         * Reject H0 if the returned p-value < significance level (e.g. 0.05).
         *
         * @param f the computed bias test statistic (from positiveBiasTestStatistic
         *          or negativeBiasTestStatistic)
         * @return the upper-tail p-value, or Double.NaN if f is NaN
         */
        fun welchBiasTestPValue(f: Double): Double {
            if (f.isNaN()) return Double.NaN
            val dist = FDistribution(3.0, 3.0)
            return 1.0 - dist.cumulativeProbability(f)
        }

        /**
         *  Computes the K-S test statistic for testing if the data
         *  comes from the supplied distribution.
         */
        fun ksTestStatistic(data: DoubleArray, fn: CDFIfc): Double {
            if (data.isEmpty()) {
                return Double.MAX_VALUE
            }
            val tp = data.orderStatistics()
            tp.mapInPlace { x -> fn.cdf(x) }
            val n = tp.size
            val ep = empiricalProbabilities(n, EmpDistType.Base)
            val dp = KSLArrays.subtractElements(ep, tp).max()
            val epm = KSLArrays.subtractConstant(ep, (1.0 / n))
            val dm = KSLArrays.subtractElements(tp, epm).max()
            return max(dp, dm)
        }

        /**
         *  Computes the Pearson correlation between the elements of the array
         *  based on n = min(x.size, y.size) elements.  There must be at
         *  least two elements in each array.
         */
        @JvmStatic
        @Suppress("unused")
        fun pearsonCorrelation(x: DoubleArray, y: DoubleArray): Double {
            val n = min(x.size, y.size)
            require(n > 2) { "There must be at least two elements in each array" }
            val s = StatisticXY()
            for (i in 0 until n) {
                s.collectXY(x[i], y[i])
            }
            return s.correlationXY
        }

        /**
         *  Computes the covariance between the two arrays based on n = min(x.size, y.size) elements.
         *  There must be at least two elements in each array.
         */
        @JvmStatic
        @Suppress("unused")
        fun covariance(x: DoubleArray, y: DoubleArray): Double {
            val n = min(x.size, y.size)
            require(n > 2) { "There must be at least two elements in each array" }
            val s = StatisticXY()
            for (i in 0 until n) {
                s.collectXY(x[i], y[i])
            }
            return s.covarianceXY
        }

        /**
         *  Assumes that the data is in each row of the matrix and
         *  that each row has the same number of elements. That is,
         *  the matrix must be rectangular.
         */
        @JvmStatic
        @Suppress("unused")
        fun covariances(matrix: Array<DoubleArray>): Array<DoubleArray> {
            require(matrix.isRectangular()) { "The supplied matrix was not rectangular" }
            require(matrix.size > 1) { "The number of rows must be > 1" }
            require(matrix[0].size > 2) { "The number of columns must be > 2" }
            // https://hipparchus.org/apidocs/org/hipparchus/stat/correlation/Covariance.html
            // assumes data is columns, must transpose, and compute bias corrected version
            return Covariance(matrix.transpose(), true).covarianceMatrix.data
//            val sXY = StatisticXY()
//            val s = Statistic()
//
//            for (i in matrix.indices) {
//                for(j in i..< matrix.size){
//                    if (i == j){
//                        s.collect(matrix[i])
//                        // capture value
//                        // reset statistics
//                    } else {
//                        for (k in matrix[i].indices){
//                            sXY.collectXY(matrix[i][k], matrix[j][k])
//                        }
//                        //capture covariance
//
//                        // reset statistics
//                    }
//                }
//            }
        }

        /**
         *  Computes the lag-k auto-correlation for the supplied array
         *  [lag] must be greater than or equal to 0 and less than x.size.
         *  [lag] = 0 always returns 1.0
         *  The array [x] must have 2 or more elements.
         *  If you need multiple values for different lags, then using
         *  autoCorrelations() is more efficient.
         */
        @JvmStatic
        @Suppress("unused")
        fun autoCorrelation(x: DoubleArray, lag: Int): Double {
            require(x.size >= 2) { " There must be 2 or more elements in the array" }
            require(lag >= 0) { "The lag must be >= 0" }
            require(lag < x.size) { "The lag must be < ${x.size}" }
            if (lag == 0) {
                return 1.0
            }
            // 1 <= lag < x.size
            val xStat = Statistic(x)
            if (lag == 1) {
                return xStat.lag1Correlation
            }
            val avg = xStat.average
            val dssq = xStat.deviationSumOfSquares
            return (productSumOfSquares(x, avg, lag) / dssq)
        }

        /**
         *  Computes the auto-correlations for k = 1 to and including [maxLag]
         *  The returned array is zero based indexed such that, ac[0] is the lag-1
         *  lag-0 is not returned because it is always 1.0
         */
        @JvmStatic
        fun autoCorrelations(x: DoubleArray, maxLag: Int): DoubleArray {
            require(x.size >= 2) { " There must be 2 or more elements in the array" }
            require(maxLag >= 1) { "The number of lags requested must be >= 1" }
            require(maxLag < x.size) { "The number of lags requested must be < ${x.size}" }
            val ac = DoubleArray(maxLag) // no need to include 0 lag
            val xStat = Statistic(x)
            ac[0] = xStat.lag1Correlation
            if (maxLag == 1) {
                return ac
            }
            val avg = xStat.average
            val dssq = xStat.deviationSumOfSquares
            for (k in 2..maxLag) {
                ac[k - 1] = productSumOfSquares(x, avg, k) / dssq
            }
            return ac
        }

        private fun productSumOfSquares(x: DoubleArray, xAvg: Double, lag: Int): Double {
            var sq = 0.0
            for (i in 0 until (x.size - lag)) {
                sq = sq + (x[i] - xAvg) * (x[i + lag] - xAvg)
            }
            return sq
        }

        /**
         *  Computes the chi-squared test statistic based on the observed [counts]
         *  and the [expected] counts. The [expected] counts must not contain a zero
         *  value.  The size of the arrays must match.
         */
        @JvmStatic
        fun chiSqTestStatistic(counts: DoubleArray, expected: DoubleArray): Double {
            require(counts.size == expected.size) { "The size of the counts and expected value array must match." }
            require(!expected.hasZero()) { "The expected array contains a 0.0 value" }
            var sum = 0.0
            for (i in counts.indices) {
                sum = sum + ((counts[i] - expected[i]) * (counts[i] - expected[i])) / expected[i]
            }
            return sum
        }

        /**
         *   Computes the chi-squared test statistic based on the supplied [data]
         *   and hypothesized distribution function, [fn].  The break points [breakPoints]
         *   are used to define the binning and tabulation of the counts for the data.
         */
        @JvmStatic
        fun chiSqTestStatistic(
            data: DoubleArray,
            breakPoints: DoubleArray,
            fn: ContinuousDistributionIfc
        ): Double {
            val h = Histogram(breakPoints)
            h.collect(data)
            val ec = PDFModeler.expectedCounts(h, fn)
            return chiSqTestStatistic(h.binCounts, ec)
        }

        /**
         *  Computes the [G test statistic](https://en.wikipedia.org/wiki/G-test) based on the observed [counts]
         *  and the [expected] counts. The [expected] counts must not contain a zero
         *  value.  The size of the arrays must match.
         */
        @JvmStatic
        @Suppress("unused")
        fun gTestStatistic(counts: DoubleArray, expected: DoubleArray): Double {
            require(counts.size == expected.size) { "The size of the counts and expected value array must match." }
            require(!expected.hasZero()) { "The expected array contains a 0.0 value" }
            var sum = 0.0
            for (i in counts.indices) {
                sum = sum + counts[i] * ln(counts[i] / expected[i])
            }
            return 2.0 * sum
        }

        /**
         *  Computes the [Anderson-Darling](https://en.wikipedia.org/wiki/Anderson%E2%80%93Darling_test)
         *  test statistic.  No adjustments for parameter estimation are performed.
         *
         */
        @JvmStatic
        @Suppress("unused")
        fun andersonDarlingTestStatistic(data: DoubleArray, fn: CDFIfc): Double {
            require(data.isNotEmpty()) { "The data array must have at least one observation" }
            val orderStats = data.orderStatistics()
            val n = data.size
            var sum = 0.0
            for (k in orderStats.indices) {
                val i = k + 1
                val fk = fn.cdf(orderStats[k])
                // control for CDF values outside (0,1). That is when they are 0.0 or 1.0
                // because natural logarithm will produce infinities
                val lnfk = KSLMath.safeNaturalLog(fk)
                val fnmkp1 = fn.cdf(orderStats[n - (k + 1)])
                val lnFnmkp1 = KSLMath.safeNaturalLog(1.0 - fnmkp1)
                sum = sum + (2.0 * i - 1.0) * (lnfk + lnFnmkp1)
                //               sum = sum + (2.0 * i - 1.0) * (ln(fk) + ln(1.0 - fnmkp1))
            }
            sum = sum / n
            return -(n + sum)
        }

        /**
         *  Computes the [Cramer-von Mises](https://en.wikipedia.org/wiki/Cram%C3%A9r%E2%80%93von_Mises_criterion)
         *  test statistic
         *
         */
        @JvmStatic
        @Suppress("unused")
        fun cramerVonMisesTestStatistic(data: DoubleArray, fn: CDFIfc): Double {
            require(data.isNotEmpty()) { "The data array must have at least one observation" }
            val orderStats = data.orderStatistics()
            val n = data.size.toDouble()
            var sum = 0.0
            for (k in orderStats.indices) {
                val i = k + 1
                val ei = (2.0 * i - 1.0) / (2.0 * n)
                val fi = fn.cdf((orderStats[k]))
                sum = sum + (ei - fi) * (ei - fi)
            }
            return (1.0 / (12.0 * n)) + sum
        }

        /**
         *  Computes the [Watson](https://en.wikipedia.org/wiki/Cram%C3%A9r%E2%80%93von_Mises_criterion)
         *  test statistic
         *
         */
        @JvmStatic
        @Suppress("unused")
        fun watsonTestStatistic(data: DoubleArray, fn: CDFIfc): Double {
            require(data.isNotEmpty()) { "The data array must have at least one observation" }
            val orderStats = data.orderStatistics()
            val n = data.size
            var sum = 0.0
            var sumfi = 0.0
            for (k in orderStats.indices) {
                val i = k + 1
                val ei = (2.0 * i - 1.0) / (2.0 * n)
                val fi = fn.cdf((orderStats[k]))
                sumfi = sumfi + fi
                sum = sum + (ei - fi) * (ei - fi)
            }
            val fBar = sumfi / n
            return ((1.0 / (12.0 * n)) + sum) - n * (fBar - 0.5) * (fBar - 0.5)
        }

        /**
         *  Computes the BIC based on the sample size [sampleSize], the number of parameters
         *  estimated for the model [numParameters], and the maximized value [lnMax] of the log-likelihood
         *  function of the model.
         */
        @JvmStatic
        @Suppress("unused")
        fun bayesianInfoCriterion(sampleSize: Int, numParameters: Int, lnMax: Double): Double {
            require(sampleSize > 0) { "The size of the sample must be > 0" }
            require(numParameters >= 0) { "The number of parameters estimated must be >= 0" }
            require(lnMax != Double.NEGATIVE_INFINITY) { "Log-Likelihood Max was negative $lnMax in BIC calculation" }
            require(lnMax != Double.POSITIVE_INFINITY) { "Log-Likelihood Max was positive $lnMax in BIC calculation" }
            require(lnMax.isFinite()) { "Log-Likelihood Max was $lnMax in BIC calculation" }
            return numParameters * ln(sampleSize.toDouble()) - 2.0 * lnMax
        }

        /**
         *  Computes Akaike's information criterion (AIC) from the number of parameters
         *  estimated for the model [numParameters] and the maximized value [lnMax] of the
         *  log-likelihood function of the model. That is, 2p - 2L, for p parameters and
         *  maximized log-likelihood L. Smaller is better. The penalty 2p grows by 2 for each
         *  additional parameter, which is what makes the criterion trade fit against complexity.
         *
         *  Unlike the other information criteria, the plain criterion does not depend on the
         *  sample size. For a small-sample corrected form that does, see
         *  `akaikeInfoCriterionCorrected`.
         */
        @JvmStatic
        @Suppress("unused")
        fun akaikeInfoCriterion(numParameters: Int, lnMax: Double): Double {
            require(numParameters >= 0) { "The number of parameters estimated must be >= 0" }
            require(lnMax != Double.NEGATIVE_INFINITY) { "Log-Likelihood Max was negative $lnMax in AIC calculation" }
            require(lnMax != Double.POSITIVE_INFINITY) { "Log-Likelihood Max was positive $lnMax in AIC calculation" }
            require(lnMax.isFinite()) { "Log-Likelihood Max was $lnMax in AIC calculation" }
            return 2.0 * numParameters - 2.0 * lnMax
        }

        /**
         *  Computes Akaike's information criterion (AIC) from the number of parameters
         *  estimated for the model [numParameters] and the maximized value [lnMax] of the
         *  log-likelihood function of the model. The [sampleSize] is validated but otherwise
         *  unused: AIC does not depend on it.
         *
         *  Retained only so that code written against R1.5 and earlier still compiles. Note that
         *  the value returned has changed: through R1.5 the penalty was the ratio
         *  (n - 2p + 2)/(n - p + 1), which lies in (0, 1] and shrinks as parameters are added,
         *  so the criterion fell as the model grew rather than rising. Callers that ranked models
         *  by it were ranking by log-likelihood alone, with a small bonus for complexity.
         */
        @Deprecated(
            message = "AIC does not depend on the sample size. Use the two-argument form.",
            replaceWith = ReplaceWith("Statistic.akaikeInfoCriterion(numParameters, lnMax)"),
            level = DeprecationLevel.WARNING
        )
        @JvmStatic
        @Suppress("unused")
        fun akaikeInfoCriterion(sampleSize: Int, numParameters: Int, lnMax: Double): Double {
            require(sampleSize > 0) { "The size of the sample must be > 0" }
            return akaikeInfoCriterion(numParameters, lnMax)
        }

        /**
         *  Computes the small-sample corrected form of Akaike's information criterion (AICc)
         *  based on the sample size [sampleSize], the number of parameters estimated for the
         *  model [numParameters], and the maximized value [lnMax] of the log-likelihood function
         *  of the model. That is, AIC + 2p(p + 1)/(n - p - 1), for n observations and p parameters.
         *  Smaller is better.
         *
         *  The correction is meaningful only when the sample size exceeds the number of parameters
         *  by more than one, and it vanishes as the sample size grows, so AICc approaches
         *  `akaikeInfoCriterion` for large samples.
         */
        @JvmStatic
        @Suppress("unused")
        fun akaikeInfoCriterionCorrected(sampleSize: Int, numParameters: Int, lnMax: Double): Double {
            require(sampleSize > 0) { "The size of the sample must be > 0" }
            require(numParameters >= 0) { "The number of parameters estimated must be >= 0" }
            require(sampleSize - numParameters - 1 > 0) { "The sample size must be > (the number of parameters + 1)" }
            require(lnMax != Double.NEGATIVE_INFINITY) { "Log-Likelihood Max was negative $lnMax in AICc calculation" }
            require(lnMax != Double.POSITIVE_INFINITY) { "Log-Likelihood Max was positive $lnMax in AICc calculation" }
            require(lnMax.isFinite()) { "Log-Likelihood Max was $lnMax in AICc calculation" }
            val n = sampleSize.toDouble()
            val k = numParameters.toDouble()
            val aic = akaikeInfoCriterion(numParameters, lnMax)
            return aic + (2.0 * k * (k + 1.0)) / (n - k - 1.0)
        }

        /**
         *  Computes the Hannan-Quinn criterion based on the sample size [sampleSize], the number of parameters
         *  estimated for the model [numParameters], and the maximized value [lnMax] of the log-likelihood
         *  function of the model. That is, 2p*ln(ln(n)) - 2L, for n observations, p parameters, and
         *  maximized log-likelihood L. Smaller is better.
         *
         *  The penalty per parameter, 2*ln(ln(n)), is negative for samples smaller than
         *  e (about 2.72) and remains below AIC's penalty of 2 until the sample size reaches
         *  e raised to the power e (about 15.15), beyond which it exceeds it and keeps growing.
         *  This is inherent to the criterion, not an artifact of the implementation, but it means
         *  that the criterion is intended for large samples.
         *
         *  Implementation based on [Vose](https://citeseerx.ist.psu.edu/document?repid=rep1&type=pdf&doi=19631811c7fd08cac567a4ee886acae6d82e8f3f)
         */
        @JvmStatic
        @Suppress("unused")
        fun hannanQuinnInfoCriterion(sampleSize: Int, numParameters: Int, lnMax: Double): Double {
            require(sampleSize > 1) { "The size of the sample must be > 1" }
            require(numParameters >= 0) { "The number of parameters estimated must be >= 0" }
            require(lnMax != Double.NEGATIVE_INFINITY) { "Log-Likelihood Max was negative $lnMax in HQC calculation" }
            require(lnMax != Double.POSITIVE_INFINITY) { "Log-Likelihood Max was positive $lnMax in HQC calculation" }
            require(lnMax.isFinite()) { "Log-Likelihood Max was $lnMax in HQC calculation" }
            val n = sampleSize.toDouble()
            val k = numParameters.toDouble()
            return 2.0 * k * ln(ln(n)) - 2.0 * lnMax
        }

        /**
         *  Computes the ranks for the data array based on the supplied
         *  ranking method.
         *  @param data the data to rank
         *  @param method the method to use for ranking (see [Ranking]), with Ordinal as the default
         *  @param largestToSmallest if true the rankings are largest to smallest. The default
         *   is false (smallest to largest).
         *  @return the ranks returned in an array, where element k of the array holds the rank
         *  of element k in the [data] array; empty for empty data
         *  @throws IllegalArgumentException if [data] contains NaN; see [canRank]
         */
        @JvmStatic
        @Suppress("unused")
        @JvmOverloads
        fun ranks(
            data: DoubleArray,
            method: Ranking = Ranking.Ordinal,
            largestToSmallest: Boolean = false
        ): DoubleArray {
            return when (method) {
                Ranking.Ordinal -> ordinalRanks(data, largestToSmallest)
                Ranking.Dense -> denseRanks(data, largestToSmallest)
                Ranking.Fractional -> fractionalRanks(data, largestToSmallest)
                Ranking.Competition -> competitionRanks(data, largestToSmallest)
            }
        }

        /**
         *   Returns the rank of each element in the supplied data
         *   as a separate array of ranks.  If ranks is the returned
         *   array, then ranks[0] indicates the rank of element 0 in
         *   the [data] array.  Ties are handled by assigning the mean of the ranks
         *   that would have been given otherwise, so that the sum of the ranks is preserved.
         *   This is called [fractional ranking](https://en.wikipedia.org/wiki/Ranking)
         *
         *   @param largestToSmallest if true the rankings are largest to smallest. The default
         *   is false (smallest to largest).
         */
        @JvmStatic
        @Suppress("unused")
        @JvmOverloads
        fun fractionalRanks(data: DoubleArray, largestToSmallest: Boolean = false): DoubleArray {
            requireRankable(data)
            // create the ranks array
            val ranks = DoubleArray(data.size) { 0.0 }
            // Create an auxiliary array of pairs, each pair stores the data as well as its index
            val pairs = Array<Pair<Double, Int>>(data.size) { Pair(data[it], it) }
            // sort according to the data (first element in the pair
            val comparator = compareBy<Pair<Double, Int>> { it.first }
            if (largestToSmallest) {
                pairs.sortWith(comparator.reversed())
            } else {
                pairs.sortWith(comparator)
            }
            var r = 1
            var i = 0
            val n = data.size
            while (i < n) {
                var j = i
                // Get no of elements with equal rank
                while ((j < n - 1) && (pairs[j].first == pairs[j + 1].first)) j += 1
                val m = (j - i + 1)
                for (k in 0..<m) {
                    val idx: Int = pairs[i + k].second
                    ranks[idx] = r + (m - 1.0) * 0.5
                }
                // Increment rank and i
                r += m
                i = (i + m)
            }
            return ranks
        }

        /**
         *   Returns the rank of each element in the supplied data
         *   as a separate array of ranks.  If ranks is the returned
         *   array, then ranks[0] indicates the rank of element 0 in
         *   the [data] array.  Each element gets a unique rank based
         *   on the sorted order of the [data] array. Ties are handled arbitrarily
         *   based on the underlying sorting mechanism, which seems to be
         *   predicated on the "first" ranking method for the R rank() function.
         *
         *   This is called [ordinal ranking](https://en.wikipedia.org/wiki/Ranking)
         *
         *   @param largestToSmallest if true the rankings are largest to smallest. The default
         *   is false (smallest to largest).
         */
        @JvmStatic
        @Suppress("unused")
        @JvmOverloads
        fun ordinalRanks(data: DoubleArray, largestToSmallest: Boolean = false): DoubleArray {
            requireRankable(data)
            // create the ranks array
            val ranks = DoubleArray(data.size) { 0.0 }
            // Create an auxiliary array of pairs, each pair stores the data as well as its index
            val pairs = Array<Pair<Double, Int>>(data.size) { Pair(data[it], it) }
            // sort according to the data (first element in the pair
            val comparator = compareBy<Pair<Double, Int>> { it.first }
            if (largestToSmallest) {
                pairs.sortWith(comparator.reversed())
            } else {
                pairs.sortWith(comparator)
            }
            for ((k, pair) in pairs.withIndex()) {
                ranks[pair.second] = k + 1.0
            }
            return ranks
        }

        /**
         *   Returns the rank of each element in the supplied data
         *   as a separate array of ranks.  If ranks is the returned
         *   array, then ranks[0] indicates the rank of element 0 in
         *   the [data] array.  In dense ranking, items that compare equally receive
         *   the same ranking number, and the next items receive the immediately following ranking number.
         *   This is called [dense ranking](https://en.wikipedia.org/wiki/Ranking)
         *   @param largestToSmallest if true the rankings are largest to smallest. The default
         *   is false (smallest to largest).
         */
        @JvmStatic
        @Suppress("unused")
        @JvmOverloads
        fun denseRanks(data: DoubleArray, largestToSmallest: Boolean = false): DoubleArray {
            requireRankable(data)
            // create the ranks array
            val ranks = DoubleArray(data.size) { 0.0 }
            // Create an auxiliary array of pairs, each pair stores the data as well as its index
            val pairs = Array<Pair<Double, Int>>(data.size) { Pair(data[it], it) }
            // sort according to the data (first element in the pair
            val comparator = compareBy<Pair<Double, Int>> { it.first }
            if (largestToSmallest) {
                pairs.sortWith(comparator.reversed())
            } else {
                pairs.sortWith(comparator)
            }
            if (data.isEmpty()) return ranks
            var r = 1
            ranks[pairs[0].second] = r.toDouble()
            for (k in 1.until(data.size)) {
                if (pairs[k].first != pairs[k - 1].first) {
                    r = r + 1
                }
                ranks[pairs[k].second] = r.toDouble()
            }
            return ranks
        }

        /**
         *   Returns the rank of each element in the supplied data
         *   as a separate array of ranks.  If ranks is the returned
         *   array, then ranks[0] indicates the rank of element 0 in
         *   the [data] array.  In competition ranking, items that compare equally share the best position
         *   among them, and the next item's rank skips the positions they share (1, 1, 3).
         *   This is called [standard competition ranking](https://en.wikipedia.org/wiki/Ranking)
         *   @param largestToSmallest if true the rankings are largest to smallest. The default
         *   is false (smallest to largest).
         */
        @JvmStatic
        @JvmOverloads
        fun competitionRanks(data: DoubleArray, largestToSmallest: Boolean = false): DoubleArray {
            requireRankable(data)
            val ranks = DoubleArray(data.size) { 0.0 }
            val pairs = Array<Pair<Double, Int>>(data.size) { Pair(data[it], it) }
            val comparator = compareBy<Pair<Double, Int>> { it.first }
            if (largestToSmallest) {
                pairs.sortWith(comparator.reversed())
            } else {
                pairs.sortWith(comparator)
            }
            var position = 1
            for (k in pairs.indices) {
                if (k == 0 || pairs[k].first != pairs[k - 1].first) position = k + 1
                ranks[pairs[k].second] = position.toDouble()
            }
            return ranks
        }

        /**
         *  Estimates the sample standard deviation from the range.
         *  Wan, Xiang, Wenqian Wang, Jiming Liu, and Tiejun Tong. “Estimating the Sample Mean and Standard Deviation
         *  from the Sample Size, Median, Range and/or Interquartile Range.” BMC Medical Research Methodology 14, no. 1
         *  (December 2014): 135. https://doi.org/10.1186/1471-2288-14-135.
         *  @param range the sample range. Must be positive
         *  @param n the size of the sample
         *  @return the estimated standard deviation
         */
        @JvmStatic
        @Suppress("unused")
        fun estimateStdDevFromRange(range: Double, n: Double): Double {
            require(range > 0.0) { "Range must be greater than zero" }
            require(n >= 2) { "There must be at least two observations" }
            val z = 2.0 * Normal.stdNormalInvCDF((n - 0.375) / (n + 0.25))
            return range / z
        }

        /**
         *  Estimates the sample standard deviation from the range.
         *  Wan, Xiang, Wenqian Wang, Jiming Liu, and Tiejun Tong. “Estimating the Sample Mean and Standard Deviation
         *  from the Sample Size, Median, Range and/or Interquartile Range.” BMC Medical Research Methodology 14, no. 1
         *  (December 2014): 135. https://doi.org/10.1186/1471-2288-14-135.
         *  @param range the sample range. Must be positive.
         *  @param iqr the interquartile range. Must be positive.
         *  @param n the size of the sample
         *  @return the estimated standard deviation
         */
        @JvmStatic
        @Suppress("unused")
        fun estimateStdDevFromRangeAndIQR(range: Double, iqr: Double, n: Double): Double {
            require(range > 0.0) { "Range must be greater than zero" }
            require(iqr > 0.0) { "Interquartile range must be greater than zero" }
            require(n >= 2) { "There must be at least two observations" }
            val z1 = 4.0 * Normal.stdNormalInvCDF((n - 0.375) / (n + 0.25))
            val z2 = 4.0 * Normal.stdNormalInvCDF((0.75 * n - 0.125) / (n + 0.25))
            return (range / z1) + iqr / z2
        }

        /**
         *  Estimates the sample standard deviation from the range.
         *  Wan, Xiang, Wenqian Wang, Jiming Liu, and Tiejun Tong. “Estimating the Sample Mean and Standard Deviation
         *  from the Sample Size, Median, Range and/or Interquartile Range.” BMC Medical Research Methodology 14, no. 1
         *  (December 2014): 135. https://doi.org/10.1186/1471-2288-14-135.
         *  @param iqr the interquartile range. Must be positive.
         *  @param n the size of the sample
         *  @return the estimated standard deviation
         */
        @JvmStatic
        @Suppress("unused")
        fun estimateStdDevFromIQR(iqr: Double, n: Double): Double {
            require(iqr > 0.0) { "Interquartile range must be greater than zero" }
            require(n >= 2) { "There must be at least two observations" }
            val z2 = 2.0 * Normal.stdNormalInvCDF((0.75 * n - 0.125) / (n + 0.25))
            return iqr / z2
        }

        /** Returns the screening intervals for each alternative assuming
         * the specified direction of optimization. Returns a map of maps. The keys for the maps
         * are the indices of the alternatives (in combination). The interval
         * represents the screening interval.
         * The intervals are one-sided [negative infinity, upper limit] for minimization
         * and [lower limit, positive infinity] for maximization. The intervals
         * can be checked to determine if the alternative should be retained after screening.
         *
         *  Based on:
         *  Nelson et al. (2001) “Simple Procedures for Selecting the Best System when the Number of Alternatives is Large,”
         *  `Operations Research`, vol. 49, pp.950-963.
         *
         * @param groups the groups to be screened. The group's size must be 2 or more. The sample size for
         * each group must be two or more.
         * @param probCS is the probability of correct selection for the screening.
         * @param indifferenceZone the indifference zone parameter. If the systems are within this value, then
         * we are indifferent to the difference. The default is 0.0.
         * @param optimizationType the type of optimization {MINIMIZE or MAXIMIZE}. The default is MINIMIZE.
         */
        @JvmStatic
        @Suppress("unused")
        fun screeningIntervals(
            groups: List<EstimatedResponseIfc>,
            probCS: Double = DEFAULT_CONFIDENCE_LEVEL,
            indifferenceZone: Double = 0.0,
            optimizationType: OptimizationType = OptimizationType.MINIMIZE
        ): Map<Int, Map<Int, Interval>> {
            require((0.0 < probCS) && (probCS < 1.0)) { "The probability of correct selection must be in (0,1)" }
            require(indifferenceZone >= 0.0) { "The indifference zone parameter must be >= 0.0" }
            require(groups.isNotEmpty()) { "The list of groups must not be empty" }
            require(groups.size > 1) { "The list of groups must have at least 2 elements" }
            for (i in groups.indices) {
                require(groups[i].count >= 2) { "The count for group $i must be greater than or equal to 2" }
            }
            val k = groups.size
            val beta = probCS.pow(1.0 / (k - 1.0))
            val intervalMap = mutableMapOf<Int, MutableMap<Int, Interval>>()
            for ((i, groupI) in groups.withIndex()) {
                val n2Map = mutableMapOf<Int, Interval>()
                for ((j, groupJ) in groups.withIndex()) {
                    if (i != j) {
                        val w = groupI.screeningWidth(groupJ, beta)
                        val delta = max(0.0, w - indifferenceZone)
                        val interval = if (optimizationType == OptimizationType.MAXIMIZE) {
                            val lowerLimit = groupJ.average - delta
                            Interval(lowerLimit, Double.POSITIVE_INFINITY)
                        } else {
                            val upperLimit = groupJ.average + delta
                            Interval(Double.NEGATIVE_INFINITY, upperLimit)
                        }
                        n2Map[j] = interval
                    }
                }
                intervalMap[i] = n2Map
            }
            return intervalMap
        }

        /** Screens for the best from the set of alternatives using the specified probability
         * of correct selection [probCS]. Returns the set of alternatives that could be the best.
         * with the specified probability of correct selection.
         *
         *  Based on:
         *  Nelson et al. (2001) “Simple Procedures for Selecting the Best System when the Number of Alternatives is Large,”
         *  `Operations Research`, vol. 49, pp.950-963.
         *
         * @param groups the groups to be screened. The group's size must be 2 or more. The sample size for
         * each group must be two or more.
         * @param probCS is the probability of correct selection for the screening.
         * @param indifferenceZone the indifference zone parameter. If the systems are within this value, then
         * we are indifferent to the difference. The default is 0.0.
         * @param optimizationType the type of optimization {MINIMIZE or MAXIMIZE}. The default is MINIMIZE.
         * @return A set containing the indices of the alternatives that are not screened. The indices are zero-based.
         */
        @JvmStatic
        @Suppress("unused")
        fun screenAlternatives(
            groups: List<EstimatedResponseIfc>,
            probCS: Double = DEFAULT_CONFIDENCE_LEVEL,
            indifferenceZone: Double = 0.0,
            optimizationType: OptimizationType = OptimizationType.MINIMIZE
        ): Set<Int> {
            require((0.0 < probCS) && (probCS < 1.0)) { "The probability of correct selection must be in (0,1)" }
            val set = mutableSetOf<Int>()
            val minMap = screeningIntervals(groups, probCS, indifferenceZone, optimizationType)
            for ((i, map) in minMap) {
                val avg = groups[i].average// the one to test
                var test = true
                for ((_, interval) in map) {
                    if (!interval.contains(avg)) {
                        test = false
                        break
                    }
                }
                if (test) {
                    set.add(i)
                }
            }
            return set
        }
    }

}
