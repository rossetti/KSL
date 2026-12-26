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

import ksl.modeling.entity.ProcessModel
import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 *  The start of an agent's selected statechart is an event at time zero, so selecting one in an element's `initialize()`
 *  has the same effect whichever is initialized first. `scheduleStart` and `cancelScheduledStart` work through the
 *  calendar; `start` and `stop` take effect in the call, and are refused before a replication's first event.
 */
class StatechartStartTest {

    /** An agent of each kind, each with a statechart "usual" installed and another, "other", that can be selected. */
    private class Yard(parent: ModelElement) : AgentModel(parent, "Yard") {
        val clerk = Agent("Clerk")
        val guard = PermanentAgent("Guard")
        val crane = AgentResource(this, "Crane")
        val entered = mutableListOf<String>()
        var onEntering: () -> Unit = {}

        private fun StatechartBuilder.chart(agent: String, name: String) {
            initial(name)
            state(name) {
                onEntry { entered.add("$agent $name"); onEntering() }
                onTimeout(4.0) { transitionTo("later") }
            }
            state("later") { onEntry { entered.add("$agent later") } }
        }

        val others = listOf(
            clerk.buildStatechart("other") { chart("Clerk", "other") },
            guard.buildStatechart("other") { chart("Guard", "other") },
            crane.buildStatechart("other") { chart("Crane", "other") }
        )

        init {
            clerk.statechart { chart("Clerk", "usual") }
            guard.statechart { chart("Guard", "usual") }
            crane.statechart { chart("Crane", "usual") }
        }

        fun selectOthers() {
            clerk.useStatechart(others[0]); guard.useStatechart(others[1]); crane.useStatechart(others[2])
        }

        fun selectNone() {
            clerk.useStatechart(null); guard.useStatechart(null); crane.useStatechart(null)
        }

        fun stopAll() {
            clerk.stopStatechart(); guard.stopStatechart(); crane.stopStatechart()
        }

        val charts get() = listOf(clerk, guard, crane).map { it.statechart!! }

        fun startThemselves(option: Boolean) {
            clerk.autoStartStatechart = option; guard.autoStartStatechart = option; crane.autoStartStatechart = option
        }

        fun temporary(): Agent = Agent("Temporary").also { it.statechart { chart("Temporary", "usual") } }
    }

    private val usual = setOf("Clerk usual", "Guard usual", "Crane usual", "Clerk later", "Guard later", "Crane later")
    private val other = usual.map { it.replace("usual", "other") }.toSet()

    /** The element that asks for something in its `initialize()`. */
    private class Asker(parent: ModelElement, private val ask: Asker.() -> Unit) : ModelElement(parent, "Asker") {
        override fun initialize() {
            if (model.currentReplicationNumber == 1) ask()
        }

        fun at(time: Double, priority: Int, action: () -> Unit) {
            schedule<Nothing>({ action() }, time, priority = priority)
        }
    }

    /** The states entered in each of three replications, when [ask] is done in `initialize()` of the first one. */
    private fun entered(
        askedFirst: Boolean, automatic: Boolean = true, ask: Asker.(Yard) -> Unit
    ): List<List<String>> {
        val m = Model("Start$askedFirst", autoCSVReports = false)
        lateinit var yard: Yard
        val all = mutableListOf<List<String>>()
        if (!askedFirst) yard = Yard(m)
        Asker(m) { ask(yard) }
        if (askedFirst) yard = Yard(m)
        yard.startThemselves(automatic)
        object : ModelElement(m, "Reader") {
            override fun replicationEnded() {
                all.add(yard.entered.toList())
                yard.entered.clear()
            }
        }
        m.numberOfReplications = 3
        m.lengthOfReplication = 10.0
        m.simulate()
        return all
    }

    private fun check(
        first: Set<String>, rest: Set<String>, automatic: Boolean = true, ask: Asker.(Yard) -> Unit
    ) {
        for (askedFirst in listOf(false, true)) {
            val all = entered(askedFirst, automatic, ask)
            assertEquals(listOf(first, rest, rest), all.map { it.toSet() }, "asked first: $askedFirst")
            for (r in all) assertEquals(r.size, r.toSet().size, "each state is entered once: $r")
        }
    }

