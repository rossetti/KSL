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

import ksl.app.session.finishedJob
import ksl.app.session.settledLifecycle

/**
 * Builds a pre-failed handle that resolves immediately with the supplied
 * error. Used by the session when validation rejects a submission or the
 * session is already closed: callers see the same handle/event/result
 * shape on the failure path as on the success path, without dispatching
 * any coroutine work.
 */
internal fun failedFitHandle(fitId: String, error: FittingError): FitHandle {
    val (result, event) = FitLifecycleKind.failed(fitId, error)
    return FitHandleImpl(settledLifecycle(fitId, FitLifecycleKind, result, event), finishedJob())
}
