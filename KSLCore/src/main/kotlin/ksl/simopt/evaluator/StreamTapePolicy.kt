package ksl.simopt.evaluator

import ksl.utilities.random.rng.RNStreamControlIfc

/**
 * Computes the sub-stream advance applied before each point of an [EvaluationRequest] is run, so
 * that consecutive requests draw fresh, non-overlapping random numbers — exactly the way a reused
 * model's streams advance continuously in [SimulationProvider].
 *
 * The policy holds a persistent tape position (a sub-stream index) that survives across requests:
 *  - **Independent streams** (`crnOption == false`): each point consumes its replications and the
 *    tape advances cumulatively, so point i runs on sub-streams [position, position + numReplications).
 *  - **Common random numbers** (`crnOption == true`): every point of the request starts at the
 *    current tape position (the same block, for paired comparison) and the tape then advances by the
 *    request's maximum replication count.
 *
 * Each planned run is positioned **absolutely** (reset-to-start + advance), so the advances returned
 * here do not depend on which model executes a point or in what order. This lets one policy drive
 * both the sequential [SimulationProvider] and the concurrent [ParallelSimulationProvider] (including
 * a pool of reused models) and have them produce identical streams.
 *
 * Not thread-safe: [advancesFor] mutates the tape position. It is intended to be called once per
 * request on the single solver thread, before the request fans out to workers.
 *
 * **Blocks.** A tape can be confined to blocks. With [blockSize] given, each run is placed wholly
 * inside one block: a run that would cross the end of the block it is in starts at the beginning of
 * the tape's next block instead, and the sub-streams it skipped are left unused. Block j starts at
 * initialPosition + j * blockSize * blockStride, so tapes that start at consecutive multiples of a
 * block size and share a stride equal to their number interleave their blocks and never share a
 * sub-stream, however far any of them runs. Concurrent solver members are given tapes of this kind.
 * Without [blockSize] the tape is one block running from its initial position to the end of the
 * stream.
 *
 * **Running out.** A request the tape cannot place throws [SubStreamsExhaustedException] and leaves
 * the tape as it was: a run larger than a block, a next block that would reach past the end of the
 * stream, or a tape that has used [blockLimit] blocks. A solver whose evaluation runs out this way
 * stops, keeping what it has found.
 *
 * @param initialPosition the sub-stream index at which the tape begins; defaults to 0. Must be
 * non-negative and less than the number of sub-streams in a stream.
 * @param blockSize the number of sub-streams in a block; null (the default) for a single block that
 * runs to the end of the stream. Must be positive when given.
 * @param blockStride the distance between the tape's consecutive blocks, counted in blocks; 1 (the
 * default) makes them adjacent. Must be positive.
 * @param blockLimit the most blocks the tape may use; unlimited by default. Must be positive.
 */
