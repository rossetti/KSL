package ksl.utilities.distributions

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class NormalCdfRangeTest {

    @Test
    @DisplayName("The standard normal CDF stays within 0 and 1 in its tails, where callers use it as a probability")
    fun cdfStaysWithinZeroAndOne() {
        var z = -8.5
        while (z <= 8.5) {
            val p = Normal.stdNormalCDF(z)
            assertTrue(p in 0.0..1.0, "stdNormalCDF($z) = $p")
            z += 1.0e-4
        }
    }
}