    @Test
    @DisplayName("a statechart selected at time zero replaces the installed one, which never starts")
    fun aSelectedStatechartReplacesTheInstalledOne() = check(other, other) { it.selectOthers() }

    @Test
    @DisplayName("when none is selected at time zero, no statechart starts until one is selected")
    fun noStatechartSelectedNoneStarts() {
        check(emptySet(), emptySet()) { it.selectNone() }
        check(other, other) { it.selectNone(); it.selectOthers() }
    }

    @Test
    @DisplayName("a statechart cannot be started or stopped in the call before the replication's first event")
    fun startAndStopAreRefusedBeforeTheFirstEvent() {
        check(usual, usual) { y ->
            for (chart in y.charts) {
                assertFailsWith<IllegalStateException> { chart.start() }
                assertFailsWith<IllegalStateException> { chart.stop() }
            }
            assertFailsWith<IllegalStateException> { y.clerk.stopStatechart() }
            assertFailsWith<IllegalStateException> { y.guard.stopStatechart() }
            assertFailsWith<IllegalStateException> { y.crane.stopStatechart() }
        }
        val yard = Yard(Model("NotRunning", autoCSVReports = false))
        for (chart in yard.charts) {
            assertFailsWith<IllegalStateException> { chart.start() }
            chart.stop() // nothing to stop
        }
    }

    @Test
    @DisplayName("a statechart that does not start by itself starts at the time and priority scheduled for it")
    fun aScheduledStartHasItsTimeAndPriority() {
        for (askedFirst in listOf(true, false)) {
            val times = mutableListOf<Double>()
            val seen = mutableListOf<String?>()
            val all = entered(askedFirst, automatic = false) { yard ->
                yard.onEntering = { times.add(time) }
                val events = yard.charts.map { it.scheduleStart(3.0, 50) }
                assertEquals(listOf(3.0, 3.0, 3.0), events.map { it.time })
                assertEquals(listOf(50, 50, 50), events.map { it.priority })
                assertEquals(listOf(true, true, true), yard.charts.map { it.isStartScheduled })
                assertEquals(listOf(false, false, false), yard.charts.map { it.isStarted })
                for (p in listOf(49, 51)) at(3.0, p) { seen.add(yard.guard.statechart!!.currentStateName) }
            }
            assertEquals(listOf(usual, emptySet(), emptySet()), all.map { it.toSet() })
            assertEquals(listOf(3.0, 3.0, 3.0), times)
            assertEquals(listOf(null, "usual"), seen)
        }
    }

    @Test
    @DisplayName("a cancelled start does not happen, and another can be scheduled")
    fun aScheduledStartCanBeCancelled() {
        check(emptySet(), emptySet(), automatic = false) { yard ->
            for (chart in yard.charts) {
                chart.scheduleStart(1.0)
                assertFailsWith<IllegalStateException> { chart.scheduleStart(2.0) }
                chart.cancelScheduledStart()
                assertEquals(false, chart.isStartScheduled)
                chart.cancelScheduledStart()
            }
        }
        check(usual, emptySet(), automatic = false) { yard ->
            for (chart in yard.charts) {
                chart.scheduleStart(1.0).cancel = true
                chart.scheduleStart(2.0)
            }
        }
    }

    @Test
    @DisplayName("cancelling a scheduled start leaves the automatic start as it is")
    fun cancellingLeavesTheAutomaticStart() =
        check(usual, usual) { yard -> for (chart in yard.charts) { chart.scheduleStart(2.0); chart.cancelScheduledStart() } }

    @Test
    @DisplayName("a scheduled start does nothing when the statechart is started or another one is selected by then")
    fun aScheduledStartThatIsNotNeededDoesNothing() {
        check(usual, usual) { yard -> yard.charts.forEach { it.scheduleStart(2.0) } }
        check(emptySet(), emptySet(), automatic = false) { y -> y.charts.forEach { it.scheduleStart(2.0) }; y.selectOthers() }
        check(emptySet(), emptySet(), automatic = false) { y ->
            val replaced = y.charts
            y.selectOthers()
            replaced.forEach { it.scheduleStart(2.0) }
        }
    }

