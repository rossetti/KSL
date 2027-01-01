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

package ksl.app.swing.scenario

import java.nio.file.Files
import ksl.controls.experiments.ExecutionMode
import ksl.app.config.ModelReference
import ksl.app.config.OutputConfig
import ksl.app.config.RunConfiguration
import ksl.app.config.RunConfigurationToml
import ksl.app.config.ScenarioSpec
import ksl.app.editor.BundleLibraryController
import ksl.app.session.RunResult
import ksl.examples.general.appsupport.MM1ModelBuilder
import ksl.examples.general.appsupport.ManifestBundleFixtures
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

/**
 *  Tests for [ScenarioAppController]: document state,
 *  scenario list mutators, save/load, dirty tracking.  No Swing
 *  components instantiated — all assertions hit the StateFlow
 *  surfaces directly.
 */
class ScenarioAppControllerTest {

    private var controller: ScenarioAppController? = null

    @AfterTest
    fun closeController() {
        controller?.close()
        controller = null
    }

    private fun fresh(appName: String = "TestApp"): ScenarioAppController =
        ScenarioAppController(appName).also { controller = it }

    /**
     *  Minimal [ksl.app.session.RunHandle] whose per-scenario cancel
     *  answers with [accepts].  Everything else is unused by the
     *  cancel path under test.
     */
    private class FakeRunHandle(private val accepts: Boolean) : ksl.app.session.RunHandle {
        override val runId: String = "fake-run"
        override val events: kotlinx.coroutines.flow.SharedFlow<ksl.app.session.RunEvent> =
            kotlinx.coroutines.flow.MutableSharedFlow()
        override val result: kotlinx.coroutines.Deferred<RunResult> =
            kotlinx.coroutines.CompletableDeferred()
        override fun cancel(reason: String) {}
        override fun cancelScenario(scenarioName: String): Boolean = accepts
    }

    @Test
    fun cancelScenarioRecordsIntentOnlyWhenTheSubstrateAcceptsIt() {
        // A refused cancel — the scenario already finished its
        // replications — must leave no trace.  A name left behind in
        // explicitlyCancelled would make a later genuine failure of that
        // same scenario report as CANCELLED instead of FAILED.
        val refusing = fresh("RefusingApp")
        refusing.seedRunStateForTesting(running = true, handle = FakeRunHandle(accepts = false))
        assertFalse(
            refusing.cancelScenario("AlreadyFinished"),
            "controller must pass through the substrate's refusal"
        )
        assertTrue(
            refusing.explicitlyCancelledForTesting().isEmpty(),
            "a refused cancel must not record intent; got " +
                "${refusing.explicitlyCancelledForTesting()}"
        )
        refusing.close()

        val accepting = fresh("AcceptingApp")
        accepting.seedRunStateForTesting(running = true, handle = FakeRunHandle(accepts = true))
        assertTrue(accepting.cancelScenario("StillRunning"))
        assertEquals(
            setOf("StillRunning"),
            accepting.explicitlyCancelledForTesting(),
            "an accepted cancel must record intent so the null-snapshot " +
                "completion is read as CANCELLED rather than FAILED"
        )
    }

    @Test
    fun acceptedCancelMovesTheScenarioToCancellingImmediately() {
        // The final CANCELLED can only come from the commit phase, which
        // waits for every sibling to finish.  Without this transition the
        // row would keep reading "Running k / N" — with a frozen count —
        // for as long as the slowest remaining scenario takes.
        val c = fresh("CancellingApp")
        c.seedRunStateForTesting(
            running = true,
            scenarioStatuses = mapOf(
                "Target" to ScenarioAppController.ScenarioStatus.RUNNING,
                "Sibling" to ScenarioAppController.ScenarioStatus.RUNNING
            ),
            handle = FakeRunHandle(accepts = true)
        )
        assertTrue(c.cancelScenario("Target"))
        assertEquals(
            ScenarioAppController.ScenarioStatus.CANCELLING,
            c.scenarioStatuses.value["Target"],
            "an accepted cancel must show immediately rather than waiting " +
                "for the commit phase"
        )
        assertEquals(
            ScenarioAppController.ScenarioStatus.RUNNING,
            c.scenarioStatuses.value["Sibling"],
            "cancelling one scenario must not disturb the others"
        )
    }

