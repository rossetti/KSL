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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.runBlocking

/**
 * A submitted piece of work (a run, a fit, a MODA study) as its caller sees it: its events, its result, and a way to
 * stop it. Each capability's handle extends this with its own event and result types and its own name for [id].
 */
interface SessionHandle<out E, out R> {

    /** This work's identifier. */
    val id: String

    /**
     * The work's events, ending with exactly one terminal event. The flow replays a bounded recent history and is
     * never closed; it stops emitting after the terminal event.
     */
    val events: SharedFlow<E>

    /** The work's result, which settles once, after the terminal event is emitted, and never throws from `await`. */
    val result: Deferred<R>

    /**
     * Stops the work. The result settles as cancelled at once, before the work itself sees the cancellation. Calling
     * it again, or after the work has ended, has no effect.
     */
    fun cancel(reason: String = DEFAULT_CANCEL_REASON)

    /**
     * Waits for [result] and returns it, for callers that are not themselves suspending, such as a `main` function.
     * It blocks its thread with `runBlocking`: do not call it from a coroutine on the dispatcher the work runs on,
     * which can deadlock, or from a UI thread, which freezes the UI; observe [result] or [events] there instead.
     */
    fun awaitResultBlocking(): R = runBlocking { result.await() }

    companion object {
        /** The reason given when [SessionHandle.cancel] is called without one. */
        const val DEFAULT_CANCEL_REASON: String = "Cancelled by user"
    }
}

/**
 * What differs between the capabilities that share [SessionLifecycle]: which events end the work, which result goes
 * with which ending, and how a cancelled or failed ending is built.
 *
 * @param E the event type
 * @param R the result type
 * @param F the failure type a worker completes with
 */
internal interface LifecycleKind<E, R, F> {

    /** True for an event that ends the work. */
    fun isTerminal(event: E): Boolean

    /** True when [result] is the result that goes with the terminal event [terminal]. */
    fun matches(result: R, terminal: E): Boolean

    /** The result and terminal event of work with [id] cancelled for [reason]. */
    fun cancelled(id: String, reason: String): Pair<R, E>

    /** The result and terminal event of work with [id] that failed with [error]. */
    fun failed(id: String, error: F): Pair<R, E>

    /** The failure of a job that ended without a result, because of [cause] or, when it is null, normally. */
    fun failureOf(cause: Throwable?): F
}

/**
 * Owns the events and the result of one submitted piece of work, and makes sure it ends exactly once.
 *
 * The worker does the work and its cleanup; the ending lives here, so [SessionHandleImpl.cancel] can settle the
 * result without waiting for the worker. The guarantees:
 * - **one terminal event:** a pending, running and terminal state under one lock; [complete] claims the terminal
 *   state and emits the terminal event under the lock, and [emitProgress] is checked under the same lock, so no
 *   progress event follows the terminal event;
 * - **the terminal event, then the result:** a subscriber sees the end of the events no later than an awaiter sees
 *   the result, the order the job manager's journal relies on;
 * - **result and terminal event agree:** [complete] refuses a pair the kind says do not match;
 * - **nothing is left unsettled:** [attachJobFallback] settles the result when the job ends without one, including
 *   a job cancelled before its body starts;
 * - **events are never blocked:** the flow drops its oldest event for a slow subscriber, so an emit never suspends.
 *
 * Every ending is idempotent: the first wins and the later ones return false.
 *
 * @param id the work's identifier
 * @param kind what the capability supplies
 * @param replay how many recent events a new subscriber receives
 * @param extraBufferCapacity how many more events are buffered for slow subscribers
 */
