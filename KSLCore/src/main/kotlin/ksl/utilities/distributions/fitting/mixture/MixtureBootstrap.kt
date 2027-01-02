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

import ksl.utilities.distributions.fitting.mixture.scoring.requireEnoughObservations
import ksl.utilities.distributions.ContinuousDistributionIfc
import ksl.utilities.distributions.fitting.mixture.partition.PartitionGeneratorIfc
import ksl.utilities.distributions.fitting.mixture.refine.PartitionRefinerIfc
import ksl.utilities.distributions.fitting.mixture.scoring.MixtureBICCriterion
import ksl.utilities.distributions.fitting.mixture.scoring.MixtureCriterionIfc
import ksl.utilities.distributions.fitting.mixture.search.FamilySelectorIfc
import ksl.utilities.random.rng.RNStreamProviderIfc
import ksl.utilities.random.robj.DPopulation
import ksl.utilities.random.rvariable.KSLRandom
import ksl.utilities.statistic.IntegerFrequency
import ksl.utilities.statistic.Statistic

/**
 *  Why a resample of a component-count bootstrap produced no recommendation.
 */
enum class BootstrapFailure {
    /** No count could be fitted to the resample under the procedure's minimums, found before fitting. */
    INFEASIBLE,

    /** The fit ran and every count was rejected, so no mixture was recommended. */
    NO_MIXTURE
}

/**
 *  What repeated refitting on resampled data said about a recommendation.
 *
 *  @param componentCountFrequency how often each number of components was recommended
 *  @param familyByPosition for each component position, how often each family was chosen, counted
 *  only over resamples that recommended the modal number of components
 *  @param modalComponentCount the most frequently recommended number of components; a tie goes to the
 *  smaller count, the more conservative reading
 *  @param numSamples the resamples attempted
 *  @param numFitted the resamples that produced a recommendation
 *  @param distinctValues the number of distinct values in each resample, which matters here
 *  because cuts may not split tied observations
 *  @param isParametric whether resamples were drawn from the fitted mixture rather than from the
 *  data
 *  @param originalDistinctValues how many distinct values the original data holds, so that the
 *  resamples' reduction can be seen rather than inferred
 *  @param failuresByKind the resamples that produced no recommendation, by why
 */
class MixtureBootstrapResults(
    val componentCountFrequency: IntegerFrequency,
    val familyByPosition: Map<Int, Map<String, Int>>,
    val modalComponentCount: Int?,
    val numSamples: Int,
    val numFitted: Int,
    val distinctValues: Statistic,
    val isParametric: Boolean,
    val originalDistinctValues: Int = 0,
    val failuresByKind: Map<BootstrapFailure, Int> = emptyMap()
) {

    /** The resamples that produced no recommendation: those attempted less those fitted. */
    val numFailedResamples: Int
        get() = numSamples - numFitted

    /**
     *  The share of successful resamples that recommended the modal number of components.
     *
     *  This is the headline. A value near one means the data determine the number of components;
     *  a value near a half means the recommendation is close to a coin toss and should not be
     *  reported without saying so.
     */
    val stabilityOfModalCount: Double
        get() {
            val modal = modalComponentCount ?: return 0.0
            return componentCountFrequency.proportion(modal)
        }

    override fun toString(): String = buildString {
        appendLine("Bootstrap of the recommendation")
        appendLine("-".repeat(60))
        appendLine("  resampling      : ${if (isParametric) "parametric (from the fitted mixture)" else "nonparametric (from the data)"}")
        appendLine("  resamples       : $numSamples, of which $numFitted produced a recommendation")
        if (numFailedResamples > 0) {
            appendLine(
                "  no recommendation: " + BootstrapFailure.entries.joinToString(", ") {
                    "${failuresByKind[it] ?: 0} ${if (it == BootstrapFailure.INFEASIBLE) "infeasible" else "with no mixture"}"
                }
            )
        }
        if (!isParametric) {
            appendLine(
                "  distinct values : ${"%.0f".format(distinctValues.average)} per resample on " +
                        "average, against $originalDistinctValues in the data"
            )
        }
        appendLine()
        appendLine("  recommended number of components across resamples:")
        val values = componentCountFrequency.values
        val counts = componentCountFrequency.frequencies
        for (i in values.indices) {
            val share = componentCountFrequency.proportion(values[i])
            appendLine(
                "    k = %-3d %6d  %5.1f%%  %s".format(
                    values[i], counts[i], 100.0 * share, "#".repeat((share * 40).toInt())
                )
            )
        }
        appendLine()
        modalComponentCount?.let {
            appendLine("  most often recommended: k = $it, on ${"%.1f".format(100.0 * stabilityOfModalCount)}% of resamples")
        }
        if (familyByPosition.isNotEmpty()) {
            appendLine()
            appendLine("  families chosen, among resamples recommending k = $modalComponentCount:")
            for ((position, families) in familyByPosition.toSortedMap()) {
                val top = families.toList().sortedByDescending { it.second }.take(3)
                appendLine(
                    "    component ${position + 1}: " +
                            top.joinToString(", ") { "${it.first} ${it.second}" }
                )
            }
        }
    }
}

