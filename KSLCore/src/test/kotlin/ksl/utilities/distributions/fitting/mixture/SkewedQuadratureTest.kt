package ksl.utilities.distributions.fitting.mixture

import ksl.utilities.distributions.ContinuousDistributionIfc
import ksl.utilities.distributions.Gamma
import ksl.utilities.distributions.Lognormal
import ksl.utilities.distributions.Normal
import ksl.utilities.distributions.Weibull
import ksl.utilities.random.rvariable.RVType
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 *  Skewed components must integrate on the quadrature grid, so that the distances computed on it
 *  are measured rather than refused. Each case compares a mixture against itself: the distance must
 *  be zero and the grid's mass must match the mass the distribution function spans.
 */
class SkewedQuadratureTest {

    private fun integrates(components: List<ContinuousDistributionIfc>, types: List<RVType>) {
        val w = DoubleArray(components.size) { 1.0 / components.size }
        val result = RecoveryMeasures.compare(w, components, types, w, components, types)
        assertTrue(
            result.quadratureError <= RecoveryMeasures.maxQuadratureError,
            "the quadrature error was ${result.quadratureError} for $components"
        )
        assertEquals(0.0, result.hellinger, 1.0e-9)
        val self = DensityQuadrature.hellinger(w, components, w, components)
        assertNotNull(self, "the distance was refused for $components")
    }

    @Test
    @DisplayName("A gamma with an unbounded density at zero integrates")
    fun gammaWithUnboundedDensityIntegrates() {
        integrates(listOf(Gamma(0.5, 0.01), Normal(500.0, 2500.0)), listOf(RVType.Gamma, RVType.Normal))
    }

    @Test
    @DisplayName("Gammas of shape 0.2 and 0.05 integrate, alone and in a mixture")
    fun smallShapeGammasIntegrate() {
        integrates(listOf(Gamma(0.2, 1.0)), listOf(RVType.Gamma))
        integrates(listOf(Gamma(0.05, 2.0), Normal(30.0, 9.0)), listOf(RVType.Gamma, RVType.Normal))
        assertEquals(0.0, RecoveryMeasures.componentHellinger(Gamma(0.2, 1.0), Gamma(0.2, 1.0)), 1.0e-9)
    }

    @Test
    @DisplayName("A lognormal with a coefficient of variation of five integrates")
    fun highlySkewedLognormalIntegrates() {
        integrates(listOf(Lognormal(1.0, 25.0), Normal(40.0, 4.0)), listOf(RVType.Lognormal, RVType.Normal))
    }

    @Test
    @DisplayName("A Weibull of shape one half integrates")
    fun weibullShapeOneHalfIntegrates() {
        integrates(listOf(Weibull(0.5, 2.0), Gamma(20.0, 1.0)), listOf(RVType.Weibull, RVType.Gamma))
    }

    @Test
    @DisplayName("Components five orders of magnitude apart in scale still integrate")
    fun widelyDifferentScalesIntegrate() {
        integrates(
            listOf(Gamma(2.0, 0.001), Lognormal(100.0, 400.0), Normal(1.0e5, 1.0e6)),
            listOf(RVType.Gamma, RVType.Lognormal, RVType.Normal)
        )
    }

    @Test
    @DisplayName("A gamma whose tail quantile underflows to its limit is refused rather than guessed")
    fun underflowingGammaIsRefused() {
        val components = listOf(Gamma(0.01, 1.0), Normal(5.0, 1.0))
        val w = doubleArrayOf(0.5, 0.5)
        assertNull(DensityQuadrature.hellinger(w, components, w, components))
    }

    @Test
    @DisplayName("The grid has a point on each side of a finite limit, close to it")
    fun finiteLimitIsBracketed() {
        val grid = DensityQuadrature.grid(listOf(Gamma(0.5, 0.01)))
        val first = DensityQuadrature.effectiveRange(listOf(Gamma(0.5, 0.01)))!!.first
        assertTrue(grid.any { it < 0.0 && it > -first }, "no point just below zero")
        assertTrue(grid.any { it > 0.0 && it < first }, "no point between zero and the first quantile")
    }
}
