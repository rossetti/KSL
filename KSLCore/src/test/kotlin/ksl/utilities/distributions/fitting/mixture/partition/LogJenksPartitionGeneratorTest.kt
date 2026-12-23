package ksl.utilities.distributions.fitting.mixture.partition

import ksl.utilities.distributions.fitting.mixture.AdmissibilityCertificate
import org.junit.jupiter.api.DisplayName
import kotlin.math.ln
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 *  The log-scale generator cuts where Jenks would cut the logarithms of the data, and refuses data
 *  it cannot take the logarithm of.
 */
class LogJenksPartitionGeneratorTest {

    private val data = Random(7).let { r ->
        DoubleArray(200) { if (it % 2 == 0) 0.1 + r.nextDouble() else 50.0 + 100.0 * r.nextDouble() }.sortedArray()
    }

    @Test
    @DisplayName("The cuts are the Jenks cuts of the logarithms")
    fun cutsAreJenksOnTheLogarithms() {
        val certificate = AdmissibilityCertificate(data, 5, 3)
        val logs = DoubleArray(data.size) { ln(data[it]) }
        val logCertificate = AdmissibilityCertificate(logs, 5, 3)
        val onLogs = JenksPartitionGenerator().generate(logs, 2, logCertificate)
        val logJenks = LogJenksPartitionGenerator().generate(data, 2, certificate)
        assertNotNull(logJenks)
        assertEquals(onLogs, logJenks)
        assertEquals("LogJenks", LogJenksPartitionGenerator().name)
    }

    @Test
    @DisplayName("Data with a value that is not positive is refused, as the public check predicts")
    fun nonPositiveDataIsRefused() {
        val withZero = doubleArrayOf(0.0) + data
        assertTrue(LogJenksPartitionGenerator.isApplicable(data))
        assertFalse(LogJenksPartitionGenerator.isApplicable(withZero))
        assertFalse(LogJenksPartitionGenerator().isApplicable(withZero))
        assertFalse(LogJenksPartitionGenerator.isApplicable(data + Double.POSITIVE_INFINITY))
        val certificate = AdmissibilityCertificate(withZero, 5, 3)
        assertFailsWith<IllegalArgumentException> { LogJenksPartitionGenerator().generate(withZero, 2, certificate) }
    }
}