/**
 *  Assesses how much a mixture recommendation depends on the particular sample it was fitted to.
 *
 *  A single fit reports one number of components and one family per component. Nothing in that
 *  report says whether a slightly different sample would have produced the same answer, and for
 *  this method it very often would not: measured across a designed experiment, the criterion
 *  recovers the true number of components on well under half of attempts. Refitting on resampled
 *  data turns that general warning into a measurement on the data actually in hand.
 *
 *  **Bootstrap a fit from its modeler.** `MixtureModeler.bootstrapComponentCount` and
 *  `MixtureModeler.parametricBootstrapComponentCount` repeat the fit's own procedure. The functions
 *  here are for callers with no modeler: they build a procedure from their own parameters, or take
 *  one, and search all its counts.
 *
 *  Each resample ends one of three ways: fitted; infeasible (no count can be fitted to it, found
 *  before fitting); or with no mixture (the fit ran and every count was rejected). The failures are
 *  counted by kind in the results. A resample is not otherwise guarded: anything a fit throws is a
 *  defect and surfaces.
 *
 *  This is deliberately not part of `fit`. It costs a full fit per resample and a user should
 *  choose to pay that.
 *
 *  **A caution particular to this method.** Resampling with replacement produces repeated values,
 *  and a resample of size *n* contains only about 63% as many distinct values as the original.
 *  That matters more here than it does when fitting a single distribution, because a cut may not
 *  split tied observations and each group must contain a minimum number of distinct values. The
 *  distinct-value count is therefore reported alongside the frequencies, and a parametric
 *  alternative is offered which produces no ties at all, at the cost of assuming the fitted
 *  mixture is correct, which is the very thing being questioned. Neither is right on its own;
 *  disagreement between them is itself informative.
 */
object MixtureBootstrap {

    /** The resamples drawn when no number is given. */
    var defaultNumBootstrapSamples: Int = 400
        set(value) {
            require(value >= 2) { "There must be at least two resamples" }
            field = value
        }

    private fun procedureOf(
        numComponentsRange: IntRange,
        fitter: () -> ComponentFitterIfc,
        criterion: MixtureCriterionIfc,
        generators: List<PartitionGeneratorIfc>,
        refiner: () -> PartitionRefinerIfc,
        selector: () -> FamilySelectorIfc
    ): MixtureFitProcedure {
        require(!numComponentsRange.isEmpty()) { MixtureModeler.emptyRangeMessage }
        return MixtureFitProcedure(
            fitter(), criterion, AdmissibilityCertificate.defaultMinimumGroupSize,
            AdmissibilityCertificate.defaultMinimumDistinctValues, generators, refiner(), selector(),
            numComponentsRange.toList(), isSpecified = false
        )
    }

    /**
     *  Refits the mixture on resamples of the data and tabulates what was recommended, by a single-start
     *  search built from the parameters with the default minimums.
     *
     *  @param data the observations
     *  @param numBootstrapSamples how many resamples to draw
     *  @param numComponentsRange the numbers of components each refit considers; must not be empty
     *  @param fitter makes the component fitter; each resample fits with its `forNewSample`
     *  @param criterion the criterion each refit ranks by
     *  @param refiner makes the refiner; by default the modeler's default refiner for the criterion
     *  @param selector makes the family selector
     *  @param streamNum the stream to resample with
     *  @param streamProvider the stream provider
     *  @param monitor the monitor for progress (one event per resample) and stop, or null
     */
    fun componentCountFrequency(
        data: DoubleArray,
        numBootstrapSamples: Int = defaultNumBootstrapSamples,
        numComponentsRange: IntRange = MixtureModeler.defaultNumComponentsRange,
        fitter: () -> ComponentFitterIfc = { PDFComponentFitter() },
        criterion: MixtureCriterionIfc = MixtureBICCriterion(),
        refiner: () -> PartitionRefinerIfc = { MixtureModeler.defaultRefiner(criterion) },
        selector: () -> FamilySelectorIfc = MixtureModeler.defaultSelector,
        streamNum: Int = 0,
        streamProvider: RNStreamProviderIfc = KSLRandom.DefaultRNStreamProvider,
        monitor: MixtureFitMonitor? = null
    ): MixtureBootstrapResults = componentCountFrequency(
        data,
        procedureOf(numComponentsRange, fitter, criterion, listOf(MixtureModeler.defaultGenerator()), refiner, selector),
        numBootstrapSamples, streamNum, streamProvider, monitor
    )

