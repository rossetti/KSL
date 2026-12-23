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
package ksl.utilities.distributions.fitting.mixture

import ksl.utilities.distributions.ContinuousDistributionIfc
import ksl.utilities.exceptions.KSLTooManyIterationsException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 *  Where to evaluate a mixture's density, and how far a quadrature may drift before its answer
 *  stops meaning anything.
 *
 *  The separability bound, the recovery measures and the partition-stability check all compute
 *  their distances here, so the numerics have one definition rather than several that can drift.
 */
internal object DensityQuadrature {

    /**
     *  The number of quadrature points used when none is specified.
     */
    var defaultNumQuadraturePoints: Int = 20001
        set(value) {
            require(value > 2) { "There must be more than two quadrature points" }
            field = value
        }

    /**
     *  The tail probability excluded from each end of a distribution's effective range.
     */
    var defaultTailProbability: Double = 1.0e-6
        set(value) {
            require(value > 0.0 && value < 0.5) { "The tail probability must be within (0, 0.5)" }
            field = value
        }

    /**
     *  How far the density may integrate from the mass its own grid spans before the distances
     *  computed on that grid are treated as meaningless. What is compared is the trapezoid
     *  integral of the density over the grid against the mass its distribution function places
     *  between the grid's first and last points.
     *
     *  The check is the general one rather than a guard against a particular case: whatever the
     *  reason a grid fails to represent a density, that density will not integrate correctly on
     *  it, and no distance measured there means anything.
     */
    var maxQuadratureError: Double = 1.0e-3
        set(value) {
            require(value > 0.0) { "The quadrature error tolerance must be positive" }
            field = value
        }

    /**
     *  The most quantile levels computed for one component of a grid. Bounds the cost of a grid at
     *  this many inverse-CDF calls per component, however many points are asked for.
     */
    const val maxQuantileLevels: Int = 512

    /**
     *  The interval holding essentially all of the mass of every supplied component, or null when
     *  some component's interval cannot be found (see `componentRange`).
     *
     *  @param components the components to cover
     *  @param tailProbability the probability excluded from each end
     */
    fun effectiveRange(
        components: List<ContinuousDistributionIfc>,
        tailProbability: Double = defaultTailProbability
    ): Pair<Double, Double>? {
        require(components.isNotEmpty()) { "There must be at least one component" }
        var lower = Double.MAX_VALUE
        var upper = -Double.MAX_VALUE
        for (c in components) {
            val (low, high) = componentRange(c, tailProbability) ?: return null
            if (low < lower) lower = low
            if (high > upper) upper = high
        }
        return lower to upper
    }

    /**
     *  The interval holding essentially all of one component's mass: its quantiles at the tail
     *  probabilities, kept within its domain. At a finite limit whose quantile cannot be computed the
     *  limit itself is used. At an infinite limit whose quantile cannot be computed the component's
     *  mean plus or minus fifty standard deviations is used when both are finite; otherwise the
     *  component is unmeasurable and this returns null, so that a distance is refused rather than
     *  computed over an invented range.
     *
     *  @param c the component
     *  @param tailProbability the probability excluded from each end
     */
    fun componentRange(c: ContinuousDistributionIfc, tailProbability: Double = defaultTailProbability): Pair<Double, Double>? {
        val domain = c.domain()
        val fallback by lazy(LazyThreadSafetyMode.NONE) { meanSpread(c) }
        val low = quantileOrNull(c, tailProbability)?.let { maxOf(domain.lowerLimit, it) }
            ?: if (domain.lowerLimit.isFinite()) domain.lowerLimit else fallback?.first ?: return null
        val high = quantileOrNull(c, 1.0 - tailProbability)?.let { minOf(domain.upperLimit, it) }
            ?: if (domain.upperLimit.isFinite()) domain.upperLimit else fallback?.second ?: return null
        if (!(high >= low)) return null
        return low to high
    }

    private fun meanSpread(c: ContinuousDistributionIfc): Pair<Double, Double>? {
        val mean = c.mean()
        val sd = sqrt(c.variance())
        if (!mean.isFinite() || !sd.isFinite()) return null
        return (mean - 50.0 * sd) to (mean + 50.0 * sd)
    }

