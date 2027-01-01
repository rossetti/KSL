/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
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


package ksl.app.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionLifecycleTest {

    /** Events are strings; those starting with "end:" end the work, and the result is the event's remainder. */
    private object TestKind : LifecycleKind<String, String, String> {
        override fun isTerminal(event: String) = event.startsWith("end:")
        override fun matches(result: String, terminal: String) = terminal == "end:$result"
        override fun cancelled(id: String, reason: String) = "cancelled $reason" to "end:cancelled $reason"
        override fun failed(id: String, error: String) = "failed $error" to "end:failed $error"
        override fun failureOf(cause: Throwable?) = cause?.message ?: "no result"
    }

    private fun lifecycle(replay: Int = 8, extra: Int = 8) = SessionLifecycle("w", TestKind, replay, extra)

    private fun <T> settled(result: kotlinx.coroutines.Deferred<T>): T = runBlocking { withTimeout(5_000) { result.await() } }

    @Test
    @DisplayName("the first ending wins and the work has one terminal event")
    fun firstEndingWins() {
        val l = lifecycle()
        assertTrue(l.tryStart())
        assertTrue(l.emitProgress("p1"))
        assertTrue(l.complete("done", "end:done"))
        assertFalse(l.completeCancelled("late"))
        assertFalse(l.completeFailed("late"))
        assertEquals(listOf("p1", "end:done"), l.events.replayCache)
        assertEquals("done", settled(l.result))
        assertFalse(l.isActive)
    }

    @Test
    @DisplayName("no progress event follows the terminal event")
    fun noProgressAfterTheEnd() {
        val l = lifecycle()
        l.completeCancelled("stop")
        assertFalse(l.emitProgress("p"))
        assertEquals(listOf("end:cancelled stop"), l.events.replayCache)
    }

    @Test
    @DisplayName("raced against an ending, no progress event follows the terminal event")
    fun noProgressAfterTheEndUnderARace() {
        repeat(2_000) {
            val l = lifecycle(replay = 64, extra = 0)
            l.tryStart()
            val start = CountDownLatch(1)
            val emitter = Thread { start.await(); repeat(40) { l.emitProgress("p") } }
            val ender = Thread { start.await(); l.completeCancelled("stop") }
            emitter.start(); ender.start(); start.countDown(); emitter.join(); ender.join()
            assertEquals("end:cancelled stop", l.events.replayCache.last())
        }
    }

    @Test
    @DisplayName("the terminal event is emitted before the result settles")
    fun terminalEventBeforeResult() {
        val l = lifecycle()
        var lastEventWhenSettled: String? = null
        l.result.invokeOnCompletion { lastEventWhenSettled = l.events.replayCache.lastOrNull() }
        l.complete("done", "end:done")
        assertEquals("end:done", lastEventWhenSettled)
    }

    @Test
    @DisplayName("a result that does not go with its terminal event is refused, and the work goes on")
    fun mismatchedEndingIsRefused() {
        val l = lifecycle()
        assertThrows<IllegalArgumentException> { l.complete("done", "end:other") }
        assertThrows<IllegalArgumentException> { l.complete("done", "not an ending") }
        assertThrows<IllegalArgumentException> { l.emitProgress("end:done") }
        assertTrue(l.isActive)
        assertTrue(l.complete("done", "end:done"))
    }

    @Test
    @DisplayName("an ending before the worker claims the work stops the worker from starting")
    fun endingBeforeStart() {
        val l = lifecycle()
        l.completeCancelled("early")
        assertFalse(l.tryStart())
    }

    @Test
    @DisplayName("cancelling settles the result, then runs the cancel hook, then cancels the job")
    fun cancellationSettlesFirst() {
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val l = lifecycle()
            val order = mutableListOf<String>()
            val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { l.tryStart(); awaitCancellation() }
            val handle = SessionHandleImpl(l, job) { reason ->
                order += "hook $reason, result settled ${l.result.isCompleted}, job active ${job.isActive}"
            }
            handle.cancel("stop")
            assertTrue(handle.result.isCompleted, "the result is settled when cancel returns")
            assertEquals("cancelled stop", settled(handle.result))
            assertEquals(listOf("hook stop, result settled true, job active true"), order)
            runBlocking { withTimeout(5_000) { job.join() } }
            assertTrue(job.isCancelled)
            handle.cancel("again")
            assertEquals(1, order.size, "a second cancel does nothing")
        } finally {
            scope.cancel()
        }
    }

    @Test
    @DisplayName("a job cancelled before its body starts ends the work cancelled")
    fun jobCancelledBeforeItsBodyStarts() {
        val scope = CoroutineScope(Job()).also { it.cancel() }
        val l = lifecycle()
        val job = scope.launch { l.tryStart(); l.complete("done", "end:done") }
        SessionHandleImpl(l, job)
        assertTrue(settled(l.result).startsWith("cancelled"), "result: ${settled(l.result)}")
    }

    @Test
    @DisplayName("a job that fails, or ends without a result, ends the work failed")
    fun jobEndingWithoutAResult() {
        val failing = lifecycle()
        val failingJob = Job().also { it.completeExceptionally(IllegalStateException("boom")) }
        failing.attachJobFallback(failingJob)
        assertEquals("failed boom", settled(failing.result))

        val silent = lifecycle()
        silent.attachJobFallback(finishedJob())
        assertEquals("failed no result", settled(silent.result))
    }

    @Test
    @DisplayName("an emit never waits for a slow subscriber; the oldest buffered event is dropped")
    fun eventsAreNeverBlocked() {
        val l = lifecycle(replay = 2, extra = 1)
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val subscribed = CountDownLatch(1)
            scope.launch { l.events.collect { subscribed.countDown(); awaitCancellation() } }
            l.emitProgress("p0")
            subscribed.await()
            repeat(10) { assertTrue(l.emitProgress("p${it + 1}")) }
            assertTrue(l.complete("done", "end:done"))
            assertEquals(listOf("p10", "end:done"), l.events.replayCache)
        } finally {
            scope.cancel()
        }
    }

    @Test
    @DisplayName("a settled lifecycle has already ended, with its result and terminal event")
    fun settledLifecycleHasEnded() {
        val l = settledLifecycle("w", TestKind, "failed x", "end:failed x")
        assertFalse(l.isActive)
        assertEquals(listOf("end:failed x"), l.events.replayCache)
        assertEquals("failed x", settled(l.result))
    }
}
