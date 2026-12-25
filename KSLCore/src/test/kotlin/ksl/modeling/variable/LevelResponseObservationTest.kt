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

package ksl.modeling.variable

import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 *  A level response observes its variable from the variable's value at the start of the replication, the warm-up or
 *  the observation interval, until the end of the replication or of the interval.
 */
class LevelResponseObservationTest {

    private val kinds: Map<String, (ModelElement) -> Variable> = mapOf(
        "variable" to { Variable(it, name = "Watched") },
        "response" to { Response(it, "Watched") },
        "time-weighted" to { TWResponse(it, "Watched") }
    )

    /**
     *  A level of 4 on a variable that takes each value of [changes] at its time, in 2 replications of [length], and,
     *  if [early] is given, that value in the `initialize()` of an element created before or after the variable.
     */
    private fun level(
        changes: List<Pair<Double, Double>>, length: Double = 10.0, warmUp: Double = 0.0, interval: Pair<Double, Double>? = null,
        early: Double? = null, earlyFirst: Boolean = false, create: (ModelElement) -> Variable
    ): LevelResponse {
        val m = Model("LevelObservation", autoCSVReports = false)
        var watched: Variable? = null
        fun early() = object : ModelElement(m, "Early") {
            override fun initialize() {
                if (early != null) watched!!.value = early
            }
        }
        if (earlyFirst) early()
        watched = create(m)
        val level = LevelResponse(watched, 4.0, theName = "Level")
        if (interval != null) level.scheduleObservationInterval(interval.first, interval.second)
        if (!earlyFirst) early()
        object : ModelElement(m, "Changer") {
            override fun initialize() {
                for ((t, v) in changes) schedule({ _: KSLEvent<Nothing> -> watched.value = v }, t)
            }
        }
        m.numberOfReplications = 2
        m.lengthOfReplication = length
        m.lengthOfReplicationWarmUp = warmUp
        m.simulate()
        return level
    }

    private fun ResponseCIfc?.average() = this!!.acrossReplicationStatistic.average

    private fun ResponseCIfc?.count() = this!!.acrossReplicationStatistic.count

    @Test
    fun anObservationIntervalEndsWhenItIsOver() {
        // over [2,5] the value is 6; it is 1 before 1 and 9 after 6
        val changes = listOf(0.5 to 1.0, 1.0 to 6.0, 6.0 to 9.0, 7.0 to 0.0)
        for ((kind, create) in kinds) {
            val l = level(changes, interval = 2.0 to 3.0, create = create)
            assertEquals(3.0, l.totalTimeAboveLevel.average(), 1e-9, kind)
            assertEquals(0.0, l.totalTimeBelowLevel.average(), 1e-9, kind)
            assertEquals(1.0, l.percentTimeAboveLevel.average(), 1e-9, kind)
            assertEquals(3.0, l.averageTimeAboveLevel.average(), 1e-9, kind)
            assertEquals(2.0, l.deviationAboveLevel.average(), 1e-9, kind)
            assertEquals(2.0, l.deviationFromLevel.average(), 1e-9, kind)
            assertEquals(0.0, l.numberOfTimesAboveToBelowLevel.average(), 1e-9, kind)
        }
    }

    @Test
    fun anObservationIntervalStartedLaterObservesOnlyWhatFollows() {
        // below until 3, above after, observed from 2 until the replication ends at 10
        for ((kind, create) in kinds) {
            val l = level(listOf(3.0 to 6.0), interval = 2.0 to 20.0, create = create)
            assertEquals(1.0, l.totalTimeBelowLevel.average(), 1e-9, kind)
            assertEquals(7.0, l.totalTimeAboveLevel.average(), 1e-9, kind)
            assertEquals((-4.0 * 1.0 + 2.0 * 7.0) / 8.0, l.deviationFromLevel.average(), 1e-9, kind)
        }
    }

    @Test
    fun anObservationIntervalNotReachedReportsNothing() {
        for ((kind, create) in kinds) {
            val l = level(listOf(3.0 to 6.0), interval = 12.0 to 2.0, create = create)
            assertEquals(0.0, l.totalTimeAboveLevel.count(), kind)
            assertEquals(0.0, l.percentTimeBelowLevel.count(), kind)
        }
    }

    @Test
    fun anObservationThatLastsNoTimeReportsNothing() {
        // the interval starts as the replication ends
        for ((kind, create) in kinds) {
            val l = level(listOf(3.0 to 6.0), interval = 10.0 to 2.0, create = create)
            assertEquals(0.0, l.percentTimeAboveLevel.count(), kind)
        }
    }

    @Test
    fun anIntervalAskedForDuringInitializationIsObservedInEitherOrder() {
        for (first in listOf(false, true)) {
            val m = Model("LevelInterval", autoCSVReports = false)
            var level: LevelResponse? = null
            fun asker() = object : ModelElement(m, "Asker") {
                override fun initialize() = level!!.scheduleObservationInterval(2.0, 3.0)
            }
            if (first) asker()
            level = LevelResponse(Variable(m, 6.0, name = "Watched"), 4.0, theName = "Level")
            if (!first) asker()
            m.numberOfReplications = 2
            m.lengthOfReplication = 10.0
            m.simulate()
            assertEquals(3.0, level.totalTimeAboveLevel.average(), 1e-9, "$first")
            assertEquals(2.0, level.totalTimeAboveLevel.count(), "$first")
        }
    }

