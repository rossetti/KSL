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

package ksl.server.rest

import ksl.app.config.experiment.ExperimentConfigurationJson
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import ksl.service.config.ConfigDocuments
import ksl.app.config.ExperimentRunOverrides
import ksl.app.config.ModelReference
import ksl.app.config.OutputConfig
import ksl.app.config.RunConfiguration
import ksl.app.config.RunConfigurationJson
import ksl.app.config.ScenarioSpec
import ksl.app.config.TracingConfig
import ksl.service.capability.dbanalysis.ResultDatabaseService
import ksl.service.capability.run.BundleRegistry
import ksl.service.capability.run.ExperimentDocuments
import ksl.service.capability.run.ExperimentFactorSpec
import ksl.app.config.optimization.OptimizationInputSpec
import ksl.service.job.JobStatus
import ksl.service.store.ArtifactStore
import ksl.service.store.ResultKind
import ksl.service.store.ResultStore
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The REST run, optimization and experiment routes store each result under its own kind, and keep the
 * captures (a designed experiment's database, an animation trace) that the result key promises, in the
 * result's own folders.
 */
class RestRunLifecycleTest {

    private class Fixture(root: Path) : AutoCloseable {
        val registry: BundleRegistry = TestBundles.registry()
        val resultStore = ResultStore(root.resolve("results"))
        val artifactStore = ArtifactStore(root.resolve("runs"))
        val service = KslRestService(registry, resultStore = resultStore, artifactStore = artifactStore)

        /** Waits for the submission's job to end and returns its stored result's id. */
        suspend fun finish(submission: RunSubmission): String {
            withTimeout(120_000) {
                while (service.runStatus(submission.jobId) != JobStatus.TERMINAL) delay(50)
                while (service.runResult(submission.jobId) == null) delay(50)
            }
            return submission.resultId
        }

        /** A bundle and model with at least two numeric controls, for a factorial. */
        fun twoControlModel(): Pair<String, String> = registry.listBundles().firstNotNullOf { bundle ->
            bundle.modelIds.firstNotNullOfOrNull { modelId ->
                val descriptor = runCatching { registry.describeModel(bundle.bundleId, modelId) }.getOrNull()
                if (descriptor != null && descriptor.controls.numericControls.size >= 2) bundle.bundleId to modelId else null
            }
        }

        override fun close() {
            service.close()
            registry.close()
        }
    }

    @Test
    @DisplayName("an optimization submitted through REST is stored as an optimization")
    fun optimizationIsStoredAsOptimization(@TempDir root: Path) = runBlocking<Unit> {
        Fixture(root).use { f ->
            val descriptor = assertNotNull(f.registry.describeModel("ksl.examples.mm1", "MM1"))
            val control = descriptor.controls.numericControls.first().keyName
            val objective = descriptor.responseNames.first()
            val id = f.finish(
                f.service.submitOptimization(
                    "MM1", objective, listOf(OptimizationInputSpec(control, 1.0, 3.0, 1.0)),
                    maxIterations = 2, replicationsPerEvaluation = 2, maximize = false,
                ),
            )
            assertEquals(ResultKind.OPTIMIZATION, f.resultStore.get(id)?.kind)
        }
    }

    @Test
    @DisplayName("a designed experiment submitted through REST is stored as a batch")
    fun experimentIsStoredAsBatch(@TempDir root: Path) = runBlocking<Unit> {
        Fixture(root).use { f ->
            val (bundleId, modelId) = f.twoControlModel()
            val descriptor = assertNotNull(f.registry.describeModel(bundleId, modelId))
            val factors = descriptor.controls.numericControls.take(2).map { c ->
                ExperimentFactorSpec(c.keyName, c.keyName, c.value, c.value + 1.0)
            }
            val id = f.finish(f.service.submitExperiment(modelId, factors, numRepsPerDesignPoint = 2))
            assertEquals(ResultKind.BATCH, f.resultStore.get(id)?.kind)
        }
    }

    @Test
    @DisplayName("an experiment document asking for a database keeps it in the result's output folder")
    fun experimentDocumentKeepsItsDatabase(@TempDir root: Path) = runBlocking<Unit> {
        Fixture(root).use { f ->
            val (bundleId, modelId) = f.twoControlModel()
            val template = ConfigDocuments.decodeExperiment(assertNotNull(f.service.experimentTemplateDocument(bundleId, modelId)))
            val document = ExperimentConfigurationJson.encode(
                template.copy(outputConfig = template.outputConfig.copy(enableKSLDatabase = true)),
            )
            val id = f.finish(f.service.submitExperimentDocument(document))
            assertEquals(ResultKind.BATCH, f.resultStore.get(id)?.kind)
            assertNotNull(
                ResultDatabaseService().locate(f.artifactStore.outputDirFor(id)),
                "the experiment's database should be kept under the result's output folder",
            )
        }
    }

    @Test
    @DisplayName("a run naming an animation trace writes the trace into the result's artifacts")
    fun runTraceIsAnArtifact(@TempDir root: Path) = runBlocking<Unit> {
        Fixture(root).use { f ->
            val document = RunConfigurationJson.encode(
                RunConfiguration(
                    scenarios = listOf(
                        ScenarioSpec(
                            name = "traced",
                            modelReference = ModelReference.ByProviderId("MM1"),
                            runOverrides = ExperimentRunOverrides(numberOfReplications = 1, lengthOfReplication = 200.0),
                        ),
                    ),
                    outputConfig = OutputConfig(reports = emptySet()),
                    tracingConfig = TracingConfig(animationTraceFile = root.resolve("elsewhere").resolve("anim.atf").toString()),
                ),
            )
            val id = f.finish(f.service.submitRunDocument(document))
            assertTrue(
                f.service.artifacts(id).any { it.name == "anim.atf" },
                "the trace should be one of the result's artifacts: ${f.service.artifacts(id).map { it.name }}",
            )
        }
    }
}
