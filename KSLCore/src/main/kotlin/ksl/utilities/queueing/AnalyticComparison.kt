/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2024  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.utilities.queueing

import ksl.utilities.Interval
import ksl.utilities.distributions.StudentT
import ksl.utilities.statistic.Statistic
import ksl.utilities.statistic.StatisticIfc
import kotlin.math.abs
import kotlin.math.sqrt

/** The comparison's judgment of a simulation estimate against an analytic value. */
enum class Verdict {
    /** The interval lies within the tolerance: any difference is within it, at the chosen level. */
    AGREES,

    /** The interval lies outside the tolerance: the difference exceeds it, at the chosen level. */
    DISAGREES,

    /** Too few replications, or an interval that straddles the tolerance's edge. */
    CANNOT_JUDGE,

    /** The run cannot represent steady state, so a steady-state value does not apply to it. */
    TRANSIENT
}

/**
 *  The times from [start] to [end] (0 <= start < end, both finite) that a time-dependent value
 *  averages over.
 */
data class TimeWindow(val start: Double, val end: Double) {
    init {
        require(start >= 0.0 && end.isFinite() && end > start) {
            "A time window needs 0 <= start < end, both finite: ($start, $end)"
        }
    }
}

/**
 *  An analytic value to compare with: the [value], its [kind], the [boundSide] of a bound
 *  (required for a bound), the relative error [band] an approximation is allowed (overriding
 *  the comparison's default), the station's [relaxationTime] when known, a [source] for the
 *  report, and, for a time-dependent value and only for one, the [window] it averages over (such a
 *  value has no band and no relaxation time).
 */
data class AnalyticValue @JvmOverloads constructor(
    val value: Double,
    val kind: ValueKind,
    val boundSide: BoundSide? = null,
    val band: Double? = null,
    val relaxationTime: Double? = null,
    val source: String = "",
    val window: TimeWindow? = null
) {
    init {
        require(value.isFinite()) { "The analytic value must be finite" }
        require(kind != ValueKind.BOUND || boundSide != null) { "A bound needs its side" }
        require(band == null || band > 0.0) { "The approximation band must be > 0" }
        require(relaxationTime == null || (relaxationTime >= 0.0 && relaxationTime.isFinite())) {
            "The relaxation time must be finite and >= 0"
        }
        require((kind == ValueKind.EXACT_TIME_DEPENDENT) == (window != null)) {
            "A time-dependent value needs its window, and only a time-dependent value has one"
        }
        require(kind != ValueKind.EXACT_TIME_DEPENDENT || (band == null && relaxationTime == null)) {
            "A time-dependent value has no approximation band and no relaxation time"
        }
    }

    /**
     *  True when [run] measures this value: always for a steady-state value, an approximation or a
     *  bound; for a time-dependent value, when the run's warm-up equals the window's start and its
     *  length the window's end, each to a relative 1e-9 of the window's end. A part of the run that is
     *  unknown is not checked, and the comparison notes that the window was not checked; a part that is
     *  known is checked even when the other is unknown.
     */
    fun isMeasuredBy(run: RunContext): Boolean {
        val w = window ?: return true
        val tol = 1.0e-9 * w.end
        val lengthMatches = run.lengthOfReplication?.let { abs(it - w.end) <= tol } ?: true
        val warmUpMatches = run.warmUpLength?.let { abs(it - w.start) <= tol } ?: true
        return lengthMatches && warmUpMatches
    }

    companion object {
        /** The value of [measure] from [station], with its kind and the station's relaxation time. */
        @JvmStatic
        fun of(station: QueueingStationIfc, measure: QueueingMeasure): AnalyticValue = AnalyticValue(
            value = station.measure(measure),
            kind = station.kindOf(measure),
            relaxationTime = station.relaxationTime,
            source = "${station.notation} ${measure.symbol}"
        )

        /**
         *  The average number in the system of [station] from [start] to [end], a time-dependent
         *  value with that window. A run measures it when it starts empty at time 0 with the same
         *  rate function, its warm-up is [start] and its length is [end].
         */
        @JvmStatic
        fun timeAverageOf(station: MtGInfinityQueue, start: Double, end: Double): AnalyticValue = AnalyticValue(
            value = station.timeAverageNumberInSystem(start, end),
            kind = ValueKind.EXACT_TIME_DEPENDENT,
            source = "${station.notation} L over ($start, $end)",
            window = TimeWindow(start, end)
        )
    }
}

/**
 *  A simulation estimate: the [average] across replications, its [standardDeviation] (NaN
 *  with fewer than two), and the [count] of replications. Neither may be infinite, and the
 *  standard deviation may not be negative; either may be NaN, as a statistic gives them with
 *  too few observations, and the comparison then cannot judge.
 */
