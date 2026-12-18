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
 *  One station to screen: its [arrivalRate], [meanServiceTime] and [capacity] in servers. When
 *  the number of servers follows a schedule, give its time average.
 */
data class StationLoad(
    val name: String,
    val arrivalRate: Double,
    val meanServiceTime: Double,
    val capacity: Double
) {
    init {
        require(isPositiveFinite(arrivalRate)) { "Station $name: the arrival rate must be finite and > 0.0" }
        require(isPositiveFinite(meanServiceTime)) { "Station $name: the mean service time must be finite and > 0.0" }
        require(isPositiveFinite(capacity)) { "Station $name: the capacity must be finite and > 0.0" }
    }
}

/** How heavily a station is loaded. */
enum class StationLoadLevel {
    /** Utilization below the screen's heavy threshold. */
    LIGHT,

    /** Utilization at or above the heavy threshold and below 1: a long transient, needing a long warm-up. */
    HEAVY,

    /**
     *  Utilization of 1 or more: with an unbounded queue there is no steady state; with a finite
     *  capacity the station turns work away.
     */
    AT_OR_ABOVE_CAPACITY
}

/** The screen's finding for one station. */
data class StationLoadResult(
    val station: StationLoad,
    /** lambda E(S), in servers. */
    val offeredLoad: Double,
    /** The offered load divided by the capacity. */
    val utilization: Double,
    val level: StationLoadLevel
)

/**
 *  The screen's findings: the [stations] in decreasing utilization, the one with the
 *  [highestUtilization], and those [atOrAboveCapacity].
 */
data class LoadScreenResult(
    val stations: List<StationLoadResult>,
    val highestUtilization: StationLoadResult,
    val atOrAboveCapacity: List<StationLoadResult>,
    val heavyThreshold: Double
) {
    /** The stations at or above the heavy threshold and below capacity. */
    val heavy: List<StationLoadResult>
        get() = stations.filter { it.level == StationLoadLevel.HEAVY }

    /** A table of the stations with what each level means. */
    fun summary(): String = buildString {
        appendLine("%-24s %12s %12s  %s".format("station", "offered load", "utilization", "level"))
        for (s in stations) {
            appendLine("%-24s %12.4f %12.4f  %s".format(s.station.name, s.offeredLoad, s.utilization, s.level))
        }
        appendLine("Highest utilization: ${highestUtilization.station.name} (${"%.4f".format(highestUtilization.utilization)}); " +
            "utilization alone does not say where waiting is longest, so compare the stations' waits too.")
        if (heavy.isNotEmpty()) {
            appendLine("Heavy (utilization >= $heavyThreshold): ${heavy.joinToString { it.station.name }}. " +
                "Their transient is long: their steady-state values need a long warm-up and run.")
        }
        if (atOrAboveCapacity.isNotEmpty()) {
            append("At or above capacity: ${atOrAboveCapacity.joinToString { it.station.name }}. " +
                "With an unbounded queue they have no steady state; with a finite capacity they turn work away.")
        } else {
            append("No station is at or above capacity.")
        }
    }
}

/**
 *  Screens a set of stations before simulating: the offered load and utilization of each, which
 *  are [StationLoadLevel.HEAVY] (utilization at or above [heavyThreshold]), and which are at or
 *  above capacity. The rates are taken as given; the screen does not solve for a network's flows.
 */
class LoadScreen @JvmOverloads constructor(val heavyThreshold: Double = 0.9) {

    init {
        require(heavyThreshold > 0.0 && heavyThreshold < 1.0) { "The heavy threshold must be in (0,1)" }
    }

    /** Screens [stations]; requires at least one. */
    fun screen(stations: List<StationLoad>): LoadScreenResult {
        require(stations.isNotEmpty()) { "The load screen needs at least one station" }
        val results = stations.map { s ->
            val load = s.arrivalRate * s.meanServiceTime
            val u = load / s.capacity
            val level = when {
                u >= 1.0 -> StationLoadLevel.AT_OR_ABOVE_CAPACITY
                u >= heavyThreshold -> StationLoadLevel.HEAVY
                else -> StationLoadLevel.LIGHT
            }
            StationLoadResult(s, load, u, level)
        }.sortedByDescending { it.utilization }
        return LoadScreenResult(
            results, results.first(), results.filter { it.level == StationLoadLevel.AT_OR_ABOVE_CAPACITY }, heavyThreshold
        )
    }
}