    @Test
    fun refusedCancelLeavesTheScenarioStatusAlone() {
        val c = fresh("RefusedStatusApp")
        c.seedRunStateForTesting(
            running = true,
            scenarioStatuses = mapOf("Target" to ScenarioAppController.ScenarioStatus.RUNNING),
            handle = FakeRunHandle(accepts = false)
        )
        assertFalse(c.cancelScenario("Target"))
        assertEquals(
            ScenarioAppController.ScenarioStatus.RUNNING,
            c.scenarioStatuses.value["Target"],
            "a refused cancel must not make the row look cancelled"
        )
    }

    @Test
    fun cancelScenarioWithNoRunInFlightReturnsFalse() {
        val c = fresh("NoRunApp")
        assertFalse(c.cancelScenario("Anything"))
        assertTrue(c.explicitlyCancelledForTesting().isEmpty())
    }

    private fun spec(name: String, modelName: String = "MM1") = ScenarioSpec(
        name = name,
        modelReference = ModelReference.Embedded(modelName)
    )

    // ── Initial state ──────────────────────────────────────────────────────

    @Test
    fun `fresh controller has empty scenarios, no selection, clean, no file`() {
        val c = fresh()
        assertTrue(c.scenarios.value.isEmpty())
        assertEquals(-1, c.selectedIndex.value)
        assertFalse(c.isDirty.value)
        assertNull(c.currentFile.value)
    }

    @Test
    fun `default OutputConfig has KSLDatabase enabled (Scenario default)`() {
        val c = fresh()
        // Per the locked Scenario-app design the shared SQLite DB is on
        // by default; reports default to HTML only; per-scenario CSV
        // (which lives on ScenarioSpec) stays off.
        assertTrue(c.outputConfig.value.enableKSLDatabase)
    }

    @Test
    fun `default executionMode is SEQUENTIAL`() {
        val c = fresh()
        assertEquals(ExecutionMode.SEQUENTIAL, c.executionMode.value)
    }

    @Test
    fun `submit with no scenarios is a no-op`() {
        val c = fresh()
        assertFalse(c.submit())
        assertFalse(c.runningFlow.value)
    }

    @Test
    fun `submit with all scenarios skipped is a no-op`() {
        val c = fresh()
        c.addScenario(spec("A").copy(skipOnRun = true))
        assertFalse(c.submit())
        assertFalse(c.runningFlow.value)
    }

    @Test
    fun `injected bundles are exposed via loadedBundles and bundleProvider`(@TempDir dir: Path) {
        val jar = ManifestBundleFixtures.assembleManifestBundle(
            dir, "mm1", "ksl.examples.mm1", MM1ModelBuilder::class.java
        )
        val lib = BundleLibraryController().apply { loadJar(jar) }
        val c = ScenarioAppController("BundleTest", injectedBundleLibrary = lib).also { controller = it }
        assertTrue(c.loadedBundles.value.isNotEmpty(), "injected bundles should be exposed via loadedBundles")
        val provider = c.bundleProvider.value
        assertTrue(provider != null, "bundleProvider should be non-null when bundles are present")
        assertTrue(provider!!.modelIdentifiers().isNotEmpty(), "provider should expose at least one model")
    }

    @Test
    fun `unresolvedBundleReferences flags refs not in the loaded set`() {
        val c = fresh()
        c.addScenario(
            ScenarioSpec(
                name = "Bogus",
                modelReference = ksl.app.config.ModelReference.ByBundleAndModelId(
                    bundleId = "no.such.bundle", modelId = "no.such.model"
                )
            )
        )
        val unresolved = c.unresolvedBundleReferences()
        assertEquals(1, unresolved.size)
        assertEquals("no.such.bundle" to "no.such.model", unresolved.single())
    }

    @Test
    fun `appWorkspace resolves to the app's stable folder under the settings workspace`() {
        val c = fresh("Queueing Scenarios")
        val parent = c.settingsStore.activeWorkspace()
        // The folder is a stable per-app constant (APP_FOLDER), NOT the display appName — so artifacts and bundle
        // discovery always agree, regardless of a custom appName.
        assertEquals(parent.resolve(ScenarioAppController.APP_FOLDER), c.appWorkspace)
    }

    // ── Document-level mutators ────────────────────────────────────────────

    @Test
    fun `setEnableKSLDatabase flips dirty when value changes`() {
        val c = fresh()
        assertFalse(c.isDirty.value)
        c.setEnableKSLDatabase(false)
        assertTrue(c.isDirty.value)
        assertFalse(c.outputConfig.value.enableKSLDatabase)
    }

