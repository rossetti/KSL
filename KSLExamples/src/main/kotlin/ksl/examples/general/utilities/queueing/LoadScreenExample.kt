package ksl.examples.general.utilities.queueing

import ksl.utilities.queueing.LoadScreen
import ksl.utilities.queueing.StationLoad

/**
 *  The load screen, before simulating a clinic of four stations (times in minutes). Arrival rates
 *  are what reaches each station, worked out by hand from the routing; the nurse works a
 *  schedule that averages 1.5 nurses. The screen says which stations are heavy, so need a long
 *  warm-up, and which are at or above capacity, so have no steady state to estimate.
 */
fun main() {
    val result = LoadScreen().screen(
        listOf(
            StationLoad("Registration", arrivalRate = 1.0 / 6.0, meanServiceTime = 4.0, capacity = 1.0),
            StationLoad("Nurse", arrivalRate = 1.0 / 6.0, meanServiceTime = 8.4, capacity = 1.5),
            StationLoad("Doctor", arrivalRate = 0.9 / 6.0, meanServiceTime = 12.5, capacity = 2.0),
            StationLoad("Lab", arrivalRate = 0.3 / 6.0, meanServiceTime = 21.0, capacity = 1.0)
        )
    )
    println(result.summary())
}
