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

import ksl.modeling.entity.TaskProcessingSystem
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.statistic.State
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 *  The time in a state runs from when it is entered until it is left, however often it is entered again in between.
 */
class LevelResponseTimeTest {

    /**
     *  A level of 4 on the variable [create] makes, which takes each value of [changes] at its time, in each of 2
     *  replications of 10 after a warm-up of [warmUp].
     */
    private fun level(
        changes: List<Pair<Double, Double>>, stats: Boolean = false, warmUp: Double = 0.0, create: (ModelElement) -> Variable
    ): LevelResponse {
        val m = Model("LevelTime", autoCSVReports = false)
        val watched = create(m)
        val level = LevelResponse(watched, 4.0, stats = stats, theName = "Level")
        object : ModelElement(m, "Changer") {
            override fun initialize() {
                for ((t, v) in changes) schedule({ _: KSLEvent<Nothing> -> watched.value = v }, t)
            }
        }
        m.numberOfReplications = 2
        m.lengthOfReplication = warmUp + 10.0
        m.lengthOfReplicationWarmUp = warmUp
        m.simulate()
        return level
    }

    private val kinds: List<(ModelElement) -> Variable> = listOf(
        { Variable(it, name = "Watched") }, { Response(it, "Watched") }, { TWResponse(it, "Watched") }
    )

    private fun ResponseCIfc.average() = acrossReplicationStatistic.average

    @Test
    fun changesOnOneSideOfTheLevelKeepTheTimeThere() {
        // below over 0 to 3 and 9 to 10, above over 3 to 9
        val changes = listOf(1.0 to 1.0, 2.0 to 2.0, 3.0 to 6.0, 5.0 to 7.0, 6.0 to 8.0, 9.0 to 0.0)
        for (kind in kinds) {
            val l = level(changes, stats = true, create = kind)
            assertEquals(6.0, l.totalTimeAboveLevel.average(), 1e-9)
            assertEquals(4.0, l.totalTimeBelowLevel.average(), 1e-9)
            assertEquals(0.6, l.percentTimeAboveLevel.average(), 1e-9)
            assertEquals(0.4, l.percentTimeBelowLevel.average(), 1e-9)
            assertEquals(2.0, l.averageTimeBelowLevel!!.average(), 1e-9)
            assertEquals(3.0, l.maximumTimeBelowLevel!!.average(), 1e-9)
        }
    }

    @Test
    fun theTimeStartsAgainAtTheWarmUp() {
        // above from 3 on, so for all 10 after the warm-up at 5
        for (kind in kinds) {
            val l = level(listOf(3.0 to 6.0, 4.0 to 7.0, 8.0 to 9.0), warmUp = 5.0, create = kind)
            assertEquals(10.0, l.totalTimeAboveLevel.average(), 1e-9)
            assertEquals(0.0, l.totalTimeBelowLevel.average(), 1e-9)
        }
    }

    @Test
    fun aLevelNeverReachedHasNoTimeAboveToAverage() {
        for (kind in kinds) {
            val l = level(listOf(1.0 to 1.0, 2.0 to 2.0), stats = true, create = kind)
            assertEquals(10.0, l.totalTimeBelowLevel.average(), 1e-9)
            assertEquals(10.0, l.averageTimeBelowLevel!!.average(), 1e-9)
            assertEquals(0.0, l.averageTimeAboveLevel!!.acrossReplicationStatistic.count)
            assertEquals(0.0, l.maximumTimeAboveLevel!!.acrossReplicationStatistic.count)
        }
    }

    @Test
    fun enteringAStateAgainBeforeLeavingItDoesNothing() {
        val s = State(name = "S")
        s.enter(1.0)
        s.enter(4.0)
        assertEquals(1.0, s.timeStateEntered)
        assertEquals(1.0, s.numberOfTimesEntered)
        assertEquals(5.0, s.exit(6.0))
        s.enter(7.0)
        s.enter(8.0)
        assertEquals(2.0, s.exit(9.0))
        assertEquals(7.0, s.totalTimeInState)
        assertEquals(2.0, s.numberOfTimesEntered)
    }

    private class Tasks(parent: ModelElement) : TaskProcessingSystem(parent, "Tasks") {
        val processor = TaskProcessor(this, name = "Processor")
        private val dispatcher = TaskDispatcher(this, name = "Dispatcher").also { it.register(processor) }
        val busy = mutableListOf<List<Double>>()

        override fun initialize() {
            super.initialize()
            schedule({ _: KSLEvent<Nothing> -> dispatcher.receive(WorkTask(5.0)) }, 8.0)
        }

        override fun replicationEnded() {
            super.replicationEnded()
            busy.add(listOf(processor.totalBusyTime, processor.busyState.numberOfTimesEntered))
        }
    }

    @Test
    fun aTaskProcessorThatEndsAReplicationBusyStartsTheNextIdle() {
        val m = Model("TaskTime", autoCSVReports = false)
        val tasks = Tasks(m)
        m.numberOfReplications = 3
        m.lengthOfReplication = 10.0
        m.simulate()
        // busy over 8 to 10, entered once, in every replication
        assertEquals(List(3) { listOf(2.0, 1.0) }, tasks.busy)
    }
}
