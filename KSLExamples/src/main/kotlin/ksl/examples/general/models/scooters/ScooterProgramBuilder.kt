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

import ksl.simulation.ExperimentRunParametersIfc
import ksl.simulation.Model
import ksl.simulation.ModelBuilderIfc

/**
 *  Builds the scooter model for the KSL's scenario and experiment tools. The model's structure, which must be fixed
 *  before it runs, comes from [build]'s `modelConfiguration`:
 *
 *  - `"structure"`: `"SSU"` (the default), the three hubs, or `"OneHub"`, a single hub whose rides return to it;
 *  - `"maxFleet"`: the most scooters the model can hold, when a study varies the fleet;
 *  - `"scootersCanFail"`: `"true"` to declare the scooters' failures.
 *
 *  Everything else is a value, which a scenario changes by key after the model is built: the controls (each hub's
 *  docks, as `"<hub>:Docks.spaces"`, its placement, as `"<hub>.placement"`, and the extensions' switches) and the
 *  parameters of the random variables. Each call returns a new, complete model and changes nothing else.
 */
object ScooterProgramBuilder : ModelBuilderIfc {

    override fun build(
        modelConfiguration: Map<String, String>?,
        experimentRunParameters: ExperimentRunParametersIfc?
    ): Model {
        val config = modelConfiguration ?: emptyMap()
        val canFail = config["scootersCanFail"]?.toBooleanStrict() ?: false
        val model = Model("SSUScooterProgram", autoCSVReports = false)
        when (config["structure"] ?: "SSU") {
            "SSU" -> ScooterProgram(
                model,
                maxFleet = config["maxFleet"]?.toInt() ?: SSU.PLACEMENT.sum(),
                scootersCanFail = canFail
            )
            "OneHub" -> ScooterProgram(
                model,
                hubNames = listOf("Residence Commons"),
                rideTimes = mapOf((0 to 0) to Triangular(6.0, 10.0, 14.0)),
                arrivalRatesPerHour = listOf(24.0),
                destinationProbs = listOf(listOf(1.0)),
                docks = listOf(6),
                placement = listOf(6),
                maxFleet = config["maxFleet"]?.toInt() ?: 6,
                scootersCanFail = canFail
            )
            else -> error("Unknown structure ${config["structure"]}; use SSU or OneHub.")
        }
        model.numberOfReplications = 30
        experimentRunParameters?.let { model.changeRunParameters(it) }
        return model
    }
}