    /**
     *  The inverse CDF at a level, or null when it cannot be computed: the routine rejects the level
     *  or the distribution's parameters, fails to converge, or returns a value that is not finite.
     *  Narrow, so that any other fault inside a quantile routine surfaces rather than silently
     *  becoming a missing abscissa.
     */
    private fun quantileOrNull(c: ContinuousDistributionIfc, p: Double): Double? {
        return try {
            c.invCDF(p).takeIf { it.isFinite() }
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: KSLTooManyIterationsException) {
            null
        }
    }

    /**
     *  The quadrature abscissae for a set of components: one sub-grid per component placed at its
     *  own quantiles, plus an evenly spaced sub-grid over the overall span, merged, sorted and
     *  de-duplicated. Empty when some component is unmeasurable (`componentRange` returns null), so
     *  that every distance computed on it is refused.
     *
     *  **Each component's points follow its mass.** The inverse CDF is computed at up to
     *  `maxQuantileLevels` levels `t + (1 - 2t)(1 - cos(pi u))/2` for `u` evenly spaced in zero to
     *  one, where `t` is the tail probability. The cosine clusters the levels toward zero and one,
     *  where a skewed density changes fastest, and the remaining points of the component's share are
     *  spaced evenly between consecutive quantiles. An evenly spaced grid over the component's range
     *  puts most of its points in a long right tail where there is almost no mass, and misses the
     *  steep part near a limit, so a skewed component fails the mass check on it. A level whose
     *  quantile cannot be computed is skipped; when more than half are, the component falls back to
     *  an even sub-grid over its range.
     *
     *  **A component of a very different scale still gets its own points.** A single uniform grid
     *  over the union of the ranges sets its step by the widest component, so a narrow one falls
     *  between abscissae and contributes nothing but its peak multiplied by that step.
     *
     *  **The overall span bridges the gaps.** Without it the merged grid has wide gaps between the
     *  components, and the trapezoid rule bridges a gap with a straight line from the last point of
     *  one component's tail, enclosing spurious mass proportional to the width of the gap.
     *
     *  **Each finite limit is bracketed,** by a point just outside it and one just inside, each a
     *  thousandth of the way from the limit to the component's nearest interior point. The point
     *  outside collapses the spurious triangle the trapezoid rule would draw up to a density that
     *  jumps at the limit (a uniform, a triangular). The point inside follows a density that is
     *  unbounded at the limit (a gamma with shape below one) as close to the limit as the mass
     *  check needs. Both are placed relative to the component's own points because such a density
     *  can put its first quantile many orders of magnitude closer to the limit than any fixed
     *  offset, and a trapezoid from a fixed offset to the spike would add mass that is not there.
     *  For the same reason, near a finite limit the points are spaced geometrically in their distance
     *  from it wherever neighboring quantiles lie far apart in that distance. When the inverse CDF at
     *  the tail probability underflows to the limit itself (a gamma with a shape below about 0.02)
     *  the density cannot be followed and the distance is refused.
     *
     *  @param components the components whose supports must be covered
     *  @param numPoints the total number of abscissae to distribute among them
     */
    fun grid(
        components: List<ContinuousDistributionIfc>,
        numPoints: Int = defaultNumQuadraturePoints
    ): DoubleArray {
        require(numPoints > 2) { "There must be more than two quadrature points" }
        require(components.isNotEmpty()) { "There must be at least one component" }
        val ranges = components.map { componentRange(it) ?: return DoubleArray(0) }
        val lower = ranges.minOf { it.first }
        val upper = ranges.maxOf { it.second }
        val per = maxOf(3, numPoints / (components.size + 1))
        val points = ArrayList<Double>(numPoints + 4 * components.size)
        evenly(lower, upper, per, points)
        for ((index, c) in components.withIndex()) {
            val (low, high) = ranges[index]
            val start = points.size
            componentPoints(c, low, high, per, points)
            val domain = c.domain()
            val end = points.size
            if (domain.lowerLimit.isFinite()) {
                val limit = domain.lowerLimit
                var nearest = Double.POSITIVE_INFINITY
                for (i in start until end) if (points[i] > limit && points[i] < nearest) nearest = points[i]
                val gap = if (nearest.isFinite()) (nearest - limit) / 1000.0 else 1.0e-9
                points.add(limit - gap)
                if (nearest.isFinite()) points.add(limit + gap)
            }
            if (domain.upperLimit.isFinite()) {
                val limit = domain.upperLimit
                var nearest = Double.NEGATIVE_INFINITY
                for (i in start until end) if (points[i] < limit && points[i] > nearest) nearest = points[i]
                val gap = if (nearest.isFinite()) (limit - nearest) / 1000.0 else 1.0e-9
                points.add(limit + gap)
                if (nearest.isFinite()) points.add(limit - gap)
            }
            // follow a density that changes by orders of magnitude toward a finite limit
            val own = points.subList(start, points.size).toList()
            if (domain.lowerLimit.isFinite()) towardLimit(own, domain.lowerLimit, true, points)
            if (domain.upperLimit.isFinite()) towardLimit(own, domain.upperLimit, false, points)
        }
        val raw = points.toDoubleArray()
        raw.sort()
        // repeated abscissae contribute zero-width trapezoids; dropping them costs nothing and
        // keeps the grid honest about how many distinct points it actually has
        var kept = 0
        for (i in raw.indices) if (i == 0 || raw[i] > raw[kept - 1]) raw[kept++] = raw[i]
        return raw.copyOf(kept)
    }

