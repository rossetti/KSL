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

package ksl.modeling.spatial

import ksl.modeling.entity.AbstractResourceDepot
import ksl.modeling.entity.AbstractResourcePool
import ksl.modeling.entity.Allocation
import ksl.modeling.entity.AllocationListenerIfc
import ksl.modeling.entity.DepotPoolIfc
import ksl.modeling.entity.ProcessModel
import ksl.modeling.entity.Resource
import ksl.modeling.entity.ResourceCIfc
import ksl.modeling.entity.ReturnTrigger
import ksl.modeling.entity.WaitTrigger
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.RVariableIfc

/**
 *  A depot at a location in the spatial model, for movable resources: a number of spaces and its own movable pool,
 *  which may be empty and whose velocity its members take. A member is at the depot only when it is at the depot's
 *  location and holds no allocation. As for `ResourceDepot`, a process takes a resource with `take` and gives one
 *  back with `returnTo`, waiting for a resource or for a space; the process moves the resource with the movement
 *  verbs that exist (`move` to bring it empty, `moveWith` to carry the entity), and returns it only at the depot's
 *  location, where it waits for a space if it must, held by the entity.
 *
 *  Initial stock must start at the depot's location. A transfer in, a release into, a return, and every release of a
 *  take allocation by a process require the resource to be at the depot's location. A taker terminated away from the
 *  depot leaves its resource in no pool; at the depot, the resource is returned, over the spaces if need be. A member
 *  moves only while it is held: `move` and `driveTo` refuse a member the moving entity does not hold, and
 *  `sendToHomeBase` refuses any member, so a resource counted at the depot is always there. Home bases are left as
 *  they are. The pool cannot be seized, or used by `transportWith`, except through `take`.
 *
 *  @param parent the parent model element
 *  @param location where the depot is
 *  @param spaces the number of spaces, at least 1
 *  @param defaultVelocity the velocity of the depot's pool, which its members take
 *  @param resources the resources at the depot at the start of each replication; they must start at [location]
 *  and fit in the spaces
 *  @param name the name of the depot
 */
