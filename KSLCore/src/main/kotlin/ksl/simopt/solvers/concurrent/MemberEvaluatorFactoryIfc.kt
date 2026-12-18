package ksl.simopt.solvers.concurrent

import io.github.oshai.kotlinlogging.KLogger
import ksl.simopt.evaluator.EvaluatorIfc
import ksl.simopt.evaluator.StreamTapePolicy
import ksl.utilities.random.rng.RNStreamControlIfc

/**
 * Provisions the per-member evaluation resources for concurrent solver execution.
 *
 * Nothing above the simulation oracle in the evaluation stack is thread-safe (evaluator
 * counters, solution caches, the stream tape policy, a reused model), so concurrency is
 * achieved by isolation: each concurrently running member gets an evaluator whose entire
 * resource chain is private to it. Implementations may pool expensive resources (built
 * models) across members, as long as a resource is only ever held by one member at a
 * time.
 *
 * Both functions are invoked on member worker threads and must be safe to call
 * concurrently for different member indices.
 */
interface MemberEvaluatorFactoryIfc {

    /**
     * Tells the factory how many members its evaluators will serve, before any is created, so that it can lay
     * out their sub-stream blocks: each member gets a chain of blocks that no other member's chain reaches, so a
     * member that runs past its first block moves on to blocks of its own rather than into another member's
     * streams. A factory that keeps member indices to that count may refuse an index at or above it. Called by
     * the concurrent runner with its number of members; the default does nothing.
     *
     * @param memberCount the number of members; positive
     */
    fun reserveBlocks(memberCount: Int) {
    }

    /**
     * Creates the private evaluator for the member with the given index. Called once per
     * member, on the member's worker thread, before the member's solver is created.
     *
     * @param memberIndex the 0-based member index; implementations use it to assign the
     * member's stream-tape blocks
     * @return an evaluator private to this member
     */
    fun createEvaluator(memberIndex: Int): EvaluatorIfc

    /**
     * Releases the member's evaluator resources after the member finished (successfully
     * or not). Called exactly once per successful createEvaluator call, on the member's
     * worker thread.
     *
     * @param memberIndex the member's index
     * @param evaluator the evaluator returned by createEvaluator for this member
     * @param reusable true when the member completed normally and its resources (e.g.
     * the built model) can be safely reused by later members; false when the member
     * failed mid-run and the resources should be discarded
     */
    fun release(memberIndex: Int, evaluator: EvaluatorIfc, reusable: Boolean) {
    }

    /**
     * How many sub-streams the member consumed against the block it was given, once it has been
     * released; null when the factory does not track it or the member has not been released.
     *
     * It says how many of its blocks the member used, and whether it ran out of sub-streams, which
     * stops its solver early. Recording it lets a finished study say which cells that happened to.
     *
     * @param memberIndex the member's index
     */
    fun substreamUsage(memberIndex: Int): SubstreamUsage? = null
}

/**
 * A member's sub-stream consumption against its reserved blocks.
 *
 * @param consumed the number of sub-streams the member took from its blocks: every block it moved
 * past, in full, plus what it used of its last one
 * @param blockSize the size of each block reserved for it
 * @param blocksUsed the number of its blocks the member reached, counting the first
 * @param exhausted true when the member ran out of sub-streams, which stopped its solver early
 */
data class SubstreamUsage @JvmOverloads constructor(
    val consumed: Long,
    val blockSize: Int,
    val blocksUsed: Long = 1,
    val exhausted: Boolean = false
) {

    /**
     * True when the member ran past its first block. It then continued on blocks of its own, so its
     * streams still do not overlap another member's; a larger block keeps a member in one block.
     */
    val isOverrun: Boolean
        get() = consumed > blockSize
}

/**
 * The stream tape of member [memberIndex] whose blocks hold [blockSize] sub-streams each. With
 * [memberCount] members laid out, member k's block j starts at (k + j * memberCount) * blockSize,
 * so the members' chains interleave and never meet, and block 0 is the member's block at
 * k * blockSize. With no count, the member has that one block only.
 */
internal fun memberTapePolicy(memberIndex: Int, blockSize: Int, memberCount: Int?): StreamTapePolicy {
    require(memberIndex >= 0) { "The member index must be non-negative; was $memberIndex" }
    require(memberCount == null || memberIndex < memberCount) {
        "Member $memberIndex is outside the $memberCount members whose sub-stream blocks were reserved."
    }
    val blockOffset = memberIndex.toLong() * blockSize
    require(blockOffset < RNStreamControlIfc.SUB_STREAMS_PER_STREAM) {
        "Member $memberIndex with substreamBlockSize $blockSize starts past the last " +
                "sub-stream of a stream; reduce the block size or the member count."
    }
    return if (memberCount == null) {
        StreamTapePolicy(initialPosition = blockOffset, blockSize = blockSize.toLong(), blockLimit = 1)
    } else {
        StreamTapePolicy(initialPosition = blockOffset, blockSize = blockSize.toLong(), blockStride = memberCount.toLong())
    }
}

/** What member [memberIndex]'s [tape] consumed, logged when the member left its first block or ran out. */
internal fun recordSubstreamUsage(memberIndex: Int, tape: StreamTapePolicy, blockSize: Int, logger: KLogger): SubstreamUsage {
    val usage = SubstreamUsage(tape.substreamsConsumed, blockSize, tape.blocksUsed, tape.isExhausted)
    if (usage.exhausted) {
        logger.warn {
            "Member $memberIndex ran out of sub-streams after ${usage.blocksUsed} block(s) of $blockSize, " +
                    "which stopped its solver early. Increase substreamBlockSize."
        }
    } else if (usage.isOverrun) {
        logger.debug {
            "Member $memberIndex used ${usage.blocksUsed} blocks of $blockSize sub-streams, all its own."
        }
    }
    return usage
}