data class SimulationEstimate(
    val name: String,
    val average: Double,
    val standardDeviation: Double,
    val count: Int
) {
    init {
        require(count >= 0) { "The count of replications must be >= 0" }
        require(!average.isInfinite()) { "The average must not be infinite" }
        require(standardDeviation.isNaN() || (standardDeviation >= 0.0 && standardDeviation.isFinite())) {
            "The standard deviation must be finite and >= 0, or NaN when undefined"
        }
    }

    companion object {
        /** The estimate a statistic across replications gives. */
        @JvmStatic
        fun of(statistic: StatisticIfc): SimulationEstimate =
            SimulationEstimate(statistic.name, statistic.average, statistic.standardDeviation, statistic.count.toInt())
    }
}

/**
 *  What is known of the run: its [lengthOfReplication] (including the warm-up) and its
 *  [warmUpLength] (0 for none), each null when unknown, and whether its inputs (rates, means,
 *  SCVs) were [inputsMeasured] from the same run.
 */
data class RunContext @JvmOverloads constructor(
    val lengthOfReplication: Double? = null,
    val warmUpLength: Double? = null,
    val inputsMeasured: Boolean = false
) {
    init {
        require(lengthOfReplication == null || (lengthOfReplication > 0.0 && !lengthOfReplication.isNaN())) {
            "The length of a replication must be > 0 (infinite is allowed)"
        }
        require(warmUpLength == null || (warmUpLength >= 0.0 && warmUpLength.isFinite())) {
            "The warm-up length must be finite and >= 0"
        }
        require(lengthOfReplication == null || warmUpLength == null || warmUpLength <= lengthOfReplication) {
            "The warm-up length must not exceed the length of a replication"
        }
    }
}

/**
 *  The comparison's settings: the confidence [level]; the relative [detectableDifference]
 *  (delta) for an exact value or a bound; the [absoluteTolerance] used when the value is 0; the
 *  relative [approximationBand] (b) for an approximation; and the warm-up, in relaxation times,
 *  that the transient rule expects ([warmUpRelaxationTimes]).
 */
data class ComparisonOptions @JvmOverloads constructor(
    val level: Double = 0.95,
    val detectableDifference: Double = 0.05,
    val absoluteTolerance: Double = 1.0e-6,
    val approximationBand: Double = 0.10,
    val warmUpRelaxationTimes: Double = 3.0
) {
    init {
        require(level > 0.0 && level < 1.0) { "The confidence level must be in (0,1)" }
        require(detectableDifference > 0.0) { "The detectable difference must be > 0" }
        require(absoluteTolerance > 0.0) { "The absolute tolerance must be > 0" }
        require(approximationBand > 0.0) { "The approximation band must be > 0" }
        require(warmUpRelaxationTimes >= 0.0) { "The warm-up in relaxation times must be >= 0" }
    }
}

/** One estimate to judge against one value, for a run. */
data class ComparisonCheck @JvmOverloads constructor(
    val estimate: SimulationEstimate,
    val value: AnalyticValue,
    val run: RunContext = RunContext()
)

/**
 *  The judgment of one [estimate] against one [value]. Whatever the [verdict], it gives the
 *  interval's [halfWidth] and [interval] (null with fewer than two replications), the
 *  [tolerance] D and the tolerance region, the [relativeDifference] (null when the value is 0),
 *  and whether the interval [containsValue], the rule often used in practice. Containment and
 *  the verdict can differ: a long run can exclude the value and still agree (a real difference
 *  smaller than the tolerance), and a short run can contain it and still not judge (an interval
 *  too wide to rule out a difference that matters). [replicationsToDecide] is given when the
 *  interval straddles the tolerance's edge: the replications that would make the half-width half
 *  the tolerance. [notes] say which rules were not applied and why.
 */
data class ComparisonResult(
    val estimate: SimulationEstimate,
    val value: AnalyticValue,
    val level: Double,
    val verdict: Verdict,
    val halfWidth: Double,
    val interval: Interval?,
    val tolerance: Double,
    val toleranceLower: Double,
    val toleranceUpper: Double,
    val relativeDifference: Double?,
    val containsValue: Boolean?,
    val replicationsToDecide: Long?,
    val notes: List<String>
) {
    /** A few lines giving the verdict, the numbers and the notes. */
    fun summary(): String = buildString {
        val name = estimate.name.ifBlank { "estimate" }
        val src = value.source.ifBlank { value.kind.name.lowercase() }
        appendLine("$name vs $src: ${verdict.name.lowercase().replace('_', ' ')}")
        appendLine("  estimate ${estimate.average} +/- ${halfWidth} (${(level * 100).toInt()}%, n = ${estimate.count}); " +
            "value ${value.value} (${value.kind.name.lowercase().replace('_', ' ')})")
        appendLine("  tolerance $tolerance: region ($toleranceLower, $toleranceUpper)" +
            (relativeDifference?.let { "; relative difference ${"%.4g".format(it)}" } ?: ""))
        append("  interval ${when (containsValue) { true -> "contains"; false -> "excludes"; null -> "not available for" }} the value")
        replicationsToDecide?.let { append("\n  about $it replications would decide") }
        for (n in notes) append("\n  note: $n")
    }
}

