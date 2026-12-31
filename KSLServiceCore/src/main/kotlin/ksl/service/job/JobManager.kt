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

package ksl.service.job

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** Thrown by [JobManager.register] when the concurrent-job limit is reached. */
class JobAtCapacityException(val limit: Int) :
    RuntimeException("Job manager at capacity ($limit concurrent jobs)")

/** Coarse, capability-agnostic lifecycle state the manager tracks. */
enum class JobStatus { RUNNING, TERMINAL }

/** A snapshot of one tracked job for listings and status queries. */
data class JobRecord(
    val jobId: String,
    val status: JobStatus,
    val submittedAt: Instant,
    val terminatedAt: Instant?,
)

/**
 * Owns the run lifecycle for any submit-and-stream capability: it registers a
 * job ([JobHandleView]), enforces a concurrency limit, journals the job's
 * events for unbounded replay, exposes status/result/cancel by
 * id, and evicts terminated jobs on a TTL.
 *
 * Generic over the spine's `<E, R>`, so the *same implementation* serves model
 * runs (`JobManager<RunEvent, RunResult>`) and distribution fits
 * (`JobManager<FitEvent, FitResult>`) — one lifecycle, every job-shaped
 * capability. (A global cross-capability concurrency cap, if ever needed, can
 * be layered by injecting a shared semaphore; the local single-user posture
 * does not require it.)
 *
 * The manager launches its per-job collector and result-waiter coroutines in
 * the supplied [scope]; the host owns that scope's lifetime.
 *
 * ### What terminal means, and what it does not
 *
 * The manager does not own the capability's result: [JobHandleView.result] is
 * completed by the capability itself, and the manager's own termination
 * coroutine is a second party awaiting that same deferred. So [result] returning
 * says nothing about the journal — it says only that the capability settled.
 * A caller that awaits [result] and immediately calls [eventsNow] may legitimately
 * see a journal that is missing the terminal event, because the manager's
 * coroutine may not have been scheduled yet.
 *
 * The marker for a complete journal is [JobStatus.TERMINAL]. On termination the
 * manager, in this order, recovers any tail events, closes the journal, and only
 * then publishes `terminatedAt` — so once [status] reads TERMINAL, [eventsNow]
 * returns the whole journal including the terminal event, and [list] reports a
 * `terminatedAt`. Callers wanting a snapshot of the finished journal should wait
 * for TERMINAL rather than for [result]; callers wanting the events themselves
 * should prefer [events], whose flow completes only after the journal is closed
 * and therefore never yields a truncated journal.
 *
 * With [isTerminal], the live collector reads each job's events up to its terminal
 * event before the tail is recovered, so a collector that lags behind does not lose
 * the events still buffered for it; without it, or when the terminal event does not
 * arrive within a few seconds, the collector is stopped and the tail is recovered
 * from the replay cache alone.
 *
 * The tail is matched by identity, so a job emits a distinct event object each
 * time; an object emitted twice can make the recovery skip the events between.
 *
 * This is why the transports fetch a result only once status reads TERMINAL
 * (see `ksl.service.capability.run.RunApplicationService.getRunResult`).
 *
 * The concurrency limit is the one read that deliberately does not wait for
 * TERMINAL: a job whose result has settled is no longer occupying a slot,
 * whatever the journal is still doing. See [register].
 */
