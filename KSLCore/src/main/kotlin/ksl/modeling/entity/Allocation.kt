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

import ksl.modeling.queue.QueueCIfc
import ksl.modeling.spatial.MovableResource
import ksl.modeling.spatial.MovableResourcePool
import java.util.concurrent.atomic.AtomicInteger

/**
 *  Allocations are created while a model runs, and KSL runs models concurrently, so a plain
 *  counter could hand the same id to allocations in different models. Atomic for the same reason
 *  as the QObject counter, and with the same caveat: the ids are unique but still shared across
 *  models rather than belonging to one.
 */
private val allocationCounter = AtomicInteger(0)

interface AllocationIfc {

    val id: Int

    /**
     *  The time that the allocation was allocated to its resource
     */
    val timeAllocated: Double

    /**
     *  The time that the allocation was deallocated
     */
    val timeDeallocated: Double

    /**
     * The total elapsed time since allocation if not yet deallocated.  If
     * deallocated, the total time between de-allocation and allocation
     */
    val totalTimeAllocated: Double

    /**
     *  An optional name for the allocation
     */
    val name: String?

    /**
     *  The amount of the allocation representing the units allocated of the resource
     */
    val amount: Int

    /**
     *  True if the allocation is currently allocated to a resource
     */
    val isAllocated: Boolean

    /**
     *  True if no units are allocated
     */
    val isDeallocated: Boolean

    /**
     *  The amount of the allocation that has been released
     */
    val amountReleased: Int

    /**
     *  The queue that held the request associated with the allocation
     */
    val queue: QueueCIfc<ProcessModel.Entity.Request>

    /**
     *  The resource associated with the allocation
     */
    val resource: ResourceCIfc

    /**
     *  How many times the holder's work was interrupted: the episodes during which units of
     *  this allocation were taken away (down in a failure, or lent to a more urgent request) under the
     *  rule `RESUME` or `RESTART`, whether or not the holder was in a delay at the time. Each separate episode of
     *  missing units counts, even when one ends and another begins in the same instant (a repair followed at once
     *  by a preemption counts twice). Zero by default, for an implementation whose units are never taken.
     */
    val timesInterrupted: Int
        get() = 0

    /** The total length of those episodes. Zero by default. */
    val timeInterrupted: Double
        get() = 0.0

    /** True while units of this allocation are missing, to a failure or a preemption. False by default. */
    val hasMissingUnits: Boolean
        get() = false
}

/**
 *  An allocation represents a distinct usage of a resource by an entity with an amount allocated.
 *  Entities can have multiple allocations for the same resource. An allocation is in response
 *  to separate requests for units. Multiple requests by the same entity for units of the
 *  resource result in multiple allocations (when filled).  An allocation is not created until
 *  the requested amount is available.
 *
 *  @param myEntity the entity associated with the allocation
 *  @param myResource the resource associated with the allocation
 *  @param theAmount the amount allocated of the resource to the entity
 *  @param myQueue the queue that the entity had to wait in when requesting the allocation
 *  @param allocationName the name of the allocation
 *  processed by the resource.
 */
