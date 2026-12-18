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

import ksl.utilities.distributions.Normal
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/**
 *  The Erlang B and C formulas and the fewest servers meeting a delay target. The load is the
 *  offered load in servers: the arrival rate times the mean service time.
 */
object ErlangFunctions {

    /**
     *  The Erlang B formula: the steady-state probability that an arrival finds all [numServers]
     *  busy and is lost, for an M/G/c/c station with [load] offered. Computed by the recursion
     *  B(0) = 1, B(i) = load B(i-1)/(i + load B(i-1)), which is stable for any number of servers.
     */
    @JvmStatic
    fun erlangB(numServers: Int, load: Double): Double {
        require(numServers >= 1) { "The number of servers must be >= 1" }
        require(isPositiveFinite(load)) { "The offered load must be finite and > 0.0" }
        var b = 1.0
        for (i in 1..numServers) {
            val t = load * b
            b = t / (i + t)
        }
        return b
    }

    /** True when the Erlang C formula is defined: at least one server and 0 < [load] < [numServers]. */
    @JvmStatic
    fun isErlangCDefined(numServers: Int, load: Double): Boolean =
        numServers >= 1 && isPositiveFinite(load) && load < numServers

    /**
     *  The Erlang C formula: the steady-state probability that an arrival waits in an M/M/c
     *  station with [numServers] servers and [load] offered. Defined only for a load below the
     *  number of servers (check with [isErlangCDefined]); at or above it the queue has no steady
     *  state.
     */
    @JvmStatic
    fun erlangC(numServers: Int, load: Double): Double {
        require(isErlangCDefined(numServers, load)) {
            "Erlang C needs 0 < load < servers: load $load on $numServers servers has no steady state. " +
                "Check with ErlangFunctions.isErlangCDefined."
        }
        val b = erlangB(numServers, load)
        return numServers * b / (numServers - load * (1.0 - b))
    }

    /**
     *  The fewest servers for which the probability of waiting in an M/M/c station with [load]
     *  offered is at most [maxProbWait], found by searching upward from the smallest number of
     *  servers above the load with the Erlang C formula (exact).
     */
    @JvmStatic
    fun minServers(load: Double, maxProbWait: Double): Int {
        require(isPositiveFinite(load)) { "The offered load must be finite and > 0.0" }
        require(maxProbWait > 0.0 && maxProbWait < 1.0) { "The probability of waiting must be in (0,1)" }
        var c = floor(load).toInt() + 1
        while (erlangC(c, load) > maxProbWait) {
            c++
        }
        return c
    }

    /**
     *  The square-root staffing approximation of [minServers]: the smallest integer at least
     *  load + gamma times the square root of the load, where gamma solves the Halfin-Whitt
     *  relation 1/(1 + gamma Phi(gamma)/phi(gamma)) = [maxProbWait]. It is given beside the exact
     *  search for comparison with what textbooks teach.
     */
    @JvmStatic
    fun squareRootStaffing(load: Double, maxProbWait: Double): Int {
        require(isPositiveFinite(load)) { "The offered load must be finite and > 0.0" }
        require(maxProbWait > 0.0 && maxProbWait < 1.0) { "The probability of waiting must be in (0,1)" }
        val gamma = halfinWhittGamma(maxProbWait)
        return maxOf(floor(load).toInt() + 1, ceil(load + gamma * sqrt(load)).toInt())
    }

    /** The gamma of the Halfin-Whitt relation for a probability of waiting [p], by bisection. */
    internal fun halfinWhittGamma(p: Double): Double {
        // the probability of waiting decreases in gamma: 1 at gamma = 0, toward 0 as gamma grows
        fun probWait(g: Double): Double = 1.0 / (1.0 + g * Normal.stdNormalCDF(g) / Normal.stdNormalPDF(g))
        var lo = 0.0
        var hi = 1.0
        while (probWait(hi) > p) hi *= 2.0
        repeat(200) {
            val mid = (lo + hi) / 2.0
            if (probWait(mid) > p) lo = mid else hi = mid
        }
        return (lo + hi) / 2.0
    }
}

/**
 *  The stable steady-state probabilities of a finite birth-death chain on states 0 to
 *  [maxState], with birth rate [birth] in state n (for n below the maximum) and death rate
 *  [death] in state n (for n of at least 1). The terms are accumulated as logarithms, so a chain
 *  of many states or extreme rates neither overflows nor underflows before it is normalized.
 */
internal class BirthDeathChain(
    val maxState: Int,
    birth: (Int) -> Double,
    death: (Int) -> Double
) {
    /** The probability of each state, 0 to [maxState]. */
    val probabilities: DoubleArray

    init {
        require(maxState >= 0) { "The largest state must be >= 0" }
        val logTerms = DoubleArray(maxState + 1)
        for (n in 1..maxState) {
            val b = birth(n - 1)
            val d = death(n)
            require(d > 0.0) { "The death rate in state $n must be > 0" }
            logTerms[n] = if (b <= 0.0) Double.NEGATIVE_INFINITY else logTerms[n - 1] + kotlin.math.ln(b) - kotlin.math.ln(d)
        }
        val top = logTerms.max()
        val terms = DoubleArray(maxState + 1) { kotlin.math.exp(logTerms[it] - top) }
        val total = terms.sum()
        probabilities = DoubleArray(maxState + 1) { terms[it] / total }
    }

    /** The probability of state [n]; 0 outside 0 to [maxState]. */
    fun probability(n: Int): Double = if (n < 0 || n > maxState) 0.0 else probabilities[n]

    /** The expected value of f(n) over the chain. */
    fun expectation(f: (Int) -> Double): Double {
        var s = 0.0
        for (n in 0..maxState) s += f(n) * probabilities[n]
        return s
    }
}

/** "one server" or "c identical servers", for the assumptions lists. */
internal fun serversPhrase(numServers: Int): String = if (numServers == 1) "one server" else "$numServers identical servers"

/** True when [x] is finite and above 0. */
internal fun isPositiveFinite(x: Double): Boolean = x > 0.0 && x.isFinite()
