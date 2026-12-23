package ksl.simopt.solvers.algorithms

import ksl.simopt.solvers.algorithms.SimulatedAnnealing.Companion.defaultCoolingRate
import ksl.simopt.solvers.algorithms.SimulatedAnnealing.Companion.defaultInitialTemperature
import ksl.simopt.solvers.algorithms.SimulatedAnnealing.Companion.defaultStoppingTemperature
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.E

/**
 * Defines the interface for a cooling schedule used in optimization algorithms such as simulated annealing.
 * A cooling schedule is responsible for managing the temperature reduction process as the algorithm iterates.
 */
interface CoolingScheduleIfc {

    var initialTemperature: Double

    /**
     * Computes the next temperature value based on the given iteration.
     * This method is typically used in optimization algorithms to manage
     * the cooling schedule of a process.
     *
     * @param iteration The current iteration number of the optimization process.
     *                   Must be a non-negative integer.
     * @return The calculated temperature value for the specified iteration.
     */
    fun nextTemperature(iteration: Int): Double

}

/**
 * Abstract base class for defining cooling schedules in optimization algorithms like simulated annealing.
 * A cooling schedule manages the temperature reduction process as the algorithm iterates.
 *
 * @constructor Initializes the cooling schedule with the specified initial temperature.
 * @param initialTemperature The starting temperature for the cooling schedule. Must be positive.
 *
 * @throws IllegalArgumentException if the provided initial temperature is not positive.
 */
abstract class CoolingSchedule(initialTemperature: Double) : CoolingScheduleIfc {
    init {
        require(initialTemperature.isFinite()) {"The initial temperature must be finite."}
        require(initialTemperature > 0.0) { "The initial temperature must be positive" }
    }

    override var initialTemperature: Double = initialTemperature
        set(value) {
            require(value > 0.0) { "The initial temperature must be positive" }
            field = value
        }

    companion object {

        /**
         * Represents the default maximum number of cooling iterations to be executed
         * in a given process or algorithm. This value acts as a safeguard
         * to prevent indefinite looping or excessive computation.
         *
         * The default value is set to 1000, but it can be modified based
         * on specific requirements or constraints.
         */
        @JvmStatic
        var defaultCoolingIterations = 1000
            set(value) {
                require(value > 0) { "The default maximum number of iterations must be a positive value." }
                field = value
            }

    }
}

/**
 * Represents a linear cooling schedule used in optimization algorithms like simulated annealing.
 * The temperature decreases linearly with each iteration based on the specified parameters.
 *
 * @constructor Initializes a LinearCoolingSchedule instance with the given parameters.
 * @param initialTemperature The starting temperature for the cooling schedule. Must be positive and greater than the final temperature.
 * @param stoppingTemperature The minimum temperature to which the schedule decreases. Must be positive and less than the initial temperature.
 * @param maxIterations The total number of iterations over which the temperature decreases. Must be positive.
 *
 * @throws IllegalArgumentException if maxIterations is not positive,
 * if finalTemperature is not positive,
 * or if finalTemperature is not less than initialTemperature.
 */
@Suppress("unused")
class LinearCoolingSchedule(
    initialTemperature: Double = defaultInitialTemperature,
    val stoppingTemperature: Double = defaultStoppingTemperature,
    val maxIterations: Int = defaultCoolingIterations,
) : CoolingSchedule (initialTemperature) {
    init {
        require(maxIterations > 0) { "The maximum number of iterations must be positive" }
        require(initialTemperature.isFinite()) {"The initial temperature must be finite."}
        require(initialTemperature > 0.0) { "The initial temperature must be positive" }
        require(stoppingTemperature.isFinite()) {"The stopping temperature must be finite."}
        require(stoppingTemperature > 0.0) { "The initial temperature must be positive" }
        require(stoppingTemperature < initialTemperature) { "The stopping temperature must be less than the initial temperature" }
    }

    override var initialTemperature: Double = initialTemperature
        set(value) {
            require(value > 0.0) { "The initial temperature must be positive" }
            require(value.isFinite()) {"The initial temperature must be finite."}
            require(value > stoppingTemperature) { "Initial temperature must be greater than stopping temperature" }
            field = value
        }

    val temperatureDecreasePerIteration
        get() = (initialTemperature - stoppingTemperature) / maxIterations

    override fun nextTemperature(iteration: Int): Double {
        require(iteration > 0) { "The iteration must be positive" }
        if (iteration >= maxIterations) return stoppingTemperature
        return initialTemperature - (temperatureDecreasePerIteration * iteration)
    }
}

/**
 * Represents a cooling schedule where the temperature decreases exponentially
 * at each iteration according to a specified cooling rate.
 *
 * @constructor Creates an exponential cooling schedule with the provided initial temperature and cooling rate.
 * @param initialTemperature The starting temperature for the cooling schedule. Must be positive.
 * @param coolingRate The rate at which the temperature decreases in each iteration. Defaults to 0.95.
 * Must be a value between 0.0 (exclusive) and 1.0 (exclusive).
 *
 * @throws IllegalArgumentException if the cooling rate is not between 0.0 and 1.0, or if the initial
 * temperature is not positive.
 */
