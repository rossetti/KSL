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


package ksl.app.swing.simopt.algorithm

import ksl.app.config.optimization.SolverRegistry
import ksl.app.config.optimization.SolverSpec
import ksl.app.swing.simopt.SimoptAppController
import ksl.app.swing.simopt.testSettingsStore
import ksl.app.swing.simopt.SimoptBundleFixtures
import ksl.app.swing.simopt.steps.AlgorithmStepPanel
import ksl.simopt.solvers.SolverAlgorithm
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Container
import java.nio.file.Path
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.assertEquals

/**
 * The algorithm step's cards, driven through their fields as the user would. Swing panels are built on the event
 * thread; no window is shown.
 */
class AlgorithmCardsTest {

    @TempDir
    lateinit var bundleDir: Path

    private fun <T> onEdt(block: () -> T): T {
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait { result = runCatching(block) }
        // Let the controller's collectors, which run on the event thread, catch up.
        SwingUtilities.invokeAndWait { }
        return result!!.getOrThrow()
    }

    private fun withStep(test: (SimoptAppController, AlgorithmStepPanel) -> Unit) {
        val controller = SimoptAppController(
            "Test", injectedBundleLibrary = SimoptBundleFixtures.library(SimoptBundleFixtures.mm1Jar(bundleDir)),
            settingsStore = testSettingsStore()
        )
        try {
            val panel = onEdt { AlgorithmStepPanel(controller) }
            test(controller, panel)
        } finally {
            onEdt { controller.close() }
        }
    }

    private fun fields(container: Container): List<JTextField> =
        container.components.flatMap { c ->
            listOfNotNull(c as? JTextField) + ((c as? Container)?.let { fields(it) } ?: emptyList())
        }

    /** Types [text] in the card's field at [index] and commits it with Enter. */
    private fun type(card: SolverSpecEditor<*>, index: Int, text: String) {
        val field = fields(card)[index]
        field.text = text
        field.postActionEvent()
    }

    @Test
    @DisplayName("Each card shows its algorithm's draft and gives it back unchanged")
    fun eachCardGivesBackItsDraft() {
        withStep { controller, panel ->
            for (algorithm in SolverRegistry.algorithms) {
                val card = onEdt { panel.cardFor(algorithm) }
                assertEquals(algorithm, card.algorithm)
                assertEquals(controller.draftFor(algorithm), onEdt { card.spec() })
            }
        }
    }

    @Test
    @DisplayName("Editing a card's field changes the chosen algorithm's specification")
    fun editingAFieldChangesTheSpecification() {
        withStep { controller, panel ->
            onEdt { controller.setAlgorithmKind(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING) }
            onEdt { type(panel.cardFor(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING), 0, "12") }
            assertEquals(12, (controller.solverSpec.value as SolverSpec.StochasticHillClimbing).replicationsPerEvaluation)
        }
    }

    @Test
    @DisplayName("A blank cross-entropy elite fraction leaves it to KSLCore, and a value sets it")
    fun blankEliteFractionIsTheDefault() {
        withStep { controller, panel ->
            onEdt { controller.setAlgorithmKind(SolverAlgorithm.CROSS_ENTROPY) }
            val card = onEdt { panel.cardFor(SolverAlgorithm.CROSS_ENTROPY) }
            // The fields in order: replications, the sampler's three, then the elite fraction and the sample size.
            onEdt { type(card, 4, "0.25") }
            assertEquals(0.25, (controller.solverSpec.value as SolverSpec.CrossEntropy).elitePct)
            onEdt { type(card, 4, "") }
            assertEquals(null, (controller.solverSpec.value as SolverSpec.CrossEntropy).elitePct)
        }
    }

    @Test
    @DisplayName("Switching algorithms in the step keeps each card's edits")
    fun switchingKeepsEachCardsEdits() {
        withStep { controller, panel ->
            onEdt { controller.setAlgorithmKind(SolverAlgorithm.R_SPLINE) }
            onEdt { type(panel.cardFor(SolverAlgorithm.R_SPLINE), 0, "6") }
            onEdt { controller.setAlgorithmKind(SolverAlgorithm.SIMULATED_ANNEALING) }
            onEdt { controller.setAlgorithmKind(SolverAlgorithm.R_SPLINE) }
            assertEquals(6, (controller.solverSpec.value as SolverSpec.RSpline).initialNumReps)
            assertEquals(6, onEdt { (panel.cardFor(SolverAlgorithm.R_SPLINE).spec() as SolverSpec.RSpline).initialNumReps })
        }
    }

    @Test
    @DisplayName("A loaded document shows in its algorithm's card")
    fun aLoadedSpecificationShowsInItsCard() {
        withStep { controller, panel ->
            val spec = SolverSpec.RSpline(maxIterations = 40, initialNumReps = 3, sampleSizeGrowthRate = 0.5, maxNumReplications = 90)
            onEdt { controller.setSolverSpec(spec) }
            val card = onEdt { panel.cardFor(SolverAlgorithm.R_SPLINE) }
            assertEquals(listOf("3", "0.5", "90"), onEdt { fields(card).map { it.text } })
        }
    }
}
