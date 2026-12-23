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

package ksl.modeling.entity

import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.spatial.MovableResource
import ksl.simulation.ModelElement

/**
 *  A depot for ordinary resources: a number of spaces and its own pool, which may be empty. A process takes a
 *  resource with `take` (or `takeOrTimeout`), which seizes one unit of a resource at the depot through the depot's
 *  take queue, and gives one back with `returnTo` (or `returnToOrTimeout`), which waits for a space. A resource
 *  taken here and given back here is an ordinary release; given back at another depot, it is released into that
 *  depot's pool. A resource is taken whole: once it is taken, it is not offered to another take, whatever its
 *  capacity, so each resource is one unit occupying one space.
 *
 *  Every release of a take allocation by a process (of the pool allocation, of its member allocation, of the
 *  resource, or of all the entity's resources) needs a space at the depot it was taken from: [canReleaseHere] is
 *  the check, and `returnTo` waits for one. Only when the process is being terminated is the resource returned
 *  without a space; the depot then counts it over its spaces until a space frees.
 *
 *  A failed or inactive member at the depot holds a space and cannot be taken. A member cannot be seized directly,
 *  added to another pool, or used except through the depot. Each replication starts from the members added before
 *  the run; membership read after a run is the declared one, and the state at the end of a replication is read in
 *  `replicationEnded`.
 *
 *  @param parent the parent model element
 *  @param spaces the number of spaces, at least 1
 *  @param resources the resources at the depot at the start of each replication; they must fit in the spaces
 *  @param name the name of the depot
 */
