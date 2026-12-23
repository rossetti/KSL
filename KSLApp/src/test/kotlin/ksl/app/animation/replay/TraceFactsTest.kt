package ksl.app.animation.replay

import ksl.animation.AnimationEvent
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The facts of a small clinic run: a triage nurse then a doctor with two rooms, a queue that peaks at three,
 * nothing happening between t = 20 and t = 70, and statistics updating throughout, which are not activity.
 */
class TraceFactsTest {

    private fun queue(t: Double, length: Int) = AnimationEvent.QueueLengthChanged(t, "Doctor:Q", length)
    private fun response(t: Double) = AnimationEvent.ResponseObserved(t, "NumInSystem", 1.0)

    private val events = listOf(
        AnimationEvent.ReplicationStarted(0.0, 1),
        response(0.0),
        AnimationEvent.ResourceStateChanged(2.0, "Nurse", "busy", 1, 1),
        AnimationEvent.SeizeAllocated(2.0, 1L, "Nurse", 1),
        AnimationEvent.SeizeQueued(5.0, 1L, "Doctor", "Doctor:Q", 1),
        queue(5.0, 1), queue(8.0, 3), queue(12.0, 2), queue(15.0, 3),
        AnimationEvent.SeizeAllocated(20.0, 1L, "Doctor", 1),
        AnimationEvent.ResourceStateChanged(20.0, "Doctor", "busy", 1, 2),
        response(40.0), response(60.0),
        queue(70.0, 0),
        AnimationEvent.ReplicationEnded(100.0, 1),
    )

    private val facts = TraceFacts.of(events.asSequence())

    @Test
    fun theRunsSpanAndItsQuietStretch() {
        assertEquals(0.0, facts.start)
        assertEquals(100.0, facts.end)
        assertEquals(1, facts.replications)
        assertEquals(2.0, facts.firstActivity)
        assertEquals(70.0, facts.lastActivity)
        // Statistics updating at 40 and 60 are not activity, so the quiet stretch runs from 20 to 70 and is longer
        // than the 30 at the end of the run.
        assertEquals(TimeSpan(20.0, 70.0), facts.longestQuiet)
    }

    @Test
    fun aQueuesPeakIsWhenItFirstReachedIt() {
        assertEquals(listOf(QueueFact("Doctor:Q", 3, 8.0)), facts.queues)
    }

    @Test
    fun resourcesAreInFlowOrderWithTheirCapacityAndQueue() {
        assertEquals(
            listOf(ResourceFact("Nurse", 1, 0, null), ResourceFact("Doctor", 2, 1, "Doctor:Q")),
            facts.resources
        )
    }

    @Test
    fun aRunWithNothingHappeningHasNoActivity() {
        val idle = TraceFacts.of(sequenceOf(AnimationEvent.ReplicationStarted(0.0, 1), response(10.0)))
        assertEquals(null, idle.firstActivity)
        assertEquals(TimeSpan(0.0, 10.0), idle.longestQuiet)
    }

    @Test
    @org.junit.jupiter.api.DisplayName("A pool's members stated at a replication's start are not activity; a move between pools is")
    fun poolStateIsNotActivity() {
        val facts = TraceFacts.of(
            sequenceOf(
                AnimationEvent.ReplicationStarted(0.0, 1),
                AnimationEvent.PoolMembershipChanged(0.0, "R1", null, "P"),
                AnimationEvent.PoolMembershipChanged(5.0, "R1", "P", "Q"),
                response(10.0)
            )
        )
        assertEquals(5.0, facts.firstActivity)
    }
}