    @Test
    @DisplayName("a start still scheduled when a replication ends does not carry into the next one")
    fun aStartScheduledPastTheEndIsForgotten() {
        val m = Model("Carry", autoCSVReports = false)
        val yard = Yard(m)
        yard.startThemselves(false)
        val chart = yard.guard.statechart!!
        val scheduled = mutableListOf<Boolean>()
        object : ModelElement(m, "Chooser") {
            override fun initialize() {
                scheduled.add(chart.isStartScheduled)
                chart.scheduleStart(8.0)
                scheduled.add(chart.isStartScheduled)
                schedule<Nothing>({ stopReplication("planned") }, 5.0)
            }
        }
        m.numberOfReplications = 3
        m.lengthOfReplication = 10.0
        m.simulate()
        assertEquals(listOf(false, true, false, true, false, true), scheduled)
        assertEquals(false, chart.isStartScheduled)
        assertEquals(emptyList(), yard.entered)
    }

    @Test
    @DisplayName("during a replication start and stop take effect in the call, and a stop leaves a scheduled start")
    fun startAndStopTakeEffectInTheCall() {
        val m = Model("Now", autoCSVReports = false)
        val yard = Yard(m)
        val chart = yard.guard.statechart!!
        object : ModelElement(m, "Chooser") {
            override fun initialize() {
                schedule<Nothing>({
                    assertEquals("usual", chart.currentStateName)
                    chart.scheduleStart(3.0)
                    chart.stop()
                    assertEquals(false, chart.isStarted)
                    assertEquals(true, chart.isStartScheduled)
                }, 1.0)
                schedule<Nothing>({ assertEquals(false, chart.isStarted) }, 3.9)
                schedule<Nothing>({ assertEquals(true, chart.isStarted) }, 4.0)
                schedule<Nothing>({
                    chart.stop()
                    chart.start()
                    assertEquals(true, chart.isStarted)
                }, 5.0)
            }
        }
        m.numberOfReplications = 1
        m.lengthOfReplication = 6.0
        m.simulate()
        assertEquals(3, yard.entered.count { it == "Guard usual" })
    }

    @Test
    @DisplayName("an agent's own choice to start its statechart by itself holds for a whole run")
    fun theAutomaticStartIsSetBetweenRuns() {
        check(usual, usual) { yard ->
            assertFailsWith<IllegalStateException> { yard.clerk.autoStartStatechart = false }
            assertFailsWith<IllegalStateException> { yard.guard.autoStartStatechart = false }
            assertFailsWith<IllegalStateException> { yard.crane.autoStartStatechart = false }
        }
    }

    /** Creates one agent at time 1, whose process ends at time 2 and whose statechart is to start at time 5. */
    private class Visits(parent: ModelElement, private val seen: MutableList<String>) : AgentModel(parent, "Visits") {
        private inner class Visitor : Agent("Visitor") {
            val visit = process(isDefaultProcess = true) { delay(1.0) }

            init {
                autoStartStatechart = false
                statechart {
                    initial("resting")
                    state("resting") {
                        onEntry { seen.add("rests at ${agent.currentTime}") }
                        onTimeout(1.0) { transitionTo("done") }
                    }
                    final("done")
                }
            }
        }

        override fun initialize() {
            super.initialize()
            schedule<Nothing>({ visitorArrives() }, 1.0)
        }

        private fun visitorArrives() {
            val visitor = Visitor()
            assertEquals(false, visitor.statechart!!.isStarted)
            visitor.statechart!!.scheduleStart(4.0)
            activate(visitor.visit)
        }

        override fun dispose(entity: Entity) {
            super.dispose(entity)
            seen.add("disposed at $time")
        }
    }

    @Test
    @DisplayName("an agent created during a replication outlives its process when its statechart is to start later")
    fun aTemporaryAgentWaitsForItsScheduledStart() {
        val m = Model("Later", autoCSVReports = false)
        val seen = mutableListOf<String>()
        Visits(m, seen)
        m.numberOfReplications = 1
        m.lengthOfReplication = 10.0
        m.simulate()
        assertEquals(listOf("rests at 5.0", "disposed at 6.0"), seen)
    }

    @Test
    @DisplayName("an agent disposed at time zero does not start its statechart in that replication")
    fun aDisposedAgentDoesNotStartItsStatechart() =
        check(emptySet(), usual) { y -> listOf(y.clerk, y.guard, y.crane).forEach { it.dispose() } }