    /**
     *  Repeats a procedure on resamples of the data and tabulates what was recommended. Each resample
     *  searches the procedure's counts that are feasible on it.
     *
     *  @param data the observations
     *  @param procedure the procedure to repeat; a search, not forced counts
     *  @param numBootstrapSamples how many resamples to draw
     *  @param streamNum the stream to resample with
     *  @param streamProvider the stream provider
     *  @param monitor the monitor for progress (one event per resample) and stop, or null
     *  @throws IllegalArgumentException when the procedure forces its counts, since every resample would
     *  then report the forced count
     */
    fun componentCountFrequency(
        data: DoubleArray,
        procedure: MixtureFitProcedure,
        numBootstrapSamples: Int = defaultNumBootstrapSamples,
        streamNum: Int = 0,
        streamProvider: RNStreamProviderIfc = KSLRandom.DefaultRNStreamProvider,
        monitor: MixtureFitMonitor? = null
    ): MixtureBootstrapResults {
        require(data.size >= 2) { "There must be at least two observations" }
        requireSearch(procedure)
        requireEnoughObservations(procedure.criterion, data.size)
        val population = DPopulation(data, streamNum, streamProvider)
        return tabulate(
            procedure, numBootstrapSamples, isParametric = false, originalDistinctValues = data.distinct().size,
            monitor = monitor
        ) { population.sample(data.size) }
    }

    /**
     *  Refits the mixture on samples drawn from a fitted mixture rather than from the data, by a
     *  single-start search built from the parameters with the default minimums.
     *
     *  Produces no repeated values, so the tie interaction described above does not arise. In
     *  exchange it assumes the supplied mixture is the truth, so it measures how well the
     *  procedure recovers a known answer rather than how much the data constrain it. Read it as
     *  the optimistic bound.
     *
     *  @param fitted the mixture to draw from, usually a previous recommendation
     *  @param sampleSize the size of each drawn sample, usually the original sample size
     *  @param numBootstrapSamples how many samples to draw
     *  @param numComponentsRange the numbers of components each refit considers; must not be empty
     *  @param fitter makes the component fitter
     *  @param criterion the criterion each refit ranks by; it must score the fitted data
     *  @param refiner makes the refiner; by default the modeler's default refiner for the criterion
     *  @param selector makes the family selector
     *  @param streamNum the stream to draw with
     *  @param streamProvider the stream provider
     *  @param monitor the monitor for progress (one event per sample) and stop, or null
     */
    fun parametricComponentCountFrequency(
        fitted: ContinuousDistributionIfc,
        sampleSize: Int,
        numBootstrapSamples: Int = defaultNumBootstrapSamples,
        numComponentsRange: IntRange = MixtureModeler.defaultNumComponentsRange,
        fitter: () -> ComponentFitterIfc = { PDFComponentFitter() },
        criterion: MixtureCriterionIfc = MixtureBICCriterion(),
        refiner: () -> PartitionRefinerIfc = { MixtureModeler.defaultRefiner(criterion) },
        selector: () -> FamilySelectorIfc = MixtureModeler.defaultSelector,
        streamNum: Int = 0,
        streamProvider: RNStreamProviderIfc = KSLRandom.DefaultRNStreamProvider,
        monitor: MixtureFitMonitor? = null
    ): MixtureBootstrapResults = parametricComponentCountFrequency(
        fitted, sampleSize,
        procedureOf(numComponentsRange, fitter, criterion, listOf(MixtureModeler.defaultGenerator()), refiner, selector),
        numBootstrapSamples, streamNum, streamProvider, monitor
    )

