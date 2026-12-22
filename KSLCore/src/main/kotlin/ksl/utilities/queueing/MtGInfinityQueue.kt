/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2024  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.utilities.queueing

import ksl.modeling.nhpp.PiecewiseConstantRateFunction
import ksl.utilities.distributions.Constant
import ksl.utilities.distributions.ContinuousDistributionIfc
import ksl.utilities.distributions.DistributionFunctionIfc
import ksl.utilities.distributions.DistributionIfc
import ksl.utilities.distributions.Exponential
import ksl.utilities.distributions.Gamma
import org.hipparchus.analysis.integration.IterativeLegendreGaussIntegrator
import kotlin.math.exp
import kotlin.math.expm1
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 *  The infinite-server station under a time-varying arrival rate (Mt/G/inf). Arrivals are
 *  Poisson with a rate that is constant on each interval of [rateFunction], as KSL's NHPP arrival
 *  generators take it; every arrival gets a server at once; service times are independent with
 *  the distribution [serviceDistribution]; the station is empty at time 0, where the rate function
 *  starts. After the rate function's range, [lastRate] decides the rate: `Double.NaN` (the
 *  default) repeats the pattern, and a number is the rate from then on, as `NHPPTimeBtwEventRV`
 *  treats it.
 *
 *  The number in the system at time t is then exactly Poisson with mean
 *  m(t), the integral over u from 0 to t of lambda(u) P(S > t - u) (Eick, Massey and Whitt, 1993).
 *  The model gives m(t) ([expectedNumberInSystem]), the distribution of the number at a time
 *  ([probabilityOfN]), the arrivals expected in an interval ([expectedArrivals]) and the average
 *  number over a window of time ([timeAverageNumberInSystem]), the value a simulation's
 *  time-weighted average over that window estimates.
 *
 *  The service distribution is a continuous distribution whose domain starts at 0 or above, or a
 *  `Constant`, with a finite, positive mean (check with `isValid` on the companion). Exponential and
 *  constant service are computed in closed form; any other distribution is integrated from its
 *  CDF to a relative accuracy of about 1e-10. Arrivals older than the service distribution's
 *  1 - 1e-15 quantile are taken as gone; when that quantile cannot be computed or is infinite,
 *  every arrival since time 0 is counted. The model works with copies of the rate function and the
 *  service distribution, so changing those objects afterwards does not change it. A model run with
 *  a generator's `rateScale` of s is compared with a station built from `rateFunction.instance(s)`
 *  and a last rate of s times the generator's.
 *
 *  A time or a window outside the model's range is misuse: the functions that take one throw an
 *  `IllegalArgumentException`, and `isValidTime` and `isValidWindow` on the companion are the
 *  checks.
 *
 *  Unlike the steady-state models of [QueueingStationIfc], every measure is a function of time:
 *  the model has no utilization, no servers and no relaxation time, and nothing waits (the time in
 *  the system is the service time).
 */
