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

package ksl.app.swing.simopt

import ksl.app.config.ModelReference
import ksl.app.config.optimization.CESamplerSpec
import ksl.app.config.optimization.CoolingScheduleSpec
import ksl.app.config.optimization.OptimizationInputSpec
import ksl.simopt.solvers.SolverAlgorithm
import ksl.app.config.optimization.OptimizationRunConfigurationToml
import ksl.app.config.optimization.RandomRestartSpec
import ksl.app.config.optimization.SolverRegistry
import ksl.app.config.optimization.SolverSpec
import ksl.app.config.optimization.TemperatureSpec
import ksl.app.swing.simopt.algorithm.AlgorithmCards
import ksl.app.swing.simopt.stepper.Step
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 *  Controller-level tests for the solver state: the shared settings,
 *  one draft per algorithm, and the card for each algorithm.  No
 *  Swing component is constructed.
 */
class SimoptAppAlgorithmTest {

    @TempDir
    lateinit var bundleDir: Path

    /** MM1 model bundle JAR, assembled once per test. */
    private val mm1Jar: Path by lazy { SimoptBundleFixtures.mm1Jar(bundleDir) }

    /** A fresh controller backed by an injected library holding the MM1 bundle.
     *  Each call builds its own library; the controller closes it on `use {}` exit. */
    private fun controller() =
        SimoptAppController("Test", settingsStore = testSettingsStore(), injectedBundleLibrary = SimoptBundleFixtures.library(mm1Jar))

    private val mm1BundleId = SimoptBundleFixtures.MM1_BUNDLE_ID
    private val mm1ModelId = SimoptBundleFixtures.MM1_MODEL_ID
    private fun mm1Ref() = ModelReference.ByBundleAndModelId(mm1BundleId, mm1ModelId)

    private fun seedMinimumProblem(c: SimoptAppController) {
        c.setModelReference(mm1Ref())
        val descriptor = c.currentModelDescriptor.value
        assertNotNull(descriptor)
        c.setObjectiveResponseName(descriptor.responseNames.first())
        c.addInput(OptimizationInputSpec("x", 0.0, 10.0))
    }

    // ── Default state ──────────────────────────────────────────────────

    @Test
    fun `default state has null algorithmKind and null solverSpec`() {
        controller().use { c ->
            assertNull(c.algorithmKind.value)
            assertNull(c.solverSpec.value)
        }
    }

    @Test
    @DisplayName("A new draft is the registry's default with the app's shared settings and replications")
    fun aNewDraftIsTheRegistryDefault() {
        controller().use { c ->
            assertEquals(100, c.commonMaxIterations.value)
            assertEquals(0, c.commonStreamNum.value)
            assertNull(c.commonSolverName.value)
            assertNull(c.randomRestart.value)
            assertTrue(c.drafts.value.isEmpty())
            for (entry in SolverRegistry.entries) {
                val draft = c.draftFor(entry.algorithm)
                val expected = entry.defaultSpec(100, SimoptAppController.DEFAULT_REPLICATIONS_PER_EVALUATION)
                assertEquals(expected.withCommonSettings(100, 0, draft.name, null, null), draft, entry.label)
            }
        }
    }

    // ── Algorithm kind ─────────────────────────────────────────────────

    @Test
    @DisplayName("Choosing an algorithm publishes its default draft as the specification")
    fun choosingAnAlgorithmPublishesItsDraft() {
        controller().use { c ->
            for (algorithm in SolverRegistry.algorithms) {
                c.setAlgorithmKind(algorithm)
                val spec = assertNotNull(c.solverSpec.value)
                assertEquals(algorithm, spec.algorithm)
                assertEquals(c.draftFor(algorithm), spec)
            }
            val ce = c.draftFor(SolverAlgorithm.CROSS_ENTROPY) as SolverSpec.CrossEntropy
            assertNull(ce.elitePct, "a new cross-entropy draft leaves the elite fraction to KSLCore")
            assertNull(ce.ceSampleSize, "a new cross-entropy draft leaves the sample size to KSLCore")
        }
    }

