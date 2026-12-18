package ksl.controls.experiments

import ksl.utilities.random.rng.RNStreamControlIfc

/**
 * Assigns non-overlapping pre-run sub-stream advances to the selected scenarios.
 *
 * The assignments are written to each scenario's
 * [ExperimentRunParameters.numberOfStreamAdvancesPriorToRunning] field. With
 * the default [streamAdvanceSpacing] of null, each selected scenario receives
 * the next cumulative offset based on the previous selected scenario's number
 * of replications. For example, three selected scenarios with 3, 5, and 2
 * replications receive offsets 0, 3, and 8.
 *
 * If [streamAdvanceSpacing] is supplied, the same fixed spacing is used between
 * selected scenarios. This is useful when callers want stable offsets even if
 * scenario replication counts later change.
 *
 * Invalid indices in [scenarios] are ignored. Assignment follows the order of
 * the supplied progression, so a descending progression assigns offsets in
 * descending index order.
 *
 * @param scenarios indices of scenarios to assign; defaults to the full list
 * @param startingStreamAdvance first assigned advance value; must be >= 0
 * @param streamAdvanceSpacing fixed spacing between selected scenarios; null uses cumulative replication counts
 * @return this list for fluent configuration
 */
@JvmOverloads
fun List<Scenario>.assignIndependentStreamAdvances(
    scenarios: IntProgression = indices,
    startingStreamAdvance: Long = 0,
    streamAdvanceSpacing: Long? = null
): List<Scenario> {
    require(startingStreamAdvance >= 0) { "startingStreamAdvance must be >= 0" }
    require(startingStreamAdvance < RNStreamControlIfc.SUB_STREAMS_PER_STREAM) {
        "startingStreamAdvance must be less than ${RNStreamControlIfc.SUB_STREAMS_PER_STREAM}, the number of sub-streams in a stream"
    }
    streamAdvanceSpacing?.let {
        require(it >= 1) { "streamAdvanceSpacing must be >= 1" }
    }

    var nextAdvance = startingStreamAdvance
    for (index in scenarios) {
        if (index !in indices) continue

        val scenario = this[index]
        scenario.useStreamAdvance(nextAdvance)
        // a sum past the last sub-stream is refused when it is assigned to the next scenario
        nextAdvance = addSubStreamCounts(nextAdvance, streamAdvanceSpacing ?: scenario.scenarioRunParameters.numberOfReplications.toLong())
    }
    return this
}

/**
 * Adds two non-negative sub-stream counts, giving Long.MAX_VALUE when the sum would not fit, so that a
 * sum past the last sub-stream is refused, as such, where it is used rather than overflowing here.
 */
internal fun addSubStreamCounts(a: Long, b: Long): Long = if (b > Long.MAX_VALUE - a) Long.MAX_VALUE else a + b
