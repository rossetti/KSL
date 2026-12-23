package ksl.utilities.distributions.fitting.mixture

import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 *  A bootstrap accounts for every resample: each is fitted, infeasible, or fitted to no mixture, and
 *  a fault inside a resample's fit surfaces rather than being counted as a failure. A tie for the
 *  modal count goes to the smaller count.
 */
class MixtureBootstrapAccountingTest {

    /** A fitter that fails on the given new sample, standing in for a defect inside a fit. */
    private class FailingFitter(private val failOn: Int) : ComponentFitterIfc {
        private val inner = PDFComponentFitter()
        private var numSamples = 0
        private var failing = false

        override fun forNewSample(): ComponentFitterIfc {
            numSamples++
            failing = numSamples == failOn
            return this
        }

        override fun fitGroup(sortedData: DoubleArray, startIndex: Int, endIndex: Int): GroupFitResult {
            check(!failing) { "a defect inside the fit" }
            return inner.fitGroup(sortedData, startIndex, endIndex)
        }
    }

    @Test
    @DisplayName("Every resample is fitted or counted as a failure of a named kind")
    fun everyResampleIsAccountedFor() {
        // forty observations support four components only when the resample keeps enough distinct values
        val data = receptionDeskData(40, 5)
        val procedure = MixtureModeler(data, minimumGroupSize = 8, minimumDistinctValues = 8).procedure(listOf(4))
        val results = MixtureBootstrap.componentCountFrequency(data, procedure, 30, streamNum = 9)
        assertEquals(30, results.numSamples)
        assertEquals(results.numFailedResamples, results.failuresByKind.values.sum())
        assertEquals(results.numSamples, results.numFitted + results.numFailedResamples)
        assertTrue((results.failuresByKind[BootstrapFailure.INFEASIBLE] ?: 0) > 0, results.failuresByKind.toString())
    }

    @Test
    @DisplayName("A fault inside a resample's fit surfaces")
    fun faultInsideAFitSurfaces() {
        val data = receptionDeskData(150)
        assertFailsWith<IllegalStateException> {
            MixtureBootstrap.componentCountFrequency(
                data, numBootstrapSamples = 4, numComponentsRange = 1..2, fitter = { FailingFitter(2) }, streamNum = 4
            )
        }
    }

    @Test
    @DisplayName("A tie for the modal count goes to the smaller count")
    fun tieGoesToTheSmallerCount() {
        val data = receptionDeskData(60)
        var checked = false
        for (stream in 1..40) {
            val results = MixtureBootstrap.componentCountFrequency(data, 2, 1..3, streamNum = stream)
            val counts = results.componentCountFrequency.values
            if (results.numFitted == 2 && counts.size == 2) {
                assertEquals(counts.min().toInt(), results.modalComponentCount)
                checked = true
                break
            }
        }
        assertTrue(checked, "no pair of resamples disagreed; widen the search")
    }

    @Test
    @DisplayName("An empty range of counts is refused")
    fun emptyRangeIsRefused() {
        val data = receptionDeskData(60)
        assertFailsWith<IllegalArgumentException> { MixtureBootstrap.componentCountFrequency(data, 2, IntRange.EMPTY) }
    }
}