class ResourceDepot @JvmOverloads constructor(
    parent: ModelElement,
    spaces: Int,
    resources: List<Resource> = emptyList(),
    name: String? = null
) : AbstractResourceDepot(parent, spaces, name) {

    /** The depot's own pool: it may be empty, it selects only members at the depot with no busy units. */
    internal inner class DepotResourcePool : ResourcePool(this@ResourceDepot, emptyList(), "${this@ResourceDepot.name}:Pool"),
        DepotPoolIfc {

        override val depot: AbstractResourceDepot
            get() = this@ResourceDepot

        override val mayBeEmpty: Boolean
            get() = true

        private val myListener = object : AllocationListenerIfc {
            override fun allocate(allocation: Allocation) {
                // a take, the only way a member is allocated (direct seizes are refused): it leaves its space
                depart(allocation.myResource)
            }

            override fun deallocate(allocation: Allocation) {
                // returned where it was taken: back in a space once it holds nothing
                val r = allocation.myResource
                if (isMember(r) && r.allocations().isEmpty()) arrive(r)
            }
        }

        override fun memberJoined(resource: Resource) {
            super.memberJoined(resource)
            resource.depot = this@ResourceDepot
            resource.addAllocationListener(myListener)
        }

        override fun memberLeft(resource: Resource) {
            super.memberLeft(resource)
            if (resource.depot === this@ResourceDepot) resource.depot = null
            resource.removeAllocationListener(myListener)
        }

        override fun selectResources(resourceSelectionRule: ResourceSelectionRuleIfc, amountNeeded: Int): MutableList<Resource> =
            resourceSelectionRule.selectResources(amountNeeded, takeable())

        override fun joinProblem(resources: Collection<Resource>, from: ResourcePool?, byRelease: Boolean, ignoreSpace: Boolean): String? {
            for (r in resources) {
                val others = r.myResourcePools.filter { it !== from && it !== this }
                if (others.isNotEmpty()) return "${r.name} is also in pool ${others.first().name}, and a depot's member belongs to that depot alone."
                // such a request would be served the resource at the depot without a take
                if (r.registeredQueues.any { q -> q.any { it.resource === r } }) {
                    return "a request for the resource itself waits for ${r.name}, and a depot's member is taken only by take."
                }
            }
            return if (ignoreSpace) null else spaceProblem(resources.size)
        }

        override fun membersRestored() = recount()

        override fun transferOutProblem(resource: Resource): String? =
            if (isAtDepot(resource)) null else "${resource.name} is taken from depot ${this@ResourceDepot.name}; a taken resource moves by being returned elsewhere."

        override fun joinedDuringRun(resource: Resource) = this@ResourceDepot.joinedDuringRun(resource)

        override fun leftDuringRun(resource: Resource) = this@ResourceDepot.leftDuringRun(resource)
    }

    internal val myPool: DepotResourcePool = DepotResourcePool()

    override val depotPool: AbstractResourcePool<*>
        get() = myPool

    init {
        // the take queue is the pool's own queue: recorded, so a resource that joins is offered to the takes
        myPool.registerQueueOnMembers(myTakeQueue)
        for (r in resources) addResource(r)
    }

    /** The depot's pool: its members are at the depot or taken from it. Read-only; it is used through the depot. */
    val pool: ResourcePoolCIfc
        get() = myPool

    /** The resources at the depot now, in the order they came. */
    val atDepot: List<ResourceCIfc>
        get() = atDepotResources

    /**
     *  Which resource at the depot a take gets when it names no rule. It starts as the pool's default rule: the
     *  first resource at the depot in the pool's list, whose order is restored at each replication; a resource that
     *  joins during a replication is appended. Set another rule for another order.
     */
    var defaultTakeRule: ResourceSelectionRuleIfc = myPool.defaultResourceSelectionRule

    /** The members that a take can get now: at the depot, with available units and none busy. */
    internal fun takeable(): List<Resource> =
        myPool.findAvailableResources().filter { isAtDepot(it) && it.numBusy == 0 }

    override fun hasResource(): Boolean = takeable().isNotEmpty()

    /**
     *  Why [resource] cannot be added to the depot's resources at the start of each replication, or null when it
     *  can: the model must not be running, and the resource must be an ordinary resource in no pool.
     */
    fun addResourceProblem(resource: Resource): String? = when {
        model.isRunning -> "the model is running."
        resource is MovableResource || resource is GuidedTransporter -> "it is a ${resource::class.simpleName}; use a MovableResourceDepot for a movable resource."
        myPool.isInitialMember(resource) -> "it is already at the depot."
        resource.myResourcePools.isNotEmpty() -> "it is in pool ${resource.myResourcePools.first().name}, and a depot's member belongs to that depot alone."
        else -> null
    }

    /** True when [resource] may be added to the resources at the depot at the start of each replication. */
    fun canAddResource(resource: Resource): Boolean = addResourceProblem(resource) == null

    /**
     *  Adds [resource] to the resources at the depot at the start of each replication, between runs. They must fit
     *  in the spaces when each replication starts.
     *  @throws IllegalArgumentException when [canAddResource] is false
     */
    fun addResource(resource: Resource) {
        val problem = addResourceProblem(resource)
        require(problem == null) { "Resource ${resource.name} cannot be added to depot $name: $problem" }
        myPool.addResource(resource)
    }

    /** True when [resource] may be removed from the depot's starting resources now (between runs). */
    fun canRemoveResource(resource: Resource): Boolean = myPool.canRemoveResource(resource)

    /**
     *  Removes [resource] from the depot's starting resources, between runs. The depot may be emptied.
     *  @throws IllegalArgumentException when [canRemoveResource] is false
     */
    fun removeResource(resource: Resource) = myPool.removeResource(resource)

    /** Why [allocation] cannot be returned into this depot, apart from a free space, or null when it can. */
    fun returnProblem(allocation: ResourcePoolAllocation): String? {
        if (allocation.isReleased) return "it has been released."
        if (allocation.allocations.map { it.myResource }.distinct().size != 1) return "it covers more than one resource."
        if (allocation.resourcePool === myPool) return null
        return allocation.releaseIntoProblem(myPool, ignoreSpace = true)
    }

    /**
     *  True when [allocation] may be returned into this depot by `returnTo`, which waits for the space: it covers
     *  exactly one resource, and either it was taken from this depot (an ordinary release) or it may be released
     *  into the depot's pool by the rules of `ResourcePoolAllocation.canReleaseInto`, apart from the free space.
     */
    fun canReturnTo(allocation: ResourcePoolAllocation): Boolean = returnProblem(allocation) == null

    /**
     *  True when [allocation], taken from this depot, may be released here now without waiting: a space is free.
     *  False for an allocation not taken from this depot.
     */
    fun canReleaseHere(allocation: ResourcePoolAllocation): Boolean =
        allocation.resourcePool === myPool && !allocation.isReleased && spaceProblem(1) == null

    /**
     *  A trigger for a resource of this depot, for a wait for the first of several things (`waitForFirst`): a
     *  take, as `take` makes it, whose value is the allocation.
     *
     *  @param seizePriority the priority of the yield before the request is placed
     *  @param takeRule which resource at the depot to take; null for [defaultTakeRule]
     *  @param recordRenegedWait whether a request that leaves without service records its wait
     */
    fun takeTrigger(
        seizePriority: Int = ProcessModel.SEIZE_PRIORITY,
        takeRule: ResourceSelectionRuleIfc? = null,
        recordRenegedWait: Boolean = true
    ): WaitTrigger<ResourcePoolAllocation> = myPool.seizeTrigger(
        1, seizePriority, myTakeQueue, takeRule ?: defaultTakeRule, myPool.defaultResourceAllocationRule, recordRenegedWait
    )

    /** A wait for a space to return [allocation] into this depot. */
    internal fun returnTrigger(
        allocation: ResourcePoolAllocation,
        returnPriority: Int,
        releasePriority: Int,
        recordRenegedWait: Boolean
    ): WaitTrigger<Unit> = ReturnTrigger(
        this, allocation.entity, returnPriority, recordRenegedWait,
        problem = { returnProblem(allocation) },
        release = { process ->
            if (allocation.resourcePool === myPool) process.release(allocation, releasePriority)
            else process.release(allocation, into = myPool, releasePriority = releasePriority)
        }
    )

    /** Why [resource] cannot move from this depot to [to] now, or null when it can. */
    fun transferProblem(resource: Resource, to: ResourceDepot): String? = myPool.transferProblem(resource, to.myPool)

    /** True when [resource], at this depot, may move to depot [to] now: [to] has a free space. */
    fun canTransfer(resource: Resource, to: ResourceDepot): Boolean = transferProblem(resource, to) == null

    /**
     *  Moves [resource], at this depot, to depot [to], which must have a free space, with no entity; for a move such
     *  as an event sending a unit for repair. A process that carries resources uses `take` and `returnTo`.
     *  @throws IllegalArgumentException when [canTransfer] is false
     */
    fun transfer(resource: Resource, to: ResourceDepot) = myPool.transfer(resource, to.myPool)

    /** Why [resource] cannot move from this depot to pool [to] now, or null when it can. */
    fun transferProblem(resource: Resource, to: ResourcePool): String? = myPool.transferProblem(resource, to)

    /** True when [resource], at this depot, may move to pool [to] now. */
    fun canTransfer(resource: Resource, to: ResourcePool): Boolean = transferProblem(resource, to) == null

    /**
     *  Moves [resource], at this depot, to pool [to], with no entity.
     *  @throws IllegalArgumentException when [canTransfer] is false
     */
    fun transfer(resource: Resource, to: ResourcePool) = myPool.transfer(resource, to)
}
