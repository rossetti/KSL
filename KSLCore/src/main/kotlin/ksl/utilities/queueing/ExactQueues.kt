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

import ksl.utilities.distributions.Gamma
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** Formats a number for a one-line description. */
private fun fmt(x: Double): String = "%.4g".format(x)

private const val POISSON = "Poisson arrivals"
private const val EXPONENTIAL = "exponential service times"
private const val FCFS = "first-come, first-served"
private const val STEADY = "steady state"

private fun requirePositive(arrivalRate: Double, meanServiceTime: Double) {
    require(isPositiveFinite(arrivalRate)) { "The arrival rate must be finite and > 0.0" }
    require(isPositiveFinite(meanServiceTime)) { "The mean service time must be finite and > 0.0" }
}

/**
 *  The M/M/1 queue: Poisson arrivals at rate [arrivalRate], exponential service with mean
 *  [meanServiceTime], one server, unlimited capacity. Needs a utilization below 1 (check with
 *  `isStable` on the companion).
 */
class MM1Queue(
    override val arrivalRate: Double,
    override val meanServiceTime: Double
) : QueueingStationIfc, StateProbabilitiesIfc {

    init {
        requirePositive(arrivalRate, meanServiceTime)
        require(isStable(arrivalRate, meanServiceTime)) {
            "M/M/1 has no steady state: utilization ${arrivalRate * meanServiceTime} >= 1. " +
                "Check with MM1Queue.isStable, or use MMcKQueue for a finite capacity."
        }
    }

    override val notation: String = "M/M/1"
    override val kind: ValueKind = ValueKind.EXACT_STEADY_STATE
    override val conditions: List<String> = listOf("arrival rate > 0", "mean service time > 0", "utilization < 1")
    override val assumptions: List<String> = listOf(POISSON, EXPONENTIAL, "one server", FCFS, "unlimited capacity", STEADY)
    override val numServers: Int = 1
    override val utilization: Double = arrivalRate * meanServiceTime
    override val offeredLoad: Double = utilization
    override val effectiveArrivalRate: Double = arrivalRate
    override val expectedNumberBusy: Double = utilization
    override val expectedNumberInQueue: Double = utilization * utilization / (1.0 - utilization)
    override val expectedNumberInSystem: Double = expectedNumberInQueue + expectedNumberBusy
    override val expectedWaitInQueue: Double = expectedNumberInQueue / arrivalRate
    override val expectedTimeInSystem: Double = expectedWaitInQueue + meanServiceTime
    override val probabilityOfWaiting: Double = utilization
    override val probabilityOfLoss: Double = 0.0

    /** Exact for the M/M/1 queue: E(S)/(1 - sqrt(rho)) squared. */
    override val relaxationTime: Double = meanServiceTime / (1.0 - sqrt(utilization)).pow(2)

    override fun probabilityOfN(n: Int): Double = if (n < 0) 0.0 else (1.0 - utilization) * utilization.pow(n)

    override fun toString(): String =
        "MM1Queue(lambda=${fmt(arrivalRate)}, E(S)=${fmt(meanServiceTime)}, rho=${fmt(utilization)})"

    companion object {
        /** True when the inputs are positive and the utilization is below 1. */
        @JvmStatic
        fun isStable(arrivalRate: Double, meanServiceTime: Double): Boolean =
            isPositiveFinite(arrivalRate) && isPositiveFinite(meanServiceTime) && arrivalRate * meanServiceTime < 1.0
    }
}

/**
 *  The M/M/c queue: Poisson arrivals at rate [arrivalRate], exponential service with mean
 *  [meanServiceTime], [numServers] servers, unlimited capacity. Needs a utilization below 1
 *  (check with `isStable` on the companion). Computed from the Erlang C formula, without factorials.
 */