    @Test
    fun `setAlgorithmKind(null) clears solverSpec`() {
        controller().use { c ->
            c.setAlgorithmKind(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING)
            assertNotNull(c.solverSpec.value)
            c.setAlgorithmKind(null)
            assertNull(c.solverSpec.value)
        }
    }

    // ── Shared settings and drafts across algorithm switches ───────────

    @Test
    @DisplayName("Switching algorithms keeps the shared settings, and each algorithm keeps its own replications")
    fun switchingKeepsSharedSettingsAndOwnReplications() {
        controller().use { c ->
            c.setAlgorithmKind(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING)
            c.setCommonMaxIterations(250)
            c.setCommonStreamNum(7)
            c.setCommonSolverName("solver-A")
            c.setDraft((c.solverSpec.value as SolverSpec.StochasticHillClimbing).copy(replicationsPerEvaluation = 8))

            c.setAlgorithmKind(SolverAlgorithm.SIMULATED_ANNEALING)
            val sa = c.solverSpec.value as SolverSpec.SimulatedAnnealing
            assertEquals(250, sa.maxIterations)
            assertEquals(7, sa.streamNum)
            assertEquals("solver-A", sa.name)
            assertEquals(SimoptAppController.DEFAULT_REPLICATIONS_PER_EVALUATION, sa.replicationsPerEvaluation)

            c.setAlgorithmKind(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING)
            assertEquals(8, (c.solverSpec.value as SolverSpec.StochasticHillClimbing).replicationsPerEvaluation)
        }
    }

    @Test
    @DisplayName("Switching to simulated annealing and back keeps its draft")
    fun switchingBackKeepsTheDraft() {
        controller().use { c ->
            c.setAlgorithmKind(SolverAlgorithm.SIMULATED_ANNEALING)
            c.setDraft(
                (c.solverSpec.value as SolverSpec.SimulatedAnnealing).copy(
                    temperature = TemperatureSpec.Fixed(50.0),
                    coolingSchedule = CoolingScheduleSpec.Linear(50.0, 0.5, 200),
                    stoppingTemperature = 0.5
                )
            )
            c.setAlgorithmKind(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING)
            assertTrue(c.solverSpec.value is SolverSpec.StochasticHillClimbing)

            c.setAlgorithmKind(SolverAlgorithm.SIMULATED_ANNEALING)
            val sa = c.solverSpec.value as SolverSpec.SimulatedAnnealing
            assertEquals(TemperatureSpec.Fixed(50.0), sa.temperature)
            assertTrue(sa.coolingSchedule is CoolingScheduleSpec.Linear)
            assertEquals(0.5, sa.stoppingTemperature)
        }
    }

    @Test
    @DisplayName("Editing a draft that is not chosen leaves the document alone")
    fun editingAnotherDraftLeavesTheDocument() {
        controller().use { c ->
            seedMinimumProblem(c)
            c.setAlgorithmKind(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING)
            c.markSaved(Path.of("/tmp/dummy"))
            val before = c.solverSpec.value
            c.setDraft((c.draftFor(SolverAlgorithm.R_SPLINE) as SolverSpec.RSpline).copy(initialNumReps = 12))
            assertEquals(before, c.solverSpec.value)
            assertFalse(c.isDirty.value)
            assertEquals(12, (c.draftFor(SolverAlgorithm.R_SPLINE) as SolverSpec.RSpline).initialNumReps)
        }
    }

    @Test
    fun `random restart preserves across algorithm switches`() {
        controller().use { c ->
            c.setAlgorithmKind(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING)
            c.setRandomRestart(RandomRestartSpec(maxNumRestarts = 5))
            assertEquals(5, (c.solverSpec.value as SolverSpec.StochasticHillClimbing).randomRestart?.maxNumRestarts)

            c.setAlgorithmKind(SolverAlgorithm.CROSS_ENTROPY)
            assertEquals(5, (c.solverSpec.value as SolverSpec.CrossEntropy).randomRestart?.maxNumRestarts)

            c.setAlgorithmKind(SolverAlgorithm.R_SPLINE)
            assertEquals(5, (c.solverSpec.value as SolverSpec.RSpline).randomRestart?.maxNumRestarts)
        }
    }