    @Test
    fun `setEnableKSLDatabase to current value is a no-op for dirty`() {
        val c = fresh()
        c.setEnableKSLDatabase(true)  // already true
        assertFalse(c.isDirty.value)
    }

    @Test
    fun `setExecutionMode flips dirty`() {
        val c = fresh()
        c.setExecutionMode(ExecutionMode.CONCURRENT)
        assertTrue(c.isDirty.value)
        assertEquals(ExecutionMode.CONCURRENT, c.executionMode.value)
    }

    // ── Scenario list mutators ─────────────────────────────────────────────

    @Test
    fun `addScenario appends to the list and selects it`() {
        val c = fresh()
        c.addScenario(spec("baseline"))
        assertEquals(1, c.scenarios.value.size)
        assertEquals(0, c.selectedIndex.value)
        assertTrue(c.isDirty.value)
    }

    @Test
    fun `addScenario rejects duplicate names`() {
        val c = fresh()
        c.addScenario(spec("baseline"))
        assertFailsWith<IllegalArgumentException> { c.addScenario(spec("baseline")) }
    }

    @Test
    fun `cloneScenario inserts copy with unique name after source`() {
        val c = fresh()
        c.addScenario(spec("baseline"))
        c.cloneScenario(0)
        assertEquals(listOf("baseline", "baseline_copy"), c.scenarios.value.map { it.name })
        assertEquals(1, c.selectedIndex.value)  // clone selected
    }

    @Test
    fun `cloneScenario suffixes _copy_2 when _copy already exists`() {
        val c = fresh()
        c.addScenario(spec("baseline"))
        c.addScenario(spec("baseline_copy"))
        c.cloneScenario(0)
        assertEquals(
            listOf("baseline", "baseline_copy_2", "baseline_copy"),
            c.scenarios.value.map { it.name }
        )
    }

    @Test
    fun `deleteScenario shifts selection`() {
        val c = fresh()
        c.addScenario(spec("a"))
        c.addScenario(spec("b"))
        c.addScenario(spec("c"))
        c.setSelectedIndex(1)
        c.deleteScenario(1)
        assertEquals(listOf("a", "c"), c.scenarios.value.map { it.name })
        // Was index 1; remaining list has 2 entries with indices 0-1;
        // selection stays at 1 (the slot now occupied by "c").
        assertEquals(1, c.selectedIndex.value)
    }

    @Test
    fun `deleteScenario at last index shifts selection up`() {
        val c = fresh()
        c.addScenario(spec("a"))
        c.addScenario(spec("b"))
        c.setSelectedIndex(1)
        c.deleteScenario(1)
        assertEquals(0, c.selectedIndex.value)
    }

    @Test
    fun `deleteScenario emptying the list sets selection to -1`() {
        val c = fresh()
        c.addScenario(spec("a"))
        c.deleteScenario(0)
        assertEquals(-1, c.selectedIndex.value)
    }

    @Test
    fun `moveScenarioUp swaps with predecessor and selection follows`() {
        val c = fresh()
        c.addScenario(spec("a"))
        c.addScenario(spec("b"))
        c.setSelectedIndex(1)
        c.moveScenarioUp(1)
        assertEquals(listOf("b", "a"), c.scenarios.value.map { it.name })
        assertEquals(0, c.selectedIndex.value)
    }

    @Test
    fun `moveScenarioDown swaps with successor`() {
        val c = fresh()
        c.addScenario(spec("a"))
        c.addScenario(spec("b"))
        c.setSelectedIndex(0)
        c.moveScenarioDown(0)
        assertEquals(listOf("b", "a"), c.scenarios.value.map { it.name })
        assertEquals(1, c.selectedIndex.value)
    }

    @Test
    fun `moveScenarioUp at index 0 is a no-op`() {
        val c = fresh()
        c.addScenario(spec("a"))
        c.addScenario(spec("b"))
        // Reset dirty to detect new edits.
        c.markSaved(java.nio.file.Paths.get("/tmp/x.toml"))
        c.moveScenarioUp(0)
        assertEquals(listOf("a", "b"), c.scenarios.value.map { it.name })
        assertFalse(c.isDirty.value)
    }

    @Test
    fun `updateScenario rejects rename collisions`() {
        val c = fresh()
        c.addScenario(spec("a"))
        c.addScenario(spec("b"))
        assertFailsWith<IllegalArgumentException> {
            c.updateScenario(1, c.scenarios.value[1].copy(name = "a"))
        }
    }

