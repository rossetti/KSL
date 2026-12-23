package ksl.utilities.distributions.fitting.mixture.partition

import ksl.utilities.distributions.fitting.mixture.AdmissibilityCertificate
import org.junit.jupiter.api.DisplayName
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 *  A Jenks generator partitions the data it is given, not the data it was built with. A diagnostic
 *  passes the fit's generator a resample, and must get the resample's optimal cuts.
 */
class JenksDataTest {

    private fun sample(seed: Int, n: Int): DoubleArray {
        val r = Random(seed)
        return DoubleArray(n) { if (it % 3 == 0) 20.0 + r.nextDouble() * 5.0 else r.nextDouble() * 10.0 }.sortedArray()
    }

    @Test
    @DisplayName("A generator built on one sample cuts another sample by that sample's own sums of squares")
    fun generatorCutsTheDataItIsGiven() {
        val original = sample(1, 150)
        val other = sample(2, 120)
        val certificate = AdmissibilityCertificate(other, 5, 3)
        val builtOnOriginal = JenksPartitionGenerator(original, 3).generate(other, 3, certificate)
        val builtOnOther = JenksPartitionGenerator(other, 3).generate(other, 3, certificate)
        assertNotNull(builtOnOther)
        assertEquals(builtOnOther, builtOnOriginal)
    }
}
