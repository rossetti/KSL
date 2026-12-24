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

package ksl.modeling.entity

import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 *  A spent `KSLProcess` re-activated should say so where it happens, and say what to do instead.
 *
 *  A `KSLProcess` is one-shot: once completed or terminated it cannot run again, and repeating
 *  behavior means a new process instance. There are two ways to break the rule, re-activating a
 *  **completed** process and re-activating a **terminated** one. Both fail at the `activate` call,
 *  not later from inside the activation event, with a message naming the process, its end state,
 *  and the remedy. A terminated process is not reported as "already running".
 *
 *  This matters because the easy way to break the rule is to hold a driver's process in a model
 *  field and re-activate it every replication, which runs fine with one replication and fails only
 *  with more.
 */
class ProcessActivationDiagnosticsTest {

    // ── Fixtures ────────────────────────────────────────────────────────────

    /**
     *  Runs one process to its end, then tries to activate something at [actionTime].
     *  [endByTermination] chooses how the first process ends; [reuseSame] chooses whether the
     *  second activation reuses the spent instance or supplies a fresh one.
     */
    private class Reactivator(
        parent: ModelElement,
        val endByTermination: Boolean,
        val reuseSame: Boolean,
    ) : ProcessModel(parent, null) {

        var failure: String? = null
        var succeeded: Boolean = false
        var boundProcessWasSpent: Boolean = false

        inner class Worker : Entity() {
            // Held in a property so the same instance can be handed to activate() twice, the
            // shape of a field-held driver process.
            val first: KSLProcess = process("first") { delay(if (endByTermination) 100.0 else 1.0) }
            fun second(): KSLProcess = process("second") { delay(1.0) }
        }

        lateinit var worker: Worker

        override fun initialize() {
            worker = Worker()
            activate(worker.first)
            schedule(::act, 5.0)
        }

        private fun act(event: KSLEvent<Nothing>) {
            if (endByTermination) worker.terminateProcess()
            val cp = worker.currentProcess
            boundProcessWasSpent = cp != null && (cp.isTerminated || cp.isCompleted)
            try {
                activate(if (reuseSame) worker.first else worker.second())
                succeeded = true
            } catch (e: IllegalStateException) {
                // Caught here, at the call site, which is the point: the failure must not surface
                // later from inside the activation event.
                failure = e.message
            }
        }
    }

    /** A field-held driver: a driver entity built once, its one-shot process re-activated each replication. */
    private class FieldHeldDriver(parent: ModelElement) : ProcessModel(parent, null) {
        inner class Driver : Entity() {
            val loop: KSLProcess = process("loop") {
                while (true) {
                    delay(1.0)
                }
            }
        }

        // Built at model-construction time, so there is exactly one process object for the model's
        // whole lifetime — no matter how many replications run.
        private val driver = Driver()

        override fun initialize() {
            activate(driver.loop)
        }
    }

    private fun run(endByTermination: Boolean, reuseSame: Boolean): Reactivator {
        val model = Model("activationDiagnostics")
        val m = Reactivator(model, endByTermination, reuseSame)
        model.numberOfReplications = 1
        model.lengthOfReplication = 20.0
        model.simulate()
        return m
    }

    // ── The two ways to re-activate a spent process ─────────────────────────

    @Test
    @DisplayName("Re-activating a completed process fails at the activate call, not later")
    fun reactivatingCompletedProcessFailsAtTheCall() {
        val m = run(endByTermination = false, reuseSame = true)
        assertTrue(!m.succeeded, "activating a completed process must not succeed")
        val msg = assertNotNull(m.failure, "the failure must surface at the activate() call")
        assertContains(msg, "one-shot")
        assertContains(msg, "already completed")
        assertContains(msg, "first", message = "the message should name the process")
    }

    @Test
    @DisplayName("Re-activating a terminated process reports termination, not 'already running'")
    fun reactivatingTerminatedProcessReportsTermination() {
        val m = run(endByTermination = true, reuseSame = true)
        assertTrue(!m.succeeded, "activating a terminated process must not succeed")
        val msg = assertNotNull(m.failure)
        assertContains(msg, "one-shot")
        assertContains(msg, "been terminated")
        assertTrue(
            !msg.contains("already running a process"),
            "a terminated process must not be described as running",
        )
    }

    // ── The guard against over-tightening ───────────────────────────────────

    /**
     *  A *fresh* process instance after a completed one is legal and used — see
     *  `ksl.examples.general.misc.TestProcessActivation`, which activates a new process from
     *  `afterRunningProcess`. The check is on the process being activated, not on the entity,
     *  so this must keep working. Without this test a tighter check could quietly forbid a supported
     *  pattern and every other test would still pass.
     */
    @Test
    @DisplayName("A fresh process instance after completion still activates")
    fun freshProcessAfterCompletionStillActivates() {
        val m = run(endByTermination = false, reuseSame = false)
        assertTrue(m.succeeded, "a new process instance on an entity whose process completed is legal")
        assertNull(m.failure)
    }

    // ── What a terminated entity can and cannot do ──────────────────────────

    /**
     *  Termination cleans up everything the entity was entangled *with* (allocations, queue
     *  membership, the delay event) and releases the entity itself: it is no longer bound to the dead
     *  process or left in the suspended state the exception unwound from. So a *fresh* process
     *  activates normally. The one-shot rule still applies to the process instance, which is what
     *  `reactivatingTerminatedProcessReportsTermination` above pins.
     */
    @Test
    @DisplayName("After termination the entity is released, so a fresh process activates")
    fun terminatedEntityAcceptsAFreshProcess() {
        val m = run(endByTermination = true, reuseSame = false)
        assertTrue(!m.boundProcessWasSpent, "termination must clear the entity's binding to the dead process")
        assertTrue(m.succeeded, "a fresh process instance on a terminated entity is legal")
        assertNull(m.failure)
    }

    // ── A field-held driver, end to end ─────────────────────────────────────

    /**
     *  One replication of the field-held driver is fine, which is why the mistake is easy to miss: an
     *  example whose `main()` sets `numberOfReplications = 1` never shows it.
     */
    @Test
    @DisplayName("A field-held driver process runs fine for one replication")
    fun fieldHeldDriverRunsForOneReplication() {
        val model = Model("fieldDriverOne")
        FieldHeldDriver(model)
        model.numberOfReplications = 1
        model.lengthOfReplication = 10.0
        model.simulate()
        assertEquals(1, model.currentReplicationNumber)
    }

    @Test
    @DisplayName("The same driver across replications names the process and the remedy")
    fun fieldHeldDriverAcrossReplicationsNamesTheRemedy() {
        val model = Model("fieldDriverTwo")
        FieldHeldDriver(model)
        model.numberOfReplications = 2
        model.lengthOfReplication = 10.0
        val e = runCatching { model.simulate() }.exceptionOrNull()
        val ex = assertNotNull(e, "replication 2 re-activates a spent process and must fail")
        val msg = assertNotNull(ex.message)
        assertContains(msg, "one-shot")
        assertContains(msg, "loop", message = "the message should name the offending process")
        assertContains(msg, "later replication", message = "and point at the replication-boundary cause")
    }
}
