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

/**
 *  Produces an initial contiguous partition of sorted data into a requested number of groups.
 *
 *  Implementations supply a starting point for the refinement stage; they are not required to
 *  optimize the fitting objective, only to produce a structurally valid partition by whatever
 *  criterion they represent. Different generators exist so that the sensitivity of the fitted
 *  result to its initialization can be measured rather than assumed.
 *
 *  Implementations must return a partition all of whose groups satisfy the supplied
 *  certificate, or null when they cannot. Returning a structurally invalid partition is a
 *  defect: the caller is entitled to assume the result is usable.
 *
 *  **Scale matters when choosing one.** A positive quantity spanning orders of magnitude is the
 *  ordinary case in input modeling, and the generators treat it differently:
 *
 *  - `JenksPartitionGenerator` minimises within-group squared error on the raw scale, which on a
 *    right-skewed sample is cheapest to reduce in the tail, so it spends its cuts there. It is
 *    the default.
 *  - `QuantilePartitionGenerator` cuts at equally spaced ranks, so it is scale-free, and it is
 *    unbiased rather than shape-aware.
 *  - `HistogramValleyPartitionGenerator` bins at equally spaced ranks and compares densities by
 *    ratio, so it is scale-free in both, and it looks for gaps in density.
 *  - `LogJenksPartitionGenerator` runs the Jenks program on the logarithms, so on positive data
 *    spanning orders of magnitude it places its cuts by relative rather than absolute spread.
 *
 *  Because they fail in different places, `MixtureModeler.fitMultiStart` runs several (by default
 *  all four, from `MixtureModeler.defaultMultiStartGenerators`) and keeps the best by criterion at
 *  each count.
 *
 *  **Used again on other data.** A fit records the parts it used so that a diagnostic can repeat the fit on
 *  simulated or resampled data. So a result may depend only on the arguments of the call, on the part's own
 *  configuration (including companion settings read at call time), and on random streams the part was given;
 *  it must hold nothing of one sample between calls.
 */
interface PartitionGeneratorIfc {

    /**
     *  A short name identifying the generator, suitable for use as a factor level when results
     *  are recorded.
     */
    val name: String

    /**
     *  Generates a partition of the supplied sorted data into the requested number of groups,
     *  or returns null when no partition satisfying the certificate can be produced.
     *
     *  @param sortedData the observations in non-decreasing order
     *  @param numGroups the requested number of groups, must be positive
     *  @param certificate the structural constraints the partition must satisfy; its number of
     *  observations must match the size of the supplied data
     */
    fun generate(
        sortedData: DoubleArray,
        numGroups: Int,
        certificate: AdmissibilityCertificate
    ): DataPartition?

    /**
     *  Generates a partition as the other form does, honoring a stop request inside the work.
     *
     *  The default calls the other form, which cannot be stopped from inside; an implementation
     *  that loops overrides this and calls `MixtureFitMonitor.checkStop` in its loop. The modeler
     *  always calls this form.
     *
     *  @param sortedData the observations in non-decreasing order
     *  @param numGroups the requested number of groups, must be positive
     *  @param certificate the structural constraints the partition must satisfy
     *  @param monitor the monitor to check for a stop, or null
     */
    fun generate(
        sortedData: DoubleArray,
        numGroups: Int,
        certificate: AdmissibilityCertificate,
        monitor: MixtureFitMonitor?
    ): DataPartition? = generate(sortedData, numGroups, certificate)

    /**
     *  Whether this generator can partition the supplied data at all. A fit skips a generator that
     *  cannot, and notes why, rather than failing. True unless an implementation says otherwise.
     *
     *  @param sortedData the observations in non-decreasing order
     */
    fun isApplicable(sortedData: DoubleArray): Boolean = true

    /**
     *  Verifies that every group of the supplied partition satisfies the certificate. Provided
     *  so that implementations can check their own output before returning it, and so that
     *  tests can state the contract once.
     *
     *  @param partition the partition to check
     *  @param certificate the structural constraints
     */
    fun satisfies(partition: DataPartition, certificate: AdmissibilityCertificate): Boolean {
        if (partition.numObservations != certificate.numObservations) return false
        for (c in partition.cutPositions) {
            if (!certificate.isAdmissibleCut(c)) return false
        }
        for (g in 0 until partition.numGroups) {
            if (!certificate.isValidGroup(partition.startIndex(g), partition.endIndex(g))) {
                return false
            }
        }
        return true
    }
}
