package ksl.modeling.spatial

import ksl.modeling.entity.*
import ksl.modeling.variable.*
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.GetValueIfc
import ksl.utilities.random.rvariable.RVariableIfc

/**
 * A MovableResourcePool represents a list of movable resources from which
 * resources can be selected to fill requests made by Entities.
 *
 * Resources are selected according to a ResourceSelectionRule.
 * The assumption is that any of the resources
 * within the pool may be used to fill the request.
 *
 * If no selection rule is supplied the pool selects a list of resources
 * that can fully satisfy the request.  The default allocation rule is to allocate
 * the movable resource that is closest to the entity.
 *
 * If no default rules are supplied, the first available movable resource
 * is selected based on the order of the resources supplied.
 *
 * @param parent the parent model element
 * @param movableResources a list of resources to be included in the pool
 * @param defaultVelocity the default velocity fore all resources to use.
 * @param name the name of the pool
 * @author rossetti
 */
open class MovableResourcePool(
    parent: ModelElement,
    movableResources: List<MovableResource>,
    defaultVelocity: RVariableIfc,
    name: String? = null
) : AbstractResourcePool<MovableResource>(parent, name), VelocityIfc, MovableResourcePoolCIfc {

    protected val myResourcesByName = mutableMapOf<String, MovableResource>()

    override val resourcesByName: Map<String, MovableResource>
        get() = myResourcesByName

    //TODO RandomVariable does not implement RVariableIfc
    protected val myVelocity: RandomVariable = RandomVariable(this, defaultVelocity, name = "${this.name}:VelocityRV")

    override val velocityRV: RandomVariableCIfc
        get() = myVelocity
    override val velocity: GetValueIfc
        get() = myVelocity

    init {
        for (r in movableResources) {
            addResource(r)
        }
    }

    /**
     *  Adds a movable resource to the pool. The model must not be running when adding a resource.
     *  @param resource the movable resource to add
     */
    final override fun addResource(resource: MovableResource) {
        super.addResource(resource)
        resource.velocityRV.initialRandomSource = myVelocity.initialRandomSource
    }

    override fun memberJoined(resource: MovableResource) {
        myResourcesByName[resource.name] = resource
        resource.myMovableResourcePools.add(this)
    }

    override fun memberLeft(resource: MovableResource) {
        if (myResourcesByName[resource.name] === resource) myResourcesByName.remove(resource.name)
        resource.myMovableResourcePools.remove(this)
    }

    /**
     *  Why [resources] cannot join this pool now, or null when they can. Ordinary movable pools accept any settled
     *  resource; a located depot's pool adds its location and space rules. [from] is the pool they leave;
     *  [byRelease] is true for a release into this pool; with [ignoreSpace] a depot's free space is not asked for.
     */
    internal open fun joinProblem(
        resources: Collection<MovableResource>,
        from: MovableResourcePool?,
        byRelease: Boolean,
        ignoreSpace: Boolean = false
    ): String? = null

    /** Why [resource] cannot leave this pool by a transfer now, or null when it can. */
    internal open fun transferOutProblem(resource: MovableResource): String? = null

    /** Called after [resource] has joined this pool by a transfer or a release into, before any offer. */
    internal open fun joinedDuringRun(resource: MovableResource) {}

    /** Called after [resource] has left this pool by a transfer or a release into, before any offer. */
    internal open fun leftDuringRun(resource: MovableResource) {}

    /**
     *  Why [resource] cannot move now, apart from its allocations and membership: it is moving, halted or returning
     *  home, or a request for the resource itself (not through a pool) waits for it.
     */
    internal fun movementProblem(resource: MovableResource): String? = when {
        resource.isMoving -> "it is moving."
        resource.isHalted -> "it is halted short of its destination."
        resource.isReturningHome -> "it is returning to its home base."
        resource.registeredQueues.any { q -> q.any { it.resource === resource } } ->
            "a request for the resource itself waits for it."
        else -> null
    }

    /**
     *  Why [resource] cannot move from this pool to [to] by [transfer] now, naming the first rule that fails; null
     *  when it can. [canTransfer] is the check.
     */
    fun transferProblem(resource: MovableResource, to: MovableResourcePool): String? = when {
        model.isNotRunning -> "the model is not running; between runs, set members with addResource."
        to === this -> "it would move to the pool it is in."
        !isMember(resource) -> "it is not a member of pool $name."
        to.isMember(resource) -> "it is already a member of pool ${to.name}."
        !resource.isSettled -> "it is not settled: ${resource.unsettledReason()}; a busy resource moves by a release into."
        else -> movementProblem(resource) ?: transferOutProblem(resource) ?: to.joinProblem(listOf(resource), this, byRelease = false)
    }

    /**
     *  True when [resource] may move from this pool to [to] now by [transfer]: the model is running; [to] is another
     *  pool; the resource is a member of this pool and not of [to]; it is settled; it is not moving, halted or
     *  returning home, and no request for the resource itself waits for it; and, into or out of a located depot, its
     *  location and space rules hold. [transferProblem] names the rule that fails.
     */
    fun canTransfer(resource: MovableResource, to: MovableResourcePool): Boolean = transferProblem(resource, to) == null

    /**
     *  Moves [resource] from this pool to [to] during a run, and offers it to the requests waiting for [to]. Its
     *  velocity follows [to] for the rest of the replication: its next move draws from [to]'s velocity, and the next
     *  replication from the pool it was declared in. Its location and home base are unchanged; moving it to where
     *  [to] works is the model's. Callable from an event or a process. Each replication starts from the declared
     *  members.
     *
     *  @throws IllegalArgumentException when [canTransfer] is false, naming the rule that failed
     */
    fun transfer(resource: MovableResource, to: MovableResourcePool) {
        val problem = transferProblem(resource, to)
        require(problem == null) { "Movable resource ${resource.name} cannot be transferred from pool $name to pool ${to.name}: $problem" }
        // the whole move first, so that what the depots tell their listeners sees it done
        leave(resource)
        to.join(resource)
        resource.adoptVelocitySource(to.currentVelocitySource)
        model.depotNotices.during {
            leftDuringRun(resource)
            to.joinedDuringRun(resource)
        }
        emitMembershipChange(resource, name, to.name)
        resource.reoffer(ResumeSource.REQUEST_Q_RESOURCE_POOL_RELEASE, "transfer_from=${name}_to=${to.name}")
    }

    /** The current velocity source, which a resource that joins during a run adopts. */
    internal val currentVelocitySource: RVariableIfc
        get() = myVelocity.randomSource

    override var initialDefaultMovableResourceSelectionRule: MovableResourceSelectionRuleIfc = MovableResourceSelectionRule()
        set(value) {
            require(model.isNotRunning) { "Changing the initial resource selection rule during a replication will cause replications to not have the same starting conditions" }
            field = value
        }

    /** True while [beforeReplication] restores the default rules, which is not a change made during a replication. */
    private var myRestoringRules = false

    var defaultMovableResourceSelectionRule: MovableResourceSelectionRuleIfc =
        initialDefaultMovableResourceSelectionRule
        set(value) {
            field = value
            if (model.isRunning && !myRestoringRules) {
                Model.logger.warn { "Changing the initial resource selection rule during a replication will only effect the current replication." }
            }
        }

    override var initialDefaultMovableResourceAllocationRule: MovableResourceAllocationRuleIfc =
        ClosestMovableResourceAllocationRule()
        set(value) {
            require(model.isNotRunning) { "Changing the initial resource allocation rule during a replication will cause replications to not have the same starting conditions" }
            field = value
        }

    var defaultMovableResourceAllocationRule: MovableResourceAllocationRuleIfc =
        initialDefaultMovableResourceAllocationRule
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
        defaultMovableResourceAllocationRule = initialDefaultMovableResourceAllocationRule
        defaultMovableResourceSelectionRule = initialDefaultMovableResourceSelectionRule
        myRestoringRules = false
    }

    /** For use, before calling allocate()
     *
     * @param resourceSelectionRule the resource selection rule to use for selecting the resources.
     * The null rule case just checks if any are available.
     * @return true if and only if resources can be selected according to the current resource selection rule
     * that will have sufficient amount available to fill the request
     */
    fun canAllocate(resourceSelectionRule: MovableResourceSelectionRuleIfc): Boolean {
        // this causes the selection rule to be invoked to see if movable resources are available
        return selectMovableResources(resourceSelectionRule).isNotEmpty()
    }

    /** Uses the pool's resource selection rule to select resources from those
     *  that are available that have enough units available to satisfy the request in full.
     *  If there are insufficient resources in the pool to satisfy the full amount, then
     *  the returned list will be empty.  In general, the returned list may have more
     *  units available than the requested amount.
     *
     * @param resourceSelectionRule the resource selection rule to use for selecting the resources
     * The null rule case just checks if any are available.
     * @return a list, which may be empty, that has resources that can satisfy the requested amount
     */
    protected open fun selectMovableResources(
        resourceSelectionRule: MovableResourceSelectionRuleIfc
    ): MutableList<MovableResource> {
        val availableResources = findAvailableResources()
        return resourceSelectionRule.selectMovableResources(availableResources)
    }

    /**
     *  @param requestLocation the location of the request
     *  @param resourceAllocationRule the rule to use to select a movable resource. If null, then
     *  the first available will be selected for allocation
     *  @param resourceList the list of movable resources to select from. This list must not be empty.
     */
    protected open fun selectMovableResourceForAllocation(
        requestLocation: LocationIfc,
        resourceAllocationRule: MovableResourceAllocationRuleIfc,
        resourceList: MutableList<MovableResource>
    ): MovableResource {
        require(resourceList.isNotEmpty()) { "There must be at least one movable resource available to make an allocation" }
        // this is where the allocation rule is applied
        return resourceAllocationRule.selectMovableResourceForAllocation(requestLocation, resourceList)
    }

    /**
     * It is an error to attempt to allocate a movable resource unit to an entity if there are insufficient
     * units available at the time of allocation.
     *
     * @param entity the entity that is requesting the units
     * @param allocationName an optional name for the allocation
     * @param queue the queue associated with the allocation.  That is, where the entities would have had
     * to wait if the allocation was not immediately filled
     * @param resourceSelectionRule The rule to use to select resources to allocate from
     * @param resourceAllocationRule The rule to use to determine the resources to allocate from given the selected resources
     * @return an allocation representing that the unit has been allocated to the entity. The reference
     * to this allocation is necessary in order to deallocate the allocated unit. The allocation belongs
     * to the individual movable resource that was selected, but it records this pool as the pool the
     * request was made against, so that releasing it processes the queue on the pool's behalf. Without
     * that, the release would name the individual resource and match none of the pool's waiting
     * requests, which name the pool.
     */
    internal fun allocate(
        entity: ProcessModel.Entity,
        requestLocation: LocationIfc,
        queue: RequestQ,
        resourceSelectionRule: MovableResourceSelectionRuleIfc,
        resourceAllocationRule: MovableResourceAllocationRuleIfc,
        allocationName: String? = null
    ): Allocation {
        // This causes both the selection rule and the allocation rule to be invoked
        require(hasAvailableUnits) { "The pool must have available units in order to allocate." }
        // this should select enough movable resources to meet the request based on how much they have available
        // guaranteed to select some available movable resources because of the previous check
        val list = selectMovableResources(resourceSelectionRule)
        // just in case make sure that the list has at least one movable resource
        check(list.isNotEmpty()) { "There were no movable resources selected to allocate using the current selection rule" }
        ProcessModel.logger.trace { "There were ${list.size} movable resources selected that can be allocated to the request, using the current selection rule." }
        // now determine the movable resource to allocate
        val movableResource = selectMovableResourceForAllocation(requestLocation, resourceAllocationRule, list)
        ProcessModel.logger.trace { "Movable Resource ${movableResource.name} allocated from the pool $name." }
        val allocation = movableResource.allocate(entity, 1, queue, allocationName)
        // The requests waiting in this queue are the pool's, not the member's: a request built by a
        // seize against this pool names the pool, because no member has been chosen when it queues.
        // Recording the pool here is what lets the release process the queue on the pool's behalf.
        allocation.originatingPool = this
        return allocation
    }

    /** Allocates the given member, as `memberToAllocate` chose it for a waiting request. */
    internal fun allocateMember(
        entity: ProcessModel.Entity,
        member: MovableResource,
        queue: RequestQ,
        allocationName: String? = null
    ): Allocation {
        require(member in myResources) { "Movable resource ${member.name} is not a member of pool $name" }
        val allocation = member.allocate(entity, 1, queue, allocationName)
        allocation.originatingPool = this
        return allocation
    }

    /**
     *  A trigger for a movable resource of this pool, for use in a wait for the first of several things
     *  (`waitForFirst`). As the trigger of a resource pool, for one unit. A null [requestLocation] means
     *  the entity's location when the wait starts, which is what `seize` uses by default.
     *
     *  @param queue the queue the request waits in
     *  @param requestLocation the location the request is made from
     *  @param seizePriority the priority of the yield a wait with this trigger makes before it starts
     *  @param resourceSelectionRule the rule that selects the movable resource, as for `seize`
     *  @param resourceAllocationRule the rule that allocates it, as for `seize`
     *  @param recordRenegedWait whether a request that leaves without service records its wait in the
     *  queue's time in queue
     */
    fun seizeTrigger(
        queue: RequestQ,
        requestLocation: LocationIfc? = null,
        seizePriority: Int = ProcessModel.SEIZE_PRIORITY,
        resourceSelectionRule: MovableResourceSelectionRuleIfc = defaultMovableResourceSelectionRule,
        resourceAllocationRule: MovableResourceAllocationRuleIfc = defaultMovableResourceAllocationRule,
        recordRenegedWait: Boolean = true
    ): WaitTrigger<Allocation> = MovableResourcePoolSeizeTrigger(
        this, queue, requestLocation, seizePriority, resourceSelectionRule, resourceAllocationRule, recordRenegedWait
    )

    /**
     * The member to allocate to a waiting request now, chosen by the rules and from the location its seize named
     * (or the pool's defaults), as it would be chosen if it allocated now.
     *
     * @return null when no member is available
     */
    internal fun memberToAllocate(request: ProcessModel.Entity.MovableResourcePoolRequest): MovableResource? {
        val list = selectMovableResources(request.selectionRule ?: defaultMovableResourceSelectionRule)
        if (list.isEmpty()) return null
        val location = request.requestLocation ?: return null
        return selectMovableResourceForAllocation(
            location, request.allocationRule ?: defaultMovableResourceAllocationRule, list
        )
    }

    internal fun deallocate(allocation: Allocation) {
        ProcessModel.logger.trace { "Movable Resource Pool $name is deallocating from resource ${allocation.myResource.name}" }
        allocation.myResource.deallocate(allocation)
    }

}