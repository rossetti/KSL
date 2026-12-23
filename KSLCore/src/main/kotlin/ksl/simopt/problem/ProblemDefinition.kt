package ksl.simopt.problem

import ksl.simopt.evaluator.EstimatedResponse
import ksl.simopt.evaluator.ResponseMap
import ksl.simopt.evaluator.Solution
import ksl.simopt.solvers.MooreNeighborhoodFinder
import ksl.simopt.solvers.NeighborhoodFinderIfc
import ksl.simopt.solvers.VonNeumannNeighborhoodFinder
import ksl.simulation.Model
import ksl.utilities.Identity
import ksl.utilities.IdentityIfc
import ksl.utilities.Interval
import ksl.utilities.math.KSLMath
import ksl.utilities.random.rng.RNStreamIfc
import ksl.utilities.random.rvariable.KSLRandom
import ksl.utilities.random.rvariable.randomlySelect

/**
 *  This class describes an optimization problem for use within simulation optimization algorithms.
 *  The general optimization problem is presented as minimizing the expected value of some function H(x), where
 *  x is some input parameters to the simulation and H(.) is the simulation model response for the objective
 *  function. The input parameters are assumed to be real-valued specified by a name between a lower and upper bound
 *  and a granularity. The granularity specifies the acceptable precision of the input. The problem can
 *  have a set of linear constraints. The linear constraints are a deterministic function of the inputs.
 *  The problem can also have a set of functional constraints.  A functional constraint is a deterministic
 *  function of the inputs that is bounded by constraints. This permits non-linear deterministic
 *  functional forms for the problem. In addition, a set of probabilistic constraints of the form E[G(x)] < c
 *  can be specified, where G(x) is some response from the simulation.
 *
 *  To use this class, the user first defines the objective function response name, the names of the input variables,
 *  and the names of the responses to appear in the problem. Then the reference to the class can be used
 *  to specify inputs and constraints.
 *
 *  @param problemName the name of the problem for labeling and identification purposes. If no name is supplied,
 *  then a unique name is constructed.
 *  @param modelIdentifier the identifier of the model that this problem definition is associated with. The identifier should
 *  correspond to an actual model name registered with a simulation provider.  The input names and response
 *  names should be valid for the identified model.
 *  @param objFnResponseName the name of the response within the simulation model. This name is used to extract the
 *  observed simulation values from the simulation
 *  @param inputNames the names of the inputs for the simulation model. These names are used to set values for
 *  the simulation when executing experiments. Any constraints specified on the input variables must use these names.
 *  @param responseNames the names of any responses that will appear in response constraints. The default is empty.
 *  @param optimizationType The type of optimization to perform, either MINIMIZE or MAXIMIZE.
 *  @param indifferenceZoneParameter a parameter that represents the smallest actual difference that is important
 *  to detect for the objective function response. This parameter can be used by solvers to determine if differences
 *  between solutions are considered practically insignificant. The default is zero.
 *  @param objFnGranularity the granularity of the objective function
 */