class MtGInfinityQueue @JvmOverloads constructor(
    rateFunction: PiecewiseConstantRateFunction,
    serviceDistribution: DistributionFunctionIfc,
    val lastRate: Double = Double.NaN
) {
    init {
        require(isValidLastRate(lastRate)) { "The last rate must be NaN (repeat the pattern) or finite and >= 0: $lastRate" }
        require(isValidService(serviceDistribution)) {
            "The service distribution must be continuous with a domain starting at 0 or above, or constant, and " +
                "have a finite, positive mean. Check with MtGInfinityQueue.isValid."
        }
    }

    /**
     *  The service distribution: a copy of the one supplied, so that changing that one afterwards
     *  does not change this model.
     */
    val serviceDistribution: DistributionFunctionIfc = when (serviceDistribution) {
        is DistributionIfc -> serviceDistribution.instance()
        else -> serviceDistribution
    }

    /** The arrival rate function: a copy of the one supplied. */
    val rateFunction: PiecewiseConstantRateFunction = rateFunction.instance()

    /** The model's notation. */
    val notation: String = "Mt/G/inf"

    /** Every value of this model is exact and depends on time. */
    val kind: ValueKind = ValueKind.EXACT_TIME_DEPENDENT

    /** The conditions the model checked, in words. */
    val conditions: List<String> = listOf(
        "service distribution continuous or constant",
        "service domain starts at 0 or above",
        "mean service time finite and > 0",
        "last rate NaN (repeat) or >= 0"
    )

    /** The properties of the system the model presumes and cannot check. */
    val assumptions: List<String> = listOf(
        "Poisson arrivals at the piecewise-constant rate",
        "independent service times, independent of the arrivals",
        "a server for every arrival",
        "empty at time 0"
    )

    /** The mean service time E(S). */
    val meanServiceTime: Double = serviceDistribution.mean()

    private val myDurations: DoubleArray = this.rateFunction.durations
    private val myRates: DoubleArray = this.rateFunction.rates
    private val myStarts: DoubleArray = DoubleArray(myDurations.size).also { s ->
        for (k in 1 until s.size) s[k] = s[k - 1] + myDurations[k - 1]
    }
    private val myCycleLength: Double = myStarts.last() + myDurations.last()
    private val myRepeats: Boolean = lastRate.isNaN()

    private val myExponentialMean: Double? = (serviceDistribution as? Exponential)?.mean
    private val myConstant: Double? = (serviceDistribution as? Constant)?.value

    /** Beyond this age an arrival is taken as gone: the 1 - 1e-15 quantile, or infinity. */
    private val myHorizon: Double = when {
        myExponentialMean != null -> myExponentialMean * ln(1.0e15)
        myConstant != null -> myConstant
        else -> runCatching { serviceDistribution.invCDF(1.0 - 1.0e-15) }.getOrNull()
            ?.takeIf { it.isFinite() && it > 0.0 } ?: Double.POSITIVE_INFINITY
    }

    private val myIntegrator = IterativeLegendreGaussIntegrator(16, 1.0e-10, 1.0e-14)

    /**
     *  Points of the support where the survival function may bend sharply, starting at 0, with the
     *  integrals from 0 to each of P(S > y) and of y P(S > y), so that a call integrates one piece.
     */
    private val myPieces: Pieces by lazy {
        val points = (listOf(0.0) + listOf(1.0e-6, 0.01, 0.1, 0.25, 0.5, 0.75, 0.9, 0.99, 0.999, 0.9999, 0.99999, 1.0 - 1.0e-8)
            .mapNotNull { p -> runCatching { serviceDistribution.invCDF(p) }.getOrNull() }
            .filter { it.isFinite() && it > 0.0 && it < myHorizon })
            .distinct().sorted()
        val s0 = DoubleArray(points.size)
        val s1 = DoubleArray(points.size)
        for (i in 1 until points.size) {
            s0[i] = s0[i - 1] + integrate(points[i - 1], points[i]) { y -> survival(y) }
            s1[i] = s1[i - 1] + integrate(points[i - 1], points[i]) { y -> y * survival(y) }
        }
        Pieces(points.toDoubleArray(), s0, s1)
    }

    private class Pieces(val points: DoubleArray, val survivalIntegral: DoubleArray, val weightedIntegral: DoubleArray) {
        /** The last point at or below [x]. */
        fun indexAtOrBelow(x: Double): Int {
            var i = points.size - 1
            while (i > 0 && points[i] > x) i--
            return i
        }
    }

    private val myHorizonH: Double by lazy { numericH(myHorizon) }
    private val myHorizonG: Double by lazy { numericG(myHorizon) }

    /** The expected number in the system at [time] (>= 0): m(t). */
    fun expectedNumberInSystem(time: Double): Double {
        require(isValidTime(time)) { "The time must be finite and >= 0: $time. Check with MtGInfinityQueue.isValidTime." }
        var m = 0.0
        for (seg in segments(max(0.0, time - myHorizon), time)) {
            m += seg.rate * (h(time - seg.start) - h(time - seg.end))
        }
        return max(0.0, m)
    }

    /** The probability that [n] are in the system at [time] (>= 0): Poisson with mean m(t). */
    fun probabilityOfN(n: Int, time: Double): Double {
        val m = expectedNumberInSystem(time)
        if (n < 0) return 0.0
        if (m == 0.0) return if (n == 0) 1.0 else 0.0
        return exp(n * ln(m) - m - Gamma.logGammaFunction(n + 1.0))
    }

    /** The arrivals expected from [start] to [end]: the integral of the rate (0 <= start < end). */
    fun expectedArrivals(start: Double, end: Double): Double {
        requireWindow(start, end)
        var total = 0.0
        for (seg in segments(start, end)) {
            total += seg.rate * (min(end, seg.end) - max(start, seg.start))
        }
        return total
    }

    /**
     *  The average number in the system from [start] to [end] (0 <= start < end): the integral
     *  of m(t) over the window divided by its length. A simulation that starts empty at time 0,
     *  with a warm-up of [start] and a run length of [end], estimates it by the across-replication
     *  average of its time-weighted number in the system.
     */
    fun timeAverageNumberInSystem(start: Double, end: Double): Double {
        requireWindow(start, end)
        var total = 0.0
        for (seg in segments(max(0.0, start - myHorizon), end)) {
            total += seg.rate * (g(end - seg.start) - g(start - seg.start) - g(end - seg.end) + g(start - seg.end))
        }
        return max(0.0, total / (end - start))
    }

    /** A few lines giving the model, its values at [start] and [end] and over that window, the conditions and assumptions. */
    fun summary(start: Double, end: Double): String = buildString {
        appendLine("$notation (${kind.name.lowercase().replace('_', ' ')})")
        appendLine("  rates ${myRates.joinToString()} over durations ${myDurations.joinToString()}" +
            if (myRepeats) ", repeating" else ", then $lastRate")
        appendLine("  mean service time = $meanServiceTime")
        appendLine("  m($start) = ${expectedNumberInSystem(start)}, m($end) = ${expectedNumberInSystem(end)}")
        appendLine("  average number in the system over ($start, $end) = ${timeAverageNumberInSystem(start, end)}")
        appendLine("  conditions checked: ${conditions.joinToString("; ")}")
        append("  assumes: ${assumptions.joinToString("; ")}")
    }

    override fun toString(): String =
        "MtGInfinityQueue(${myRates.size} rate intervals, E(S)=${"%.4g".format(meanServiceTime)}" +
            (if (myRepeats) ", repeating)" else ", then $lastRate)")

    private fun requireWindow(start: Double, end: Double) {
        require(isValidWindow(start, end)) {
            "The window must have 0 <= start < end, both finite: ($start, $end). Check with MtGInfinityQueue.isValidWindow."
        }
    }

    private class Segment(val start: Double, val end: Double, val rate: Double)

    /** The rate intervals that overlap (from, to), from the repeated or extended rate function. */
    private fun segments(from: Double, to: Double): List<Segment> {
        val list = mutableListOf<Segment>()
        if (myRepeats) {
            var cycle = floor(from / myCycleLength)
            while (cycle * myCycleLength < to) {
                val offset = cycle * myCycleLength
                for (k in myRates.indices) {
                    val a = offset + myStarts[k]
                    val b = a + myDurations[k]
                    if (a < to && b > from && myRates[k] > 0.0) list.add(Segment(a, b, myRates[k]))
                }
                cycle += 1.0
            }
        } else {
            for (k in myRates.indices) {
                val a = myStarts[k]
                val b = a + myDurations[k]
                if (a < to && b > from && myRates[k] > 0.0) list.add(Segment(a, b, myRates[k]))
            }
            if (myCycleLength < to && lastRate > 0.0) {
                list.add(Segment(myCycleLength, Double.POSITIVE_INFINITY, lastRate))
            }
        }
        return list
    }

    /** H(x) = E(min(S, x)), the integral of P(S > y) from 0 to x; 0 for x <= 0. */
    private fun h(x: Double): Double {
        if (x <= 0.0) return 0.0
        myExponentialMean?.let { mu -> return -mu * expm1(-x / mu) }
        myConstant?.let { c -> return min(x, c) }
        return if (x >= myHorizon) myHorizonH else numericH(x)
    }

    /** G(x), the integral of H from 0 to x; 0 for x <= 0. */
    private fun g(x: Double): Double {
        if (x <= 0.0) return 0.0
        myExponentialMean?.let { mu -> return mu * x + mu * mu * expm1(-x / mu) }
        myConstant?.let { c -> return if (x <= c) x * x / 2.0 else c * x - c * c / 2.0 }
        return if (x >= myHorizon) myHorizonG + myHorizonH * (x - myHorizon) else numericG(x)
    }

    private fun survival(y: Double): Double = 1.0 - serviceDistribution.cdf(y)

    private fun numericH(x: Double): Double {
        val pc = myPieces
        val i = pc.indexAtOrBelow(x)
        return pc.survivalIntegral[i] + integrate(pc.points[i], x) { y -> survival(y) }
    }

    /**
     *  The integral of (x - y) P(S > y) from 0 to x, which equals the integral of H from 0 to x:
     *  x times the integral of P(S > y), less the integral of y P(S > y).
     */
    private fun numericG(x: Double): Double {
        val pc = myPieces
        val i = pc.indexAtOrBelow(x)
        val head = x * pc.survivalIntegral[i] - pc.weightedIntegral[i]
        return head + integrate(pc.points[i], x) { y -> (x - y) * survival(y) }
    }

    private fun integrate(from: Double, to: Double, f: (Double) -> Double): Double =
        if (to > from) myIntegrator.integrate(Int.MAX_VALUE, { y -> f(y) }, from, to) else 0.0

    companion object {

        /** True when [time] is a time the model gives values at: finite and >= 0. */
        @JvmStatic
        fun isValidTime(time: Double): Boolean = time >= 0.0 && time.isFinite()

        /** True when the window from [start] to [end] is one the model averages over: 0 <= start < end, both finite. */
        @JvmStatic
        fun isValidWindow(start: Double, end: Double): Boolean = isValidTime(start) && end.isFinite() && end > start

        /** True when [rate] is NaN (repeat the pattern) or finite and >= 0. */
        @JvmStatic
        fun isValidLastRate(rate: Double): Boolean = rate.isNaN() || (rate >= 0.0 && rate.isFinite())

        /**
         *  True when [distribution] is continuous with a domain that starts at 0 or above, or a `Constant`,
         *  and has a finite, positive mean.
         */
        @JvmStatic
        fun isValidService(distribution: DistributionFunctionIfc): Boolean {
            val lowest = when (distribution) {
                is ContinuousDistributionIfc -> distribution.domain().lowerLimit
                is Constant -> distribution.value
                else -> return false
            }
            if (lowest.isNaN() || lowest < 0.0) return false
            val mean = distribution.mean()
            return mean > 0.0 && mean.isFinite()
        }

        /** True when the model can be built with [serviceDistribution] and [lastRate], whatever the rate function. */
        @JvmStatic
        @JvmOverloads
        fun isValid(serviceDistribution: DistributionFunctionIfc, lastRate: Double = Double.NaN): Boolean = isValidLastRate(lastRate) && isValidService(serviceDistribution)
    }
}
