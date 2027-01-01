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

package ksl.app.dist.session

import ksl.app.session.LifecycleKind
import ksl.app.session.SessionLifecycle
import kotlin.time.Clock

/** A fit's lifecycle: the shared [SessionLifecycle] with a fit's events, results and failures. */
internal typealias FitLifecycle = SessionLifecycle<FitEvent, FitResult, FittingError>

/** A new fit lifecycle for the fit [fitId], keeping [replay] recent events and buffering [extraBufferCapacity] more. */
internal fun fitLifecycle(fitId: String, replay: Int, extraBufferCapacity: Int): FitLifecycle =
    SessionLifecycle(fitId, FitLifecycleKind, replay, extraBufferCapacity)

/** Ends the fit with its completed [result] and the matching event. */
internal fun FitLifecycle.completeWithReport(result: FitResult.Completed): Boolean =
    complete(result, FitEvent.FitCompleted(id, result.report, Clock.System.now()))

/** Ends the batch fit with its completed [result] and the matching event. */
internal fun FitLifecycle.completeWithBatch(result: FitResult.BatchCompleted): Boolean =
    complete(result, FitEvent.BatchFitCompleted(id, result.report, Clock.System.now()))

/** What a fit supplies to the shared lifecycle. */
internal object FitLifecycleKind : LifecycleKind<FitEvent, FitResult, FittingError> {

    override fun isTerminal(event: FitEvent): Boolean =
        event is FitEvent.FitCompleted ||
            event is FitEvent.BatchFitCompleted ||
            event is FitEvent.FitCancelled ||
            event is FitEvent.FitFailed

    override fun matches(result: FitResult, terminal: FitEvent): Boolean = when (result) {
        is FitResult.Cancelled -> terminal is FitEvent.FitCancelled
        is FitResult.Failed -> terminal is FitEvent.FitFailed
        is FitResult.Completed -> terminal is FitEvent.FitCompleted
        is FitResult.BatchCompleted -> terminal is FitEvent.BatchFitCompleted
    }

    override fun cancelled(id: String, reason: String): Pair<FitResult, FitEvent> =
        FitResult.Cancelled(reason) to FitEvent.FitCancelled(id, reason, Clock.System.now())

    override fun failed(id: String, error: FittingError): Pair<FitResult, FitEvent> =
        FitResult.Failed(error) to FitEvent.FitFailed(id, error, Clock.System.now())

    override fun failureOf(cause: Throwable?): FittingError =
        if (cause == null) {
            FittingError.RuntimeError(message = "Fit job completed without a terminal result", cause = null)
        } else {
            FittingError.RuntimeError(message = cause.message ?: (cause::class.simpleName ?: "unknown error"), cause = cause)
        }
}
