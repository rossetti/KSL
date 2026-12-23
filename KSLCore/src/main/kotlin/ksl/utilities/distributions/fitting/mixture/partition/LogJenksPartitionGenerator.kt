/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2026  Manuel D. Rossetti, rossetti@uark.edu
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
package ksl.utilities.distributions.fitting.mixture.partition

import ksl.utilities.distributions.fitting.mixture.AdmissibilityCertificate
import ksl.utilities.distributions.fitting.mixture.DataPartition
import ksl.utilities.distributions.fitting.mixture.MixtureFitMonitor
import kotlin.math.ln

/**
 *  Partitions positive data by the Jenks program run on the logarithms of the data.
 *
 *  The Jenks objective, within-group squared error, is cheapest to reduce in the long tail of a
 *  right-skewed sample, so on the raw scale it spends its cuts there. On the log scale the spread
 *  that counts is relative rather than absolute, so a break low in the body of a sample spanning
 *  orders of magnitude costs as much as one in the tail. The logarithm keeps the order, so the
 *  value blocks, the certificate's admissible cuts and the cut indices are those of the data.
 *
 *  Every value must be finite and positive; `generate` refuses other data, and `isApplicable` says
 *  so beforehand. A multi-start fit asks first and skips this generator, with a note, on data it
 *  does not apply to.
 */
class LogJenksPartitionGenerator : PartitionGeneratorIfc {

    override val name: String = "LogJenks"

    /**
     *  Whether every value is finite and positive, which the logarithm needs.
     *
     *  @param sortedData the observations in non-decreasing order
     */
    override fun isApplicable(sortedData: DoubleArray): Boolean = Companion.isApplicable(sortedData)

    /**
     *  The constrained Jenks partition of the logarithms of the data, or null when no partition
     *  satisfies the certificate.
     *
     *  @param sortedData the observations in non-decreasing order, every one finite and positive
     *  @param numGroups the requested number of groups, must be positive
     *  @param certificate the structural constraints
     *  @throws IllegalArgumentException when a value is not finite and positive; see `isApplicable`
     */
    override fun generate(
        sortedData: DoubleArray,
        numGroups: Int,
        certificate: AdmissibilityCertificate
    ): DataPartition? = generate(sortedData, numGroups, certificate, null)

    /**
     *  The partition the other form gives, checking the monitor for a stop once per row of the
     *  dynamic program.
     *
     *  @param sortedData the observations in non-decreasing order, every one finite and positive
     *  @param numGroups the requested number of groups, must be positive
     *  @param certificate the structural constraints
     *  @param monitor the monitor to check for a stop, or null
     *  @throws IllegalArgumentException when a value is not finite and positive; see `isApplicable`
     */
    override fun generate(
        sortedData: DoubleArray,
        numGroups: Int,
        certificate: AdmissibilityCertificate,
        monitor: MixtureFitMonitor?
    ): DataPartition? {
        require(isApplicable(sortedData)) { notApplicableReason }
        val logs = DoubleArray(sortedData.size) { ln(sortedData[it]) }
        return JenksPartitionGenerator.constrainedPartition(sortedData, logs, numGroups, certificate, monitor)
    }

    override fun toString(): String = "LogJenksPartitionGenerator()"

    companion object {

        /** Why the generator does not apply to data with a value that is not finite and positive. */
        const val notApplicableReason: String =
            "the generator LogJenks does not apply to data with non-positive or non-finite values"

        /**
         *  Whether every value is finite and positive, which the logarithm needs.
         *
         *  @param sortedData the observations
         */
        fun isApplicable(sortedData: DoubleArray): Boolean = sortedData.all { it > 0.0 && it.isFinite() }
    }
}
