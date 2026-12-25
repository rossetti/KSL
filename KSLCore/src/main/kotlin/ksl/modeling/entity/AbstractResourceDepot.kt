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

import ksl.controls.ControlType
import ksl.controls.KSLControl
import ksl.modeling.queue.Queue
import ksl.modeling.queue.QueueCIfc
import ksl.modeling.variable.TWResponse
import ksl.modeling.variable.TWResponseCIfc
import ksl.simulation.ModelElement

/** A depot's own pool, which refers back to its depot. */
internal interface DepotPoolIfc {
    val depot: AbstractResourceDepot
}

/**
 *  A station with a number of spaces and its own pool, where idle resources are kept. Processes take a resource
 *  from it and return one into it, waiting for a resource or for a space. A resource is at the depot when it is a
 *  member of the depot's pool and holds no allocation (idle, failed or inactive); it then holds a space. A member
 *  that is taken holds no space, and stays a member until it is returned to another depot or released into another
 *  pool. A depot's member belongs to that depot alone, and is used only through the depot.
 *
 *  The depot keeps its own record of the resources at it. Its statistics, over the replication, give the resources
 *  at the depot and the spaces free over time, and its two queues the waits for a resource and for a space.
 *  Returning entities are served first come, first served: when a space frees, it is reserved for the first one
 *  waiting before that entity is resumed, so that nothing arriving at the same instant takes it first.
 *
 *  This base holds what both depots share; `ResourceDepot` holds ordinary resources and `MovableResourceDepot`
 *  movable resources at a location.
 *
 *  @param parent the parent model element
 *  @param spaces the number of spaces, at least 1
 *  @param name the name of the depot
 */
