package ksl.app.swing.animation.app

import ksl.animation.ElementKind
import ksl.animation.animationInventory
import ksl.examples.general.animationbundle.Example07StationTandem
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Network boundary ports — a source ("Arrivals") and sink ("Exit") — extend ModelElement (not Station) and
 * implement NetworkIngress/NetworkEgress. The station inventory classifies them as placeable stations, so the
 * layout editor offers them for placement, as the hand-authored layouts draw them.
 */
class SourceSinkInventoryTest {

    @Test
    fun `source and sink stations appear in the station inventory`() {
        val inv = Example07StationTandem.buildModel().animationInventory()
        val stations = inv.namesOf(ElementKind.STATION)
        // The processing stations and the source and sink are all listed.
        assertTrue(stations.any { it.endsWith("Station1") }, "processing station listed: $stations")
        assertTrue(stations.any { it.endsWith("Arrivals") }, "source station listed: $stations")
        assertTrue(stations.any { it.endsWith("Exit") }, "sink station listed: $stations")
    }
}