class StreamTapePolicy @JvmOverloads constructor(
    initialPosition: Long = 0,
    blockSize: Long? = null,
    blockStride: Long = 1,
    blockLimit: Long = Long.MAX_VALUE
) {

    init {
        require(initialPosition >= 0) { "The initial tape position must be non-negative" }
        require(initialPosition < RNStreamControlIfc.SUB_STREAMS_PER_STREAM) {
            "The initial tape position must be less than ${RNStreamControlIfc.SUB_STREAMS_PER_STREAM}, the number of sub-streams in a stream"
        }
        require(blockSize == null || blockSize > 0) { "The block size must be positive; was $blockSize" }
        require(blockStride > 0) { "The block stride must be positive; was $blockStride" }
        require(blockLimit > 0) { "The block limit must be positive; was $blockLimit" }
    }

    private val myInitialPosition: Long = initialPosition

    /** The block size; a single block to the end of the stream when no size was given. */
    private val myBlockSize: Long = blockSize ?: (RNStreamControlIfc.SUB_STREAMS_PER_STREAM - initialPosition)

    private val myBlockStride: Long = blockStride

    private val myBlockLimit: Long = blockLimit

    private var myPosition: Long = initialPosition

    /** The 0-based index, within this tape, of the block the position is in. */
    private var myBlock: Long = 0

    private var myExhausted: Boolean = false

    /** The current tape position (the next free sub-stream index). */
    val position: Long
        get() = myPosition

    /** The position at which this tape began (and to which reset() returns). */
    @Suppress("unused")
    val initialPosition: Long
        get() = myInitialPosition

    /** The number of sub-streams in a block. */
    val blockSize: Long
        get() = myBlockSize

    /** The number of blocks the tape has reached, counting the first; at least 1. */
    val blocksUsed: Long
        get() = myBlock + 1

    /**
     * The sub-streams the tape has taken from its own blocks: every block it left, in full (the
     * sub-streams skipped at the end of a block included), plus what it used of the block it is in.
     * More than [blockSize] exactly when the tape has moved past its first block.
     */
    val substreamsConsumed: Long
        get() = myBlock * myBlockSize + (myPosition - blockStart(myBlock)!!)

    /** True once a request has been refused because the tape could not place it. */
    val isExhausted: Boolean
        get() = myExhausted

    /**
     * Returns the pre-run sub-stream advance for each point of [inputs], in request order, and moves
     * the tape forward. See the class documentation for the independent vs. CRN semantics.
     *
     * @param inputs the points of the request, in order
     * @param crnOption true for common random numbers (all points share the current block), false for
     * independent, non-overlapping stream blocks
     * @return the advance to apply (as `numberOfStreamAdvancesPriorToRunning`) for each point
     */
    fun advancesFor(inputs: List<ModelInputs>, crnOption: Boolean): List<Long> =
        advancesFor(inputs.map { it.numReplications }, crnOption)

    /**
     * Returns the pre-run sub-stream advance for each of a sequence of runs described only by how
     * many replications each consumes, in order, and moves the tape forward. See the class
     * documentation for the independent vs. CRN semantics.
     *
     * This is the whole of the arithmetic: positioning a run on the tape depends on nothing about a
     * point except its replication count. The [ModelInputs] overload above reads exactly that from
     * each input and delegates here, so a harness outside `ksl.simopt` that positions replications
     * absolutely on a sub-stream tape can reuse this policy rather than manufacture `ModelInputs`
     * values it has no other use for, or hand-roll a weaker version of the same rule.
     *
     * Overloaded on the Kotlin side only: a `List<ModelInputs>` and a `List<Int>` erase to the same
     * JVM signature, so this carries a distinct `@JvmName` and Java callers reach it as
     * `advancesForReplicationCounts`.
     *
     * @param replicationCounts the replications each run will consume, in order; each must be
     * non-negative
     * @param crnOption true for common random numbers (every run shares the current block), false
     * for independent, non-overlapping blocks
     * @return the advance to apply (as `numberOfStreamAdvancesPriorToRunning`) for each run
     */
    @JvmName("advancesForReplicationCounts")
    fun advancesFor(replicationCounts: List<Int>, crnOption: Boolean): List<Long> {
        if (replicationCounts.isEmpty()) return emptyList()
        require(replicationCounts.all { it >= 0 }) {
            "A replication count must be non-negative; got $replicationCounts"
        }
        // placed on copies, so a request that cannot be placed leaves the tape as it was
        var position = myPosition
        var block = myBlock
        fun place(count: Int): Long {
            if (position + count > blockEnd(block)) {
                val next = block + 1
                val nextStart = if (count <= myBlockSize && next < myBlockLimit) blockStart(next) else null
                if (nextStart == null || nextStart + count > blockEnd(next)) {
                    myExhausted = true
                    throw SubStreamsExhaustedException(
                        "The sub-stream tape cannot place a run of $count replications: " +
                                exhaustionReason(count, next) + " (tape at $myPosition, block size $myBlockSize)."
                    )
                }
                block = next
                position = nextStart
            }
            return position.also { position += count }
        }
        val advances = if (crnOption) {
            val advance = place(replicationCounts.max())
            List(replicationCounts.size) { advance }
        } else {
            replicationCounts.map { place(it) }
        }
        myPosition = position
        myBlock = block
        return advances
    }

    /** Resets the tape to its initial position, in its first block. Primarily useful for tests. */
    fun reset() {
        myPosition = myInitialPosition
        myBlock = 0
        myExhausted = false
    }

    /** The first sub-stream of the tape's block [block], or null when it lies at or past the end of the stream. */
    private fun blockStart(block: Long): Long? {
        if (block == 0L) return myInitialPosition
        return try {
            val start = Math.addExact(myInitialPosition, Math.multiplyExact(Math.multiplyExact(block, myBlockSize), myBlockStride))
            start.takeIf { it < RNStreamControlIfc.SUB_STREAMS_PER_STREAM }
        } catch (_: ArithmeticException) {
            null
        }
    }

    /** One past the last sub-stream of block [block] that a run may use; never past the end of the stream. */
    private fun blockEnd(block: Long): Long {
        val start = blockStart(block) ?: return RNStreamControlIfc.SUB_STREAMS_PER_STREAM
        return minOf(start + myBlockSize, RNStreamControlIfc.SUB_STREAMS_PER_STREAM)
    }

    private fun exhaustionReason(count: Int, next: Long): String = when {
        count > myBlockSize -> "it is larger than a block"
        next >= myBlockLimit -> "the tape has used all $myBlockLimit of its blocks"
        else -> "the next block would reach past the last sub-stream of the stream"
    }
}
