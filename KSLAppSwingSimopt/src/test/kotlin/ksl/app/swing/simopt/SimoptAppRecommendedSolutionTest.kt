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

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import ksl.app.config.ModelReference
import ksl.app.config.optimization.OptimizationInputSpec
import ksl.app.config.optimization.SolverSpec
import ksl.app.optimization.results.ArtifactNames
import ksl.app.swing.simopt.execute.CurrentBestSolutionPanel
import ksl.app.swing.simopt.results.ResultsFilesCard
import ksl.controls.ControlType
import ksl.simopt.solvers.SolverAlgorithm
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JLabel
import javax.swing.SwingUtilities
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The recommended solution in the simopt app: the execute step's solution panel and the results step's files. */
class SimoptAppRecommendedSolutionTest {

    @TempDir
    lateinit var bundleDir: Path

    private fun <T> onEdt(block: () -> T): T {
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait { result = runCatching(block) }
        SwingUtilities.invokeAndWait { }
        return result!!.getOrThrow()
    }

    private fun labels(container: Container): List<String> =
        container.components.flatMap { c ->
            listOfNotNull((c as? JLabel)?.text) + ((c as? Container)?.let { labels(it) } ?: emptyList())
        }

    @Test
    @DisplayName("After an ISC run the solution panel leads with the recommended solution and its interval")
    fun iscRecommendationLeadsThePanel(@TempDir runDir: Path) {
        Assumptions.assumeFalse(GraphicsEnvironment.isHeadless(), "The run's report needs a display for its plot")
        val library = SimoptBundleFixtures.library(SimoptBundleFixtures.simoptJar(bundleDir))
        SimoptAppController("Test", settingsStore = testSettingsStore(), injectedBundleLibrary = library).use { c ->
            c.setModelReference(
                ModelReference.ByBundleAndModelId(SimoptBundleFixtures.SIMOPT_BUNDLE_ID, SimoptBundleFixtures.LK_OPT_MODEL_ID)
            )
            val descriptor = assertNotNull(c.currentModelDescriptor.value)
            c.setObjectiveResponseName(descriptor.responseNames.first())
            val control = assertNotNull(descriptor.controls.numericControls.firstOrNull { it.controlType == ControlType.INTEGER })
            c.addInput(OptimizationInputSpec(name = control.keyName, lowerBound = 5.0, upperBound = 8.0, granularity = 1.0))
            c.setAlgorithmKind(SolverAlgorithm.ISC)
            c.setCommonMaxIterations(2)
            c.setDraft(
                (c.solverSpec.value as SolverSpec.Isc).copy(
                    replicationsPerEvaluation = 2, globalBudget = 20,
                    maxLocalPhaseReplications = 200, maxCleanUpReplicationsPerSystem = 40
                )
            )
            val panel = onEdt { CurrentBestSolutionPanel(c) }
            val files = onEdt { ResultsFilesCard(c) }
            c.setRunOutputDir(runDir.resolve("isc"))
            c.submit()
            runBlocking { withTimeout(120_000) { c.runningFlow.first { !it } } }
            val result = assertNotNull(c.lastResult.value, c.lastRunFailure.value ?: "no result")
            assertEquals(SolverAlgorithm.ISC, result.algorithm)
            val interval = assertNotNull(result.recommendedSolutionInterval)

            assertEquals("Recommended Solution", onEdt { panel.title })
            val shown = onEdt { labels(panel) }
            assertTrue(shown.contains("ISC clean-up winner"), shown.toString())
            assertTrue(shown.any { it.startsWith("Confidence interval: ") && it.contains(" to ") }, shown.toString())
            assertTrue(interval.lowerLimit <= interval.upperLimit)
            // The best observed follows only when it is another point.
            val differs = result.recommendedSolution.inputMap != result.bestSolution.bestSolutionSoFar.inputMap
            assertEquals(differs, shown.contains("Best observed, which differs"), shown.toString())

            assertTrue(Files.exists(runDir.resolve("isc").resolve(ArtifactNames.RECOMMENDED_SOLUTION_CSV)))
            assertTrue(onEdt { labels(files) }.contains("• ${ArtifactNames.RECOMMENDED_SOLUTION_CSV}"))

            // An edit leaves the result behind the document; the ended run's search best is not shown in its place.
            onEdt { c.setCommonMaxIterations(3) }
            assertEquals("Current Best Solution", onEdt { panel.title })
            assertTrue(onEdt { labels(panel) }.any { it.contains("No solution yet") }, onEdt { labels(panel) }.toString())
        }
    }

    @Test
    @DisplayName("Before any run the solution panel is the current best, with nothing to show")
    fun beforeARunThePanelIsTheCurrentBest() {
        val library = SimoptBundleFixtures.library(SimoptBundleFixtures.simoptJar(bundleDir))
        SimoptAppController("Test", settingsStore = testSettingsStore(), injectedBundleLibrary = library).use { c ->
            val panel = onEdt { CurrentBestSolutionPanel(c) }
            assertEquals("Current Best Solution", onEdt { panel.title })
            assertTrue(onEdt { labels(panel) }.any { it.contains("No solution yet") })
        }
    }
}
