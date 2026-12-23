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
package ksl.utilities.distributions.fitting.mixture

import ksl.utilities.distributions.fitting.mixture.partition.PartitionGeneratorIfc
import ksl.utilities.distributions.fitting.mixture.refine.PartitionRefinerIfc
import ksl.utilities.distributions.fitting.mixture.scoring.MixtureCriterionIfc
import ksl.utilities.distributions.fitting.mixture.search.FamilySelectorIfc

/**
 *  Everything a mixture fit did, so that it can be done again on other data.
 *
 *  Every fit records its procedure in `MixtureModelingResults.procedure`, and every diagnostic that
 *  refits (the component-count test, plausible counts, fit adequacy, partition stability and the
 *  bootstraps) repeats the procedure of the fit it diagnoses: the same fitter, criterion, minimums,
 *  generators, refiner and selector, and the same choice of forced or searched counts.
 *
 *  The parts are used again on other data, so they must hold nothing of one sample; see the
 *  interfaces' KDoc. The shipped parts that fit estimators are not safe to share between threads, so
 *  a procedure is used by one thread at a time; concurrent workers build their own parts from the
 *  same settings.
 *
 *  @param fitter the component fitter; each fit uses its `forNewSample`
 *  @param criterion the criterion that ranks the mixtures
 *  @param minimumGroupSize the least number of observations in a group
 *  @param minimumDistinctValues the least number of distinct values in a group
 *  @param generators the partition generators tried at each count, in order; a tie between them goes
 *  to the first
 *  @param refiner the refiner applied to each generated partition
 *  @param selector the family selector
 *  @param componentCounts the counts, in the order searched, distinct and non-empty; for forced counts,
 *  only those (one component is fitted alongside them, as `MixtureModeler.fitSpecified` does)
 *  @param isSpecified true for forced counts, false for a search over the counts
 *  @throws IllegalArgumentException when `problem` gives a reason
 */