    // ── Validation ─────────────────────────────────────────────────────

    @Test
    fun `setCommonMaxIterations rejects non-positive values`() {
        controller().use { c ->
            assertThrows<IllegalArgumentException> { c.setCommonMaxIterations(0) }
            assertThrows<IllegalArgumentException> { c.setCommonMaxIterations(-5) }
        }
    }

    @Test
    @DisplayName("A draft out of range is kept, and the document's validation names its field")
    fun anOutOfRangeDraftIsReportedByTheValidator() {
        controller().use { c ->
            seedMinimumProblem(c)
            c.setAlgorithmKind(SolverAlgorithm.CROSS_ENTROPY)
            c.setDraft((c.solverSpec.value as SolverSpec.CrossEntropy).copy(elitePct = 1.5))
            assertEquals(1.5, (c.solverSpec.value as SolverSpec.CrossEntropy).elitePct)
            val paths = c.documentValidation.value.errors.map { it.path }
            assertTrue("solver.elitePct" in paths, "errors: $paths")
        }
    }

    // ── setSolverSpec ──────────────────────────────────────────────────

    @Test
    @DisplayName("Setting a specification makes it its algorithm's draft and fills the shared settings")
    fun setSolverSpecFillsTheDraftAndSharedSettings() {
        controller().use { c ->
            val specs = listOf(
                SolverSpec.StochasticHillClimbing(maxIterations = 7, replicationsPerEvaluation = 4, streamNum = 9, name = "shc-test"),
                SolverSpec.SimulatedAnnealing(
                    maxIterations = 100, replicationsPerEvaluation = 5, name = "sa-test",
                    temperature = TemperatureSpec.Fixed(50.0),
                    coolingSchedule = CoolingScheduleSpec.Logarithmic(50.0),
                    stoppingTemperature = 0.5
                ),
                SolverSpec.CrossEntropy(maxIterations = 200, replicationsPerEvaluation = 30, name = "ce-test", elitePct = 0.05, ceSampleSize = 80),
                SolverSpec.RSpline(
                    maxIterations = 50, name = "rspline-test",
                    initialNumReps = 4, sampleSizeGrowthRate = 2.0, maxNumReplications = 64
                )
            )
            for (spec in specs) {
                c.setSolverSpec(spec)
                assertEquals(spec.algorithm, c.algorithmKind.value)
                assertEquals(spec.maxIterations, c.commonMaxIterations.value)
                assertEquals(spec.streamNum, c.commonStreamNum.value)
                assertEquals(spec.name, c.commonSolverName.value)
                assertEquals(spec, c.drafts.value[spec.algorithm])
                assertEquals(spec, c.solverSpec.value)
            }
        }
    }

    @Test
    @DisplayName("Setting no specification resets the drafts and the shared settings")
    fun setSolverSpecNullResetsEverything() {
        controller().use { c ->
            c.setSolverSpec(SolverSpec.RSpline(
                maxIterations = 50, initialNumReps = 5,
                sampleSizeGrowthRate = 2.0, maxNumReplications = 50
            ))
            c.setRandomRestart(RandomRestartSpec(3))
            c.setSolverSpec(null)
            assertNull(c.algorithmKind.value)
            assertNull(c.solverSpec.value)
            assertNull(c.randomRestart.value)
            assertTrue(c.drafts.value.isEmpty())
            assertEquals(100, c.commonMaxIterations.value)
        }
    }

    @Test
    @DisplayName("A saved document whose name is the algorithm's own takes the new algorithm's name on a switch")
    fun aDerivedNameFollowsTheAlgorithm(@TempDir tempDir: Path) {
        val target = tempDir.resolve("derived.toml")
        controller().use { writer ->
            seedMinimumProblem(writer)
            writer.setAlgorithmKind(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING)
            assertEquals(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING.displayName, writer.solverSpec.value?.name)
            writer.saveConfiguration(target)
        }
        controller().use { reader ->
            reader.loadConfiguration(target)
            assertNull(reader.commonSolverName.value, "a name equal to the algorithm's is not an explicit name")
            reader.setAlgorithmKind(SolverAlgorithm.SIMULATED_ANNEALING)
            assertEquals(SolverAlgorithm.SIMULATED_ANNEALING.displayName, reader.solverSpec.value?.name)
        }
    }

