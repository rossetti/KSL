package ksl.utilities.distributions.fitting.mixture

import ksl.utilities.distributions.fitting.mixture.partition.JenksPartitionGenerator
import ksl.utilities.distributions.fitting.mixture.refine.NoRefinement
import ksl.utilities.distributions.fitting.mixture.scoring.HeldOutLogLikelihoodCriterion
import ksl.utilities.distributions.fitting.mixture.scoring.MixtureAICCriterion
import ksl.utilities.distributions.fitting.mixture.scoring.MixtureBICCriterion
import ksl.utilities.distributions.fitting.mixture.search.SeparableCMLSelector
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 *  Every fit records the procedure that made it, and running that procedure again on the same data
 *  reproduces the fit.
 */
class MixtureFitProcedureTest {

    private val data = receptionDeskData(300)

    private fun values(results: MixtureModelingResults): Map<Int, Double> =
        results.bestByNumComponents().mapValues { it.value.criterionValue.value }

    @Test
    @DisplayName("A search records its procedure, and repeating it reproduces the fit")
    fun searchRecordsAndReproduces() {
        val modeler = MixtureModeler(data, criterion = MixtureAICCriterion(), minimumGroupSize = 12)
        val results = modeler.fit(1..3)
        val procedure = results.procedure
        assertEquals(listOf(1, 2, 3), procedure.componentCounts)
        assertFalse(procedure.isSpecified)
        assertEquals(12, procedure.minimumGroupSize)
        assertEquals(modeler.criterion.name, procedure.criterion.name)
        assertTrue(procedure.fitter === modeler.fitter)
        assertEquals(listOf("Jenks"), procedure.generators.map { it.name })
        assertEquals(values(results), values(procedure.fit(data)))
    }

    @Test
    @DisplayName("A specified fit records the forced counts only, and repeating it reproduces the fit")
    fun specifiedRecordsTheForcedCounts() {
        val results = MixtureModeler(data).fitSpecified(setOf(3, 2))
        assertTrue(results.procedure.isSpecified)
        assertEquals(setOf(2, 3), results.procedure.componentCounts.toSet())
        val again = results.procedure.fit(data)
        assertEquals(values(results), values(again))
        assertEquals(results.specifiedComponentCounts, again.specifiedComponentCounts)
    }

    @Test
    @DisplayName("A multi-start fit records every generator")
    fun multiStartRecordsEveryGenerator() {
        val results = MixtureModeler(data).fitMultiStart(1..2)
        assertEquals(
            MixtureModeler.defaultMultiStartGenerators().map { it.name },
            results.procedure.generators.map { it.name }
        )
    }

    @Test
    @DisplayName("A procedure that cannot run is refused, as its problem query predicts")
    fun problemsAreRefused() {
        val gens = listOf(JenksPartitionGenerator())
        assertNull(MixtureFitProcedure.problem(5, 3, gens, listOf(1, 2)))
        assertNotNull(MixtureFitProcedure.problem(5, 3, emptyList(), listOf(1, 2)))
        assertNotNull(MixtureFitProcedure.problem(5, 3, gens, emptyList()))
        assertNotNull(MixtureFitProcedure.problem(5, 3, gens, listOf(0, 1)))
        assertNotNull(MixtureFitProcedure.problem(5, 3, gens, listOf(2, 2)))
        assertNotNull(MixtureFitProcedure.problem(0, 3, gens, listOf(1)))
        assertNotNull(MixtureFitProcedure.problem(5, 0, gens, listOf(1)))
        assertFailsWith<IllegalArgumentException> {
            MixtureFitProcedure(
                PDFComponentFitter(), MixtureBICCriterion(), 5, 3, gens, NoRefinement(), SeparableCMLSelector(),
                emptyList(), false
            )
        }
    }

    @Test
    @DisplayName("The counts a sample cannot support are named, with the reason")
    fun infeasibleCountsAreNamed() {
        val procedure = MixtureModeler(data).procedure(1..4)
        val small = data.copyOf(12)
        val infeasible = procedure.infeasibleCounts(small)
        assertTrue(4 in infeasible.keys, infeasible.toString())
        assertFalse(1 in infeasible.keys)
        assertTrue(procedure.infeasibleCounts(data).isEmpty())
        val narrowed = procedure.withComponentCounts(listOf(2), isSpecified = true)
        assertEquals(listOf(2), narrowed.componentCounts)
        assertTrue(narrowed.isSpecified)
        assertTrue(narrowed.generators == procedure.generators)
    }

    @Test
    @DisplayName("A held-out criterion cannot be repeated on simulated data")
    fun heldOutCriterionIsNotRepeatable() {
        val heldOut = MixtureModeler(data, criterion = HeldOutLogLikelihoodCriterion(data.copyOf(50))).procedure()
        assertFalse(heldOut.canRepeatOnSimulatedData)
        assertTrue(MixtureModeler(data).procedure().canRepeatOnSimulatedData)
    }
}
