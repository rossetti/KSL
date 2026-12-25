/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2024  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.animation.emitters.station

import ksl.animation.AnimationEvent
import ksl.modeling.station.ResourceFailureListenerIfc
import ksl.modeling.station.SResource
import ksl.modeling.station.SResourceWithFailures
import ksl.modeling.station.SResourceWithSchedule
import ksl.modeling.station.StationResourceIfc
import ksl.observers.ModelElementObserver
import ksl.simulation.ModelElement

/**
 * Emits an [AnimationEvent.ResourceStateChanged] whenever the station-package [SResource]
 * changes state. This is the station counterpart to [ksl.animation.emitters.ResourceAnimationEmitter]:
 * `SResource` is a different type that does not fire `AllocationListenerIfc`, so it needs its own
 * emitter.
 *
 * It observes the responses whose changes are the resource's state changes, as listed by
 * `observedResponses`: the busy count (seize and release), and, as the resource has them, its
 * capacity (a schedule or a capacity change) and its failed state (failure and repair). One
 * change can notify several of them at the same instant; an event that would repeat, at the
 * same time, the one just emitted is not emitted again.
 *
 * ```kotlin
 * val emitter = SResourceAnimationEmitter(resource)
 * SResourceAnimationEmitter.observedResponses(resource).forEach { it.attachModelElementObserver(emitter) }
 * ```
 *
 * The reported state is the one `stateOf` gives; busy units are the units in service, which can
 * exceed the capacity after it is lowered.
 * The resource is unchanged.
 *
 * @param resource the station resource to animate
 */
class SResourceAnimationEmitter(private val resource: SResource) : ModelElementObserver(), ResourceFailureListenerIfc {

    /** Fired when an observed response changes. */
    override fun update(modelElement: ModelElement) {
        emitState()
    }

    /** Fired when the resource fails, for an emitter also registered as a failure listener. */
    override fun resourceFailed(resource: StationResourceIfc) {
        emitState()
    }

    /** The last event emitted, so that a repeat of it at the same instant is not emitted. */
    private var myLastEvent: AnimationEvent.ResourceStateChanged? = null

    private fun emitState() {
        val sink = resource.model.animationSink
        if (sink.isActive) {
            val busyUnits = resource.numBusyUnits.value.toInt()
            val event = AnimationEvent.ResourceStateChanged(resource.time, resource.name, stateOf(resource), busyUnits, resource.capacity)
            if (event != myLastEvent) {
                myLastEvent = event
                sink.emit(event)
            }
        }
    }

    companion object {

        /**
         * The responses of [resource] whose changes are its state changes: its busy count, and
         * its capacity and failed state when it has them.
         */
        fun observedResponses(resource: SResource): List<ModelElement> = buildList {
            add(resource.numBusyUnits as ModelElement)
            if (resource is SResourceWithSchedule) add(resource.capacityResponse as ModelElement)
            if (resource is SResourceWithFailures) add(resource.failedStateProportion as ModelElement)
        }

        /**
         * The animation state of a station resource: "Failed" while a resource that can fail is
         * down, otherwise "Busy" with a unit in service, "Inactive" off shift (a capacity of 0
         * with nothing in service), and "Idle" otherwise.
         */
        fun stateOf(resource: SResource): String = when {
            resource is SResourceWithFailures && resource.isFailed -> "Failed"
            resource.isBusy -> "Busy"
            resource is SResourceWithSchedule && resource.isInactive -> "Inactive"
            else -> "Idle"
        }
    }
}