    /** The largest ratio of distances from a finite limit between neighboring points near it. */
    private const val limitRatio: Double = 1.2

    /** The most points added toward one finite limit of one component. */
    private const val maxLimitPoints: Int = 4096

    /**
     *  Adds points between a component's points wherever two neighbors' distances from a finite limit
     *  differ by more than `limitRatio`, spaced geometrically in that distance, nearest the limit first,
     *  up to `maxLimitPoints`. A density unbounded at the limit (a gamma with a small shape) changes by
     *  orders of magnitude between quantiles there, and evenly spaced points between them let the
     *  trapezoid rule add mass that is not there.
     */
    private fun towardLimit(own: List<Double>, limit: Double, isLower: Boolean, into: MutableList<Double>) {
        val distances = own.map { if (isLower) it - limit else limit - it }.filter { it > 0.0 }.distinct().sorted()
        var added = 0
        for (i in 1 until distances.size) {
            val a = distances[i - 1]
            val b = distances[i]
            if (b <= limitRatio * a) continue
            val count = minOf(ceil(ln(b / a) / ln(limitRatio)).toInt() - 1, maxLimitPoints - added)
            if (count <= 0) break
            val r = (b / a).pow(1.0 / (count + 1))
            var d = a
            repeat(count) {
                d *= r
                into.add(if (isLower) limit + d else limit - d)
            }
            added += count
        }
    }

    private fun evenly(low: Double, high: Double, count: Int, into: MutableList<Double>) {
        val step = if (high > low) (high - low) / (count - 1) else 0.0
        for (i in 0 until count) into.add(low + i * step)
    }

    /** One component's share of the grid, at its quantiles with even spacing between them. */
    private fun componentPoints(
        c: ContinuousDistributionIfc,
        low: Double,
        high: Double,
        share: Int,
        into: MutableList<Double>
    ) {
        val t = defaultTailProbability
        val m = minOf(maxQuantileLevels, share)
        val quantiles = ArrayList<Double>(m)
        for (j in 0 until m) {
            val u = j.toDouble() / (m - 1)
            val p = t + (1.0 - 2.0 * t) * (1.0 - cos(PI * u)) / 2.0
            val q = quantileOrNull(c, p) ?: continue
            quantiles.add(q.coerceIn(low, high))
        }
        if (2 * quantiles.size < m) {
            evenly(low, high, share, into)
            return
        }
        val levels = quantiles.distinct().sorted()
        into.addAll(levels)
        if (levels.size < 2) return
        val between = maxOf(0, (share - levels.size) / (levels.size - 1))
        if (between == 0) return
        for (i in 1 until levels.size) {
            val a = levels[i - 1]
            val step = (levels[i] - a) / (between + 1)
            for (k in 1..between) into.add(a + k * step)
        }
    }