    @Test
    @DisplayName("an agent created at time zero starts its statechart once")
    fun aTemporaryAgentStartsItsStatechart() =
        check(usual + setOf("Temporary usual", "Temporary later"), usual) { it.temporary() }

    @Test
    @DisplayName("a statechart that a first event at time zero follows has already started")
    fun aStatechartStartsBeforeOtherEvents() {
        val m = Model("Early", autoCSVReports = false)
        val seen = mutableListOf<String?>()
        lateinit var yard: Yard
        object : ProcessModel(m, "Observer") {
            override fun initialize() {
                schedule<Nothing>({ seen.add(yard.guard.statechart!!.currentStateName) }, 0.0, priority = 1)
            }
        }
        yard = Yard(m)
        m.lengthOfReplication = 1.0
        m.numberOfReplications = 1
        assertNull(yard.guard.statechart!!.currentStateName)
        m.simulate()
        assertEquals(listOf<String?>("usual"), seen)
    }

    @Test
    @DisplayName("an event of any priority at time zero finds the statecharts started")
    fun aSignalAtTimeZeroIsHeard() {
        for (priority in listOf(-1000, 0, 1)) for (firedFirst in listOf(true, false)) {
            val m = Model("Priority", autoCSVReports = false)
            val call = AgentSignal("call")
            var heard = 0
            val create = {
                object : AgentModel(m, "Shop") {
                    init {
                        PermanentAgent("Listener").statechart {
                            initial("waiting")
                            state("waiting") { onSignal(call) { heard++ } }
                        }
                    }
                }
            }
            if (!firedFirst) create()
            object : ModelElement(m, "Caller") {
                override fun initialize() {
                    schedule<Nothing>({ call.fire() }, 0.0, priority = priority)
                }
            }
            if (firedFirst) create()
            m.numberOfReplications = 2
            m.lengthOfReplication = 1.0
            m.simulate()
            assertEquals(2, heard, "priority $priority, fired first: $firedFirst")
        }
    }

    @Test
    @DisplayName("a statechart is in no state until it starts in a replication")
    fun aStatechartBeginsEachReplicationInNoState() {
        val m = Model("NoState", autoCSVReports = false)
        val yard = Yard(m)
        val names = mutableListOf<String?>()
        object : ModelElement(m, "Reader") {
            override fun initialize() {
                names.add(yard.guard.statechart!!.currentStateName)
                if (model.currentReplicationNumber == 2) yard.guard.dispose()
            }

            override fun replicationEnded() {
                names.add(yard.guard.statechart!!.currentStateName)
            }
        }
        m.numberOfReplications = 3
        m.lengthOfReplication = 10.0
        m.simulate()
        assertEquals(listOf(null, "later", null, null, null, "later"), names)
        assertEquals("later", yard.guard.statechart!!.currentStateName)
    }

    @Test
    @DisplayName("a statechart selected in a beforeReplication() can be replaced at time zero")
    fun aSelectionBeforeTheReplicationCanBeReplaced() {
        val m = Model("Before", autoCSVReports = false)
        lateinit var yard: Yard
        object : ModelElement(m, "Chooser") {
            override fun beforeReplication() = yard.selectOthers()
            override fun initialize() = yard.selectNone()
        }
        yard = Yard(m)
        m.numberOfReplications = 2
        m.lengthOfReplication = 10.0
        m.simulate()
        assertEquals(emptyList(), yard.entered)
    }

    @Test
    @DisplayName("a selection, or an agent created, in a beforeReplication() has the same effect whichever element is first")
    fun requestsBeforeTheReplicationDoNotDependOnOrder() {
        for (askedFirst in listOf(true, false)) {
            val m = Model("BeforeOrder", autoCSVReports = false)
            lateinit var yard: Yard
            if (!askedFirst) yard = Yard(m)
            object : ModelElement(m, "Chooser") {
                override fun beforeReplication() {
                    yard.selectOthers()
                    yard.temporary()
                }
            }
            if (askedFirst) yard = Yard(m)
            m.numberOfReplications = 2
            m.lengthOfReplication = 10.0
            m.simulate()
            val once = (other + setOf("Temporary usual", "Temporary later")).sorted()
            assertEquals((once + once).sorted(), yard.entered.sorted(), "asked first: $askedFirst")
        }
    }

