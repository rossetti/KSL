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

package ksl.service.capability.run

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import ksl.app.session.KSLRuntimeError
import ksl.app.session.RunEvent
import ksl.app.session.RunResult
import ksl.service.job.JobHandleView

/**
 * The job [RunApplicationService] registers for one submission: the whole run lifecycle as one job.
 *
 * It waits for a predecessor when there is one, starts the simulation run, relays the run's events as its own,
 * and, once the run ends, hands the run's result to the finishing step (combine, reports, store). Its own result
 * resolves only after that step, so a job the job manager reads as terminal has been through it, unless its scope
 * was cancelled first, when the result resolves as cancelled without it.
 *
 * A run started at once ([startNow]) is started on the caller's thread, so a failure to start surfaces to the
 * submitter; a run started after a predecessor ([startAfter]) that fails to start ends as a failed result. A job
 * cancelled while it waits ends at once, cancelled, without starting. The job's result always resolves: a job whose
 * scope is cancelled (the service closing) ends cancelled.
 *
 * @param jobId this job's identifier
 * @param scope where the relay and the finishing step run
 * @param start starts the simulation run, after any predecessor; it may throw
 * @param finish the finishing step, called once with the result the job ends with; what it throws is not the job's
 */
internal class RunLifecycleJob(
    override val jobId: String,
    private val scope: CoroutineScope,
    start: () -> JobHandleView<RunEvent, RunResult>,
    finish: suspend (RunResult) -> Unit,
) : JobHandleView<RunEvent, RunResult> {

    private val myEvents = MutableSharedFlow<RunEvent>(
        replay = EVENT_REPLAY,
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val myResult = CompletableDeferred<RunResult>()
    private val myCancelSignal = CompletableDeferred<String>()
    private val myLock = Any()
    private var myRun: JobHandleView<RunEvent, RunResult>? = null

    // Dropped once used, so a finished job the job manager retains holds neither the plan nor a top-up's base.
    private var myStart: (() -> JobHandleView<RunEvent, RunResult>)? = start
    private var myFinish: (suspend (RunResult) -> Unit)? = finish

    override val events: SharedFlow<RunEvent> = myEvents.asSharedFlow()

    override val result: Deferred<RunResult> = myResult

    /** Cancels the run, or, before it has started, ends the job cancelled without starting it. */
    override fun cancel(reason: String) {
        val run = synchronized(myLock) {
            myCancelSignal.complete(reason)
            myRun
        }
        run?.cancel(reason)
    }

    /** Starts the run now, on this thread; a failure to start is thrown to the caller and the job never runs. */
    fun startNow() {
        val run = takeStart()()
        attach(run)
        launchGuarded { follow(run) }
    }

    /** Starts the run once [predecessor] completes; a failure to start then ends the job as a failed result. */
    fun startAfter(predecessor: Deferred<*>) {
        launchGuarded {
            val cancelled: String? = select {
                predecessor.onAwait { null }
                myCancelSignal.onAwait { it }
            }
            val reason = cancelled ?: cancelReason()
            if (reason != null) {
                end(RunEvent.RunCancelled(reason), RunResult.Cancelled(reason))
                return@launchGuarded
            }
            val run = try {
                takeStart()()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val error = KSLRuntimeError.ConfigurationError(e.message ?: "the run could not be started", cause = e)
                end(RunEvent.RunFailed(error), RunResult.Failed(error))
                return@launchGuarded
            }
            attach(run)
            follow(run)
        }
    }

    private fun takeStart(): () -> JobHandleView<RunEvent, RunResult> =
        synchronized(myLock) { myStart.also { myStart = null } } ?: error("job $jobId was started twice")

    private fun cancelReason(): String? =
        if (myCancelSignal.isCompleted) myCancelSignal.getCompleted() else null

    /** Launches [block] so that the job's result resolves however the block ends. */
    private fun launchGuarded(block: suspend () -> Unit) {
        val job = scope.launch { block() }
        job.invokeOnCompletion { cause ->
            if (!myResult.isCompleted) {
                val reason = cause?.message ?: "the job ended without a result"
                myRun?.cancel(reason)
                myResult.complete(RunResult.Cancelled(reason))
            }
        }
    }

    private fun attach(run: JobHandleView<RunEvent, RunResult>) {
        val cancelled = synchronized(myLock) {
            myRun = run
            cancelReason()
        }
        if (cancelled != null) run.cancel(cancelled)
    }

    /** Relays [run]'s events until it ends, recovers any the relay had not reached, then finishes. */
    private suspend fun follow(run: JobHandleView<RunEvent, RunResult>) {
        var last: RunEvent? = null
        // Subscribed before this coroutine first suspends, so the run's replay buffer covers what it emitted
        // before the relay existed.
        val relay = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            run.events.transformWhile { emit(it); !endsRun(it) }.collect { event ->
                last = event
                myEvents.emit(event)
            }
        }
        val outcome = run.result.await()
        // Read on to the terminal event, so events still buffered for a lagging relay are not lost.
        withTimeoutOrNull(RELAY_DRAIN) { relay.join() }
        relay.cancelAndJoin()
        // The run's most recent events, terminal one included, are in its replay cache. Relay those after the last
        // one relayed; when that one has left the cache, every event in it came later, so relay them all.
        val cache = run.events.replayCache
        val relayed = last
        val from = if (relayed == null) 0 else cache.indexOfLast { it === relayed } + 1
        cache.drop(from).forEach { myEvents.emit(it) }
        complete(outcome)
    }

    private suspend fun end(event: RunEvent, outcome: RunResult) {
        myEvents.emit(event)
        complete(outcome)
    }

    private suspend fun complete(outcome: RunResult) {
        val finish = synchronized(myLock) { myFinish.also { myFinish = null } }
        try {
            finish?.invoke(outcome)
        } finally {
            myResult.complete(outcome)
        }
    }

    private companion object {
        const val EVENT_REPLAY = 128
        const val EVENT_BUFFER = 64

        /** How long the relay may take to reach the terminal event after the run's result is in. */
        val RELAY_DRAIN = 5.seconds
    }
}

/** True for the event that ends a run: completed, failed or cancelled. */
internal fun endsRun(event: RunEvent): Boolean =
    event is RunEvent.RunCompleted || event is RunEvent.RunFailed || event is RunEvent.RunCancelled
