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

import ksl.controls.experiments.Scenario
import ksl.controls.experiments.ScenarioRunner
import ksl.utilities.statistic.Statistic

/**
 *  The scenarios of the extended model's study, all built by [ScooterProgramBuilder]. Each scenario names its
 *  structure in a model configuration and its values by control key.
 *
 *  - `V3`: the first model, with no waits, no breakdowns and no van;
 *  - `Version2`: students who wait for a scooter, riders who wait for a dock, and the scooters' breakdowns;
 *  - `Version2+Van`: version 2 with the rebalancing van at work.
 */
fun version2Scenarios(replications: Int = 30): List<Scenario> {
    val runParameters = ScooterProgramBuilder.build().extractRunParameters()
        .copy(numberOfReplications = replications)
    val waits = mapOf(
        "ScooterProgram.studentsWait" to 1.0,
        "ScooterProgram.ridersWaitForDocks" to 1.0
    )
    val failing = mapOf("scootersCanFail" to "true")
    return listOf(
        Scenario(ScooterProgramBuilder, "V3", runParameters = runParameters),
        Scenario(ScooterProgramBuilder, "Version2", inputs = waits,
            runParameters = runParameters, modelConfiguration = failing),
        Scenario(ScooterProgramBuilder, "Version2+Van", inputs = waits + ("ScooterProgram.vanInPlay" to 1.0),
            runParameters = runParameters, modelConfiguration = failing)
    )
}

/** Runs the three scenarios on common random numbers, the runner's default, and prints each measure by scenario. */
fun main() {
    val runner = ScenarioRunner("SSUVersion2", version2Scenarios(), kslDb = null)
    runner.simulate()
    val measures = listOf(
        "LostRideProportion", "Residence Commons:LostRideProportion", "FullDockProportion", "FleetUtilization",
        "BrokenRideProportion", "RidersSentOn", "ScooterFailures", "UrgentJobs", "Preemptions", "ScootersMovedByVan"
    )
    for (key in measures) {
        println(key)
        for ((name, data) in runner.observationsAsMap(key)) {
            val s = Statistic(name, data)
            println("  %-14s %10.4f +/- %.4f".format(name, s.average, s.halfWidth))
        }
    }
}
