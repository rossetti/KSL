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

import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 *  The shared part of the G/G approximations: renewal arrivals at rate [arrivalRate] with
 *  squared coefficient of variation [arrivalSCV], [numServers] servers with mean service time
 *  [meanServiceTime] and squared coefficient of variation [serviceSCV], unlimited capacity, and
 *  an approximate expected wait in queue. The loads and the number busy are exact; the waits
 *  and numbers waiting are approximations.
 */
sealed class GGApproximation(
    final override val arrivalRate: Double,
    final override val meanServiceTime: Double,
    numServers: Int,
    val arrivalSCV: Double,
    val serviceSCV: Double
) : QueueingStationIfc {

    init {
        require(isPositiveFinite(arrivalRate)) { "The arrival rate must be finite and > 0.0" }
        require(isPositiveFinite(meanServiceTime)) { "The mean service time must be finite and > 0.0" }
        require(numServers >= 1) { "The number of servers must be >= 1" }
        require(arrivalSCV >= 0.0 && arrivalSCV.isFinite()) {
            "The squared coefficient of variation of the arrivals must be finite and >= 0.0"
        }
        require(serviceSCV >= 0.0 && serviceSCV.isFinite()) {
            "The squared coefficient of variation of service must be finite and >= 0.0"
        }
        require(arrivalRate * meanServiceTime / numServers < 1.0) {
            "G/G/$numServers has no steady state: utilization ${arrivalRate * meanServiceTime / numServers} >= 1. " +
                "Check with isStable on the approximation's class."
        }
    }

    final override val numServers: Int = numServers
    final override val kind: ValueKind = ValueKind.APPROXIMATION
    final override val conditions: List<String> = listOf(
        "arrival rate > 0", "mean service time > 0", "servers >= 1", "arrival and service SCVs >= 0", "utilization < 1"
    )
    final override val offeredLoad: Double = arrivalRate * meanServiceTime
    final override val utilization: Double = offeredLoad / numServers
    final override val effectiveArrivalRate: Double = arrivalRate
    final override val expectedNumberBusy: Double = offeredLoad
    final override val probabilityOfLoss: Double = 0.0

    /** The approximations do not give the probability of waiting. */
    final override val probabilityOfWaiting: Double? = null

    /** The M/M/c heavy-traffic relaxation time scaled by (ca^2 + cs^2)/2; 0 when both times are constant. */
    final override val relaxationTime: Double =
        meanServiceTime / (numServers * (1.0 - sqrt(utilization)).pow(2)) * (arrivalSCV + serviceSCV) / 2.0

    /** The approximate expected wait in queue, which each approximation defines. */
    protected abstract fun approximateWaitInQueue(): Double

    final override val expectedWaitInQueue: Double by lazy { approximateWaitInQueue() }
    final override val expectedNumberInQueue: Double by lazy { arrivalRate * expectedWaitInQueue }
    final override val expectedTimeInSystem: Double by lazy { expectedWaitInQueue + meanServiceTime }
    final override val expectedNumberInSystem: Double by lazy { expectedNumberInQueue + expectedNumberBusy }

    /** The loads, the number busy and the arrival rates are exact; the waits and numbers are approximate. */
    final override fun kindOf(measure: QueueingMeasure): ValueKind = when (measure) {
        QueueingMeasure.NUMBER_BUSY, QueueingMeasure.UTILIZATION, QueueingMeasure.EFFECTIVE_ARRIVAL_RATE,
        QueueingMeasure.OFFERED_LOAD, QueueingMeasure.PROBABILITY_OF_LOSS -> ValueKind.EXACT_STEADY_STATE
        else -> ValueKind.APPROXIMATION
    }

    /** The M/M/c expected wait in queue at these rates, which the G/G/c approximations scale. */
    protected fun mmcWaitInQueue(): Double =
        ErlangFunctions.erlangC(numServers, offeredLoad) * meanServiceTime / (numServers * (1.0 - utilization))

    override fun toString(): String =
        "${this::class.simpleName}(lambda=${"%.4g".format(arrivalRate)}, E(S)=${"%.4g".format(meanServiceTime)}, " +
            "c=$numServers, ca2=${"%.4g".format(arrivalSCV)}, cs2=${"%.4g".format(serviceSCV)}, " +
            "rho=${"%.4g".format(utilization)})"

    companion object {
        /** True when the inputs are valid for a G/G approximation and the utilization is below 1. */
        @JvmStatic
        fun isStable(
            arrivalRate: Double, meanServiceTime: Double, numServers: Int, arrivalSCV: Double, serviceSCV: Double
        ): Boolean = isPositiveFinite(arrivalRate) && isPositiveFinite(meanServiceTime) && numServers >= 1 &&
            arrivalSCV >= 0.0 && arrivalSCV.isFinite() && serviceSCV >= 0.0 && serviceSCV.isFinite() &&
            arrivalRate * meanServiceTime / numServers < 1.0
    }
}

