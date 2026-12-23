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


package ksl.examples.general.models.scooters

/**
 * The Erlang B probability B(c, a): the proportion of arrivals lost by a loss system with [c]
 * servers and offered load [a], by the recursion
 * B(0, a) = 1 and B(k, a) = a B(k-1, a) / (k + a B(k-1, a)). It holds for any service-time
 * distribution with the same mean.
 */
fun erlangB(c: Int, a: Double): Double {
    require(c >= 0 && a > 0.0)
    var b = 1.0
    for (k in 1..c) b = a * b / (k + a * b)
    return b
}

/**
 * The expected number of scooters in use when no hub empties or fills: by Little's law, the
 * sum over pairs of hubs of the rate of rides from i to j times the mean ride time from i to j.
 */
fun expectedInUse(
    arrivalRatesPerHour: List<Double> = SSU.ARRIVALS_PER_HOUR,
    destinationProbs: List<List<Double>> = SSU.DESTINATIONS,
    rideTimes: Map<Pair<Int, Int>, Triangular> = SSU.RIDE_TIMES
): Double {
    var sum = 0.0
    for (i in arrivalRatesPerHour.indices) for (j in arrivalRatesPerHour.indices) {
        val p = destinationProbs[i][j]
        if (p > 0.0) sum += arrivalRatesPerHour[i] / 60.0 * p * SSU.rideTime(rideTimes, i, j).mean
    }
    return sum
}

/**
 * The expected time-average number in use over a day of length T that starts with none in use,
 * when no hub empties or fills. It is [expectedInUse] less the start-up deficit: a flow with rate
 * r and ride time R falls short of its long-run level by r E(R^2) / 2 in total over the day, so
 * the average falls short by the sum of r E(R^2) / (2T). For the base case the deficit is about 0.025.
 */
fun expectedInUseOverDay(
    arrivalRatesPerHour: List<Double> = SSU.ARRIVALS_PER_HOUR,
    destinationProbs: List<List<Double>> = SSU.DESTINATIONS,
    rideTimes: Map<Pair<Int, Int>, Triangular> = SSU.RIDE_TIMES,
    dayLength: Double = SSU.DAY_LENGTH
): Double {
    var deficit = 0.0
    for (i in arrivalRatesPerHour.indices) for (j in arrivalRatesPerHour.indices) {
        val p = destinationProbs[i][j]
        if (p <= 0.0) continue
        val t = SSU.rideTime(rideTimes, i, j)
        val variance = (t.min * t.min + t.mode * t.mode + t.max * t.max -
                t.min * t.mode - t.min * t.max - t.mode * t.max) / 18.0
        deficit += arrivalRatesPerHour[i] / 60.0 * p * (variance + t.mean * t.mean) / 2.0
    }
    return expectedInUse(arrivalRatesPerHour, destinationProbs, rideTimes) - deficit / dayLength
}

/**
 *  The exact answers for the M/M/c+M queue: `c` servers, Poisson arrivals at rate `lambda`, exponential
 *  service at rate `mu` per server, and exponential patience at rate `theta` per waiting customer.
 *
 *  The number in the system is a birth-death process: it rises at rate `lambda` and falls at rate
 *  `min(n, c) mu + max(n - c, 0) theta`, since each of the `n - c` waiting customers abandons at rate `theta`.
 *  Its stationary distribution gives the mean number waiting, `Lq`. Customers abandon at total rate
 *  `theta Lq`, so the probability that a customer abandons is `theta Lq / lambda`, and by Little's law the mean
 *  wait of all customers, served or not, is `Lq / lambda`.
 */
class ErlangA(val lambda: Double, val mu: Double, val theta: Double, val c: Int) {

    /** The mean number of customers waiting. */
    val meanNumberWaiting: Double

    init {
        require(lambda > 0.0 && mu > 0.0 && theta > 0.0 && c >= 1) { "rates must be > 0 and c >= 1" }
        // p(n) is proportional to the product of birth over death rates up to n; stop when it is negligible
        var term = 1.0
        var total = 1.0
        var waiting = 0.0
        var n = 0
        while (true) {
            n++
            term *= lambda / (minOf(n, c) * mu + maxOf(n - c, 0) * theta)
            total += term
            waiting += maxOf(n - c, 0) * term
            if (n > c && term < 1.0e-16 * total) break
        }
        meanNumberWaiting = waiting / total
    }

    /** The probability that a customer abandons. */
    val probAbandon: Double get() = theta * meanNumberWaiting / lambda

    /** The mean time in queue of all customers, those who abandon included. */
    val meanWait: Double get() = meanNumberWaiting / lambda
}
