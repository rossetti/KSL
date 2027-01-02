/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2027  Manuel D. Rossetti, rossetti@uark.edu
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
package ksl.utilities.distributions.fitting.mixture

import ksl.utilities.distributions.fitting.mixture.scoring.MixtureAICCriterion
import ksl.utilities.distributions.fitting.mixture.scoring.MixtureHannanQuinnCriterion
import ksl.utilities.distributions.fitting.mixture.scoring.MixtureCriterionIfc
import ksl.utilities.io.report.extensions.asMarkdown
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 *  A fit on fewer observations than a reported criterion needs reports the criteria the sample
 *  supports, and the criterion's own query says which those are.
 */
class SmallSampleCriteriaTest {

    /** Ten observations in two well separated groups of five, so one and two components are feasible. */
    private val data = doubleArrayOf(1.0, 1.2, 1.4, 1.7, 1.9, 10.1, 10.4, 10.6, 10.9, 11.3)

    @Test
    @DisplayName("Each criterion says how many observations it needs")
    fun criteriaReportTheirMinimumObservations() {
        assertEquals(16, MixtureHannanQuinnCriterion().minimumObservations)
        assertEquals(1, MixtureAICCriterion().minimumObservations)
    }

    @Test
    @DisplayName("The reported criteria of a fit on 5 to 15 observations leave out Hannan-Quinn")
    fun smallSampleReportedCriteriaLeaveOutHannanQuinn() {
        val fifteen = data + doubleArrayOf(20.2, 20.5, 20.7, 21.0, 21.4)
        for (sample in listOf(data.copyOf(5), data, fifteen)) {
            val n = sample.size
            val results = MixtureModeler(sample).fit(1..(n / 5))
            val names = results.reportedCriteria().map { it.name }
            assertFalse("HQC" in names, "n = $n: $names")
            assertTrue("BIC" in names, "n = $n: $names")
        }
        val sixteen = fifteen + doubleArrayOf(21.8)
        assertTrue("HQC" in MixtureModeler(sixteen).fit(1..3).reportedCriteria().map { it.name })
    }

    @Test
    @DisplayName("A fit on ten observations builds its profile, count evidence and report")
    fun smallSampleFitBuildsItsProfileEvidenceAndReport() {
        val results = MixtureModeler(data).fit(1..2)
        assertEquals(setOf(1, 2), results.criterionProfile().values.first().keys)
        assertEquals(2, results.componentCountEvidence().rows.size)
        assertTrue(results.componentCountAgreement().isNotEmpty())
        assertTrue(results.criterionProfileAsDataFrame().rowsCount() > 0)
        assertTrue(results.asMarkdown().isNotBlank())
    }

    @Test
    @DisplayName("Hannan-Quinn asked for on a small sample still fails, as its query predicts")
    fun hannanQuinnPassedInStillFails() {
        val results = MixtureModeler(data).fit(1..2)
        val hqc = MixtureHannanQuinnCriterion()
        assertTrue(data.size < hqc.minimumObservations)
        assertFailsWith<IllegalArgumentException> { results.criterionProfile(listOf(hqc)) }
    }

    @Test
    @DisplayName("A fit where no count could be fitted builds its summary, profile and report")
    fun fitWithNoFeasibleCountBuildsItsSummaryAndReport() {
        val results = MixtureModeler(data).fit(3..5)
        assertTrue(results.bestByNumComponents().isEmpty())
        assertTrue(results.reportedCriteria().isEmpty())
        assertTrue(results.criterionProfile().isEmpty())
        assertTrue(results.toString().isNotBlank())
        assertTrue(results.asMarkdown().contains("No candidate was fitted"))
    }

    @Test
    @DisplayName("A modeler ranked by Hannan-Quinn refuses a sample smaller than it needs, before fitting")
    fun hannanQuinnRankingRefusesASmallSampleUpFront() {
        val refused = assertFailsWith<IllegalArgumentException> {
            MixtureModeler(data, criterion = MixtureHannanQuinnCriterion())
        }
        assertTrue(refused.message!!.contains("16"), refused.message)
        val modeler = MixtureModeler(data)
        val base = modeler.procedure(1..2)
        val hqc = MixtureHannanQuinnCriterion()
        val ranked = MixtureFitProcedure(
            base.fitter, hqc, base.minimumGroupSize, base.minimumDistinctValues, base.generators,
            MixtureModeler.defaultRefiner(hqc), base.selector, base.componentCounts, base.isSpecified
        )
        assertFailsWith<IllegalArgumentException> { modeler.testComponentCount(1, numReplicates = 19, procedure = ranked) }
        assertFailsWith<IllegalArgumentException> { MixtureBootstrap.componentCountFrequency(data, ranked, 5) }
        assertFailsWith<IllegalArgumentException> {
            MixtureBootstrap.componentCountFrequency(data, 5, 1..2, criterion = MixtureHannanQuinnCriterion())
        }
    }

    @Test
    @DisplayName("A criterion refuses a small sample even when the log-likelihood is unusable")
    fun minimumIsCheckedBeforeTheLogLikelihood() {
        val candidate = MixtureModeler(data).fit(1..1).bestByNumComponents().getValue(1).candidate
        // Far enough into the tail that every density underflows to zero.
        val farAway = DoubleArray(10) { 1.0e6 + it }
        val criterion: MixtureCriterionIfc = MixtureHannanQuinnCriterion()
        assertFailsWith<IllegalArgumentException> { criterion.evaluate(candidate, farAway) }
    }
}