    @Test
    fun `updateScenario rename to same name is allowed`() {
        val c = fresh()
        c.addScenario(spec("a"))
        // Rename a to itself with a different field changed.
        c.updateScenario(0, c.scenarios.value[0].copy(skipOnRun = true))
        assertTrue(c.scenarios.value[0].skipOnRun)
    }

    @Test
    fun `setSkipOnRun toggles the flag`() {
        val c = fresh()
        c.addScenario(spec("a"))
        c.setSkipOnRun(0, true)
        assertTrue(c.scenarios.value[0].skipOnRun)
    }

    @Test
    fun `setSelectedIndex does not flip dirty`() {
        val c = fresh()
        c.addScenario(spec("a"))
        c.addScenario(spec("b"))
        c.markSaved(java.nio.file.Paths.get("/tmp/x.toml"))
        c.setSelectedIndex(1)
        assertFalse(c.isDirty.value)
    }

    // ── Save / Load ────────────────────────────────────────────────────────

    @Test
    fun `currentConfiguration snapshot blanks outputDirectory`() {
        val c = fresh()
        c.addScenario(spec("a"))
        c.setOutputConfig(c.outputConfig.value.copy(outputDirectory = "/foo"))
        val cfg = c.currentConfiguration()
        assertNull(cfg.outputConfig.outputDirectory)
    }

    @Test
    fun `currentConfiguration captures scenarios, output, execution mode`() {
        val c = fresh()
        c.addScenario(spec("baseline"))
        c.setExecutionMode(ExecutionMode.CONCURRENT)
        c.setEnableKSLDatabase(false)
        val cfg = c.currentConfiguration()
        assertEquals(1, cfg.scenarios.size)
        assertEquals("baseline", cfg.scenarios.single().name)
        assertEquals(ExecutionMode.CONCURRENT, cfg.executionMode)
        assertFalse(cfg.outputConfig.enableKSLDatabase)
    }

    @Test
    fun `loadConfiguration replaces state, clears dirty, selects first scenario`() {
        val c = fresh()
        c.addScenario(spec("from-edit"))
        c.markSaved(java.nio.file.Paths.get("/tmp/old.toml"))
        c.setEnableKSLDatabase(false)
        assertTrue(c.isDirty.value)

        val loaded = RunConfiguration(
            scenarios = listOf(spec("loaded-a"), spec("loaded-b")),
            outputConfig = OutputConfig(enableKSLDatabase = true),
            executionMode = ExecutionMode.CONCURRENT
        )
        val outcome = c.loadConfiguration(loaded)
        assertTrue(outcome is ScenarioAppController.LoadResult.Loaded)
        assertEquals(listOf("loaded-a", "loaded-b"), c.scenarios.value.map { it.name })
        assertEquals(0, c.selectedIndex.value)
        assertEquals(ExecutionMode.CONCURRENT, c.executionMode.value)
        assertTrue(c.outputConfig.value.enableKSLDatabase)
        assertFalse(c.isDirty.value)
    }

    @Test
    @DisplayName("a document that repeats a scenario name is refused and leaves the editor as it was")
    fun loadConfigurationRefusesRepeatedScenarioNames() {
        val c = fresh()
        c.addScenario(spec("kept"))
        val repeated = RunConfiguration(scenarios = listOf(spec("same"), spec("other"), spec("same")))
        val outcome = c.loadConfiguration(repeated)
        assertTrue(outcome is ScenarioAppController.LoadResult.Rejected, "outcome was $outcome")
        assertTrue("same" in outcome.reason, "the reason does not name the repeated scenario: ${outcome.reason}")
        assertEquals(listOf("kept"), c.scenarios.value.map { it.name })
    }

    @Test
    fun `resetConfiguration empties everything`() {
        val c = fresh()
        c.addScenario(spec("a"))
        c.setExecutionMode(ExecutionMode.CONCURRENT)
        c.markSaved(java.nio.file.Paths.get("/tmp/x.toml"))
        c.setEnableKSLDatabase(false)

        c.resetConfiguration()
        assertTrue(c.scenarios.value.isEmpty())
        assertEquals(-1, c.selectedIndex.value)
        assertNull(c.currentFile.value)
        assertFalse(c.isDirty.value)
        assertEquals(ExecutionMode.SEQUENTIAL, c.executionMode.value)
        assertTrue(c.outputConfig.value.enableKSLDatabase)  // back to true default
    }

