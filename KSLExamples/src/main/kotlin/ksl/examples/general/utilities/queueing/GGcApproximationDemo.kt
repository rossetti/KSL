package ksl.examples.general.utilities.queueing

import ksl.utilities.queueing.WhittGGcQueue

/**
 *  Whitt's G/G/c approximation for a single server with exponential times: a mean time between
 *  arrivals of 6 (an arrival rate of 1/6) and a mean service time of 3.
 */
fun main() {
    println(WhittGGcQueue(1.0 / 6.0, 3.0).summary())
}