class ExponentialCoolingSchedule(
    initialTemperature: Double,
    val coolingRate: Double = defaultCoolingRate
) : CoolingSchedule (initialTemperature)  {
    init {
        require(coolingRate > 0.0) { "Cooling rate must be positive" }
        require(coolingRate < 1.0) { "Cooling rate must be less than 1.0" }
    }

    /**
     * Secondary constructor that dynamically calculates the optimal cooling rate based
     * on the desired initial temperature, stopping temperature, and max iterations.
     * @param initialTemperature The starting temperature for the cooling schedule.
     * @param stoppingTemperature The desired temperature at the final iteration.
     * @param maxIterations The total number of iterations to reach the stopping temperature.
     */
    constructor(
        initialTemperature: Double,
        stoppingTemperature: Double = defaultStoppingTemperature,
        maxIterations: Int = defaultCoolingIterations
    ) : this(
        initialTemperature = initialTemperature,
        coolingRate = calculateOptimalCoolingRate(initialTemperature, stoppingTemperature, maxIterations)
    )

    override fun nextTemperature(iteration: Int): Double {
        require(iteration > 0) { "The iteration must be positive. It was $iteration." }
        return initialTemperature * coolingRate.pow(iteration)
    }

    companion object {
        /**
         * Calculates the optimal exponential cooling rate required to transition from the
         * [initialTemperature] to the [stoppingTemperature] over exactly [maxIterations].
         */
        fun calculateOptimalCoolingRate(
            initialTemperature: Double,
            stoppingTemperature: Double = defaultStoppingTemperature,
            maxIterations: Int = defaultCoolingIterations
        ): Double {
            require(initialTemperature.isFinite()) { "Initial temperature must be finite" }
            require(stoppingTemperature.isFinite()) { "Stopping temperature must be finite" }
            require(initialTemperature > 0.0) { "Initial temperature must be positive" }
            require(stoppingTemperature > 0.0) { "Stopping temperature must be positive" }
            require(maxIterations > 0) { "Max iterations must be strictly positive" }
            require(initialTemperature > stoppingTemperature) {
                "Initial temperature ($initialTemperature) must be greater than stopping temperature ($stoppingTemperature)"
            }
            // Formula: alpha = (T_stop / T_initial) ^ (1 / maxIterations)
            return (stoppingTemperature / initialTemperature).pow(1.0 / maxIterations)
        }

        /**
         * Factory method that creates an [ExponentialCoolingSchedule] using a dynamically
         * calculated cooling rate perfectly tuned to the provided boundary parameters.
         */
        fun createTargetedSchedule(
            initialTemperature: Double,
            stoppingTemperature: Double = defaultStoppingTemperature,
            maxIterations: Int = defaultCoolingIterations
        ): ExponentialCoolingSchedule {
            val optimalRate = calculateOptimalCoolingRate(initialTemperature, stoppingTemperature, maxIterations)
            return ExponentialCoolingSchedule(initialTemperature, optimalRate)
        }
    }
}

/**
 * Implements a logarithmic cooling schedule for optimization algorithms such as simulated annealing.
 * The temperature decreases proportionally to the inverse of the natural logarithm of the iteration number.
 *
 * @constructor Creates a logarithmic cooling schedule with the specified initial temperature.
 * @param initialTemperature The starting temperature for the cooling schedule. Must be positive.
 *
 * @throws IllegalArgumentException if the provided initial temperature is not positive.
 */
@Suppress("unused")
class LogarithmicCoolingSchedule(
    initialTemperature: Double,
) : CoolingSchedule (initialTemperature) {

    override fun nextTemperature(iteration: Int): Double {
        // Starts at ln(E) = 1.0 when iteration = 1, ensuring T_1 = T_0
        // Then slowly increases the denominator for subsequent iterations
        return initialTemperature / ln(iteration.toDouble() - 1.0 + E)
    }
}

/**
 * Creates a fresh, independent cooling schedule configured like this one, or null when the
 * concrete type is not one of the library-provided schedules and therefore cannot be
 * copied generically.
 *
 * Cooling schedules are mutable (a simulated annealing solver writes the calibrated
 * initial temperature into its schedule), so concurrently running solver instances must
 * not share one schedule object. Concurrent-restart construction uses this to give each
 * restart its own schedule; a custom schedule type yields null and concurrent execution
 * is rejected with an actionable message. [canCopy] says in advance which case applies.
 *
 * @return a new schedule of the same type and settings, or null for a schedule type other
 * than the exponential, linear and logarithmic schedules
 */
fun CoolingScheduleIfc.freshCopy(): CoolingScheduleIfc? {
    return when (this) {
        is ExponentialCoolingSchedule -> ExponentialCoolingSchedule(initialTemperature, coolingRate)
        is LinearCoolingSchedule -> LinearCoolingSchedule(initialTemperature, stoppingTemperature, maxIterations)
        is LogarithmicCoolingSchedule -> LogarithmicCoolingSchedule(initialTemperature)
        else -> null
    }
}

/**
 * True when [freshCopy] can copy this schedule, that is, when it is one of the library's
 * exponential, linear or logarithmic schedules. The simulated annealing random restart factory
 * needs a copyable schedule to run restarts concurrently, and refuses any other.
 */
fun CoolingScheduleIfc.canCopy(): Boolean =
    this is ExponentialCoolingSchedule || this is LinearCoolingSchedule || this is LogarithmicCoolingSchedule
