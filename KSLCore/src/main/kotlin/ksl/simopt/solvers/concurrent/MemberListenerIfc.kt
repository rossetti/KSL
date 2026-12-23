/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2026  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.simopt.solvers.concurrent

/**
 * Hears each member of a [ConcurrentSolverRunner] start and finish, for progress reporting. Both methods are called on
 * the worker thread that runs the member, so an implementation must be safe to call from several threads at once.
 * A listener that throws is logged and the run goes on: progress reporting cannot fail a run.
 *
 * Every member finishes exactly once (unless its coroutine is cancelled). A member starts only when its solver is
 * about to run: one stopped before it started, or one whose evaluator or solver could not be created, finishes
 * without starting.
 */
interface MemberListenerIfc {

    /**
     * The member's solver is about to run.
     *
     * @param memberIndex the member's 0-based position in the runner's task list
     * @param label the member's label
     */
    fun memberStarted(memberIndex: Int, label: String) {}

    /**
     * The member has ended, with [status].
     *
     * @param memberIndex the member's 0-based position in the runner's task list
     * @param label the member's label
     * @param status how it ended: completed (it ran, perhaps cut short by a stop), failed, or stopped before it started
     */
    fun memberFinished(memberIndex: Int, label: String, status: MemberStatus) {}
}
