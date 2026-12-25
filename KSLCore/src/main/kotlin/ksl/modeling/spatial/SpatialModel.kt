/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.modeling.spatial

import ksl.utilities.GetValueIfc
import ksl.utilities.observers.Observable
import ksl.utilities.random.rvariable.ConstantRV

private var countSpatialModel: Int = 0

abstract class SpatialModel() : Observable<SpatialElementIfc>() {
    protected var locationCount : Int = 0
    var countElements: Int = 0
        internal set

    enum class Status {
        NONE, ADDED_ELEMENT, UPDATED_LOCATION, REMOVED_ELEMENT, TRANSFERRED_ELEMENT,  TRANSFERRED, CELL_CHANGED
    }

    var status: Status = Status.NONE
        protected set
    val id: Int = ++countSpatialModel
    var name: String = makeName()
    private fun makeName(str: String? = null): String {
        return if (str == null) {
            // no name is being passed, construct a default name
            var s = this::class.simpleName!!
            val k = s.lastIndexOf(".")
            if (k != -1) {
                s = s.substring(k + 1)
            }
            s + "_" + id
        } else {
            str
        }
    }

    /**
     * The default velocity for elements that move within the spatial model
     */
    var defaultVelocity: GetValueIfc = ConstantRV.ONE

    /**
     *  The default initial location.
     */
    abstract var defaultLocation: LocationIfc

    protected val myElements: MutableList<SpatialElement> = mutableListOf()
    val elements: List<SpatialElementIfc>
        get() = myElements

    /**
     * The named locations this spatial model exposes for animation/placement. Empty by default; a
     * model that maintains a *bounded* set of named locations (e.g. [ksl.modeling.spatial.DistancesModel])
     * overrides this so those locations are discoverable by the animation inventory before a run. Deliberately
     * not backed by a registry of every constructed [AbstractLocation] — models may create many transient
     * locations at run time, and retaining them all would leak.
     */
    open val namedLocations: List<LocationIfc>
        get() = emptyList()

    /**
     * The location with this name, or null. By default a search of [namedLocations]; a model with its
     * own way of naming places (a guide-path network's station aliases) answers for itself.
     */
    open fun location(name: String): LocationIfc? = namedLocations.firstOrNull { it.name == name }

    /**
     * The location with this name.
     *
     * @throws IllegalArgumentException when this model has no location by that name
     */
    open fun requireLocation(name: String): LocationIfc = location(name)
        ?: throw IllegalArgumentException(
            "Spatial model (${this.name}) has no location named ($name). Named locations: " +
                    namedLocations.joinToString { it.name }.ifEmpty { "none; this model does not name its locations" }
        )

    /**
     *  Causes the element to be tracked, held, by the spatial model. The user
     *  is responsible for maintaining this list
     */
    open fun track(element: SpatialElement) {
        require(isValid(element)){"The element, ${element.spatialName} is not valid for spatial model ${this.name}"}
        if (myElements.contains(element)){
            return
        }
        element.isTracked = true
        myElements.add(element)
        status = Status.ADDED_ELEMENT
        notifyObservers(element)
    }

    open fun stopTracking(element: SpatialElement){
        if (!isValid(element)){
            return
        }
        if (myElements.remove(element)){
            element.isTracked = false
            status = Status.REMOVED_ELEMENT
            notifyObservers(element)
        }
    }

    fun stopAllTracking(){
        val list = ArrayList(myElements)
        for(e in list){
            stopTracking(e)
        }
        myElements.clear()
    }

    /**
     * Subclasses can override this method to provide specific behavior
     * when the [element] has updated it location. Observers of the spatial
     * model are notified (automatically) after this function is called.
     */
    protected open fun updatedElementLocation(element: SpatialElementIfc) {
    }

    /** Called when [element] is put back to a location before a replication; its observers are told of it later. */
    internal open fun elementPutBack(element: SpatialElementIfc) {
    }

    internal fun updatedElement(element: SpatialElementIfc) {
        updatedElementLocation(element)
        status = Status.UPDATED_LOCATION
        notifyObservers(element)
    }

    /**
     * Checks if the spatial model contains the supplied [element]. True indicates
     * that the element is within the spatial model. If the element has already
     * been added to this spatial model then this method should return true
     *
     */
    fun isTracking(element: SpatialElementIfc): Boolean {
        return myElements.contains(element)
    }

//TODO once associated with a spatial model an element cannot be unassociated
// this is due to the problem of remembering the initial spatial model
// and how to return the element to its initial spatial model if a transfer occurred
// need to deal with tracking, etc.

//    /**
//     *  The [element] is transferred to the spatial model [newSpatialModel] and located
//     *  at the new location [newLocation].  The transferring element must be contained within
//     *  this spatial model.  A new element is created within the supplied spatial model
//     *  that has the same name and the same observers. The new element is returned. The observers
//     *  of this spatial model are notified that the element was transferred.  The transferring [element]
//     *  will no longer be managed by this spatial model and should not be used.
//     *
//     *  @return the new spatial element at the new location within the different spatial model.
//     */
//    open fun transferSpatialElement(
//        element: SpatialElement,
//        newSpatialModel: SpatialModel,
//        newLocation: LocationIfc
//    ): SpatialElementIfc {
//        require(contains(element)) { "The transferring element ${element.name} does not belong to the spatial model ${this.name} " }
//        require(newSpatialModel.isValid(newLocation)) { "The location ${newLocation.name} is not valid for spatial model ${newSpatialModel.name}" }
//        myElements.remove(element)
//        status = Status.TRANSFERRED_ELEMENT
//        notifyObservers(element)
//        element.status = Status.TRANSFERRED
//        return SpatialElement(newSpatialModel, newLocation, element.name, element.observableComponent)
//    }