class JobManager<E, R>(
    private val scope: CoroutineScope,
    private val maxConcurrent: Int = Runtime.getRuntime().availableProcessors(),
    private val retention: Duration = 30.minutes,
    private val isTerminal: ((E) -> Boolean)? = null,
) {

    private class Entry<E, R>(
        val handle: JobHandleView<E, R>,
        val journal: EventJournal<E>,
        val submittedAt: Instant,
        @Volatile var terminatedAt: Instant? = null,
    )

    private val entries = ConcurrentHashMap<String, Entry<E, R>>()

    // Guards the capacity check together with the slots of registrations whose
    // submission is still starting (not yet in [entries]).
    private val capacityLock = Any()
    private var myStartingCount = 0

    /**
     * Submits and begins tracking a job. [submit] is invoked only after the
     * capacity check passes, so a rejected submission never starts work.
     *
     * A job stops consuming a slot as soon as its result settles, which is
     * deliberately earlier than TERMINAL. Capacity therefore cannot be read from
     * `terminatedAt` alone: that field is published last, after the journal is
     * drained and closed, and the coroutine that publishes it races every caller
     * of [result] awaiting the same deferred. A caller that has its result and
     * immediately registers again would otherwise be refused by a job that has
     * already finished. Reading the deferred's own completion state instead
     * makes the slot's release independent of when that coroutine is scheduled,
     * while leaving `terminatedAt` — and so [status] and [list] — untouched.
     *
     * Registrations may arrive on several threads at once. A registration that
     * passes the check holds its slot while [submit] runs, before its job is
     * tracked, so a concurrent registration counts it and the limit holds. The
     * lock covers only the check and the hand-over, not [submit] itself, so a slow
     * submission does not hold up the others; a submission that throws gives its
     * slot back.
     *
     * @throws JobAtCapacityException if [maxConcurrent] jobs are already running
     *   or starting
     */
    fun register(submit: () -> JobHandleView<E, R>): JobRecord {
        synchronized(capacityLock) {
            val running = entries.values.count { it.terminatedAt == null && !it.handle.result.isCompleted }
            if (running + myStartingCount >= maxConcurrent) throw JobAtCapacityException(maxConcurrent)
            myStartingCount++
        }

        val handle: JobHandleView<E, R>
        val journal: EventJournal<E>
        val entry: Entry<E, R>
        try {
            handle = submit()
            journal = EventJournal()
            entry = Entry(handle, journal, Clock.System.now())
        } catch (e: Throwable) {
            synchronized(capacityLock) { myStartingCount-- }
            throw e
        }
        synchronized(capacityLock) {
            entries[handle.jobId] = entry
            myStartingCount--
        }

        // Collect the job's events into the journal, live and unbounded.
        val terminal = isTerminal
        val collector = scope.launch {
            val events = if (terminal == null) handle.events else handle.events.transformWhile { emit(it); !terminal(it) }
            events.collect { journal.append(it) }
        }

        // When the job terminates, stop the live collector, then recover the tail
        // events it had not yet appended: the bounded replayCache always holds the
        // most recent events, including the terminal one, so append those after the
        // last event journaled (all of them when that one has left the cache, since
        // every event in it then came later). Then close the journal.
        //
        // Order matters and is load-bearing: the collector is stopped before the
        // recovery, so no event is appended twice; terminatedAt is published last, so
        // that a caller observing TERMINAL is guaranteed a drained, closed journal.
        // This coroutine races the callers of result(), which await the very same
        // deferred, so TERMINAL, not result() returning, is the only marker of
        // journal completeness.
        scope.launch {
            handle.result.await()
            if (terminal != null) withTimeoutOrNull(TERMINAL_DRAIN) { collector.join() }
            collector.cancelAndJoin()
            val cache = handle.events.replayCache
            val lastJournaled = journal.available(journal.size - 1).lastOrNull()
            val from = if (lastJournaled == null) 0 else cache.indexOfLast { it === lastJournaled } + 1
            for (event in cache.drop(from)) journal.append(event)
            journal.complete()
            entry.terminatedAt = Clock.System.now()
            scope.launch {
                delay(retention)
                entries.remove(handle.jobId)
            }
        }

        return entry.toRecord()
    }

    /** Replayable event stream for [jobId] from [fromOffset], or null if unknown.
     *  The strongly-consistent read: the flow completes only after the journal is
     *  closed, so a consumer that collects it to the end always sees every event,
     *  terminal one included, however the job's completion was scheduled. */
    fun events(jobId: String, fromOffset: Int = 0): Flow<E>? =
        entries[jobId]?.journal?.stream(fromOffset)

    /** A non-blocking snapshot of [jobId]'s journaled events from [fromOffset]
     *  (everything available now), or null if the job is unknown. The polling
     *  counterpart to [events] for request/response transports.
     *
     *  Being a snapshot, this is complete only once [status] reads
     *  [JobStatus.TERMINAL]; a caller that polls has to keep polling until then,
     *  and a caller that has merely awaited [result] has no such guarantee. */
    fun eventsNow(jobId: String, fromOffset: Int = 0): List<E>? =
        entries[jobId]?.journal?.available(fromOffset)

    /** Awaits the terminal result of [jobId], or null if unknown. Never throws
     *  on the result itself — the capability's result types resolve normally.
     *
     *  This awaits the capability's own deferred, so it can return before the
     *  manager has finished journaling the job: it implies nothing about
     *  [eventsNow], [status], or [list]. Wait for [JobStatus.TERMINAL] when the
     *  journal or the record matters. */
    suspend fun result(jobId: String): R? = entries[jobId]?.handle?.result?.await()

    /** Requests cancellation of [jobId]; no-op if unknown. */
    fun cancel(jobId: String, reason: String = "Cancelled by user") {
        entries[jobId]?.handle?.cancel(reason)
    }

    /** Coarse status of [jobId], or null if unknown / evicted. Reading
     *  [JobStatus.TERMINAL] additionally means the job's journal is drained and
     *  closed — it is the marker other reads should gate on. */
    fun status(jobId: String): JobStatus? = entries[jobId]?.let {
        if (it.terminatedAt == null) JobStatus.RUNNING else JobStatus.TERMINAL
    }

    /** All currently tracked jobs (terminated ones until TTL eviction). */
    fun list(): List<JobRecord> = entries.values.map { it.toRecord() }

    private fun Entry<E, R>.toRecord() = JobRecord(
        jobId = handle.jobId,
        status = if (terminatedAt == null) JobStatus.RUNNING else JobStatus.TERMINAL,
        submittedAt = submittedAt,
        terminatedAt = terminatedAt,
    )

    private companion object {
        /** How long the tail recovery waits for a lagging collector to reach the terminal event. */
        val TERMINAL_DRAIN = 5.seconds
    }
}
