package ksl.simopt.evaluator

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import ksl.utilities.random.rng.RNStreamControlIfc
import org.junit.jupiter.api.Test

class StreamTapePolicyTest {

    private fun inputs(vararg reps: Int): List<ModelInputs> =
        reps.map { ModelInputs(modelIdentifier = "M", numReplications = it, inputs = mapOf("x" to 1.0)) }

    @Test
    fun independentAdvancesCumulativelyWithinAndAcrossRequests() {
        val policy = StreamTapePolicy()
        assertEquals(listOf(0L, 3L), policy.advancesFor(inputs(3, 3), crnOption = false))
        assertEquals(6, policy.position)
        // A second request continues the tape rather than restarting at 0 (the cross-request fix).
        assertEquals(listOf(6L, 9L), policy.advancesFor(inputs(3, 3), crnOption = false))
        assertEquals(12, policy.position)
    }

    @Test
    fun crnSharesBlockThenAdvancesByMaxReps() {
        val policy = StreamTapePolicy()
        assertEquals(listOf(0L, 0L, 0L), policy.advancesFor(inputs(2, 5, 3), crnOption = true))
        assertEquals(5, policy.position)   // advanced by the request's max replications (5)
        assertEquals(listOf(5L, 5L), policy.advancesFor(inputs(4, 1), crnOption = true))
        assertEquals(9, policy.position)   // 5 + max(4, 1)
    }

    @Test
    fun mixedIndependentThenCrnSharesOneTape() {
        val policy = StreamTapePolicy()
        assertEquals(listOf(0L, 2L), policy.advancesFor(inputs(2, 2), crnOption = false))   // tape -> 4
        assertEquals(listOf(4L, 4L), policy.advancesFor(inputs(3, 3), crnOption = true))    // tape -> 7
        assertEquals(7, policy.position)
    }

    @Test
    fun emptyInputsYieldNoAdvancesAndLeaveTapeUnchanged() {
        val policy = StreamTapePolicy()
        policy.advancesFor(inputs(3), crnOption = false)   // tape -> 3
        assertEquals(emptyList<Int>(), policy.advancesFor(emptyList<ModelInputs>(), crnOption = false))
        assertEquals(3, policy.position)
    }

    @Test
    fun resetReturnsTapeToZero() {
        val policy = StreamTapePolicy()
        policy.advancesFor(inputs(5), crnOption = false)
        policy.reset()
        assertEquals(0, policy.position)
    }

    @Test
    fun initialPositionOffsetsTheTapeAndReset() {
        val policy = StreamTapePolicy(initialPosition = 100)
        assertEquals(100, policy.position)
        assertEquals(100, policy.initialPosition)
        assertEquals(listOf(100L, 103L), policy.advancesFor(inputs(3, 3), crnOption = false))
        assertEquals(106, policy.position)
        // reset returns to the configured initial position, not to zero
        policy.reset()
        assertEquals(100, policy.position)
    }

    @Test
    fun memberBlockOffsetsProduceNonOverlappingSubStreamRegions() {
        val blockSize = 1000L
        val consumedPositions = mutableListOf<Long>()
        for (member in 0 until 4) {
            val policy = StreamTapePolicy(initialPosition = member * blockSize)
            val advances = policy.advancesFor(inputs(5, 5, 5), crnOption = false)
            // each point consumes sub-streams [advance, advance + reps)
            for (advance in advances) {
                for (subStream in advance until advance + 5) {
                    consumedPositions.add(subStream)
                }
            }
            // the member stayed within its own block
            assertEquals(member * blockSize + 15, policy.position)
        }
        // no sub-stream index is consumed by two members
        assertEquals(consumedPositions.size, consumedPositions.toSet().size)
    }

    // ── The replication-count overload ────────────────────────────────────────
    //
    // Positioning a run on the tape depends on nothing about a point except how many replications
    // it consumes, so the arithmetic is reusable by any harness that positions replications
    // absolutely -- without it having to manufacture ModelInputs values it has no other use for.

    /**
     * The two overloads must be one implementation, not two that agree today. Driving each with the
     * same replication counts from a fresh tape has to give identical advances and an identical
     * final position, under both stream options.
     */
    @Test
    fun theCountOverloadAndTheModelInputsOverloadAgree() {
        for (crn in listOf(false, true)) {
            for (counts in listOf(listOf(3, 3), listOf(2, 5, 3), listOf(7), listOf(4, 1, 4, 1))) {
                val viaInputs = StreamTapePolicy()
                val viaCounts = StreamTapePolicy()
                assertEquals(
                    viaInputs.advancesFor(inputs(*counts.toIntArray()), crnOption = crn),
                    viaCounts.advancesFor(counts, crnOption = crn)
                ) { "advances differ for counts=$counts crn=$crn" }
                assertEquals(viaInputs.position, viaCounts.position) {
                    "tape position differs for counts=$counts crn=$crn"
                }
            }
        }
    }

    /** The tape is one tape: the overloads can be interleaved on the same policy. */
    @Test
    fun theOverloadsShareOneTape() {
        val policy = StreamTapePolicy()
        assertEquals(listOf(0L, 2L), policy.advancesFor(listOf(2, 2), crnOption = false))
        assertEquals(listOf(4L, 4L), policy.advancesFor(inputs(3, 3), crnOption = true))
        assertEquals(listOf(7L), policy.advancesFor(listOf(5), crnOption = false))
        assertEquals(12, policy.position)
    }

