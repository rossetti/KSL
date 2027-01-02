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

import ksl.app.config.optimization.AcquisitionOptimizerSpec
import ksl.app.config.optimization.AcquisitionSpec
import ksl.app.config.optimization.BoundarySpec
import ksl.app.config.optimization.ConfirmationSpec
import ksl.app.config.optimization.CrossoverSpec
import ksl.app.config.optimization.HyperparameterSpec
import ksl.app.config.optimization.IncumbentSpec
import ksl.app.config.optimization.InertiaSpec
import ksl.app.config.optimization.InitialDesignSpec
import ksl.app.config.optimization.KernelSpec
import ksl.app.config.optimization.MutationSpec
import ksl.app.config.optimization.RandomRestartSpec
import ksl.app.config.optimization.SelectionSpec
import ksl.app.config.optimization.SolverRegistry
import ksl.app.config.optimization.SolverSpec
import ksl.app.config.optimization.SurrogateSpec
import ksl.app.config.optimization.VelocityInitializerSpec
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
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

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

    /** Every setting of each new algorithm changed from its default, in two specifications that between them choose
     *  every operator, inertia, acquisition and hyperparameter variant. */
    private val changedSpecs: List<SolverSpec> = listOf(
        SolverSpec.GeneticAlgorithm(
            maxIterations = 40, replicationsPerEvaluation = 7, populationSize = 12,
            selection = SelectionSpec.Tournament(5), crossover = CrossoverSpec.Blend(0.3),
            mutation = MutationSpec.Gaussian(0.2, 0.3), crossoverRate = 0.7, mutationRate = 0.25, eliteCount = 2
        ),
        SolverSpec.GeneticAlgorithm(
            maxIterations = 40, selection = SelectionSpec.Rank(1.8), crossover = CrossoverSpec.Uniform(0.4),
            mutation = MutationSpec.UniformReset(0.15)
        ),
        SolverSpec.GeneticAlgorithm(
            maxIterations = 40, selection = SelectionSpec.RouletteWheel, crossover = CrossoverSpec.SinglePoint
        ),
        SolverSpec.ParticleSwarm(
            maxIterations = 40, replicationsPerEvaluation = 6, swarmSize = 14,
            inertia = InertiaSpec.LinearDecreasing(0.8, 0.3), cognitiveCoefficient = 1.2, socialCoefficient = 1.7,
            boundary = BoundarySpec.REFLECT, velocityInitializer = VelocityInitializerSpec.UNIFORM_RANDOM,
            vMaxFraction = 0.4, diameterStopping = false, diameterThreshold = 0.01,
            commonRandomNumbersWithinIteration = true
        ),
        SolverSpec.ParticleSwarm(maxIterations = 40, inertia = InertiaSpec.Constant(0.6)),
        SolverSpec.BayesianOptimization(
            maxIterations = 40, replicationsPerEvaluation = 5, initialDesignSize = 8,
            initialDesign = InitialDesignSpec.RANDOM_FEASIBLE,
            surrogate = SurrogateSpec.GaussianProcess(KernelSpec.MATERN52, 2.0, 0.5, 1e-6),
            hyperparameters = HyperparameterSpec.MaximumLikelihood(4, 0.1, 3.0),
            acquisition = AcquisitionSpec.LowerConfidenceBound(1.5),
            acquisitionOptimizer = AcquisitionOptimizerSpec(256, 3, 0.2),
            incumbent = IncumbentSpec.BEST_OBSERVED, refitEvery = 2, maxArchiveSize = 40
        ),
        SolverSpec.BayesianOptimization(
            maxIterations = 40, hyperparameters = HyperparameterSpec.Fixed(0.5),
            acquisition = AcquisitionSpec.ProbabilityOfImprovement(0.01)
        ),
        SolverSpec.BayesianOptimization(maxIterations = 40, acquisition = AcquisitionSpec.ExpectedImprovement(0.02)),
        SolverSpec.Isc(
            maxIterations = 40, replicationsPerEvaluation = 4, deltaC = 0.5, deltaL = 0.25, skipGlobalPhase = true,
            globalBudget = 300, maxLocalPhaseReplications = 900, maxCleanUpReplicationsPerSystem = 400
        )
    )

    @Test
    @DisplayName("Each new card shows every setting of a loaded specification and reads it back unchanged")
    fun newCardsReadBackEverySetting() {
        withStep { controller, panel ->
            for (spec in changedSpecs) {
                val algorithm = SolverRegistry.entryFor(spec).algorithm
                onEdt { controller.setSolverSpec(spec) }
                val card = onEdt { panel.cardFor(algorithm) }
                // Committing a field reads every field; a setting the card does not show would change the draft.
                onEdt {
                    fields(card).forEach { it.postActionEvent() }
                }
                // The step around the card names the solver; the card's own settings are what is compared.
                val edited = assertNotNull(controller.solverSpec.value)
                assertEquals(spec, edited.withCommonSettings(edited.maxIterations, edited.streamNum, null,
                    edited.startingPoint, edited.randomRestart), spec.toString())
                assertEquals(edited, onEdt { card.spec() })
            }
        }
    }

    @Test
    @DisplayName("Choosing an operator in the genetic algorithm card gives it its default parameter")
    fun choosingAnOperatorGivesItsDefault() {
        withStep { controller, panel ->
            onEdt { controller.setAlgorithmKind(SolverAlgorithm.GENETIC_ALGORITHM) }
            val card = onEdt { panel.cardFor(SolverAlgorithm.GENETIC_ALGORITHM) }
            onEdt { (combos(card)[0] as JComboBox<*>).selectedIndex = 1 }
            assertEquals(SelectionSpec.Rank(), (controller.solverSpec.value as SolverSpec.GeneticAlgorithm).selection)
        }
    }

    @Test
    @DisplayName("The restart editor keeps a loaded block size and confirmation when its other fields are edited")
    fun restartEditorKeepsItsAdvancedOptions() {
        val loaded = RandomRestartSpec(4, 3, 5000, ConfirmationSpec(2, 20, 0.95, 4, 10))
        var reported: RandomRestartSpec? = null
        val editor = onEdt { RandomRestartEditor(loaded) { reported = it } }
        assertEquals(loaded, onEdt { editor.value })
        onEdt { fields(editor)[0].text = "6" }
        assertEquals(loaded.copy(maxNumRestarts = 6), reported)
        val unconfirmed = RandomRestartSpec(2, 2)
        onEdt { editor.setValue(unconfirmed) }
        assertEquals(unconfirmed, onEdt { editor.value })
    }

    @Test
    @DisplayName("A field that does not read keeps a drop-down's choice out of the specification, says so, and the summary follows the specification")
    fun anUnreadableFieldIsShownAndTheSummaryFollowsTheSpecification() {
        withStep { controller, panel ->
            onEdt { controller.setAlgorithmKind(SolverAlgorithm.BAYESIAN_OPTIMIZATION) }
            val card = onEdt { panel.cardFor(SolverAlgorithm.BAYESIAN_OPTIMIZATION) }
            onEdt { type(card, 0, "3x") }
            onEdt { combos(card)[1].selectedIndex = 1 }
            val spec = controller.solverSpec.value as SolverSpec.BayesianOptimization
            assertEquals(KernelSpec.RBF, (spec.surrogate as SurrogateSpec.GaussianProcess).kernel)
            assertTrue(onEdt { card.hasUnreadableField })
            assertTrue(onEdt { card.summary() }.contains("RBF"), onEdt { card.summary() })
            onEdt { type(card, 0, "12") }
            val fixed = controller.solverSpec.value as SolverSpec.BayesianOptimization
            assertEquals(KernelSpec.MATERN52, (fixed.surrogate as SurrogateSpec.GaussianProcess).kernel)
            assertEquals(12, fixed.replicationsPerEvaluation)
            assertFalse(onEdt { card.hasUnreadableField })
        }
    }

    @Test
    @DisplayName("Skipping ISC's global phase commits even when the disabled global budget does not read")
    fun skippingTheGlobalPhaseIgnoresTheBudgetField() {
        withStep { controller, panel ->
            onEdt { controller.setAlgorithmKind(SolverAlgorithm.ISC) }
            val card = onEdt { panel.cardFor(SolverAlgorithm.ISC) }
            onEdt { type(card, 1, "lots") }
            onEdt { checkBoxes(card).first().doClick() }
            assertTrue((controller.solverSpec.value as SolverSpec.Isc).skipGlobalPhase)
        }
    }

    @Test
    @DisplayName("The restart editor starts a cleared document from the default block size and no confirmation")
    fun restartEditorClearsItsAdvancedOptions() {
        val editor = onEdt { RandomRestartEditor(RandomRestartSpec(4, 3, 5000, ConfirmationSpec(topK = 5))) }
        onEdt { editor.setValue(null) }
        onEdt { checkBoxes(editor).first().doClick() }
        val ticked = assertNotNull(onEdt { editor.value })
        assertEquals(ksl.simopt.solvers.concurrent.ConcurrentRunOptions.DEFAULT_SUBSTREAM_BLOCK_SIZE, ticked.substreamBlockSize)
        assertEquals(null, ticked.confirmation)
        onEdt { editor.setValue(RandomRestartSpec(2, 2, 700, ConfirmationSpec(topK = 5))) }
        onEdt { editor.setValue(RandomRestartSpec(2, 2)) }
        onEdt { checkBoxes(editor)[1].doClick() }
        assertEquals(ConfirmationSpec(), onEdt { editor.value }?.confirmation)
    }

    @Test
    @DisplayName("The restart editor does not report the restart off while a field is being retyped")
    fun restartEditorDoesNotReportOffWhileTyping() {
        val reported = mutableListOf<RandomRestartSpec?>()
        val editor = onEdt { RandomRestartEditor(RandomRestartSpec(4, 3)) { reported += it } }
        onEdt { fields(editor)[1].text = "" }
        onEdt { fields(editor)[1].text = "4" }
        assertEquals(listOf<RandomRestartSpec?>(RandomRestartSpec(4, 4)), reported)
    }

    private fun checkBoxes(container: Container): List<JCheckBox> =
        container.components.flatMap { c ->
            listOfNotNull(c as? JCheckBox) + ((c as? Container)?.let { checkBoxes(it) } ?: emptyList())
        }

    private fun combos(container: Container): List<JComboBox<*>> =
        container.components.flatMap { c ->
            listOfNotNull(c as? JComboBox<*>) + ((c as? Container)?.let { combos(it) } ?: emptyList())
        }
}
