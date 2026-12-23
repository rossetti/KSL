package ksl.modeling.entity

import ksl.modeling.variable.AggregateTWResponse
import ksl.modeling.variable.Response
import ksl.modeling.variable.ResponseCIfc
import ksl.modeling.variable.TWResponse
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
     *  The queues recorded for this pool: every queue a seize of the pool has waited in, and a pool's own queue.
     *  Each is registered on every member, and on a resource when it joins, so that units freed on a member reach
     *  the requests waiting for the pool. Never cleared, as a resource's registered queues are not: a request is
     *  offered a resource only while the resource is a member of the pool it asked for.
     */
    internal val myQueues: MutableSet<RequestQ> = linkedSetOf()

    /**
     *  The resources that the resource pool contains
     */
    protected val myResources: MutableList<T> = mutableListOf()

    /**
     *  The members declared while the model is not running (by `addResource`, `removeResource` and the removal of
     *  a resource from the model). Each replication, and the end of each run, restores the current members to these.
     */
    private val myInitialResources: MutableList<T> = mutableListOf()

    /** True when [resource] is a member of this pool. */
    fun isMember(resource: Resource): Boolean = myResources.any { it === resource }

    /** True when [resource] is one of the members declared before the run, which each replication starts from. */
    fun isInitialMember(resource: Resource): Boolean = myInitialResources.any { it === resource }

    /** The members declared before the run, in their order; each replication starts from them. */
    val initialResources: List<ResourceCIfc>
        get() = myInitialResources

    /**
     *  True for a pool that may have no members: it initializes empty, and its last member may be removed. False
     *  for an ordinary pool, which must have a member to initialize.
     */
    protected open val mayBeEmpty: Boolean
        get() = false

    /**
     *  Puts [resource] in the pool: its list, its aggregates, the pool's recorded queues, and the kind's own
     *  bookkeeping ([memberJoined]). Does nothing for a member. Offers nothing: the caller offers once the whole
     *  move is made, so that no offer sees a resource half moved. With [adjustTotals] false the aggregates' sums are
     *  left to their next `initialize`, as the restore before a replication needs.
     */
    internal fun join(resource: T, adjustTotals: Boolean = true) {
        if (isMember(resource)) return
        myResources.add(resource)
        (resource.numBusyUnits as? TWResponse)?.let { myNumBusy.observe(it, adjustTotals) }
        (resource.numActiveUnits as? TWResponse)?.let { myNumActiveUnits.observe(it, adjustTotals) }
        for (q in myQueues) resource.registerCapacityChangeQueue(q)
        memberJoined(resource)
    }

    /** Called when [resource] has joined this pool, for each kind of pool to add its own references to it. */
    protected open fun memberJoined(resource: T) {}

    /**
     *  Takes [resource] out of the pool: its list, its aggregates, and the kind's own bookkeeping
     *  ([memberLeft]). Does nothing for a non-member. A member still allocated may leave: its busy units leave the
     *  pool's number busy at that moment, as a release would take them. With [adjustTotals] false the aggregates'
     *  sums are left to their next `initialize`. The declared members are not changed; see [forget].
     */
    internal fun leave(resource: T, adjustTotals: Boolean = true) {
        if (!myResources.removeIf { it === resource }) return
        (resource.numBusyUnits as? TWResponse)?.let { myNumBusy.remove(it, adjustTotals) }
        (resource.numActiveUnits as? TWResponse)?.let { myNumActiveUnits.remove(it, adjustTotals) }
        memberLeft(resource)
    }

    /**
     *  Takes [resource] out of the pool and out of the members declared before the run, as removing it between runs
     *  or removing it from the model does. A pool emptied that way refuses to initialize, as one built empty does,
     *  unless it [mayBeEmpty].
     */
    internal fun forget(resource: T) {
        leave(resource)
        myInitialResources.removeIf { it === resource }
    }

    /** Called when [resource] has left this pool, for each kind of pool to drop its own references to it. */
    protected open fun memberLeft(resource: T) {}

    /** A pool removed from the model leaves its members, so that none still names it. */
    override fun removedFromModel() {
        for (r in myResources.toList()) forget(r)
    }

    /**
     *  Records [queue] for this pool and registers it on every member, so that units freed on a member are offered
     *  to the requests waiting in it. Called by a seize of this pool; a resource that joins later is registered on
     *  every recorded queue as it joins.
     */
    internal fun registerQueueOnMembers(queue: RequestQ) {
        myQueues.add(queue)
        for (r in myResources) {
            r.registerCapacityChangeQueue(queue)
        }
    }

    /**
     *  Restores the declared members before each replication. A subclass that overrides this must call `super`.
     *  Restored here, before any element is initialized, the aggregates' own `initialize` sums the restored members.
     */
    override fun beforeReplication() {
        restoreInitialMembers()
    }

    /**
     *  Restores the declared members at the end of each run, so that whenever the model is not running the members
     *  are those declared, and `addResource` and `removeResource` act on them. A subclass that overrides this must
     *  call `super`.
     */
    override fun afterExperiment() {
        restoreInitialMembers()
    }

    /** Puts the current members back to the declared members, in the declared order, without adjusting the sums. */
    internal fun restoreInitialMembers() {
        for (r in myResources.toList()) if (!isInitialMember(r)) leave(r, adjustTotals = false)
        for (r in myInitialResources) join(r, adjustTotals = false)
        // the declared order, so that selection by list order is the same in each replication
        myResources.sortBy { r -> myInitialResources.indexOfFirst { it === r } }
        membersRestored()
    }

    /** Called after the declared members are restored; a depot's pool recounts its resources here. */
    internal open fun membersRestored() {}

    /** Writes the trace event for [resource] leaving pool [from] and joining pool [to], when the trace is on. */
    internal fun emitMembershipChange(resource: Resource, from: String?, to: String?) {
        val sink = model.animationSink
        if (!sink.isActive) return
        val spec = sink.captureSpec
        val captured = spec == null ||
                listOfNotNull(from, to).any { spec.captures(ksl.animation.ElementKind.RESOURCE_POOL, it) }
        if (!captured) return
        sink.emit(ksl.animation.AnimationEvent.PoolMembershipChanged(time, resource.name, from, to))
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
     *  Adds a resource to the pool's declared members, which each replication starts from. The model must not be
     *  running: during a run, members change by a transfer or a release into another pool. The resource is
     *  registered on the pool's recorded queues. Adding a member again does nothing.
     *  @param resource the resource to add
     */
    open fun addResource(resource: T) {
        require(model.isNotRunning) { "The model must not be running when adding a resource to pool (${this.name}" }
        require(resource.depot == null || resource.depot?.depotPool === this) {
            "Resource ${resource.name} is at depot ${resource.depot?.name}, and a depot's member belongs to that depot alone."
        }
        // prevent duplicates in the resources
        if (isInitialMember(resource)) {
            return
        }
        myInitialResources.add(resource)
        join(resource)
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