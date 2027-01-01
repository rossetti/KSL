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

import ksl.app.dist.session.FitEvent
import ksl.app.dist.session.FitLifecycleKind
import ksl.app.dist.session.FitResult
import ksl.app.dist.session.FittingError
import ksl.app.moda.ModaEvent
import ksl.app.moda.ModaFailure
import ksl.app.moda.ModaLifecycleKind
import ksl.app.moda.ModaStudyOutcome
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock

/** Each capability's [LifecycleKind], once: its endings, which result goes with which, and the fallback failure. */
class LifecycleKindsTest {

    /** The checks every kind passes: its cancelled and failed pairs end the work and match only themselves. */
    private fun <E, R, F> checkEndings(kind: LifecycleKind<E, R, F>, progress: E, error: F) {
        val (cancelled, cancelledEvent) = kind.cancelled("w", "stop")
        val (failed, failedEvent) = kind.failed("w", error)
        assertFalse(kind.isTerminal(progress))
        assertTrue(kind.isTerminal(cancelledEvent))
        assertTrue(kind.isTerminal(failedEvent))
        assertTrue(kind.matches(cancelled, cancelledEvent))
        assertTrue(kind.matches(failed, failedEvent))
        assertFalse(kind.matches(cancelled, failedEvent))
        assertFalse(kind.matches(failed, cancelledEvent))
    }

    @Test
    @DisplayName("a run's endings match, and a job that ends without a result is an executive error")
    fun runKind() {
        val boom = IllegalStateException("boom")
        checkEndings(RunLifecycleKind, RunEvent.ReplicationStarted(1, 2), RunLifecycleKind.failureOf(boom))
        val (cancelled, event) = RunLifecycleKind.cancelled("w", "stop")
        assertEquals(RunResult.Cancelled("stop"), cancelled)
        assertEquals(RunEvent.RunCancelled("stop"), event)

        assertSame(boom, assertIs<KSLRuntimeError.ExecutiveError>(RunLifecycleKind.failureOf(boom)).cause)
        val silent = assertIs<KSLRuntimeError.ExecutiveError>(RunLifecycleKind.failureOf(null))
        assertEquals("Run job completed without a terminal result", silent.cause.message)
    }

    @Test
    @DisplayName("a fit's endings match and carry the fit's id, and the fallback failure is a runtime error")
    fun fitKind() {
        val boom = IllegalStateException("boom")
        checkEndings(FitLifecycleKind, FitEvent.FitStarted("w", "data", Clock.System.now()), FitLifecycleKind.failureOf(boom))
        assertEquals("w", assertIs<FitEvent.FitCancelled>(FitLifecycleKind.cancelled("w", "stop").second).fitId)
        assertEquals("w", assertIs<FitEvent.FitFailed>(FitLifecycleKind.failed("w", FitLifecycleKind.failureOf(boom)).second).fitId)
        assertEquals(FitResult.Cancelled("stop"), FitLifecycleKind.cancelled("w", "stop").first)

        val failure = assertIs<FittingError.RuntimeError>(FitLifecycleKind.failureOf(boom))
        assertEquals("boom", failure.message)
        assertSame(boom, failure.cause)
        val silent = assertIs<FittingError.RuntimeError>(FitLifecycleKind.failureOf(null))
        assertEquals("Fit job completed without a terminal result", silent.message)
        assertNull(silent.cause)
    }

    @Test
    @DisplayName("a study's endings match, a finished study goes with a completed or refused event, and failures keep their cause")
    fun modaKind() {
        val boom = IllegalStateException("boom")
        checkEndings(ModaLifecycleKind, ModaEvent.Checked("w", 0, 0), ModaFailure("failed", boom))
        val (failed, failedEvent) = ModaLifecycleKind.failed("w", ModaFailure("failed", boom))
        assertEquals(ModaStudyOutcome.Failed("w", "failed", boom), failed)
        assertEquals("failed", assertIs<ModaEvent.Failed>(failedEvent).message)

        val now = Clock.System.now()
        val cancelled = ModaStudyOutcome.Cancelled("w", "stop")
        assertFalse(ModaLifecycleKind.matches(cancelled, ModaEvent.Completed("w", "A", now)))
        assertTrue(ModaLifecycleKind.isTerminal(ModaEvent.Completed("w", "A", now)))
        assertTrue(ModaLifecycleKind.isTerminal(ModaEvent.Refused("w", 1, now)))
        assertFalse(ModaLifecycleKind.isTerminal(ModaEvent.Started("w", "study", now)))

        assertEquals(ModaFailure("boom", boom), ModaLifecycleKind.failureOf(boom))
        assertEquals(ModaFailure("The study ended without an outcome."), ModaLifecycleKind.failureOf(null))
    }
}