    /**
     * @return true if [location] is associated with this spatial model
     */
    fun isValid(location: LocationIfc): Boolean {
        return this == location.spatialModel
    }

    /**
     * @return true if [element] is associated with this spatial model
     */
    fun isValid(element: SpatialElementIfc): Boolean {
        return isValid(element.currentLocation) && element.spatialModel == this
    }

    /**
     * Computes the distance between [fromElement] and [toElement] based on
     * the spatial model's distance metric
     * @return the distance between the two elements
     */
    fun distance(fromElement: SpatialElementIfc, toElement: SpatialElementIfc): Double {
        require(isValid(fromElement)) { "The element ${fromElement.spatialName} is not a valid element for the spatial model ${this.name}" }
        require(isValid(toElement)) { "The element ${fromElement.spatialName} is not a valid element for the spatial model ${this.name}" }
        return distance(fromElement.currentLocation, toElement.currentLocation)
    }

    /**
     * Returns true if [firstElement] is the same as [secondElement]
     * within the underlying spatial model. This is not object reference
     * equality, but rather whether the elements within the underlying
     * spatial model can be considered spatially (equivalent) according to the model.
     * This may or may not imply that the distance between the elements is zero.
     * No assumptions about distance are implied by true.
     *
     * Requirement: The elements must be valid within the spatial model.
     */
    fun compareLocations(firstElement: SpatialElementIfc, secondElement: SpatialElementIfc): Boolean {
        require(isValid(firstElement)) { "The element ${firstElement.spatialName} is not a valid element for the spatial model ${this.name}" }
        require(isValid(secondElement)) { "The element ${firstElement.spatialName} is not a valid element for the spatial model ${this.name}" }
        return compareLocations(firstElement.currentLocation, secondElement.currentLocation)
    }

    /**
     * Computes the distance between [fromLocation] and [toLocation] based on
     * the spatial model's distance metric
     * @return the distance between the two locations
     */
    abstract fun distance(fromLocation: LocationIfc, toLocation: LocationIfc): Double

    /**
     * Returns true if [firstLocation] is the same as [secondLocation]
     * within the underlying spatial model. This is not object reference
     * equality, but rather whether the locations within the underlying
     * spatial model can be considered spatially (equivalent) according to the model.
     * This may or may not imply that the distance between the locations is zero.
     * No assumptions about distance are implied by true.
     *
     * Requirement: The locations must be valid within the spatial model.
     */
    abstract fun compareLocations(firstLocation: LocationIfc, secondLocation: LocationIfc): Boolean

    /**
     *  Where [fraction] of the way from [fromLocation] to [toLocation] is, or **null when this
     *  spatial model cannot say**.
     *
     *  Null is a supported answer and the default one. A plane knows where a third of the way
     *  between two points is; a table of pairwise distances does not, and neither does a network
     *  whose places are junctions rather than coordinates. Returning null is how such a model says
     *  so, and machinery that interpolates -- [InterpolatedMovement] -- then makes a journey a
     *  single step: the vehicle waits out the whole leg and arrives, which is what a free-path move
     *  has always done.
     *
     *  A model that overrides this must return a location valid within itself, and must satisfy
     *  `interpolate(a, b, 0.0) == a` and `interpolate(a, b, 1.0) == b` by its own
     *  [compareLocations].
     *
     *  @param fraction between 0.0 and 1.0
     */
    open fun interpolate(
        fromLocation: LocationIfc,
        toLocation: LocationIfc,
        fraction: Double
    ): LocationIfc? = null

    /**
     *  The locations a move from [fromLocation] to [toLocation] passes through, in order, with the
     *  travel distance from [fromLocation] to each; the two ends are not included. Empty, the default,
     *  when the model moves in a straight line.
     *
     *  It is used for drawing a move: an animation trace records these points so a player draws the
     *  move along them instead of along the straight line between its ends. It does not change the
     *  travel time, which comes from [distance].
     *
     *  @return the waypoints paired with their distance from [fromLocation]
     */
    open fun pathWaypoints(
        fromLocation: LocationIfc,
        toLocation: LocationIfc
    ): List<Pair<LocationIfc, Double>> = emptyList()

    /** Represents a location within this spatial model.
     *
     * @param aName the name of the location, will be assigned based on ID_id if null
     */
    abstract inner class AbstractLocation(aName: String? = null) : LocationIfc {
        final override var label: String? = null
        final override val id: Int = ++locationCount
        override val name: String = aName ?: "ID_$id"

        /**
         * True for a point placed part way along a leg, where a moving vehicle stood when it was asked: not a
         * location the model declared, so an animation event that says where a move ended does not name it.
         */
        internal var isPartWayAlongALeg: Boolean = false

    }
}

/** True for a point placed part way along a leg of a move, which is not a location the model declared. */
internal val LocationIfc.isPartWayAlongALeg: Boolean
    get() = (this as? SpatialModel.AbstractLocation)?.isPartWayAlongALeg == true

/**
 * The name an animation event gives this location as where a move ended: null for a point part way along a leg,
 * and for its spatial model's default location, which is a starting place rather than one a player can draw.
 */
internal val LocationIfc.animationName: String?
    get() = if (isPartWayAlongALeg || this === spatialModel.defaultLocation) null else name

/** The name an animation event gives this location as where a move began: null for a point part way along a leg. */
internal val LocationIfc.animationStartName: String?
    get() = if (isPartWayAlongALeg) null else name

/** Marks [point] as part way along the leg from [from] to [to], unless it is one of the leg's own ends. */
internal fun markPartWay(point: LocationIfc, from: LocationIfc, to: LocationIfc) {
    if (point !== from && point !== to) (point as? SpatialModel.AbstractLocation)?.isPartWayAlongALeg = true
}