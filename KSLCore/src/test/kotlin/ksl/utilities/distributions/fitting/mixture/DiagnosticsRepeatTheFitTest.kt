package ksl.utilities.distributions.fitting.mixture

import ksl.utilities.distributions.fitting.mixture.scoring.HeldOutLogLikelihoodCriterion
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 *  A diagnostic that refits repeats the fit it diagnoses: the baseline's counts, whether they were
 *  forced, its minimums, generators, refiner, fitter and criterion.
 */
class DiagnosticsRepeatTheFitTest {

    private val data = receptionDeskData(240)

    @Test
    @DisplayName("Fit adequacy on a specified baseline repeats the forced count and the baseline's minimums")
    fun adequacyRepeatsASpecifiedFit() {
        val spy = SpyGenerator()
        val modeler = MixtureModeler(data, minimumGroupSize = 15)
        val baseline = modeler.fitSpecified(setOf(3), generator = spy)
        spy.calls.clear()
        val adequacy = modeler.assessFitAdequacy(baseline, numReplicates = 3, streamNum = 5)
        assertTrue(adequacy != null)
        assertTrue(spy.calls.isNotEmpty(), "the replicates must use the baseline's generator")
        assertEquals(setOf(1, 3), spy.calls.map { it.numGroups }.toSet())
        assertTrue(spy.calls.all { it.minimumGroupSize == 15 }, spy.calls.toString())
    }

    @Test
    @DisplayName("Fit adequacy refines each replicate with the baseline's refiner")
    fun adequacyUsesTheBaselineRefiner() {
        val refiner = SpyRefiner()
        val modeler = MixtureModeler(data)
        val baseline = modeler.fit(1..2, refiner = refiner)
        refiner.numRefinements = 0
        modeler.assessFitAdequacy(baseline, numReplicates = 2, streamNum = 5)
        assertTrue(refiner.numRefinements > 0)
    }

    @Test
    @DisplayName("The count test fits the hypothesised count once on the original data")
    fun countTestFitsTheHypothesisOnce() {
        val spy = SpyGenerator()
        val modeler = MixtureModeler(data)
        val procedure = modeler.procedure(generators = listOf(spy))
        val numReplicates = 2
        val test = modeler.testComponentCount(2, numReplicates = numReplicates, procedure = procedure, streamNum = 7)
        assertTrue(test != null)
        // the forced counts, and the one-component fit every forced fit makes alongside
        assertEquals(setOf(1, 2, 3), spy.calls.map { it.numGroups }.toSet())
        // every replicate of this sample size can be fitted at both counts, so the generator is asked
        // for two groups once for the original data and once per replicate
        assertEquals(numReplicates, test!!.numReplicates)
        assertEquals(1 + numReplicates, spy.calls.count { it.numGroups == 2 })
    }

    @Test
    @DisplayName("Partition stability refits with the baseline's fitter, on a new sample")
    fun stabilityUsesTheBaselineFitter() {
        val fitter = SpyFitter()
        val modeler = MixtureModeler(data, fitter = fitter)
        val baseline = modeler.fit(1..3)
        fitter.numNewSamples = 0
        fitter.numGroupFits = 0
        modeler.partitionStability(baseline)
        assertEquals(1, fitter.numNewSamples)
        assertTrue(fitter.numGroupFits > 0)
    }

    @Test
    @DisplayName("A forced count cannot be bootstrapped; a search can")
    fun bootstrapRefusesForcedCounts() {
        val modeler = MixtureModeler(data)
        val specified = modeler.fit(2)
        val searched = modeler.fit(1..2)
        assertFalse(modeler.canBootstrapComponentCount(specified))
        assertTrue(modeler.canBootstrapComponentCount(searched))
        assertFailsWith<IllegalArgumentException> { modeler.bootstrapComponentCount(specified, 2) }
        assertFailsWith<IllegalArgumentException> { modeler.parametricBootstrapComponentCount(specified, 2) }
        assertFailsWith<IllegalArgumentException> { MixtureBootstrap.componentCountFrequency(data, specified.procedure, 2) }
    }

    @Test
    @DisplayName("A baseline fitted to other data is refused")
    fun baselineForOtherDataIsRefused() {
        val baseline = MixtureModeler(receptionDeskData(240, streamNum = 2)).fit(1..2)
        val modeler = MixtureModeler(data)
        assertFalse(modeler.isBaselineFor(baseline))
        assertFailsWith<IllegalArgumentException> { modeler.assessFitAdequacy(baseline, 2) }
        assertFailsWith<IllegalArgumentException> { modeler.partitionStability(baseline) }
        assertFailsWith<IllegalArgumentException> { modeler.bootstrapComponentCount(baseline, 2) }
    }

    @Test
    @DisplayName("A fit ranked on held-out data is not repeated on simulated data")
    fun heldOutFitIsNotSimulated() {
        val modeler = MixtureModeler(data, criterion = HeldOutLogLikelihoodCriterion(receptionDeskData(60, 3)))
        val baseline = modeler.fit(1..2)
        assertFailsWith<IllegalArgumentException> { modeler.assessFitAdequacy(baseline, 2) }
        assertFailsWith<IllegalArgumentException> { modeler.parametricBootstrapComponentCount(baseline, 2) }
        assertFailsWith<IllegalArgumentException> { modeler.testComponentCount(1, 2, procedure = modeler.procedure()) }
        // resampling the real data is still allowed
        assertEquals(2, modeler.bootstrapComponentCount(baseline, 2, streamNum = 4).numSamples)
    }

    @Test
    @DisplayName("A repeated forced fit recommends a forced count, where a search over the same counts need not")
    fun aForcedCountIsNotSearchedAway() {
        // one-component data, where a search over one and three components recommends one
        val sample = ksl.utilities.random.rvariable.NormalRV(10.0, 4.0, streamNum = 3).sample(240)
        val modeler = MixtureModeler(sample)
        val forced = modeler.procedure(listOf(3), isSpecified = true)
        val searched = modeler.procedure(listOf(1, 3), isSpecified = false)
        assertEquals(3, repeatProcedureOn(forced, sample, null).first!!.candidate.numComponents)
        assertEquals(1, repeatProcedureOn(searched, sample, null).first!!.candidate.numComponents)
    }
}