    @Test
    @DisplayName("a run after one that failed in its end-of-replication actions starts the statecharts anew")
    fun aRunAfterAFailedOneStartsAnew() {
        val m = Model("Failed", autoCSVReports = false)
        val call = AgentSignal("call")
        val seen = mutableListOf<String>()
        var fail = true
        object : AgentModel(m, "Shop") {
            private fun StatechartBuilder.chart(name: String) {
                initial("waiting")
                state("waiting") {
                    onEntry { seen.add("$name waits") }
                    onCondition({ false }) { }
                    onSignal(call) { seen.add("$name called") }
                }
            }

            init {
                PermanentAgent("Permanent").statechart { chart("Permanent") }
            }

            override fun initialize() {
                super.initialize()
                if (fail) Agent("Temporary").statechart { chart("Temporary") }
                schedule<Nothing>({ call.fire() }, 1.0)
            }
        }
        object : ModelElement(m, "Failing") {
            override fun replicationEnded() = check(!fail) { "planned" }
        }
        m.numberOfReplications = 1
        m.lengthOfReplication = 5.0
        assertFailsWith<IllegalStateException> { m.simulate() }
        if (m.isRunning) m.endSimulation()
        fail = false
        seen.clear()
        m.simulate()
        assertEquals(listOf("Permanent waits", "Permanent called"), seen)
    }

    /** What happens in one replication of an agent with the statechart built by [chart], which gets the agent. */
    private fun run(chart: StatechartBuilder.(AgentLike, MutableList<String>) -> Unit, messages: Int = 0): List<String> {
        val m = Model("One", autoCSVReports = false)
        val seen = mutableListOf<String>()
        object : AgentModel(m, "Shop") {
            val worker = PermanentAgent("Worker")

            init {
                worker.statechart { chart(worker, seen) }
                worker.statechart!!.attachObserver(object : AgentModel.StatechartObserver {
                    override fun onTransition(fromState: String, toState: String, time: Double) {
                        seen.add("$fromState to $toState")
                    }
                })
            }

            override fun initialize() {
                super.initialize()
                repeat(messages) { worker.mailbox.deliver(AgentMessage.Inform(worker, "m$it")) }
            }
        }
        m.numberOfReplications = 1
        m.lengthOfReplication = 10.0
        m.simulate()
        return seen
    }

    @Test
    @DisplayName("a statechart stopped on the way to a final state does not complete")
    fun aStoppedTransitionDoesNotComplete() {
        val seen = run({ worker, seen ->
            initial("first")
            state("first") { onTimeout(1.0) { transitionTo("last") } }
            state("outer") {
                initial("last")
                onEntry { seen.add("outer"); worker.statechart!!.stop() }
                final("last") { onEntry { seen.add("last") } }
            }
            onCompletion { seen.add("completed") }
        })
        assertEquals(listOf("outer"), seen)
    }

    @Test
    @DisplayName("an exit action that restarts its statechart ends the exit, and the restarted states keep their triggers")
    fun aRestartOnExitKeepsTheNewTriggers() {
        var restarted = false
        val seen = run({ worker, seen ->
            initial("outer")
            state("outer") {
                initial("inner")
                onExit { seen.add("exit outer") }
                onTimeout(2.0) { seen.add("timeout"); if (!restarted) transitionTo("other") }
                state("inner") {
                    onExit { restarted = true; worker.statechart!!.stop(); worker.statechart!!.start() }
                }
            }
            state("other") { onEntry { seen.add("other") } }
        })
        assertEquals(listOf("timeout", "timeout"), seen)
    }

    @Test
    @DisplayName("a message is handled once when a handler restarts the statechart")
    fun aRestartInAMessageHandlerHandlesEachMessageOnce() {
        val seen = run({ worker, seen ->
            initial("listening")
            state("listening") {
                onMessage<AgentMessage.Inform<String>> { msg ->
                    seen.add(msg.payload)
                    if (msg.payload == "m0") { worker.statechart!!.stop(); worker.statechart!!.start() }
                }
            }
        }, messages = 3)
        assertEquals(listOf("m0", "m1", "m2"), seen)
    }

