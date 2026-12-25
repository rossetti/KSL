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

package ksl.modeling

import ksl.modeling.agent.AgentLike
import ksl.modeling.agent.AgentModel
import ksl.modeling.agent.ContinuousProjection
import ksl.modeling.agent.MovableAgentResource
import ksl.modeling.agent.Point2D
import ksl.modeling.decision.Neutral
import ksl.modeling.decision.PolicyIfc
import ksl.modeling.decision.decisionElement
import ksl.modeling.entity.BehaviorStop
import ksl.modeling.entity.ProcessModel
import ksl.modeling.entity.Resource
import ksl.modeling.entity.Signal
import ksl.modeling.entity.TaskProcessingSystem
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.guidedpath.GuidedPathTransportSystem
import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.guidedpath.GuidedTransporterPoolWithQ
import ksl.modeling.guidedpath.TransporterPlacement
import ksl.modeling.guidedpath.rules.IdleDisposition
import ksl.modeling.spatial.DistancesModel
import ksl.modeling.spatial.MovableResource
import ksl.modeling.spatial.MovePurpose
import ksl.modeling.supplychain.DemandStatusCode
import ksl.modeling.supplychain.ItemType
import ksl.modeling.supplychain.SupplyChainModel
import ksl.modeling.supplychain.inventory.Inventory
import ksl.modeling.variable.TWResponse
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 *  What happens in the simulation is refused until the replication's first event, and accepted from an event at time
 *  zero; what sets the starting state is accepted while the elements are initialized.
 */
class BeforeTheFirstEventTest {

    /** Runs [act] on what [create] makes, in `initialize()` or in an event at time zero, in each of two replications. */
    private fun <T> run(create: (ModelElement) -> T, inEvent: Boolean, act: (T) -> Unit) {
        val m = Model("Early", autoCSVReports = false)
        val made = create(m)
        object : ModelElement(m, "Asker") {
            override fun initialize() {
                if (inEvent) schedule<Nothing>({ act(made) }, 0.0) else act(made)
            }
        }
        m.numberOfReplications = 2
        m.lengthOfReplication = 10.0
        m.simulate()
    }

    /** Checks that [act] is refused in `initialize()`, naming the check, and accepted in an event at time zero. */
    private fun <T> refusedUntilTheFirstEvent(create: (ModelElement) -> T, act: (T) -> Unit) {
        val e = assertThrows<IllegalStateException> { run(create, false, act) }
        assertTrue(e.message!!.contains("Model.hasReplicationStarted"), e.message)
        run(create, true, act)
    }

    private class Moving(parent: ModelElement) : ProcessModel(parent, "Moving") {
        private val space = DistancesModel().also { spatialModel = it }
        private val a = space.Location("A")
        private val b = space.Location("B")
        val mover: MovableResource

        init {
            space.addDistance(a, b, 20.0, symmetric = true)
            mover = MovableResource(this, a, ConstantRV(1.0), "Mover")
        }

        inner class Asker : Entity()

        fun leave() {
            mover.beginTravelTo(b, MovePurpose.entries.first(), Asker())
        }
    }

    @Test
    fun aMoverIsCommandedOnlyDuringEvents() {
        refusedUntilTheFirstEvent({ Moving(it) }) { it.leave() }
        refusedUntilTheFirstEvent({ Moving(it) }) { it.mover.halt() }
        refusedUntilTheFirstEvent({ Moving(it) }) { it.mover.resumeHalted() }
    }

    private class Floor(parent: ModelElement) : AgentModel(parent, "Floor") {
        inner class Walker : Entity()

        private val yard: ContinuousProjection<AgentLike> = ContinuousProjection(Context("Yard"), 0.0..100.0, 0.0..10.0)
        val cart = MovableAgentResource(this, yard, Point2D(0.0, 5.0), name = "Cart")
        fun leave() {
            cart.beginTravelTo(cart.plane.location(100.0, 5.0), MovePurpose.entries.first(), Walker())
        }
    }

    @Test
    fun aMovableAgentResourceIsCommandedOnlyDuringEvents() {
        refusedUntilTheFirstEvent({ Floor(it) }) { it.leave() }
        refusedUntilTheFirstEvent({ Floor(it) }) { it.cart.halt() }
        refusedUntilTheFirstEvent({ Floor(it) }) { it.cart.resumeHalted() }
    }

