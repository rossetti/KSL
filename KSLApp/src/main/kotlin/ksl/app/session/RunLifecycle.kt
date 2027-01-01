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

/** A run's lifecycle: the shared [SessionLifecycle] with a run's events, results and failures. */
internal typealias RunLifecycle = SessionLifecycle<RunEvent, RunResult, KSLRuntimeError>

/** A new run lifecycle for the run [runId], keeping [replay] recent events and buffering [extraBufferCapacity] more. */
internal fun runLifecycle(runId: String, replay: Int, extraBufferCapacity: Int): RunLifecycle =
    SessionLifecycle(runId, RunLifecycleKind, replay, extraBufferCapacity)

/** What a run supplies to the shared lifecycle. */
internal object RunLifecycleKind : LifecycleKind<RunEvent, RunResult, KSLRuntimeError> {

    override fun isTerminal(event: RunEvent): Boolean =
        event is RunEvent.RunCompleted || event is RunEvent.RunCancelled || event is RunEvent.RunFailed

    override fun matches(result: RunResult, terminal: RunEvent): Boolean = when (result) {
        is RunResult.Cancelled -> terminal is RunEvent.RunCancelled
        is RunResult.Failed -> terminal is RunEvent.RunFailed
        is RunResult.Completed,
        is RunResult.BatchCompleted,
        is RunResult.OptimizationCompleted -> terminal is RunEvent.RunCompleted
    }

    override fun cancelled(id: String, reason: String): Pair<RunResult, RunEvent> =
        RunResult.Cancelled(reason) to RunEvent.RunCancelled(reason)

    override fun failed(id: String, error: KSLRuntimeError): Pair<RunResult, RunEvent> =
        RunResult.Failed(error) to RunEvent.RunFailed(error)

    override fun failureOf(cause: Throwable?): KSLRuntimeError =
        KSLRuntimeError.ExecutiveError(
            simTime = 0.0,
            replicationNumber = 0,
            cause = cause ?: IllegalStateException("Run job completed without a terminal result"),
        )
}
