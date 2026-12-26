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

import ksl.utilities.KSLArrays
import ksl.utilities.distributions.Normal
import ksl.utilities.insertAt
import ksl.utilities.io.toDataFrame
import ksl.utilities.io.plotting.HistogramPlot
import ksl.utilities.io.toDataFrame
import ksl.utilities.math.KSLMath
import ksl.utilities.random.rvariable.ExponentialRV
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/**
 * A Histogram tabulates data into bins.  The user must specify the break points
 * of the bins, b0, b1, b2, ..., bk, where there are k+1 break points, and k bins.
 * b0 may be Double.NEGATIVE_INFINITY and bk may be Double.POSITIVE_INFINITY.
 *
 * If only one break point is supplied, then the bins are automatically defined as:
 * (Double.NEGATIVE_INFINITY, b0] and (b0, Double.POSITIVE_INFINITY).
 *
 * If two break points are provided, then there is one bin: [b0, b1), any values
 * less than b0 will be counted as underflow and any values [b1, +infinity) will
 * be counted as overflow.
 *
 * If k+1 break points are provided then the bins are defined as:
 * [b0,b1), [b1,b2), [b2,b3), ..., [bk-1,bk) and
 * any values in (-infinity, b0) will be counted as underflow and any values [bk, +infinity) will
 * be counted as overflow. If b0 equals Double.NEGATIVE_INFINITY then there can
 * be no underflow. Similarly, if bk equals Double.POSITIVE_INFINITY there can be no
 * overflow.
 *
 * The break points do not have to define equally sized bins. Static methods within companion object
 * are provided to create equal width bins and to create histograms with common
 * characteristics.
 *
 * If any presented value is Double.NaN, then the value is counted as missing
 * and the observation is not tallied towards the total number of observations. Underflow and
 * overflow counts also do not count towards the total number of observations.
 *
 * Statistics are also automatically collected on the collected observations. The statistics
 * do not include missing, underflow, and overflow observations. Statistics are only computed
 * on those observations that were placed (counted) within some bin.
 *
 * @param breakPoints the break points for the histogram and must be strictly increasing
 * @param name an optional name for the histogram
 */
