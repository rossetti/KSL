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

package ksl.examples.general.spatial

import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.spatial.DistancesModel
import ksl.modeling.spatial.LocationIfc
import ksl.modeling.spatial.MovableResource
import ksl.modeling.spatial.MovableResourceDepot
import ksl.modeling.variable.Counter
import ksl.modeling.variable.CounterCIfc
import ksl.modeling.variable.RandomVariable
import ksl.modeling.variable.Response
import ksl.modeling.variable.ResponseCIfc
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import ksl.utilities.random.rvariable.DEmpiricalRV
import ksl.utilities.random.rvariable.ExponentialRV
import ksl.utilities.random.rvariable.RVariableIfc

/**
 *  Ambulances at two stations. Calls arise in two zones; each is served by an ambulance taken from the closest
 *  station that has one, or, when neither has one, by the first ambulance to come back to the closest station. The
 *  ambulance drives to the call, stays on scene, drives back to the station it came from and is returned there. When
 *  a station empties and the other still has two or more ambulances, one is relocated: taken from the other station,
 *  driven over and returned to the empty one.
 *
 *  Each station is a `MovableResourceDepot` at its location. Distances are in miles and the ambulances drive at one
 *  mile a minute.
 *
 *  @param parent the parent model element
 *  @param ambulancesAtA the ambulances that start at station A
 *  @param ambulancesAtB the ambulances that start at station B
 *  @param spaces the spaces at each station
 *  @param callArrivals the time between calls; null for no generated calls (calls placed with [placeCall] only)
 *  @param onScene the time an ambulance stays at a call
 *  @param name the name of the model element
 */
class AmbulanceStations @JvmOverloads constructor(
    parent: ModelElement,
    ambulancesAtA: Int = 2,
    ambulancesAtB: Int = 1,
    spaces: Int = 3,
    callArrivals: RVariableIfc? = ExponentialRV(12.0, 1),
    onScene: RVariableIfc = ExponentialRV(20.0, 2),
    name: String? = "Ambulances"
) : ProcessModel(parent, name) {

    private val dm = DistancesModel()
    val stationA: LocationIfc = dm.Location("StationA")
    val stationB: LocationIfc = dm.Location("StationB")
    val zone1: LocationIfc = dm.Location("Zone1")
    val zone2: LocationIfc = dm.Location("Zone2")

    init {
        dm.addDistance(stationA, stationB, 6.0, symmetric = true)
        dm.addDistance(stationA, zone1, 2.0, symmetric = true)
        dm.addDistance(stationA, zone2, 8.0, symmetric = true)
        dm.addDistance(stationB, zone1, 7.0, symmetric = true)
        dm.addDistance(stationB, zone2, 3.0, symmetric = true)
        dm.addDistance(zone1, zone2, 9.0, symmetric = true)
        spatialModel = dm
    }

    private val speed = ConstantRV(1.0)

    val depotA: MovableResourceDepot = MovableResourceDepot(
        this, stationA, spaces, speed,
        List(ambulancesAtA) { MovableResource(this, stationA, speed, "A${it + 1}") }, "StationA"
    )
    val depotB: MovableResourceDepot = MovableResourceDepot(
        this, stationB, spaces, speed,
        List(ambulancesAtB) { MovableResource(this, stationB, speed, "B${it + 1}") }, "StationB"
    )
    private val depots = listOf(depotA, depotB)

    private val myOnScene = RandomVariable(this, onScene, name = "${this.name}:OnScene")
    private val myZone = RandomVariable(this, DEmpiricalRV(doubleArrayOf(1.0, 2.0), doubleArrayOf(0.5, 1.0), 3), name = "${this.name}:Zone")

    private val myResponseTime = Response(this, "${this.name}:ResponseTime")
    val responseTime: ResponseCIfc
        get() = myResponseTime
    private val myRelocations = Counter(this, "${this.name}:Relocations")
    val relocations: CounterCIfc
        get() = myRelocations

    private val myCalls = callArrivals?.let { EntityGenerator({ Call(if (myZone.value == 1.0) zone1 else zone2) }, it, it) }

    /** True while an ambulance is being relocated, so that only one relocation runs at a time. */
    private var relocating = false

    init {
        for (d in depots) d.addAtDepotChangeListener { depot -> if (depot.numAtDepotNow == 0) relocateTo(depot as MovableResourceDepot) }
    }

    /** Calls placed at set times in every replication, for a case checked by hand. */
    private val myPlacedCalls = mutableListOf<Pair<Double, LocationIfc>>()

    override fun initialize() {
        relocating = false
        for ((time, zone) in myPlacedCalls) activate(Call(zone).serve, timeUntilActivation = time)
    }

    /** Places a call in [zone] at time [time] of every replication, for a case checked by hand. */
    fun placeCall(time: Double, zone: LocationIfc) {
        require(model.isNotRunning) { "Calls are placed before the run." }
        myPlacedCalls.add(time to zone)
    }

    private fun relocateTo(empty: MovableResourceDepot) {
        if (relocating) return
        val other = depots.first { it !== empty }
        if (other.numAtDepotNow < 2) return
        relocating = true
        val relocator = Relocator(other, empty)
        activate(relocator.relocate)
    }

    /** The closest station to [loc] with an ambulance at it, else the closest station. */
    private fun stationFor(loc: LocationIfc): MovableResourceDepot {
        val byDistance = depots.sortedBy { it.location.distanceTo(loc) }
        return byDistance.firstOrNull { it.hasResource() } ?: byDistance.first()
    }

    private inner class Call(val zone: LocationIfc) : Entity() {
        val serve: KSLProcess = process(isDefaultProcess = true) {
            val placed = time
            val station = stationFor(zone)
            val allocation = take(station, requestLocation = zone)
            val ambulance = allocation.resource as MovableResource
            move(ambulance, zone)
            myResponseTime.value = time - placed
            delay(myOnScene)
            move(ambulance, station.location)
            returnTo(allocation, station)
        }
    }

    private inner class Relocator(val from: MovableResourceDepot, val to: MovableResourceDepot) : Entity() {
        val relocate: KSLProcess = process {
            val allocation = take(from, requestLocation = to.location)
            val ambulance = allocation.resource as MovableResource
            move(ambulance, to.location)
            returnTo(allocation, to)
            myRelocations.increment()
            relocating = false
        }
    }
}

fun main() {
    val m = Model("AmbulanceStations")
    AmbulanceStations(m)
    m.numberOfReplications = 20
    m.lengthOfReplication = 10000.0
    m.simulate()
    m.print()
}