    @Test
    fun `loadConfiguration clears stale run state`() {
        val c = fresh()
        c.seedRunStateForTesting(
            lastResult = RunResult.Cancelled("prior run"),
            scenarioStatuses = mapOf("old" to ScenarioAppController.ScenarioStatus.FAILED),
            replicationProgress = mapOf("old" to (3 to 10)),
            editedSinceLastSim = true,
            running = false
        )
        val loaded = RunConfiguration(
            scenarios = listOf(spec("new")),
            outputConfig = OutputConfig(enableKSLDatabase = true),
            executionMode = ExecutionMode.SEQUENTIAL
        )
        c.loadConfiguration(loaded)
        assertNull(c.lastResult.value, "loadConfiguration must clear stale lastResult")
        assertTrue(c.scenarioStatuses.value.isEmpty(), "loadConfiguration must clear stale scenarioStatuses")
        assertTrue(c.replicationProgress.value.isEmpty(), "loadConfiguration must clear stale replicationProgress")
        assertFalse(c.editedSinceLastSim.value, "loadConfiguration must clear editedSinceLastSim")
        assertFalse(c.runningFlow.value, "loadConfiguration must clear runningFlow")
    }

    @Test
    fun `resetConfiguration clears stale run state`() {
        val c = fresh()
        c.seedRunStateForTesting(
            lastResult = RunResult.Cancelled("prior run"),
            scenarioStatuses = mapOf("old" to ScenarioAppController.ScenarioStatus.COMPLETED),
            replicationProgress = mapOf("old" to (10 to 10)),
            editedSinceLastSim = true
        )
        c.resetConfiguration()
        assertNull(c.lastResult.value)
        assertTrue(c.scenarioStatuses.value.isEmpty())
        assertTrue(c.replicationProgress.value.isEmpty())
        assertFalse(c.editedSinceLastSim.value)
    }

    @Test
    fun `clearScenarios detaches the file, clears dirty, and reports the previous path`() {
        val c = fresh()
        c.addScenario(spec("a"))
        c.addScenario(spec("b"))
        val path = java.nio.file.Paths.get("/tmp/x.toml")
        c.markSaved(path)
        assertFalse(c.isDirty.value)
        assertEquals(2, c.scenarios.value.size)

        val detached = c.clearScenarios()
        assertTrue(c.scenarios.value.isEmpty())
        assertEquals(-1, c.selectedIndex.value)
        // Option A: Clear All detaches the document from its loaded
        // file and resets dirty.  This closes the one-click Save data-
        // loss path (Save with an empty configuration would otherwise
        // overwrite the file on disk).  The caller learns the previous
        // path so it can surface a "detached from <file>" notification.
        assertEquals(path, detached, "previous file path must be returned for the caller's notification")
        assertNull(c.currentFile.value, "currentFile must be cleared on Clear All")
        assertFalse(c.isDirty.value, "isDirty must be cleared on Clear All")
        assertFalse(c.editedSinceLastSim.value, "editedSinceLastSim must be cleared on Clear All")
    }

    @Test
    fun `clearScenarios without a loaded file still clears, returns null`() {
        val c = fresh()
        c.addScenario(spec("a"))
        // No markSaved — never associated with a file.
        assertTrue(c.isDirty.value)

        val detached = c.clearScenarios()
        assertTrue(c.scenarios.value.isEmpty())
        assertNull(detached, "no prior file association → callers should not show a detach notification")
        assertNull(c.currentFile.value)
        assertFalse(c.isDirty.value)
    }

    @Test
    fun `clearScenarios on empty list is a no-op and preserves file association`() {
        val c = fresh()
        val path = java.nio.file.Paths.get("/tmp/x.toml")
        c.markSaved(path)
        assertFalse(c.isDirty.value)
        val detached = c.clearScenarios()
        assertNull(detached, "no-op must not signal a detach")
        assertEquals(path, c.currentFile.value, "no-op must not detach the file")
        assertFalse(c.isDirty.value, "clearScenarios on empty list must not flip dirty")
    }

    @Test
    fun `markSaved sets currentFile and clears dirty`() {
        val c = fresh()
        c.addScenario(spec("a"))
        assertTrue(c.isDirty.value)
        val path = java.nio.file.Paths.get("/tmp/x.toml")
        c.markSaved(path)
        assertEquals(path, c.currentFile.value)
        assertFalse(c.isDirty.value)
    }

    // ── Identity-coupled lifecycle and run lifecycle ───────────────────