    @Test
    @DisplayName("a transition asked for after a stop is ignored")
    fun aStoppedStatechartMakesNoTransition() {
        val seen = run({ worker, seen ->
            initial("first")
            state("first") {
                onTimeout(1.0) { worker.statechart!!.stop(); transitionTo("second") }
                onExit { seen.add("exit first") }
            }
            state("second") { onEntry { seen.add("second") } }
        })
        assertEquals(emptyList(), seen)
    }

    @Test
    @DisplayName("a statechart selected between replications run one at a time starts with the next one")
    fun aStatechartSelectedBetweenStepsStartsWithTheNextReplication() {
        val m = Model("Steps", autoCSVReports = false)
        val yard = Yard(m)
        m.numberOfReplications = 2
        m.lengthOfReplication = 10.0
        m.initializeReplications()
        m.runNextReplication()
        assertEquals(usual, yard.entered.toSet())
        yard.entered.clear()
        yard.selectOthers()
        assertEquals(emptyList(), yard.entered)
        m.runNextReplication()
        m.endSimulation()
        assertEquals(other, yard.entered.toSet())
        assertEquals(6, yard.entered.size)
    }

    @Test
    @DisplayName("a statechart stopped by an entry or exit action does nothing more")
    fun aStatechartStoppedByItsOwnActionIsStopped() {
        for (onEntry in listOf(true, false)) {
            val m = Model("Own", autoCSVReports = false)
            val done = mutableListOf<String>()
            object : AgentModel(m, "Shop") {
                val worker = PermanentAgent("Worker")

                init {
                    worker.statechart {
                        initial("first")
                        state("first") {
                            onEntry { done.add("enter first"); if (onEntry) agent.dispose() }
                            onTimeout(2.0) { done.add("timeout"); transitionTo("second") }
                            onExit { if (!onEntry) agent.dispose() }
                        }
                        state("second") { onEntry { done.add("enter second") } }
                    }
                }
            }
            m.numberOfReplications = 1
            m.lengthOfReplication = 10.0
            m.simulate()
            assertEquals(if (onEntry) listOf("enter first") else listOf("enter first", "timeout"), done)
        }
    }

    @Test
    @DisplayName("entering a first state can act on another element")
    fun enteringAFirstStateCanAct() {
        val m = Model("Act", autoCSVReports = false)
        val yard = Yard(m)
        val gate = ksl.modeling.entity.Signal(m, "Gate")
        yard.onEntering = { gate.signal() }
        m.lengthOfReplication = 1.0
        m.numberOfReplications = 2
        m.simulate()
        assertEquals(6, yard.entered.size)
    }

    /** Two agents; what [act] does to the other one happens as the first enters its first state at time zero. */
    private fun enteredWhenActedOn(actorFirst: Boolean, act: (AgentModel.PermanentAgent) -> Unit): List<String> {
        val m = Model("Acted", autoCSVReports = false)
        val seen = mutableListOf<String>()
        object : AgentModel(m, "Shop") {
            lateinit var other: PermanentAgent

            fun actor() = PermanentAgent("Actor").statechart {
                initial("acting")
                state("acting") { onEntry { act(other) } }
            }

            init {
                if (actorFirst) actor()
                other = PermanentAgent("Other")
                other.statechart {
                    initial("waiting")
                    state("waiting") { onTimeout(1.0) { seen.add("timeout") } }
                }
                if (!actorFirst) actor()
            }
        }
        m.numberOfReplications = 2
        m.lengthOfReplication = 5.0
        m.simulate()
        return seen
    }

    @Test
    @DisplayName("an agent stopped or disposed by another's first entry action stays stopped, whichever starts first")
    fun anAgentStoppedAtTimeZeroStaysStopped() {
        for (actorFirst in listOf(true, false)) {
            assertEquals(emptyList(), enteredWhenActedOn(actorFirst) { it.dispose() }, "actor first: $actorFirst")
            assertEquals(emptyList(), enteredWhenActedOn(actorFirst) { it.stopStatechart() }, "actor first: $actorFirst")
        }
    }

    @Test
    @DisplayName("a statechart selected again after a disposal at time zero starts")
    fun aStatechartSelectedAgainAfterADisposalStarts() = check(usual, usual) { y ->
        y.clerk.dispose(); y.clerk.useStatechart(y.clerk.statechart)
        y.guard.dispose(); y.guard.useStatechart(y.guard.statechart)
        y.crane.dispose(); y.crane.useStatechart(y.crane.statechart)
    }

