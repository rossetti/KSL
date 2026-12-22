package ksl.app.animation.replay

import ksl.animation.AnimationEvent
import ksl.animation.AnimationTraceHeader
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.layout.AnimationLayout
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.LocationLayoutElement
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Entities and movers at rest are drawn from their completed moves, as at a capture window's start. */
class ReplayRestingEntitiesTest {

    private fun replay(events: List<AnimationEvent>, layout: AnimationLayout? = null): ReplayModel =
        ReplayModel.build(AnimationSource(layout = layout, header = AnimationTraceHeader(), events = events))

    private val dockLayout = AnimationLayout(locations = listOf(LocationLayoutElement("Dock", LayoutPoint(5.0, 6.0))))

    private fun assertAt(x: Double, y: Double, p: ksl.app.animation.replay.WorldPoint?, what: String) {
        assertNotNull(p, "$what is drawn")
        assertEquals(x, p.x, 1e-9, "$what x")
        assertEquals(y, p.y, 1e-9, "$what y")
    }

    @Test
    @DisplayName("At a window's start, an entity and a mover at rest with coordinates are drawn where they rest")
    fun restingWithCoordinates() {
        val r = replay(listOf(
            AnimationEvent.EntityCreated(50.0, 1, "Part"),
            AnimationEvent.MoveCompleted(50.0, 1, 3.0, 4.0),
            AnimationEvent.SpatialElementMoveCompleted(50.0, "Cart", 7.0, 8.0),
        ))
        assertAt(3.0, 4.0, r.entityPositionAt(1, 60.0), "the entity")
        assertAt(7.0, 8.0, r.spatialElementPositionAt("Cart", 60.0), "the mover")
    }

    @Test
    @DisplayName("At a window's start, an entity and a mover at a named location without coordinates are drawn at its layout position")
    fun restingByName() {
        val r = replay(listOf(
            AnimationEvent.EntityCreated(50.0, 1, "Part"),
            AnimationEvent.MoveCompleted(50.0, 1, Double.NaN, Double.NaN, Double.NaN, toLocationName = "Dock"),
            AnimationEvent.SpatialElementMoveCompleted(50.0, "Cart", Double.NaN, Double.NaN, Double.NaN, toLocationName = "Dock"),
        ), dockLayout)
        assertAt(5.0, 6.0, r.entityPositionAt(1, 60.0), "the entity")
        assertAt(5.0, 6.0, r.spatialElementPositionAt("Cart", 60.0), "the mover")
    }

    @Test
    @DisplayName("After a move to a location moved in the layout, an entity rests at the moved position, with or without the name")
    fun restsAtTheMovedLocation() {
        for (name in listOf("Dock", null)) {
            val r = replay(listOf(
                AnimationEvent.EntityCreated(0.0, 1, "Part"),
                AnimationEvent.MoveStarted(0.0, 1, 0.0, 0.0, 10.0, 0.0, 1.0, 10.0, 10.0, toLocationName = "Dock"),
                AnimationEvent.MoveCompleted(10.0, 1, 10.0, 0.0, toLocationName = name),
            ), dockLayout)
            assertAt(5.0, 6.0, r.entityPositionAt(1, 20.0), "the entity (completed move named $name)")
        }
    }

    @Test
    @DisplayName("A halted move rests where it stopped, not at the destination it was heading for")
    fun haltedMoveRestsWhereItStopped() {
        val r = replay(listOf(
            AnimationEvent.SpatialElementMoved(0.0, "Cart", 0.0, 0.0, 0.0, 100.0, 0.0, 0.0, 10.0, 10.0, 10.0, toLocationName = "Far"),
            AnimationEvent.SpatialElementMoveCompleted(4.0, "Cart", 40.0, 0.0),
        ))
        assertAt(40.0, 0.0, r.spatialElementPositionAt("Cart", 8.0), "the halted mover")
        assertAt(40.0, 0.0, r.spatialElementPositionAt("Cart", 20.0), "the halted mover later")
    }

    @Test
    @DisplayName("A halt on a leg whose end the layout moved rests where the drawn move had brought the mover")
    fun haltRestsOnTheDrawnLeg() {
        val layout = AnimationLayout(locations = listOf(LocationLayoutElement("Far", LayoutPoint(200.0, 0.0))))
        val r = replay(listOf(
            AnimationEvent.SpatialElementMoved(0.0, "Cart", 0.0, 0.0, 0.0, 100.0, 0.0, 0.0, 10.0, 10.0, 10.0, toLocationName = "Far"),
            AnimationEvent.SpatialElementMoveCompleted(4.0, "Cart", 40.0, 0.0),
        ), layout)
        assertAt(80.0, 0.0, r.spatialElementPositionAt("Cart", 4.0), "the mover at the halt")
        assertAt(80.0, 0.0, r.spatialElementPositionAt("Cart", 20.0), "the mover after the halt")
    }

    @Test
    @DisplayName("A completed move with no position adds no track")
    fun aRestWithoutAPositionAddsNoTrack() {
        val r = replay(listOf(AnimationEvent.SpatialElementMoveCompleted(1.0, "Cart", Double.NaN, Double.NaN, Double.NaN)))
        assertTrue("Cart" !in r.spatialElementNames)
    }

    @Test
    @DisplayName("The location centroids list a location named by a completed move, and no point a halt stopped at")
    fun centroidsFromCompletedMoves() {
        val acc = LocationCentroids()
        acc.accept(AnimationEvent.MoveCompleted(50.0, 1, 3.0, 4.0, toLocationName = "Dock"))
        acc.accept(AnimationEvent.SpatialElementMoveCompleted(50.0, "Cart", 40.0, 0.0))
        val summary = acc.result()
        assertEquals(setOf("Dock"), summary.names)
        assertEquals(LayoutPoint(3.0, 4.0), summary.centroids["Dock"])
        assertTrue(summary.names.none { it.startsWith("ID_") })
    }
}
