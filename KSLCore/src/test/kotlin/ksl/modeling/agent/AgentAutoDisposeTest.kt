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

package ksl.modeling.agent

import ksl.animation.AnimationEvent
import ksl.animation.AnimationSink
import ksl.modeling.entity.KSLProcess
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 *  A transient agent whose statechart is running outlives its process: it is disposed when it calls
 *  `dispose()` or its statechart reaches a final state, not when its last process ends.
 */
class AgentAutoDisposeTest {

    private enum class Ending { SIGNAL, NONE, FINAL }

    /**
     *  One worker agent created at 0. Its process works 1 time unit; with [ending] SIGNAL its last step
     *  fires a signal that moves the chart to Resting, with FINAL to a final state Done. Without a signal,
     *  Working times out to Resting at 5.
     */
    private class Workers(
        parent: ModelElement,
        private val ending: Ending,
        private val withChart: Boolean = true,
        private val disposeAt: Double? = null
    ) : AgentModel(parent, "Workers") {
        val entries = mutableListOf<String>()
        var disposals = 0
        var disposedAt = Double.NaN
        lateinit var worker: Worker

        inner class Worker : Agent("Worker") {
            private val done = AgentSignal("done")
            val work: KSLProcess = process("Work", isDefaultProcess = true) {
                delay(1.0)
                if (ending != Ending.NONE) done.fire()
            }

            init {
                if (withChart) {
                    statechart {
                        initial("Working")
                        state("Working") {
                            onEntry { entries.add("Working@$time") }
                            onSignal(done) { transitionTo(if (ending == Ending.FINAL) "Done" else "Resting") }
                            onTimeout(5.0) { transitionTo("Resting") }
                        }
                        state("Resting") {
                            onEntry { entries.add("Resting@$time") }
                        }
                        final("Done") {
                            onEntry { entries.add("Done@$time") }
                        }
                    }
                }
            }
        }

        override fun dispose(entity: Entity) {
            super.dispose(entity)
            disposals++
            disposedAt = time
        }

        override fun initialize() {
            super.initialize()
            disposals = 0
            disposedAt = Double.NaN
            worker = Worker()
            activate(worker.work)
            disposeAt?.let { t -> schedule({ _: KSLEvent<Nothing> -> worker.dispose() }, t) }
        }
    }

    private class CollectingSink : AnimationSink {
        val events = mutableListOf<AnimationEvent>()
        override val isActive: Boolean = true
        override fun emit(event: AnimationEvent) { events.add(event) }
    }

    private fun run(workers: (Model) -> Workers, sink: AnimationSink? = null): Workers {
        val m = Model("AutoDispose", autoCSVReports = false)
        val w = workers(m)
        if (sink != null) m.animationSink = sink
        m.numberOfReplications = 1
        m.lengthOfReplication = 10.0
        m.simulate()
        return w
    }

    @Test
    fun theSignalFiredAsTheProcessEndsMovesTheChart() {
        val w = run({ Workers(it, Ending.SIGNAL) })
        assertEquals(listOf("Working@0.0", "Resting@1.0"), w.entries)
        assertEquals(0, w.disposals, "a running chart keeps the agent")
    }

    @Test
    fun anAgentWithoutAChartIsDisposedWhenItsProcessEnds() {
        val w = run({ Workers(it, Ending.NONE, withChart = false) })
        assertEquals(1, w.disposals)
        assertEquals(1.0, w.disposedAt)
    }

    @Test
    fun disposeAfterTheProcessEndedStopsTheChartAndCompletesTheDisposalOnce() {
        val w = run({ Workers(it, Ending.NONE, disposeAt = 2.0) })
        assertEquals(listOf("Working@0.0"), w.entries, "the timeout to Resting at 5 is cancelled")
        assertEquals(1, w.disposals)
        assertEquals(2.0, w.disposedAt)
        assertTrue(w.worker.statechart?.isRunning == false)
    }

    @Test
    fun aFinalStateAfterTheProcessEndedCompletesTheDisposalOnce() {
        val w = run({ Workers(it, Ending.FINAL) })
        assertEquals(listOf("Working@0.0", "Done@1.0"), w.entries)
        assertEquals(1, w.disposals)
        assertEquals(1.0, w.disposedAt)
    }

    @Test
    fun theTraceShowsTheDisposalWhenItHappens() {
        val sink = CollectingSink()
        val w = run({ Workers(it, Ending.NONE, disposeAt = 2.0) }, sink)
        val disposed = sink.events.filterIsInstance<AnimationEvent.EntityDisposed>().filter { it.entityId == w.worker.id }
        assertEquals(listOf(2.0), disposed.map { it.simTime })
    }

    /**
     *  An agent made at setup, its statechart restarted each replication: Working times out at 3, to Idle
     *  in replication 1, so the replication ends with the disposal still waiting, and to the final state
     *  Done in replication 2. Its one-shot process runs in replication 1 only, ending at 1.
     */
    private class SetupAgent(parent: ModelElement) : AgentModel(parent, "SetupAgent") {
        val disposalsByReplication = mutableListOf<Int>()
        private var disposals = 0

        inner class Worker : Agent("Worker") {
            val work: KSLProcess = process("Work", isDefaultProcess = true) { delay(1.0) }

            init {
                statechart {
                    initial("Working")
                    state("Working") {
                        onTimeout(3.0) { transitionTo(if (model.currentReplicationNumber == 1) "Idle" else "Done") }
                    }
                    state("Idle") {}
                    final("Done")
                }
            }
        }

        val worker = Worker()

        override fun dispose(entity: Entity) {
            super.dispose(entity)
            disposals++
        }

        override fun initialize() {
            super.initialize()
            disposals = 0
            if (model.currentReplicationNumber == 1) activate(worker.work)
        }

        override fun replicationEnded() {
            disposalsByReplication.add(disposals)
        }
    }

    @Test
    fun aWaitingDisposalDoesNotCarryIntoTheNextReplication() {
        val m = Model("SetupAgentModel", autoCSVReports = false)
        val a = SetupAgent(m)
        m.numberOfReplications = 2
        m.lengthOfReplication = 10.0
        m.simulate()
        // replication 1: the process ends at 1 while the chart runs, and the chart never ends, so nothing is
        // disposed; replication 2: no process ended, so the final state disposes nothing either
        assertEquals(listOf(0, 0), a.disposalsByReplication)
    }
}
