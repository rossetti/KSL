package ksl.service.capability.run

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import ksl.app.config.ExperimentRunOverrides
import ksl.app.config.ModelReference
import ksl.app.config.OutputConfig
import ksl.app.config.RunConfiguration
import ksl.app.config.ScenarioSpec
import ksl.app.session.RunEvent
import ksl.app.session.RunResult
import ksl.service.capability.report.ReportArtifactService
import ksl.service.capability.run.dto.RunResultDto
import ksl.service.job.JobManager
import ksl.service.job.JobStatus
import ksl.service.store.ArtifactStore
import ksl.service.store.ResultStore
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The run lifecycle service on its own: submit, poll and store at the job's end; the cache hit; a request refused at
 * capacity begins nothing; a request that refuses the cache waits for a running identical one; and a failure that
 * ends after a success never replaces it.
 */
class RunApplicationServiceTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun mm1(reps: Int, length: Double? = null) = RunConfiguration(
        scenarios = listOf(
            ScenarioSpec(
                name = "run",
                modelReference = ModelReference.ByProviderId("MM1"),
                runOverrides = ExperimentRunOverrides(numberOfReplications = reps, lengthOfReplication = length),
            ),
        ),
        outputConfig = OutputConfig(reports = emptySet()),
    )

    /** A service over fresh stores; [artifactRoot] gives the artifact root on each use. */
    private class Fixture(tmp: Path, maxJobs: Int = 4, artifactRoot: (() -> Path)? = null) : AutoCloseable {
        val registry = TestBundles.registry()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val runService = RunService.fromRegistry(registry)
        val resultStore = ResultStore(tmp.resolve("results"))
        val artifactStore = artifactRoot?.let { ArtifactStore(it) } ?: ArtifactStore(tmp.resolve("artifacts"))
        val runJobs = JobManager<RunEvent, RunResult>(scope, maxJobs)
        val runApp = RunApplicationService(
            registry, runService, runJobs, resultStore, artifactStore, ReportArtifactService(), Json { ignoreUnknownKeys = true },
        )

        suspend fun await(jobId: String): RunResultOutcome = withTimeout(120.seconds) {
            var outcome = runApp.getRunResult(jobId)
            while (outcome is RunResultOutcome.Running) {
                delay(50)
                outcome = runApp.getRunResult(jobId)
            }
            outcome
        }

        override fun close() {
            runApp.close()
            runService.close()
            scope.cancel()
            registry.close()
        }
    }

    @Test
    @DisplayName("submit, poll and Ready store the result; an identical submit is a cache hit")
    fun submitPollStoreAndCacheHit(@TempDir tmp: Path) = runBlocking<Unit> {
        Fixture(tmp).use { f ->
            val config = mm1(reps = 3)
            val key = ResultKeys.forRunConfig(config, CacheVersion.forRun(f.registry, config))

            val started = f.runApp.submit(RunWork.Run(config), useCache = false)
            assertIs<RunSubmitOutcome.Started>(started)
            val ready = f.await(started.jobId)
            assertIs<RunResultOutcome.Ready>(ready)
            assertEquals(key, ready.cached.stored.resultId, "stored under its content key")

            val cached = f.runApp.submit(RunWork.Run(config), useCache = true)
            assertIs<RunSubmitOutcome.AlreadyCached>(cached)
            assertEquals(key, cached.resultId)
        }
    }

    @Test
    @DisplayName("a stored failure is kept but not served: the identical request runs and its success replaces it")
    fun storedFailureRunsAgain(@TempDir tmp: Path) = runBlocking<Unit> {
        Fixture(tmp).use { f ->
            val config = mm1(reps = 2)
            val first = assertIs<RunSubmitOutcome.Started>(f.runApp.submit(RunWork.Run(config), useCache = true))
            val done = assertIs<RunResultOutcome.Ready>(f.await(first.jobId))
            f.resultStore.put(
                done.cached.stored.copy(
                    payload = json.encodeToJsonElement(RunResultDto.serializer(), RunResultDto.Failed("E", "boom")),
                ),
            )
            val again = assertIs<RunCompletion.Ready>(f.runApp.run(RunWork.Run(config), useCache = true))
            assertTrue(!again.cached.fromCache, "a stored failure must not be served")
            assertTrue(f.resultStore.get(first.resultId)!!.holdsServableResult(), "the success replaces the failure")
            val third = assertIs<RunCompletion.Ready>(f.runApp.run(RunWork.Run(config), useCache = true))
            assertTrue(third.cached.fromCache, "the replaced success is then served")
        }
    }

    @Test
    @DisplayName("cancel of an unknown job is a clean NotRunning, not an error")
    fun cancelUnknownIsNotRunning(@TempDir tmp: Path) {
        Fixture(tmp).use { f ->
            assertIs<RunCancelOutcome.NotRunning>(f.runApp.cancelRun("no-such-job", "x"))
        }
    }

    @Test
    @DisplayName("a submission refused at capacity begins nothing, so its folders follow the workspace")
    fun refusedAtCapacityBeginsNothing(@TempDir tmp: Path) = runBlocking<Unit> {
        var root = tmp.resolve("first")
        Fixture(tmp, maxJobs = 1, artifactRoot = { root }).use { f ->
            val long = f.runApp.submit(RunWork.Run(mm1(reps = 20, length = 20_000.0)), useCache = false)
            assertIs<RunSubmitOutcome.Started>(long)
            val other = mm1(reps = 2)
            assertIs<RunSubmitOutcome.AtCapacity>(f.runApp.submit(RunWork.Run(other), useCache = false))

            root = tmp.resolve("second")
            val id = ResultKeys.forRunConfig(other, CacheVersion.forRun(f.registry, other))
            assertTrue(f.artifactStore.outputDirFor(id).startsWith(root), "a refused run must not be begun under the first root")
            f.runApp.cancelRun(long.jobId, "done")
            f.await(long.jobId)
        }
    }

    @Test
    @DisplayName("a request that refuses the cache waits for a running identical one, then runs")
    fun forcedRerunWaitsForTheRunningOne(@TempDir tmp: Path) = runBlocking<Unit> {
        Fixture(tmp).use { f ->
            val config = mm1(reps = 20, length = 20_000.0)
            val first = assertIs<RunSubmitOutcome.Started>(f.runApp.submit(RunWork.Run(config), useCache = true))
            val second = assertIs<RunSubmitOutcome.Started>(f.runApp.submit(RunWork.Run(config), useCache = false))
            assertNotEquals(first.jobId, second.jobId, "a forced rerun never joins")
            assertTrue(!second.joined)
            assertEquals(JobStatus.RUNNING, f.runApp.runStatus(first.jobId))
            assertEquals(0, f.runJobs.eventsNow(second.jobId)?.size, "the second job must not run beside the first")

            f.runApp.cancelRun(first.jobId, "make room")
            f.await(first.jobId)
            val rerun = assertIs<RunResultOutcome.Ready>(f.await(second.jobId))
            assertTrue(f.runJobs.eventsNow(second.jobId)!!.isNotEmpty(), "the second job ran once the first ended")
            assertNotNull(rerun.cached.stored)
        }
    }

    @Test
    @DisplayName("a closed service starts no work")
    fun closedServiceStartsNothing(@TempDir tmp: Path) = runBlocking<Unit> {
        Fixture(tmp).use { f ->
            f.runApp.close()
            assertTrue(f.runApp.isClosed)
            assertIs<RunSubmitOutcome.Failed>(f.runApp.submit(RunWork.Run(mm1(reps = 2)), useCache = true))
        }
    }

    @Test
    @DisplayName("a waiting job that is cancelled ends at once and leaves the running job holding the result")
    fun cancelledWaitingJobEndsAtOnce(@TempDir tmp: Path) = runBlocking<Unit> {
        Fixture(tmp).use { f ->
            val config = mm1(reps = 20, length = 20_000.0)
            val first = assertIs<RunSubmitOutcome.Started>(f.runApp.submit(RunWork.Run(config), useCache = true))
            val second = assertIs<RunSubmitOutcome.Started>(f.runApp.submit(RunWork.Run(config), useCache = false))
            f.runApp.cancelRun(second.jobId, "never mind")
            withTimeout(10.seconds) { while (f.runApp.runStatus(second.jobId) != JobStatus.TERMINAL) delay(20) }
            assertEquals(JobStatus.RUNNING, f.runApp.runStatus(first.jobId), "the first job is not disturbed")
            val cancelled = assertIs<RunResultOutcome.Ready>(f.runApp.getRunResult(second.jobId))
            assertIs<RunResultDto.Cancelled>(json.decodeFromJsonElement(RunResultDto.serializer(), cancelled.cached.stored.payload))
            assertEquals(null, f.resultStore.get(first.resultId), "a job that never began stores nothing")
            val third = assertIs<RunSubmitOutcome.Started>(f.runApp.submit(RunWork.Run(config), useCache = true))
            assertEquals(first.jobId, third.jobId, "a later identical request still joins the running job")
            f.runApp.cancelRun(first.jobId, "done")
            f.await(first.jobId)
        }
    }

    @Test
    @DisplayName("a forced rerun that is cancelled replaces the earlier success, and the next request runs again")
    fun failedForcedRerunReplacesTheSuccess(@TempDir tmp: Path) = runBlocking<Unit> {
        Fixture(tmp).use { f ->
            val config = mm1(reps = 20, length = 20_000.0)
            val success = assertIs<RunSubmitOutcome.Started>(f.runApp.submit(RunWork.Run(config), useCache = true))
            assertIs<RunResultOutcome.Ready>(f.await(success.jobId))
            assertTrue(f.resultStore.get(success.resultId)!!.holdsServableResult())

            val rerun = assertIs<RunSubmitOutcome.Started>(f.runApp.submit(RunWork.Run(config), useCache = false))
            f.runApp.cancelRun(rerun.jobId, "never mind")
            val late = assertIs<RunResultOutcome.Ready>(f.await(rerun.jobId))
            val reported = json.decodeFromJsonElement(RunResultDto.serializer(), late.cached.stored.payload)
            assertIs<RunResultDto.Cancelled>(reported, "the caller sees its own attempt's result")
            assertTrue(!f.resultStore.get(success.resultId)!!.holdsServableResult(), "the attempt's result is stored")

            val next = f.runApp.submit(RunWork.Run(config), useCache = true)
            assertIs<RunSubmitOutcome.Started>(next, "the next identical request runs again")
            f.runApp.cancelRun(next.jobId, "done")
            f.await(next.jobId)
        }
    }
}
