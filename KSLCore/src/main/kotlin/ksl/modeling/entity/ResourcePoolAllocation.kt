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
import ksl.simulation.KSLEvent
import java.util.concurrent.atomic.AtomicInteger

/**
 *  Atomic for the reason the resource allocation counter is: allocations are made while a model
 *  runs, and models run concurrently, so a plain counter repeated ids across them.
 */
private val allocationCounter = AtomicInteger(0)

/**
 *  An allocation represents a distinct usage of a resource by an entity with an amount allocated.
 *  Entities can have multiple allocations for the same resource. An allocation is in response
 *  to separate requests for units. Multiple requests by the same entity for units of the
 *  resource result in multiple allocations (when filled).  An allocation is not created until
 *  the requested amount is available.
 */
class ResourcePoolAllocation(
    val entity: ProcessModel.Entity,
    val resourcePool: ResourcePool,
    theAmount: Int = 1,
    val queue: RequestQ,
    allocationName: String? = null
) {
    init {
        require(theAmount >= 1) { "The initial allocation must be >= 1 " }
    }

    val id : Int = allocationCounter.incrementAndGet()

    var allocationPriority: Int = KSLEvent.DEFAULT_PRIORITY - 8

    internal val myAllocations: MutableList<Allocation> = mutableListOf()
    val allocations: List<Allocation>
        get() = myAllocations

    /**
     *  The time that the allocation was allocated to the pool
     */
    val timeAllocated: Double = resourcePool.time

    /**
     *  The time that the allocation was released with `release` of the pool allocation; NaN until then
     */
    var timeDeallocated: Double = Double.NaN
        internal set

    /**
     *  An optional name for the allocation
     */
    var name: String? = allocationName
        private set

    /**
     *  The amount of the allocation representing the units allocated of the pool; zero once it is released with `release` of the pool allocation
     */
    var amount: Int = theAmount
        internal set(value) {
            require(value >= 0) { "The amount allocated must be >= 0" }
            field = value
        }

    /** True once the pool allocation, or any of its member allocations on its own, has been released. */
    val isReleased: Boolean
        get() = amount == 0 || myAllocations.any { !it.isAllocated }

    /**
     *  Why this allocation cannot be released into [pool] now, naming the first rule that fails; null when it can.
     *  [canReleaseInto] is the check.
     */
    fun releaseIntoProblem(pool: ResourcePool): String? = releaseIntoProblem(pool, ignoreSpace = false)

    /** As the public form; with [ignoreSpace] a depot's free space is not asked for, as `returnTo` waits for it. */
    internal fun releaseIntoProblem(pool: ResourcePool, ignoreSpace: Boolean): String? {
        if (amount == 0) return "it has been released."
        myAllocations.firstOrNull { !it.isAllocated }?.let {
            return "its allocation of ${it.myResource.name} was released on its own."
        }
        if (pool === resourcePool) return null
        val members = myAllocations.map { it.myResource }.distinct()
        for (member in members) {
            val others = member.allocations().filter { a -> myAllocations.none { it === a } }
            if (others.isNotEmpty()) return "member ${member.name} holds other allocations and would stay busy."
            if (member.myPromisedUnits > 0) return "member ${member.name} has units promised to a reservation."
            if (member.loans.isNotEmpty()) return "member ${member.name} has units on loan."
            if (member.waitingPreemptors.isNotEmpty()) return "preemptors are waiting for member ${member.name}."
            if (member is MovableResource || member is GuidedTransporter) {
                return "member ${member.name} is a ${member::class.simpleName}, which moves only between pools of its own kind."
            }
            if (pool.isMember(member)) return "member ${member.name} is already a member of pool ${pool.name}."
        }
        return pool.joinProblem(members, resourcePool, byRelease = true, ignoreSpace = ignoreSpace)
    }

    /**
     *  True when this allocation may be released into [pool] now: it is not released, nor any of its member
     *  allocations on its own; and either [pool] is the allocation's own pool (an ordinary release) or, for every
     *  member it covers, the release leaves the member holding no allocation, the member has no units promised to a
     *  reservation, no loans and no waiting preemption claimants, it is not a movable resource or guided
     *  transporter, and it is not already in [pool]; and, for a depot's pool, the depot's space rules hold.
     *  [releaseIntoProblem] names the rule that fails.
     */
    fun canReleaseInto(pool: ResourcePool): Boolean = releaseIntoProblem(pool) == null

    override fun toString(): String {
        val sb = StringBuilder()
        sb.append("Entity ")
        sb.append(entity.id)
        sb.append(" holds ")
        sb.append(amount)
        sb.append(" units of resource pool ")
        sb.append(resourcePool.name)
        return sb.toString()
    }
}