/**
 *  Kingman's approximation for the G/G/1 queue: Wq is about ((ca^2 + cs^2)/2)(rho/(1 - rho))E(S).
 *  Best in heavy traffic; exact for M/M/1. Needs a utilization below 1 (check with
 *  `GGApproximation.isStable`).
 */
class KingmanGG1Queue @JvmOverloads constructor(
    arrivalRate: Double,
    meanServiceTime: Double,
    arrivalSCV: Double = 1.0,
    serviceSCV: Double = 1.0
) : GGApproximation(arrivalRate, meanServiceTime, 1, arrivalSCV, serviceSCV) {
    override val notation: String = "G/G/1"
    override val assumptions: List<String> = listOf(
        "renewal arrivals with this SCV", "service times with this mean and SCV", "one server", FCFS_TEXT,
        "unlimited capacity", "steady state", "Kingman's approximation, best in heavy traffic"
    )

    override fun approximateWaitInQueue(): Double =
        (arrivalSCV + serviceSCV) / 2.0 * utilization / (1.0 - utilization) * meanServiceTime
}

/**
 *  The Allen-Cunneen approximation for the G/G/c queue: Wq is about ((ca^2 + cs^2)/2) times the
 *  M/M/c Wq, the form the KSL book uses. Exact for M/M/c. Needs a utilization below 1 (check with
 *  `GGApproximation.isStable`).
 */
class AllenCunneenGGcQueue @JvmOverloads constructor(
    arrivalRate: Double,
    meanServiceTime: Double,
    numServers: Int = 1,
    arrivalSCV: Double = 1.0,
    serviceSCV: Double = 1.0
) : GGApproximation(arrivalRate, meanServiceTime, numServers, arrivalSCV, serviceSCV) {
    override val notation: String = "G/G/c"
    override val assumptions: List<String> = listOf(
        "renewal arrivals with this SCV", "service times with this mean and SCV", serversPhrase(numServers),
        FCFS_TEXT, "unlimited capacity", "steady state", "the Allen-Cunneen approximation"
    )

    override fun approximateWaitInQueue(): Double = (arrivalSCV + serviceSCV) / 2.0 * mmcWaitInQueue()
}

/**
 *  Whitt's refined approximation for the G/G/c queue: the M/M/c Wq scaled by (ca^2 + cs^2)/2 and
 *  by Whitt's correction phi, which depends on the SCVs, the number of servers and the
 *  utilization. Exact for M/M/c. Needs a utilization below 1 (check with
 *  `GGApproximation.isStable`).
 */
class WhittGGcQueue @JvmOverloads constructor(
    arrivalRate: Double,
    meanServiceTime: Double,
    numServers: Int = 1,
    arrivalSCV: Double = 1.0,
    serviceSCV: Double = 1.0
) : GGApproximation(arrivalRate, meanServiceTime, numServers, arrivalSCV, serviceSCV) {
    override val notation: String = "G/G/c"
    override val assumptions: List<String> = listOf(
        "renewal arrivals with this SCV", "service times with this mean and SCV", serversPhrase(numServers),
        FCFS_TEXT, "unlimited capacity", "steady state", "Whitt's refined approximation"
    )

    override fun approximateWaitInQueue(): Double =
        phi(utilization, arrivalSCV, serviceSCV, numServers) * (arrivalSCV + serviceSCV) / 2.0 * mmcWaitInQueue()

    private fun phi(rho: Double, scva: Double, scvs: Double, m: Int): Double {
        val scv = (scva + scvs) / 2.0
        return if (scva == scvs) { // this case reduces directly to psi
            psi(scva, m, rho)
        } else if (scva > scvs) {
            val d = 4.0 * scva - 3.0 * scvs
            val a = (4.0 * (scva - scvs)) / d
            val b = scvs / d
            a * phiOne(m, rho) + b * psi(scv, m, rho)
        } else { // scva < scvs
            if (scva == 0.0) { // the special case where the general form does not reduce
                phiThree(m, rho)
            } else {
                val d = 2.0 * (scva + scvs)
                val a = (scvs - scva) / d
                val b = (scvs + 3.0 * scva) / d
                a * phiThree(m, rho) + b * psi(scv, m, rho)
            }
        }
    }

    private fun phiOne(m: Int, rho: Double): Double = 1.0 + gamma(m, rho)

    private fun phiTwo(m: Int, rho: Double): Double = 1.0 - 4.0 * gamma(m, rho)

    private fun phiThree(m: Int, rho: Double): Double = phiTwo(m, rho) * exp(-2.0 * (1.0 - rho) / (3.0 * rho))

    private fun phiFour(m: Int, rho: Double): Double = min(1.0, (phiOne(m, rho) + phiThree(m, rho)) / 2.0)

    private fun psi(scv: Double, m: Int, rho: Double): Double =
        if (scv >= 1.0) 1.0 else phiFour(m, rho).pow(2.0 * (1.0 - scv))

    private fun gamma(m: Int, rho: Double): Double =
        min(0.24, (1.0 - rho) * (m - 1.0) * (sqrt((4.0 + 5.0 * m)) - 2.0) / (16.0 * m * rho))
}

private const val FCFS_TEXT = "first-come, first-served"