    @Test
    fun `deleteScenario drops the matching snapshot from lastResult`() {
        val c = fresh()
        c.addScenario(spec("S1"))
        c.addScenario(spec("S2"))
        c.addScenario(spec("S3"))
        c.seedRunStateForTesting(
            lastResult = batchOf("S1", "S2", "S3"),
            scenarioStatuses = mapOf(
                "S1" to ScenarioAppController.ScenarioStatus.COMPLETED,
                "S2" to ScenarioAppController.ScenarioStatus.COMPLETED,
                "S3" to ScenarioAppController.ScenarioStatus.COMPLETED
            )
        )
        c.deleteScenario(1)            // remove S2
        val r = c.lastResult.value as RunResult.BatchCompleted
        assertEquals(listOf("S1", "S3"), r.snapshots.map { it.experiment.exp_name })
        // Per-scenario status map prunes the deleted name in lockstep.
        assertFalse("S2" in c.scenarioStatuses.value)
    }

    @Test
    fun `deleting the last reportable scenario collapses lastResult to null`() {
        val c = fresh()
        c.addScenario(spec("Solo"))
        c.seedRunStateForTesting(lastResult = batchOf("Solo"))
        c.deleteScenario(0)
        assertNull(c.lastResult.value, "result must collapse to null when no snapshots remain")
    }

    @Test
    fun `clearScenarios nulls lastResult and the status map`() {
        val c = fresh()
        c.addScenario(spec("S1"))
        c.addScenario(spec("S2"))
        c.seedRunStateForTesting(
            lastResult = batchOf("S1", "S2"),
            scenarioStatuses = mapOf(
                "S1" to ScenarioAppController.ScenarioStatus.COMPLETED,
                "S2" to ScenarioAppController.ScenarioStatus.COMPLETED
            )
        )
        c.clearScenarios()
        assertNull(c.lastResult.value)
        assertTrue(c.scenarioStatuses.value.isEmpty())
    }

    @Test
    fun `updateScenario with a name change drops the old-name snapshot`() {
        val c = fresh()
        c.addScenario(spec("S1"))
        c.addScenario(spec("S2"))
        c.seedRunStateForTesting(
            lastResult = batchOf("S1", "S2"),
            scenarioStatuses = mapOf(
                "S1" to ScenarioAppController.ScenarioStatus.COMPLETED,
                "S2" to ScenarioAppController.ScenarioStatus.COMPLETED
            )
        )
        // Rename S2 → S2x.  This is delete-old +
        // add-new at the result level: the S2 snapshot is dropped
        // and the new name has no snapshot until the next Simulate.
        c.updateScenario(1, c.scenarios.value[1].copy(name = "S2x"))
        val r = c.lastResult.value as RunResult.BatchCompleted
        assertEquals(listOf("S1"), r.snapshots.map { it.experiment.exp_name })
        assertFalse("S2" in c.scenarioStatuses.value)
        assertFalse("S2x" in c.scenarioStatuses.value)
    }

    @Test
    fun `updateScenario with a field-only edit leaves lastResult intact`() {
        val c = fresh()
        c.addScenario(spec("S1"))
        c.seedRunStateForTesting(lastResult = batchOf("S1"))
        // Field-only edit (same name) — staleness banner handles
        // freshness; the snapshot must survive untouched.
        c.updateScenario(0, c.scenarios.value[0].copy(skipOnRun = true))
        val r = c.lastResult.value as RunResult.BatchCompleted
        assertEquals(listOf("S1"), r.snapshots.map { it.experiment.exp_name })
    }

    @Test
    @DisplayName("submit clears lastResult before launching")
    fun submitClearsLastResultBeforeLaunching() {
        val c = fresh()
        c.addScenario(spec("S1"))
        c.seedRunStateForTesting(lastResult = batchOf("S1"))
        // submit() will fail to actually run (no bundle resolves
        // 'MM1' through Embedded ref in this minimal fixture); what
        // we care about is that lastResult is nulled before the run
        // kicks off.  If submit returns false the assertion still
        // holds: the clear happens before the early-return paths that
        // could leave the prior result hanging.
        c.submit()
        assertNull(c.lastResult.value)
    }

    @Test
    @DisplayName("submit returns false when scenarios is empty")
    fun submitReturnsFalseWhenScenariosIsEmpty() {
        val c = fresh()
        assertFalse(c.submit())
    }

    @Test
    @DisplayName("submit returns false when every scenario is skipOnRun")
    fun submitReturnsFalseWhenEveryScenarioIsSkipOnRun() {
        val c = fresh()
        c.addScenario(spec("S1").copy(skipOnRun = true))
        c.addScenario(spec("S2").copy(skipOnRun = true))
        assertFalse(c.submit())
        // And no prior result is left behind.
        assertNull(c.lastResult.value)
    }

