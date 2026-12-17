/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.utilities.distributions.fitting

import ksl.utilities.statistic.HistogramIfc

interface DistributionGOFIfc {
    val numEstimatedParameters: Int
    val histogram: HistogramIfc
    val breakPoints: DoubleArray
    val binProbabilities: DoubleArray
    val expectedCounts: DoubleArray
    val binCounts: DoubleArray

    /**
     *  The chi-squared test's degrees of freedom: the number of bins, less one, less the number of estimated
     *  parameters. It can be zero or negative when there are too few bins for the parameters estimated, as
     *  with a small sample; then the test is not available (see [isChiSquaredTestAvailable]).
     */
    val chiSquaredTestDOF: Int

    /** The chi-squared test statistic. It is computed even when the test is not available. */
    val chiSquaredTestStatistic: Double

    /**
     *  True if the chi-squared test can be done: it has at least one degree of freedom. When it is false,
     *  [chiSquaredPValue] is `NaN`.
     */
    val isChiSquaredTestAvailable: Boolean
        get() = chiSquaredTestDOF >= 1

    /**
     *  The chi-squared test's p-value, or `NaN` when the test is not available because there are too few
     *  bins for the parameters estimated (see [isChiSquaredTestAvailable]).
     */
    val chiSquaredPValue: Double

    fun chiSquaredTestResults(type1Error: Double = 0.05): String {
        require((0.0 < type1Error) && (type1Error < 1.0)) { "Type 1 error must be in (0,1)" }
        val sb = StringBuilder()
        sb.appendLine("Chi-Squared Test Results:")
        sb.append(String.format("%-25s %-10s %10s %10s", "Bin Label", "P(Bin)", "Observed", "Expected"))
        sb.appendLine()
        for ((i, bin) in histogram.bins.withIndex()) {
            val o = bin.count
            val e = expectedCounts[i]
            val p = binProbabilities[i]
            //println("expected = $e")
            val s = String.format("%-25s %-10f %10d %10g", bin.binLabel, p, o, e)
            sb.append(s)
            if (e <= 4.99999){
                sb.append("\t *** Warning: expected < 5 ***")
            }
            sb.appendLine()
        }
        sb.appendLine()
        sb.appendLine("Number of estimated parameters = $numEstimatedParameters")
        sb.appendLine("Number of intervals = ${histogram.numberBins}")
        sb.appendLine("Degrees of Freedom = $chiSquaredTestDOF")
        sb.appendLine("Chi-Squared Test Statistic = $chiSquaredTestStatistic")
        if (!isChiSquaredTestAvailable) {
            sb.appendLine("P-value: $CHI_SQUARED_NOT_AVAILABLE")
            return sb.toString()
        }
        sb.appendLine("P-value = $chiSquaredPValue")
        sb.appendLine("Hypothesis test at $type1Error level: ")
        if (chiSquaredPValue >= type1Error){
            sb.appendLine("The p-value = $chiSquaredPValue is >= $type1Error : Do not reject hypothesis.")
        } else {
            sb.appendLine("The p-value = $chiSquaredPValue is < $type1Error : Reject the null hypothesis")
        }
        return sb.toString()
    }

    companion object {
        /** What the summary and the reports say in place of a p-value when the chi-squared test is not available. */
        const val CHI_SQUARED_NOT_AVAILABLE = "not available (too few bins for the parameters estimated)"
    }
}