/**
 *  The judgments of a family of checks at the chosen [level] ([results]), and the same checks
 *  judged at the Bonferroni level for the family ([adjustedResults] at [adjustedLevel]), side by
 *  side; neither replaces the other.
 */
data class ComparisonReport(
    val level: Double,
    val results: List<ComparisonResult>,
    val adjustedLevel: Double,
    val adjustedResults: List<ComparisonResult>
) {
    /** The number of checks. */
    val familySize: Int
        get() = results.size

    /** The count of each verdict at the chosen level. */
    val counts: Map<Verdict, Int>
        get() = Verdict.entries.associateWith { v -> results.count { it.verdict == v } }

    /** The count of each verdict at the Bonferroni level. */
    val adjustedCounts: Map<Verdict, Int>
        get() = Verdict.entries.associateWith { v -> adjustedResults.count { it.verdict == v } }

    /**
     *  The most checks expected to be called disagreeing by chance at the chosen level when every
     *  value is right: about k(1 - level)/2, as an interval misses on one side; fewer for
     *  approximations and bounds, whose tolerance regions are wider.
     */
    val expectedChanceDisagreements: Double
        get() = familySize * (1.0 - level) / 2.0

    /** A table of the checks with both verdicts and what to expect by chance. */
    fun summary(): String = buildString {
        appendLine("%d checks; verdicts at %.4g and at the Bonferroni level %.6g:".format(familySize, level, adjustedLevel))
        for ((r, a) in results.zip(adjustedResults)) {
            appendLine("  %-40s %-14s %-14s".format(
                "${r.estimate.name} vs ${r.value.source}".take(40), r.verdict, a.verdict
            ))
        }
        appendLine("Counts: ${counts.filterValues { it > 0 }}; adjusted: ${adjustedCounts.filterValues { it > 0 }}")
        append("With every value right, at most about ${"%.2f".format(expectedChanceDisagreements)} " +
            "checks would be called disagreeing by chance at the unadjusted level.")
    }
}

/**
 *  Judges simulation estimates against analytic values. The rule is an equivalence test against
 *  a tolerance the modeler names, with containment always reported beside it: see [compare].
 */
object AnalyticComparison {