abstract class AbstractResourceDepot internal constructor(
    parent: ModelElement,
    spaces: Int,
    name: String? = null
) : ModelElement(parent, name) {

    init {
        require(spaces >= 1) { "A depot needs at least one space; $spaces were given for depot ${this.name}." }
    }

    /**
     *  The number of spaces, each for one resource. Set between runs; a scenario may change it. The resources added
     *  before the run must fit at the start of each replication.
     */
    @set:KSLControl(controlType = ControlType.INTEGER, lowerBound = 1.0)
    var spaces: Int = spaces
        set(value) {
            require(model.isNotRunning) { "The spaces of depot $name cannot be changed while the model is running." }
            require(value >= 1) { "A depot needs at least one space; $value were given for depot $name." }
            field = value
        }

    /** The depot's own pool. */
    internal abstract val depotPool: AbstractResourcePool<*>

    /** The queue the take requests wait in, as a seize's requests wait. */
    internal val myTakeQueue: RequestQ = RequestQ(this, "${this.name}:TakeQ")

    /** The entities waiting to take a resource from the depot. */
    val takeQueue: QueueCIfc<ProcessModel.Entity.Request>
        get() = myTakeQueue

    /** The entities waiting for a space to return a resource into the depot. */
    internal val myReturnQueue: Queue<ProcessModel.Entity> = Queue(this, "${this.name}:ReturnQ")

    /** The entities waiting for a space to return a resource into the depot, first come, first served. */
    val returnQueue: QueueCIfc<ProcessModel.Entity>
        get() = myReturnQueue

    private val myNumAtDepot: TWResponse = TWResponse(this, "${this.name}:NumAtDepot")

    /** The number of resources at the depot over time; above [spaces] only after a terminated taker's return. */
    val numAtDepot: TWResponseCIfc
        get() = myNumAtDepot

    private val myNumFreeSpaces: TWResponse = TWResponse(this, "${this.name}:NumFreeSpaces")

    /** The spaces neither holding a resource nor reserved for a returning entity, over time; never below zero. */
    val numFreeSpaces: TWResponseCIfc
        get() = myNumFreeSpaces

    /** The resources at the depot now, in the order they came. */
    private val myAtDepot: LinkedHashSet<Resource> = linkedSetOf()

    /** The spaces reserved for returning entities that have been resumed and have not yet returned. */
    private var myReserved: Int = 0

    /** Resources that came back over the spaces and are still counted beyond them. */
    private var myArrivedOver: Int = 0

    /** The waiting returns, first come, first served. */
    private val myReturns: MutableList<ReturnRegistration> = mutableListOf()

    private val myChangeListeners: MutableList<(AbstractResourceDepot) -> Unit> = mutableListOf()

    /** The number of resources at the depot now. */
    val numAtDepotNow: Int
        get() = myAtDepot.size

    /** The spaces reserved now for returning entities that have been resumed and have not yet returned. */
    val numReservedSpaces: Int
        get() = myReserved

    /** The spaces neither holding a resource nor reserved now; never below zero. */
    val numFreeSpacesNow: Int
        get() = maxOf(0, spaces - myAtDepot.size - myReserved)

    /** True when [resource] is at the depot now. */
    fun isAtDepot(resource: ResourceCIfc): Boolean = myAtDepot.any { it === resource }

    /** The resources at the depot now, read-only, in the order they came. */
    internal val atDepotResources: List<Resource>
        get() = myAtDepot.toList()

    /** True when a resource at the depot can be taken now. */
    abstract fun hasResource(): Boolean

    /** True when a space is free and no returning entity waits for one, so a return now would not wait. */
    fun hasFreeSpace(): Boolean = numFreeSpacesNow > 0 && myReturns.none { !it.isReleased && !it.isHeld }

    /**
     *  Adds [listener], told after every change of the number at the depot, in the event that made it. A model that
     *  keeps its own statistics over a window, or starts work when a depot runs low, uses it.
     */
    fun addAtDepotChangeListener(listener: (AbstractResourceDepot) -> Unit) {
        myChangeListeners.add(listener)
    }

    /** Removes a listener added with [addAtDepotChangeListener]. */
    fun removeAtDepotChangeListener(listener: (AbstractResourceDepot) -> Unit) {
        myChangeListeners.remove(listener)
    }

    /**
     *  Counts the pool's members as the resources at the depot, with nothing reserved and no one returning: the state
     *  after the pool restores its declared members, before each replication and after the experiment.
     */
    internal fun recount() {
        myAtDepot.clear()
        for (r in depotPool.resources) myAtDepot.add(r as Resource)
        myReserved = 0
        myArrivedOver = 0
        myReturns.clear()
    }

    override fun initialize() {
        // after the pools restored their members (in beforeReplication): every member is settled now
        recount()
        require(myAtDepot.size <= spaces) {
            "Depot $name starts with ${myAtDepot.size} resources but has only $spaces spaces."
        }
        updateCounts(tell = false)
    }

    private fun updateCounts(tell: Boolean = true) {
        myNumAtDepot.value = myAtDepot.size.toDouble()
        myNumFreeSpaces.value = numFreeSpacesNow.toDouble()
        if (!tell) return
        val notices = model.depotNotices
        if (notices.isDeferring) notices.defer(this) else tellListeners()
    }

    private fun tellListeners() {
        for (listener in myChangeListeners.toList()) listener(this)
    }

    /** Tells the listeners and serves the returning entities, after a move whose notices were deferred. */
    internal fun afterDeferredMove() {
        tellListeners()
        serveReturns()
    }

    /** [resource] is at the depot now; counted at once, even over the spaces. */
    internal fun arrive(resource: Resource) {
        if (isAtDepot(resource)) return
        // a terminated taker's resource comes back even with no free space
        if (myAtDepot.size + myReserved >= spaces) myArrivedOver++
        myAtDepot.add(resource)
        updateCounts()
    }

    /** [resource] is no longer at the depot; the space it held is served to a waiting returning entity. */
    internal fun depart(resource: Resource) {
        if (!myAtDepot.removeIf { it === resource }) return
        if (myArrivedOver > 0) myArrivedOver--
        updateCounts()
        // when deferring, the space is served once the move is complete
        if (!model.depotNotices.isDeferring) serveReturns()
    }

    /** A resource joined the pool during a replication by a transfer or a release into: at the depot when settled. */
    internal fun joinedDuringRun(resource: Resource) {
        if (resource.allocations().isEmpty()) arrive(resource)
    }

    /** A resource left the pool during a replication: its space frees if it was at the depot. */
    internal fun leftDuringRun(resource: Resource) {
        depart(resource)
    }

    /**
     *  Why a process may not release [resource], a member taken from this depot, here now; null when it may. The
     *  ordinary depot asks for a free space; a located depot also asks that the resource be at its location.
     */
    internal open fun releaseProblem(resource: Resource): String? = spaceProblem(1)

    /** Why [count] resources cannot have a space now, or null when they can. */
    internal fun spaceProblem(count: Int): String? =
        if (numFreeSpacesNow >= count) null
        else "depot $name has $numFreeSpacesNow free spaces for $count resources (${myAtDepot.size} at the depot, " +
                "$myReserved reserved, $spaces spaces); a process waits for a space with returnTo."

    /** Takes a waiting return out of the line, recording its wait when [record]. */
    internal fun leaveReturnLine(registration: ReturnRegistration, record: Boolean) {
        myReturns.remove(registration)
        val entity = registration.group.entity
        if (myReturnQueue.contains(entity)) {
            val stats = record && myReturnQueue.waitTimeStatOption
            if (stats) registration.group.noteRecorded(registration.trigger, myReturnQueue.name)
            myReturnQueue.remove(entity, stats)
        }
    }

    /** Puts a return in the line; it waits there until a space frees for it. */
    internal fun joinReturnLine(registration: ReturnRegistration) {
        myReturns.add(registration)
        myReturnQueue.enqueue(registration.group.entity)
        // the queue's listeners may have ended the wait as it entered
        if (registration.isReleased) leaveReturnLine(registration, record = false)
    }

    /**
     *  Serves the line while spaces are free: for the first return waiting, reserves a space and then claims its
     *  wait; a claim that fails returns the reservation and the next is tried. Reserving first means that whatever
     *  the claim sets off sees the space as taken.
     */
    internal fun serveReturns() {
        // first come, first served; a returning entity whose wait cannot be claimed is passed over for the next
        for (next in myReturns.toList()) {
            if (numFreeSpacesNow <= 0 || executive.isEnded) return
            if (next.isReleased || next.isHeld || next.hasReservation) continue
            myReserved++
            next.hasReservation = true
            updateCounts(tell = false)
            if (next.claimWait(null, ResumeSource.HOLD_QUEUE, next.returnTrigger.returnPriority)) {
                leaveReturnLine(next, record = true)
            } else {
                myReserved--
                next.hasReservation = false
                updateCounts(tell = false)
            }
        }
    }

    /** A reserved space is about to be used by its returning entity's release, which counts it at once. */
    internal fun useReservation(registration: ReturnRegistration) {
        if (!registration.hasReservation) return
        registration.hasReservation = false
        myReserved--
        updateCounts(tell = false)
    }

    /** A reservation not used (its entity was terminated) goes back, and the space serves the next return. */
    internal fun giveBackReservation(registration: ReturnRegistration) {
        if (!registration.hasReservation) return
        registration.hasReservation = false
        myReserved--
        updateCounts(tell = false)
        serveReturns()
    }

    /** For the invariant checks: what the depot's own records say is wrong, or null. */
    internal fun invariantProblem(): String? {
        for (r in myAtDepot) {
            if (!depotPool.isMember(r)) return "resource ${r.name} is counted at depot $name but is not a member of its pool"
            if (r.allocations().isNotEmpty()) return "resource ${r.name} is counted at depot $name but is allocated"
        }
        if (myAtDepot.size + myReserved > spaces + myArrivedOver) {
            return "depot $name has ${myAtDepot.size} at the depot and $myReserved reserved for $spaces spaces"
        }
        return null
    }
}

