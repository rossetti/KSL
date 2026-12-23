package ksl.simopt.evaluator

import kotlinx.coroutines.Dispatchers
import ksl.simopt.cache.MemorySolutionCache
import ksl.simopt.cache.SimulationRunCacheIfc
import ksl.simopt.cache.SolutionCacheIfc
import ksl.simopt.problem.InputMap
import ksl.simopt.problem.PenaltyMemory
import ksl.simopt.problem.ProblemDefinition
import ksl.simulation.ExperimentRunParametersIfc
import ksl.simulation.ModelBuilderIfc
import ksl.simulation.SimulationDispatcher

/**
 *  An evaluator should communicate with the simulation oracle to determine
 *  solutions for requests for evaluation from solvers.
 *
 *  @param problemDefinition the problem that the evaluation of responses will be used on
 *  @param simulator the provider of responses from the simulation oracle
 *  @param cache a cache that can be used instead of a costly simulation evaluation
 */
class Evaluator @JvmOverloads constructor(
    val problemDefinition: ProblemDefinition,
    private val simulator: SimulationOracleIfc,
    override val cache: SolutionCacheIfc? = null,
) : EvaluatorIfc {

    override var totalEvaluatorCalls: Int = 0
        private set

    override var totalDesignPointsEvaluated: Int = 0
        private set

    override var totalOracleReplications: Int = 0
        private set

    override var totalCachedReplications: Int = 0
        private set

    // The evaluation clock stamped into produced solutions as their evaluation number.
    // Tracks totalEvaluatorCalls except that it can be reset independently (e.g. between
    // random restarts) without disturbing the cumulative statistics counters above.
    private var myEvaluationClock: Int = 0

    // One-time guard for the memoryful-penalty-without-cache warning (see checkMemoryPenaltyRegime).
    private var myMemoryPenaltyWarningIssued: Boolean = false

    override val evaluationClock: Int
        get() = myEvaluationClock

    override fun resetEvaluationClock() {
        EvaluatorIfc.logger.trace { "Resetting the evaluation clock" }
        myEvaluationClock = 0
    }

    /**
     *  The evaluator collects some basic counts (statistics) on its evaluations.
     *  This function resets all counters to 0 (including the evaluation clock),
     *  perhaps in preparation for another evaluation run.
     */
    @Suppress("unused")
    fun resetEvaluationCounts() {
        EvaluatorIfc.logger.trace { "Resetting evaluator counts" }
        totalEvaluatorCalls = 0
        totalDesignPointsEvaluated = 0
        totalOracleReplications = 0
        totalCachedReplications = 0
        myEvaluationClock = 0
    }

    override fun evaluate(evaluationRequest: EvaluationRequest): Map<ModelInputs, Solution> {
        // a request the stream tape cannot place runs nothing, and so is not counted
        val calls = totalEvaluatorCalls
        val clock = myEvaluationClock
        val designPoints = totalDesignPointsEvaluated
        val oracleReplications = totalOracleReplications
        val cachedReplications = totalCachedReplications
        try {
            return countedEvaluate(evaluationRequest)
        } catch (e: SubStreamsExhaustedException) {
            totalEvaluatorCalls = calls
            myEvaluationClock = clock
            totalDesignPointsEvaluated = designPoints
            totalOracleReplications = oracleReplications
            totalCachedReplications = cachedReplications
            throw e
        }
    }

    private fun countedEvaluate(evaluationRequest: EvaluationRequest): Map<ModelInputs, Solution> {
        EvaluatorIfc.logger.trace { "Evaluator: evaluate() : $evaluationRequest" }
        // 1. Increment the call counter (used as the batch/generation ID) and the clock
        totalEvaluatorCalls++
        myEvaluationClock++
        checkMemoryPenaltyRegime()
        // 2. Increment the total unique design points requested
        totalDesignPointsEvaluated = totalDesignPointsEvaluated + evaluationRequest.modelInputs.size
        if (evaluationRequest.crnOption || !evaluationRequest.cachingAllowed) {
            // The provider should handle the CRN and or simulate the requests with no caching.
            // For CRN, we don't do caching even if the cache exists because we don't want to mix dependent results.
            EvaluatorIfc.logger.trace { "Evaluator: evaluating via simulation: crnOption = ${evaluationRequest.crnOption} : cachingAllowed = ${evaluationRequest.cachingAllowed}" }
            return evaluateViaSimulation(evaluationRequest)
        }
        // caching could be allowed and there is no CRN
        if (cache != null) {
            EvaluatorIfc.logger.trace { "Evaluator: attempting cache based evaluation" }
            return cacheBasedEvaluation(evaluationRequest)
        }
        // there is no cache to worry about, just simulate and return
        EvaluatorIfc.logger.trace { "Evaluator: evaluating via simulation with no caching." }
        return evaluateViaSimulation(evaluationRequest)
    }

    /**
     *  Warns once if a memoryful penalty (for example, a Park and Kim PFM) is configured but this
     *  evaluator has no solution cache. Without a cache, design points are never re-sampled and
     *  merged, so penalty memory cannot accumulate (each solution stays at a single visit) and the
     *  penalty degrades to its memoryless fallback. This is a configuration signal, not an error:
     *  the search still proceeds correctly.
     */
    private fun checkMemoryPenaltyRegime() {
        if (myMemoryPenaltyWarningIssued || cache != null) return
        if (problemDefinition.hasMemoryfulPenalty()) {
            myMemoryPenaltyWarningIssued = true
            EvaluatorIfc.logger.warn {
                "A penalty function with memory (e.g., Park-Kim PFM) is configured but this evaluator " +
                    "has no solution cache, so design points are never re-sampled and penalty memory " +
                    "cannot accumulate. The penalty degrades to its memoryless fallback " +
                    "(DynamicPolynomialPenalty). Provide a solution cache and re-sample design points " +
                    "to engage the memory."
            }
        }
    }

    private fun cacheBasedEvaluation(evaluationRequest: EvaluationRequest): Map<ModelInputs, Solution> {
        require(cache != null) { "The cache must not be null for cache based evaluation" }
        // check with the cache for solutions
        val cachedSolutions = cache.retrieveSolutions(evaluationRequest.modelInputs)

        EvaluatorIfc.logger.trace { "Number of solutions found in the cache: ${cachedSolutions.size}" }
        if (cachedSolutions.isEmpty()) {
            // nothing found in the cache, just evaluate by simulation
            val evaluations = evaluateViaSimulation(evaluationRequest)
            // Put the solutions into the cache
            cache.putAll(evaluations)
            return evaluations
        }
        // The cache retrieved solutions are associated with some requests. The following code will add to
        // the cached solutions by simulating the requests not in the cache and those that require additional replications.
        // Re-stamp every cache hit to the CURRENT batch clock so a reused design point is penalized
        // at the current iteration, not the (stale) iteration at which it first entered the cache.
        // Estimates are preserved; only the penalty clock (evaluationNumber) advances, and
        // reviseRequestReplications reads .count (untouched here) so hit classification is unaffected.
        for ((request, cached) in cachedSolutions.toList()) {
            cachedSolutions[request] = cached.atEvaluation(myEvaluationClock)
        }
        val requests = evaluationRequest.modelInputs
        // Revise and filter the requests based on the replications in the solution cache.
        val requestsToSimulate = reviseRequestReplications(cachedSolutions, requests)
        // Since the cache could satisfy all request requirements, there may not be any requests to simulate.
        if (requestsToSimulate.isNotEmpty()) {
            // There are requests to simulate. Make a new EvaluationRequest for the revised requests.
            val revisedEvaluationRequest = evaluationRequest.instance(requestsToSimulate)
            // Simulate the revised request.
            val simulatedSolutions = evaluateViaSimulation(revisedEvaluationRequest)
            EvaluatorIfc.logger.trace { "Requests simulated, resulting in ${simulatedSolutions.size} solutions" }
            // since some requests could have needed additional replications, we may need to merge solutions
            // from the cache with solutions performed by the oracle
            for ((request, simulatedSolution) in simulatedSolutions) {
                if (cachedSolutions.containsKey(request)) {
                    // merge the solution with the cached solution
                    EvaluatorIfc.logger.trace { "Merging solution with cached solution in solution map." }
                    val cachedSolution = cachedSolutions[request]!!
                    cachedSolutions[request] = mergeSolution(request, cachedSolution, simulatedSolution)
                } else {
                    EvaluatorIfc.logger.trace { "Adding solution to the solution map without merging with cached solution." }
                    cachedSolutions[request] = simulatedSolution
                }
            }
            // update the cache with the new or updated solutions after possible merging
            cache.putAll(cachedSolutions)
        }
        return cachedSolutions
    }

    /**
     *  Because the cache can satisfy some replications,
     *  this function updates the request's original amount requested
     *  so that the simulation oracle does not need to run those replications.
     *  It also filters out any requests that can be fully satisfied from the cache.
     *
     *  @param cachedSolutions the solutions obtained from the cache
     *  @param modelInputs the model inputs that need evaluation
     */
    private fun reviseRequestReplications(
        cachedSolutions: MutableMap<ModelInputs, Solution>,
        modelInputs: List<ModelInputs>
    ): List<ModelInputs> {
        // The cached solutions map has the solutions that are associated with the requests.
        // The modelInputs list holds the possible requests that could be simulated.
        if (cachedSolutions.isEmpty()) {
            // If there are no solutions in the cache for the provided possible requests,
            // then there is nothing to revise in the list.
            return modelInputs
        }
        // There are some cached solutions that need to be reviewed.
        val revisedModelInputs = mutableListOf<ModelInputs>()
        for (modelInput in modelInputs) {
            val cachedSolution = cachedSolutions[modelInput]
            if (cachedSolution != null) {
                // Found the model input in the cache. Need to update it.
                // Determine the number of replications stored in the cache for the associated solution.
                val numRepsInCache = cachedSolution.count.toInt()
                if (numRepsInCache >= modelInput.numReplications) {
                    // Full cache hit
                    // The cache will satisfy all the replications. There is no need to include the input request in the revised inputs.
                    totalCachedReplications = totalCachedReplications + modelInput.numReplications
                } else {
                    // Partial cache hit
                    // The cached solution doesn't have enough replications. We need to simulate more replications.
                    val requiredReps = modelInput.numReplications - numRepsInCache
                    // make the new request
                    val updatedModelInput = modelInput.instance(requiredReps)
                    // capture new request in the revised requests.
                    revisedModelInputs.add(updatedModelInput)
                    // part of the replications will be satisfied by the cache
                    totalCachedReplications = totalCachedReplications + numRepsInCache
                }
            } else {
                // keep the original unchanged
                revisedModelInputs.add(modelInput)
            }
        }
        return revisedModelInputs
    }

    /**
     * Evaluate directly via the simulation oracle (without accessing the cache).
     *
     * @param evaluationRequest  the requested evaluations (input, number of desired replications, and CRN requirements)
     * @return a map of the model inputs with their accompanying solution evaluations
     */
    private fun evaluateViaSimulation(
        evaluationRequest: EvaluationRequest
    ): Map<ModelInputs, Solution> {
        val modelInputs = evaluationRequest.modelInputs
        // 3. Only count the replications actually sent to the simulation oracle
        totalOracleReplications = totalOracleReplications + modelInputs.totalReplications()
        // run the evaluations
        //TODO this is the long-running task
        val cases = simulator.simulate(evaluationRequest)
        val solutions: MutableMap<ModelInputs, Solution> = mutableMapOf()
        // Converts (EvaluationRequest, ResponseMap) pairs to (EvaluationRequest, Solution)
        for ((request, result) in cases) {
            solutions[request] = if (result.isFailure) {
                problemDefinition.badSolution()
            } else {
                val responseMap = result.getOrNull()!!
                // First visit for this batch: fold its new observations into empty prior memory.
                // If this design point is later re-sampled, mergeSolution re-folds against the cached
                // solution's memory; this fresh memory is used directly when the point is not cached.
                // For memoryless penalties foldPenaltyMemory returns the empty map unchanged.
                val memory = problemDefinition.foldPenaltyMemory(responseMap, emptyMap(), myEvaluationClock)
                createSolution(request, responseMap, memory)
            }
        }
        EvaluatorIfc.logger.trace { "Requests simulated, resulting in ${solutions.size} solutions" }
        return solutions
    }

    /**
     *  Converts the response map to an instance of a Solution based
     *  on the supplied evaluation request.
     *
     *  @param request the associated request
     *  @param responseMap the response map to convert
     */
    private fun createSolution(
        request: ModelInputs,
        responseMap: ResponseMap,
        penaltyMemory: Map<String, PenaltyMemory> = emptyMap(),
    ): Solution {
        val objFnName = problemDefinition.objFnResponseName
        val estimatedObjFnc = responseMap[objFnName]!!
        val responseEstimates = mutableListOf<EstimatedResponse>()
        for ((name, _) in responseMap) {
            if (name != objFnName) {
                val estimate = responseMap[name]!!
                responseEstimates.add(estimate)
            }
        }
        // Need to make the InputMap. This will not be the same object used to make the request.
        // But, it will have the same values.
        val inputMap = InputMap(problemDefinition, request.inputs.toMutableMap())
        val solution = Solution(
            inputMap,
            estimatedObjFnc,
            responseEstimates,
            myEvaluationClock,
            penaltyMemory = penaltyMemory
        )
        return solution
    }

    /**
     *  Merges the current solution with the provided solution to
     *  produce a new combined (merged) solution. The existing solution
     *  and the supplied solution are not changed during the merging process.
     */
    private fun mergeSolution(
        request: ModelInputs,
        firstSolution: Solution,
        secondSolution: Solution,
    ): Solution {
        require(firstSolution.inputMap == secondSolution.inputMap) { "The inputs must be the same in order to merge the solutions" }
        require(firstSolution.responseEstimates.size == secondSolution.responseEstimates.size) { "Cannot merge solutions with different response sizes" }
        // We assume that the two solutions are from independent replications
        // convert and merge as response maps
        val r1 = firstSolution.toResponseMap()
        val r2 = secondSolution.toResponseMap()
        // Fold the NEW batch (secondSolution) into the cached solution's (firstSolution's) prior
        // memory BEFORE merging: the standardized measure uses the new batch's average and its
        // replication count as the number of new observations, not the merged cumulative. firstSolution
        // is the cached prior; secondSolution is the freshly simulated batch. For memoryless penalties
        // this returns firstSolution.penaltyMemory (empty) unchanged.
        val memory = problemDefinition.foldPenaltyMemory(r2, firstSolution.penaltyMemory, myEvaluationClock)
        // merge them
        r1.mergeAll(r2)
        return createSolution(request, r1, memory)
    }

    override fun toString(): String {
        return """
            Evaluator:
            totalEvaluatorCalls = $totalEvaluatorCalls
            totalDesignPointsEvaluated = $totalDesignPointsEvaluated
            totalReplicationsRequested = $totalReplicationsRequested
            totalOracleReplications = $totalOracleReplications
            totalCachedReplications = $totalCachedReplications
            
            Problem Definition:
            $problemDefinition
        """.trimIndent()
    }


    companion object {

        /**
         *  The list of requests may come from different solvers. The requests may have the
         *  same design point (inputs). If so, we need to remove any requests for
         *  the same inputs and keep the duplicate that has the maximum number of replications.
         *  This ensures that the evaluation covers any request with fewer replications and
         *  does not repeat expensive simulation evaluations on the same input values.
         *
         * @param requests a list of evaluation requests
         * @return a list of evaluation requests that are unique
         */
        @JvmStatic
        @Suppress("unused")
        fun filterToUniqueRequests(requests: List<ModelInputs>): List<ModelInputs> {
            val uniqueRequests = mutableMapOf<ModelInputs, ModelInputs>()

            // Since requests are the same based on the values of their input maps,
            // we need only update the duplicate so that it has the maximum of any duplicate entries.
            for (possibleRequest in requests) {
                if (uniqueRequests.contains(possibleRequest)) {
                    // If the uniqueRequests already contains the possible request, then this means
                    // that the possible request is a duplicate of the request already placed in the map.
                    // If the new (possible request) has  more replications than the one stored, we need to replace the entry.
                    val storedRequest =
                        uniqueRequests[possibleRequest]!! //because of the contains() check, it must be there
                    if (possibleRequest.numReplications > storedRequest.numReplications) {
                        // replace it with the one that has more replications
                        uniqueRequests[possibleRequest] = possibleRequest
                    }
                } else {
                    uniqueRequests[possibleRequest] = possibleRequest
                }
            }
            return uniqueRequests.keys.toList()
        }

        /**
         * Creates an instance of an `Evaluator` for a given problem definition and simulation model
         * which uses a memory-based solution cache to improve the efficiency of evaluations. The
         * simulation execution is based on a SimulationProvider, which runs locally in the same
         * thread as the evaluator.  During the evaluation process the same model is used repeatedly.
         *
         * @param problemDefinition Represents the definition of the problem, including the objectives,
         *                          constraints, and other domain-specific configurations required for evaluation.
         * @param modelBuilder a builder instance responsible for constructing the simulation model
         *                     used during problem evaluation.
         * @param modelConfiguration A map of strings representing the model configuration. The key string
         * should contain the necessary information for being able to use the paired string value.
         * The stored string values could be anything. For example, the value could be a JSON
         * string and the key provides information about how to process the JSON.
         * The intent is that the map should be sufficient to build an appropriate `Model` instance.
         * The map is optional. The function should return a model that is usable.
         * @param solutionCache Specifies if the evaluator uses a solution cache. By default, this is [MemorySolutionCache].
         * @param simulationRunCache Specifies if the simulation oracle will use a SimulationRunCache. The default
         * is null (no cache).
         * @param experimentRunParameters the run parameters to apply to the model during the building process
         * @param parallelOptions selects and configures parallel evaluation; the default is sequential (disabled)
         * @return An `Evaluator` instance configured with the specified problem definition, simulation provider,
         *         and a memory-based solution cache.
         * @throws IllegalArgumentException if the problem definition and the model are not input/response compatible,
         * use ProblemDefinition.validateProblemDefinition to check.
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createProblemEvaluator(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            modelConfiguration: Map<String, String>? = null,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions()
        ): Evaluator {
            val model = modelBuilder.build(modelConfiguration, experimentRunParameters)
            // the message names the input keys and response names the model lacks
            problemDefinition.modelCompatibilityProblem(model)?.let { throw IllegalArgumentException(it) }
            val oracle: SimulationOracleIfc = if (parallelOptions.enabled) {
                val workers = parallelOptions.numWorkers ?: SimulationDispatcher.availableProcessors
                // Reuse the just-built (validation) model as the template / single-point reuse model
                // so construction performs only one build. The builder must yield fresh instances.
                ParallelSimulationProvider(
                    modelBuilder = modelBuilder,
                    modelConfiguration = modelConfiguration,
                    baseRunParameters = experimentRunParameters,
                    templateModel = model,
                    simulationRunCache = simulationRunCache,
                    shortCircuitSinglePoint = parallelOptions.shortCircuitSinglePoint,
                    dispatcher = Dispatchers.IO.limitedParallelism(workers)
                )
            } else {
                SimulationProvider(model, simulationRunCache)
            }
            return Evaluator(problemDefinition, oracle, solutionCache)
        }

    }
}

/**
 *  A simple extension function to compute the total number of replications within a set
 *  of evaluation requests.
 */
fun List<ModelInputs>.totalReplications(): Int {
    return sumOf { it.numReplications }
}