class MMcQueue @JvmOverloads constructor(
    override val arrivalRate: Double,
    override val meanServiceTime: Double,
    numServers: Int = 1
) : QueueingStationIfc, StateProbabilitiesIfc {

    init {
        requirePositive(arrivalRate, meanServiceTime)
        require(numServers >= 1) { "The number of servers must be >= 1" }
        require(isStable(arrivalRate, meanServiceTime, numServers)) {
            "M/M/$numServers has no steady state: utilization ${arrivalRate * meanServiceTime / numServers} >= 1. " +
                "Check with MMcQueue.isStable, or use MMcKQueue for a finite capacity."
        }
    }

    override val numServers: Int = numServers
    override val notation: String = "M/M/c"
    override val kind: ValueKind = ValueKind.EXACT_STEADY_STATE
    override val conditions: List<String> =
        listOf("arrival rate > 0", "mean service time > 0", "servers >= 1", "utilization < 1")
    override val assumptions: List<String> =
        listOf(POISSON, EXPONENTIAL, serversPhrase(numServers), FCFS, "unlimited capacity", STEADY)
    override val offeredLoad: Double = arrivalRate * meanServiceTime
    override val utilization: Double = offeredLoad / numServers
    override val effectiveArrivalRate: Double = arrivalRate
    override val expectedNumberBusy: Double = offeredLoad
    override val probabilityOfWaiting: Double = ErlangFunctions.erlangC(numServers, offeredLoad)
    override val expectedWaitInQueue: Double = probabilityOfWaiting * meanServiceTime / (numServers * (1.0 - utilization))
    override val expectedNumberInQueue: Double = arrivalRate * expectedWaitInQueue
    override val expectedNumberInSystem: Double = expectedNumberInQueue + expectedNumberBusy
    override val expectedTimeInSystem: Double = expectedWaitInQueue + meanServiceTime
    override val probabilityOfLoss: Double = 0.0

    /** The heavy-traffic guide E(S)/(c (1 - sqrt(rho)) squared); exact at one server. */
    override val relaxationTime: Double = meanServiceTime / (numServers * (1.0 - sqrt(utilization)).pow(2))

    // ln(r^n/n!) for n up to c, built by the recursion term(n) = term(n - 1) r/n so that no
    // factorial or power overflows and no probability underflows before it is normalized
    private val logTerms: DoubleArray = DoubleArray(numServers + 1).also { t ->
        for (n in 1..numServers) t[n] = t[n - 1] + ln(offeredLoad) - ln(n.toDouble())
    }

    // the terms below c, and the geometric tail from c: r^c/c! summed with ratio rho
    private val logNormalizer: Double = run {
        val logs = DoubleArray(numServers + 1) { n ->
            if (n < numServers) logTerms[n] else logTerms[numServers] - ln(1.0 - utilization)
        }
        val m = logs.max()
        m + ln(logs.sumOf { exp(it - m) })
    }

    override fun probabilityOfN(n: Int): Double = when {
        n < 0 -> 0.0
        n <= numServers -> exp(logTerms[n] - logNormalizer)
        else -> exp(logTerms[numServers] + (n - numServers) * ln(utilization) - logNormalizer)
    }

    override fun toString(): String =
        "MMcQueue(lambda=${fmt(arrivalRate)}, E(S)=${fmt(meanServiceTime)}, c=$numServers, rho=${fmt(utilization)})"

    companion object {
        /** True when the inputs are positive and lambda E(S)/c < 1, so an infinite queue has a steady state. */
        @JvmStatic
        fun isStable(arrivalRate: Double, meanServiceTime: Double, numServers: Int): Boolean =
            isPositiveFinite(arrivalRate) && isPositiveFinite(meanServiceTime) && numServers >= 1 &&
                arrivalRate * meanServiceTime / numServers < 1.0
    }
}

/**
 *  The M/M/c/K queue: Poisson arrivals at rate [arrivalRate], exponential service with mean
 *  [meanServiceTime], [numServers] servers and room for [capacity] in the system, counting those
 *  in service. An arrival finding [capacity] present is lost. Any utilization has a steady state.
 *  Needs a capacity of at least the number of servers (check with `isValid` on the companion). Solved as a
 *  birth-death chain, so a utilization of exactly 1 needs no special case.
 */