/**
 *  A wait for a space at a depot to return a resource. Fires at once when a space is free and no returning entity
 *  waits; otherwise the entity waits in the depot's return queue until a space is reserved for it.
 */
internal class ReturnTrigger(
    val depot: AbstractResourceDepot,
    val holder: ProcessModel.Entity,
    val returnPriority: Int,
    val recordRenegedWait: Boolean,
    private val problem: () -> String?,
    private val release: (ProcessModel.Entity.ProcessCoroutine) -> Unit
) : WaitTrigger<Unit>() {

    override fun validate(entity: ProcessModel.Entity) {
        require(entity === holder) {
            "Entity ${entity.id} cannot return a resource that entity ${holder.id} holds into depot ${depot.name}."
        }
        problem()?.let { throw IllegalArgumentException("The resource cannot be returned into depot ${depot.name}: $it") }
        // checked even when a space is free, so that the refusal does not depend on whether the entity must wait
        check(entity.isNotQueued) {
            "Entity ${entity.id} is in queue ${entity.queue?.name} and cannot wait in depot ${depot.name}'s return queue; " +
                "remove it from its queue before returnTo. entity.isQueued is the check."
        }
    }

    override fun canFireNow(entity: ProcessModel.Entity): Boolean = depot.hasFreeSpace()

    override fun fireNow(process: ProcessModel.Entity.ProcessCoroutine, suspensionName: String?) {
        release(process)
    }

    override fun register(group: WaitGroup): Registration {
        val registration = ReturnRegistration(this, group)
        depot.joinReturnLine(registration)
        return registration
    }

    /** Releases into the depot with the space reserved for it: no other space is asked for. */
    internal fun completeRelease(process: ProcessModel.Entity.ProcessCoroutine) {
        process.myReservedRelease = true
        try {
            release(process)
        } finally {
            process.myReservedRelease = false
        }
    }

    override fun toString(): String = "ReturnTrigger(${depot.name})"
}