    // ── Analysis-name + database-policy lifecycle ─────────────────────

    @Test
    fun `fresh controller defaults analysisName to Untitled and policy to OVERWRITE`() {
        val c = fresh()
        assertEquals("Untitled", c.outputConfig.value.analysisName)
        assertEquals(ksl.app.config.DatabasePolicy.OVERWRITE, c.outputConfig.value.databasePolicy)
    }

    @Test
    fun `setAnalysisName stores the raw user input and marks dirty`() {
        val c = fresh()
        c.setAnalysisName("My Run #1")
        assertEquals("My Run #1", c.outputConfig.value.analysisName)
        assertTrue(c.isDirty.value)
        // Subsequent identical write is a no-op (no dirty re-flip).
        c.markSaved(java.nio.file.Paths.get("/tmp/x.toml"))
        // markSaved auto-fill is once-at-default; the field is no
        // longer "Untitled" so it must not be overwritten with the
        // file stem.
        assertEquals("My Run #1", c.outputConfig.value.analysisName)
    }

    @Test
    fun `markSaved auto-fills analysisName when still at the Untitled default`() {
        val c = fresh()
        assertEquals("Untitled", c.outputConfig.value.analysisName)
        c.markSaved(java.nio.file.Paths.get("/tmp/queueingExperiment.toml"))
        // Auto-fill replaces "Untitled" with the file stem.
        assertEquals("queueingExperiment", c.outputConfig.value.analysisName)
    }

    @Test
    fun `markSaved does NOT overwrite a user-set analysisName`() {
        val c = fresh()
        c.setAnalysisName("MyAnalysis")
        c.markSaved(java.nio.file.Paths.get("/tmp/different.toml"))
        // User owns the name from the first non-default set.
        assertEquals("MyAnalysis", c.outputConfig.value.analysisName)
    }

    @Test
    fun `clearScenarios resets analysisName to Untitled but preserves databasePolicy`() {
        val c = fresh()
        c.addScenario(spec("S1"))
        c.setAnalysisName("MyAnalysis")
        c.setDatabasePolicy(ksl.app.config.DatabasePolicy.NEW)
        c.clearScenarios()
        // Identity field — reset.
        assertEquals("Untitled", c.outputConfig.value.analysisName)
        // Preference field — preserved.
        assertEquals(ksl.app.config.DatabasePolicy.NEW, c.outputConfig.value.databasePolicy)
    }

    @Test
    fun `sanitizeAnalysisName replaces unsafe characters and caps length`() {
        assertEquals("OK_name-1", ksl.app.config.sanitizeAnalysisName("OK_name-1"))
        assertEquals("a_b_c", ksl.app.config.sanitizeAnalysisName("a b c"))
        assertEquals("with_slash_", ksl.app.config.sanitizeAnalysisName("with/slash."))
        // Whitespace-only input collapses to "Untitled" (the empty
        // case after sanitisation).
        assertEquals("Untitled", ksl.app.config.sanitizeAnalysisName("   "))
        // 64-char cap.
        val long = "x".repeat(80)
        val result = ksl.app.config.sanitizeAnalysisName(long)
        assertEquals(64, result.length)
    }

    @Test
    fun `TOML round-trip preserves analysisName and databasePolicy`() {
        val c = fresh()
        c.addScenario(spec("S1"))
        c.setAnalysisName("MyAnalysis")
        c.setDatabasePolicy(ksl.app.config.DatabasePolicy.NEW)
        val text = RunConfigurationToml.encode(c.currentConfiguration())
        val decoded = RunConfigurationToml.decode(text)
        assertEquals("MyAnalysis", decoded.outputConfig.analysisName)
        assertEquals(ksl.app.config.DatabasePolicy.NEW, decoded.outputConfig.databasePolicy)
    }

    @Test
    fun `legacy TOML without analysisName decodes to Untitled with OVERWRITE`() {
        // Hand-rolled minimal TOML carrying only outputConfig keys
        // that pre-date the analysisName + databasePolicy additions.
        // The defaults on OutputConfig must kick in cleanly so files
        // saved before the new fields existed continue to load.
        val legacyToml = """
            executionMode = "SEQUENTIAL"
            scenarios = []
            bundleRefs = []

            [outputConfig]
            enableKSLDatabase = true
            enableReplicationCSV = false
            enableExperimentCSV = false
            reports = ["HTML"]
        """.trimIndent()
        val decoded = RunConfigurationToml.decode(legacyToml)
        assertEquals("Untitled", decoded.outputConfig.analysisName)
        assertEquals(ksl.app.config.DatabasePolicy.OVERWRITE, decoded.outputConfig.databasePolicy)
        assertTrue(decoded.outputConfig.enableKSLDatabase)
    }

