package ksl.simopt.benchmark

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import ksl.simopt.cache.MemorySolutionCache
import ksl.simopt.cache.SolutionCacheIfc
import ksl.simopt.evaluator.Evaluator
import ksl.simopt.evaluator.EvaluatorIfc
import ksl.simopt.evaluator.ResponseFunctionBuilderIfc
import ksl.simopt.evaluator.ResponseFunctionOracle
import ksl.simopt.evaluator.StreamTapePolicy
import ksl.simopt.solvers.concurrent.memberTapePolicy
import ksl.simopt.solvers.concurrent.recordSubstreamUsage
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.solvers.concurrent.ConcurrentRunOptions
import ksl.simopt.solvers.concurrent.MemberEvaluatorFactoryIfc
import ksl.simopt.solvers.concurrent.SubstreamUsage
import java.util.concurrent.ConcurrentHashMap

/**
 *  Provisions per-member evaluators over a response function — the synthetic and static
 *  Monte Carlo counterpart of `ksl.simopt.solvers.concurrent.PooledMemberEvaluatorFactory`.
 *  Each member gets its own `ResponseFunctionOracle` with a private solution cache and a
 *  stream tape on the member's own chain of sub-stream blocks, so concurrently running
 *  members never share a sub-stream, regardless of scheduling.
 *
 *  There is nothing expensive to pool (no built models), so every member simply receives
 *  fresh resources: a fresh, identically seeded stream provider, a fresh response
 *  function built against it (the `ResponseFunctionBuilderIfc` contract — the same
 *  fresh-instance-per-member pattern as a model builder), and a tape on the member's
 *  blocks, laid out as `PooledMemberEvaluatorFactory` lays them out. On release the factory
 *  records the member's tape consumption and logs a warning if the member ran out of
 *  sub-streams, which stopped its solver early and calls for a larger block size.
 *
 *  The builder is shared across members and invoked concurrently on worker threads, so
 *  it must be safe for concurrent calls; the instances it returns are member-private.
 *
 *  @param problemDefinition the problem the member evaluators serve; the oracle serves
 *  the problem's model identifier and its full response-name set
 *  @param responseFunctionBuilder builds each member's fresh response function against
 *  that member's provider, acquiring all randomness at construction
 *  @param microRepSampleSize the number of response-function evaluations averaged into
 *  one replication (observation); the default of 1 makes an observation a single raw
 *  evaluation — see `ResponseFunctionOracle`
 *  @param substreamBlockSize the per-member sub-stream block; see `ConcurrentRunOptions`
 *  @param solutionCacheFactory creates each member's private solution cache; return null
 *  for no caching. The default creates a fresh in-memory cache per member.
 */
class FunctionMemberEvaluatorFactory(
    private val problemDefinition: ProblemDefinition,
    private val responseFunctionBuilder: ResponseFunctionBuilderIfc,
    private val microRepSampleSize: Int = 1,
    private val substreamBlockSize: Int = ConcurrentRunOptions.DEFAULT_SUBSTREAM_BLOCK_SIZE,
    private val solutionCacheFactory: () -> SolutionCacheIfc? = { MemorySolutionCache() }
) : MemberEvaluatorFactoryIfc {

    init {
        require(microRepSampleSize >= 1) { "The micro replication sample size must be >= 1" }
        require(substreamBlockSize > 0) { "substreamBlockSize must be > 0" }
    }

    private val myTapePolicies = ConcurrentHashMap<Int, StreamTapePolicy>()
    private val mySubstreamUsage = ConcurrentHashMap<Int, SubstreamUsage>()

    /** The member count laid out by [reserveBlocks]; null until then. Set before members start, read on their threads. */
    @Volatile
    private var myMemberCount: Int? = null

    /**
     * Lays out each member's chain of sub-stream blocks for [memberCount] members, and refuses
     * member indices at or above it from now on. Without it each member has one block, and a
     * member that runs out of it stops early.
     */
    override fun reserveBlocks(memberCount: Int) {
        require(memberCount > 0) { "The member count must be positive; was $memberCount" }
        myMemberCount = memberCount
    }

    override fun createEvaluator(memberIndex: Int): EvaluatorIfc {
        require(memberIndex >= 0) { "The member index must be non-negative" }
        val tapePolicy = memberTapePolicy(memberIndex, substreamBlockSize, myMemberCount)
        myTapePolicies[memberIndex] = tapePolicy
        val oracle = ResponseFunctionOracle(
            modelIdentifier = problemDefinition.modelIdentifier,
            responseNames = problemDefinition.allResponseNames.toSet(),
            responseFunctionBuilder = responseFunctionBuilder,
            microRepSampleSize = microRepSampleSize,
            streamTapePolicy = tapePolicy
        )
        return Evaluator(problemDefinition, oracle, solutionCacheFactory())
    }

    override fun release(memberIndex: Int, evaluator: EvaluatorIfc, reusable: Boolean) {
        val tapePolicy = myTapePolicies.remove(memberIndex) ?: return
        mySubstreamUsage[memberIndex] = recordSubstreamUsage(memberIndex, tapePolicy, substreamBlockSize, logger)
    }

    override fun substreamUsage(memberIndex: Int): SubstreamUsage? = mySubstreamUsage[memberIndex]

    companion object {
        val logger: KLogger = KotlinLogging.logger {}
    }
}