internal class ReturnRegistration(
    val returnTrigger: ReturnTrigger,
    group: WaitGroup
) : Registration(returnTrigger, group) {

    /** True while a space at the depot is reserved for this return. */
    var hasReservation: Boolean = false

    override fun onReleaseAsLoser() {
        returnTrigger.depot.leaveReturnLine(this, returnTrigger.recordRenegedWait)
        returnTrigger.depot.giveBackReservation(this)
    }

    override fun onReleaseOnTermination() {
        returnTrigger.depot.leaveReturnLine(this, record = false)
        returnTrigger.depot.giveBackReservation(this)
    }

    override suspend fun ProcessModel.Entity.ProcessCoroutine.afterWinningResume(): AfterResume {
        markReleased()
        returnTrigger.depot.leaveReturnLine(this@ReturnRegistration, record = false)
        // the reserved space becomes a free one, which the release then takes
        returnTrigger.depot.useReservation(this@ReturnRegistration)
        try {
            returnTrigger.completeRelease(this)
        } catch (e: IllegalArgumentException) {
            // something changed while the entity waited (a preemptor came to wait for the resource, for example):
            // the release is refused, and the space it would have filled goes to the next returning entity
            returnTrigger.depot.serveReturns()
            throw e
        }
        return AfterResume.Value(Unit)
    }
}

/**
 *  Throws when [resource] belongs to a depot and [entity] does not hold it: a depot's member moves only while it is
 *  taken, so that a resource counted at a depot is there. `entity.isUsing(resource)` is the check.
 */
internal fun requireHeldIfAtDepot(entity: ProcessModel.Entity, resource: Resource) {
    val depot = resource.depot ?: return
    require(entity.isUsing(resource)) {
        "Movable resource ${resource.name} belongs to depot ${depot.name}, and entity_id = ${entity.id} does not " +
                "hold it; take it from the depot first (entity.isUsing(resource) is the check)."
    }
}

/**
 *  Holds back what depots tell their listeners while a resource moves between pools, so that a listener of either
 *  depot sees the move complete: the resource counted at the depot it went to and not at the one it left. Each model
 *  has its own, so that models running at the same time on different threads share nothing.
 */
internal class DepotNotices {
    private var myPending: MutableList<AbstractResourceDepot>? = null

    val isDeferring: Boolean
        get() = myPending != null

    fun defer(depot: AbstractResourceDepot) {
        val pending = myPending ?: return
        if (pending.none { it === depot }) pending.add(depot)
    }

    /** Runs [move], then tells each depot it changed, in the order they changed. */
    fun <T> during(move: () -> T): T {
        if (myPending != null) return move()
        val pending = mutableListOf<AbstractResourceDepot>()
        myPending = pending
        val result = try {
            move()
        } finally {
            myPending = null
        }
        for (depot in pending) depot.afterDeferredMove()
        return result
    }
}
