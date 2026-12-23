package ksl.app.animation.replay

import ksl.animation.AnimationEvent
import ksl.animation.AnimationTraceHeader
import ksl.app.animation.io.AnimationSource
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The replay model reads pool membership and depot definitions from a trace. */
class PoolReplayTest {

    private fun replay(events: List<AnimationEvent>): ReplayModel =
        ReplayModel.build(AnimationSource(layout = null, header = AnimationTraceHeader(), events = events))

    @Test
    @DisplayName("Members follow the membership events, and a depot's definition is read")
    fun membersAndDepots() {
        val r = replay(
            listOf(
                AnimationEvent.ReplicationStarted(0.0, 1),
                AnimationEvent.DepotDefined(0.0, "A", "A:Pool", 2, "A:TakeQ", "A:ReturnQ"),
                AnimationEvent.PoolMembershipChanged(0.0, "R1", null, "A:Pool"),
                AnimationEvent.PoolMembershipChanged(0.0, "R2", null, "A:Pool"),
                AnimationEvent.PoolMembershipChanged(0.0, "R3", null, "P"),
                AnimationEvent.PoolMembershipChanged(1.0, "R1", "A:Pool", "P"),
                AnimationEvent.ReplicationEnded(5.0, 1)
            )
        )
        assertEquals(listOf("R1", "R2"), r.poolMembersAt("A:Pool", 0.5))
        assertEquals(listOf("R2"), r.poolMembersAt("A:Pool", 1.0))
        assertEquals(listOf("R3", "R1"), r.poolMembersAt("P", 2.0))
        assertEquals(listOf("P"), r.poolsOfAt("R1", 2.0))
        assertEquals(setOf("A:Pool", "P"), r.poolNames)
        assertEquals(2, r.depotAt("A", 3.0)?.spaces)
        assertNull(r.depotAt("B", 3.0))
    }

    @Test
    @DisplayName("A replication's start clears the members before its own membership events")
    fun replicationStartClears() {
        val r = replay(
            listOf(
                AnimationEvent.ReplicationStarted(0.0, 1),
                AnimationEvent.PoolMembershipChanged(0.0, "R1", null, "A:Pool"),
                AnimationEvent.PoolMembershipChanged(1.0, "R1", "A:Pool", "P"),
                AnimationEvent.ReplicationStarted(5.0, 2),
                AnimationEvent.PoolMembershipChanged(5.0, "R1", null, "A:Pool")
            )
        )
        assertEquals(listOf("R1"), r.poolMembersAt("P", 4.0))
        assertEquals(emptyList(), r.poolMembersAt("P", 5.0))
        assertEquals(listOf("R1"), r.poolMembersAt("A:Pool", 5.0))
    }
}
