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
import ksl.modeling.variable.AggregateTWResponse
import ksl.modeling.variable.DefaultReportingOptionIfc
import ksl.modeling.variable.TWResponseCIfc
import ksl.simulation.KSLEvent
import ksl.simulation.ModelElement

/**
 * What a decrease in a resource's capacity does to units that are busy when it is requested.
 */
enum class CapacityChangeRule {
    /**
     * The idle units are taken at once; the rest of the decrease waits for busy units to be released,
     * which go to the change rather than to waiting requests. The change lasts its full duration from
     * when it has all its units, so later changes shift in time.
     */
    WAIT,

    /**
     * The decrease takes effect at once. Busy units finish their current allocation, and as they are
     * released they are given to the change rather than to waiting requests. A later increase applies
     * immediately.
     */
    IGNORE
}

interface ResourceWithQCIfc : ResourceCIfc {
    val waitingQ: QueueCIfc<ProcessModel.Entity.Request>

    /**
     * The number waiting and in service
     */
    val wip: TWResponseCIfc

    /**
     * Tells the resource to listen and react to capacity changes in the supplied
     * schedule.  The model cannot be running when changing the schedule.
     *
     * @param schedule the schedule to use
     * @param changeRule the rule to follow. By default, it is CapacityChangeRule.IGNORE.
     */
    fun useSchedule(schedule: CapacitySchedule, changeRule: CapacityChangeRule = CapacityChangeRule.IGNORE)
}

/**
 *  The request queue notification rule for controlling the order
 *  in which queues are notified for processing requests after a capacity change.
 */
fun interface RequestQueueNotificationRuleIfc {
    fun ruleIterator(set: Set<RequestQ>): Iterator<RequestQ>
}

/**
 *  The default: units freed on a resource go to the waiting request that entered its queue first, across
 *  every queue that may hold a request for the resource, whether the request names the resource or a pool
 *  the resource belongs to. Each queue still offers its requests in its own discipline.
 *
 *  The resource applies this order itself, request by request, which an order of queues cannot express.
 *  Its iterator, for anyone who calls it directly, gives the queues in the order they were registered.
 */
object DefaultRequestQueueNotificationRule : RequestQueueNotificationRuleIfc {
    override fun ruleIterator(set: Set<RequestQ>): Iterator<RequestQ> {
        return set.iterator()
    }
}

/**
 *  Offers freed units queue by queue, in the order the queues were registered on the resource, each queue
 *  taking what it can before the next is offered anything. This was the default before R1.8; set it as a
 *  resource's `requestQNotificationRule` to reproduce results from that order.
 */
object RegistrationOrderNotificationRule : RequestQueueNotificationRuleIfc {
    override fun ruleIterator(set: Set<RequestQ>): Iterator<RequestQ> {
        return set.iterator()
    }
}

/**
 *  A resource is considered busy if at least 1 unit is allocated.  A resource is considered idle if no
 *  units have been allocated. The capacity can be changed during a replication; however, the capacity of
 *  every replication starts at the same initial capacity.
 *
 *  A resource is considered inactive if all of its units of capacity are inactive. That is, a resource is
 *  inactive if its capacity is zero and there are no busy units.  Capacity can only become 0 via the use of a CapacitySchedule or
 *  via the use of a CapacityChangeNotice.  A resource that is inactive can be seized.  If a request for units occurs
 *  when the resource is inactive, the request waits (as usual) until it can be fulfilled.
 *
 *  Define b(t) as the number of units allocated and c(t) as the current capacity of the resource at time t.
 *
 *  If (b(t) = 0 and c(t) = 0) then the resource is considered inactive
 *  If b(t) > 0 and c(t) >= 0, then the resource is busy
 *  If b(t) = 0 and c(t) > 0, then the resource is idle
 *
 *  Note that a resource may be busy when the capacity is 0 because of the timing of capacity changes.
 *
 * @param parent the containing model element
 * @param capacity the capacity for the resource at the beginning of each replication, must be at least 1
 * @param name the name for the resource
 * @param queue the queue for waiting entities. If a request for units cannot immediately be met, then this is where
 * the request waits.  If a queue is not supplied, a default queue will be created.  Supplying a queue allows
 * resources to share request queues.
 */
open class ResourceWithQ @JvmOverloads constructor(
    parent: ModelElement,
    name: String? = null,
    capacity: Int = 1,
    queue: RequestQ? = null,
) : Resource(parent, name, capacity), ResourceWithQCIfc {

    /**
     * Holds the entities that are waiting for allocations of the resource's units
     */
    internal val myWaitingQ: RequestQ = queue ?: RequestQ(this, "${this.name}:Q")

    /**
     *  A trigger for units of this resource, waiting in its own queue, for use in a wait for the first
     *  of several things (`waitForFirst`). As the form of `Resource` that takes a queue.
     *
     *  @param amountNeeded the number of units wanted; at least 1
     *  @param seizePriority the priority of the yield a wait with this trigger makes before it starts
     *  @param recordRenegedWait whether a request that leaves without service records its wait in the
     *  queue's time in queue
     */
    fun seizeTrigger(
        amountNeeded: Int = 1,
        seizePriority: Int = ProcessModel.SEIZE_PRIORITY,
        recordRenegedWait: Boolean = true
    ): WaitTrigger<Allocation> = seizeTrigger(amountNeeded, seizePriority, myWaitingQ, recordRenegedWait)

    init {
        registerCapacityChangeQueue(myWaitingQ)
    }
    override val waitingQ: QueueCIfc<Entity.Request>
        get() = myWaitingQ

    /**
     *  The number waiting plus number in service: Q(t) + B(t)
     */
    protected val myWIP: AggregateTWResponse = AggregateTWResponse(this, "${this.name}:WIP")

    override val wip: TWResponseCIfc
        get() = myWIP

    init {
        myWIP.observe(myWaitingQ.numInQ)
        myWIP.observe(myNumBusy)
    }

    /** True when this resource made its own queue; a queue given to it is governed by whoever made it. */
    private val myOwnsQueue: Boolean = queue == null

    override fun ownReportableStatistics(): List<DefaultReportingOptionIfc> =
        super.ownReportableStatistics() + listOf(myWIP) + if (myOwnsQueue) {
            listOf(myWaitingQ.numInQ as DefaultReportingOptionIfc, myWaitingQ.timeInQ as DefaultReportingOptionIfc)
        } else emptyList()

    override fun toString(): String {
        return super.toString() + " q(t) = ${myWaitingQ.numInQ.value}"
    }

    companion object{

        /**
         *  Creates the required number of resources that have their own queue, each with the specified
         *  capacity.
         * @param parent the containing model element
         * @param numToCreate the number of resources to create, must be 1 or more
         * @param capacity the capacity for the resource at the beginning of each replication, must be at least 1. The
         * default is 1
         */
        fun createResourcesWithQueues(parent: ModelElement, numToCreate: Int, capacity: Int = 1): List<Resource> {
            require(capacity >= 1) { "The initial capacity of the resource must be >= 1" }
            require(numToCreate >= 1) { "The initial numToCreate must be >= 1" }
            val list = mutableListOf<Resource>()
            for(i in 1..numToCreate){
                list.add(ResourceWithQ(parent, capacity = capacity, name = "${parent.name}:R${i}"))
            }
            return list
        }
    }
}