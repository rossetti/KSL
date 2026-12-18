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

/**
 *  How an analytic value relates to the true value of the system it models.
 */
enum class ValueKind {
    /** Exact for the model's assumptions, in steady state. */
    EXACT_STEADY_STATE,

    /** Exact for the model's assumptions, at a time or over a window of time from a known start. */
    EXACT_TIME_DEPENDENT,

    /** An approximation, with an error that depends on the inputs. */
    APPROXIMATION,

    /** A bound on the true value, on the side a [BoundSide] gives. */
    BOUND
}

/** The side of the true value a bound lies on. */
enum class BoundSide {
    /** The true value is at most the bound. */
    UPPER,

    /** The true value is at least the bound. */
    LOWER
}

/**
 *  A quantity a queueing station model gives, with the [symbol] it is usually written with.
 */
enum class QueueingMeasure(val symbol: String, val description: String) {
    NUMBER_IN_SYSTEM("L", "expected number in the system"),
    NUMBER_IN_QUEUE("Lq", "expected number waiting in the queue"),
    TIME_IN_SYSTEM("W", "expected time in the system"),
    WAIT_IN_QUEUE("Wq", "expected time waiting in the queue"),
    NUMBER_BUSY("B", "expected number of busy servers"),
    UTILIZATION("rho", "fraction of time a server is busy"),
    EFFECTIVE_ARRIVAL_RATE("lambdaE", "rate of arrivals that enter"),
    OFFERED_LOAD("r", "offered load, in servers"),
    PROBABILITY_OF_WAITING("P(wait)", "probability that an entering arrival waits"),
    PROBABILITY_OF_LOSS("P(loss)", "probability that an arrival is turned away")
}

/**
 *  An analytic queueing model of one station (M/M/c, M/G/1, ...) with its parameters and the
 *  measures it gives. Every model is constructed from an arrival rate and a mean service time
 *  (the service rate is 1/E(S)), checks its conditions when it is constructed, and computes its
 *  measures then. A model carries its [kind] of value, the [conditions] it checked, and the
 *  [assumptions] it makes and cannot check, so a value is never read without them.
 *
 *  Rates and times are in any unit, used consistently: the model does not convert.
 */
interface QueueingStationIfc {

    /** The model's Kendall notation, such as M/M/c. */
    val notation: String

    /** How this model's values relate to the true values (see [kindOf] for one measure). */
    val kind: ValueKind

    /** The conditions the model checked before computing, in words. */
    val conditions: List<String>

    /** The properties of the system the model presumes and cannot check. */
    val assumptions: List<String>

    /** The arrival rate (for a finite source, the rate of one idle source). */
    val arrivalRate: Double

    /** The mean service time E(S). */
    val meanServiceTime: Double

    /** The number of servers, or null for a model with unlimited servers. */
    val numServers: Int?

    /** The rate of arrivals that enter the station. */
    val effectiveArrivalRate: Double

    /** The work offered, in servers, counting work that is turned away. */
    val offeredLoad: Double

    /** The fraction of time a server is busy, or null for a model with unlimited servers. */
    val utilization: Double?

    /** The expected number of busy servers. */
    val expectedNumberBusy: Double

    /** The expected number waiting in the queue. */
    val expectedNumberInQueue: Double

    /** The expected number in the system. */
    val expectedNumberInSystem: Double

    /** The expected time waiting in the queue, for an arrival that enters. */
    val expectedWaitInQueue: Double

    /** The expected time in the system, for an arrival that enters. */
    val expectedTimeInSystem: Double

    /** The probability that an entering arrival waits, or null when the model does not give it. */
    val probabilityOfWaiting: Double?

    /** The probability that an arrival is turned away (0 for a model with unlimited capacity). */
    val probabilityOfLoss: Double

    /**
     *  A time scale of the station's approach to steady state, in the model's time unit, or null
     *  when the model has no simple form for it. A run shorter than a few of these, or without a
     *  warm-up of a few of these, does not represent steady state.
     */
    val relaxationTime: Double?

    /** The kind of value of one [measure]; by default the model's [kind]. */
    fun kindOf(measure: QueueingMeasure): ValueKind = kind

    /** Every measure the model gives, by name. */
    fun measures(): Map<QueueingMeasure, Double> = buildMap {
        put(QueueingMeasure.NUMBER_IN_SYSTEM, expectedNumberInSystem)
        put(QueueingMeasure.NUMBER_IN_QUEUE, expectedNumberInQueue)
        put(QueueingMeasure.TIME_IN_SYSTEM, expectedTimeInSystem)
        put(QueueingMeasure.WAIT_IN_QUEUE, expectedWaitInQueue)
        put(QueueingMeasure.NUMBER_BUSY, expectedNumberBusy)
        utilization?.let { put(QueueingMeasure.UTILIZATION, it) }
        put(QueueingMeasure.EFFECTIVE_ARRIVAL_RATE, effectiveArrivalRate)
        put(QueueingMeasure.OFFERED_LOAD, offeredLoad)
        probabilityOfWaiting?.let { put(QueueingMeasure.PROBABILITY_OF_WAITING, it) }
        put(QueueingMeasure.PROBABILITY_OF_LOSS, probabilityOfLoss)
    }

    /** True when the model gives [measure]. */
    fun hasMeasure(measure: QueueingMeasure): Boolean = measures().containsKey(measure)

    /**
     *  The value of [measure]. Throws when the model does not give it: check with [hasMeasure].
     */
    fun measure(measure: QueueingMeasure): Double {
        val all = measures()
        return requireNotNull(all[measure]) {
            "$notation does not give ${measure.name}; it gives ${all.keys.joinToString { it.name }}"
        }
    }

    /** A multi-line table of every measure with its kind, the conditions and the assumptions. */
    fun summary(): String = buildString {
        appendLine("$notation (${kind.name.lowercase().replace('_', ' ')})")
        appendLine("  arrival rate = $arrivalRate, mean service time = $meanServiceTime" +
            (numServers?.let { ", servers = $it" } ?: ""))
        for ((m, v) in measures()) {
            appendLine("  %-8s %-50s %s".format(m.symbol, m.description, v) +
                if (kindOf(m) != kind) "  (${kindOf(m).name.lowercase().replace('_', ' ')})" else "")
        }
        relaxationTime?.let { appendLine("  relaxation time = $it") }
        appendLine("  conditions checked: ${conditions.joinToString("; ")}")
        append("  assumes: ${assumptions.joinToString("; ")}")
    }
}

/**
 *  The steady-state distribution of the number in the system, for the models that have one in
 *  closed form or by a birth-death chain.
 */
interface StateProbabilitiesIfc {

    /** The steady-state probability that [n] are in the system; 0 for n beyond the capacity. */
    fun probabilityOfN(n: Int): Double
}