class MMcKQueue(
    override val arrivalRate: Double,
    override val meanServiceTime: Double,
    numServers: Int,
    val capacity: Int
) : QueueingStationIfc, StateProbabilitiesIfc {

    init {
        requirePositive(arrivalRate, meanServiceTime)
        require(isValid(arrivalRate, meanServiceTime, numServers, capacity)) {
            "M/M/$numServers/$capacity needs at least one server and a capacity of at least the number of " +
                "servers. Check with MMcKQueue.isValid."
        }
    }

    override val numServers: Int = numServers
    override val notation: String = "M/M/c/K"
    override val kind: ValueKind = ValueKind.EXACT_STEADY_STATE
    override val conditions: List<String> =
        listOf("arrival rate > 0", "mean service time > 0", "servers >= 1", "capacity >= servers")
    override val assumptions: List<String> = listOf(
        POISSON, EXPONENTIAL, serversPhrase(numServers), FCFS,
        "an arrival finding $capacity present is lost", STEADY
    )
    private val chain = BirthDeathChain(capacity, { arrivalRate }, { n -> min(n, numServers) / meanServiceTime })
    override val offeredLoad: Double = arrivalRate * meanServiceTime
    override val probabilityOfLoss: Double = chain.probability(capacity)

    // the probability of finding room, summed rather than taken as 1 - P(loss), which cancels
    // to 0 when P(loss) rounds to 1
    private val probabilityOfRoom: Double = (0 until capacity).sumOf { chain.probability(it) }
    override val effectiveArrivalRate: Double = arrivalRate * probabilityOfRoom
    override val expectedNumberInSystem: Double = chain.expectation { it.toDouble() }
    override val expectedNumberInQueue: Double = chain.expectation { maxOf(it - numServers, 0).toDouble() }
    override val expectedNumberBusy: Double = effectiveArrivalRate * meanServiceTime
    override val utilization: Double = expectedNumberBusy / numServers
    override val expectedTimeInSystem: Double = expectedNumberInSystem / effectiveArrivalRate
    override val expectedWaitInQueue: Double = expectedNumberInQueue / effectiveArrivalRate

    /** Of the arrivals that enter, the fraction that find every server busy. */
    override val probabilityOfWaiting: Double =
        (numServers until capacity).sumOf { chain.probability(it) } / probabilityOfRoom
    override val relaxationTime: Double? = null

    override fun probabilityOfN(n: Int): Double = chain.probability(n)

    override fun toString(): String =
        "MMcKQueue(lambda=${fmt(arrivalRate)}, E(S)=${fmt(meanServiceTime)}, c=$numServers, K=$capacity, " +
            "rho=${fmt(utilization)})"

    companion object {
        /** True when the inputs are positive, there is at least one server and capacity >= servers. */
        @JvmStatic
        fun isValid(arrivalRate: Double, meanServiceTime: Double, numServers: Int, capacity: Int): Boolean =
            isPositiveFinite(arrivalRate) && isPositiveFinite(meanServiceTime) && numServers >= 1 && capacity >= numServers
    }
}

/**
 *  The Erlang loss station M/G/c/c: Poisson arrivals at rate [arrivalRate], [numServers] servers
 *  with mean service time [meanServiceTime] and no queue, so an arrival finding every server
 *  busy is lost. Its results hold for any service distribution with this mean (insensitivity).
 */
class ErlangLossQueue(
    override val arrivalRate: Double,
    override val meanServiceTime: Double,
    numServers: Int
) : QueueingStationIfc, StateProbabilitiesIfc {

    init {
        requirePositive(arrivalRate, meanServiceTime)
        require(numServers >= 1) { "The number of servers must be >= 1" }
    }

    override val numServers: Int = numServers
    override val notation: String = "M/G/c/c"
    override val kind: ValueKind = ValueKind.EXACT_STEADY_STATE
    override val conditions: List<String> = listOf("arrival rate > 0", "mean service time > 0", "servers >= 1")
    override val assumptions: List<String> = listOf(
        POISSON, "any service distribution with this mean", serversPhrase(numServers),
        "no queue: an arrival finding every server busy is lost", STEADY
    )
    private val chain = BirthDeathChain(numServers, { arrivalRate }, { n -> n / meanServiceTime })
    override val offeredLoad: Double = arrivalRate * meanServiceTime
    override val probabilityOfLoss: Double = ErlangFunctions.erlangB(numServers, offeredLoad)
    override val effectiveArrivalRate: Double = arrivalRate * (1.0 - probabilityOfLoss)
    override val expectedNumberBusy: Double = effectiveArrivalRate * meanServiceTime
    override val utilization: Double = expectedNumberBusy / numServers
    override val expectedNumberInQueue: Double = 0.0
    override val expectedNumberInSystem: Double = expectedNumberBusy
    override val expectedWaitInQueue: Double = 0.0
    override val expectedTimeInSystem: Double = meanServiceTime
    override val probabilityOfWaiting: Double = 0.0
    override val relaxationTime: Double? = null

    override fun probabilityOfN(n: Int): Double = chain.probability(n)

    override fun toString(): String =
        "ErlangLossQueue(lambda=${fmt(arrivalRate)}, E(S)=${fmt(meanServiceTime)}, c=$numServers, " +
            "P(loss)=${fmt(probabilityOfLoss)})"
}

