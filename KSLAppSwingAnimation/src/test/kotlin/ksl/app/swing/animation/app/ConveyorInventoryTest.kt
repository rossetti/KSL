package ksl.app.swing.animation.app

import ksl.animation.ElementKind
import ksl.animation.animationInventory
import ksl.app.animation.layout.scaffoldLayout
import ksl.examples.general.animationbundle.Example08ConveyorTandem
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The inventory exposes each conveyor's structure pre-run (cell size, accumulating, and its
 * ordered, chained entry→exit segments) so the editor can route the belt against the locations it connects.
 */
class ConveyorInventoryTest {

    @Test
    fun `conveyor inventory carries cell size and chained segments`() {
        val inv = Example08ConveyorTandem.buildModel().animationInventory()
        val info = inv.conveyorInfos.firstOrNull { it.name == "Conveyor" }
        assertNotNull(info, "the conveyor's structure is in the inventory: ${inv.conveyorInfos.map { it.name }}")
        assertTrue(info.cellSize > 0, "cell size read from the built conveyor")
        assertTrue(info.segments.isNotEmpty(), "at least one chained segment")
        info.segments.forEach {
            assertTrue(it.entryLocation.isNotEmpty() && it.exitLocation.isNotEmpty(), "segment names its anchors")
            assertTrue(it.lengthCells >= 2, "each segment has >= 2 cells, got ${it.lengthCells}")
        }
        // Chained: each segment's exit is the next segment's entry.
        info.segments.zipWithNext().forEach { (a, b) ->
            assertTrue(a.exitLocation == b.entryLocation, "segments chain: ${a.exitLocation} -> ${b.entryLocation}")
        }
    }

    @Test
    @DisplayName("conveyor internal queues are not auto-placed but stay editor-placeable")
    fun conveyorInternalQueuesStayEditorPlaceable() {
        val m = Example08ConveyorTandem.buildModel()
        val suffixes = listOf(":ExitingHoldQ", ":RidingHoldQ", ":AccessingHoldQ", ":AccessQ")
        // Opt-in preserved: the conveyor's hold/access queues are still classified as placeable QUEUEs.
        val queueNames = m.animationInventory().namesOf(ElementKind.QUEUE)
        assertTrue(queueNames.any { qn -> suffixes.any { qn.endsWith(it) } },
            "conveyor queues remain editor-placeable: $queueNames")
        // But the scaffold does NOT auto-place them (they animate as part of the belt).
        val scaffold = m.scaffoldLayout()
        assertTrue(scaffold.queues.none { q -> suffixes.any { q.queueName.endsWith(it) } },
            "no conveyor internal queue auto-placed: ${scaffold.queues.map { it.queueName }}")
    }

    @Test
    @DisplayName("scaffold places the conveyor's chained anchor locations so the belt renders pre-run")
    fun scaffoldPlacesConveyorAnchorLocations() {
        val m = Example08ConveyorTandem.buildModel()
        val anchors = m.animationInventory().conveyorInfos
            .flatMap { it.segments.flatMap { s -> listOf(s.entryLocation, s.exitLocation) } }.toSet()
        assertTrue(anchors.isNotEmpty(), "the conveyor exposes entry/exit anchors")
        // The pre-run scaffold must place every anchor (with a position) so the synthesized belt geometry resolves.
        val placed = m.scaffoldLayout().locations.filter { it.position != null }.map { it.locationName }.toSet()
        assertTrue(placed.containsAll(anchors), "scaffold places all conveyor anchors: placed=$placed anchors=$anchors")
    }
}