internal class SessionLifecycle<E, R, F>(
    val id: String,
    private val kind: LifecycleKind<E, R, F>,
    replay: Int,
    extraBufferCapacity: Int,
) {

    private enum class State { Pending, Running, Terminal }

    private val lock = Any()
    private var state = State.Pending

    private val mutableEvents = MutableSharedFlow<E>(
        replay = replay,
        extraBufferCapacity = extraBufferCapacity,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val resultDeferred = CompletableDeferred<R>()

    /** The work's events. */
    val events: SharedFlow<E> = mutableEvents.asSharedFlow()

    /** The work's result. */
    val result: Deferred<R> = resultDeferred

    /** True until the work has ended. */
    val isActive: Boolean
        get() = synchronized(lock) { state != State.Terminal }

    /**
     * Claims the work for the worker. It returns false when an ending (a cancellation, most often) came first; the
     * worker should then return without doing anything or emitting anything.
     */
    fun tryStart(): Boolean = synchronized(lock) {
        if (state == State.Pending) {
            state = State.Running
            true
        } else {
            false
        }
    }

    /**
     * Emits a progress event unless the work has ended, and returns whether it was emitted. A terminal event is
     * refused: it is emitted only by [complete].
     */
    fun emitProgress(event: E): Boolean {
        require(!kind.isTerminal(event)) { "a terminal event is emitted through complete, not emitProgress: $event" }
        return synchronized(lock) {
            if (state == State.Terminal) false else mutableEvents.tryEmit(event)
        }
    }

    /** Ends the work cancelled for [reason]. */
    fun completeCancelled(reason: String = SessionHandle.DEFAULT_CANCEL_REASON): Boolean {
        val (cancelled, event) = kind.cancelled(id, reason)
        return complete(cancelled, event)
    }

    /** Ends the work failed with [error]. */
    fun completeFailed(error: F): Boolean {
        val (failed, event) = kind.failed(id, error)
        return complete(failed, event)
    }

    /**
     * Ends the work with [result] and its [terminal] event: claims the terminal state and emits the event under the
     * lock, then settles the result. It returns false, and does nothing, when the work has already ended.
     */
    fun complete(result: R, terminal: E): Boolean {
        require(kind.isTerminal(terminal)) { "$terminal does not end the work" }
        require(kind.matches(result, terminal)) { "the result $result does not go with the terminal event $terminal" }
        val won = synchronized(lock) {
            if (state == State.Terminal) {
                false
            } else {
                state = State.Terminal
                mutableEvents.tryEmit(terminal)
                true
            }
        }
        if (won) resultDeferred.complete(result)
        return won
    }

    /**
     * Settles the result when [job] ends without one: cancelled for a cancellation, failed for any other cause, and
     * failed for a normal end that left no result.
     */
    fun attachJobFallback(job: Job) {
        job.invokeOnCompletion { cause ->
            when {
                cause is CancellationException -> completeCancelled(cause.message ?: SessionHandle.DEFAULT_CANCEL_REASON)
                cause != null -> completeFailed(kind.failureOf(cause))
                !resultDeferred.isCompleted -> completeFailed(kind.failureOf(null))
            }
        }
    }
}

/**
 * The one implementation of [SessionHandle] over a [SessionLifecycle] and the job doing the work. It attaches the
 * job fallback when built. Its [cancel] claims the cancelled ending, then runs [onCancel] (a solver's stop, for
 * example), then cancels the job, so the result is cancelled before the worker sees anything.
 */
internal open class SessionHandleImpl<E, R, F>(
    protected val lifecycle: SessionLifecycle<E, R, F>,
    protected val job: Job,
    private val onCancel: ((String) -> Unit)? = null,
) : SessionHandle<E, R> {

    init {
        lifecycle.attachJobFallback(job)
    }

    override val id: String get() = lifecycle.id
    override val events: SharedFlow<E> get() = lifecycle.events
    override val result: Deferred<R> get() = lifecycle.result

    override fun cancel(reason: String) {
        if (lifecycle.completeCancelled(reason)) {
            runCatching { onCancel?.invoke(reason) }
            job.cancel(CancellationException(reason))
        }
    }
}

/** A lifecycle that has already ended with [result] and [terminal], for a handle settled before any work starts. */
internal fun <E, R, F> settledLifecycle(
    id: String,
    kind: LifecycleKind<E, R, F>,
    result: R,
    terminal: E,
    replay: Int = 1,
): SessionLifecycle<E, R, F> =
    SessionLifecycle(id, kind, replay, extraBufferCapacity = 0).also { it.complete(result, terminal) }

/** A job that has already finished, for a handle settled before any work starts. */
internal fun finishedJob(): Job = Job().also { it.complete() }
