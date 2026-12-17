package ksl.utilities.io.plotting

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The ACF plot's default maximum lag stays between 1 and one less than the number of observations. */
class ACFPlotDefaultLagTest {

    @Test
    fun aSmallSampleGetsAtLeastOneLag() {
        for (n in 2..10) {
            val plot = ACFPlot(DoubleArray(n) { (it * 7 % 5).toDouble() })
            assertEquals(minOf(maxOf(10 * kotlin.math.log10(n.toDouble()).toInt(), 1), n - 1), plot.acf.size, "n = $n")
        }
    }

    @Test
    fun largerSamplesKeepTheirLags() {
        assertEquals(10, ACFPlot.defaultMaxLag(11))
        assertEquals(10, ACFPlot.defaultMaxLag(99))
        assertEquals(20, ACFPlot.defaultMaxLag(100))
        assertEquals(30, ACFPlot.defaultMaxLag(5000))
    }
}
