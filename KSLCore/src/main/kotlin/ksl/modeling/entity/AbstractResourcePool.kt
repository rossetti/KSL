package ksl.modeling.entity

import ksl.modeling.variable.AggregateTWResponse
import ksl.modeling.variable.Response
import ksl.modeling.variable.ResponseCIfc
import ksl.modeling.variable.TWResponseCIfc
import ksl.simulation.ModelElement

/**
 *  An abstract base class that represents a pool of resources (or subclasses of Resource).
 */
abstract class AbstractResourcePool<T: Resource>(
    parent: ModelElement,
    name: String? = null
) : ModelElement(parent, name), ResourceIfc {

    /**
     *  Tracks which queues have requests targeting the resource pool.
     *  Called internally in RequestQ.registerResources() and RequestQ.unregisterResources()
     */
    internal val myQueueSet = mutableListOf<RequestQ>() //TODO

    /**
     *  The resources that the resource pool contains
     */
    protected val myResources: MutableList<T> = mutableListOf()

    /** True when [resource] is a member of this pool. */
    fun isMember(resource: Resource): Boolean = myResources.any { it === resource }

    /**
     *  Takes [resource] out of the pool: its list, its aggregates, and the kind's own bookkeeping
     *  ([memberLeft]). Does nothing for a non-member. A resource removed from the model calls this for each of
     *  its pools; a pool emptied that way refuses to initialize, as one built empty does.
     */
    internal fun leave(resource: T) {
        if (!myResources.removeIf { it === resource }) return
        myNumBusy.remove(resource.numBusyUnits)
        myNumActiveUnits.remove(resource.numActiveUnits)
        memberLeft(resource)
    }

    /** Called when [resource] has left this pool, for each kind of pool to drop its own references to it. */
    protected open fun memberLeft(resource: T) {}

    /** A pool removed from the model leaves its members, so that none still names it. */
    override fun removedFromModel() {
        for (r in myResources.toList()) leave(r)
    }

    /**
     *  Registers [queue] on every member, so that units freed on a member are offered to the requests waiting
     *  in it. Called by a seize of this pool; members cannot be added once the model is running, so the
     *  members at the time of the seize are all of them.
     */
    internal fun registerQueueOnMembers(queue: RequestQ) {
        for (r in myResources) {
            r.registerCapacityChangeQueue(queue)
        }
    }

    protected val myNumBusy: AggregateTWResponse = AggregateTWResponse(this, "${this.name}:NumBusy")
    val numBusyUnits: TWResponseCIfc
        get() = myNumBusy
    /** The members' active units, summed; hidden by default, as a resource's `NumActiveUnits` is. */
    protected val myNumActiveUnits: AggregateTWResponse =
        AggregateTWResponse(this, "${this.name}:NumActiveUnits").apply { defaultReportingOption = false }

    /** The total active units of the members over time. Its time average is what [fractionBusyUnits] divides by. */
    val numActiveUnits: TWResponseCIfc
        get() = myNumActiveUnits

    protected val myFractionBusy: Response = Response(this, name = "${this.name}:FractionBusy")

    /**
     *  The time-averaged busy units over the time-averaged active units of the members, as a resource's
     *  `ScheduledUtil` is; recorded for each replication in which the pool had active units.
     */
    val fractionBusyUnits: ResponseCIfc
        get() = myFractionBusy
    val resources: List<ResourceCIfc>
        get() = myResources

    /**
     *  The pool is considered in active if all of its associated resources
     *  are inactive
     */
    override val isInactive: Boolean
        get() {
            for (r in myResources) {
                if (!r.isInactive) {
                    return false
                }
            }
            return true
        }

    override val numAvailableUnits: Int
        get() {
            var sum = 0
            for (r in myResources) {
                if (r.numAvailableUnits == Integer.MAX_VALUE) {
                    return Integer.MAX_VALUE
                }
                if (sum > Integer.MAX_VALUE - r.numAvailableUnits) {
                    return Integer.MAX_VALUE
                }
                sum = sum + r.numAvailableUnits
            }
            return sum
        }

    /**
     *  If a(t) is greater than zero
     */
    override val hasAvailableUnits: Boolean
        get() = numAvailableUnits > 0

    override val capacity: Int
        get() {
            var sum = 0
            for (r in myResources) {
                if (r.capacity == Integer.MAX_VALUE) {
                    return Integer.MAX_VALUE
                }
                if (sum > Integer.MAX_VALUE - r.capacity) {
                    return Integer.MAX_VALUE
                }
                sum = sum + r.capacity
            }
            return sum
        }
    override val numBusy: Int
        get() {
            var sum = 0
            for (r in myResources) {
                sum = sum + r.numBusy
            }
            return sum
        }
    val fractionBusy: Double
        get() {
            return if (capacity == 0) {
                0.0
            } else {
                numBusy.toDouble() / capacity.toDouble()
            }
        }

    /**
     *  Adds a resource to the pool. The model must not be running when adding a resource.
     *  @param resource the resource to add
     */
    open fun addResource(resource: T) {
        require(model.isNotRunning) { "The model must not be running when adding a resource to pool (${this.name}" }
        // prevent duplicates in the resources
        if (myResources.contains(resource)) {
            return
        }
        myResources.add(resource)
        myNumBusy.observe(resource.numBusyUnits)
        myNumActiveUnits.observe(resource.numActiveUnits)
        //TODO consider aggregate state collection
    }

    /**
     * @return returns a list of idle resources. It may be empty.
     */
    @Suppress("unused")
    fun findIdleResources(): List<T> {
        return findIdleResources(myResources)
    }

    /**
     * @return returns a list of resources that have available capacity. It may be empty.
     */
    fun findAvailableResources(): List<T> {
        return findAvailableResources(myResources)
    }

    override fun replicationEnded() {
        val avgBusy = myNumBusy.withinReplicationStatistic.weightedAverage
        val avgActive = myNumActiveUnits.withinReplicationStatistic.weightedAverage
        if (avgActive > 0.0) {
            myFractionBusy.value = avgBusy / avgActive
        }
    }

    override fun toString(): String {
        return "$name: c(t) = $capacity b(t) = $numBusy a(t) = $numAvailableUnits"
    }
}