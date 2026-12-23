package ksl.utilities.distributions.fitting.mixture

import ksl.utilities.distributions.fitting.mixture.partition.JenksPartitionGenerator
import ksl.utilities.distributions.fitting.mixture.refine.BreakShiftRefiner
import ksl.utilities.distributions.fitting.mixture.scoring.HeldOutLogLikelihoodCriterion
import ksl.utilities.distributions.fitting.mixture.scoring.MixtureAICCriterion
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 *  The defaults a fit takes when none are given, and the refusals that keep a fit from running on
 *  nothing.
 */
class MixtureDefaultsTest {

    private val data = receptionDeskData(200)

    @Test
    @DisplayName("The default generators carry no data of their own")
    fun defaultGeneratorsCarryNoData() {
        val generator = MixtureModeler.defaultGenerator()
        assertTrue(generator is JenksPartitionGenerator && !generator.hasTables)
        assertEquals(
            listOf("Jenks", "Quantile", "HistogramValley", "LogJenks"),
            MixtureModeler.defaultMultiStartGenerators().map { it.name }
        )
    }

    @Test
    @DisplayName("The default refiner refines by the fit's criterion, or by BIC when that scores held-out data")
    fun defaultRefinerFollowsTheCriterion() {
        val aic = MixtureAICCriterion()
        assertTrue((MixtureModeler.defaultRefiner(aic) as BreakShiftRefiner).criterion === aic)
        val heldOut = HeldOutLogLikelihoodCriterion(data.copyOf(40))
        assertEquals("BIC", (MixtureModeler.defaultRefiner(heldOut) as BreakShiftRefiner).criterion.name)
    }

    @Test
    @DisplayName("An empty range of counts is refused everywhere with the same message")
    fun emptyRangeIsRefusedEverywhere() {
        val modeler = MixtureModeler(data)
        val messages = listOf(
            assertFailsWith<IllegalArgumentException> { modeler.fit(IntRange.EMPTY) },
            assertFailsWith<IllegalArgumentException> { modeler.fitMultiStart(IntRange.EMPTY) },
            assertFailsWith<IllegalArgumentException> { modeler.plausibleComponentCounts(IntRange.EMPTY) },
            assertFailsWith<IllegalArgumentException> { MixtureBootstrap.componentCountFrequency(data, 2, IntRange.EMPTY) },
            assertFailsWith<IllegalArgumentException> { MixtureModeler.defaultNumComponentsRange = IntRange.EMPTY }
        ).map { it.message }
        assertEquals(1, messages.toSet().size, messages.toString())
        assertEquals(1..5, MixtureModeler.defaultNumComponentsRange)
    }

    @Test
    @DisplayName("A range that can be read only once is read once")
    fun singleUseRangeIsReadOnce() {
        val once = sequenceOf(1, 2, 3).constrainOnce().asIterable()
        val results = MixtureModeler(data).fit(once)
        assertEquals(listOf(1, 2, 3), results.procedure.componentCounts)
        assertEquals(setOf(1, 2, 3), results.bestByNumComponents().keys)
    }

    @Test
    @DisplayName("The cache figures of a fit are that fit's own")
    fun cacheFiguresArePerFit() {
        val modeler = MixtureModeler(data)
        val first = modeler.fit(1..3)
        val second = modeler.fit(1..3)
        assertEquals(first.hits + first.misses, second.hits + second.misses)
        assertEquals(0, second.misses)
        assertEquals(1.0, second.cacheHitRate)
        assertFalse(first.cacheHitRate == 1.0)
    }
}
