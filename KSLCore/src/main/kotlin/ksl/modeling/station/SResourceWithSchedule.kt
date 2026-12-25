package ksl.modeling.station

import ksl.modeling.entity.CapacityChangeListenerIfc
import ksl.modeling.entity.CapacitySchedule
import ksl.modeling.variable.TWResponse
import ksl.modeling.variable.TWResponseCIfc
import ksl.simulation.ModelElement

/**
 *  The read-only view of a station resource whose capacity can change during a run.
 */
interface SResourceWithScheduleCIfc : SResourceCIfc {

    /**
     *  Time-weighted response of the resource's capacity (which may vary over time
     *  under a capacity schedule).
     */
    val capacityResponse: TWResponseCIfc

    /** Time-weighted 0/1 indicator of the idle state (on shift, not busy, not failed). */
    val idleStateProportion: TWResponseCIfc

    /** Time-weighted 0/1 indicator of the busy state (at least one unit working). */
    val busyStateProportion: TWResponseCIfc

    /** Time-weighted 0/1 indicator of the inactive state (off shift, capacity 0, not busy or failed). */
    val inactiveStateProportion: TWResponseCIfc
}

/**
 *  A station resource whose capacity can change during a run: set directly with
 *  [changeCapacity] (for example, by a decision lever) or driven by a
 *  [CapacitySchedule] through [useSchedule]. A capacity of 0 is allowed, for time
 *  off shift. Decreases use IGNORE-rule semantics: units in service are not
 *  interrupted, and the decrease takes effect as they are released.
 *
 *  Besides the simple resource's responses it reports its `Capacity` and a partition
 *  of its time into the idle, busy and inactive states (inactive: off shift with
 *  nothing in service). A unit finishing past the end of a shift counts as busy.
 *
 *  A station uses it when it is passed as the station's resource.
 *
 *  @param parent the model element serving as this element's parent
 *  @param capacity the initial capacity; must be at least 1
 *  @param name the name of the resource
 */
open class SResourceWithSchedule(
    parent: ModelElement,
    capacity: Int = 1,
    name: String? = null
) : SResource(parent, capacity, name), SResourceWithScheduleCIfc {

    private val myCapacityTW = TWResponse(this, "${this.name}:Capacity", initialValue = initialCapacity.toDouble())
    override val capacityResponse: TWResponseCIfc
        get() = myCapacityTW

    private val myIdleState = TWResponse(this, "${this.name}:IdleState", initialValue = 1.0)
    override val idleStateProportion: TWResponseCIfc
        get() = myIdleState

    private val myBusyState = TWResponse(this, "${this.name}:BusyState")
    override val busyStateProportion: TWResponseCIfc
        get() = myBusyState

    private val myInactiveState = TWResponse(this, "${this.name}:InactiveState")
    override val inactiveStateProportion: TWResponseCIfc
        get() = myInactiveState

    /** True when nothing is in service and the capacity is 0: off shift. */
    val isInactive: Boolean
        get() = isIdle && myCapacity == 0 && !isDown

    /**
     *  True while the resource is down, which takes precedence over every other state.
     *  Always false here; a resource that can fail overrides it.
     */
    protected open val isDown: Boolean
        get() = false

    private var myCapacitySchedule: CapacitySchedule? = null

    private val myCapacityChangeListener = object : CapacityChangeListenerIfc {
        override fun scheduleStarted(schedule: CapacitySchedule) {}
        override fun scheduleEnded(schedule: CapacitySchedule) {}
        override fun capacityChange(item: CapacitySchedule.CapacityItem) {
            changeCapacity(item.capacity)
        }
    }

    /** Drives this resource's capacity from a [CapacitySchedule] (IGNORE-rule semantics). */
    fun useSchedule(schedule: CapacitySchedule) {
        require(model.isNotRunning) { "The model must not be running when assigning a capacity schedule." }
        myCapacitySchedule?.deleteCapacityChangeListener(myCapacityChangeListener)
        myCapacitySchedule = schedule
        schedule.addCapacityChangeListener(myCapacityChangeListener)
    }

    /**
     *  Sets the current capacity to [value], which may be 0 (off shift). An increase that
     *  creates newly available units notifies the availability listeners so a waiting
     *  queue can be served. A decrease takes effect as busy units are released
     *  (IGNORE-rule semantics): in-service units are not interrupted.
     */
    fun changeCapacity(value: Int) {
        require(value >= 0) { "The capacity must be >= 0" }
        val increased = value > myCapacity
        myCapacity = value
        myCapacityTW.value = value.toDouble()
        refreshUtilization()
        if (increased) {
            notifyUnitsAvailable()
        }
        resourceStateChanged()
    }

    /**
     *  Recomputes the partition of the resource's state into exactly one of
     *  {down, busy, inactive, idle}. Precedence: down > busy > inactive > idle,
     *  so a unit finishing past shift end counts as busy, and inactive is only
     *  off-shift with nothing in service. Called after every change to the number
     *  busy, the capacity, or (in a subclass) the failed state.
     */
    protected open fun updateStateIndicators() {
        val down = isDown
        val busy = !down && myNumBusy.value > 0.0
        val inactive = !down && !busy && myCapacity == 0
        val idle = !down && !busy && !inactive
        myBusyState.value = if (busy) 1.0 else 0.0
        myInactiveState.value = if (inactive) 1.0 else 0.0
        myIdleState.value = if (idle) 1.0 else 0.0
    }

    override fun resourceStateChanged() {
        updateStateIndicators()
    }

    override fun initialize() {
        super.initialize()
        // the current capacity: another element may have changed it as the replication was initialized
        myCapacityTW.value = myCapacity.toDouble()
        updateStateIndicators()
    }
}