    /**
     *  Judges [estimate] against [value] for [run] with [options]. With h the half-width of the
     *  Student t interval at the chosen level and D the tolerance (delta |v| for an exact value or a
     *  bound, b |v| for an approximation, the absolute tolerance when v is 0), in this order:
     *  - a time-dependent value that [run] does not measure: misuse, so this throws an
     *    `IllegalArgumentException`; [AnalyticValue.isMeasuredBy] is the check;
     *  - fewer than two replications (or no standard deviation): cannot judge;
     *  - a steady-state value, when the run cannot represent steady state: transient. With the
     *    relaxation time tau known, the run after warm-up is shorter than tau, or the warm-up is
     *    shorter than the options' multiple of tau and the run after warm-up shorter than 4 tau/delta.
     *    With tau unknown, there is no warm-up. With the length or the warm-up unknown, the rule is
     *    not applied, and a note says so. A time-dependent value describes the run's transient, so
     *    the rule does not apply to it;
     *  - the interval within the tolerance region: agrees;
     *  - the interval outside it: disagrees;
     *  - otherwise: cannot judge, with the replications that would decide.
     */
    @JvmStatic
    @JvmOverloads
    fun compare(
        estimate: SimulationEstimate,
        value: AnalyticValue,
        run: RunContext = RunContext(),
        options: ComparisonOptions = ComparisonOptions()
    ): ComparisonResult {
        require(value.isMeasuredBy(run)) {
            "The run does not measure the value's window ${value.window}: its warm-up must be the window's start and " +
                "its length the window's end (warm-up ${run.warmUpLength}, length ${run.lengthOfReplication}). " +
                "Check with AnalyticValue.isMeasuredBy."
        }
        val notes = mutableListOf<String>()
        if (value.window != null && (run.lengthOfReplication == null || run.warmUpLength == null)) {
            notes.add(
                when {
                    run.lengthOfReplication == null && run.warmUpLength == null ->
                        "the run's window was not checked: its length and warm-up are unknown"
                    run.lengthOfReplication == null ->
                        "the run's window was not checked in full: its length is unknown"
                    else -> "the run's window was not checked in full: its warm-up is unknown"
                }
            )
        }
        val v = value.value
        val tolerance = when {
            v == 0.0 -> options.absoluteTolerance
            value.kind == ValueKind.APPROXIMATION -> (value.band ?: options.approximationBand) * abs(v)
            else -> options.detectableDifference * abs(v)
        }
        val (tLow, tHigh) = when {
            value.kind == ValueKind.BOUND && value.boundSide == BoundSide.UPPER -> Double.NEGATIVE_INFINITY to v + tolerance
            value.kind == ValueKind.BOUND -> v - tolerance to Double.POSITIVE_INFINITY
            else -> v - tolerance to v + tolerance
        }
        val relDiff = if (v == 0.0) null else (estimate.average - v) / abs(v)
        if (run.inputsMeasured) {
            notes.add("the inputs were measured from the same run; their uncertainty is not included in the tolerance")
        }
        val n = estimate.count
        val s = estimate.standardDeviation
        if (n < 2 || s.isNaN() || estimate.average.isNaN()) {
            notes.add(
                if (n < 2) "too few replications for an interval (n = $n)"
                else "the average or standard deviation is not a number, so there is no interval (n = $n)"
            )
            return ComparisonResult(
                estimate, value, options.level, Verdict.CANNOT_JUDGE, Double.NaN, null,
                tolerance, tLow, tHigh, relDiff, null, null, notes
            )
        }
        val h = StudentT.invCDF(n - 1.0, (1.0 + options.level) / 2.0) * s / sqrt(n.toDouble())
        val lower = estimate.average - h
        val upper = estimate.average + h
        val interval = Interval(lower, upper)
        val contains = v in lower..upper

        fun result(verdict: Verdict, needed: Long? = null) = ComparisonResult(
            estimate, value, options.level, verdict, h, interval, tolerance, tLow, tHigh, relDiff, contains, needed, notes
        )

        if ((value.kind == ValueKind.EXACT_STEADY_STATE || value.kind == ValueKind.APPROXIMATION) &&
            isTransient(value, run, options, notes)
        ) {
            return result(Verdict.TRANSIENT)
        }
        return when {
            lower >= tLow && upper <= tHigh -> result(Verdict.AGREES)
            upper <= tLow || lower >= tHigh -> result(Verdict.DISAGREES)
            else -> {
                val needed = if (s > 0.0) Statistic.estimateSampleSizeViaStudentT(tolerance / 2.0, s, options.level) else null
                result(Verdict.CANNOT_JUDGE, needed)
            }
        }
    }

    /** The transient rule; adds a note when it cannot be applied. */
    private fun isTransient(
        value: AnalyticValue, run: RunContext, options: ComparisonOptions, notes: MutableList<String>
    ): Boolean {
        val length = run.lengthOfReplication
        val warmUp = run.warmUpLength
        if (length == null || warmUp == null) {
            val unknown = listOfNotNull(
                if (length == null) "run length" else null, if (warmUp == null) "warm-up" else null
            ).joinToString(" and ")
            notes.add("the transient rule was not applied: the $unknown is unknown")
            return false
        }
        val tau = value.relaxationTime
        if (tau == null) {
            if (warmUp > 0.0) {
                notes.add("the transient rule was not applied: the station has no relaxation time to judge the warm-up by")
                return false
            }
            notes.add("no warm-up, and the station has no relaxation time: the run is taken as transient")
            return true
        }
        val afterWarmUp = length - warmUp
        if (afterWarmUp < tau) {
            notes.add("the run after warm-up ($afterWarmUp) is shorter than one relaxation time ($tau)")
            return true
        }
        val longRun = 4.0 * tau / options.detectableDifference
        if (warmUp < options.warmUpRelaxationTimes * tau && afterWarmUp < longRun) {
            notes.add("the warm-up ($warmUp) is under ${options.warmUpRelaxationTimes} relaxation times " +
                "(${options.warmUpRelaxationTimes * tau}) and the run after it under $longRun")
            return true
        }
        return false
    }

    /**
     *  Judges each of [checks] at the chosen level and again at the Bonferroni level
     *  1 - (1 - level)/k for the family of k checks, reporting both. Throws, as [compare] does, when
     *  any check's run does not measure its time-dependent value.
     */
    @JvmStatic
    @JvmOverloads
    fun compareAll(checks: List<ComparisonCheck>, options: ComparisonOptions = ComparisonOptions()): ComparisonReport {
        require(checks.isNotEmpty()) { "The comparison needs at least one check" }
        val k = checks.size
        val adjusted = options.copy(level = 1.0 - (1.0 - options.level) / k)
        return ComparisonReport(
            options.level,
            checks.map { compare(it.estimate, it.value, it.run, options) },
            adjusted.level,
            checks.map { compare(it.estimate, it.value, it.run, adjusted) }
        )
    }
}
