package ksl.examples.general.utilities.queueing.doc

import ksl.modeling.nhpp.PiecewiseConstantRateFunction
import ksl.utilities.distributions.Lognormal
import ksl.utilities.queueing.AnalyticComparison
import ksl.utilities.queueing.AnalyticValue
import ksl.utilities.queueing.BoundSide
import ksl.utilities.queueing.ComparisonCheck
import ksl.utilities.queueing.ComparisonOptions
import ksl.utilities.queueing.ErlangFunctions
import ksl.utilities.queueing.LoadScreen
import ksl.utilities.queueing.MMcKQueue
import ksl.utilities.queueing.MMcQueue
import ksl.utilities.queueing.MtGInfinityQueue
import ksl.utilities.queueing.QueueingMeasure
import ksl.utilities.queueing.RunContext
import ksl.utilities.queueing.SimulationEstimate
import ksl.utilities.queueing.StationLoad
import ksl.utilities.queueing.ValueKind
import ksl.utilities.queueing.WhittGGcQueue
import ksl.utilities.statistic.StatisticIfc

/**
 * Compile-only host for every code snippet in `docs/guides/ksl-queueing.md`. Each function body
 * is a snippet from the guide, verbatim; `QueueingGuideSnippetsTest` checks that every Kotlin block
 * of the guide appears here. The snippets' free names (`systemTime`, `timeInQ`, `numberInSystem`, `run`, `pharmacy`)
 * are the functions' parameters.
 *
 * This file is not run; the build only needs to compile it.
 */
@Suppress("UNUSED_VARIABLE", "unused")
private object QueueingGuideSnippets {

    fun quickStartCalculator() {
        val pharmacy = MMcQueue(arrivalRate = 12.0, meanServiceTime = 8.0 / 60.0, numServers = 2)
        println(pharmacy.summary())
        println(pharmacy.expectedTimeInSystem)
    }

    fun quickStartComparison(systemTime: StatisticIfc, pharmacy: MMcQueue) {
        val result = AnalyticComparison.compare(
            SimulationEstimate.of(systemTime),
            AnalyticValue.of(pharmacy, QueueingMeasure.TIME_IN_SYSTEM),
            RunContext(lengthOfReplication = 10_000.0, warmUpLength = 1_000.0)
        )
        println(result.verdict)
        println(result.summary())
    }

    fun checkFirst() {
        if (MMcQueue.isStable(12.0, 8.0 / 60.0, 1)) {
            println(MMcQueue(12.0, 8.0 / 60.0, 1).expectedWaitInQueue)
        } else {
            println("one pharmacist cannot keep up: utilization ${12.0 * 8.0 / 60.0}")
        }
    }

    fun limitedRoom() {
        val limited = MMcKQueue(12.0, 8.0 / 60.0, numServers = 2, capacity = 6)
        println(limited.probabilityOfLoss)
        println(12.0 * limited.probabilityOfLoss)
    }

    fun approximation() {
        val whitt = WhittGGcQueue(12.0, 8.0 / 60.0, numServers = 2, arrivalSCV = 1.0, serviceSCV = 0.5)
        println(whitt.expectedWaitInQueue)
        println(whitt.kindOf(QueueingMeasure.WAIT_IN_QUEUE))
    }

    fun staffing() {
        val load = 12.0 * 8.0 / 60.0
        println(ErlangFunctions.minServers(load, 0.2))
        println(ErlangFunctions.squareRootStaffing(load, 0.2))
    }

    fun stateProbabilities() {
        val pharmacy = MMcQueue(12.0, 8.0 / 60.0, 2)
        val pNone = pharmacy.probabilityOfN(0)
        val pMoreThanFour = 1.0 - (0..4).sumOf { pharmacy.probabilityOfN(it) }
    }

    fun timeVarying(numberInSystem: StatisticIfc) {
        val day = PiecewiseConstantRateFunction(doubleArrayOf(2.0, 3.0, 3.0), doubleArrayOf(5.0, 15.0, 8.0))
        val clinic = MtGInfinityQueue(day, Lognormal(1.5, 2.0), lastRate = 0.0)
        println(clinic.expectedNumberInSystem(5.0))
        println(clinic.timeAverageNumberInSystem(1.0, 8.0))
        val value = AnalyticValue.timeAverageOf(clinic, 1.0, 8.0)
        val outcome = AnalyticComparison.compare(SimulationEstimate.of(numberInSystem), value, RunContext(8.0, 1.0))
    }

    fun screen() {
        val screen = LoadScreen(heavyThreshold = 0.9).screen(
            listOf(
                StationLoad("Registration", arrivalRate = 1.0 / 6.0, meanServiceTime = 4.0, capacity = 1.0),
                StationLoad("Nurse", arrivalRate = 1.0 / 6.0, meanServiceTime = 8.4, capacity = 1.5),
                StationLoad("Lab", arrivalRate = 0.3 / 6.0, meanServiceTime = 21.0, capacity = 1.0)
            )
        )
        println(screen.summary())
        println(screen.atOrAboveCapacity.map { it.station.name })
    }

    fun family(systemTime: StatisticIfc, timeInQ: StatisticIfc, pharmacy: MMcQueue, run: RunContext) {
        val report = AnalyticComparison.compareAll(
            listOf(
                ComparisonCheck(SimulationEstimate.of(systemTime), AnalyticValue.of(pharmacy, QueueingMeasure.TIME_IN_SYSTEM), run),
                ComparisonCheck(SimulationEstimate.of(timeInQ), AnalyticValue.of(pharmacy, QueueingMeasure.WAIT_IN_QUEUE), run)
            )
        )
        println(report.summary())
    }

    fun ownTolerance(systemTime: StatisticIfc, run: RunContext) {
        val strict = ComparisonOptions(level = 0.99, detectableDifference = 0.02)
        val bound = AnalyticValue(5.0, ValueKind.BOUND, BoundSide.UPPER, source = "my bound on W")
        val outcome = AnalyticComparison.compare(SimulationEstimate.of(systemTime), bound, run, strict)
    }
}