    /** An agent whose process ends before its statechart does; on completing, the statechart schedules another start. */
    private class Repeats(parent: ModelElement, private val seen: MutableList<String>) : AgentModel(parent, "Repeats") {
        private inner class Visitor : Agent("Visitor") {
            val visit = process(isDefaultProcess = true) { delay(0.5) }

            init {
                statechart {
                    initial("resting")
                    state("resting") {
                        onEntry { seen.add("rests at ${agent.currentTime}") }
                        onTimeout(1.0) { transitionTo("done") }
                    }
                    final("done")
                    onCompletion { if (seen.size == 1) statechart!!.scheduleStart(3.0) }
                }
            }
        }

        override fun initialize() {
            super.initialize()
            schedule<Nothing>({ activate(Visitor().visit) }, 1.0)
        }

        override fun dispose(entity: Entity) {
            super.dispose(entity)
            seen.add("disposed at $time")
        }
    }

    @Test
    @DisplayName("a start scheduled when a statechart completes keeps its agent from being disposed")
    fun aStartScheduledOnCompletionHappens() {
        val m = Model("Repeat", autoCSVReports = false)
        val seen = mutableListOf<String>()
        Repeats(m, seen)
        m.numberOfReplications = 1
        m.lengthOfReplication = 10.0
        m.simulate()
        assertEquals(listOf("rests at 1.0", "rests at 5.0", "disposed at 6.0"), seen)
    }

    @Test
    @DisplayName("a statechart selected in an afterReplication() starts with the next replication, not in the one ended")
    fun aStatechartSelectedAfterAReplicationStartsWithTheNext() {
        for (chooserFirst in listOf(true, false)) {
            val m = Model("After", autoCSVReports = false)
            lateinit var yard: Yard
            if (!chooserFirst) yard = Yard(m)
            object : ModelElement(m, "Chooser") {
                override fun replicationEnded() {
                    assertFailsWith<IllegalStateException> { yard.guard.statechart!!.start() }
                }

                override fun afterReplication() {
                    if (model.currentReplicationNumber != 1) return
                    yard.stopAll()
                    assertEquals(usual, yard.entered.toSet())
                    yard.entered.clear()
                    yard.selectOthers()
                }
            }
            if (chooserFirst) yard = Yard(m)
            m.numberOfReplications = 2
            m.lengthOfReplication = 10.0
            m.simulate()
            assertEquals(other, yard.entered.toSet(), "chooser first: $chooserFirst")
        }
    }

    @Test
    @DisplayName("after a run that failed, a stop before the first event is refused whichever element is first")
    fun aStopAfterAFailedRunIsRefused() {
        for (chooserFirst in listOf(true, false)) {
            val m = Model("FailedStop", autoCSVReports = false)
            var fail = true
            lateinit var yard: Yard
            if (!chooserFirst) yard = Yard(m)
            object : ModelElement(m, "Chooser") {
                override fun beforeReplication() {
                    if (!fail) assertFailsWith<IllegalStateException> { yard.guard.stopStatechart() }
                }

                override fun replicationEnded() = check(!fail) { "planned" }
            }
            if (chooserFirst) yard = Yard(m)
            m.numberOfReplications = 1
            m.lengthOfReplication = 10.0
            assertFailsWith<IllegalStateException> { m.simulate() }
            if (m.isRunning) m.endSimulation()
            fail = false
            yard.entered.clear()
            m.simulate()
            assertEquals(usual, yard.entered.toSet(), "chooser first: $chooserFirst")
        }
    }

    @Test
    @DisplayName("an agent created at time zero can turn its automatic start off after its statechart is declared")
    fun theAutomaticStartOfATemporaryAgentCanBeTurnedOffLate() {
        val times = mutableListOf<Double>()
        check(usual + setOf("Temporary usual", "Temporary later"), usual) { yard ->
            times.clear()
            val visitor = yard.temporary()
            visitor.autoStartStatechart = false
            visitor.statechart!!.scheduleStart(3.0)
            at(2.9, 1) { assertEquals(false, visitor.statechart!!.isStarted) }
            at(3.0, 1) { times.add(3.0); assertEquals(true, visitor.statechart!!.isStarted) }
        }
        assertEquals(listOf(3.0), times)
    }

