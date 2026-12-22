package ksl.app.animation.replay

import ksl.animation.AnimationEvent
import ksl.animation.AnimationTraceHeader
import ksl.animation.PathPoint
import ksl.app.animation.io.AnimationSource
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** The replay keeps an agent's height between its position samples, and a planned path's heights. */
class ReplayAgentHeightTest {

    private fun replay(events: List<AnimationEvent>): ReplayModel =
        ReplayModel.build(AnimationSource(layout = null, header = AnimationTraceHeader(), events = events))

    @Test
    @DisplayName("Two samples at the same height give a segment at that height")
    fun aLevelFlightKeepsItsHeight() {
        val r = replay(listOf(
            AnimationEvent.AgentRegistered(0.0, "drone", "Drone"),
            AnimationEvent.AgentPositionChanged(0.0, "drone", "air", 0.0, 0.0, 80.0),
            AnimationEvent.AgentPositionChanged(10.0, "drone", "air", 100.0, 0.0, 80.0),
        ))
        val mid = r.agentPositionAt("drone", 5.0)
        assertNotNull(mid)
        assertEquals(50.0, mid.x, 1e-9)
        assertEquals(80.0, mid.z, 1e-9, "the height between the samples")
    }

    @Test
    @DisplayName("A 3D planned path keeps its points' heights")
    fun aPlannedPathKeepsItsHeights() {
        val r = replay(listOf(
            AnimationEvent.PlannedPath(1.0, "drone", listOf(PathPoint(0.0, 0.0, 5.0), PathPoint(10.0, 0.0, 85.0))),
        ))
        assertEquals(listOf(5.0, 85.0), r.plannedPathAt("drone", 2.0)?.map { it.z })
    }
}