    /**
     *  The density of a weighted mixture at a point.
     *
     *  @param weights the mixing weights
     *  @param components the components
     *  @param x where to evaluate
     */
    fun density(
        weights: DoubleArray,
        components: List<ContinuousDistributionIfc>,
        x: Double
    ): Double {
        var sum = 0.0
        for (j in components.indices) sum += weights[j] * components[j].pdf(x)
        return sum
    }

    /**
     *  The distribution function of a weighted mixture at a point.
     *
     *  @param weights the mixing weights
     *  @param components the components
     *  @param x where to evaluate
     */
    fun cumulative(
        weights: DoubleArray,
        components: List<ContinuousDistributionIfc>,
        x: Double
    ): Double {
        var sum = 0.0
        for (j in components.indices) sum += weights[j] * components[j].cdf(x)
        return sum
    }

    /**
     *  The Hellinger distance between two weighted mixtures, on a grid built to represent both.
     *
     *  **Null rather than a number when the grid cannot represent one of them.** Both densities are
     *  integrated as the distance is accumulated, and a mixture whose integrated mass differs from
     *  the mass its own distribution function says the grid spans has not been sampled adequately;
     *  no distance computed there means anything. Returning null says so, as it does when some
     *  component is unmeasurable and the grid is empty. Clamping the answer into its valid range
     *  instead would hide a broken measurement, so the clamp is applied only after both checks pass.
     *
     *  @param weightsA the mixing weights of the first mixture
     *  @param componentsA the components of the first mixture
     *  @param weightsB the mixing weights of the second mixture
     *  @param componentsB the components of the second mixture
     *  @param numPoints the total number of abscissae to distribute over the supports
     *  @return the distance within zero and one, or null when the grid cannot represent both
     */
    fun hellinger(
        weightsA: DoubleArray,
        componentsA: List<ContinuousDistributionIfc>,
        weightsB: DoubleArray,
        componentsB: List<ContinuousDistributionIfc>,
        numPoints: Int = defaultNumQuadraturePoints
    ): Double? {
        require(weightsA.size == componentsA.size) {
            "The first mixture has ${weightsA.size} weights for ${componentsA.size} components"
        }
        require(weightsB.size == componentsB.size) {
            "The second mixture has ${weightsB.size} weights for ${componentsB.size} components"
        }
        val points = grid(componentsA + componentsB, numPoints)
        if (points.size < 2) return null
        return hellingerOn(points, weightsA, componentsA, weightsB, componentsB)
    }

    /**
     *  The Hellinger distance between two weighted mixtures on a given grid, or null when either
     *  density is not finite there or fails the mass check.
     */
    fun hellingerOn(
        points: DoubleArray,
        weightsA: DoubleArray,
        componentsA: List<ContinuousDistributionIfc>,
        weightsB: DoubleArray,
        componentsB: List<ContinuousDistributionIfc>
    ): Double? {
        if (points.size < 2) return null
        var integral = 0.0
        var massA = 0.0
        var massB = 0.0
        var previousDistance = 0.0
        var previousA = 0.0
        var previousB = 0.0
        for (i in points.indices) {
            val a = density(weightsA, componentsA, points[i])
            val b = density(weightsB, componentsB, points[i])
            if (!a.isFinite() || !b.isFinite()) return null
            val gap = sqrt(a) - sqrt(b)
            val h = gap * gap
            if (i > 0) {
                val step = points[i] - points[i - 1]
                integral += 0.5 * (previousDistance + h) * step
                massA += 0.5 * (previousA + a) * step
                massB += 0.5 * (previousB + b) * step
            }
            previousDistance = h
            previousA = a
            previousB = b
        }
        val low = points.first()
        val high = points.last()
        val expectedA = cumulative(weightsA, componentsA, high) - cumulative(weightsA, componentsA, low)
        val expectedB = cumulative(weightsB, componentsB, high) - cumulative(weightsB, componentsB, low)
        if (abs(massA - expectedA) > maxQuadratureError) return null
        if (abs(massB - expectedB) > maxQuadratureError) return null
        return sqrt((0.5 * integral).coerceAtLeast(0.0)).coerceIn(0.0, 1.0)
    }
}