/**
 *  The M/G/infinity station: Poisson arrivals at rate [arrivalRate] and a server for every
 *  arrival, with mean service time [meanServiceTime]. The number present is Poisson with mean
 *  lambda E(S), for any service distribution with this mean. It has no number of servers and no
 *  utilization; nothing waits.
 */
class MGInfinityQueue(
    override val arrivalRate: Double,
    override val meanServiceTime: Double
) : QueueingStationIfc, StateProbabilitiesIfc {

    init {
        requirePositive(arrivalRate, meanServiceTime)
    }

    override val notation: String = "M/G/inf"
    override val kind: ValueKind = ValueKind.EXACT_STEADY_STATE
    override val conditions: List<String> = listOf("arrival rate > 0", "mean service time > 0")
    override val assumptions: List<String> =
        listOf(POISSON, "any service distribution with this mean", "a server for every arrival", STEADY)
    override val numServers: Int? = null
    override val utilization: Double? = null
    override val offeredLoad: Double = arrivalRate * meanServiceTime
    override val effectiveArrivalRate: Double = arrivalRate
    override val expectedNumberBusy: Double = offeredLoad
    override val expectedNumberInQueue: Double = 0.0
    override val expectedNumberInSystem: Double = offeredLoad
    override val expectedWaitInQueue: Double = 0.0
    override val expectedTimeInSystem: Double = meanServiceTime
    override val probabilityOfWaiting: Double = 0.0
    override val probabilityOfLoss: Double = 0.0
    override val relaxationTime: Double? = null

    override fun probabilityOfN(n: Int): Double =
        if (n < 0) 0.0 else exp(n * ln(offeredLoad) - offeredLoad - Gamma.logGammaFunction(n + 1.0))

    override fun toString(): String =
        "MGInfinityQueue(lambda=${fmt(arrivalRate)}, E(S)=${fmt(meanServiceTime)}, L=${fmt(offeredLoad)})"
}

/**
 *  The M/G/1 queue: Poisson arrivals at rate [arrivalRate], one server whose service time has
 *  mean [meanServiceTime] and squared coefficient of variation [serviceSCV], first-come
 *  first-served, unlimited capacity (the Pollaczek-Khinchine formula). Needs a utilization below
 *  1 (check with `isStable` on the companion).
 */
class MG1Queue(
    override val arrivalRate: Double,
    override val meanServiceTime: Double,
    val serviceSCV: Double
) : QueueingStationIfc {

    init {
        requirePositive(arrivalRate, meanServiceTime)
        require(serviceSCV >= 0.0 && serviceSCV.isFinite()) {
            "The squared coefficient of variation of service must be finite and >= 0.0"
        }
        require(isStable(arrivalRate, meanServiceTime, serviceSCV)) {
            "M/G/1 has no steady state: utilization ${arrivalRate * meanServiceTime} >= 1. Check with MG1Queue.isStable."
        }
    }

    override val notation: String = "M/G/1"
    override val kind: ValueKind = ValueKind.EXACT_STEADY_STATE
    override val conditions: List<String> =
        listOf("arrival rate > 0", "mean service time > 0", "service SCV >= 0", "utilization < 1")
    override val assumptions: List<String> = listOf(
        POISSON, "service times with this mean and SCV", "one server", FCFS, "unlimited capacity", STEADY
    )
    override val numServers: Int = 1
    override val utilization: Double = arrivalRate * meanServiceTime
    override val offeredLoad: Double = utilization
    override val effectiveArrivalRate: Double = arrivalRate
    override val expectedNumberBusy: Double = utilization
    override val expectedNumberInQueue: Double =
        utilization * utilization * (1.0 + serviceSCV) / (2.0 * (1.0 - utilization))
    override val expectedNumberInSystem: Double = expectedNumberInQueue + expectedNumberBusy
    override val expectedWaitInQueue: Double = expectedNumberInQueue / arrivalRate
    override val expectedTimeInSystem: Double = expectedWaitInQueue + meanServiceTime
    override val probabilityOfWaiting: Double = utilization
    override val probabilityOfLoss: Double = 0.0

    /** The M/M/1 relaxation time scaled by (1 + cs^2)/2, a heavy-traffic guide. */
    override val relaxationTime: Double =
        meanServiceTime / (1.0 - sqrt(utilization)).pow(2) * (1.0 + serviceSCV) / 2.0

    override fun toString(): String =
        "MG1Queue(lambda=${fmt(arrivalRate)}, E(S)=${fmt(meanServiceTime)}, cs2=${fmt(serviceSCV)}, " +
            "rho=${fmt(utilization)})"

    companion object {
        /** True when the inputs are positive, the SCV is not negative and the utilization is below 1. */
        @JvmStatic
        fun isStable(arrivalRate: Double, meanServiceTime: Double, serviceSCV: Double): Boolean =
            isPositiveFinite(arrivalRate) && isPositiveFinite(meanServiceTime) && serviceSCV >= 0.0 && serviceSCV.isFinite() &&
                arrivalRate * meanServiceTime < 1.0
    }
}

