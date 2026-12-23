package ksl.utilities.distributions.fitting.mixture

import ksl.utilities.distributions.fitting.mixture.partition.HistogramValleyPartitionGenerator
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 *  Settings that come in pairs are checked together: each setter refuses a value inconsistent with
 *  its partner, the pair's problem query predicts that, and the pair setter reaches any consistent
 *  pair from any other.
 */
class MixtureSettingsPairTest {

    @AfterEach
    fun restore() {
        HistogramValleyPartitionGenerator.setBinLimits(8, 50)
        PartitionStability.setShares(0.02, 0.15)
        CountAdequacy.setThresholds(1.0, 10.0)
    }

    @Test
    @DisplayName("The histogram bin limits are checked as a pair")
    fun binLimitsAreAPair() {
        assertNotNull(HistogramValleyPartitionGenerator.binLimitsProblem(60, 50))
        assertNotNull(HistogramValleyPartitionGenerator.binLimitsProblem(2, 50))
        assertNull(HistogramValleyPartitionGenerator.binLimitsProblem(8, 50))
        assertFailsWith<IllegalArgumentException> { HistogramValleyPartitionGenerator.minimumBins = 60 }
        assertFailsWith<IllegalArgumentException> { HistogramValleyPartitionGenerator.maximumBins = 5 }
        HistogramValleyPartitionGenerator.setBinLimits(60, 100)
        assertEquals(60, HistogramValleyPartitionGenerator.minimumBins)
        assertEquals(100, HistogramValleyPartitionGenerator.maximumBins)
        HistogramValleyPartitionGenerator.setBinLimits(3, 4)
        assertEquals(3, HistogramValleyPartitionGenerator.minimumBins)
        assertEquals(4, HistogramValleyPartitionGenerator.maximumBins)
        assertFailsWith<IllegalArgumentException> { HistogramValleyPartitionGenerator.setBinLimits(10, 9) }
        assertEquals(3, HistogramValleyPartitionGenerator.minimumBins, "a refused pair changes nothing")
    }

    @Test
    @DisplayName("The partition stability shares are checked as a pair")
    fun stabilitySharesAreAPair() {
        assertNotNull(PartitionStability.sharesProblem(0.2, 0.15))
        assertNotNull(PartitionStability.sharesProblem(-0.01, 0.15))
        assertNull(PartitionStability.sharesProblem(0.02, 0.15))
        assertFailsWith<IllegalArgumentException> { PartitionStability.defaultGapShare = 0.2 }
        assertFailsWith<IllegalArgumentException> { PartitionStability.defaultFollowsShare = 0.01 }
        PartitionStability.setShares(0.3, 0.5)
        assertEquals(0.3, PartitionStability.defaultGapShare)
        assertEquals(0.5, PartitionStability.defaultFollowsShare)
        PartitionStability.setShares(0.0, 0.01)
        assertEquals(0.0, PartitionStability.defaultGapShare)
        assertEquals(0.01, PartitionStability.defaultFollowsShare)
    }

    @Test
    @DisplayName("The count adequacy thresholds are checked as a pair")
    fun adequacyThresholdsAreAPair() {
        assertNotNull(CountAdequacy.thresholdsProblem(10.0, 10.0))
        assertNotNull(CountAdequacy.thresholdsProblem(0.0, 10.0))
        assertNull(CountAdequacy.thresholdsProblem(1.0, 10.0))
        assertFailsWith<IllegalArgumentException> { CountAdequacy.insufficientBelow = 20.0 }
        assertFailsWith<IllegalArgumentException> { CountAdequacy.ampleAtOrAbove = 0.5 }
        CountAdequacy.setThresholds(20.0, 40.0)
        assertEquals(20.0, CountAdequacy.insufficientBelow)
        assertEquals(40.0, CountAdequacy.ampleAtOrAbove)
        CountAdequacy.setThresholds(0.1, 0.2)
        assertEquals(0.1, CountAdequacy.insufficientBelow)
        assertEquals(0.2, CountAdequacy.ampleAtOrAbove)
    }
}