    private class Aisle(parent: ModelElement) : ModelElement(parent, "Aisle") {
        private val network: GuidedPathNetwork = GuidedPathNetwork.builder("Net")
            .link("L1", "A", "B", length = 48.0, zoneLength = 12.0)
            .build()
        val system = GuidedPathTransportSystem(this, network, name = "Sys")
        val cart = GuidedTransporter(system, TransporterPlacement.At("A"), ConstantRV(12.0), 1, name = "Cart")
    }

    @Test
    fun aGuidedTransporterIsCommandedOnlyDuringEvents() {
        refusedUntilTheFirstEvent({ Aisle(it) }) { it.cart.sendTo("B") }
        refusedUntilTheFirstEvent({ Aisle(it) }) { it.system.resumeHaltedTransporter(it.cart) }
    }

    private class Stock(parent: ModelElement) : ModelElement(parent, "Stock") {
        private val chain = SupplyChainModel(this)
        private val item = ItemType(chain, name = "Item")
        private val inventory = Inventory.createReorderPointReorderQuantityInventory(
            parent = chain, itemType = item, reorderPoint = 2, reorderQty = 5, initialOnHand = 5, name = "Inventory"
        )

        fun demand() {
            val d = chain.createDemand(item, 1)
            d.sent()
            inventory.receive(d)
        }

        fun fill() {
            val d = chain.createDemand(item, 1)
            d.sent()
            d.setStatus(DemandStatusCode.ImmediateFill)
            d.receive(inventory)
            inventory.fillDemand(d)
        }
    }

    @Test
    fun anInventoryReceivesAndFillsADemandOnlyDuringEvents() {
        refusedUntilTheFirstEvent({ Stock(it) }) { it.demand() }
        refusedUntilTheFirstEvent({ Stock(it) }) { it.fill() }
    }

    private class Shop(parent: ModelElement) : ModelElement(parent, "Shop") {
        private val chain = SupplyChainModel(this)
        private val item = ItemType(chain, name = "Item")
        private val supplier = Inventory.createReorderPointReorderQuantityInventory(
            parent = chain, itemType = item, reorderPoint = 0, reorderQty = 1, initialOnHand = 1000, name = "Supplier"
        )
        val inventory = Inventory.createReorderPointReorderQuantityInventory(
            parent = chain, itemType = item, reorderPoint = 2, reorderQty = 5, initialOnHand = 5, name = "Inventory"
        ).also { it.demandFiller = supplier }
        val ordered = mutableListOf<Double>()

        override fun replicationEnded() {
            ordered.add(inventory.onHandResponse.value + inventory.onOrderResponse.value)
        }
    }

    @Test
    fun aPolicyChangedDuringInitializationOrdersAtTimeZero() {
        // on hand 5 with the reorder point raised to 6: one order of 5 at time zero, either way
        for (inEvent in listOf(false, true)) {
            lateinit var shop: Shop
            run({ Shop(it).also { s -> shop = s } }, inEvent) { it.inventory.setInventoryPolicyParameters(doubleArrayOf(6.0, 5.0)) }
            assertEquals(listOf(10.0, 10.0), shop.ordered, "in an event: $inEvent")
        }
    }

    private class Yard(parent: ModelElement) : ModelElement(parent, "Yard") {
        private val network: GuidedPathNetwork = GuidedPathNetwork.builder("Net")
            .link("L1", "A", "B", length = 48.0, zoneLength = 12.0)
            .build()
        private val system = GuidedPathTransportSystem(this, network, name = "Sys")
        val cart = GuidedTransporter(system, TransporterPlacement.At("A"), ConstantRV(12.0), 1, name = "Cart")
        val ends = mutableListOf<String>()

        init {
            GuidedTransporterPoolWithQ(
                this, system, listOf(cart), idleDispositionRule = { IdleDisposition.MoveTo("B") }, name = "Pool"
            )
        }

        override fun replicationEnded() {
            ends.add(cart.currentLocation.name)
        }
    }

    @Test
    fun aTransporterPutBackInServiceDuringInitializationIsSentByItsIdleRule() {
        for (inEvent in listOf(false, true)) {
            lateinit var yard: Yard
            run({ Yard(it).also { y -> yard = y } }, inEvent) {
                it.cart.fail()
                it.cart.repair()
            }
            assertEquals(listOf("B", "B"), yard.ends, "in an event: $inEvent")
        }
    }

