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

import ksl.controls.ControlType
import ksl.controls.KSLControl
import ksl.modeling.entity.Resource
import ksl.modeling.entity.ResourceDepot
import ksl.modeling.entity.ResourcePoolAllocation
import ksl.modeling.entity.ResourceSelectionRuleIfc
import ksl.modeling.variable.Response
import ksl.modeling.variable.ResponseCIfc
import ksl.simulation.ModelElement

/**
 *  A scooter: a resource of capacity 1. Which hub it is docked at is the depot whose pool it is in; while it is
 *  ridden it stays in the pool of the depot it was taken from until it is returned to another one.
 *
 *  Its own statistics (busy time, utilization, seizes and failures) are not measures of the program, and a fleet
 *  would add several rows per scooter, so they are kept off the reports.
 *
 *  @param index the scooter's place in the fleet, from 0; a take gets the lowest-indexed scooter at the hub
 */
class Scooter(parent: ModelElement, val index: Int, name: String) : Resource(parent, name, capacity = 1) {
    init {
        defaultReportingOption = false
    }
}

/**
 *  Takes the free scooter with the lowest index among those at the hub, so that, whatever order the scooters came
 *  back in, the same scooter is taken as when all the scooters were in one list in the order of the fleet. Each
 *  scooter draws its failures from its own stream, so the choice decides which stream a ride uses.
 */
object LowestIndexFirst : ResourceSelectionRuleIfc {
    override fun selectResources(amountNeeded: Int, list: List<Resource>): MutableList<Resource> {
        val free = list.filter { it is Scooter && !it.isFailed && it.numAvailableUnits >= 1 }
            .sortedBy { (it as Scooter).index }
        return if (free.size >= amountNeeded) free.take(amountNeeded).toMutableList() else mutableListOf()
    }
}

/**
 *  A docking station: a hub's docks, which are a resource depot with one space per dock, and the hub's morning
 *  placement. A rider takes a scooter from the station's depot and returns it to the depot of the hub where the
 *  ride ends; the depot keeps the count of scooters docked, the queue of students waiting for a scooter, and the
 *  queue of riders waiting for a free dock, served first come, first served.
 *
 *  The station owns its two parameters, its docks (the depot's spaces) and its morning placement. They start at the
 *  values given when it is built and are controls, so an experiment can change them between runs without building
 *  the model again. The docks' control is the depot's `spaces`.
 *
 *  @param hubId the hub's index, from 0
 *  @param initialDocks the number of docks it is built with
 *  @param initialPlacement the scooters placed here each morning it is built with
 *  @param dayLength the length of the operating day, over which the fewest and most docked are recorded
 */
class DockStation(
    parent: ModelElement,
    val hubId: Int,
    initialDocks: Int,
    initialPlacement: Int,
    private val dayLength: Double,
    name: String
) : ModelElement(parent, name) {

    /** The hub's docks: one space per dock, holding the scooters docked here. */
    val depot: ResourceDepot = ResourceDepot(this, initialDocks, name = "${this.name}:Docks")

    /** The number of docks: the depot's spaces. Set between runs. */
    var docks: Int
        get() = depot.spaces
        set(value) {
            depot.spaces = value
        }

    /** Told after each change of the placement, so that the model places its fleet again. */
    internal var onPlacementChanged: (() -> Unit)? = null

    /** The scooters placed here each morning. */
    @set:KSLControl(controlType = ControlType.INTEGER, lowerBound = 0.0)
    var placement: Int = initialPlacement
        set(value) {
            require(value >= 0) { "A placement cannot be negative." }
            require(model.isNotRunning) { "The placement at $name cannot change while the model runs." }
            field = value
            onPlacementChanged?.invoke()
        }

    private val myDayMin = Response(this, "${this.name}:MinDockedDuringDay")
    private val myDayMax = Response(this, "${this.name}:MaxDockedDuringDay")

    /** The fewest scooters docked here at any time during the operating day, one value per day. */
    val minDockedDuringDay: ResponseCIfc
        get() = myDayMin

    /** The most scooters docked here at any time during the operating day, one value per day. */
    val maxDockedDuringDay: ResponseCIfc
        get() = myDayMax

    private var runningMin = initialPlacement
    private var runningMax = initialPlacement

    /** Called after every change in the count; the rebalancing crew watches it for urgent jobs. */
    internal var onCountChanged: ((DockStation) -> Unit)? = null

    init {
        depot.defaultTakeRule = LowestIndexFirst
        depot.addAtDepotChangeListener { countChanged() }
    }

    override fun beforeExperiment() {
        super.beforeExperiment()
        require(placement <= docks) { "$name: a station cannot start with more scooters than docks." }
    }

    override fun initialize() {
        super.initialize()
        runningMin = placement
        runningMax = placement
    }

    /**
     *  The scooters docked here when the last replication ended. The depot's own counts are those of the
     *  declared placement again once the run is over, so a test reads the day's final state here.
     */
    var countAtEnd: Int = initialPlacement
        private set

    override fun replicationEnded() {
        super.replicationEnded()
        countAtEnd = count
    }

    /** The scooters docked here now, failed ones included. */
    val count: Int
        get() = depot.numAtDepotNow

    /** True if a scooter is docked here and free to take. */
    fun hasScooter(): Boolean = depot.hasResource()

    /** True if a dock is free and no rider is waiting for one. */
    fun hasFreeDock(): Boolean = depot.hasFreeSpace()

    private fun countChanged() {
        if (time <= dayLength) {
            runningMin = minOf(runningMin, count)
            runningMax = maxOf(runningMax, count)
        }
        onCountChanged?.invoke(this)
    }

    /** Records the day's fewest and most docked; called once, at the end of the operating day. */
    internal fun recordDayExtremes() {
        myDayMin.value = runningMin.toDouble()
        myDayMax.value = runningMax.toDouble()
    }
}

/** The scooter a rider holds. */
val ResourcePoolAllocation.scooter: Scooter
    get() = allocations.first().resource as Scooter
