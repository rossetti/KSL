package ksl.modeling.guidedpath

import ksl.modeling.entity.ProcessModel
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A guided transporter removed from the model leaves its pools and its guide path: it is not placed, not
 * allocated and not counted. A loop A to B to C, loads every 5 carried from A to B.
 */
class GuidedPoolMemberRemovalTest {

    private class Shop(parent: ModelElement) : ProcessModel(parent, "Shop") {
        val network: GuidedPathNetwork = GuidedPathNetwork.builder("Loop")
            .link("AB", "A", "B", length = 100.0, zoneLength = 10.0)
            .link("BC", "B", "C", length = 100.0, zoneLength = 10.0)
            .link("CA", "C", "A", length = 100.0, zoneLength = 10.0)
            .build()

        init {
            spatialModel = network
        }

        val system = GuidedPathTransportSystem(this, network, name = "Sys")
        val cart1 = GuidedTransporter(system, TransporterPlacement.At("A"), ConstantRV(10.0), name = "Cart1")
        val cart2 = GuidedTransporter(system, TransporterPlacement.At("C"), ConstantRV(10.0), name = "Cart2")
        val carts = GuidedTransporterPoolWithQ(this, system, listOf(cart1, cart2), name = "Carts")
        var delivered = 0

        private inner class Load : Entity() {
            val ride = process(isDefaultProcess = true) {
                currentLocation = network.requireLocation("A")
                guidedTransport(carts, destination = "B", pickupLocation = "A")
                delivered++
            }
        }

        private fun arrive(e: KSLEvent<Nothing>) {
            activate(Load().ride)
            schedule(::arrive, 5.0)
        }

        override fun initialize() {
            delivered = 0
            schedule(::arrive, 0.0)
        }
    }

    @Test
    fun aTransporterRemovedFromTheModelLeavesItsPoolAndItsGuidePath() {
        val m = Model("GuidedPoolRemoval", autoCSVReports = false)
        val shop = Shop(m)
        m.removeFromModel(shop.cart2)
        m.numberOfReplications = 2
        m.lengthOfReplication = 200.0
        m.simulate()
        assertEquals(listOf("Cart1"), shop.carts.resources.map { it.name })
        assertEquals(listOf("Cart1"), shop.system.transporters.map { it.name })
        assertTrue(shop.delivered > 0)
        assertEquals(1.0, shop.carts.numActiveUnits.acrossReplicationStatistic.average, 1.0e-9)
        assertEquals(
            shop.cart1.numBusyUnits.acrossReplicationStatistic.average,
            shop.carts.numBusyUnits.acrossReplicationStatistic.average, 1.0e-9
        )
    }

    @Test
    fun aGuidedPoolWhoseOnlyMembersWereRemovedCannotRun() {
        val m = Model("GuidedPoolRemovalAll", autoCSVReports = false)
        val shop = Shop(m)
        m.removeFromModel(shop.cart1)
        m.removeFromModel(shop.cart2)
        m.lengthOfReplication = 100.0
        val e = assertThrows<IllegalArgumentException> { m.simulate() }
        assertTrue(e.message!!.contains("no transporters in transporter pool Carts"), e.message)
    }

    @Test
    fun aTransporterAddedToAPoolLeavesItWhenRemovedFromTheModel() {
        val m = Model("GuidedPoolAdded", autoCSVReports = false)
        val shop = Shop(m)
        val extra = GuidedTransporter(shop.system, TransporterPlacement.At("B"), ConstantRV(10.0), name = "Extra")
        shop.carts.addResource(extra)
        assertEquals(listOf("Cart1", "Cart2", "Extra"), shop.carts.resources.map { it.name })
        m.removeFromModel(extra)
        assertEquals(listOf("Cart1", "Cart2"), shop.carts.resources.map { it.name })
        assertEquals(listOf("Cart1", "Cart2"), shop.system.transporters.map { it.name })
    }
}