    private class Crew(parent: ModelElement) : TaskProcessingSystem(parent, "Crew") {
        val worker = TaskProcessor(this, name = "Worker")
        val dispatcher = TaskDispatcher(this, "Dispatcher").also { it.register(worker) }
        fun send() = worker.receive(WorkTask(1.0))
        fun dispatch() = dispatcher.receive(WorkTask(1.0))
    }

    @Test
    fun aTaskIsReceivedOnlyDuringEvents() {
        refusedUntilTheFirstEvent({ Crew(it) }) { it.send() }
        refusedUntilTheFirstEvent({ Crew(it) }) { it.dispatch() }
    }

    private class Reviewed(parent: ModelElement) : ModelElement(parent, "Reviewed") {
        private val level = TWResponse(this, "Level")
        private var setting = 0.0
        val review = decisionElement("Review") {
            observe(level)
            lever(this@Reviewed, 0.0..10.0, neutral = Neutral.Current { setting }, alias = "Setting") { setting = it }
            policy = PolicyIfc { _, _ -> doubleArrayOf(1.0) }
        }
    }

    @Test
    fun aDecisionIsTakenOnlyDuringEvents() {
        refusedUntilTheFirstEvent({ Reviewed(it) }) { it.review.decide("start") }
        refusedUntilTheFirstEvent({ Reviewed(it) }) { it.review.requestDecision("start") }
    }

    @Test
    fun aSignalIsSentOnlyDuringEvents() {
        val sends = listOf<(Signal) -> Unit>(
            { it.signalAll() }, { it.signalFirst() }, { it.signalLast() }, { it.signal(0) }, { it.signal(0..1) },
            { it.signal(emptyList()) }, { s -> s.signal({ _: ProcessModel.Entity -> true }) }
        )
        for (send in sends) refusedUntilTheFirstEvent({ Signal(it, "Go") }, send)
    }

    @Test
    fun aBehaviorIsStartedAndStoppedOnlyDuringEvents() {
        fun idler(parent: ModelElement, starts: Boolean) = Resource(parent, "Idler").also { r ->
            r.behavior { delay(1.0) }
            r.behaviorActiveAtStart = starts
        }
        refusedUntilTheFirstEvent({ idler(it, false) }) { it.startBehavior() }
        refusedUntilTheFirstEvent({ idler(it, true) }) { it.stopBehavior(BehaviorStop.NOW) }
    }

    @Test
    fun aStartingStateIsSetDuringInitialization() {
        run({ Resource(it, "R", 1) }, false) { it.fail() }
        run({ Resource(it, "R", 1) }, false) { it.goOffShift() }
        run({ TWResponse(it, "Level") }, false) { it.value = 3.0 }
    }

    @Test
    fun aReplicationHasStartedFromItsFirstEventUntilItsLastActions() {
        val m = Model("Phases", autoCSVReports = false)
        val seen = mutableListOf<Pair<String, Boolean>>()
        object : ModelElement(m, "Watcher") {
            private fun note(phase: String) {
                assertTrue(model.isRunning)
                seen.add(phase to model.hasReplicationStarted)
            }

            override fun beforeReplication() = note("beforeReplication")
            override fun initialize() {
                note("initialize")
                schedule<Nothing>({ note("event") }, 0.0)
            }

            override fun registerConditionalActions() = note("registerConditionalActions")
            override fun replicationEnded() = note("replicationEnded")
            override fun afterReplication() = note("afterReplication")
        }
        assertFalse(m.hasReplicationStarted)
        m.numberOfReplications = 2
        m.lengthOfReplication = 10.0
        m.simulate()
        val one = listOf(
            "beforeReplication" to false, "initialize" to false, "registerConditionalActions" to false,
            "event" to true, "replicationEnded" to true, "afterReplication" to true
        )
        assertEquals(one + one, seen)
        assertFalse(m.hasReplicationStarted)
    }

    @Test
    fun aRunThatFailsLeavesNoReplicationStarted() {
        val m = Model("Fails", autoCSVReports = false)
        object : ModelElement(m, "Breaker") {
            override fun initialize() {
                schedule<Nothing>({ error("on purpose") }, 1.0)
            }
        }
        m.numberOfReplications = 1
        m.lengthOfReplication = 10.0
        assertThrows<Exception> { m.simulate() }
        assertFalse(m.hasReplicationStarted)
    }
}