    /**
     *  Build a synthetic [RunResult.BatchCompleted] for lifecycle
     *  tests.  Each name produces one `ExperimentCompleted` snapshot
     *  and an empty replications entry.  The controller never
     *  introspects the snapshot's interior contents during these
     *  tests, only its `experiment.exp_name`.
     */
    private fun batchOf(vararg names: String): RunResult.BatchCompleted =
        RunResult.BatchCompleted(
            summary = ksl.app.session.OrchestratorSummary(
                runId = "test-run",
                orchestratorName = "TestOrchestrator",
                totalItems = names.size,
                completedItems = names.size,
                failedItems = 0,
                beginTime = kotlin.time.Instant.fromEpochMilliseconds(0L),
                endTime = kotlin.time.Instant.fromEpochMilliseconds(1000L)
            ),
            snapshots = names.map { name ->
                ksl.utilities.io.dbutil.SimulationSnapshot.ExperimentCompleted(
                    simulationRun = ksl.utilities.io.dbutil.SimulationRunTableData(),
                    acrossRepStats = emptyList(),
                    histograms = emptyList(),
                    frequencies = emptyList(),
                    timeSeries = emptyList(),
                    experiment = ksl.utilities.io.dbutil.ExperimentTableData().apply {
                        exp_name = name
                        model_name = "M"
                    }
                )
            },
            replicationsByItem = names.associateWith { emptyList() }
        )

    @Test
    fun `TOML round-trip preserves scenarios, output, execution mode`() {
        val c = fresh()
        c.addScenario(spec("a"))
        c.addScenario(spec("b").copy(skipOnRun = true, enableReplicationCSV = true))
        c.setExecutionMode(ExecutionMode.CONCURRENT)
        val original = c.currentConfiguration()

        val text = RunConfigurationToml.encode(original)
        val decoded = RunConfigurationToml.decode(text)

        val c2 = ScenarioAppController("RoundTripApp")
        try {
            c2.loadConfiguration(decoded)
            assertEquals(2, c2.scenarios.value.size)
            assertEquals("b", c2.scenarios.value[1].name)
            assertTrue(c2.scenarios.value[1].skipOnRun)
            assertTrue(c2.scenarios.value[1].enableReplicationCSV)
            assertEquals(ExecutionMode.CONCURRENT, c2.executionMode.value)
        } finally {
            c2.close()
        }
    }

    @Test
    @DisplayName("a configuration file that does not read is unreadable, and the open document is kept")
    fun openingAnUnreadableFileLeavesTheDocument(@TempDir dir: Path) {
        val c = fresh()
        val good = dir.resolve("good.toml").also { Files.writeString(it, RunConfigurationToml.encode(c.currentConfiguration())) }
        assertTrue(c.openConfiguration(good) is ScenarioAppController.LoadResult.Loaded)
        val before = c.currentConfiguration()
        val path = dir.resolve("broken.toml").also { Files.writeString(it, "analysisName = [1, 2]\n") }
        val outcome = c.openConfiguration(path)
        assertTrue(outcome is ScenarioAppController.LoadResult.Unreadable, "outcome was $outcome")
        assertTrue(outcome.validation.errors.isNotEmpty() && outcome.validation.errors.all { it.code.isNotBlank() })
        assertEquals(good, c.currentFile.value, "the open document stays bound to its file")
        assertEquals(before, c.currentConfiguration(), "the open document is unchanged")
        assertFalse(c.isDirty.value)
    }

    @Test
    @DisplayName("opening a configuration file binds the document to it")
    fun openingAFileBindsTheDocument(@TempDir dir: Path) {
        val c = fresh()
        val path = dir.resolve("saved.toml").also { Files.writeString(it, RunConfigurationToml.encode(c.currentConfiguration())) }
        val outcome = c.openConfiguration(path)
        assertTrue(outcome is ScenarioAppController.LoadResult.Loaded, "outcome was $outcome")
        assertEquals(path, c.currentFile.value)
        assertFalse(c.isDirty.value)
    }
}