    @Test
    fun anIntervalCancelledAfterItStartedLastsUntilTheReplicationEnds() {
        // observed from 2: cancelled at 3 it lasts until 10; cancelled at 1 it never starts; at 6 it is over
        for ((at, expected) in listOf(1.0 to null, 3.0 to 8.0, 6.0 to 3.0)) {
            val m = Model("LevelCancel", autoCSVReports = false)
            val level = LevelResponse(Variable(m, 6.0, name = "Watched"), 4.0, theName = "Level")
            level.scheduleObservationInterval(2.0, 3.0)
            object : ModelElement(m, "Canceller") {
                override fun initialize() {
                    schedule({ _: KSLEvent<Nothing> -> level.cancelObservationInterval() }, at)
                }
            }
            m.numberOfReplications = 2
            m.lengthOfReplication = 10.0
            m.simulate()
            if (expected == null) assertEquals(0.0, level.totalTimeAboveLevel.count())
            else assertEquals(expected, level.totalTimeAboveLevel.average(), 1e-9)
        }
    }

    @Test
    fun anIntervalCancelledDuringInitializationDoesNotStartInEitherOrder() {
        // cancelled in replication 1 only
        for (first in listOf(false, true)) {
            val m = Model("LevelCancelEarly", autoCSVReports = false)
            lateinit var level: LevelResponse
            fun canceller() = object : ModelElement(m, "Canceller") {
                override fun initialize() {
                    if (model.currentReplicationNumber == 1) level.cancelObservationInterval()
                }
            }
            if (first) canceller()
            level = LevelResponse(Variable(m, 6.0, name = "Watched"), 4.0, theName = "Level")
            level.scheduleObservationInterval(2.0, 3.0)
            if (!first) canceller()
            m.numberOfReplications = 2
            m.lengthOfReplication = 10.0
            m.simulate()
            assertEquals(1.0, level.totalTimeAboveLevel.count(), "$first")
            assertEquals(3.0, level.totalTimeAboveLevel.average(), 1e-9, "$first")
        }
    }

    @Test
    fun anObservationMadeAsTheIntervalStartsCounts() {
        // 5 above at the start, 3 below, then 1 above
        for (start in listOf(0.0, 2.0)) {
            val changes = listOf(start to 9.0, start + 1.0 to 1.0, start + 2.0 to 5.0)
            for ((kind, create) in kinds) {
                val l = level(changes, interval = start to 5.0, create = create)
                assertEquals(5.0, l.maxDistanceAboveLevel.average(), 1e-9, "$kind $start")
                assertEquals(1.0, l.totalTimeBelowLevel.average(), 1e-9, "$kind $start")
            }
        }
    }

    @Test
    fun theFirstCrossingIsATransition() {
        for (warmUp in listOf(0.0, 5.0)) {
            val changes = listOf(warmUp + 2.0 to 6.0, warmUp + 4.0 to 1.0)
            for ((kind, create) in kinds - "response") {
                val l = level(changes, length = warmUp + 10.0, warmUp = warmUp, create = create)
                assertEquals(1.0, l.numberOfTimesBelowToAboveevel.average(), 1e-9, kind)
                assertEquals(1.0, l.numberOfTimesAboveToBelowLevel.average(), 1e-9, kind)
                assertEquals(0.0, l.numberOfTimesBelowToBelowLevel.average(), 1e-9, kind)
                assertEquals(1.0, l.probabilityFromBelowToAboveLevel.average(), 1e-9, kind)
            }
        }
    }

    @Test
    fun theDeviationStartsFromTheStartingValue() {
        // 4 below over [0,5], 2 above over [5,10]
        for ((kind, create) in kinds) {
            val l = level(listOf(5.0 to 6.0), create = create)
            assertEquals(-1.0, l.deviationFromLevel.average(), 1e-9, kind)
            assertEquals(2.0, l.deviationBelowLevel.average(), 1e-9, kind)
            assertEquals(1.0, l.deviationAboveLevel.average(), 1e-9, kind)
        }
    }

    @Test
    fun aSideLeftAtTheStartWasNotVisited() {
        // above at 0, below over [4,7] only
        for ((kind, create) in kinds) {
            val l = level(listOf(0.0 to 6.0, 4.0 to 1.0, 7.0 to 6.0), create = create)
            assertEquals(3.0, l.averageTimeBelowLevel.average(), 1e-9, kind)
            assertEquals(3.5, l.averageTimeAboveLevel.average(), 1e-9, kind)
            assertEquals(1.0, l.numberOfTimesBelowToAboveevel.average(), 1e-9, kind)
            assertEquals(3.0, l.maxDistanceBelowLevel.average(), 1e-9, kind)
        }
    }

    @Test
    fun aValueAssignedDuringInitializationIsWhereEveryStatisticStarts() {
        for ((kind, create) in kinds - "response") {
            for (first in listOf(false, true)) {
                val l = level(listOf(5.0 to 6.0), early = 8.0, earlyFirst = first, create = create)
                assertEquals(3.0, l.deviationFromLevel.average(), 1e-9, "$kind $first")
                assertEquals(4.0, l.maxDistanceAboveLevel.average(), 1e-9, "$kind $first")
                assertEquals(3.0, l.distanceAboveLevel.average(), 1e-9, "$kind $first")
                assertEquals(1.0, l.numberOfTimesAboveToAboveLevel.average(), 1e-9, "$kind $first")
                assertEquals(0.0, l.averageTimeBelowLevel.count(), "$kind $first")
            }
        }
    }
}