class Allocation internal constructor(
    internal val myEntity: ProcessModel.Entity,
    internal val myResource: Resource,
    theAmount: Int = 1,
    internal val myQueue: RequestQ,
    allocationName: String? = null
) : AllocationIfc {
    init {
        require(theAmount >= 1) { "The initial allocation must be >= 1 " }
    }

    override val queue: QueueCIfc<ProcessModel.Entity.Request>
        get() = myQueue

    override val resource: ResourceCIfc
        get() = myResource

    /**
     *  The pool that the request was made against, when this allocation was created to satisfy a
     *  pool-level request. Null when the request named an individual resource.
     *
     *  A waiting request names what was *wanted*, and a request from a seize against a pool names
     *  the pool, not whichever member the selection rule later picked. So on release the queue has
     *  to be processed on behalf of the pool, or no waiter can ever be matched against it. The
     *  release of an allocation in ProcessModel is where this is consumed.
     */
    internal var originatingPool: AbstractResourcePool<*>? = null

    override val id = allocationCounter.incrementAndGet()

    override val timeAllocated: Double = myResource.time

    override var timeDeallocated: Double = Double.NaN
        private set

    override val totalTimeAllocated: Double
        get() {
            return if (timeDeallocated.isNaN()){
                myResource.time - timeAllocated
            } else {
                timeDeallocated - timeAllocated
            }
        }

    override var name: String? = allocationName
        private set

    override var amount: Int = theAmount
        private set(value) {
            require(value >= 0) { "The amount allocated must be >= 0" }
            field = value
        }

    override val isAllocated: Boolean
        get() = amount > 0

    override val isDeallocated: Boolean
        get() = !isAllocated

    override var amountReleased = 0
        private set

    /**
     *  Why this allocation cannot be released into the movable pool [pool] now, naming the first rule that fails;
     *  null when it can. [canReleaseInto] is the check.
     */
    fun releaseIntoProblem(pool: MovableResourcePool): String? = releaseIntoProblem(pool, ignoreSpace = false)

    /** As the public form; with [ignoreSpace] a located depot's free space is not asked for. */
    internal fun releaseIntoProblem(pool: MovableResourcePool, ignoreSpace: Boolean): String? {
        val from = originatingPool as? MovableResourcePool ?: return "it did not come from a movable resource pool."
        if (!isAllocated) return "it has been released."
        if (pool === from) return null
        val member = myResource as MovableResource
        val others = member.allocations().filter { it !== this }
        if (others.isNotEmpty()) return "${member.name} holds other allocations and would stay busy."
        if (member.myPromisedUnits > 0) return "${member.name} has units promised to a reservation."
        if (member.loans.isNotEmpty()) return "${member.name} has units on loan."
        if (member.waitingPreemptors.isNotEmpty()) return "preemptors are waiting for ${member.name}."
        from.movementProblem(member)?.let { return it }
        if (pool.isMember(member)) return "${member.name} is already a member of pool ${pool.name}."
        return pool.joinProblem(listOf(member), from, byRelease = true, ignoreSpace = ignoreSpace)
    }

    /**
     *  True when this allocation may be released into the movable pool [pool] now: it came from a movable pool and
     *  is not released; and either [pool] is that pool (an ordinary release) or the resource holds no other
     *  allocation, no units promised to a reservation, no loans and no waiting preemption claimants, is not moving,
     *  halted or returning home, has no request for itself waiting, and is not already in [pool]; into a located
     *  depot, it is at the depot's location and the depot has a space for it. [releaseIntoProblem] names the rule.
     */
    fun canReleaseInto(pool: MovableResourcePool): Boolean = releaseIntoProblem(pool) == null

    internal fun deallocate(){
        // an interruption still open at the release ends with it, and units coming back later have no
        // holder to return to
        if (missingUnits > 0) {
            timeInterrupted += myResource.time - myInterruptedSince
            myInterruptedSince = Double.NaN
            missingByFailure = 0
            missingByLoan = 0
            freezeRestart = false
            // The allocation no longer holds its holder's delay. The holder cannot release while its delay
            // is held, so this is a release by another entity, or the holder's termination: the delay goes
            // on when nothing else holds it, except for a terminated process, whose delay is over.
            myEntity.removeFreezeReason(this, null)
        }
        amountReleased = amount
        amount = 0
        timeDeallocated = myResource.time
    }

    /** Units of this allocation down in a failure. */
    internal var missingByFailure: Int = 0
        private set

    /** Units of this allocation lent to a more urgent request. */
    internal var missingByLoan: Int = 0
        private set

    /** Units of this allocation taken away, for either reason. */
    internal val missingUnits: Int
        get() = missingByFailure + missingByLoan

    /** The action that took the units asked for a restart. */
    internal var freezeRestart: Boolean = false
        private set

    override var timesInterrupted: Int = 0
        private set

    override var timeInterrupted: Double = 0.0
        private set

    private var myInterruptedSince: Double = Double.NaN

    override val hasMissingUnits: Boolean
        get() = missingUnits > 0

    /**
     *  Units of this allocation go missing under [rule], which is `RESUME` or `RESTART` (under `FINISH`
     *  nothing is taken from a holder). When the first go missing, an interruption starts and the holder's
     *  delay, if it is in one that depends on this allocation, gains a reason to freeze.
     */
    internal fun unitsGoMissing(byFailure: Int, byLoan: Int, rule: InterruptRule) {
        require(rule != InterruptRule.FINISH) { "Under FINISH nothing is taken from the holder of allocation $id." }
        check(isAllocated) { "Allocation $id has been released; no units of it can go missing." }
        require(byFailure >= 0 && byLoan >= 0) { "The units going missing from allocation $id must be >= 0." }
        val before = missingUnits
        missingByFailure += byFailure
        missingByLoan += byLoan
        check(missingUnits <= amount) { "Allocation $id would have $missingUnits units missing of $amount." }
        if (missingUnits == 0) return
        freezeRestart = freezeRestart || rule == InterruptRule.RESTART
        if (before == 0) {
            timesInterrupted++
            myInterruptedSince = myResource.time
        }
        if (before == 0 || rule == InterruptRule.RESTART) {
            myEntity.addFreezeReason(this, freezeRestart, if (byFailure > 0) InterruptCause.FAILURE else InterruptCause.PREEMPTION)
        }
        // then the waits on this allocation's interrupted trigger, with the cause of this taking
        if (before == 0) {
            claimTriggers(onRestore = false, value = if (byFailure > 0) InterruptCause.FAILURE else InterruptCause.PREEMPTION)
        }
    }

    /**
     *  Units of this allocation come back. When the last return, the interruption ends and the reason it
     *  gave the holder's delay is removed, which reschedules the delay if it was the last reason.
     */
    internal fun unitsComeBack(byFailure: Int, byLoan: Int) {
        require(byFailure >= 0 && byLoan >= 0) { "The units coming back to allocation $id must be >= 0." }
        // the interruption of a released allocation ended at its release
        if (isDeallocated) return
        val before = missingUnits
        missingByFailure -= byFailure
        missingByLoan -= byLoan
        check(missingByFailure >= 0 && missingByLoan >= 0) { "Allocation $id had fewer units missing than came back." }
        if (before > 0 && missingUnits == 0) {
            timeInterrupted += myResource.time - myInterruptedSince
            myInterruptedSince = Double.NaN
            freezeRestart = false
            myEntity.removeFreezeReason(this, null)
            // while the resource settles a repair or a failing release the units can be taken again in the same
            // call; it then claims the restored trigger itself, once settled, if the units are still back
            if (!myResource.holdRestoredClaim(this)) claimTriggers(onRestore = true, value = Unit)
        }
    }

    /** Claims the waits on the restored trigger when this allocation is still held and has no units missing. */
    internal fun claimRestoredIfWhole() {
        if (isAllocated && missingUnits == 0) claimTriggers(onRestore = true, value = Unit)
    }

    /**
     *  Lent units of this allocation come back, [down] of them still down in a failure of the resource,
     *  which takes them under [rule]. The units move from lent to down at once, so the count of missing
     *  units never passes through none: the holder's delay stays held, and the restored trigger does not
     *  fire, until the repair returns them. With none down, or no failure taking units, it is an ordinary
     *  return.
     */
    internal fun loanComesBack(back: Int, down: Int, rule: InterruptRule?) {
        require(down in 0..back) { "Of the $back units coming back to allocation $id, $down cannot be down." }
        if (down == 0 || rule == null || rule == InterruptRule.FINISH) {
            unitsComeBack(byFailure = 0, byLoan = back)
            return
        }
        if (isDeallocated) return
        missingByLoan -= back
        check(missingByLoan >= 0) { "Allocation $id had fewer units lent than came back." }
        missingByFailure += down
        // the interruption goes on, now for the failure; a restart it asks for dominates
        freezeRestart = freezeRestart || rule == InterruptRule.RESTART
        if (rule == InterruptRule.RESTART) myEntity.addFreezeReason(this, freezeRestart, InterruptCause.FAILURE)
    }

    /**
     *  Lent units of this allocation pass from their borrower to another, taking them under [rule]. They stay
     *  missing, so the holder's delay stays held and nothing is told; a restart the new taking asks for
     *  dominates, as when units go missing.
     */
    internal fun loanPassesOn(rule: InterruptRule) {
        require(rule != InterruptRule.FINISH) { "Under FINISH nothing is taken from the holder of allocation $id." }
        if (isDeallocated) return
        check(missingByLoan > 0) { "Allocation $id has no units lent to pass on." }
        if (rule == InterruptRule.RESTART) {
            freezeRestart = true
            myEntity.addFreezeReason(this, freezeRestart, InterruptCause.PREEMPTION)
        }
    }

    /** The waits on this allocation's triggers, in the order they registered. */
    internal val myTriggerRegistrations: MutableList<AllocationRegistration> = mutableListOf()

    /** Why units of this allocation are missing now: a failure if any are down in one, else a preemption. */
    internal val currentCause: InterruptCause
        get() = if (missingByFailure > 0) InterruptCause.FAILURE else InterruptCause.PREEMPTION

    /** Refuses a wait on one of this allocation's triggers once it has been released: the wait would never end. */
    internal fun requireHeldForTrigger(onRestore: Boolean) {
        require(isAllocated) {
            "Allocation $id of ${myResource.name} has been released (isAllocated is false); a wait on its " +
                    "${if (onRestore) "restored" else "interrupted"} trigger would never end. Use the triggers of an allocation that is held."
        }
    }

    /** Registers a wait on one of this allocation's triggers; a released allocation refuses it. */
    internal fun registerTrigger(trigger: WaitTrigger<*>, group: WaitGroup, onRestore: Boolean): AllocationRegistration {
        requireHeldForTrigger(onRestore)
        val registration = AllocationRegistration(trigger, group, this, onRestore)
        myTriggerRegistrations.add(registration)
        return registration
    }

    /**
     *  Claims the waits on this allocation's interrupted trigger ([onRestore] false) or restored trigger
     *  ([onRestore] true), in the order they registered. A copy is walked, since a claim releases the
     *  wait's other registrations, which may be in this list.
     */
    private fun claimTriggers(onRestore: Boolean, value: Any?) {
        // a release made while the replication's entities are terminated claims nothing: every waiter is
        // about to be terminated too, and no resume can be scheduled once the run has ended
        if (myResource.isRunEnded) return
        for (registration in myTriggerRegistrations.toList()) {
            // a held registration keeps its place until it is released, and leaves with the wait
            if (registration.onRestore != onRestore || registration.isReleased || registration.isHeld) continue
            myTriggerRegistrations.remove(registration)
            registration.claimWait(value, ResumeSource.ALLOCATION, ProcessModel.RESUME_PRIORITY)
        }
    }

    /**
     *  A trigger for `waitForFirst` that fires when units of this allocation go missing, to a failure or a
     *  preemption, with the cause as its value; at once if units are missing already. Any entity may wait
     *  on it, not only the holder. A wait on it ends by its other triggers or its time limit if the
     *  allocation is released first, and a released allocation's trigger cannot be waited on.
     */
    fun interruptedTrigger(): WaitTrigger<InterruptCause> = InterruptedTrigger(this)

    /**
     *  A trigger for `waitForFirst` that fires when all the missing units of this allocation have come
     *  back; at once if none are missing. At a repair, and at a release that ends a loan in the instant a
     *  failure falls due, it fires only if the units are still back once that step is done: a waiting
     *  preemptor that takes them again at the repair does not wake the holder. A `preempt` made later in the
     *  same instant can still take them before the holder runs, so a holder that goes on with its work after
     *  the trigger should do so in a loop, as the entity guide shows ("...react to a failure or
     *  preemption"): a `delayOrInterrupt` called while units are missing returns at once with nothing done.
     *  Any entity may wait on it, not only the holder. A wait on it ends by its other triggers or its time
     *  limit if the allocation is released first, and a released allocation's trigger cannot be waited on.
     */
    fun restoredTrigger(): WaitTrigger<Unit> = RestoredTrigger(this)

    override fun toString(): String {
        val sb = StringBuilder()
        sb.append("Entity ")
        sb.append(myEntity.id)
        sb.append(" holds ")
        sb.append(amount)
        sb.append(" units of resource ")
        sb.append(myResource.name)
        return sb.toString()
    }
}