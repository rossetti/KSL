package ksl.modeling.station

import ksl.controls.ControlType
import ksl.controls.KSLControl
import ksl.modeling.variable.Counter
import ksl.modeling.variable.CounterCIfc
import ksl.modeling.variable.TWResponse
import ksl.modeling.variable.TWResponseCIfc
import ksl.modeling.variable.TWResponseFunction
import ksl.simulation.Model
import ksl.simulation.ModelElement

/**
 *  Notified when a station resource gains available units (for example, after a
 *  release, a capacity increase from a schedule, or a repair), so that a waiting
 *  queue can be served.
 */
fun interface UnitsAvailableListenerIfc {
    fun unitsAvailable(resource: StationResourceIfc)
}

/**
 *  The operational contract a station programs against for its resource: seizing,
 *  releasing, and a listener told when units become available. It adds these
 *  mutating operations to the read-only [SResourceCIfc].
 */
interface StationResourceIfc : SResourceCIfc {

    /** Seizes [amount] units. The caller must ensure availability first. */
    fun seize(amount: Int = 1)

    /** Releases [amount] units. */
    fun release(amount: Int = 1)

    /** Registers a listener notified when available units increase. */
    fun attachUnitsAvailableListener(listener: UnitsAvailableListenerIfc)
}

interface SResourceCIfc {
    /**
     * The initial capacity of the resource at time just prior to 0.0
     */
    var initialCapacity: Int

    /**
     * The capacity of the resource at time any time t
     */
    val capacity: Int

    /**
     * Counts how many times the resource has units become busy
     */
    val numTimesSeized: Int

    /**
     * Counts how many times the resource has units become idle
     */
    val numTimesReleased: Int

    /**
     *  Response information on number of busy units
     */
    val numBusyUnits: TWResponseCIfc

    /**
     *  Response information on resource utilization
     */
    val utilization: TWResponseCIfc

    /**
     *  Current number of available units
     */
    val numAvailableUnits: Int

    /**
     *  Indicates if resource has available units
     */
    val hasAvailableUnits: Boolean

    /** Checks if the resource is idle, has no units allocated
     */
    val isIdle: Boolean

    /** Checks to see if the resource is busy, has some units allocated
     */
    val isBusy: Boolean
}

/**
 * A SResource represents a simple resource that can have units become busy. A
 * resource is considered busy when it has 1 or more units seized. A resource is
 * considered idle when all available units are idle. A resource has an initial
 * capacity, which represents the units that can be allocated, and keeps it for
 * the whole run. It reports its number busy, its utilization and its seize count.
 *
 * The capacity of the resource represents the maximum number of units available
 * for use. For example, if the resource has capacity 3, it may have 2 units busy
 * and 1 unit available. A resource cannot have more units busy than the capacity.
 *
 * A resource whose capacity changes during a run (a schedule, or a decision lever)
 * is an [SResourceWithSchedule]; one that can fail is an [SResourceWithFailures].
 *
 * @author rossetti
 */