    @Test
    fun emptyCountsYieldNoAdvancesAndLeaveTapeUnchanged() {
        val policy = StreamTapePolicy(initialPosition = 9)
        assertEquals(emptyList<Int>(), policy.advancesFor(emptyList<Int>(), crnOption = false))
        assertEquals(9, policy.position)
    }

    /** A negative count would silently move the tape backwards, overlapping what was already used. */
    @Test
    fun aNegativeReplicationCountIsRejected() {
        val policy = StreamTapePolicy()
        assertThrows(IllegalArgumentException::class.java) {
            policy.advancesFor(listOf(3, -1), crnOption = false)
        }
    }

    // ── Chained blocks ────────────────────────────────────────────────────────

    @Test
    fun runsArePlacedWhollyInsideABlockAndChainToTheMembersNextBlock() {
        // member 1 of 3, blocks of 10: its blocks start at 10, 40, 70, ...
        val policy = StreamTapePolicy(initialPosition = 10, blockSize = 10, blockStride = 3)
        assertEquals(listOf(10L, 14L, 40L), policy.advancesFor(listOf(4, 4, 4), crnOption = false))
        assertEquals(44L, policy.position)
        assertEquals(2L, policy.blocksUsed)
        // the skipped end of the first block counts: more than one block was consumed
        assertEquals(14L, policy.substreamsConsumed)
    }

    @Test
    fun aCommonRandomNumbersRequestIsPlacedByItsLargestCount() {
        val policy = StreamTapePolicy(initialPosition = 0, blockSize = 10, blockStride = 2)
        assertEquals(listOf(0L, 0L), policy.advancesFor(listOf(3, 6), crnOption = true))
        // 6 used; the next request needs 5, which does not fit in the 4 left, so it starts block 1 at 20
        assertEquals(listOf(20L, 20L), policy.advancesFor(listOf(2, 5), crnOption = true))
        assertEquals(25L, policy.position)
    }

    @Test
    fun runsInsideTheFirstBlockMatchTheUnblockedTape() {
        val plain = StreamTapePolicy(initialPosition = 1000)
        val blocked = StreamTapePolicy(initialPosition = 1000, blockSize = 1000, blockStride = 5)
        for (counts in listOf(listOf(3, 7), listOf(10), listOf(2, 2, 2))) {
            for (crn in listOf(false, true)) {
                assertEquals(plain.advancesFor(counts, crn), blocked.advancesFor(counts, crn))
            }
        }
        assertEquals(1L, blocked.blocksUsed)
    }

    @Test
    fun membersSharingAStrideNeverShareASubStream() {
        val blockSize = 10L
        val members = 3
        val used = mutableListOf<Pair<Int, Long>>()
        for (k in 0 until members) {
            val policy = StreamTapePolicy(initialPosition = k * blockSize, blockSize = blockSize, blockStride = members.toLong())
            // member 0 runs far past its first block; the others less so
            repeat(if (k == 0) 12 else 4) {
                val counts = listOf(3, 4)
                for ((advance, count) in policy.advancesFor(counts, crnOption = false).zip(counts)) {
                    for (s in advance until advance + count) used.add(k to s)
                }
            }
        }
        val owners = used.groupBy({ it.second }, { it.first })
        assertTrue(owners.values.all { it.size == 1 }) { "a sub-stream was used twice: ${owners.filterValues { it.size > 1 }}" }
    }

    @Test
    fun aRunLargerThanABlockIsRefusedAndLeavesTheTapeWhereItWas() {
        val policy = StreamTapePolicy(initialPosition = 0, blockSize = 10)
        policy.advancesFor(listOf(4), crnOption = false)
        assertThrows(SubStreamsExhaustedException::class.java) { policy.advancesFor(listOf(3, 11), crnOption = false) }
        assertThrows(SubStreamsExhaustedException::class.java) { policy.advancesFor(listOf(3, 11), crnOption = true) }
        assertEquals(4L, policy.position)
        assertEquals(listOf(4L), policy.advancesFor(listOf(3), crnOption = false))
    }

    @Test
    fun aBlockThatWouldStartPastTheEndOfTheStreamIsRefused() {
        val end = RNStreamControlIfc.SUB_STREAMS_PER_STREAM
        val blocked = StreamTapePolicy(initialPosition = end - 10, blockSize = 10)
        assertEquals(listOf(end - 10), blocked.advancesFor(listOf(6), crnOption = false))
        assertThrows(SubStreamsExhaustedException::class.java) { blocked.advancesFor(listOf(6), crnOption = false) }
        // the unblocked tape is one block running to the end of the stream
        val plain = StreamTapePolicy(initialPosition = end - 5)
        assertEquals(listOf(end - 5), plain.advancesFor(listOf(5), crnOption = false))
        assertThrows(SubStreamsExhaustedException::class.java) { plain.advancesFor(listOf(1), crnOption = false) }
    }

    @Test
    fun resetReturnsToTheFirstBlock() {
        val policy = StreamTapePolicy(initialPosition = 10, blockSize = 10, blockStride = 2)
        policy.advancesFor(listOf(8, 8), crnOption = false)
        policy.reset()
        assertEquals(10L, policy.position)
        assertEquals(1L, policy.blocksUsed)
        assertEquals(0L, policy.substreamsConsumed)
    }
}
