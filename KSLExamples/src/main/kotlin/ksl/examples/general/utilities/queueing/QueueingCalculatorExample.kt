package ksl.examples.general.utilities.queueing

import ksl.utilities.queueing.ErlangFunctions
import ksl.utilities.queueing.MMcKQueue
import ksl.utilities.queueing.MMcQueue
import ksl.utilities.queueing.QueueingMeasure
import ksl.utilities.queueing.WhittGGcQueue

/**
 *  The queueing calculator: a pharmacy with two pharmacists, customers arriving at 12 an hour
 *  and served in 8 minutes on average (times in hours). It gives the M/M/2 values, the same
 *  station with room for only 6 customers, Whitt's approximation when the service times vary
 *  less than exponential times do, and the fewest pharmacists that keep the chance of waiting
 *  at or under 20%.
 */
fun main() {
    val lambda = 12.0
    val meanService = 8.0 / 60.0

    val mmc = MMcQueue(lambda, meanService, numServers = 2)
    println(mmc.summary())
    println()

    val limited = MMcKQueue(lambda, meanService, numServers = 2, capacity = 6)
    println(limited.summary())
    println("Customers turned away per hour: ${lambda * limited.probabilityOfLoss}")
    println()

    val whitt = WhittGGcQueue(lambda, meanService, numServers = 2, arrivalSCV = 1.0, serviceSCV = 0.5)
    println(whitt.summary())
    println("Wq is ${whitt.kindOf(QueueingMeasure.WAIT_IN_QUEUE)}; rho is ${whitt.kindOf(QueueingMeasure.UTILIZATION)}")
    println()

    val load = lambda * meanService
    println("Fewest pharmacists with P(wait) <= 0.2: ${ErlangFunctions.minServers(load, 0.2)}")
    println("Square-root staffing estimate: ${ErlangFunctions.squareRootStaffing(load, 0.2)}")
}
