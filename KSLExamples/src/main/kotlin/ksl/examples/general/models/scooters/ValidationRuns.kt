/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2026  Manuel D. Rossetti, rossetti@uark.edu
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */


package ksl.examples.general.models.scooters

/**
 *  Validation runs of the scooter model: the reference design with demand raised, and the number docked at each
 *  hub over a day.
 */
object ValidationRuns {

    /**
     *  Changes the arrival rates by their random variables' parameters. Each hub's generator holds the time until
     *  its first arrival and the time between arrivals as random variables of its own; both are exponential, so
     *  both means change. The KSL applies the change before the next experiment.
     */
    fun setArrivalRates(p: ScooterProgram, ratesPerHour: List<Double>) {
        val setter = p.model.rvParameterSetter
        for ((i, hub) in p.hubNames.withIndex()) {
            for (rv in listOf("TimeUntilFirstEventRV", "TimeBtwEventsRV")) {
                check(setter.changeParameter("$hub:Arrivals:Generator:$rv", "mean", 60.0 / ratesPerHour[i])) {
                    "No parameter mean for $hub:Arrivals:Generator:$rv"
                }
            }
        }
    }

    /** The reference design with every arrival rate raised by the fraction [raise]. */
    fun vs2(raise: Double, replications: Int = 30): ScooterProgram =
        runScooterProgram(replications) {
            if (raise != 0.0) setArrivalRates(this, SSU.ARRIVALS_PER_HOUR.map { it * (1.0 + raise) })
        }

    /** The reference design, with the number docked at each hub observed every [every] minutes. */
    fun vs3(replications: Int = 30, every: Double = 15.0): ScooterProgram =
        runScooterProgram(replications, build = { ScooterProgram(it, occupancyEvery = every) })
}