/**
 *  The finite-source queue M/M/c/K/K: [population] sources, each idle for an exponential time
 *  with rate [arrivalRate] before it asks for service, [numServers] servers with exponential
 *  service of mean [meanServiceTime]. A source waits, and makes no request, while it is in the
 *  system. Any load has a steady state; more servers than sources behave as one per source.
 *  The offered load is the Engset offered traffic, N lambda E(S)/(1 + lambda E(S)).
 */
class FiniteSourceQueue(
    override val arrivalRate: Double,
    override val meanServiceTime: Double,
    numServers: Int,
    val population: Int
) : QueueingStationIfc, StateProbabilitiesIfc {

    init {
        requirePositive(arrivalRate, meanServiceTime)
        require(numServers >= 1) { "The number of servers must be >= 1" }
        require(population >= 1) { "The population must be >= 1" }
    }

    override val numServers: Int = numServers
    override val notation: String = "M/M/c/K/K"
    override val kind: ValueKind = ValueKind.EXACT_STEADY_STATE
    override val conditions: List<String> =
        listOf("arrival rate > 0", "mean service time > 0", "servers >= 1", "population >= 1")
    override val assumptions: List<String> = listOf(
        "$population sources, each idle for an exponential time", EXPONENTIAL,
        serversPhrase(numServers), FCFS, STEADY
    )
    private val chain = BirthDeathChain(
        population,
        { n -> (population - n) * arrivalRate },
        { n -> min(n, numServers) / meanServiceTime }
    )
    override val offeredLoad: Double =
        population * arrivalRate * meanServiceTime / (1.0 + arrivalRate * meanServiceTime)
    override val expectedNumberInSystem: Double = chain.expectation { it.toDouble() }
    override val expectedNumberInQueue: Double = chain.expectation { maxOf(it - numServers, 0).toDouble() }
    override val effectiveArrivalRate: Double = arrivalRate * (population - expectedNumberInSystem)
    override val expectedNumberBusy: Double = effectiveArrivalRate * meanServiceTime
    override val utilization: Double = expectedNumberBusy / numServers
    override val expectedTimeInSystem: Double = expectedNumberInSystem / effectiveArrivalRate
    override val expectedWaitInQueue: Double = expectedNumberInQueue / effectiveArrivalRate

    /** The fraction of requests that find every server busy, from the distribution arrivals see. */
    override val probabilityOfWaiting: Double =
        (numServers..population).sumOf { (population - it) * chain.probability(it) } /
            (population - expectedNumberInSystem)
    override val probabilityOfLoss: Double = 0.0
    override val relaxationTime: Double? = null

    override fun probabilityOfN(n: Int): Double = chain.probability(n)

    override fun toString(): String =
        "FiniteSourceQueue(lambda=${fmt(arrivalRate)}, E(S)=${fmt(meanServiceTime)}, c=$numServers, " +
            "N=$population, rho=${fmt(utilization)})"
}
