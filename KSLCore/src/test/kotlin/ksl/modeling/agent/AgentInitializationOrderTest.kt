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
import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 *  What an element does to an agent, or to a context, in its `initialize()` has the same effect whichever of the two is
 *  initialized first, and lasts only for the replication.
 */
class AgentInitializationOrderTest {

    private class Yard(parent: ModelElement) : AgentModel(parent, "Yard") {
        val context: Context<AgentLike> = Context("movers")
        val space: ContinuousProjection<AgentLike> = ContinuousProjection(context, 0.0..100.0, 0.0..100.0)
        val cart = MovableAgentResource(this, space, Point2D(1.0, 1.0), name = "Cart")
        val crane = AgentResource(this, "Crane")
        val guard = PermanentAgent("Guard")
        val clerk = Agent("Clerk")
        val members: List<String> get() = context.members.map { it.name }
        fun visitor(name: String): Agent = Agent(name)
        fun alternative(agent: Agent, heard: () -> Unit): Statechart = agent.buildStatechart("alternative") {
            initial("listening")
            state("listening") { onMessage<AgentMessage.Inform<String>> { heard() } }
        }
        fun send(to: AgentLike, text: String) = to.mailbox.deliver(AgentMessage.Inform(guard, text))
        fun sendLater(to: AgentLike, text: String) { schedule<Nothing>({ send(to, text) }, 1.0) }
    }

    /**
     *  What [read] gives at the end of each of three replications, when an element initialized before the yard, or after
     *  it, does [ask] to it in `initialize()` of the first and third replications.
     */
    private fun <T> results(
        askedFirst: Boolean, setUp: (Yard) -> Unit, ask: ModelElement.(Yard) -> Unit, read: (Yard) -> T
    ): List<T> {
        val m = Model("AgentOrder$askedFirst", autoCSVReports = false)
        val all = mutableListOf<T>()
        lateinit var yard: Yard
        if (!askedFirst) yard = Yard(m)
        object : ModelElement(m, "Asker") {
            override fun initialize() {
                if (model.currentReplicationNumber != 2) ask(yard)
            }
        }
        if (askedFirst) yard = Yard(m)
        setUp(yard)
        object : ModelElement(m, "Reader") {
            override fun replicationEnded() {
                all.add(read(yard))
            }
        }
        m.numberOfReplications = 3
        m.lengthOfReplication = 10.0
        m.simulate()
        return all
    }

    private fun <T> check(
        expected: T, untouched: T, setUp: (Yard) -> Unit = {}, ask: ModelElement.(Yard) -> Unit, read: (Yard) -> T
    ) {
        for (askedFirst in listOf(false, true)) {
            assertEquals(
                listOf(expected, untouched, expected), results(askedFirst, setUp, ask, read), "asked first: $askedFirst"
            )
        }
    }

    @Test
    @DisplayName("a movable agent resource stays where another element places it at time zero")
    fun aPlacedResourceStaysWhereItIsPut() =
        check(Point2D(50.0, 50.0), Point2D(1.0, 1.0), ask = { it.cart.placeAt(Point2D(50.0, 50.0)) }, read = { it.cart.position })

    @Test
    @DisplayName("a message sent at time zero waits in the mailbox of each kind of agent")
    fun aMessageSentAtTimeZeroWaits() =
        check(
            listOf(1, 1, 1), listOf(0, 0, 0),
            ask = { for (a in listOf(it.crane, it.guard, it.clerk)) it.send(a, "hello") },
            read = { y -> listOf(y.crane, y.guard, y.clerk).map { it.mailbox.size } }
        )

    @Test
    @DisplayName("an agent added to a context at time zero is a member for that replication only")
    fun anAgentAddedAtTimeZeroIsAMemberForTheReplication() =
        check(
            listOf("Cart", "Visitor"), listOf("Cart"),
            ask = { it.context.add(it.visitor("Visitor")) }, read = { it.members }
        )