    /** An agent whose process, activated before its statechart is declared, ends ahead of the start at time zero. */
    private class Early(parent: ModelElement, private val seen: MutableList<String>) : AgentModel(parent, "Early") {
        private inner class Visitor : Agent("Visitor") {
            val visit = process(isDefaultProcess = true) { seen.add("visits") }
        }

        override fun initialize() {
            super.initialize()
            val visitor = Visitor()
            activate(visitor.visit, priority = Int.MIN_VALUE)
            visitor.statechart {
                initial("resting")
                state("resting") { onEntry { seen.add("rests") }; onTimeout(1.0) { transitionTo("done") } }
                final("done")
            }
        }

        override fun dispose(entity: Entity) {
            super.dispose(entity)
            seen.add("disposed at $time")
        }
    }

    @Test
    @DisplayName("an agent is not disposed when its process ends ahead of its statechart's start at time zero")
    fun anAgentIsKeptForItsAutomaticStart() {
        val m = Model("EarlyEnd", autoCSVReports = false)
        val seen = mutableListOf<String>()
        Early(m, seen)
        m.numberOfReplications = 1
        m.lengthOfReplication = 10.0
        m.simulate()
        assertEquals(listOf("visits", "rests", "disposed at 1.0"), seen)
    }

    @Test
    @DisplayName("after a run that failed, a statechart it left started can be replaced or disposed whichever element is first")
    fun aStatechartAFailedRunLeftStartedCanBeReplaced() {
        for (chooserFirst in listOf(true, false)) for (dispose in listOf(true, false)) {
            val m = Model("FailedRun", autoCSVReports = false)
            var fail = true
            val seen = mutableListOf<String>()
            lateinit var guard: AgentModel.PermanentAgent
            lateinit var next: AgentModel.Statechart
            fun shop() = object : AgentModel(m, "Shop") {
                init {
                    guard = PermanentAgent("Guard")
                    guard.statechart {
                        initial("first")
                        state("first") { onEntry { seen.add("first") }; onCondition({ false }) { } }
                    }
                    next = guard.buildStatechart("next") {
                        initial("next")
                        state("next") { onEntry { seen.add("next") } }
                    }
                }
            }
            if (!chooserFirst) shop()
            object : ModelElement(m, "Chooser") {
                override fun beforeReplication() {
                    if (!fail) { if (dispose) guard.dispose() else guard.useStatechart(next) }
                }

                override fun replicationEnded() = check(!fail) { "planned" }
            }
            if (chooserFirst) shop()
            m.numberOfReplications = 1
            m.lengthOfReplication = 5.0
            assertFailsWith<IllegalStateException> { m.simulate() }
            if (m.isRunning) m.endSimulation()
            fail = false
            m.simulate()
            assertEquals(if (dispose) listOf("first") else listOf("first", "next"), seen, "chooser first: $chooserFirst")
        }
    }

    /** The example of the agent guide, "author a statechart". */
    private class Shop(parent: ModelElement) : AgentModel(parent, "Shop") {
        val inspector = PermanentAgent("Inspector")

        init {
            inspector.statechart {
                initial("inspecting")
                state("inspecting") { onTimeout(5.0) { transitionTo("resting") } }
                state("resting") { }
            }
            inspector.autoStartStatechart = false
        }

        override fun initialize() {
            super.initialize()
            inspector.statechart?.scheduleStart(timeUntilStart = 30.0)
        }
    }

    @Test
    @DisplayName("the guide's inspector starts at time 30 in each replication")
    fun theGuidesInspectorStartsLater() {
        val m = Model("Guide", autoCSVReports = false)
        val entered = mutableListOf<Pair<String, Double>>()
        Shop(m).inspector.statechart!!.attachObserver(object : AgentModel.StatechartObserver {
            override fun onStateEntered(stateName: String, time: Double) {
                entered.add(stateName to time)
            }
        })
        m.numberOfReplications = 2
        m.lengthOfReplication = 40.0
        m.simulate()
        val once = listOf("inspecting" to 30.0, "resting" to 35.0)
        assertEquals(once + once, entered)
    }
}