    /**
     *  Repeats a procedure on samples drawn from a fitted mixture and tabulates what was recommended.
     *
     *  @param fitted the mixture to draw from
     *  @param sampleSize the size of each drawn sample
     *  @param procedure the procedure to repeat; a search, with a criterion that scores the fitted data
     *  @param numBootstrapSamples how many samples to draw
     *  @param streamNum the stream to draw with
     *  @param streamProvider the stream provider
     *  @param monitor the monitor for progress (one event per sample) and stop, or null
     *  @throws IllegalArgumentException when the procedure forces its counts, or its criterion does not
     *  score the fitted data (`MixtureFitProcedure.canRepeatOnSimulatedData`)
     */
    fun parametricComponentCountFrequency(
        fitted: ContinuousDistributionIfc,
        sampleSize: Int,
        procedure: MixtureFitProcedure,
        numBootstrapSamples: Int = defaultNumBootstrapSamples,
        streamNum: Int = 0,
        streamProvider: RNStreamProviderIfc = KSLRandom.DefaultRNStreamProvider,
        monitor: MixtureFitMonitor? = null
    ): MixtureBootstrapResults {
        require(sampleSize >= 2) { "The sample size must be at least two" }
        requireSearch(procedure)
        requireEnoughObservations(procedure.criterion, sampleSize)
        require(procedure.canRepeatOnSimulatedData) {
            "The criterion ${procedure.criterion.name} does not score the fitted data, so the fit cannot be " +
                    "repeated on simulated data"
        }
        val rv = fitted.randomVariable(streamNum, streamProvider)
        return tabulate(procedure, numBootstrapSamples, isParametric = true, monitor = monitor) { rv.sample(sampleSize) }
    }

    private fun requireSearch(procedure: MixtureFitProcedure) {
        require(!procedure.isSpecified) {
            "The procedure forces its counts, so every resample would report the forced count; bootstrap a search"
        }
    }

    private fun tabulate(
        procedure: MixtureFitProcedure,
        numBootstrapSamples: Int,
        isParametric: Boolean,
        originalDistinctValues: Int = 0,
        monitor: MixtureFitMonitor?,
        draw: () -> DoubleArray
    ): MixtureBootstrapResults {
        require(numBootstrapSamples >= 2) { "There must be at least two resamples" }
        val m = monitor?.forCall(MixtureFitStage.BOOTSTRAP)
        val inner = m?.stopOnly(m.stage)
        val counts = IntegerFrequency(name = "recommended number of components")
        val distinct = Statistic("distinct values per resample")
        val failures = mutableMapOf<BootstrapFailure, Int>()
        // families are recorded per resample and summarised afterwards, because which resamples
        // count is decided by the modal component count and that is not known until the end
        val recommendations = mutableListOf<Pair<Int, List<String>>>()

        for (b in 1..numBootstrapSamples) {
            m?.checkStop()
            val sample = draw()
            distinct.collect(sample.distinct().size.toDouble())
            val (best, beforeFitting) = repeatProcedureOn(procedure, sample, inner)
            if (best == null) {
                val kind = if (beforeFitting) BootstrapFailure.INFEASIBLE else BootstrapFailure.NO_MIXTURE
                failures[kind] = (failures[kind] ?: 0) + 1
            } else {
                val k = best.candidate.numComponents
                counts.collect(k)
                recommendations.add(k to best.candidate.components.map { it.rvType.toString() })
            }
            m?.emit { MixtureFitProgress(m.stage, null, null, b, numBootstrapSamples, b, numBootstrapSamples, null) }
        }

        // a tie for the modal count goes to the smaller count, the more conservative reading
        val modal = recommendations.groupingBy { it.first }.eachCount().entries
            .sortedWith(compareByDescending<Map.Entry<Int, Int>> { it.value }.thenBy { it.key })
            .firstOrNull()?.key
        val byPosition = mutableMapOf<Int, MutableMap<String, Int>>()
        if (modal != null) {
            for ((k, families) in recommendations) {
                if (k != modal) continue
                for ((position, family) in families.withIndex()) {
                    val row = byPosition.getOrPut(position) { mutableMapOf() }
                    row[family] = (row[family] ?: 0) + 1
                }
            }
        }
        return MixtureBootstrapResults(
            componentCountFrequency = counts,
            familyByPosition = byPosition,
            modalComponentCount = modal,
            numSamples = numBootstrapSamples,
            numFitted = recommendations.size,
            distinctValues = distinct,
            isParametric = isParametric,
            originalDistinctValues = originalDistinctValues,
            failuresByKind = failures
        )
    }
}