    @Test
    @DisplayName("a statechart another element selects at time zero hears the agent's messages")
    fun aStatechartSelectedAtTimeZeroHearsMessages() {
        var heard = 0
        check(
            1, 0,
            ask = { y ->
                y.clerk.useStatechart(y.alternative(y.clerk) { heard++ })
                y.sendLater(y.clerk, "go")
            },
            read = { y ->
                y.clerk.stopStatechart()
                y.clerk.useStatechart(null)
                heard.also { heard = 0 }
            }
        )
    }

    @Test
    @DisplayName("conversation ids given at time zero are not given again")
    fun conversationIdsAreNotRepeated() {
        var early: String? = null
        check(
            true, true, ask = { early = it.nextConversationId() },
            read = { y -> (early != y.nextConversationId()).also { early = null } }
        )
    }

    @Test
    @DisplayName("a message sent on entering a first state reaches an agent whose statechart starts later")
    fun aMessageFromAnInitialStateIsHeard() {
        for (senderFirst in listOf(true, false)) {
            val m = Model("Entry$senderFirst", autoCSVReports = false)
            var heard = 0
            object : AgentModel(m, "Shop") {
                init {
                    lateinit var receiver: PermanentAgent
                    fun sender() = PermanentAgent("Sender").also { s ->
                        s.statechart {
                            initial("starting")
                            state("starting") { onEntry { receiver.mailbox.deliver(AgentMessage.Inform(s, "hello")) } }
                        }
                    }
                    fun receiver() = PermanentAgent("Receiver").also { r ->
                        r.statechart {
                            initial("waiting")
                            state("waiting") { onMessage<AgentMessage.Inform<String>> { heard++ } }
                        }
                    }
                    if (senderFirst) sender()
                    receiver = receiver()
                    if (!senderFirst) sender()
                }
            }
            m.numberOfReplications = 3
            m.lengthOfReplication = 10.0
            m.simulate()
            assertEquals(3, heard, "sender first: $senderFirst")
        }
    }

    @Test
    @DisplayName("a message counted after an agent's statistics are recorded is not counted in the next replication")
    fun countsDoNotCarryOver() {
        val m = Model("Counts", autoCSVReports = false)
        val yard = Yard(m)
        val performance = yard.guard.collectPerformance()
        val received = mutableListOf<Double>()
        object : ModelElement(m, "Late") {
            override fun replicationEnded() {
                received.add(performance.numMessagesReceivedResponse.value)
                yard.send(yard.guard, "closing")
            }
        }
        m.numberOfReplications = 3
        m.lengthOfReplication = 10.0
        m.simulate()
        assertEquals(listOf(0.0, 0.0, 0.0), received)
    }

    @Test
    @DisplayName("the trace tells of a replication's reset once the replication is being initialized")
    fun theTraceStartsEachReplicationAfresh() {
        val m = Model("Trace", autoCSVReports = false)
        val events = mutableListOf<AnimationEvent>()
        lateinit var yard: Yard
        object : ModelElement(m, "Arrivals") {
            override fun initialize() {
                for (name in listOf("Visitor", "Visitor-${model.currentReplicationNumber}")) {
                    yard.context.add(yard.visitor(name).also { yard.space.placeAt(it, 5.0, 5.0) })
                }
            }
        }
        yard = Yard(m)
        m.animationSink = object : AnimationSink {
            override val isActive: Boolean get() = true
            override fun emit(event: AnimationEvent) { events.add(event) }
        }
        val starts = mutableListOf<Int>()
        object : ModelElement(m, "Marker") {
            override fun beforeReplication() { starts.add(events.size) }
        }
        m.numberOfReplications = 2
        m.lengthOfReplication = 10.0
        m.simulate()
        val removals = events.withIndex().filter { it.value is AnimationEvent.AgentRemoved }
        assertEquals(listOf("Visitor-1"), removals.map { (it.value as AnimationEvent.AgentRemoved).agentName })
        assertTrue(removals[0].index >= starts[1], "nothing is told before the replication is being initialized")
        val positions = events.withIndex().filter { (it.value as? AnimationEvent.AgentPositionChanged)?.agentName == "Cart" }
        assertEquals(2, positions.size)
        assertTrue(positions[1].index >= starts[1], "the position is told of once the replication is being initialized")
    }
}
