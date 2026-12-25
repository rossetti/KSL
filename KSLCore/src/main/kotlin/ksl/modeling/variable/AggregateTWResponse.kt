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

package ksl.modeling.variable

import ksl.observers.ModelElementObserver
import ksl.simulation.ModelElement
import kotlin.math.abs

/** An aggregate time-weighted response observes many other time-weighted response variables. Whenever any
 * variable that it observes changes, it is incremented by or decremented by the amount of the change.
 * Thus, the resulting response is the total (aggregate) of all the underlying observed responses
 * at any time.
 *
 * @param parent the parent model element
 * @param name the name of the aggregate response
 */
class AggregateTWResponse @JvmOverloads constructor(
    parent: ModelElement,
    name : String? = null
) : TWResponse(parent, name) {

    private val responses = mutableSetOf<TWResponse>()
    private val myObserver = ResponseObserver()

    /**
     * At the start of each replication, KSL's `beforeReplication` has
     * already reset every TWResponse (including this aggregate and
     * every observed source) to its `initialValue`.  But the
     * aggregate's `initialValue` is independent of its sources, so
     * the aggregate restarts at 0 (or its declared value) even when
     * sources start positive — and the first delta-tracking
     * observation on a source's decrement then takes the aggregate
     * negative, violating [TWResponse]'s `[0, ∞)` domain.
     *
     * This override re-syncs the aggregate's value to the sum of its
     * sources' current values during `initialize()`, or before that when
     * a source falls while another element initializes.  Assigning
     * `value = sum` fires this aggregate's own observers, so the same
     * re-sync propagates upward through any chain of
     * `AggregateTWResponse`s observing one another — order-independent
     * because the chain self-corrects via successive observer firings.
     */
    override fun initialize() {
        super.initialize()
        synchronize()
    }

    /** True from the reset before a replication until the value is first set to the sum of the sources. */
    private var myAwaitsSum = false

    override fun beforeReplication() {
        super.beforeReplication()
        myAwaitsSum = true
    }

    private fun synchronize() {
        myAwaitsSum = false
        if (responses.isEmpty()) return
        var sum = 0.0
        for (source in responses) sum += source.value
        if (sum != value) value = sum
    }

    private inner class ResponseObserver: ModelElementObserver(){
        override fun removedFromModel(modelElement: ModelElement) {
            // a source removed from the model leaves the sum; removal happens only between runs, so the next
            // initialize sets the sum from the sources that remain
            responses.remove(modelElement as TWResponse)
        }

        override fun update(modelElement: ModelElement) {
            // must be a TWResponse because only attached to TWResponse
            val response = modelElement as TWResponse
            val change = response.value - response.previousValue
            if (change >= 0.0){
                increment(change)
            } else if (myAwaitsSum && value + change < 0.0) {
                // a source fell before its starting value joined the sum: the sum of the sources includes both
                synchronize()
            } else {
                decrement(abs(change))
            }
        }
    }

    /** The response will be observed by the aggregate such that whenever the response
     * changes, the aggregate will be assigned the same value.
     *
     * @param response the response to observe
     */
    fun observe(response: TWResponseCIfc){
        if (response is TWResponse){
            observe(response)
        }
    }

    /** The response will be observed by the aggregate such that whenever the response
     * changes, the aggregate changes by the same amount. Observed while the model runs, the response's
     * current value joins the sum at once.
     *
     * @param response the response to observe
     */
    fun observe(response: TWResponse) = observe(response, adjustTotal = true)

    /**
     *  Observes [response]; with [adjustTotal] false the sum is left as it is, to be set from the sources at the
     *  next `initialize`, as when a pool restores its members before a replication's elements are initialized.
     */
    internal fun observe(response: TWResponse, adjustTotal: Boolean) {
        if(!responses.contains(response)){
            responses.add(response)
            response.attachModelElementObserver(myObserver)
            if (adjustTotal && model.isRunning && response.value > 0.0) increment(response.value)
        }
    }

    /**
     *  Causes all the responses to be observed
     */
    @Suppress("unused")
    fun observeAll(responses: Collection<TWResponse>){
        for(response in responses){
            observe(response)
        }
    }

    /** The response will stop being observed by the aggregate.
     *
     * @param response the response to stop observing
     */
    fun remove(response: TWResponse) = remove(response, adjustTotal = true)

    /** Stops observing [response]; with [adjustTotal] false the sum is left to the next `initialize`. */
    internal fun remove(response: TWResponse, adjustTotal: Boolean) {
        if (responses.contains(response)){
            responses.remove(response)
            response.detachModelElementObserver(myObserver)
            // between runs the next initialize sets the sum from the sources
            if (adjustTotal && model.isRunning && response.value > 0.0) decrement(minOf(response.value, value))
        }
    }

    /** The response will stop being observed by the aggregate.
     *
     * @param response the response to stop observing
     */
    fun remove(response: TWResponseCIfc){
        if (response is TWResponse){
            remove(response)
        }
    }

    /**
     *  Causes all the responses to stop being observed
     *  @param responses the responses to stop observing
     */
    @Suppress("unused")
    fun removeAll(responses: Collection<TWResponse>){
        for(response in responses){
            remove(response)
        }
    }
}