class MixtureFitProcedure(
    val fitter: ComponentFitterIfc,
    val criterion: MixtureCriterionIfc,
    val minimumGroupSize: Int,
    val minimumDistinctValues: Int,
    generators: List<PartitionGeneratorIfc>,
    val refiner: PartitionRefinerIfc,
    val selector: FamilySelectorIfc,
    componentCounts: List<Int>,
    val isSpecified: Boolean
) {

    init {
        val reason = problem(minimumGroupSize, minimumDistinctValues, generators, componentCounts)
        require(reason == null) { "The fit procedure is refused: $reason" }
    }

    /** The partition generators tried at each count, in order. */
    val generators: List<PartitionGeneratorIfc> = generators.toList()

    /** The counts, in the order searched; for forced counts, only those. */
    val componentCounts: List<Int> = componentCounts.toList()

    /**
     *  Whether a diagnostic may repeat this procedure on data simulated from a fit: true when the
     *  criterion scores the fitted data. A criterion bound to a held-out sample would rank each
     *  simulated replicate against the real data's held-out sample, so the parametric diagnostics
     *  (the count test, plausible counts, fit adequacy and the parametric bootstrap) refuse it.
     */
    val canRepeatOnSimulatedData: Boolean
        get() = criterion.scoresFittedData

    /**
     *  Fits the data by this procedure: forced counts through `MixtureModeler.fitSpecifiedMultiStart`,
     *  a search through `MixtureModeler.fitMultiStart`, on a modeler with this procedure's fitter,
     *  criterion and minimums.
     *
     *  @param data the observations, which need not be sorted
     *  @param monitor the monitor for progress and stop, or null
     *  @throws IllegalArgumentException when a forced count cannot be fitted to the data; see
     *  `infeasibleCounts`
     */
    fun fit(data: DoubleArray, monitor: MixtureFitMonitor? = null): MixtureModelingResults =
        fitOn(modelerFor(data), monitor)

    /** Runs this procedure's counts on a modeler built for it. */
    internal fun fitOn(modeler: MixtureModeler, monitor: MixtureFitMonitor?): MixtureModelingResults =
        if (isSpecified) {
            modeler.fitSpecifiedWith(componentCounts.toSet(), generators, refiner, selector, monitor, this)
        } else {
            modeler.fitWithProcedure(componentCounts, generators, refiner, selector, monitor, this)
        }

    /** A modeler for the data with this procedure's fitter, criterion and minimums. */
    internal fun modelerFor(data: DoubleArray): MixtureModeler =
        MixtureModeler(data, fitter, criterion, minimumGroupSize, minimumDistinctValues)

    /**
     *  The counts that cannot be fitted to the data under this procedure's minimums, each with the
     *  reason. Empty when all can.
     *
     *  @param data the observations, which need not be sorted
     *  @param counts the counts to check; by default this procedure's counts
     */
    fun infeasibleCounts(data: DoubleArray, counts: Collection<Int> = componentCounts): Map<Int, String> {
        val certificate = AdmissibilityCertificate(data.sortedArray(), minimumGroupSize, minimumDistinctValues)
        return infeasibleCounts(certificate, counts)
    }

    internal fun infeasibleCounts(certificate: AdmissibilityCertificate, counts: Collection<Int>): Map<Int, String> {
        val out = LinkedHashMap<Int, String>()
        for (k in counts) {
            certificate.infeasibilityReason(k)?.let { out[k] = it }
        }
        return out
    }

    /**
     *  This procedure with other counts, everything else the same.
     *
     *  @param counts the counts, in the order to search them
     *  @param isSpecified true for forced counts, false for a search
     */
    fun withComponentCounts(counts: Collection<Int>, isSpecified: Boolean): MixtureFitProcedure =
        MixtureFitProcedure(
            fitter, criterion, minimumGroupSize, minimumDistinctValues, generators, refiner, selector,
            counts.toList(), isSpecified
        )

    override fun toString(): String =
        "MixtureFitProcedure(counts=$componentCounts, ${if (isSpecified) "forced" else "searched"}, " +
                "criterion=${criterion.name}, generators=${generators.map { it.name }}, " +
                "refiner=${refiner.name}, selector=${selector.name}, " +
                "minimums=($minimumGroupSize, $minimumDistinctValues), fitter=${fitter.description})"

    companion object {

        /**
         *  Why a procedure with these settings would be refused, or null when it would not: no
         *  generators, no counts, a repeated count, a count below one, or a minimum below the
         *  certificate's limit of one.
         *
         *  @param minimumGroupSize the least number of observations in a group
         *  @param minimumDistinctValues the least number of distinct values in a group
         *  @param generators the partition generators
         *  @param componentCounts the counts
         */
        @JvmStatic
        fun problem(
            minimumGroupSize: Int,
            minimumDistinctValues: Int,
            generators: List<PartitionGeneratorIfc>,
            componentCounts: List<Int>
        ): String? {
            if (generators.isEmpty()) return "at least one partition generator must be given"
            if (componentCounts.isEmpty()) return "at least one number of components must be given"
            componentCounts.firstOrNull { it < 1 }?.let { return "every number of components must be at least 1, but $it was given" }
            if (componentCounts.toSet().size != componentCounts.size) {
                return "a number of components is repeated in $componentCounts"
            }
            if (minimumGroupSize < 1) return "the minimum group size must be at least 1, but was $minimumGroupSize"
            if (minimumDistinctValues < 1) {
                return "the minimum distinct values must be at least 1, but was $minimumDistinctValues"
            }
            return null
        }
    }
}

/**
 *  The best mixture of a procedure repeated on a replicate or resample, under the count rule every
 *  repetition follows: a search keeps the counts feasible there and is unusable when none is; forced
 *  counts are all kept, and the sample is unusable when any is infeasible there, or when the fit's best
 *  is not a forced count (every forced count was rejected after fitting). The mixture is null when the
 *  sample is unusable; the flag says whether that was found before fitting.
 */
internal fun repeatProcedureOn(
    procedure: MixtureFitProcedure,
    sample: DoubleArray,
    monitor: MixtureFitMonitor?
): Pair<RankedMixture?, Boolean> {
    val modeler = procedure.modelerFor(sample)
    val infeasible = procedure.infeasibleCounts(modeler.certificate, procedure.componentCounts)
    val repeated = if (procedure.isSpecified) {
        if (infeasible.isNotEmpty()) return null to true
        procedure
    } else {
        val feasible = procedure.componentCounts.filter { it !in infeasible }
        if (feasible.isEmpty()) return null to true
        if (feasible.size == procedure.componentCounts.size) procedure
        else procedure.withComponentCounts(feasible, isSpecified = false)
    }
    val best = repeated.fitOn(modeler, monitor).best ?: return null to false
    if (repeated.isSpecified && best.candidate.numComponents !in repeated.componentCounts) return null to false
    return best to false
}