class Histogram @JvmOverloads constructor(
    breakPoints: DoubleArray,
    name: String? = null
) : AbstractStatistic(name), HistogramIfc {

    /**
     * holds the binned data
     */
    private val myBins: List<HistogramBin> = makeBins(breakPoints)

    /**
     * Lower limit of first histogram bin.
     */
    override val firstBinLowerLimit: Double
        get() = myBins[0].lowerLimit

    /**
     * Upper limit of the last histogram bin.
     */
    override val lastBinUpperLimit: Double
        get() = myBins[myBins.size - 1].upperLimit

    /**
     * Counts of values located below the first bin.
     */
    override var underFlowCount: Double = 0.0
        private set

    /**
     * Counts of values located above the last bin.
     */
    override var overFlowCount: Double = 0.0
        private set

    /**
     * Collects statistical information
     */
    private val myStatistic: Statistic = Statistic("${this.name}_Statistics")

    override val totalCount: Double
        get() = myStatistic.count + overFlowCount + underFlowCount

    override val count: Double
        get() = myStatistic.count

    override val sum: Double
        get() = myStatistic.sum
    override val average: Double
        get() = myStatistic.average
    override val deviationSumOfSquares: Double
        get() = myStatistic.deviationSumOfSquares
    override val negativeCount: Double
        get() = myStatistic.negativeCount
    override val zeroCount: Double
        get() = myStatistic.zeroCount
    override val variance: Double
        get() = myStatistic.variance
    override val min: Double
        get() = myStatistic.min
    override val max: Double
        get() = myStatistic.max
    override val kurtosis: Double
        get() = myStatistic.kurtosis
    override val skewness: Double
        get() = myStatistic.skewness
    override val standardError: Double
        get() = myStatistic.standardError
    override val lag1Covariance: Double
        get() = myStatistic.lag1Covariance
    override val lag1Correlation: Double
        get() = myStatistic.lag1Correlation
    override val vonNeumannLag1TestStatistic: Double
        get() = myStatistic.vonNeumannLag1TestStatistic

    override fun halfWidth(level: Double): Double {
        return myStatistic.halfWidth(level)
    }

    override fun leadingDigitRule(multiplier: Double): Int {
        return myStatistic.leadingDigitRule(multiplier)
    }

    override fun copyOfAsStatistic(): Statistic {
        return myStatistic.instance()
    }

    override fun collect(obs: Double) {
        if (obs.isMissing()) {
            numberMissing++
            return
        }
        if (obs < firstBinLowerLimit) {
            underFlowCount++
        } else if (obs >= lastBinUpperLimit) {
            overFlowCount++
        } else {
            val bin = findBin(obs)
            bin.increment()
            // collect statistics on only binned observations
            myStatistic.collect(obs)
        }
    }

    override fun findBin(x: Double): HistogramBin {
        for (bin in myBins) {
            if (x < bin.upperLimit) {
                return bin
            }
        }
        // bin must be found, but just in case
        val s = "The observation = $x could not be binned!"
        throw IllegalStateException(s)
    }

    override fun reset() {
        numberMissing = 0.0
        myStatistic.reset()
        overFlowCount = 0.0
        underFlowCount = 0.0
        for (bin in myBins) {
            bin.reset()
        }
    }

    override fun binNumber(x: Double): Int {
        val bin = findBin(x)
        return bin.binNumber
    }

    override val numberBins: Int
        get() = myBins.size

    override fun bin(x: Double): HistogramBin {
        val bin = findBin(x)
        return bin.instance()
    }

    override fun bin(binNum: Int): HistogramBin {
        return myBins[binNum - 1].instance()
    }

    override val bins: List<HistogramBin>
        get() {
            val bins: MutableList<HistogramBin> = ArrayList()
            for (bin in myBins) {
                bins.add(bin.instance())
            }
            return bins
        }

    override val binArray: Array<HistogramBin>
        get() {
            return bins.toTypedArray()
        }

    override val breakPoints: DoubleArray
        get() {
            val b = DoubleArray(myBins.size + 1)
            for ((i, bin) in myBins.withIndex()) {
                b[i] = bin.lowerLimit
            }
            b[myBins.size] = bin(numberBins).upperLimit
            return b
        }

    override val binCounts: DoubleArray
        get() {
            val counts = DoubleArray(numberBins)
            for ((i, bin) in myBins.withIndex()) {
                counts[i] = bin.count()
            }
            return counts
        }

    override fun binCount(x: Double): Double {
        return findBin(x).count()
    }

    override fun binCount(binNum: Int): Double {
        return myBins[binNum - 1].count()
    }

    override fun binFraction(binNum: Int): Double {
        val n = myStatistic.count
        return if (n > 0.0) {
            binCount(binNum) / n
        } else {
            Double.NaN
        }
    }

    override fun binFraction(x: Double): Double {
        return binFraction(binNumber(x))
    }

    override fun cumulativeBinCount(x: Double): Double {
        return cumulativeBinCount(binNumber(x))
    }

    override fun cumulativeBinCount(binNum: Int): Double {
        if (binNum < 0) {
            return 0.0
        }
        if (binNum > myBins.size) {
            return myStatistic.count
        }
        var sum = 0.0
        for (i in 1..binNum) {
            sum = sum + binCount(i)
        }
        return sum
    }

    override fun cumulativeBinFraction(binNum: Int): Double {
        val n = myStatistic.count
        return if (n > 0.0) {
            cumulativeBinCount(binNum) / n
        } else {
            Double.NaN
        }
    }

    override fun cumulativeBinFraction(x: Double): Double {
        return cumulativeBinFraction(binNumber(x))
    }

    override fun cumulativeCount(binNum: Int): Double {
        if (binNum < 0) {
            return underFlowCount
        }
        return if (binNum > myBins.size) {
            totalCount
        } else underFlowCount + cumulativeBinCount(binNum)
    }

    override fun cumulativeCount(x: Double): Double {
        return cumulativeCount(binNumber(x))
    }

    override fun cumulativeFraction(binNum: Int): Double {
        val n = totalCount
        return if (n > 0.0) {
            cumulativeCount(binNum) / n
        } else {
            Double.NaN
        }
    }

    override fun cumulativeFraction(x: Double): Double {
        return cumulativeFraction(binNumber(x))
    }

    override fun toString(): String {
        val sb = StringBuilder()
        sb.append(asString())
        sb.appendLine()
        sb.append("Statistics on data collected within bins:")
        sb.appendLine()
        sb.append("-------------------------------------")
        sb.appendLine()
        sb.append(myStatistic)
        sb.append("-------------------------------------")
        sb.appendLine()
//        sb.append("Recommended break points based on all observed data")
//        sb.appendLine()
//        val bp = recommendBreakPoints(this)
//        sb.append(bp.contentToString())
//        sb.appendLine()
//        sb.append("-------------------------------------")
        return sb.toString()
    }

    companion object {
        /**
         * Create a histogram with the lower limit set to zero
         *
         * @param upperLimit the upper limit of the last bin cannot be positive infinity
         * @param numBins    the number of bins to create must be greater than 0
         * @return the histogram
         */
        @JvmStatic
        fun create(upperLimit: Double, numBins: Int): HistogramIfc {
            return create(0.0, upperLimit, numBins, null)
        }

        /**
         * Create a histogram
         *
         * @param lowerLimit lower limit of first bin, cannot be negative infinity
         * @param upperLimit the upper limit of the last bin cannot be positive infinity
         * @param numBins    the number of bins to create must be greater than 0
         * @return the histogram
         */
        @JvmStatic
        fun create(lowerLimit: Double, upperLimit: Double, numBins: Int): HistogramIfc {
            return create(lowerLimit, upperLimit, numBins, null)
        }

        /**
         * Create a histogram with the given name based on the provided values
         *
         * @param lowerLimit lower limit of first bin, cannot be negative infinity
         * @param upperLimit the upper limit of the last bin cannot be positive infinity
         * @param numBins    the number of bins to create must be greater than zero
         * @param name       the name of the histogram
         * @return the histogram
         */
        @JvmStatic
        fun create(lowerLimit: Double, upperLimit: Double, numBins: Int, name: String?): HistogramIfc {
            return Histogram(createBreakPoints(lowerLimit, upperLimit, numBins), name)
        }

        /**
         * @param numBins    the number of bins to make must be greater than zero
         * @param lowerLimit the lower limit of the first bin cannot be negative infinity
         * @param width      the width of each bin must be greater than zero
         * @return the created histogram
         */
        @JvmStatic
        fun create(lowerLimit: Double, numBins: Int, width: Double): HistogramIfc {
            return Histogram(createBreakPoints(lowerLimit, numBins, width))
        }

        /**
         * Divides the range equally across the number of bins.
         *
         * @param lowerLimit lower limit of first bin, cannot be negative infinity
         * @param upperLimit the upper limit of the last bin cannot be positive infinity
         * @param numBins    the number of bins to create must be greater than zero
         * @return the break points
         */
        @JvmStatic
        fun createBreakPoints(lowerLimit: Double, upperLimit: Double, numBins: Int): DoubleArray {
            require(!lowerLimit.isInfinite()) { "The lower limit of the range cannot be infinite." }
            require(!upperLimit.isInfinite()) { "The upper limit of the range cannot be infinite." }
            require(lowerLimit < upperLimit) { "The lower limit must be < the upper limit of the range" }
            require(numBins > 0) { "The number of bins must be > 0" }
            val binWidth = (upperLimit - lowerLimit) / numBins
            //    val binWidth = KSLMath.roundToScale((upperLimit - lowerLimit) / numBins, false)
            //           println("binWidth = $binWidth")
            val b = createBreakPoints(lowerLimit, numBins, binWidth)
            // ensures last break point is not past the upper limit due to round-off accumulation
            if (b.last() > upperLimit) {
                b[b.lastIndex] = upperLimit
            }
            return b
        }

        /**
         * @param numBins    the number of bins to make must be greater than 0
         * @param lowerLimit the lower limit of the first bin cannot be negative infinity
         * @param width      the width of each bin must be greater than 0
         * @return the constructed break points
         */
        @JvmStatic
        fun createBreakPoints(lowerLimit: Double, numBins: Int, width: Double): DoubleArray {
            require(!lowerLimit.isInfinite()) { "The lower limit of the range cannot be infinite." }
            require(numBins > 0) { "The number of bins must be > 0" }
            require(width > 0) { "The width of the bins must be > 0" }
            //TODO adding small widths can cause points to have issues with numerical precision
            // causing not nice break points
            // https://hipparchus.org/apidocs/org/hipparchus/util/Precision.html#round(double,int,java.math.RoundingMode)
            // https://www.baeldung.com/java-round-decimal-number
            val points = DoubleArray(numBins + 1)
            points[0] = lowerLimit
            for (i in 1 until points.size) {
                points[i] = points[i - 1] + width
            }
            return points
        }

        /**
         * @param breakPoints the break points w/o negative infinity
         * @return the break points with Double.NEGATIVE_INFINITY as the first break point
         */
        @JvmStatic
        @Suppress("unused")
        fun addNegativeInfinity(breakPoints: DoubleArray): DoubleArray {
            require(breakPoints.isNotEmpty()) { "The break points array was empty" }
            val b = DoubleArray(breakPoints.size + 1)
            System.arraycopy(breakPoints, 0, b, 1, breakPoints.size)
            b[0] = Double.NEGATIVE_INFINITY
            return b
        }

        /**
         * @param lowerLimit the lower limit to add to the break points
         * @param breakPoints the break points w/o a lower limit
         * @return the break points with the lower limit as the first break point
         */
        @JvmStatic
        fun addLowerLimit(lowerLimit: Double, breakPoints: DoubleArray): DoubleArray {
            require(breakPoints.isNotEmpty()) { "The break points array was empty" }
            if (lowerLimit >= breakPoints[0]) {
                return breakPoints.copyOf()
            }
            require(lowerLimit < breakPoints[0]) { "The new lower limit must be less than the starting break point" }
            return breakPoints.insertAt(lowerLimit, 0)
        }

        /**
         * @param upperLimit the upper limit to add to the break points
         * @param breakPoints the current break points
         * @return the break points with [upperLimit] as the last break point
         */
        @JvmStatic
        fun addUpperLimit(upperLimit: Double, breakPoints: DoubleArray): DoubleArray {
            require(breakPoints.isNotEmpty()) { "The break points array was empty" }
            if (upperLimit <= breakPoints.last()) {
                return breakPoints.copyOf()
            }
            require(upperLimit > breakPoints.last()) { "The new upper limit must be greater than the current last break point" }
            return breakPoints.insertAt(upperLimit, breakPoints.size)
        }

        /**
         * @param breakPoints the break points w/o positive infinity
         * @return the break points with Double.POSITIVE_INFINITY as the last break point
         */
        @JvmStatic
        fun addPositiveInfinity(breakPoints: DoubleArray): DoubleArray {
            require(breakPoints.isNotEmpty()) { "The break points array was empty" }
            val b = breakPoints.copyOf(breakPoints.size + 1)
            b[b.size - 1] = Double.POSITIVE_INFINITY
            return b
        }

        /**
         * Recommends break points whose bins hold every one of the observations.
         * http://www.fmrib.ox.ac.uk/analysis/techrep/tr00mj2/tr00mj2/node24.html
         *
         * @param observations observations for a histogram
         * @return a set of break points based on some theory
         */
        @JvmStatic
        fun recommendBreakPoints(observations: DoubleArray): DoubleArray {
            require(observations.isNotEmpty()) { "The supplied observations array was empty" }
            if (observations.size == 1) {
                // use the sole observation
                val b = DoubleArray(1)
                b[0] = floor(observations[0])
                return b
            }
            // 2 or more observations
            val statistic = Statistic(observations)
            return recommendBreakPoints(statistic)
        }

        /**
         * Recommends break points whose bins hold every value from the minimum to the maximum of the statistic. A bin
         * does not hold its upper limit, so the last break point is above the maximum. The first break point is a whole
         * number or, if the values span no more than 0.1, a multiple of the power of ten just above what they span. If
         * the values do not differ, there is one break point, which makes two bins without limits.
         * http://www.fmrib.ox.ac.uk/analysis/techrep/tr00mj2/tr00mj2/node24.html
         * @param statistic the statistics associated with the data are used to form the breakpoints
         * @return the set of break points
         */
        @JvmStatic
        fun recommendBreakPoints(statistic: StatisticIfc): DoubleArray {
            if (statistic.count == 1.0) {
                val b = DoubleArray(1)
                b[0] = floor(statistic.average)
                return b
            }
            // 2 or more observations
            val LL = statistic.min
            val UL = statistic.max
            if (KSLMath.equal(LL, UL)) {
                // essentially the same, go back to 1 observation
                val b = DoubleArray(1)
                b[0] = floor(LL)
                return b
            }
            // more than 2 and some spread
            // try to approximate a reasonable number of bins from the observations
            // first determine a reasonable bin width
            val s = statistic.standardDeviation
            val n = statistic.count
            // round the width to a reasonable scale
            val binWidth = recommendBinWidth(n, s)
            val (lower, upper) = roundedLimits(LL, UL)
            val nb = (upper - lower) / binWidth
            val numBins = ceil(nb).toInt()
            val points = createBreakPoints(lower, numBins, binWidth)
            if (points.last() > UL) return points
            // a bin does not hold its upper limit, so a maximum that falls on the last break point needs one more bin
            // (for values so large that adding the width changes nothing, the next number up ends that bin)
            return points + maxOf(points.last() + binWidth, Math.nextUp(UL))
        }

        /**
         *  Recommends a histogram bin width based on this [paper](http://www.fmrib.ox.ac.uk/analysis/techrep/tr00mj2/tr00mj2/node24.html)
         *  @param numObs the number of observations
         *  @param stdDev the standard deviation of the observations
         */
        @JvmStatic
        fun recommendBinWidth(numObs: Double, stdDev: Double): Double {
            require(numObs > 1.0) { "The number of observations must be > 1" }
            require(stdDev > 0.0) { "The standard deviation must be > 0.0" }
            // http://www.fmrib.ox.ac.uk/analysis/techrep/tr00mj2/tr00mj2/node24.html
            //double iqr = 1.35*s;
            // use the more "optimal" estimate
            val width = 3.49 * stdDev * numObs.pow(-1.0 / 3.0)
            // round the width to a reasonable scale
            val binWidth = KSLMath.roundToScale(width, false)
            return binWidth
        }

        /**
         *  Approximates the standard deviation of data via the range.
         *  See equation (9) in [reference](https://bmcmedresmethodol.biomedcentral.com/articles/10.1186/1471-2288-14-135)
         *  @param numObs the number of observations, must be greater than 1
         *  @param range the estimated range of the data, range = min - max. Must be
         *  greater than 0.0.
         */
        @JvmStatic
        @Suppress("unused")
        fun approximateStdDev(numObs: Double, range: Double) : Double {
            require(numObs > 1.0) { "The number of observations must be > 1" }
            require(range > 0.0) { "The range must be > 0.0" }
            val p = (numObs - 0.375)/(numObs + 0.25)
            val z2 = 2.0* Normal.stdNormalInvCDF(p)
            return range/z2
        }

        /**
         *  Recommends a suitable number of bins for a histogram. Bins of the recommended width that start at
         *  [min], or at the first break point of [recommendBreakPoints], hold every value up to and including [max].
         *  @param numObs the number of observations to bin, must be greater than 1
         *  @param min the minimum of the data's observations
         *  @param max the maximum of the data's observations
         *  @param stdDev an estimate of the standard deviation of the observations
         */
        @JvmStatic
        @Suppress("unused")
        fun recommendNumBins(numObs: Double, min: Double, max: Double, stdDev: Double): Int {
            require(min.isFinite()) { "The minimum must be finite" }
            require(max.isFinite()) { "The maximum must be finite" }
            require(min < max) { "The minimum must be less than the maximum" }
            require(!KSLMath.equal(min, max)) { "The minimum must be less than the maximum" }
            val bw = recommendBinWidth(numObs, stdDev)
            // now compute a number of bins for this width
            val (lower, upper) = roundedLimits(min, max)
            val nb = (upper - lower) / bw
            val numBins = ceil(nb).toInt()
            // a bin does not hold its upper limit, so a maximum that ends the last bin needs one more bin
            return if (lower + numBins * bw > max) numBins else numBins + 1
        }

        /**
         *  Rounds the limits of some data outward: to whole numbers or, if the data span no more than 0.1, to multiples
         *  of the power of ten just above what they span. Whole numbers there would make nearly every bin an empty one.
         */
        private fun roundedLimits(min: Double, max: Double): Pair<Double, Double> {
            // the difference of 0.3 and 0.4, say, is just above 0.1
            val digits = floor(-log10(max - min) + 1.0e-9).coerceAtLeast(0.0)
            if (digits == 0.0) return Pair(floor(min), ceil(max))
            // multiplying and dividing by a power of ten, which is exact, keeps limits such as 0.3 exact
            val scale = 10.0.pow(digits)
            val low = floor(min * scale)
            val high = ceil(max * scale)
            // the product may round past a whole number
            val lower = if (low / scale <= min) low / scale else (low - 1.0) / scale
            val upper = if ((high - 1.0) / scale >= max) (high - 1.0) / scale else high / scale
            return Pair(lower, upper)
        }

        /** Creates a list of ordered bins for use in a histogram
         *
         * @param breakPoints the break points
         * @return the list of histogram bins
         */
        @JvmStatic
        fun makeBins(breakPoints: DoubleArray): List<HistogramBin> {
            require(breakPoints.isNotEmpty()) { "The break points array was empty" }
            val binList: MutableList<HistogramBin> = ArrayList()
            // remove any duplicates and make strictly increasing
            val bp = if (!KSLArrays.isStrictlyIncreasing(breakPoints)) {
                // sort them to be increasing
                breakPoints.sort()
                // make them unique
                breakPoints.toSet().toDoubleArray()
                // might only have 1 break point again
            } else {
                breakPoints
            }
            // case of 1 break point must be handled
            if (bp.size == 1) {
                // two bins, 1 below and 1 above
                binList.add(HistogramBin(1, Double.NEGATIVE_INFINITY, bp[0]))
                binList.add(HistogramBin(2, bp[0], Double.POSITIVE_INFINITY))
                return binList
            }
            // two or more break points, make the bins
            for (i in 1 until bp.size) {
                binList.add(HistogramBin(i, bp[i - 1], bp[i]))
            }
            return binList
        }

        /**
         *  Creates a default histogram based on default break points for the supplied data
         */
        @JvmStatic
        @JvmOverloads
        fun create(
            array: DoubleArray,
            breakPoints: DoubleArray = recommendBreakPoints(array),
            name: String? = null
        ): Histogram {
            val h = Histogram(breakPoints, name)
            h.collect(array)
            return h
        }
    }

}

fun main() {
    val d = ExponentialRV(2.0)
    val points = Histogram.createBreakPoints(0.0, 10, 0.25)
    val h1: HistogramIfc = Histogram(points)
    val h2: HistogramIfc = Histogram(Histogram.addPositiveInfinity(points), name = "TestHistogram")
    for (i in 1..100) {
        val x = d.value
        h1.collect(x)
        h2.collect(x)
    }
//    println(h1)
    println(h2)
    println()
    println(h2.toDataFrame())
}