open class SResource(
    parent: ModelElement,
    capacity: Int = 1,
    name: String? = null
) : ModelElement(parent, name), StationResourceIfc {
    init {
        require(capacity >= 1) { "The initial capacity of the resource must be >= 1" }
    }

    private val myUnitsAvailableListeners = mutableListOf<UnitsAvailableListenerIfc>()

    override fun attachUnitsAvailableListener(listener: UnitsAvailableListenerIfc) {
        if (!myUnitsAvailableListeners.contains(listener)) {
            myUnitsAvailableListeners.add(listener)
        }
    }

    /** Tells the units-available listeners that units may have become available. */
    protected fun notifyUnitsAvailable() {
        for (listener in myUnitsAvailableListeners) {
            listener.unitsAvailable(this)
        }
    }

    /**
     * The initial capacity of the resource at time just prior to 0.0
     */
    @set:KSLControl(
        controlType = ControlType.INTEGER,
        lowerBound = 1.0
    )
    override var initialCapacity : Int = capacity
        set(value) {
            require(value >= 1) { "The initial capacity of the resource must be >= 1" }
            if (model.isRunning) {
                Model.logger.warn { "Changed the initial capacity of $name during replication ${model.currentReplicationNumber}." }
            }
            field = value
            // before a run the current capacity follows, so it is right from the first notice of the run
            if (model.isNotRunning) {
                myCapacity = value
            }
        }

    /**
     * The capacity of the resource at any time t; fixed during a run in this class.
     */
    protected var myCapacity = capacity

    override val capacity: Int
        get() = myCapacity

    override val numTimesSeized: Int
        get() = myNumTimesSeized

    override val numTimesReleased: Int
        get() = myNumTimesReleased

    /**
     * Counts how many times the resource has units become busy
     */
    private var myNumTimesSeized = 0

    /**
     * Counts how many times the resource has units become idle
     */
    private var myNumTimesReleased = 0

    private val mySeizeCounter = Counter(this, name = "${this.name}:SeizeCount")
    val seizeCounter: CounterCIfc
        get() = mySeizeCounter

    /** The number of busy units. */
    protected val myNumBusy = TWResponse(this, "${this.name}:NumBusy")
    override val numBusyUnits: TWResponseCIfc
        get() = myNumBusy

    private fun utilCapture(x: Double) : Double {
        // capacity can be 0 (off-shift, in a subclass); avoid division by zero
        return if (myCapacity <= 0) 0.0 else x / myCapacity
    }

    private val myUtil: TWResponseFunction = TWResponseFunction(this::utilCapture, myNumBusy, "${this.name}:Util")
    override val utilization: TWResponseCIfc
        get() = myUtil

    /**
     *  Recomputes the utilization from the number busy and the current capacity, after a capacity
     *  change. A capacity written back unchanged leaves the utilization's record untouched.
     */
    protected fun refreshUtilization() {
        val u = utilCapture(myNumBusy.value)
        if (u != myUtil.value) {
            myUtil.value = u
        }
    }

    override val numAvailableUnits: Int
        get() = (capacity - myNumBusy.value.toInt()).coerceAtLeast(0)

    override val hasAvailableUnits: Boolean
        get() = numAvailableUnits > 0

    /** Checks if the resource is idle, has no units allocated
     */
    override val isIdle: Boolean
        get() = myNumBusy.value == 0.0

    /** Checks to see if the resource is busy, has some units allocated
     */
    override val isBusy: Boolean
        get() = myNumBusy.value > 0.0

    override fun beforeReplication() {
        super.beforeReplication()
        myCapacity = initialCapacity
        myNumTimesReleased = 0
        myNumTimesSeized = 0
    }

    /**
     * Seizes amount units of the resource. If amt = 0, then an exception occurs. If
     * the resource has no units available, then an exception occurs. If the amt
     * is greater than the number available, then an exception occurs. Thus, users
     * must check for availability before calling this function.
     *
     * @param amount the amount to seize
     */
    override fun seize(amount: Int) {
        require(amount > 0) { "The seize amount must be > 0" }
        require(amount <= numAvailableUnits) { "Attempted to seize more than amount available ($numAvailableUnits) " }
        myNumBusy.increment(amount.toDouble())
        myNumTimesSeized++
        mySeizeCounter.increment()
        resourceStateChanged()
    }

    /**
     *  Release the [amount] of the resource. The amount to release must be 1 or more and less than
     *  or equal to the current number of busy resource units.
     */
    override fun release(amount: Int) {
        require(amount > 0) { "The release amount must be > 0" }
        require(amount <= myNumBusy.value.toInt()) { "Attempted to release more units than were busy (${myNumBusy.value}" }
        myNumBusy.decrement(amount.toDouble())
        myNumTimesReleased++
        serviceCompleted()
        resourceStateChanged()
        // Notify any waiting consumers (e.g., SeizeStations sharing this resource)
        // that units are newly available. SingleQStation's listener serves its own
        // queue here; it is also notified but is a safe no-op when its queue is empty.
        notifyUnitsAvailable()
    }

    /**
     *  Called after every change to the number busy (and, in a subclass, to the capacity
     *  or the failed state), so that a subclass can bring its clocks and state
     *  indicators up to date. The default does nothing.
     */
    protected open fun resourceStateChanged() {}

    /**
     *  Called once for each release, before [resourceStateChanged]: a completed service.
     *  The default does nothing.
     */
    protected open fun serviceCompleted() {}

    override fun toString(): String {
        val sb = StringBuilder()
        sb.appendLine("Resource: $name Capacity = $capacity \t Available = $numAvailableUnits \t Busy = ${myNumBusy.value}")
        return sb.toString()
    }

}
