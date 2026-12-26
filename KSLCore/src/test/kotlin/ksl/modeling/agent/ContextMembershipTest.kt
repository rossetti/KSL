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

import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Each replication starts with the members a context has between runs, in their order. */
class ContextMembershipTest {

    private class Site(parent: ModelElement) : AgentModel(parent, "Site") {
        val context: Context<AgentLike> = Context("site")
        val space: ContinuousProjection<AgentLike> = ContinuousProjection(context, 0.0..10.0, 0.0..10.0)
        fun agent(name: String): Agent = Agent(name)
        val a = agent("A")
        val b = agent("B")
        val c = agent("C")

        init {
            for (x in listOf(a, b, c)) context.add(x)
        }
    }

    private class Setting {
        val m = Model("Membership", autoCSVReports = false)
        val site = Site(m)
        val starts = mutableListOf<List<String>>()
        var during: Site.(replication: Int) -> Unit = {}

        init {
            object : ModelElement(m, "Watcher") {
                override fun initialize() {
                    starts.add(site.context.members.map { it.name })
                    schedule<Nothing>({ site.during(model.currentReplicationNumber) }, 1.0)
                }
            }
            m.numberOfReplications = 2
            m.lengthOfReplication = 5.0
        }

        fun run(): List<List<String>> {
            starts.clear()
            m.simulate()
            return starts.toList()
        }
    }

    private val all = listOf("A", "B", "C")

    @Test
    @DisplayName("a member removed during a replication is back, in its place, in the next one")
    fun aRemovedMemberComesBack() {
        val s = Setting()
        s.during = { context.remove(a); context.add(agent("Visitor")) }
        assertEquals(listOf(all, all), s.run())
        assertEquals(listOf(all, all), s.run())
    }

    @Test
    @DisplayName("a member that left and came back during a replication is in its place in the next one")
    fun theOrderIsRestored() {
        val s = Setting()
        s.during = { context.remove(a); context.add(a) }
        assertEquals(listOf(all, all), s.run())
    }

    @Test
    @DisplayName("a context cleared during a replication has its members back in the next one")
    fun aClearedContextIsRestored() {
        val s = Setting()
        s.during = { context.clear() }
        assertEquals(listOf(all, all), s.run())
    }

    @Test
    @DisplayName("an agent added between runs is a member from then on")
    fun anAgentAddedBetweenRunsStays() {
        val s = Setting()
        s.run()
        s.site.context.add(s.site.agent("D"))
        s.during = { context.remove(b) }
        assertEquals(listOf(all + "D", all + "D"), s.run())
    }

    @Test
    @DisplayName("an agent removed between runs is no longer a member")
    fun anAgentRemovedBetweenRunsIsGone() {
        val s = Setting()
        s.run()
        s.site.context.remove(s.site.b)
        assertEquals(listOf(listOf("A", "C"), listOf("A", "C")), s.run())
        s.site.context.clear()
        assertEquals(listOf(emptyList(), emptyList<String>()), s.run())
    }

    @Test
    @DisplayName("an agent added during a run's last replication is not a member in the next run")
    fun aVisitorOfTheLastReplicationIsGone() {
        val s = Setting()
        s.during = { context.add(agent("Visitor-$it")) }
        s.run()
        assertEquals(listOf(all, all), s.run())
    }

    @Test
    @DisplayName("a member that comes back has no position until the model places it")
    fun aRestoredMemberIsNotPlaced() {
        val s = Setting()
        s.site.space.placeAt(s.site.a, 1.0, 1.0)
        val positions = mutableListOf<Point2D?>()
        s.during = { positions.add(space.positionOf(a)); context.remove(a) }
        s.run()
        assertEquals(listOf(Point2D(1.0, 1.0), null), positions)
    }

    @Test
    @DisplayName("an agent added in each beforeReplication() does not become permanent")
    fun anAgentAddedBeforeAReplicationIsTemporary() {
        val m = Model("BeforeEach", autoCSVReports = false)
        val site = Site(m)
        val sizes = mutableListOf<Int>()
        object : ModelElement(m, "Adder") {
            override fun beforeReplication() = site.context.add(site.agent("Extra"))
            override fun initialize() { sizes.add(site.context.size) }
        }
        m.numberOfReplications = 2
        m.lengthOfReplication = 5.0
        repeat(2) { m.simulate() }
        assertEquals(listOf(4, 4, 4, 4), sizes)
    }

    @Test
    @DisplayName("a movable resource removed between runs is back for the next one, whatever its model")
    fun aResourceRemovedBetweenRunsIsBack() {
        val m = Model("RemovedCart", autoCSVReports = false)
        val first = object : AgentModel(m, "First") {}
        val site = Site(m)
        val cart = MovableAgentResource(first, site.space, Point2D(2.0, 3.0), name = "Cart")
        m.numberOfReplications = 2
        m.lengthOfReplication = 5.0
        m.simulate()
        site.context.remove(cart)
        m.simulate()
        assertEquals(Point2D(2.0, 3.0), cart.position)
    }

    @Test
    @DisplayName("a movable resource created between runs is a member at its initial position, whatever its model")
    fun aResourceCreatedBetweenRunsIsPlaced() {
        val m = Model("Later", autoCSVReports = false)
        val first = object : AgentModel(m, "First") {}
        val site = Site(m)
        m.numberOfReplications = 2
        m.lengthOfReplication = 5.0
        m.simulate()
        val cart = MovableAgentResource(first, site.space, Point2D(2.0, 3.0), name = "Cart")
        m.simulate()
        assertEquals(Point2D(2.0, 3.0), cart.position)
    }
}
