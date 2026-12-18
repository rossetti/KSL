package ksl.examples.general.utilities.queueing

import ksl.examples.book.appendixD.GIGcQueue
import ksl.simulation.Model
import ksl.utilities.queueing.AnalyticComparison
import ksl.utilities.queueing.AnalyticValue
import ksl.utilities.queueing.ComparisonCheck
import ksl.utilities.queueing.MMcQueue
import ksl.utilities.queueing.QueueingMeasure
import ksl.utilities.queueing.RunContext
import ksl.utilities.queueing.SimulationEstimate
import ksl.utilities.random.rvariable.ExponentialRV

/**
 *  Verifying a simulation model against the calculator. The model is an M/M/2 station
 *  (arrival rate 1, mean service 1.6, so utilization 0.8), run three ways: few short
 *  replications, many long replications with a warm-up, and a short run with no warm-up at a
 *  utilization of 0.9. Each run's time in system is judged against the M/M/2 value, and the
 *  long run's three measures are judged as one family.
 */
fun main() {
    val station = MMcQueue(arrivalRate = 1.0, meanServiceTime = 1.6, numServers = 2)

    println("Five short replications:")
    val few = runMM2(meanService = 1.6, replications = 5, length = 2_400.0, warmUp = 400.0)
    println(AnalyticComparison.compare(few.timeInSystem(), AnalyticValue.of(station, QueueingMeasure.TIME_IN_SYSTEM), few.context).summary())
    println()

    println("Fifty long replications with a warm-up:")
    val many = runMM2(meanService = 1.6, replications = 50, length = 102_000.0, warmUp = 2_000.0)
    val report = AnalyticComparison.compareAll(
        listOf(
            ComparisonCheck(many.timeInSystem(), AnalyticValue.of(station, QueueingMeasure.TIME_IN_SYSTEM), many.context),
            ComparisonCheck(many.waitInQueue(), AnalyticValue.of(station, QueueingMeasure.WAIT_IN_QUEUE), many.context),
            ComparisonCheck(many.numberInSystem(), AnalyticValue.of(station, QueueingMeasure.NUMBER_IN_SYSTEM), many.context)
        )
    )
    report.results.forEach { println(it.summary()) }
    println(report.summary())
    println()

    println("No warm-up, a short run, utilization 0.9:")
    val heavy = MMcQueue(arrivalRate = 1.0, meanServiceTime = 1.8, numServers = 2)
    val short = runMM2(meanService = 1.8, replications = 30, length = 2_000.0, warmUp = 0.0)
    println(AnalyticComparison.compare(short.timeInSystem(), AnalyticValue.of(heavy, QueueingMeasure.TIME_IN_SYSTEM), short.context).summary())
}

/** A finished run of the M/M/2 model, with its estimates and what is known of the run. */
class MM2Run(private val model: Model, private val queue: GIGcQueue) {
    val context: RunContext
        get() = RunContext(model.lengthOfReplication, model.lengthOfReplicationWarmUp)

    fun timeInSystem() = SimulationEstimate.of(queue.systemTime.acrossReplicationStatistic)
    fun waitInQueue() = SimulationEstimate.of(queue.waitingQ.timeInQ.acrossReplicationStatistic)
    fun numberInSystem() = SimulationEstimate.of(queue.numInSystem.acrossReplicationStatistic)
}

/** Runs an M/M/2 station with arrival rate 1 and the given mean service time. */
fun runMM2(meanService: Double, replications: Int, length: Double, warmUp: Double): MM2Run {
    val model = Model("MM2Verification", autoCSVReports = false)
    val queue = GIGcQueue(model, 2, ExponentialRV(1.0, 1), ExponentialRV(meanService, 2), "MM2")
    model.numberOfReplications = replications
    model.lengthOfReplication = length
    model.lengthOfReplicationWarmUp = warmUp
    model.simulate()
    return MM2Run(model, queue)
}
