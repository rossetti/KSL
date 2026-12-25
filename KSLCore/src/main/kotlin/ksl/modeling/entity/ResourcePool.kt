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

package ksl.modeling.entity

import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.spatial.MovableResource
import ksl.simulation.Model
import ksl.simulation.ModelElement

/**
 * A ResourcePool represents a list of Resources from which
 * resources can be selected to fill requests made by Entities.
 *
 * Resources are selected according to a ResourceSelectionRule.
 * The assumption is that any of the resources
 * within the pool may be used to fill the request.
 *
 * If no selection rule is supplied the pool selects a list of resources
 * that can fully satisfy the request and makes allocations to the resources based on
 * the order in which they are listed in the pool.
 *
 * @param parent the parent model element
 * @param poolResources a list of resources to be included in the pool
 * @param name the name of the pool
 * @author rossetti
 */
open class ResourcePool @JvmOverloads constructor(
    parent: ModelElement,
    poolResources: List<Resource>,
    name: String? = null
) : AbstractResourcePool<Resource>(parent, name), ResourcePoolCIfc {

    init {
        for (r in poolResources) {
            addResource(r)
        }
    }

    /** Makes the specified number of single unit resources and includes them in the pool.
     *
     * @param parent the parent model element
     * @param numResources number of single unit resources to include in the pool
     * @param name the name of the pool
     * @author rossetti
     */
    @JvmOverloads
    @Suppress("unused")
    constructor(
        parent: ModelElement,
        numResources: Int = 1,
        name: String? = null
    ) : this(parent, Resource.createResources(parent, numResources, 1), name)

    override fun memberJoined(resource: Resource) {
        resource.myResourcePools.add(this)
    }

    override fun memberLeft(resource: Resource) {
        resource.myResourcePools.remove(this)
    }

    /**
     *  Why [resources] cannot join this pool now, or null when they can. Ordinary pools accept any settled resource;
     *  a depot's pool adds its space rules. [from] is the pool they leave; [byRelease] is true for a release into
     *  this pool, when the resources are still allocated to the releasing entity; with [ignoreSpace] a depot's free
     *  space is not asked for, as `returnTo` waits for it.
     */
    internal open fun joinProblem(
        resources: Collection<Resource>,
        from: ResourcePool?,
        byRelease: Boolean,
        ignoreSpace: Boolean = false
    ): String? = null

    /** Why [resource] cannot leave this pool by a transfer now, or null when it can. */
    internal open fun transferOutProblem(resource: Resource): String? = null

    /** Called after [resource] has joined this pool by a transfer or a release into, before any offer. */
    internal open fun joinedDuringRun(resource: Resource) {}

    /** Called after [resource] has left this pool by a transfer or a release into, before any offer. */
    internal open fun leftDuringRun(resource: Resource) {}

    /**
     *  Why [resource] cannot move from this pool to [to] by [transfer] now, naming the first rule that fails; null
     *  when it can. [canTransfer] is the check.
     */
    fun transferProblem(resource: Resource, to: ResourcePool): String? = when {
        model.isNotRunning -> "the model is not running; between runs, set members with addResource and removeResource."
        to === this -> "it would move to the pool it is in."
        !isMember(resource) -> "it is not a member of pool $name."
        to.isMember(resource) -> "it is already a member of pool ${to.name}."
        resource is MovableResource || resource is GuidedTransporter ->
            "it is a ${resource::class.simpleName}, which moves only between pools of its own kind."
        !resource.isSettled -> "it is not settled: ${resource.unsettledReason()}; a busy resource moves by a release into."
        else -> transferOutProblem(resource) ?: to.joinProblem(listOf(resource), this, byRelease = false)
    }

    /**
     *  True when [resource] may move from this pool to [to] now by [transfer]: the model is running; [to] is another
     *  pool; the resource is a member of this pool and not of [to]; it is not a movable resource or guided
     *  transporter; it is settled (no allocation, no units promised to a reservation, no loans, no waiting
     *  preemption claimants); and, for a depot's pool, its space rules hold. [transferProblem] names the rule that
     *  fails.
     */
    fun canTransfer(resource: Resource, to: ResourcePool): Boolean = transferProblem(resource, to) == null

    /**
     *  Moves [resource] from this pool to [to] during a run, and offers its available units to the requests waiting
     *  for [to]. An idle resource is offered at once; a failed or inactive one joins [to] as it is and is offered
     *  there when it is repaired or its capacity returns; a pending capacity change goes with it. A resource in
     *  several pools leaves only this one. Callable from an event or a process.
     *
     *  Selection rules see the new membership at their next call, since they are given the pool's current members;
     *  a rule that keeps its own list of members is not covered. Each replication starts from the declared members,
     *  so membership read after a run is the declared one; read the state at the end of a replication in
     *  `replicationEnded`.
     *
     *  @throws IllegalArgumentException when [canTransfer] is false, naming the rule that failed
     */
    fun transfer(resource: Resource, to: ResourcePool) {
        val problem = transferProblem(resource, to)
        require(problem == null) { "Resource ${resource.name} cannot be transferred from pool $name to pool ${to.name}: $problem" }
        // the whole move first, so that what the depots tell their listeners sees it done
        leave(resource)
        to.join(resource)
        model.depotNotices.during {
            leftDuringRun(resource)
            to.joinedDuringRun(resource)
        }
        emitMembershipChange(resource, name, to.name)
        resource.reoffer(ResumeSource.REQUEST_Q_RESOURCE_POOL_RELEASE, "transfer_from=${name}_to=${to.name}")
    }

    /**
     * Offers the members' free units to the requests waiting for them, now, as a release does. Call it after
     * changing anything a selection rule reads, such as a unit's location or its eligibility: units are otherwise
     * offered only when they are freed. Callable from an event or a process while the model is running;
     * `model.isRunning` is the check. A member with no free units offers nothing.
     *
     * @throws IllegalStateException when the model is not running
     */
    fun reofferFreeUnits() {
        check(model.isRunning) { "The free units of pool $name can be re-offered only while the model is running." }
        for (member in myResources.toList()) {
            member.reoffer(ResumeSource.REQUEST_Q_RESOURCE_POOL_RELEASE, "reoffer_pool=$name")
        }
    }

    /**
     *  True when [resource] may be removed from this pool now: the model is not running, the resource is a member,
     *  and it is not the last member (a depot's pool may lose its last member).
     */
    fun canRemoveResource(resource: Resource): Boolean =
        model.isNotRunning && isMember(resource) && (mayBeEmpty || myResources.size > 1)

    /**
     *  Removes [resource] from this pool, between runs. The resource stays in the model. A resource removed from
     *  the model leaves every pool it belongs to without this call.
     *  @throws IllegalArgumentException when [canRemoveResource] is false
     */
    fun removeResource(resource: Resource) {
        require(canRemoveResource(resource)) {
            "Resource ${resource.name} cannot be removed from pool $name: " + when {
                model.isRunning -> "the model is running."
                !isMember(resource) -> "it is not a member."
                else -> "it is the last member."
            }
        }
        forget(resource)
    }

    override var initialDefaultResourceSelectionRule: ResourceSelectionRuleIfc = ResourceSelectionRule()
        set(value) {
            require(model.isNotRunning) {"Changing the initial resource selection rule during a replication will cause replications to not have the same starting conditions"}
            field = value
        }

    /** True while [beforeReplication] restores the default rules, which is not a change made during a replication. */
    private var myRestoringRules = false

    var defaultResourceSelectionRule: ResourceSelectionRuleIfc = initialDefaultResourceSelectionRule
        set(value) {
            field = value
            if (model.isRunning && !myRestoringRules) {
                Model.logger.warn { "Changing the initial resource selection rule during a replication will only effect the current replication." }
            }
        }

    override var initialDefaultResourceAllocationRule: ResourceAllocationRuleIfc = AllocateInOrderListedRule()
        set(value) {
            require(model.isNotRunning) {"Changing the initial resource allocation rule during a replication will cause replications to not have the same starting conditions"}
            field = value
        }

    var defaultResourceAllocationRule: ResourceAllocationRuleIfc = initialDefaultResourceAllocationRule
        set(value) {
            field = value
            if (model.isRunning && !myRestoringRules) {
                Model.logger.warn { "Changing the initial resource allocation rule during a replication will only effect the current replication." }
            }
        }

    override fun beforeReplication() {
        super.beforeReplication()
        require(mayBeEmpty || myResources.isNotEmpty()) { "There were no resources in resource pool ${this.name} during initialization" }
        // the replication starts from the initial rules: a restoration, not a change made during it
        myRestoringRules = true
        defaultResourceSelectionRule = initialDefaultResourceSelectionRule
        defaultResourceAllocationRule = initialDefaultResourceAllocationRule
        myRestoringRules = false
    }

    /** Uses the pool's resource selection rule to select resources from those
     *  that are available that have enough units available to satisfy the request in full.
     *  If there are insufficient resources in the pool to satisfy the full amount, then
     *  the returned list will be empty.  In general, the returned list may have more
     *  units available than the requested amount.
     *
     * @param resourceSelectionRule the resource selection rule to use for selecting the resources
     * @param amountNeeded the amount needed by a request
     * @return a list, which may be empty, that has resources that can satisfy the requested amount
     */
    protected open fun selectResources(
        resourceSelectionRule: ResourceSelectionRuleIfc,
        amountNeeded: Int
    ): MutableList<Resource> {
        // this is where the selection rule is applied
        return resourceSelectionRule.selectResources(amountNeeded, findAvailableResources())
    }

    protected open fun makeAllocations(
        resourceAllocationRule: ResourceAllocationRuleIfc,
        amountNeeded: Int,
        resourceList: MutableList<Resource>
    ): Map<Resource, Int> {
        require(resourceList.isNotEmpty()) { "There must be at least one resource available to make an allocation" }
        // this is where the allocation rule is applied
        return resourceAllocationRule.selectResourceForAllocation(amountNeeded, resourceList)
    }

    /** For use, before calling allocate()
     *
     * @param amountNeeded amount needed by the request
     * @return true if and only if resources can be selected according to the current resource selection rule
     * that will have sufficient amount available to fill the request
     */
    fun canAllocate(resourceSelectionRule: ResourceSelectionRuleIfc, amountNeeded: Int): Boolean {
        // this causes the selection rule to be invoked to see if resources are available
        return selectResources(resourceSelectionRule, amountNeeded).isNotEmpty()
    }

    /**
     * It is an error to attempt to allocate resource units to an entity if there are insufficient
     * units available. Thus, the amount requested must be less than or equal to the number of units
     * available at the time of this call.
     *
     * @param entity the entity that is requesting the units
     * @param amountNeeded that amount to allocate, must be greater than or equal to 1
     * @param allocationName an optional name for the allocation
     * @param queue the queue associated with the allocation.  That is, where the entities would have had
     * to wait if the allocation was not immediately filled
     * @param resourceSelectionRule The rule to use to select resources to allocate from
     * @param resourceAllocationRule The rule to use to determine the resources to allocate from given the selected resources
     * @return an allocation representing that the units have been allocated to the entity. The reference
     * to this allocation is necessary in order to deallocate the allocated units. The returned object
     * groups one allocation per contributing resource; each of those records this pool as the pool the
     * request was made against, so that releasing one of them individually still processes the queue on
     * the pool's behalf rather than on behalf of a single member.
     */
    internal fun allocate(
        entity: ProcessModel.Entity,
        amountNeeded: Int = 1,
        queue: RequestQ,
        resourceSelectionRule: ResourceSelectionRuleIfc = defaultResourceSelectionRule,
        resourceAllocationRule: ResourceAllocationRuleIfc = defaultResourceAllocationRule,
        allocationName: String? = null
    ): ResourcePoolAllocation {
        // This causes both the selection rule and the allocation rule to be invoked
        require(amountNeeded >= 1) { "The amount to allocate must be >= 1" }
        check(numAvailableUnits >= amountNeeded) { "The amount requested, $amountNeeded must be <= the number of units available, $numAvailableUnits" }
        // this should select enough resources to meet the request based on how much they have available
        val list = selectResources(resourceSelectionRule, amountNeeded)
        check(list.isNotEmpty()) { "There were no resources selected to allocate the $amountNeeded units requested, using the current selection rule" }
        ProcessModel.logger.trace { "There were ${list.size} resources selected that can allocate $amountNeeded units to the request, using the current selection rule." }
        val a = ResourcePoolAllocation(entity, this, amountNeeded, queue, allocationName)
        val resourceIntMap = makeAllocations(resourceAllocationRule, amountNeeded, list)
        ProcessModel.logger.trace { "There were ${resourceIntMap.size} allocations made to meet the $amountNeeded units needed." }
        for ((resource, amt) in resourceIntMap) {
            val ra = resource.allocate(entity, amt, queue, allocationName)
            // The normal path releases the ResourcePoolAllocation above, which processes this queue
            // on the pool's behalf. But these member-level allocations are reachable too -- through
            // the public allocations property, and through releaseAllResources(), which is what
            // termination uses -- and releasing one of those directly would otherwise process the
            // queue on behalf of a single member and match none of the pool's waiting requests.
            ra.originatingPool = this
            a.myAllocations.add(ra)
            ProcessModel.logger.trace { "Resource ${resource.name} allocated $amt unit from the pool." }
        }
        return a
    }

    /**
     * Allocates exactly the given members, as `membersToAllocate` chose them for a waiting request.
     * The amounts must currently be allocatable from those members.
     */
    internal fun allocateFrom(
        entity: ProcessModel.Entity,
        members: Map<Resource, Int>,
        queue: RequestQ,
        allocationName: String? = null
    ): ResourcePoolAllocation {
        val amountNeeded = members.values.sum()
        val a = ResourcePoolAllocation(entity, this, amountNeeded, queue, allocationName)
        for ((resource, amt) in members) {
            require(resource in myResources) { "Resource ${resource.name} is not a member of pool $name" }
            val ra = resource.allocate(entity, amt, queue, allocationName)
            ra.originatingPool = this
            a.myAllocations.add(ra)
        }
        return a
    }

    /**
     *  A trigger for units of this pool, for use in a wait for the first of several things
     *  (`waitForFirst`). The trigger fires when the request it places in [queue] is served while the
     *  wait is open, or at once when the pool can allocate the units, as `seize` takes them. Its value
     *  is the allocation, made when the request is served and returned when the process resumes, as
     *  `seize` makes it. While the wait is open the request waits in [queue] as a `seize` request
     *  does. If the wait ends otherwise, the request leaves the queue.
     *
     *  A trigger holds no state of any wait, so it can be kept and used in any number of waits.
     *
     *  @param amountNeeded the number of units wanted; at least 1
     *  @param seizePriority the priority of the yield a wait with this trigger makes before it starts
     *  @param queue the queue the request waits in
     *  @param resourceSelectionRule the rule that selects the members, as for `seize`
     *  @param resourceAllocationRule the rule that allocates among them, as for `seize`
     *  @param recordRenegedWait whether a request that leaves without service records its wait in the
     *  queue's time in queue. With false, the queue's number in queue has counted the request while its
     *  time in queue leaves it out, so the two no longer agree as Little's law requires.
     */
    fun seizeTrigger(
        amountNeeded: Int = 1,
        seizePriority: Int = ProcessModel.SEIZE_PRIORITY,
        queue: RequestQ,
        resourceSelectionRule: ResourceSelectionRuleIfc = defaultResourceSelectionRule,
        resourceAllocationRule: ResourceAllocationRuleIfc = defaultResourceAllocationRule,
        recordRenegedWait: Boolean = true
    ): WaitTrigger<ResourcePoolAllocation> = ResourcePoolSeizeTrigger(
        this, amountNeeded, seizePriority, queue, resourceSelectionRule, resourceAllocationRule, recordRenegedWait
    )

    /**
     * The members' units to allocate to a waiting request now, chosen by the selection and allocation rules the
     * request's seize named (or the pool's defaults), as they would be chosen if it allocated now.
     *
     * @return null when the pool cannot supply the request now
     */
    internal fun membersToAllocate(request: ProcessModel.Entity.ResourcePoolRequest): Map<Resource, Int>? {
        val selection = request.selectionRule ?: defaultResourceSelectionRule
        val allocation = request.allocationRule ?: defaultResourceAllocationRule
        val list = selectResources(selection, request.amountRequested)
        if (list.isEmpty()) return null
        return makeAllocations(allocation, request.amountRequested, list)
    }

    internal fun deallocate(poolAllocation: ResourcePoolAllocation) {
        for (allocation in poolAllocation.allocations) {
            ProcessModel.logger.trace { "Resource Pool $name is deallocating from resource ${allocation.myResource.name}" }
            allocation.myResource.deallocate(allocation)
        }
        // recorded as an allocation of one resource records its release
        poolAllocation.amount = 0
        poolAllocation.timeDeallocated = time
    }

}