class ProblemDefinition @JvmOverloads constructor(
    problemName: String? = null,
    val modelIdentifier: String,
    val objFnResponseName: String,
    inputNames: List<String>,
    responseNames: List<String> = emptyList(),
    val optimizationType: OptimizationType = OptimizationType.MINIMIZE,
    indifferenceZoneParameter: Double = 0.0,
    objFnGranularity: Double = 0.0
) : IdentityIfc by Identity(problemName) {

    /**
     *  The specified granularity indicates the acceptable precision for the objective function's value
     *  with respect to decision-making. If the granularity is 0 then no rounding will be applied
     *  when evaluating the objective function. Granularity defines the level of precision for variable
     *  to which the problem will be solved. Setting granularity to 0, the default, means that the solver
     *  should attempt to find a solution to the level of machine precision. For any positive granularity value,
     *  the solution will be found to some multiple of that granularity. As a special case, setting granularity to 1
     *  implies an integer-ordered input variable. The specification of granularity reflects a reality for the
     *  decision maker that there is a level of precision beyond which it is not practical to implement a solution.
     */
    @Suppress("unused")
    var objFnGranularity: Double = objFnGranularity
        set(value) {
            require(value >= 0.0) { "Objective function granularity must be >=  0.0" }
            field = value
        }

    /**
     *  Used to maximization problems into minimization problems
     */
    val objFncFactor: Double
        get() = if (optimizationType == OptimizationType.MINIMIZE) 1.0 else -1.0

    /**
     *  Computes the objective function value for the provided solution.
     *  Ensures that the returned value is oriented according to the optimization type.
     *
     *  @param solution the solution to compute the objective function value for
     *  @return the objective function value
     */
    @Suppress("unused")
    fun objFncValue(solution: Solution): Double {
        require(solution.problemDefinition == this) { "The solution is not associated with this problem definition" }
        if (solution.average.isNaN() || solution.average.isInfinite()) {
            // Defensive and currently unreachable: EstimatedResponse forbids non-finite
            // averages at construction, so Solution.average is always finite. If this ever
            // fires, a non-finite objective means least-preferred: the internal objective is
            // minimization-oriented, so the worst value is +Double.MAX_VALUE for BOTH
            // orientations. Multiplying by objFncFactor would orient a MAXIMIZE problem to
            // -MAX (the MOST-preferred value), making an unusable solution sort as best.
            return Double.MAX_VALUE
        }
        return objFncFactor * solution.average
    }

    /**
     *  Computes the penalized objective function value for the provided solution.
     *  Ensures that the returned value is oriented according to the optimization type.
     *  This is the objective function value plue the penality function value.
     *
     *  @param solution the solution to compute the objective function value for
     *  @return the penalized objective function value
     */
    @Suppress("unused")
    fun penalizedObjFncValue(solution: Solution): Double {
        require(solution.problemDefinition == this) { "The solution is not associated with this problem definition" }
        if (solution.average.isNaN() || solution.average.isInfinite()) {
            // Defensive and currently unreachable: EstimatedResponse forbids non-finite
            // averages at construction, so Solution.average is always finite. If this ever
            // fires, a non-finite objective means least-preferred: the internal objective is
            // minimization-oriented, so the worst value is +Double.MAX_VALUE for BOTH
            // orientations. Multiplying by objFncFactor would orient a MAXIMIZE problem to
            // -MAX (the MOST-preferred value), making an unusable solution sort as best.
            return Double.MAX_VALUE
        }
        return objFncValue(solution) + penaltyFncValue(solution)
    }

    /**
     *  Computes the objective function value for the provided solution in terms of
     *  its specified granularity. If the granularity is 0.0 then the raw value is returned.
     *  Ensures that the returned value is oriented according to the optimization type.
     *
     *  @param solution the solution to compute the objective function value for
     *  @return the objective function value
     */
    @Suppress("unused")
    fun granularObjFncValue(solution: Solution): Double {
        require(solution.problemDefinition == this) { "The solution is not associated with this problem definition" }
        if (solution.average.isNaN() || solution.average.isInfinite()) {
            // Defensive and currently unreachable: EstimatedResponse forbids non-finite
            // averages at construction, so Solution.average is always finite. If this ever
            // fires, a non-finite objective means least-preferred: the internal objective is
            // minimization-oriented, so the worst value is +Double.MAX_VALUE for BOTH
            // orientations. Multiplying by objFncFactor would orient a MAXIMIZE problem to
            // -MAX (the MOST-preferred value), making an unusable solution sort as best.
            return Double.MAX_VALUE
        }
        return KSLMath.gRound(objFncValue(solution), objFnGranularity)
    }

    /**
     *  Computes the granular version of the penalized objective function value for the provided solution in terms of
     *  its specified granularity. If the granularity is 0.0 then the raw value is returned.
     *  Ensures that the returned value is oriented according to the optimization type.
     *
     *  @param solution the solution to compute the objective function value for
     *  @return the granular penalized objective function value
     */
    @Suppress("unused")
    fun granularPenalizedObjFncValue(solution: Solution): Double {
        require(solution.problemDefinition == this) { "The solution is not associated with this problem definition" }
        if (solution.average.isNaN() || solution.average.isInfinite()) {
            // Defensive and currently unreachable: EstimatedResponse forbids non-finite
            // averages at construction, so Solution.average is always finite. If this ever
            // fires, a non-finite objective means least-preferred: the internal objective is
            // minimization-oriented, so the worst value is +Double.MAX_VALUE for BOTH
            // orientations. Multiplying by objFncFactor would orient a MAXIMIZE problem to
            // -MAX (the MOST-preferred value), making an unusable solution sort as best.
            return Double.MAX_VALUE
        }
        return KSLMath.gRound(penalizedObjFncValue(solution), objFnGranularity)
    }

    /**
     *  The names of the input parameters over which the problem is
     *  being optimized, i.e., the decision variable names.
     *  These need to correspond to simulation model inputs. This
     *  list cannot be empty.
     */
    val inputNames: List<String>

    /**
     *  The names of the responses over which the problem is
     *  being optimized. These are the simulation response names.
     *  This list may be empty.
     */
    val responseNames: List<String>

    init {
        require(indifferenceZoneParameter.isFinite()) {"The indifference zone parameter must be finite."}
        require(indifferenceZoneParameter >= 0.0) { "The indifference zone parameter must be >= 0.0" }
        require(objFnGranularity.isFinite()) {"The objective function granularity must be finite."}
        require(objFnGranularity >= 0.0) { "The objective function granularity must be >=  0.0" }
        require(objFnResponseName.isNotBlank()) { "The objective function response name cannot be blank" }
        require(inputNames.isNotEmpty()) { "The set of input names cannot be empty" }
        for (name: String in inputNames) {
            require(name.isNotBlank()) { "An input name was blank" }
        }
        this.inputNames = inputNames.distinct()
        for (name: String in responseNames) {
            require(name.isNotBlank()) { "A response name was blank" }
        }
        this.responseNames = responseNames.distinct()
        require(!responseNames.contains(objFnResponseName)) { "The objective function response name cannot be within the set of response constraint names." }
    }

    /**
     *  A parameter that represents the smallest actual difference that is important
     *  to detect for the objective function response. This parameter can be used by solvers to determine if differences
     *  between solutions are considered practically insignificant. The default is zero.
     *  Must be greater than or equal to zero.
     */
    @Suppress("unused")
    var indifferenceZoneParameter: Double = indifferenceZoneParameter
        set(value) {
            require(value >= 0.0) { "The indifference zone parameter must be >= 0.0" }
            field = value
        }

    /**
     *  Returns a list of the names for all the responses referenced in the problem
     *  in the order in which they are specified in the problem creation.
     *  The first name will be the name of the response associated with the objective
     *  function, then each response name from the provided set of response names.
     */
    val allResponseNames: List<String>
        get() {
            val list = mutableListOf(objFnResponseName)
            list.addAll(responseNames)
            return list
        }

    /**
     *  Can be supplied to provide a method for specifying a feasible starting point.
     *  The default is to randomly generate a starting point
     */
    var startingPointGenerator: StartingPointIfc? = null

    private val myInputDefinitions = mutableMapOf<String, InputDefinition>()

    /**
     *  The input definitions as a list. The key is the name of the
     *  input parameter, and the value is the input definition.
     */
    val inputDefinitions: Map<String, InputDefinition>
        get() = myInputDefinitions

    /**
     *  The input definitions for the problem as a list
     */
    val inputDefinitionList: List<InputDefinition>
        get() = myInputDefinitions.values.toList()

    /**
     *  A problem definition is considered integer-ordered if every one of its input variables is
     *  integer-ordered, meaning unit-spaced. See `ksl.simopt.problem.InputDefinition.isIntegerOrdered`
     *  for why this is stricter than integer-valued.
     */
    val isIntegerOrdered: Boolean
        get() {
            for (definition in myInputDefinitions.values) {
                if (!definition.isIntegerOrdered) return false
            }
            return true
        }

    /**
     *  The input variables that keep this problem from being integer-ordered, with the
     *  granularity each one carries. Empty when the problem is integer-ordered.
     */
    val nonIntegerOrderedInputs: List<InputDefinition>
        get() = myInputDefinitions.values.filter { !it.isIntegerOrdered }

    /**
     *  Explains why a solver that requires an integer-ordered problem cannot take this one, by
     *  naming the offending inputs and their granularities.
     *
     *  A solver's requirement check reports the property that failed; on a problem with many
     *  inputs that leaves the reader to find which one is at fault. This supplies the answer.
     *
     *  @param solverName the name to attribute the requirement to, e.g. "R-SPLINE"
     */
    fun integerOrderedRequirementMessage(solverName: String): String {
        val offenders = nonIntegerOrderedInputs
        if (offenders.isEmpty()) {
            return "$solverName requires an integer-ordered problem definition."
        }
        val listed = offenders.joinToString(", ") { "'${it.name}' (granularity ${it.granularity})" }
        return "$solverName requires every input to be unit-spaced, because it moves one unit " +
            "along a coordinate at a time. ${offenders.size} of ${myInputDefinitions.size} " +
            "inputs are not: $listed. Note that a granularity of 0.0 means continuous and any " +
            "other value means a grid coarser or finer than the unit lattice; either way such a " +
            "problem cannot be searched by unit steps."
    }

    private val myLinearConstraints = mutableListOf<LinearConstraint>()

    /**
     *  True if there are linear constraints
     */
    @Suppress("unused")
    val hasLinearConstraints: Boolean
        get() = myLinearConstraints.isNotEmpty()

    /**
     *  The linear constraints for the problem as a list
     */
    @Suppress("unused")
    val linearConstraints: List<LinearConstraint>
        get() = myLinearConstraints.toList()

    private val myResponseConstraints = mutableListOf<ResponseConstraint>()

    /**
     *  True if there are response constraints
     */
    @Suppress("unused")
    val hasResponseConstraints: Boolean
        get() = myResponseConstraints.isNotEmpty()

    /**
     *  The response constraints as a list
     */
    val responseConstraints: List<ResponseConstraint>
        get() = myResponseConstraints.toList()

    private val myFunctionalConstraints = mutableListOf<FunctionalConstraint>()

    /**
     *  True if there are functional constraints
     */
    @Suppress("unused")
    val hasFunctionalConstraints: Boolean
        get() = myFunctionalConstraints.isNotEmpty()

    /**
     *  The functional constraints for the problem as a list
     */
    @Suppress("unused")
    val functionalConstraints: List<FunctionalConstraint>
        get() = myFunctionalConstraints.toList()


    /** Default penalty applied to linear constraints if no custom penalty is provided. */
    var defaultLinearPenalty: PenaltyFunction = DynamicPolynomialPenalty.defaultPenaltyFunction
        set(value) { field = value; myBoundPenalties = null }

    /** Default penalty applied to functional constraints if no custom penalty is provided. */
    var defaultFunctionalPenalty: PenaltyFunction = DynamicPolynomialPenalty.defaultPenaltyFunction
        set(value) { field = value; myBoundPenalties = null }

    /** Default penalty applied to response constraints if no custom penalty is provided. */
    var defaultResponsePenalty: PenaltyFunction = DynamicPolynomialPenalty.defaultPenaltyFunction
        set(value) { field = value; myBoundPenalties = null }

    // Per-constraint bound penalties (Option B): each constraint's effective penalty (its override, or
    // the problem-level default) bound to that constraint. Resolved lazily and cached; invalidated when
    // a default penalty is reassigned (setters above) or a constraint is added.
    private var myBoundPenalties: Map<PenalizableConstraint, PenaltyFunction>? = null

    private fun boundPenalties(): Map<PenalizableConstraint, PenaltyFunction> {
        myBoundPenalties?.let { return it }
        val map = LinkedHashMap<PenalizableConstraint, PenaltyFunction>()
        for (lc in myLinearConstraints) map[lc] = (lc.penaltyFunction ?: defaultLinearPenalty).boundTo(lc)
        for (fc in myFunctionalConstraints) map[fc] = (fc.penaltyFunction ?: defaultFunctionalPenalty).boundTo(fc)
        for (rc in myResponseConstraints) map[rc] = (rc.penaltyFunction ?: defaultResponsePenalty).boundTo(rc)
        myBoundPenalties = map
        return map
    }

    /**
     * True if any constraint's effective (bound) penalty accumulates memory across visits (for
     * example, a Park and Kim Penalty Function with Memory). Used to decide whether new observations
     * must be folded into solution memory and to warn about regimes that cannot accumulate it.
     */
    fun hasMemoryfulPenalty(): Boolean = boundPenalties().values.any { it.usesMemory }

    /**
     * Folds a visit's new observations into the penalty memory carried by a solution, for each
     * response constraint whose bound penalty uses memory. Returns the penalty-memory map to stamp on
     * the resulting solution: [priorMemory] carried forward with each memoryful response constraint's
     * entry updated by its penalty's foldVisit over the new observations. A problem with no memoryful
     * penalty (the common case) returns [priorMemory] unchanged, so memoryless evaluation is
     * unaffected.
     *
     * Only response (stochastic) constraints are folded: their observations can be standardized,
     * whereas deterministic constraints have exact violations and carry no memory.
     *
     * @param newObservations the freshly simulated batch's responses — the new observations obtained
     *   at this visit, not the merged cumulative responses
     * @param priorMemory the memory carried by the solution being revisited; empty on a first visit
     * @param iteration the current evaluation iteration
     */
    fun foldPenaltyMemory(
        newObservations: ResponseMap,
        priorMemory: Map<String, PenaltyMemory>,
        iteration: Int
    ): Map<String, PenaltyMemory> {
        if (myResponseConstraints.isEmpty()) return priorMemory
        val bound = boundPenalties()
        var updated: MutableMap<String, PenaltyMemory>? = null
        for (rc in myResponseConstraints) {
            val penalty = bound.getValue(rc)
            if (!penalty.usesMemory) continue
            val newEstimate = newObservations[rc.responseName] ?: continue
            val folded = penalty.foldVisit(newEstimate, priorMemory[rc.key], iteration) ?: continue
            if (updated == null) updated = HashMap(priorMemory)
            updated[rc.key] = folded
        }
        return updated ?: priorMemory
    }

    /**
     * The lower bounds for each input variable
     */
    @Suppress("unused")
    val inputLowerBounds: DoubleArray
        get() = myInputDefinitions.values.map { it.lowerBound }.toDoubleArray()

    /**
     *  The upper bounds for each input variable
     */
    @Suppress("unused")
    val inputUpperBounds: DoubleArray
        get() = myInputDefinitions.values.map { it.upperBound }.toDoubleArray()

    /**
     *  The intervals for each input variable
     */
    @Suppress("unused")
    val inputIntervals: List<Interval>
        get() = myInputDefinitions.values.map { it.interval }.toList()

    /**
     *  The number of distinct points in the input box lattice — the product over the input variables
     *  of the number of grid values each can take on (see `InputDefinition.numGranularPoints`). This is
     *  an **upper bound** on the number of distinct input-feasible points: the linear and functional
     *  constraints can only reduce it.
     *
     *  Returns `null` when the count is effectively unbounded: at least one input is continuous
     *  (`granularity == 0.0`), or the product would exceed `Long.MAX_VALUE`. Returns `0` when some input
     *  has no grid value within its bounds (a granularity too coarse for its range).
     *
     *  Useful as a diagnostic without running the model: a request for more distinct feasible points
     *  than this value — e.g. a solver population or space-filling design larger than the lattice —
     *  cannot be satisfied (`sampleInputFeasiblePoints` will return fewer). It is computed in closed
     *  form and does not enumerate the lattice, so it is safe to call on a large problem.
     */
    fun inputLatticeSize(): Long? {
        var product = 1L
        for (iDef in myInputDefinitions.values) {
            val n = iDef.numGranularPoints() ?: return null   // continuous input -> unbounded
            if (n <= 0L) return 0L                            // an input with no grid value -> empty
            if (product > Long.MAX_VALUE / n) return null     // product overflows -> effectively unbounded
            product *= n
        }
        return product
    }

    /**
     *  Enumerates the exact set of input-feasible points on the input grid when that grid is small
     *  enough to materialize; otherwise returns `null` so the caller can fall back to sampling.
     *
     *  Returns `null` when any input is continuous (`granularity == 0.0`) or when the input grid — the
     *  cartesian product of each variable's granularity-multiples within its bounds, i.e. the value
     *  `inputLatticeSize` reports — exceeds `maxToEnumerate`. Otherwise returns every grid point that
     *  satisfies the input ranges and the linear and functional constraints: the *same* `isInputFeasible`
     *  predicate that rejection sampling applies, so the two agree on which points are feasible. The
     *  result may be smaller than the grid (constraints remove points) or empty (no feasible point).
     *  Response constraints are **not** applied here — they require simulation. Iteration order is
     *  deterministic, so the result is reproducible.
     *
     *  @param maxToEnumerate the largest input-grid size to materialize; a larger grid returns `null`
     *  @return the input-feasible grid points, or `null` if the grid is continuous or too large
     */
    fun enumerateFeasibleInputPoints(maxToEnumerate: Long): List<InputMap>? {
        val names = myInputDefinitions.keys.toList()
        val grids = ArrayList<List<Double>>(myInputDefinitions.size)
        var gridSize = 1L
        for (iDef in myInputDefinitions.values) {
            if (iDef.granularity <= 0.0) return null // a continuous input cannot be enumerated
            val values = iDef.granularPoints().filter { it in iDef.lowerBound..iDef.upperBound }
            if (values.isEmpty()) return emptyList() // a dimension with no in-range grid value -> no point
            if (gridSize > maxToEnumerate / values.size) return null // grid would exceed the cap
            gridSize *= values.size
            grids.add(values)
        }
        val result = ArrayList<InputMap>()
        val idx = IntArray(grids.size)
        while (true) {
            val map = HashMap<String, Double>(grids.size)
            for (d in grids.indices) {
                map[names[d]] = grids[d][idx[d]]
            }
            if (isInputFeasible(map)) {
                result.add(InputMap(this, map))
            }
            // advance the mixed-radix counter over the cartesian product
            var d = grids.size - 1
            while (d >= 0) {
                idx[d]++
                if (idx[d] < grids[d].size) break
                idx[d] = 0
                d--
            }
            if (d < 0) break // counter wrapped around -> every combination visited
        }
        return result
    }

    /**
     *  Reports whether this problem's input lattice can supply `requestedCount` distinct feasible input
     *  points — a structured form of the `inputLatticeSize` check for callers (solvers, benchmark
     *  harnesses, tooling) that need to decide programmatically rather than read a log message. For
     *  example, a population-based solver can compare its population or design size against the result
     *  and cap or flag it before a run. See `FeasiblePointCapacity` for the meaning of `sufficient` and
     *  the constraint caveat.
     *
     *  @param requestedCount the number of distinct feasible points requested; must be positive
     *  @return the capacity assessment for `requestedCount` against this problem's input lattice
     */
    fun feasiblePointCapacity(requestedCount: Int): FeasiblePointCapacity {
        require(requestedCount > 0) { "The requested count must be positive." }
        return FeasiblePointCapacity(requestedCount, inputLatticeSize())
    }

    /**
     *  The mid-point of each input variable's range
     */
    @Suppress("unused")
    val inputMidPoints: DoubleArray
        get() = myInputDefinitions.values.map { it.interval.midPoint }.toDoubleArray()

    /**
     *  The mid-point of each input variable's range as mutable map.
     *  The key is the name of the input variable, and the value is the mid-point of the variable's range.
     *  This can be used to generate a starting point for the problem based on the mid-point of the input variable ranges.
     *  Or, you can change the associated value for a particular input variable to generate a starting point that is
     *  not based on the mid-point of the variable's range.
     *  Then, use the [toInputMap] function to convert the map into an input map that can be used as a starting
     *  point for the problem.
     */
    val midPoints: MutableMap<String, Double>
        get() = myInputDefinitions.values.associate { it.midPoint }.toMutableMap()

    /**
     *  The range (width) of each input variable's interval
     */
    @Suppress("unused")
    val inputRanges: DoubleArray
        get() = myInputDefinitions.values.map { it.interval.width }.toDoubleArray()

    /**
     *  The granularity associated with each input variable as an array
     */
    @Suppress("unused")
    val inputGranularities: DoubleArray
        get() = myInputDefinitions.values.map { it.granularity }.toDoubleArray()

    /**
     *  The number of input variables
     */
    @Suppress("unused")
    val inputSize: Int
        get() = myInputDefinitions.values.size

    /**
     * The maximum number of iterations when sampling for an input feasible point
     */
    var maxFeasibleSamplingIterations: Int = defaultMaximumFeasibleSamplingIterations
        set(value) {
            require(value > 0) { "The maximum number of samples is $value, must be > 0" }
            field = value
        }

    /** Returns true if the name is a valid response name or the name
     *  associated with the objective function.
     *
     *  @param name the name to check
     */
    @Suppress("unused")
    fun isValidResponse(name: String): Boolean {
        return ((name == objFnResponseName) || responseNames.contains(name))
    }

    /** Returns a new empty response map to hold the responses associated with the problem
     */
    fun emptyResponseMap(): ResponseMap {
        return ResponseMap(modelIdentifier, allResponseNames.toSet())
    }

    /**
     *  Randomly selects from the list of valid input names with an equal likelihood.
     *
     *  @param rnStream the random number stream to use for randomness
     *  @return the randomly selected name
     */
    fun randomInputName(rnStream: RNStreamIfc = KSLRandom.defaultRNStream()): String {
        return inputNames.randomlySelect(rnStream)
    }

    /**
     *  Defines an input variable for the problem. The order of specification for the input variables
     *  defines the order when interpreting an array of inputs.
     *
     *  @param name the name of the input variable. Must be in the set of names supplied when the problem was created.
     *  @param lowerBound the lower bound on the range of the input variable. Must be less than the upper bound.
     *  Must be finite.
     *  @param upperBound the upper bound on the range of the input variable. Must be greater than the lower bound.
     *  Must be finite.
     *  @param granularity the granularity associated with the variable see [ksl.utilities.math.KSLMath.gRound]. The
     *  default is 0.0
     */
    @Suppress("unused")
    fun inputVariable(
        name: String,
        lowerBound: Double,
        upperBound: Double,
        granularity: Double = 0.0
    ): InputDefinition {
        require(name in inputNames) { "The name $name does not exist in the named inputs" }
        val inputData = InputDefinition(name, lowerBound, upperBound, granularity)
        myInputDefinitions[name] = inputData
        return inputData
    }

    /**
     *  Defines an input variable for the problem. The order of specification for the input variables
     *  defines the order when interpreting an array of inputs.
     *
     *  @param name the name of the input variable. Must be in the set of names supplied when the problem was created.
     *  @param interval the interval containing the variable
     *  @param granularity the granularity associated with the variable see [ksl.utilities.math.KSLMath.gRound]. The
     *  default is 0.0
     */
    @Suppress("unused")
    fun inputVariable(name: String, interval: Interval, granularity: Double = 0.0): InputDefinition {
        return inputVariable(name, interval.lowerLimit, interval.upperLimit, granularity)
    }

    /**
     *  Creates an [LinearConstraint] based on the supplied linear equation as specified by the map.
     *  The names in the map must be valid input names.  If an input name does not exist in the map,
     *  then the coefficient for that variable is assumed to be 0.0.
     *  @param equation the pair (name, value) represents the input name and the coefficient value in the linear
     *  constraint
     *  @param rhsValue the right-hand side of the constraint
     *  @param inequalityType the inequality type (less_than or greater_than)
     *  @param penaltyFunction optional per-constraint penalty function. When `null` (the default),
     *  the constraint inherits [defaultLinearPenalty].
     */
    @Suppress("unused")
    fun linearConstraint(
        equation: Map<String, Double>,
        rhsValue: Double = 0.0,
        inequalityType: InequalityType = InequalityType.LESS_THAN,
        penaltyFunction: PenaltyFunction? = null
    ): LinearConstraint {
        for ((name, _) in equation) {
            require(name in inputNames) { "The name $name does not exist in the named inputs" }
        }
        val eqMap = mutableMapOf<String, Double>()
        for (name: String in inputNames) {
            eqMap[name] = equation[name] ?: 0.0
        }
        val ic = LinearConstraint(eqMap, rhsValue, inequalityType, penaltyFunction)
        myLinearConstraints.add(ic)
        myBoundPenalties = null
        return ic
    }

    /**
     *  Creates an [ResponseConstraint] based on the supplied response name and right-hand side value.
     *  @param name the name of the response. Must be a pre-defined response name associated with
     *  the problem definition
     *  @param rhsValue the right-hand side of the constraint
     *  @param inequalityType the inequality type (less_than or greater_than). The default is less than
     *  @param target the constraint's target. A parameter is often used by solver methods that behave
     *  as a cut-off point between desirable and unacceptable systems
     *  @param tolerance the constraint's tolerance. A parameter often used by solver methods that
     *  specifies how much we are willing to be off from the target. Similar to an indifference parameter.
     *  @param penaltyFunction optional per-constraint penalty function. When `null` (the default),
     *  the constraint inherits [defaultResponsePenalty].
     *  @param indicator true when the response is 0 or 1 per replication, so that feasibility is
     *  tested with an exact binomial bound; see [ResponseConstraint]
     *  @return the constructed response constraint
     */
    @Suppress("unused")
    fun responseConstraint(
        name: String,
        rhsValue: Double,
        inequalityType: InequalityType = InequalityType.LESS_THAN,
        target: Double = 0.0,
        tolerance: Double = 0.0,
        penaltyFunction: PenaltyFunction? = null,
        indicator: Boolean = false
    ): ResponseConstraint {
        require(name in responseNames) { "The name $name does not exist in the response names" }
        val rc = ResponseConstraint(name, rhsValue, inequalityType, target, tolerance, penaltyFunction, indicator)
        myResponseConstraints.add(rc)
        myBoundPenalties = null
        return rc
    }

    /**
     *  Creates an [FunctionalConstraint] based on the supplied function.

     *  @param lhsFunc the function representing the left-hand side of the constraint
     *  @param rhsValue the right-hand side of the constraint
     *  @param inequalityType the inequality type (less_than or greater_than). The default is less than
     *  @return the constructed functional constraint
     */
    @Suppress("unused")
    fun functionalConstraint(
        lhsFunc: ConstraintFunctionIfc,
        rhsValue: Double = 0.0,
        inequalityType: InequalityType = InequalityType.LESS_THAN
    ): FunctionalConstraint {
        val fc = FunctionalConstraint(inputNames, lhsFunc, rhsValue, inequalityType)
        myFunctionalConstraints.add(fc)
        myBoundPenalties = null
        return fc
    }

    /**
     *  Returns the coefficients of the constraints as a matrix. Assume we have the constraint
     *  A*x < b or A*x > b, then this function returns the A matrix. The coefficients have
     *  not been adjusted for the direction of the constraints.
     */
    @Suppress("unused")
    fun linearConstraintMatrix(): Array<DoubleArray> {
        val array = mutableListOf<DoubleArray>()
        for (constraint in myLinearConstraints) {
            array.add(constraint.coefficients)
        }
        return array.toTypedArray()
    }

    /**
     *  Returns the coefficients of the constraints as a matrix. Assume we have the constraint
     *  A*x < b, then this function returns the A matrix. The coefficients have
     *  been adjusted to ensure a less-than orientation for the constraints.
     */
    @Suppress("unused")
    fun linearConstraintAdjustedMatrix(): Array<DoubleArray> {
        val array = mutableListOf<DoubleArray>()
        for (constraint in myLinearConstraints) {
            array.add(constraint.adjustedCoefficients)
        }
        return array.toTypedArray()
    }

    /**
     *  Returns the adjusted left-hand side values for each constraint. Makes the adjustment
     *  such that the constraint is considered less-than orientation.
     *
     *  @param inputs the input values as a map containing the (name, value) of the inputs
     *  @return the left-hand side values for each constraint.
     */
    @Suppress("unused")
    fun linearConstraintsLHSValues(inputs: MutableMap<String, Double>): DoubleArray {
        require(inputs.size == myInputDefinitions.size) { "The size of the input array is ${inputs.size}, but the number of inputs is ${myInputDefinitions.size}" }
        return DoubleArray(myLinearConstraints.size) { myLinearConstraints[it].computeLHS(inputs) }
    }

    /**
     *  Assume we have the constraint, A*x < b or A*x > b, then this function returns the b vector. The values have not
     *  been adjusted for the direction of the constraint.
     *  @return the unadjusted right-hand side values, one for each linear constraint.
     */
    @Suppress("unused")
    fun linearConstraintsRHS(): DoubleArray {
        return myLinearConstraints.map { it.rhsValue }.toDoubleArray()
    }

    /**
     *  Assume we have the constraint A*x < b or A*x > b, then this function returns the b vector. The values have
     *  been adjusted for the direction of the constraint such that the constraint is considered to
     *  have a less-than orientation.
     *  @return the array of right-hand side values, one for each linear constraint
     */
    @Suppress("unused")
    fun linearConstraintsAdjustedRHS(): DoubleArray {
        return myLinearConstraints.map { it.ltRHSValue }.toDoubleArray()
    }

    /**
     *  Computes and returns the violation for each linear constraint.
     *  @param inputs the inputs to use to compute the left-hand side values
     *  @return an array of the violations for each linear constraint
     */
    @Suppress("unused")
    fun linearConstraintViolations(inputs: Map<String, Double>): DoubleArray {
        require(inputs.size == myInputDefinitions.size) { "The size of the input array is ${inputs.size}, but the number of inputs is ${myInputDefinitions.size}" }
        return DoubleArray(myLinearConstraints.size) { myLinearConstraints[it].violation(inputs) }
    }

    /**
     *  Computes and returns the total violation for the linear constraints.
     *  @param inputs the inputs to use to compute the left-hand side values
     *  @return the total violation associated with the linear constraints
     */
    @Suppress("unused")
    fun totalLinearConstrainViolations(inputs: Map<String, Double>): Double {
        require(inputs.size == myInputDefinitions.size) { "The size of the input array is ${inputs.size}, but the number of inputs is ${myInputDefinitions.size}" }
        return myLinearConstraints.sumOf { it.violation(inputs) }
    }

    /**
     *  Computes and returns the violation for each functional constraint.
     *  @param inputs the inputs to use to compute the left-hand side values for each functional constraint
     *  @return an array of the violations for each functional constraint
     */
    @Suppress("unused")
    fun functionalConstraintViolations(inputs: Map<String, Double>): DoubleArray {
        require(inputs.size == myInputDefinitions.size) { "The size of the input array is ${inputs.size}, but the number of inputs is ${myInputDefinitions.size}" }
        return DoubleArray(myFunctionalConstraints.size) { myFunctionalConstraints[it].violation(inputs) }
    }

    /**
     *  Computes and returns the total violation for the functional constraints.
     *  @param inputs the inputs to use to compute the left-hand side values
     *  @return the total violation associated with the functional constraints
     */
    @Suppress("unused")
    fun totalFunctionalConstraintViolations(inputs: Map<String, Double>): Double {
        require(inputs.size == myInputDefinitions.size) { "The size of the input array is ${inputs.size}, but the number of inputs is ${myInputDefinitions.size}" }
        return myFunctionalConstraints.sumOf { it.violation(inputs) }
    }

    /**
     *  Returns the unadjusted right-hand side values for the response constraints.
     */
    @Suppress("unused")
    fun responseConstraintsRHS(): DoubleArray {
        return myResponseConstraints.map { it.rhsValue }.toDoubleArray()
    }

    /**
     *  Returns the adjusted right-hand side values for the response constraints.
     */
    @Suppress("unused")
    fun responseConstraintsAdjustedRHS(): DoubleArray {
        return myResponseConstraints.map { it.ltRHSValue }.toDoubleArray()
    }

    /**
     *  The violations associated with the response constraints for the
     *  provided values within the response map.
     *  @param responseMap the map of responses filled with data for this problem.
     *  Must have been created by this problem.
     *  @return a list of the violations, one for each response constraint in the problem
     */
    @Suppress("unused")
    fun responseConstraintViolations(responseMap: ResponseMap): Map<String, Double> {
        val names = allResponseNames
        for (name in responseMap.keys) {
            require(name in names) { "The name $name does not exist in the response names" }
        }
        val averages = responseMap.mapValues { it.value.average }
        return responseConstraintViolations(averages)
    }

    /**
     *  The violations associated with the response constraints for the
     *  provided values within the response map.
     *  @param averages the map of responses filled with data for this problem.
     *  Must have been created by this problem.
     *  @return a map of the violations, one for each response constraint in the problem. The
     *  returned map has the response name associated with the constraint and the value of the violation
     */
    fun responseConstraintViolations(averages: Map<String, Double>): Map<String, Double> {
        val map = mutableMapOf<String, Double>()
        for (rc in myResponseConstraints) {
            require(averages.containsKey(rc.responseName)) { "The name ${rc.responseName} was not found in the supplied averages" }
            val average = averages[rc.responseName]!!
            map[rc.responseName] = rc.violation(average)
        }
        return map
    }

    /**
     *  The total violations associated with the response constraints for the
     *  provided values within the map holding the average response for each named response.
     *  @param averages the map of responses filled with the average response for each named response.
     *  Must have been created by this problem.
     *  @return the total violation associated with the response constraints.
     */
    @Suppress("unused")
    fun totalResponseConstraintViolations(averages: Map<String, Double>): Double {
        var violations = 0.0
        for (rc in myResponseConstraints) {
            require(averages.containsKey(rc.responseName)) { "The name ${rc.responseName} was not found in the supplied averages" }
            val average = averages[rc.responseName]!!
            violations += rc.violation(average)
        }
        return violations
    }


    /**
     * Computes the total additive penalty for the provided solution by evaluating
     * individual constraint violations. The returned value is a non-negative magnitude.
     *
     * The internal objective is minimization-oriented (objFncValue = objFncFactor * average),
     * and penalizedObjFncValue = objFncValue + penaltyFncValue. A constraint violation must
     * therefore always INCREASE the penalized value (push it toward least-preferred) for both
     * MINIMIZE and MAXIMIZE problems, so the penalty is returned unsigned and is not multiplied
     * by objFncFactor.
     *
     * @param solution The solution for which the penalty is being computed.
     * @return the total non-negative penalty value.
     */
    @Suppress("unused")
    fun penaltyFncValue(solution: Solution): Double {
        // Each constraint's bound penalty (Option B) computes its own violation from the solution and
        // returns a non-negative contribution (0 when satisfied). penalizedObjFncValue adds this total
        // to the already-oriented objFncValue, so a violation always worsens the minimization-oriented
        // value for both MINIMIZE and MAXIMIZE; the penalty is returned unsigned.
        var totalPenalty = 0.0
        val bound = boundPenalties()
        for (lc in myLinearConstraints) totalPenalty += bound.getValue(lc).penalty(solution)
        for (fc in myFunctionalConstraints) totalPenalty += bound.getValue(fc).penalty(solution)
        for (rc in myResponseConstraints) totalPenalty += bound.getValue(rc).penalty(solution)
        return totalPenalty
    }

    /**
     *  Computes the penalty function value for the provided solution in terms of
     *  its specified granularity. If the granularity is 0.0 then the raw value is returned.
     *  Ensures that the returned value is oriented according to the optimization type.
     *
     *  @param solution the solution to compute the objective function value for
     *  @return the objective function value
     */
    @Suppress("unused")
    fun granularPenaltyFncValue(solution: Solution): Double {
        require(solution.problemDefinition == this) { "The solution is not associated with this problem definition" }
        if (solution.average.isNaN() || solution.average.isInfinite()) {
            // Defensive and currently unreachable: EstimatedResponse forbids non-finite
            // averages at construction, so Solution.average is always finite. If this ever
            // fires, a non-finite objective means least-preferred: the internal objective is
            // minimization-oriented, so the worst value is +Double.MAX_VALUE for BOTH
            // orientations. Multiplying by objFncFactor would orient a MAXIMIZE problem to
            // -MAX (the MOST-preferred value), making an unusable solution sort as best.
            return Double.MAX_VALUE
        }
        return KSLMath.gRound(penaltyFncValue(solution), objFnGranularity)
    }

    /** The array x is mutated to hold values that have appropriate granularity based on the
     *  input definitions.
     *
     *  @param x the values of the inputs as an array. Assumes that the values are ordered in the
     *  same order as the names are defined for the problem
     *  @return the returned array is the same array as the input array but mutated. It is returned for convenience.
     */
    @Suppress("unused")
    fun roundToGranularity(x: DoubleArray): DoubleArray {
        require(x.size == myInputDefinitions.size) { "The size of the input array is ${x.size}, but the number of inputs is ${myInputDefinitions.size}" }
        for ((i, inputDefinition) in myInputDefinitions.values.withIndex()) {
            x[i] = inputDefinition.roundToGranularity(x[i])
        }
        return x
    }

    /** The map values are mutated to hold values that have appropriate granularity and range based on the
     *  input definitions.
     *
     *  @param map the values of the inputs as map (name, value) pairs. The names in the map must be defined
     *  input names.
     *  @return the returned map is the same map as the input map but mutated. It is returned for convenience.
     */
    fun roundToGranularity(map: MutableMap<String, Double>): MutableMap<String, Double> {
        require(map.size == myInputDefinitions.size) { "The size of the input map is ${map.size}, but the number of inputs is ${myInputDefinitions.size}" }
        for ((name, inputDefinition) in myInputDefinitions) {
            require(name in map) { "The problem definition input name $name does not exist in the supplied input map $map" }
            val value = map[name]!!
            map[name] = if (value < inputDefinition.lowerBound) {
                inputDefinition.lowerBound
            } else if (value > inputDefinition.upperBound) {
                inputDefinition.upperBound
            } else {
                inputDefinition.roundToGranularity(value)
            }
        }
        return map
    }

    /**
     *  Ensures that the supplied map is translated to an appropriate map
     *  containing name, value pairs for this problem. The resulting InputMap
     *  will have valid names and values that are input-range-feasible. The
     *  values will be rounded to the appropriate granularity for the named
     *  input variable.
     *
     *  @param map the map to wrap. The keys of the supplied map must be valid
     *  names for the problem.
     */
    fun toInputMap(map: MutableMap<String, Double>): InputMap {
        return InputMap(this, roundToGranularity(map))
    }

    /**
     *  Creates an input map centered at the mid-points of
     *  all the input variables
     */
    fun midPoints(): InputMap {
        return toInputMap(midPoints)
    }

    /**
     *  Translates the supplied list of arrays to a set of named input pairs (name, value).
     *  Assumes that the order of the array elements is the same as the order of the defined names for the problem.
     *  NOTE!!: If the supplied value is outside the range of the named variable, it is adjusted to the closest
     *  boundary. In addition, the granularity of the input variable is applied.
     *  @param points the supplied list of arrays to translate.
     *  @return a set of InputMap instances representing the points
     */
    @Suppress("unused")
    fun convertPointsToInputs(points: List<DoubleArray>): Set<InputMap> {
        val inputs = mutableSetOf<InputMap>()
        for (point in points) {
            inputs.add(toInputMap(point))
        }
        return inputs
    }

    /**
     *  Filters the supplied list of arrays to a set of input maps that are input feasible. Each
     *  array is checked if it is input-feasible [isInputFeasible] and if so added to the resulting
     *  returned set.
     *
     *  Assumes that the order of the array elements is the same as the order of the defined names for the problem.
     *  @param points the supplied list of arrays to filter.
     *  @return a set of InputMap instances representing the feasible points
     */
    @Suppress("unused")
    fun filterToFeasibleInputs(points: List<DoubleArray>): Set<InputMap> {
        val inputs = mutableSetOf<InputMap>()
        for (point in points) {
            if (isInputFeasible(point)) {
                inputs.add(toInputMap(point))
            }
        }
        return inputs
    }

    /**
     *  Translates the supplied array to named input pairs (name, value).
     *  Assumes that the order of the array is the same as the order of the defined names for the problem.
     *  NOTE!!: If the supplied value is outside the range of the name variable, it is adjusted to the closest
     *  boundary. In addition, the granularity of the input variable is applied. Thus, the returned
     *  input map will be input-range-feasible after this conversion process.
     *  @param x the supplied array.
     *  @return the array mapped to an InputMap
     */
    fun toInputMap(x: DoubleArray): InputMap {
        require(x.size == myInputDefinitions.size) { "The size of the input array is ${x.size}, but the number of inputs is ${myInputDefinitions.size}" }
        val map = mutableMapOf<String, Double>()
        for ((i, inputDefinition) in myInputDefinitions.values.withIndex()) {
            map[inputDefinition.name] = if (x[i] < inputDefinition.lowerBound) {
                inputDefinition.lowerBound
            } else if (x[i] > inputDefinition.upperBound) {
                inputDefinition.upperBound
            } else {
                inputDefinition.roundToGranularity(x[i])
            }
        }
        return InputMap(this, map)
    }

    /**
     *  Translates the supplied array to named input pairs (name, value).
     *  Assumes that the order of the array is the same as the order of the defined names for the problem.
     *  NOTE!!: No adjustment of the value is performed. The resulting map may be infeasible with respect
     *  to input variable ranges and other deterministic constraints.
     *  @param point the supplied array.
     *  @return a map with each point value labeled with the appropriate input name
     */
    @Suppress("unused")
    fun toMap(point: DoubleArray): Map<String, Double> {
        require(point.size == myInputDefinitions.size) { "The size of the input array is ${point.size}, but the number of inputs is ${myInputDefinitions.size}" }
        val map = mutableMapOf<String, Double>()
        for ((i, inputDefinition) in myInputDefinitions.values.withIndex()) {
            map[inputDefinition.name] = point[i]
        }
        return map
    }

    /**
     *  Interprets the supplied map as inputs for the problem definition and
     *  returns true if the values are within the ranges defined for the variables.
     *  False will be returned if at least one input variable is not within its defined range.
     *  @param inputs the input values as a map containing the (name, value) of the inputs
     *   @return true if the inputs are input feasible
     */
    fun isInputRangeFeasible(inputs: Map<String, Double>): Boolean {
        if (!validateNames(inputs)) {
            return false
        }
        // check input limits first
        for ((name, value) in inputs) {
            // the name must be in the input definitions by construction
            if (!myInputDefinitions[name]!!.contains(value)) {
                return false
            }
        }
        return true
    }

    /**
     *  Checks if the array's elements are within the defined input ranges for each input variable.
     *
     *  Assumes that the order of the array is the same as the order of the defined names for the problem.
     *  @param point the point to check for input-range-feasibility. The size of the array must
     *  be equal to the number of input variables.
     *  @return true if each element of the array is within the defined input-range for its corresponding
     *  named variable
     */
    @Suppress("unused")
    fun isInputRangeFeasible(point: DoubleArray): Boolean {
        return isInputRangeFeasible(toMap(point))
    }

    /**
     *  Interprets the supplied map as inputs for the problem definition and
     *  returns true if the values are within linear constraints.
     *  False will be returned if at least one linear constraint is infeasible.
     *  @param inputs the input values as a map containing the (name, value) of the inputs
     *   @return true if the inputs are feasible
     */
    fun isLinearConstraintFeasible(inputs: Map<String, Double>): Boolean {
        if (myLinearConstraints.isEmpty()) {
            return true
        }
        if (!validateNames(inputs)) {
            return false
        }
        for (ic in myLinearConstraints) {
            if (!ic.isSatisfied(inputs)) {
                return false
            }
        }
        return true
    }

    /**
     *  Checks if the array's elements are feasible with respect to any linear constraints
     *
     *  Assumes that the order of the array is the same as the order of the defined names for the problem.
     *  @param point the point to check for input-range-feasibility. The size of the array must
     *  be equal to the number of input variables.
     *  @return true if the array is feasible with respect to the problem's linear constraints
     */
    @Suppress("unused")
    fun isLinearConstraintFeasible(point: DoubleArray): Boolean {
        return isLinearConstraintFeasible(toMap(point))
    }

    /**
     *  Interprets the supplied map as inputs for the problem definition and
     *  returns true if the values are within functional constraints.
     *  False will be returned if at least one functional constraint is infeasible.
     *  @param inputs the input values as a map containing the (name, value) of the inputs
     *   @return true if the inputs are feasible
     */
    fun isFunctionalConstraintFeasible(inputs: Map<String, Double>): Boolean {
        if (myFunctionalConstraints.isEmpty()) {
            return true
        }
        if (!validateNames(inputs)) {
            return false
        }
        for (ic in myFunctionalConstraints) {
            if (!ic.isSatisfied(inputs)) {
                return false
            }
        }
        return true
    }

    /**
     *  Checks if the array's elements are feasible with respect to any functional constraints
     *
     *  Assumes that the order of the array is the same as the order of the defined names for the problem.
     *  @param point the point to check for input-range-feasibility. The size of the array must
     *  be equal to the number of input variables.
     *  @return true if the array is feasible with respect to the problem's functional constraints
     */
    @Suppress("unused")
    fun isFunctionalConstraintFeasible(point: DoubleArray): Boolean {
        return isFunctionalConstraintFeasible(toMap(point))
    }

    /**
     *  Checks if the names in the map are valid for the problem definition
     *  @param inputs the input values as a map containing the (name, value) of the inputs
     *  @return true if all names are valid
     */
    fun validateNames(inputs: Map<String, Double>): Boolean {
        return validate(inputs, inputNames)
    }

    /**
     *  Checks if the supplied map has valid names and valid values (input-range feasible)
     *  @param inputs the map to check
     *  @return false if a name or value is invalid in the map
     */
    fun validate(inputs: Map<String, Double>): Boolean {
        for ((name, value) in inputs) {
            if (!validateInputVariable(name, value)) {
                return false
            }
        }
        return true
    }

    /**
     *  Checks if the supplied value is a valid input value for the supplied input name.
     *  @param inputName the name of the input. The name must be in the input map.
     *  @param value the value associated with the input name
     *  @return true if the name and value are valid, false otherwise
     */
    fun validateInputVariable(inputName: String, value: Double): Boolean {
        if (!myInputDefinitions.containsKey(inputName)) {
            return false
        }
        return myInputDefinitions[inputName]!!.contains(value)
    }

    /**
     *  The supplied input is considered input-feasible if it is feasible with respect to
     *  the defined input parameter ranges, the linear constraints, and the functional constraints.
     *  @param inputs the input values as a map containing the (name, value) of the inputs
     *  @return true if the inputs are input feasible
     */
    fun isInputFeasible(inputs: Map<String, Double>): Boolean {
        require(inputs.size == myInputDefinitions.size) { "The size of the input map is ${inputs.size}, but the number of inputs is ${myInputDefinitions.size}" }
        return isInputRangeFeasible(inputs) && isLinearConstraintFeasible(inputs)
                && isFunctionalConstraintFeasible(inputs)
    }

    /**
     *  The supplied input is considered input-feasible if it is feasible with respect to
     *  the defined input parameter ranges, the linear constraints, and the functional constraints.
     *  @param point the input values as an array. The order is used to interpret the name.
     *  @return true if the inputs are input feasible
     */
    @Suppress("unused")
    fun isInputFeasible(point: DoubleArray): Boolean {
        return isInputRangeFeasible(point) && isLinearConstraintFeasible(point)
                && isFunctionalConstraintFeasible(point)
    }

    /**
     *  Generates a random point within the ranges defined by the inputs.
     *  The point will have the appropriate granularity based on the definitions of the inputs.
     *
     *  @param rnStream the stream to use when generating random points within the input range space.
     *  By default, this uses the default random number stream [KSLRandom.defaultRNStream]
     *  @return the randomly generated point.
     */
    fun generateRandomInputValues(
        rnStream: RNStreamIfc = KSLRandom.defaultRNStream()
    ): InputMap {
        val map = mutableMapOf<String, Double>()
        for ((name, iDef) in myInputDefinitions) {
            map[name] = iDef.randomValue(rnStream)
        }
        return InputMap(this, map)
    }

    /**
     *  Randomly generates a new value for the named input variable and returns a new
     *  input map. The input map may not be feasible with respect to linear or functional constraints.
     *
     *  @param map the input map for which the named variable will be changed
     *  @param rnStream the stream to use when generating random points within the input range space.
     *  By default, this uses the default random number stream [KSLRandom.defaultRNStream]
     *  @param name the name of the input variable to randomize. Must be a valid name for
     *  the input map and thus for the problem. The default is a randomly selected name
     *  from the problem using the supplied random number stream.
     *  @return the randomly generated point.
     */
    fun randomizeInputValue(
        map: MutableMap<String, Double>,
        rnStream: RNStreamIfc = KSLRandom.defaultRNStream(),
        name: String = randomInputName(rnStream),
    ): InputMap {
        require(map.containsKey(name)) { "The supplied input map does not contain the variable: $name" }
        val iDefinition = myInputDefinitions[name]!!
        map[name] = iDefinition.randomValue(rnStream)
        roundToGranularity(map)
        return InputMap(this, map)
    }

    /**
     *  Randomly generates a new value for the named input variable and a new
     *  input map. The input should be feasible with respect to linear or functional constraints.
     *  If the number of sampling iterations needed to get a feasible point exceeds [maxFeasibleSamplingIterations]
     *  then an IllegalStateException will occur.
     *
     *  @param name the name of the input variable to randomize. Must be a valid name for
     *  the input map and thus for the problem.
     *  @param map the input map for which the named variable will be changed
     *  @param rnStream the stream to use when generating random points within the input range space.
     *  By default, this uses the default random number stream [KSLRandom.defaultRNStream]
     *  @return the randomly generated point.
     */
    @Suppress("unused")
    fun randomizeInputFeasibleValue(
        map: MutableMap<String, Double>,
        rnStream: RNStreamIfc = KSLRandom.defaultRNStream(),
        name: String = randomInputName(rnStream)
    ): InputMap {
        require(map.containsKey(name)) { "The supplied input map does not contain the variable: $name" }
        var count = 0
        do {
            count++
            check(count <= maxFeasibleSamplingIterations) {
                val hint = if (inputLatticeSize() == 0L)
                    "an input's granularity is too coarse for its range — no grid value (multiple of the " +
                        "granularity) falls within its bounds"
                else
                    "the linear/functional constraints may be unsatisfiable or define an extremely small " +
                        "feasible region relative to the input box"
                "Could not sample a point satisfying the input ranges and constraints within " +
                    "$maxFeasibleSamplingIterations attempts; $hint. Check the input ranges, " +
                    "granularities, and constraints, or increase maxFeasibleSamplingIterations."
            }
            // generate the point
            val iDefinition = myInputDefinitions[name]!!
            map[name] = iDefinition.randomValue(rnStream)
        } while (!isInputFeasible(map))
        return InputMap(this, map)
    }

    /**
     *  Generates a random point that is feasible with respect to the input ranges,
     *  the linear constraints, and the functional constraints.
     *  If the number of sampling iterations needed to get a feasible point exceeds [maxFeasibleSamplingIterations]
     *  then an IllegalStateException will occur.
     *
     *  @param rnStream the stream to use when generating random points within the input range space.
     *  By default, this uses the default random number stream [KSLRandom.defaultRNStream]
     *  @return the sampled point
     */
    fun generateInputFeasibleValues(
        rnStream: RNStreamIfc = KSLRandom.defaultRNStream()
    ): InputMap {
        var count = 0
        var inputMap: InputMap
        do {
            count++
            check(count <= maxFeasibleSamplingIterations) {
                val hint = if (inputLatticeSize() == 0L)
                    "an input's granularity is too coarse for its range — no grid value (multiple of the " +
                        "granularity) falls within its bounds"
                else
                    "the linear/functional constraints may be unsatisfiable or define an extremely small " +
                        "feasible region relative to the input box"
                "Could not sample a point satisfying the input ranges and constraints within " +
                    "$maxFeasibleSamplingIterations attempts; $hint. Check the input ranges, " +
                    "granularities, and constraints, or increase maxFeasibleSamplingIterations."
            }
            // generate the point
            inputMap = generateRandomInputValues(rnStream)
        } while (!isInputFeasible(inputMap))
        return inputMap
    }

    /**
     *  Generates the specified number of points using Latin hyper-cube sampling over the ranges of inputs.
     *  The points may not be feasible with respect to linear or functional constraints.
     *
     *  @param numPoints the number of point to generate. This defines how the range of the inputs are divided such
     *  that the individual cubes have points.
     *  @param rnStream the random number stream to use for the sampling
     *  @return the points within an array
     */
    fun inputRangeLatinHyperCubePoints(
        numPoints: Int,
        rnStream: RNStreamIfc = KSLRandom.defaultRNStream()
    ): Array<DoubleArray> {
        return rnStream.rLatinHyperCube(numPoints, inputIntervals)
    }

    /**
     *  Generates the specified number of points using Latin hyper-cube sampling over the ranges of inputs.
     *  The points may not be feasible with respect to linear or functional constraints.
     *
     *  @param numPoints the number of point to generate. This defines how the range of the inputs are divided such
     *  that the individual cubes have points.
     *  @param rnStream the random number stream to use for the sampling
     *  @return the points defined as inputs
     */
    @Suppress("unused")
    fun inputRangeLatinHyperCubeInputs(
        numPoints: Int,
        rnStream: RNStreamIfc = KSLRandom.defaultRNStream()
    ): List<InputMap> {
        val points = inputRangeLatinHyperCubePoints(numPoints, rnStream)
        val list = mutableListOf<InputMap>()
        for (point in points) {
            list.add(toInputMap(point))
        }
        return list
    }

    /**
     *  Returns a starting point for the problem. If the user specified an instance of
     *  the [StartingPointIfc] via the [ProblemDefinition.startingPointGenerator] property then
     *  the supplied generator is used; otherwise, the problem definition attempts
     *  to randomly generate an input feasible starting point via the [ProblemDefinition.generateInputFeasibleValues]
     *  function.
     *
     *  @param rnStream the stream to use when generating random points within the input range space.
     *  By default, this uses the default random number stream [KSLRandom.defaultRNStream]
     *  @return the starting point. It should be feasible with respect to input ranges and deterministic
     *  constraints.
     */
    fun startingPoint(
        rnStream: RNStreamIfc = KSLRandom.defaultRNStream()
    ): InputMap {
        return startingPointGenerator?.startingPoint(this) ?: generateInputFeasibleValues(rnStream)
    }

    /**
     *  Creates an infeasible and bad solution. This is useful when initializing solvers
     *  or when rejecting requests.
     *
     *  @return an unbelievably bad solution
     */
    fun badSolution(): Solution {
        val inputMap = midPoints()
        inputMap.makeInfeasible()
        // The sentinel must be worst in the PROBLEM'S OWN orientation so that any real
        // solution always displaces it: an unbelievably large objective for a minimization
        // problem, an unbelievably small (negative) objective for a maximization problem.
        // Either way its oriented value (objFncFactor * average) is +Double.MAX_VALUE — the
        // least-preferred value in the internal minimization sense. Using +Double.MAX_VALUE
        // unconditionally (as before) orients to -Double.MAX_VALUE for a maximization
        // problem — the MOST-preferred value — so the bad solution could never be displaced
        // and solvers that track their best by comparison against it (e.g. cross-entropy,
        // Bayesian optimization) returned it as their answer.
        val badObjectiveValue = if (optimizationType == OptimizationType.MAXIMIZE) {
            -Double.MAX_VALUE
        } else {
            Double.MAX_VALUE
        }
        val objFunc = EstimatedResponse(objFnResponseName, badObjectiveValue, Double.NaN, 1.0)
        val list = mutableListOf<EstimatedResponse>()
        for (rc in responseConstraints) {
            val rValue = rc.ltRHSValue + Int.MAX_VALUE
            val er = EstimatedResponse(rc.responseName, rValue, Double.NaN, 1.0)
            list.add(er)
        }
        return Solution(inputMap, objFunc, list, 0, false)
    }

    /**
     * Validates whether the provided model has the input names, objective
     * function response name, and any additional response names required by
     * the problem.
     *
     * Both [objFnResponseName] and [responseNames] (the response-constraint
     * names) are checked against the model; the objective response is
     * included via [allResponseNames] so a problem whose objective name does
     * not resolve on the model is correctly reported as invalid.
     *
     * @param model the model against which the problem definition will be validated
     * @return true if the input names, objective response name, and response-constraint
     *         names in the problem definition all resolve on the model; false otherwise.
     *         [modelCompatibilityProblem] says what does not resolve.
     */
    fun validateProblemDefinition(model: Model): Boolean = modelCompatibilityProblem(model) == null

    /**
     * Says why a model cannot serve this problem: the input names that are neither a control nor a
     * single-valued random variable parameter of the model, and the response names (the objective's
     * and the response constraints') that the model does not have.
     *
     * @param model the model to check against this problem
     * @return null when every input name and response name resolves on the model, as
     *         [validateProblemDefinition] requires; otherwise a message naming each one that does not
     */
    fun modelCompatibilityProblem(model: Model): String? {
        val missingInputs = inputNames.filter { !model.validateInputKeys(setOf(it)) }
        val modelResponses = model.responseNames.toSet()
        val missingResponses = allResponseNames.filter { it !in modelResponses }
        if (missingInputs.isEmpty() && missingResponses.isEmpty()) return null
        return buildString {
            append("The model '${model.name}' does not fit problem '$name'.")
            if (missingInputs.isNotEmpty()) {
                append(" It has no control or single-valued random variable parameter for the input")
                append(if (missingInputs.size == 1) " " else "s ")
                append(missingInputs.joinToString(", ") { "'$it'" })
                append(".")
            }
            if (missingResponses.isNotEmpty()) {
                append(" It has no response named ")
                append(missingResponses.joinToString(", ") { "'$it'" })
                append(".")
            }
        }
    }

    override fun toString(): String {
        val sb = StringBuilder().apply {
            appendLine("Problem Name: $name")
            appendLine("Model Identifier: $modelIdentifier")
            appendLine("Objective Function Response Name: $objFnResponseName")
            appendLine("Input Names:")
            for (name in inputNames) {
                append("\t ")
                appendLine(name)
            }
            appendLine("Response Names:")
            if (responseNames.isNotEmpty()) {
                for (name in responseNames) {
                    append("\t ")
                    appendLine(name)
                }
            } else {
                appendLine("\t <None>")
            }
            appendLine("Input Definitions:")
            val definitions = inputDefinitionList
            if (definitions.isNotEmpty()) {
                for (iDefn in definitions) {
                    append("\t ")
                    appendLine(iDefn)
                }
            } else {
                appendLine("\t <None>")
            }
            appendLine("Linear Constraints:")
            if (myLinearConstraints.isNotEmpty()) {
                for (constraint in myLinearConstraints) {
                    append("\t ")
                    appendLine(constraint)
                }
            } else {
                appendLine("\t <None>")
            }
            appendLine("Functional Constraints:")
            if (myFunctionalConstraints.isNotEmpty()) {
                for (constraint in myFunctionalConstraints) {
                    append("\t ")
                    appendLine(constraint)
                }
            } else {
                appendLine("\t <None>")
            }
            appendLine("Response Constraints:")
            if (myResponseConstraints.isNotEmpty()) {
                for (constraint in myResponseConstraints) {
                    append("\t ")
                    appendLine(constraint)
                }
            } else {
                appendLine("\t <None>")
            }
        }
        return sb.toString()
    }

    /**
     *  @param radius the radius for the neighborhood. The default is 1.
     *  @return the functional interface that can determine the von Neumann neighborhood
     *  for the problem definition
     */
    @Suppress("unused")
    fun vonNeumannNeighborhoodFinder(radius: Int = 1): NeighborhoodFinderIfc {
        return VonNeumannNeighborhoodFinder(this, radius)
    }

    /**
     *  @param radius the radius for the neighborhood. The default is 1.
     *  @return the functional interface that can determine the Moore neighborhood
     *  for the problem definition
     */
    @Suppress("unused")
    fun mooreNeighborhoodFinder(radius: Int = 1): NeighborhoodFinderIfc {
        return MooreNeighborhoodFinder(this, radius)
    }

    companion object {

        /**
         *  The default maximum number of iterations for when sampling for a feasible input point
         */
        var defaultMaximumFeasibleSamplingIterations: Int = 10000
            set(value) {
                require(value >= 1) { "The default maximum number of iterations for sampling must be > 0" }
                field = value
            }

        /** Can be used to validate that the supplied names are valid for a problem definition
         *
         *  @return true if the key names in [inputs] all appear in the set [names]
         */
        fun validate(inputs: Map<String, Double>, names: List<String>): Boolean {
            require(inputs.size == names.size) { "The size of the map and set are incompatible." }
            for ((name, _) in inputs) {
                if (!names.contains(name)) return false
            }
            return true
        }
    }
}