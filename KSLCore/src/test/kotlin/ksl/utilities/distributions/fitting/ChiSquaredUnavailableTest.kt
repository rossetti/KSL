package ksl.utilities.distributions.fitting

import ksl.utilities.distributions.DiscretePMFInRangeDistributionIfc
import ksl.utilities.io.report.extensions.toReport
import ksl.utilities.io.report.toText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 *  A chi-squared test with fewer than one degree of freedom (too few bins for the parameters estimated)
 *  has no p-value: it is `NaN`, the check says so, and the summary and reports say "not available"
 *  instead of throwing.
 */
class ChiSquaredUnavailableTest {

    private val counts = intArrayOf(2, 6, 3, 2, 4, 4, 2, 3, 4, 2, 4, 4, 2, 5, 5, 4, 3, 4, 4, 4)
    private val countData = DoubleArray(counts.size) { counts[it].toDouble() }
    private val fiveValues = doubleArrayOf(145.0, 170.0, 210.0, 160.0, 235.0)

    private fun discreteFits(): List<DiscretePMFGoodnessOfFit> {
        val modeler = PMFModeler(counts)
        return modeler.estimateParameters(modeler.defaultEstimators).mapNotNull { er ->
            val params = er.parameters
            val dist = if (er.success && params != null)
                PMFModeler.createDistribution(params) as? DiscretePMFInRangeDistributionIfc else null
            dist?.let { DiscretePMFGoodnessOfFit(countData, it, numEstimatedParameters = er.estimator.names.size) }
        }
    }

    private fun continuousFits(): Pair<PDFModeler, PDFModelingResults> {
        val modeler = PDFModeler(fiveValues)
        return modeler to modeler.estimateAndEvaluateScores()
    }

    @Test
    fun aDiscreteCandidateWithNoDegreesOfFreedomHasNoPValue() {
        val fits = discreteFits()
        val binomials = fits.filter { it.distribution.toString().startsWith("Binomial") }
        assertEquals(2, binomials.size)
        for (b in binomials) {
            assertTrue(b.chiSquaredTestDOF < 1)
            assertFalse(b.isChiSquaredTestAvailable)
            assertTrue(b.chiSquaredPValue.isNaN())
            assertTrue(b.chiSquaredTestStatistic.isFinite(), "the statistic is still computed")
        }
        val poisson = fits.single { it.distribution.toString().startsWith("Poisson") }
        assertTrue(poisson.isChiSquaredTestAvailable)
        assertEquals(0.042849860443735954, poisson.chiSquaredPValue)
    }

    @Test
    fun eachContinuousCandidateHasAPValueExactlyWhenItHasADegreeOfFreedom() {
        val (_, results) = continuousFits()
        var unavailable = 0
        for (r in results.scoringResults) {
            val gof = ContinuousCDFGoodnessOfFit(fiveValues, r.distribution, numEstimatedParameters = r.numberOfParameters)
            assertEquals(gof.chiSquaredTestDOF >= 1, gof.isChiSquaredTestAvailable, r.name)
            if (gof.isChiSquaredTestAvailable) {
                assertTrue(gof.chiSquaredPValue in 0.0..1.0, r.name)
            } else {
                unavailable++
                assertTrue(gof.chiSquaredPValue.isNaN(), r.name)
            }
        }
        assertTrue(unavailable > 0, "the five values should leave some candidate without a test")
    }

    @Test
    fun theSummaryAndTheReportsSayNotAvailable() {
        val modeler = PMFModeler(counts)
        for (b in discreteFits().filter { !it.isChiSquaredTestAvailable }) {
            val summary = b.chiSquaredTestResults()
            assertTrue(summary.contains("not available"), summary)
            assertFalse(summary.contains("reject", ignoreCase = true), summary)
            val text = b.toReport(modeler).toText()
            assertTrue(text.contains("not available"), "discrete report")
        }
        val (pdfModeler, results) = continuousFits()
        val text = results.toReport(pdfModeler, allGOF = true).toText()
        assertTrue(text.contains("not available"), "continuous report")
    }

    /**
     *  On a tiny sample a Binomial estimator can estimate fewer than one trial; the estimate is then
     *  reported as unsuccessful, so building every successful estimate's distribution does not throw.
     */
    @Test
    fun aBinomialEstimateWithFewerThanOneTrialIsNotASuccess() {
        for (sample in listOf(intArrayOf(0, 0, 1), intArrayOf(0, 1, 0, 1), intArrayOf(0, 0, 0, 1))) {
            val modeler = PMFModeler(sample)
            for (er in modeler.estimateParameters(modeler.defaultEstimators)) {
                val params = er.parameters
                if (er.success && params != null) {
                    val n = if (params.rvType == ksl.utilities.random.rvariable.RVType.Binomial)
                        params.doubleParameter("numTrials") else Double.NaN
                    PMFModeler.createDistribution(params)
                        ?: error("${sample.toList()}: ${er.estimator} succeeded without a distribution (numTrials $n)")
                }
            }
        }
    }
}
