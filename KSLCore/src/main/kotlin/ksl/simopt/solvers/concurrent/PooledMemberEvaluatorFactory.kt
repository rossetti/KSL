package ksl.simopt.solvers.concurrent

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import ksl.simopt.cache.MemorySolutionCache
import ksl.simopt.cache.SolutionCacheIfc
import ksl.simopt.evaluator.Evaluator
import ksl.simopt.evaluator.EvaluatorIfc
import ksl.simopt.evaluator.SimulationProvider
import ksl.simopt.evaluator.StreamTapePolicy
import ksl.simopt.evaluator.silenceModelReporting
import ksl.simopt.problem.ProblemDefinition
import ksl.simulation.ExperimentRunParametersIfc
import ksl.simulation.Model
import ksl.simulation.ModelBuilderIfc
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The standard member-evaluator provisioner: each member gets its own sequential
 * `SimulationProvider` over a pooled, silenced model, with a private solution cache and a
 * stream tape starting at the member's block offset.
 *
 * Model pooling mirrors `ParallelSimulationProvider`: models are borrowed from a
 * concurrent queue and built fresh only when the pool is empty, so the number of builds
 * settles at the worker count rather than the member count. Because every simulation run
 * positions its streams absolutely (reset plus advance, driven by the member's tape
 * policy) and run parameters are restored after each request, a reused model behaves
 * identically to a fresh one. A member that fails mid-run has its model discarded rather
 * than returned to the pool.
 *
 * Stream independence across members (and reproducibility regardless of scheduling)
 * comes from deterministic block partitioning of the sub-stream tape: member k's first
 * block starts at k times [substreamBlockSize], and once [reserveBlocks] has laid out M
 * members, its block j starts at (k + j * M) times that size. A member that runs past a
 * block continues on its next one, so members never share a sub-stream; a member that
 * runs out of sub-streams stops early, and the factory logs a warning when it is released.
 * Without [reserveBlocks] each member has its first block only.
 *
 * The supplied model builder MUST return an independent, freshly built model on each
 * call (the same contract as `ParallelSimulationProvider`).
 *
 * @param problemDefinition the problem the member evaluators serve; checked for
 * input/response compatibility against the first built model (or ahead of time by
 * [checkModel]). A model that does not fit fails every member, with a message naming
 * what is missing
 * @param modelBuilder builds a fresh model per call; must yield independent instances
 * @param modelConfiguration opaque configuration forwarded to the model builder
 * @param baseRunParameters run parameters applied when building models; when null the
 * builder's defaults apply
 * @param substreamBlockSize the per-member sub-stream block; see [ConcurrentRunOptions]
 * @param solutionCacheFactory creates each member's private solution cache; return null
 * for no caching. The default creates a fresh in-memory cache per member, which makes
 * "clear the cache between runs" structural: each member's cache is born empty and dies
 * with the member.
 */
class PooledMemberEvaluatorFactory(
    private val problemDefinition: ProblemDefinition,
    private val modelBuilder: ModelBuilderIfc,
    private val modelConfiguration: Map<String, String>? = null,
    private val baseRunParameters: ExperimentRunParametersIfc? = null,
    private val substreamBlockSize: Int = ConcurrentRunOptions.DEFAULT_SUBSTREAM_BLOCK_SIZE,
    private val solutionCacheFactory: () -> SolutionCacheIfc? = { MemorySolutionCache() }
) : MemberEvaluatorFactoryIfc {

    init {
        require(substreamBlockSize > 0) { "substreamBlockSize must be > 0" }
    }

    private val myModelPool = ConcurrentLinkedQueue<Model>()
    private val myBorrowedModels = ConcurrentHashMap<Int, Model>()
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
    /** True once a built model has been checked against the problem; guarded by the build lock. */
    private var myModelChecked = false

    /** Why the checked model does not fit the problem, or null when it fits or none has been checked yet. */
    @Volatile
    private var myModelProblem: String? = null

    override fun createEvaluator(memberIndex: Int): EvaluatorIfc {
        // laid out before a model is borrowed, so a refused index holds nothing
        val tapePolicy = memberTapePolicy(memberIndex, substreamBlockSize, myMemberCount)
        // a model that did not fit the problem fails every member, with the same message, without building another
        myModelProblem?.let { throw IllegalArgumentException(it) }
        val model = myModelPool.poll() ?: buildFreshModel()
        myBorrowedModels[memberIndex] = model
        myTapePolicies[memberIndex] = tapePolicy
        val provider = SimulationProvider(model, null, tapePolicy)
        return Evaluator(problemDefinition, provider, solutionCacheFactory())
    }

    override fun release(memberIndex: Int, evaluator: EvaluatorIfc, reusable: Boolean) {
        val tapePolicy = myTapePolicies.remove(memberIndex)
        if (tapePolicy != null) {
            mySubstreamUsage[memberIndex] = recordSubstreamUsage(memberIndex, tapePolicy, substreamBlockSize, logger)
        }
        val model = myBorrowedModels.remove(memberIndex)
        if (model != null && reusable) {
            myModelPool.offer(model)
        }
    }

    // Model construction is serialized. A model builder is ordinary user code that runs once per
    // fresh model, and members build theirs on worker threads, so without this several builders
    // run at the same time and any state they share is contended. The known case is that a
    // free-standing random variable -- the documented way to give a model its randomness --
    // consults the shared default stream provider, whose thread safety this no longer depends on
    // but which is not the only thing a builder might touch. Construction is a small, one-off
    // part of a member's life and models are pooled and reused, so the serialization costs
    // little and buys determinism that does not rest on assumptions about the builder.
    private val myBuildLock = Any()

    private fun buildFreshModel(): Model = synchronized(myBuildLock) {
        myModelProblem?.let { throw IllegalArgumentException(it) }
        val model = modelBuilder.build(modelConfiguration, baseRunParameters)
        silenceModelReporting(model)
        if (!myModelChecked) {
            // the first model built is checked, and the answer kept for every later member
            myModelProblem = problemDefinition.modelCompatibilityProblem(model)
            myModelChecked = true
            myModelProblem?.let { throw IllegalArgumentException(it) }
        }
        return model
    }

    /**
     * Checks that the models this factory builds fit its problem, before any member runs: builds one model, checks it
     * with `ProblemDefinition.modelCompatibilityProblem`, and remembers the answer. The model is kept in the pool, so
     * the first member to run uses it. When the check fails, every member this factory serves fails with the message
     * returned, as it would had the check happened when the first member built its model. A factory that has already
     * checked a model returns the remembered answer without building another.
     *
     * @return null when the model fits the problem; otherwise a message naming the missing input keys and response
     * names
     */
    fun checkModel(): String? = synchronized(myBuildLock) {
        if (!myModelChecked) {
            val model = modelBuilder.build(modelConfiguration, baseRunParameters)
            silenceModelReporting(model)
            myModelProblem = problemDefinition.modelCompatibilityProblem(model)
            myModelChecked = true
            if (myModelProblem == null) myModelPool.offer(model)
        }
        return myModelProblem
    }

    override fun substreamUsage(memberIndex: Int): SubstreamUsage? = mySubstreamUsage[memberIndex]

    companion object {
        val logger: KLogger = KotlinLogging.logger {}
    }
}
