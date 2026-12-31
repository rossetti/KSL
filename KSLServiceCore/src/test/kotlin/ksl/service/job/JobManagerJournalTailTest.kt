package ksl.service.job

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The journal of a finished job holds every event the job emitted, once each and in order, however the live
 * collector and the recovery of the job's last events interleave on a real dispatcher.
 */
class JobManagerJournalTailTest {

    @Test
    @DisplayName("a finished job's journal holds each event once, in order")
    fun journalHoldsEachEventOnce() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val mgr = JobManager<String, String>(scope, maxConcurrent = 4)
            repeat(300) { round ->
                val job = FakeJob<String, String>("j$round")
                mgr.register { job }
                val expected = (0 until 50).map { "r$round-e$it" }
                expected.forEach { job.emit(it) }
                job.finish("done")
                withTimeout(10_000) { while (mgr.status(job.jobId) != JobStatus.TERMINAL) delay(1) }
                assertEquals(expected, mgr.eventsNow(job.jobId), "round $round")
            }
        } finally {
            scope.cancel()
        }
    }
}