    // ── Cards ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("Every algorithm the registry offers has a card")
    fun everyRegistryAlgorithmHasACard() {
        assertEquals(SolverRegistry.algorithms.toSet(), AlgorithmCards.algorithms)
    }

    // ── Step gating ────────────────────────────────────────────────────

    @Test
    fun `Algorithm step completion gates on non-null solverSpec`() {
        controller().use { c ->
            seedMinimumProblem(c)
            assertFalse(c.canAdvanceTo(Step.RUN_SETUP),
                "Locked until algorithm is committed")
            c.setAlgorithmKind(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING)
            assertTrue(c.canAdvanceTo(Step.RUN_SETUP))
        }
    }

    // ── Run lifecycle ──────────────────────────────────────────────────

    @Test
    fun `setAlgorithmKind marks dirty and drops lastResult`() {
        controller().use { c ->
            seedMinimumProblem(c)
            c.markSaved(Path.of("/tmp/dummy"))
            assertFalse(c.isDirty.value)
            c.setAlgorithmKind(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING)
            assertTrue(c.isDirty.value)
        }
    }

    // ── TOML round-trip ────────────────────────────────────────────────

    @Test
    fun `TOML round-trip preserves SHC with random restart`(@TempDir tempDir: Path) {
        roundTripSpec(tempDir, SolverSpec.StochasticHillClimbing(
            maxIterations = 25,
            replicationsPerEvaluation = 3,
            randomRestart = RandomRestartSpec(maxNumRestarts = 4),
            name = "shc-rr"
        ))
    }

    @Test
    fun `TOML round-trip preserves SA with auto-calibrate and exponential cooling`(@TempDir tempDir: Path) {
        roundTripSpec(tempDir, SolverSpec.SimulatedAnnealing(
            maxIterations = 60,
            replicationsPerEvaluation = 4,
            // Explicit name — see fan-out tests above.
            name = "sa-roundtrip",
            temperature = TemperatureSpec.AutoCalibrate(targetProbability = 0.7, sampleSize = 50),
            coolingSchedule = CoolingScheduleSpec.Exponential(initialTemperature = 200.0, coolingRate = 0.9),
            stoppingTemperature = 0.005
        ))
    }

    @Test
    fun `TOML round-trip preserves CE with normal sampler and overrides`(@TempDir tempDir: Path) {
        roundTripSpec(tempDir, SolverSpec.CrossEntropy(
            maxIterations = 75,
            replicationsPerEvaluation = 6,
            // Explicit name — see fan-out tests above.
            name = "ce-roundtrip",
            sampler = CESamplerSpec.Normal(meanSmoother = 0.9, sdSmoother = 0.8),
            elitePct = 0.2,
            ceSampleSize = 40
        ))
    }

    @Test
    fun `TOML round-trip preserves RSpline with random restart`(@TempDir tempDir: Path) {
        roundTripSpec(tempDir, SolverSpec.RSpline(
            maxIterations = 30,
            // Explicit name — see fan-out tests above.
            name = "rspline-roundtrip",
            initialNumReps = 3,
            sampleSizeGrowthRate = 2.5,
            maxNumReplications = 100,
            randomRestart = RandomRestartSpec(maxNumRestarts = 6)
        ))
    }

    private fun roundTripSpec(tempDir: Path, spec: SolverSpec) {
        val target = tempDir.resolve("opt.toml")
        controller().use { writer ->
            seedMinimumProblem(writer)
            writer.setSolverSpec(spec)
            writer.saveConfiguration(target)
        }
        controller().use { reader ->
            val result = reader.loadConfiguration(target)
            assertTrue(result is SimoptAppController.LoadResult.Success)
            val decoded = OptimizationRunConfigurationToml.decode(target.toFile().readText())
            assertEquals(spec, decoded.solver)
            assertEquals(spec, reader.solverSpec.value)
        }
    }
}
