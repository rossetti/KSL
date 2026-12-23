package ksl.utilities.distributions.fitting.mixture

import ksl.utilities.distributions.fitting.mixture.refine.NoRefinement
import ksl.utilities.distributions.fitting.mixture.scoring.MixtureAICCriterion
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 *  Fits run separately, one worker per count, combine into the result one fit over all the counts
 *  would have given, and parts that do not belong together are refused.
 */
class CombineResultsTest {

    private val data = receptionDeskData(300)
    private val modeler = MixtureModeler(data)

    private fun values(results: MixtureModelingResults): List<Pair<Int, Double>> =
        results.results.map { it.candidate.numComponents to it.criterionValue.value }

    @Test
    @DisplayName("Searched parts combine into the sequential search")
    fun searchedPartsCombine() {
        val whole = modeler.procedure(1..3)
        val parts = listOf(modeler.procedure(listOf(3)).fit(data), modeler.procedure(listOf(1, 2)).fit(data))
        val combined = MixtureModelingResults.combine(parts, whole)
        val sequential = whole.fit(data)
        assertEquals(values(sequential), values(combined))
        assertEquals(sequential.rejectedGroupCounts, combined.rejectedGroupCounts)
        assertEquals(sequential.groupFitsByGroupCount.keys, combined.groupFitsByGroupCount.keys)
        assertEquals(parts.sumOf { it.hits }, combined.hits)
        assertEquals(parts.sumOf { it.misses }, combined.misses)
        assertEquals(whole, combined.procedure)
        assertNull(combined.specifiedComponentCounts)
    }

    @Test
    @DisplayName("Specified parts combine, keeping one one-component fit")
    fun specifiedPartsCombine() {
        val whole = modeler.procedure(listOf(2, 3), isSpecified = true)
        val parts = listOf(
            modeler.procedure(listOf(2), isSpecified = true).fit(data),
            modeler.procedure(listOf(3), isSpecified = true).fit(data)
        )
        val combined = MixtureModelingResults.combine(parts, whole)
        val sequential = modeler.fitSpecified(setOf(2, 3))
        assertEquals(values(sequential), values(combined))
        assertEquals(setOf(2, 3), combined.specifiedComponentCounts)
        assertEquals(sequential.best?.candidate?.numComponents, combined.best?.candidate?.numComponents)
    }

    @Test
    @DisplayName("Parts that do not belong together are refused, as the problem query predicts")
    fun mismatchedPartsAreRefused() {
        val whole = modeler.procedure(1..3)
        val one = modeler.procedure(listOf(1)).fit(data)
        val two = modeler.procedure(listOf(2)).fit(data)
        val three = modeler.procedure(listOf(3)).fit(data)
        val oneAgain = modeler.procedure(listOf(1, 2)).fit(data)
        val otherData = MixtureModeler(receptionDeskData(300, 2)).procedure(listOf(3)).let {
            it.fit(receptionDeskData(300, 2))
        }
        val otherCriterion = MixtureModeler(data, criterion = MixtureAICCriterion()).procedure(listOf(3)).fit(data)
        val cases = listOf(
            emptyList(),
            listOf(one, two),
            listOf(one, oneAgain, three),
            listOf(one, two, otherData),
            listOf(one, two, otherCriterion),
            listOf(one, two, modeler.procedure(listOf(3), isSpecified = true).fit(data))
        )
        for (parts in cases) {
            assertNotNull(MixtureModelingResults.combineProblem(parts, whole), "parts $parts were accepted")
            assertFailsWith<IllegalArgumentException> { MixtureModelingResults.combine(parts, whole) }
        }
        assertNull(MixtureModelingResults.combineProblem(listOf(one, two, three), whole))
    }

    @Test
    @DisplayName("Parts made by another generator, refiner, selector or fitter than the procedure are refused")
    fun partsOfAnotherProcedureAreRefused() {
        val whole = modeler.procedure(1..2)
        val jenksParts = listOf(modeler.procedure(listOf(1)).fit(data), modeler.procedure(listOf(2)).fit(data))
        val multiStart = modeler.procedure(1..2, generators = MixtureModeler.defaultMultiStartGenerators())
        assertNotNull(MixtureModelingResults.combineProblem(jenksParts, multiStart))
        val unrefined = listOf(modeler.procedure(listOf(1)).fit(data), modeler.procedure(listOf(2), refiner = NoRefinement()).fit(data))
        assertNotNull(MixtureModelingResults.combineProblem(unrefined, whole))
        val otherFitter = MixtureModeler(data, fitter = WindowedComponentFitter(PDFComponentFitter(), 0.1))
            .procedure(listOf(2)).fit(data)
        assertNotNull(MixtureModelingResults.combineProblem(listOf(jenksParts[0], otherFitter), whole))
        assertNull(MixtureModelingResults.combineProblem(jenksParts, whole))
    }
}