class MovableResourceDepot @JvmOverloads constructor(
    parent: ModelElement,
    val location: LocationIfc,
    spaces: Int,
    defaultVelocity: RVariableIfc,
    resources: List<MovableResource> = emptyList(),
    name: String? = null
) : AbstractResourceDepot(parent, spaces, name) {

    /** The depot's own pool: it may be empty, and it selects only members at the depot with no busy units. */
    internal inner class DepotMovablePool(defaultVelocity: RVariableIfc) :
        MovableResourcePool(this@MovableResourceDepot, emptyList(), defaultVelocity, "${this@MovableResourceDepot.name}:Pool"),
        DepotPoolIfc {

        override val depot: AbstractResourceDepot
            get() = this@MovableResourceDepot

        override val mayBeEmpty: Boolean
            get() = true

        private val myListener = object : AllocationListenerIfc {
            override fun allocate(allocation: Allocation) {
                // a take, the only way a member is allocated: it leaves its space
                depart(allocation.myResource)
            }

            override fun deallocate(allocation: Allocation) {
                val r = allocation.myResource as MovableResource
                if (!isMember(r) || r.allocations().isNotEmpty()) return
                if (isHere(r)) {
                    // one halted here on its way elsewhere goes no further
                    r.endJourneyHere()
                    arrive(r)
                } else {
                    // released away from the depot, as a terminated taker's resource is: it leaves for no pool
                    leave(r)
                    leftDuringRun(r)
                    emitMembershipChange(r, name, null)
                }
            }
        }

        override fun memberJoined(resource: MovableResource) {
            super.memberJoined(resource)
            resource.depot = this@MovableResourceDepot
            resource.addAllocationListener(myListener)
        }

        override fun memberLeft(resource: MovableResource) {
            super.memberLeft(resource)
            if (resource.depot === this@MovableResourceDepot) resource.depot = null
            resource.removeAllocationListener(myListener)
        }

        override fun selectMovableResources(resourceSelectionRule: MovableResourceSelectionRuleIfc): MutableList<MovableResource> =
            resourceSelectionRule.selectMovableResources(takeable().toMutableList())

        override fun joinProblem(
            resources: Collection<MovableResource>,
            from: MovableResourcePool?,
            byRelease: Boolean,
            ignoreSpace: Boolean
        ): String? {
            for (r in resources) {
                val others = r.myMovableResourcePools.filter { it !== from && it !== this }
                if (others.isNotEmpty()) return "${r.name} is also in pool ${others.first().name}, and a depot's member belongs to that depot alone."
                awayProblem(r)?.let { return it }
                if (r.registeredQueues.any { q -> q.any { it.resource === r } }) {
                    return "a request for the resource itself waits for ${r.name}, and a depot's member is taken only by take."
                }
            }
            return if (ignoreSpace) null else spaceProblem(resources.size)
        }

        override fun membersRestored() = recount()

        override fun transferOutProblem(resource: MovableResource): String? =
            if (isAtDepot(resource)) null else "${resource.name} is taken from depot ${this@MovableResourceDepot.name}; a taken resource moves by being returned elsewhere."

        override fun joinedDuringRun(resource: MovableResource) = this@MovableResourceDepot.joinedDuringRun(resource)

        override fun leftDuringRun(resource: MovableResource) = this@MovableResourceDepot.leftDuringRun(resource)
    }

    internal val myPool: DepotMovablePool = DepotMovablePool(defaultVelocity)

    override fun releaseProblem(resource: Resource): String? {
        return awayProblem(resource as MovableResource) ?: spaceProblem(1)
    }

    override val depotPool: AbstractResourcePool<*>
        get() = myPool

    init {
        myPool.registerQueueOnMembers(myTakeQueue)
        for (r in resources) addResource(r)
    }

    /** The depot's pool, read-only: its members are at the depot or taken from it. */
    val pool: MovableResourcePoolCIfc
        get() = myPool

    /** The resources at the depot now, in the order they came. */
    val atDepot: List<ResourceCIfc>
        get() = atDepotResources

    /**
     *  Which resource at the depot a take gets. All of them are at one location, so the pool's closest-first rule
     *  falls to its tie order; set another rule for another order.
     */
    var defaultTakeRule: MovableResourceAllocationRuleIfc = myPool.initialDefaultMovableResourceAllocationRule

    /** True when [resource] is at the depot's location and not on its way elsewhere; one halted there is. */
    internal fun isHere(resource: MovableResource): Boolean = awayProblem(resource) == null

    /** Why [resource] is not at the depot's location to stay, or null when it is. */
    private fun awayProblem(resource: MovableResource): String? = when {
        resource.isTravelling && !resource.isHalted ->
            "${resource.name} is travelling to ${resource.destination?.name}; it must be at depot $name's location " +
                "${location.name}, and not on its way."
        !resource.currentLocation.isLocationEqualTo(location) ->
            "${resource.name} is at ${resource.currentLocation.name}, not at depot $name's location ${location.name}; move it there first."
        else -> null
    }

    /** The members a take can get now: at the depot, available, none busy. */
    internal fun takeable(): List<MovableResource> =
        myPool.findAvailableResources().filter { isAtDepot(it) && it.numBusy == 0 }

    override fun hasResource(): Boolean = takeable().isNotEmpty()

    /**
     *  Why [resource] cannot be added to the depot's starting resources, or null when it can: the model must not be
     *  running, the resource must be in no pool, and its initial location must be the depot's location.
     */
    fun addResourceProblem(resource: MovableResource): String? = when {
        model.isRunning -> "the model is running."
        myPool.isInitialMember(resource) -> "it is already at the depot."
        resource.myMovableResourcePools.isNotEmpty() ->
            "it is in pool ${resource.myMovableResourcePools.first().name}, and a depot's member belongs to that depot alone."
        !resource.initialLocation.isLocationEqualTo(location) ->
            "its initial location ${resource.initialLocation.name} is not the depot's location ${location.name}."
        else -> null
    }

    /** True when [resource] may be added to the depot's starting resources. */
    fun canAddResource(resource: MovableResource): Boolean = addResourceProblem(resource) == null

    /**
     *  Adds [resource] to the resources at the depot at the start of each replication, between runs; it takes the
     *  depot's velocity.
     *  @throws IllegalArgumentException when [canAddResource] is false
     */
    fun addResource(resource: MovableResource) {
        val problem = addResourceProblem(resource)
        require(problem == null) { "Movable resource ${resource.name} cannot be added to depot $name: $problem" }
        myPool.addResource(resource)
    }

    /** True when [resource] may be removed from the depot's starting resources now (between runs). */
    fun canRemoveResource(resource: MovableResource): Boolean =
        model.isNotRunning && myPool.isInitialMember(resource)

    /**
     *  Removes [resource] from the depot's starting resources, between runs. The depot may be emptied.
     *  @throws IllegalArgumentException when [canRemoveResource] is false
     */
    fun removeResource(resource: MovableResource) {
        require(canRemoveResource(resource)) {
            if (model.isRunning) "Movable resource ${resource.name} cannot be removed from depot $name while the model is running."
            else "Movable resource ${resource.name} is not one of depot $name's starting resources."
        }
        myPool.forget(resource)
    }

    override fun initialize() {
        // the initial location: a member declared after the depot has not yet been put back there
        for (r in myPool.resources) {
            val m = r as MovableResource
            require(m.initialLocation.isLocationEqualTo(location)) {
                "Movable resource ${m.name} starts at ${m.initialLocation.name}, not at depot $name's location ${location.name}."
            }
        }
        super.initialize()
    }

    /** Why [allocation] cannot be returned into this depot, apart from a free space, or null when it can. */
    fun returnProblem(allocation: Allocation): String? {
        if (!allocation.isAllocated) return "it has been released."
        val r = allocation.resource as? MovableResource ?: return "it is not an allocation of a movable resource."
        if ((allocation.originatingPool === myPool)) {
            return awayProblem(r)
        }
        return allocation.releaseIntoProblem(myPool, ignoreSpace = true)
    }

    /**
     *  True when [allocation] may be returned into this depot by `returnTo`, which waits for the space: its resource
     *  is at the depot's location, and either it was taken from this depot or it may be released into the depot's
     *  pool by the rules of `Allocation.canReleaseInto`, apart from the free space.
     */
    fun canReturnTo(allocation: Allocation): Boolean = returnProblem(allocation) == null

    /**
     *  True when [allocation], taken from this depot, may be released here now without waiting: its resource is at
     *  the depot's location and a space is free.
     */
    fun canReleaseHere(allocation: Allocation): Boolean =
        (allocation.originatingPool === myPool) && allocation.isAllocated && releaseProblem(allocation.myResource) == null

    /**
     *  A trigger for a resource of this depot, for a wait for the first of several things: a take, as `take` makes
     *  it, whose value is the allocation.
     *
     *  @param requestLocation where the request is made from; null for the entity's location when the wait starts
     *  @param seizePriority the priority of the yield before the request is placed
     *  @param takeRule which resource at the depot to take; null for [defaultTakeRule]
     *  @param recordRenegedWait whether a request that leaves without service records its wait
     */
    fun takeTrigger(
        requestLocation: LocationIfc? = null,
        seizePriority: Int = ProcessModel.SEIZE_PRIORITY,
        takeRule: MovableResourceAllocationRuleIfc? = null,
        recordRenegedWait: Boolean = true
    ): WaitTrigger<Allocation> = myPool.seizeTrigger(
        myTakeQueue, requestLocation, seizePriority, myPool.defaultMovableResourceSelectionRule,
        takeRule ?: defaultTakeRule, recordRenegedWait
    )

    /** A wait for a space to return [allocation] into this depot. */
    internal fun returnTrigger(
        allocation: Allocation,
        returnPriority: Int,
        releasePriority: Int,
        recordRenegedWait: Boolean
    ): WaitTrigger<Unit> = ReturnTrigger(
        this, allocation.myEntity, returnPriority, recordRenegedWait,
        problem = { returnProblem(allocation) },
        release = { process ->
            if ((allocation.originatingPool === myPool)) process.release(allocation, releasePriority)
            else process.release(allocation, into = myPool, releasePriority = releasePriority)
        }
    )

    /** Why [resource] cannot move from this depot to depot [to] now, or null when it can. */
    fun transferProblem(resource: MovableResource, to: MovableResourceDepot): String? = myPool.transferProblem(resource, to.myPool)

    /** True when [resource], at this depot, may move to depot [to] now: it is at [to]'s location and [to] has a space. */
    fun canTransfer(resource: MovableResource, to: MovableResourceDepot): Boolean = transferProblem(resource, to) == null

    /**
     *  Moves [resource], at this depot, to depot [to], with no entity; only a resource already at [to]'s location.
     *  Relocating between depots is a process: take, move, return.
     *  @throws IllegalArgumentException when [canTransfer] is false
     */
    fun transfer(resource: MovableResource, to: MovableResourceDepot) = myPool.transfer(resource, to.myPool)

    /** Why [resource] cannot move from this depot to movable pool [to] now, or null when it can. */
    fun transferProblem(resource: MovableResource, to: MovableResourcePool): String? = myPool.transferProblem(resource, to)

    /** True when [resource], at this depot, may move to movable pool [to] now. */
    fun canTransfer(resource: MovableResource, to: MovableResourcePool): Boolean = transferProblem(resource, to) == null

    /**
     *  Moves [resource], at this depot, to movable pool [to], with no entity.
     *  @throws IllegalArgumentException when [canTransfer] is false
     */
    fun transfer(resource: MovableResource, to: MovableResourcePool) = myPool.transfer(resource, to)
}
