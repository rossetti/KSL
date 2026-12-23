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

import ksl.modeling.entity.ProcessModel.BatchingEntity
import ksl.modeling.entity.ProcessModel.Companion.BLOCKAGE_PRIORITY
import ksl.modeling.entity.ProcessModel.Companion.CONVEYOR_EXIT_PRIORITY
import ksl.modeling.entity.ProcessModel.Companion.CONVEYOR_REQUEST_PRIORITY
import ksl.modeling.entity.ProcessModel.Companion.DELAY_PRIORITY
import ksl.modeling.entity.ProcessModel.Companion.INTERRUPT_PRIORITY
import ksl.modeling.entity.ProcessModel.Companion.MOVE_PRIORITY
import ksl.modeling.entity.ProcessModel.Companion.RELEASE_PRIORITY
import ksl.modeling.entity.ProcessModel.Companion.RESUME_PRIORITY
import ksl.modeling.entity.ProcessModel.Companion.SEIZE_PRIORITY
import ksl.modeling.entity.ProcessModel.Companion.TIMEOUT_PRIORITY
import ksl.modeling.entity.ProcessModel.Companion.TRANSPORT_REQUEST_PRIORITY
import ksl.modeling.entity.ProcessModel.Companion.WAIT_FOR_PRIORITY
import ksl.modeling.entity.ProcessModel.Companion.YIELD_PRIORITY
import ksl.modeling.entity.ProcessModel.Entity
import ksl.modeling.queue.Queue
import ksl.modeling.guidedpath.*
import ksl.modeling.fleet.FleetSystem
import ksl.modeling.fleet.FleetVehicle
import ksl.modeling.fleet.FleetTransportResult
import ksl.modeling.fleet.Dispatcher
import ksl.modeling.fleet.Stop
import ksl.modeling.fleet.TransitResult
import ksl.modeling.fleet.TaskState
import ksl.modeling.spatial.*
import ksl.simulation.ModelElement
import ksl.utilities.GetValueIfc
import ksl.utilities.random.rvariable.ConstantRV
import kotlin.coroutines.*

val alwaysTrue: (qObject: ModelElement.QObject) -> Boolean = { _ -> true }

/**
 * Used to exit (terminate) a currently executing ProcessCoroutine.
 *
 *  @param afterTermination a function to invoke after the process is successfully terminated
 */
class ProcessTerminatedException(
    val afterTermination: ((entity: Entity) -> Unit)? = null,
    m: String = "Process Terminated!"
) : RuntimeException(m)

interface KSLProcess {
    val id: Int
    val name: String
    val isCreated: Boolean
    val isSuspended: Boolean
    val isTerminated: Boolean
    val isCompleted: Boolean
    val isRunning: Boolean
    val isActivated: Boolean
    val currentStateName: String
    val entity: Entity

    /**
     *  The simulation time that the process first started (activated) after being created.
     *  If the process was never started, this returns Double.NaN
     */
    val processStartTime: Double

    /**
     *  The simulation time that the process completed.
     *  If the process was never completed, this returns Double.NaN
     */
    val processCompletionTime: Double

    /**
     *  The elapsed time from start to completion.
     */
    val processElapseTime: Double
        get() = processCompletionTime - processStartTime

    /**
     *  True when this process is currently in a delay with the given suspension name, so that the delay
     *  can be interrupted. False when the process is in a delay with another name, is waiting for something
     *  other than a delay, is moving, has not started, or has ended.
     *
     *  Interrupting a process that is not in the named delay is an error, so a process that may interrupt
     *  another at a time when the target is not delaying checks first:
     *  <pre>
     *  if (machine.script.isInDelay("work")) {
     *      interruptDelayAndContinue(machine.script, "work", repairTime)
     *  } else {
     *      delay(repairTime)   // the machine was idle: down for the repair anyway
     *  }
     *  </pre>
     *
     *  @param name the suspension name of the delay
     *  @return true if the process is in that delay
     */
    fun isInDelay(name: String): Boolean
}

enum class SuspendType {
    NONE,
    SUSPEND,
    WAIT_FOR_SIGNAL,
    HOLD,
    WAIT_FOR_ITEMS,
    WAIT_FOR_ANY_ITEMS,
    WAIT_FOR_PROCESS,
    BLOCK_UNTIL_COMPLETION,
    BATCHING,
    SEND,
    SEIZE,
    DELAY,
    ACCESS,
    RIDE,
    EXIT,
    WAIT_FOR_FIRST
}

/**
 * KSLProcessBuilder provides the functionality for describing a process.  A process is an instance
 * of a coroutine that can be suspended and resumed.  The methods of the KSLProcessBuilder are the suspending
 * methods that are allowed within the process modeling paradigm of the KSL.  The various suspend methods have
 * an optional string name parameter to identify the name of the suspension point.  While not required for basic
 * modeling, identifying the suspension point can be useful for more advanced modeling involving the
 * cancellation or interrupting of a process.  The name can be used to determine which suspension point
 * is suspending the process when the process has many suspension points.
 *
 * The library implements this interface for every process: it is the receiver of a `process { }` block. It is not
 * meant to be implemented outside the library, and new suspending functions are added to it as process modeling
 * grows, as R1.9 added `preempt`, `delayOrInterrupt`, `waitForFirst`, `suspendForOrTimeout` and the forms of `delay`
 * that name the allocations the work uses.
 */
@RestrictsSuspension
interface KSLProcessBuilder {

    /**
     *  The entity associated with the process
     */
    val entity: Entity

    /**
     *  The simulation time that the process first started (activated) after being created.
     *  If the process was never started, this returns Double.NaN
     */
    val processStartTime: Double

    /**
     *  Suspends the execution of the process.  Since the process cannot resume itself, the client
     *  must provide a mechanism that resumes the process. The most basic strategy would be to
     *  store a "globally" available reference to the entity that is suspending. The reference
     *  can then be used to resume the process via the entity's resumeProcess() function.
     *
     *  The method suspend() is used for implementing higher level functionality.
     *
     * @param suspensionName a name for the suspension point. Can be used to determine which suspension point
     * the entity is in when there are multiple suspension points, assuming that every suspension point
     * has a unique suspension name.
     */
    @Deprecated(
        "The general suspend function is error prone and may be replaced with other constructs in future releases",
        level = DeprecationLevel.WARNING
    )
    suspend fun suspend(suspensionName: String? = null)

    /**
     *  An abstraction that represents a general suspension point within a process. Suspensions are
     *  one-shot. That is, once resumed they cannot be used again unless passed through
     *  the suspend(suspension: Suspension) function for a KSLProcess.
     *
     *  To be useful, a suspension must be used as an argument of the suspend(suspension: Suspension) function for a KSLProcess.
     *  The main purpose of this function is to set up the suspension for being associated
     *  with the suspension of the current entity and then suspending the execution at the
     *  current suspend function until the associated suspension is resumed.
     *
     *  @param suspension the suspension to be associated with this suspend call
     */
    suspend fun suspendFor(suspension: Entity.Suspension)

    /**
     *  Causes the suspension to be resumed at the current time (i.e. without any delay).
     *  Errors will result if the suspension is not associated with a suspending entity
     *  via the suspend(suspension: Suspension) function or if the suspension has already
     *  been resumed. Once the replication's events have ended, a resume is dropped while the replication's entities
     *  are terminated, or once the process was terminated at the suspension, and refused with an exception before
     *  the termination, as from `replicationEnded()`. The suspension's `canResume` is true exactly when a resume
     *  would wake its process; check it before resuming.
     *
     * @param priority the priority associated with the resume. Can be used
     * to order resumptions that occur at the same time.
     */
    fun resume(suspension: Entity.Suspension, priority: Int = RESUME_PRIORITY) {
        suspension.resume(priority)
    }

    /**
     *  Suspends the process on the suspension, as suspendFor does, but for at most the given time. The
     *  wait ends when the suspension's holder resumes it or when the time runs out, whichever comes
     *  first. When the time runs out, the suspension is no longer suspended: its isSuspended becomes
     *  false and a later resume by its holder fails, so the holder checks isSuspended first.
     *
     *  @param suspension the suspension to wait on
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit.
     *  A zero timeout still suspends, so events at the current time can end the wait first.
     *  @param timeoutPriority the priority of the timer's event. The default lets an event at the
     *  deadline end the wait before the timer does.
     *  @return Satisfied if the holder resumed the suspension, TimedOut if the time ran out first
     */
    suspend fun suspendForOrTimeout(
        suspension: Entity.Suspension,
        timeout: Double,
        timeoutPriority: Int = TIMEOUT_PRIORITY
    ): WaitResult<Unit>

    /**
     *  Waits until the first of the triggers fires, or until the time limit runs out, and reports which.
     *  A trigger is obtained from the thing waited on, for example a signal's trigger() or a blocking
     *  queue's itemsTrigger(). A trigger can fire at once when nothing is waiting ahead of it for the
     *  same thing and what it needs is there now; if any can, the wait ends without suspending, and
     *  the first of them in argument order wins. Otherwise the triggers register in argument order,
     *  except that a trigger whose turn is known only once its request is queued (a seize trigger whose
     *  queue has a request selection rule, or an items trigger whose items are in the channel while other
     *  requests wait) registers ahead of the others; one that its queue then serves at once, ahead of
     *  requests already waiting, ends the wait without suspending. Otherwise the first to fire in time
     *  order wins, and the others are withdrawn at that instant. Every trigger is checked before any can
     *  fire or register: a released allocation's trigger fails the call, with nothing registered. A seize
     *  trigger wins as its units are allocated, when its queue serves it, and the entity holds them from that
     *  instant, as any holder does; its process takes the allocation when it resumes. Each trigger's wait is
     *  recorded once, when the wait ends.
     *
     *  @param triggers the things to wait for; at least one, each at most once
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY (the
     *  default) for no limit. A zero timeout still suspends, so events at the current time can end
     *  the wait first.
     *  @param timeoutPriority the priority of the timer's event. The default lets an event at the
     *  deadline end the wait before the timer does.
     *  @param suspensionName the name of the suspension point
     *  @return which trigger ended the wait and its value, or that the time ran out
     */
    suspend fun waitForFirst(
        vararg triggers: WaitTrigger<*>,
        timeout: Double = Double.POSITIVE_INFINITY,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        suspensionName: String? = null
    ): WaitForFirstResult

    /**
     *  Waits until the first of the triggers fires, or until the time limit runs out, and reports which.
     *  As the form taking the triggers as separate arguments; the list's order is the argument order.
     *
     *  @param triggers the things to wait for; at least one, each at most once
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY (the default) for no limit
     *  @param timeoutPriority the priority of the timer's event
     *  @param suspensionName the name of the suspension point
     *  @return which trigger ended the wait and its value, or that the time ran out
     */
    suspend fun waitForFirst(
        triggers: List<WaitTrigger<*>>,
        timeout: Double = Double.POSITIVE_INFINITY,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        suspensionName: String? = null
    ): WaitForFirstResult

    /**
     *  Causes the process to yield (suspend execution) at the current time, for zero time units, and return
     *  control back to the event executive. This permits other events scheduled for the current time
     *  to proceed due to the ordering of events.
     *
     *  @param yieldPriority a priority can be used to determine the order of events for
     *  delays that might be scheduled to complete at the same time. Lower yield priorities go first.
     *  @param suspensionName the name of the yield. can be used to identify which yield the entity is experiencing if there
     *   are more than one suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun yield(
        yieldPriority: Int = YIELD_PRIORITY,
        suspensionName: String? = null
    )

    /** Causes the current process to suspend (immediately) until the blockage has been completed.
     *  If the blockage is active, the entity will be suspended until the blockage is completed (cleared).
     *  If the blockage is not active, then no suspension occurs. Some other entity
     *  must cause the blockage to be started and completed. An entity cannot block itself.
     *
     * @param blockage the blockage to wait for
     * @param queue an optional queue to hold the entity while it is blocked.
     * @param yieldBeforeWaiting indicates that the process should yield (instantaneously) control back to the
     * event executive prior to starting to wait for the blockage. The default is true. This yield allows blockages that
     * need to occur prior to but at the same time as the beginning of the wait.
     *  @param yieldPriority a priority can be used to determine the order of events for
     *  delays that might be scheduled to complete at the same time. Lower yield priorities go first.
     *  @param suspensionName the name of the waitFor. can be used to identify which waitFor the entity is experiencing if there
     *   are more than one waitFor suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun waitFor(
        blockage: Entity.Blockage,
        queue: Queue<Entity>? = null,
        yieldBeforeWaiting: Boolean = true,
        yieldPriority: Int = YIELD_PRIORITY,
        suspensionName: String? = null
    )

    /** Causes the current process to suspend (immediately) until the blocking task has been completed.
     *  If the blocking task is active (in progress), the entity will be suspended until the task is completed (cleared).
     *  If the blockage is not active, then no suspension occurs. Some other entity
     *  must cause the task to be started and completed. An entity cannot block itself.
     *
     *  There are many different kinds of blocking tasks represented by the classes: BlockingActivity,
     *  BlockingResourceUsage, BlockingResourcePoolUsage, BlockingMovement, etc.
     *
     * @param blockingTask the blocking activity to wait for
     * @param queue an optional queue to hold the entity while it is blocked for statistical collection purposes.
     * @param yieldBeforeWaiting indicates that the process should yield (instantaneously) control back to the
     * event executive prior to starting to wait for the blockage. The default is true. This yield allows blockages that
     * need to occur prior to but at the same time as the beginning of the wait.
     *  @param yieldPriority a priority can be used to determine the order of events for
     *  delays that might be scheduled to complete at the same time. Lower yield priorities go first.
     *  @param suspensionName the name of the waitFor. can be used to identify which waitFor the entity is experiencing if there
     *   are more than one waitFor suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun waitFor(
        blockingTask: Entity.BlockingTask,
        queue: Queue<Entity>? = null,
        yieldBeforeWaiting: Boolean = true,
        yieldPriority: Int = YIELD_PRIORITY,
        suspensionName: String? = null
    ) {
        waitFor(blockingTask.blockage, queue, yieldBeforeWaiting, yieldPriority, suspensionName)
    }

    /**
     *  Causes the entity's process to perform the activity. The activity (and its blockage)
     *  are started, the activity delay occurs, and then the activity is completed such that
     *  the blockage is cleared.  Entities that are waiting on the activity to complete will
     *  be resumed.
     * @param blockingActivity the activity to perform
     */
    suspend fun perform(
        blockingActivity: Entity.BlockingActivity
    ) {
        startBlockage(blockingActivity.blockage)
        delay(blockingActivity.activityTime, blockingActivity.activityPriority, blockingActivity.name)
        clearBlockage(blockingActivity.blockage)
    }

    /**
     *  Causes the entity's process to perform an activity involving the usage of a resource.
     *  The usage (and its blockage)
     *  are started, the resource is seized, activity delay occurs, the resource is released
     *   and then the activity is completed such that
     *  the blockage is cleared.  Entities that are waiting on the usage to complete will
     *  be resumed.
     * @param blockingUsage the usage of the resource to perform
     */
    suspend fun perform(
        blockingUsage: Entity.BlockingResourceUsage
    ) {
        startBlockage(blockingUsage.blockage)
        use(
            resource = blockingUsage.resource,
            amountNeeded = blockingUsage.amountNeeded,
            seizePriority = blockingUsage.seizePriority,
            delayDuration = blockingUsage.activityTime,
            delayPriority = blockingUsage.activityPriority,
            queue = blockingUsage.queue
        )
        clearBlockage(blockingUsage.blockage)
    }

    /**
     *  Causes the entity's process to perform an activity involving the usage of a resource pool.
     *  The usage (and its blockage)
     *  are started, the resource is seized, activity delay occurs, the resource is released
     *   and then the activity is completed such that
     *  the blockage is cleared.  Entities that are waiting on the usage to complete will
     *  be resumed.
     * @param blockingUsage the usage of the resource to perform
     */
    suspend fun perform(
        blockingUsage: Entity.BlockingResourcePoolUsage
    ) {
        startBlockage(blockingUsage.blockage)
        use(
            resourcePool = blockingUsage.resourcePool,
            amountNeeded = blockingUsage.amountNeeded,
            seizePriority = blockingUsage.seizePriority,
            delayDuration = blockingUsage.activityTime,
            delayPriority = blockingUsage.activityPriority,
            queue = blockingUsage.queue
        )
        clearBlockage(blockingUsage.blockage)
    }

    /**
     *  Causes the entity's process to perform a movement from one location to another.
     *  The movement (and its blockage)
     *  are started, the movement is completed such that
     *  the blockage is cleared.  Entities that are waiting on the movement to complete will
     *  be resumed.
     * @param blockingMovement the usage of the resource to perform
     */
    suspend fun perform(
        blockingMovement: Entity.BlockingMovement
    ) {
        startBlockage(blockingMovement.blockage)
        move(
            fromLoc = blockingMovement.fromLoc,
            toLoc = blockingMovement.toLoc,
            velocity = blockingMovement.velocity,
            movePriority = blockingMovement.movePriority,
            suspensionName = blockingMovement.name
        )
        clearBlockage(blockingMovement.blockage)
    }

    /** Causes the blockage to be active. The blockage can only be started by
     * the entity that created it.
     *
     *  @param blockage The blockage to start
     */
    fun startBlockage(blockage: Entity.Blockage)

    /** Causes the blockage to be cleared and any entities suspended because of the blockage
     * to be resumed. The blockage can only be cleared by the entity that created it.
     *
     *  @param blockage the blockage to clear
     *  @param priority the priority for the resumption of suspended entities associated
     *  with the blockage
     */
    fun clearBlockage(blockage: Entity.Blockage, priority: Int = BLOCKAGE_PRIORITY)

    /** Causes the current process to suspend (immediately) until the specified process has run to completion.
     *  This is like run blocking.  It activates the specified process and then waits for it
     *  to complete before proceeding. Since the current process suspends (immediately) the time until
     *  activation of the specified process will be included in the total time until the specified
     *  process completes.
     *
     *  Termination reaches across the wait. If the specified process is terminated, the waiting process is
     *  terminated with it. If the waiting process is terminated while the specified process is suspended, the
     *  specified process is terminated too; if it is terminated before the specified process has started, within
     *  the time until activation, the specified process still starts, and runs to its end on its own.
     *
     * @param process the process to start for an entity. The supplied process must be in the created state.
     * @param timeUntilActivation the time until the start of the process being activated.
     * @param priority the priority associated with the event to activate the process
     *  @param suspensionName the name of the waitFor. can be used to identify which waitFor the entity is experiencing if there
     *   are more than one waitFor suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun waitFor(
        process: KSLProcess,
        timeUntilActivation: Double = 0.0,
        priority: Int = WAIT_FOR_PRIORITY,
        suspensionName: String? = null
    )

    /**
     *  Causes the process to halt, waiting for the signal to be announced.  Some other process/event
     *  is necessary to cause the signal. The entities stop waiting for the signal and resume their
     *  processes when signaled.
     *
     *  @param signal a general indicator for controlling the process
     *  @param waitPriority a priority indicator to inform ordering when there is more than one process waiting for
     *  the same signal
     *  The default is the entity's own priority. A priority supplied here is written to the entity and stays.
     *  @param waitStats Indicates whether waiting time statistics should be
     * collected on waiting items, true means collect statistics
     *  @param suspensionName the name of the waitFor. can be used to identify which waitFor the entity is experiencing if there
     *   are more than one waitFor suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun waitFor(
        signal: Signal,
        waitPriority: Int = entity.priority,
        waitStats: Boolean = true,
        suspensionName: String? = null
    )

    /**
     *  Waits for the signal, as `waitFor(signal)` does, but for at most [timeout] time units.
     *
     *  The result is satisfied if the entity is signalled in time. Otherwise, when the time runs
     *  out, the entity leaves the signal's queue (its wait is recorded when [waitStats] is true),
     *  and the result is timed out. While it waits, the entity is in the signal's queue exactly as
     *  in `waitFor(signal)`, so it is counted, ranked and signalled in the same way. A signal at the
     *  very instant the time runs out wins at the default priorities: the timer runs late in the
     *  instant. Give an earlier [timeoutPriority] to let the time limit win instead.
     *
     *  @param signal the signal to wait for
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param waitPriority the entity's priority in the signal's queue. The default is the entity's
     *  own priority. A priority supplied here is written to the entity and stays.
     *  @param waitStats whether the time waiting in the signal's queue is recorded
     *  @param timeoutPriority the priority of the timer's event
     *  @param suspensionName the name of the suspension point
     *  @return Satisfied if the entity was signalled, TimedOut if the time ran out first
     */
    suspend fun waitForOrTimeout(
        signal: Signal,
        timeout: Double,
        waitPriority: Int = entity.priority,
        waitStats: Boolean = true,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        suspensionName: String? = null
    ): WaitResult<Unit> {
        val trigger = signal.trigger(waitPriority, waitStats)
        val result = waitForFirst(trigger, timeout = timeout, timeoutPriority = timeoutPriority, suspensionName = suspensionName)
        return if (result.timedOut) WaitResult.TimedOut(result.timeWaited) else WaitResult.Satisfied(Unit, result.timeWaited)
    }

    /**
     *  Causes the current process to block until the specified process completes. This function does not
     *  activate the specified process. The specified process must have been previously activated. If the specified process has
     *  already completed, then no blocking occurs.  In other words, the call immediately returns.
     *  If the specified process has terminated, then an exception occurs.
     *
     *  @param process the process to block for. The supplied process must not be terminated and cannot be
     *  the same as the current process.
     *  @param resumptionPriority a priority indicator to inform ordering when there is more than one process blocking
     *  for the specified process
     *  @param suspensionName the name of the blockUntilCompletion. can be used to identify which blockUntilCompletion the entity is experiencing if there
     *   are more than one blockUntilCompletion suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun blockUntilCompleted(
        process: KSLProcess,
        resumptionPriority: Int = RESUME_PRIORITY,
        suspensionName: String? = null
    )

    /**
     *  Causes the current process to block until all the specified processes completes. This function does not
     *  activate the specified processes. The specified processes must have been previously activated. If all specified processes have
     *  already completed, then no blocking occurs.  In other words, the call immediately returns.
     *  If any of the specified processes have terminated, then an exception occurs.
     *
     *  @param processes the processes to block for. The supplied processes must not be terminated and cannot be
     *  the same as the current process.
     *  @param resumptionPriority a priority indicator to inform ordering when there is more than one process blocking
     *  for the specified processes
     *  @param suspensionName the name of the blockUntilCompletion. can be used to identify which blockUntilCompletion the entity is experiencing if there
     *   are more than one blockUntilCompletion suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun blockUntilAllCompleted(
        processes: Set<KSLProcess>,
        resumptionPriority: Int = RESUME_PRIORITY,
        suspensionName: String? = null
    )

    /**
     *  Causes the process to hold indefinitely within the supplied queue.  Some other process or event
     *  is responsible for removing the entities and causing them to proceed with their processes
     *  NOTE:  The entity is not signaled to resume its process unless you signal it.  The
     *  entity cannot remove itself.  Some other construct must do the removal and resumption.
     *
     *  @param queue a queue to hold the waiting entities
     *  @param priority the priority for the queue discipline. The default is the entity's own priority. A priority
     *   supplied here is written to the entity and stays after the suspension.
     *  @param suspensionName the name of the hold. can be used to identify which hold the entity is experiencing if there
     *   are more than one hold suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun hold(queue: HoldQueue, priority: Int = entity.priority, suspensionName: String? = null)

    /**
     *  Causes the entity to place itself in the hold queue if the entity to sync with is not within
     *  the hold queue.  If the entity to sync with is in the hold queue, then the active entity will
     *  cause the held entity to resume at the curren time. This function facilitates a common use case
     *  between entities to allow them to sync in time.
     *
     *  @param queue a queue to hold the waiting entities
     *  @param priority the priority for the queue discipline. The default is the entity's own priority. A priority
     *   supplied here is written to the entity and stays after the suspension.
     * @param resumePriority the priority for the resumption of the suspended process
     * @param waitStats if true the waiting time statistics are collected on the usage of the queue
     *  @param suspensionName the name of the hold. can be used to identify which hold the entity is experiencing if there
     *   are more than one hold suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun syncWith(
        entityToSyncWith: Entity,
        queue: HoldQueue,
        priority: Int = entity.priority,
        resumePriority: Int = RESUME_PRIORITY,
        waitStats: Boolean = true,
        suspensionName: String? = null
    ) {
        require(!queue.contains(entity)) {"Entity: ${entity.name} was already in HoldQueue: ${queue.name}"}
        require(entity != entityToSyncWith) { "The entity ${entityToSyncWith.name} cannot sync with itself" }
        if (queue.contains(entityToSyncWith)) {
            queue.removeAndResume(entityToSyncWith, resumePriority, waitStats)
        } else {
            hold(queue, priority, suspensionName)
        }
    }

    /**
     * This method will block (suspend) until the required number of items that meet the criteria
     * become available within the blocking queue.
     *
     * @param blockingQ the blocking queue channel that has the items
     * @param amount the number of items needed from the blocking queue that match the criteria
     * @param predicate a functional predicate that tests items in the queue for the criteria
     * @param blockingPriority the rank of the request if it has to wait to receive, used only when the
     * blocking queue's request queue has a ranked discipline. The default is the entity's own priority.
     * The entity's priority is not changed.
     * @param suspensionName the name of the suspension point. can be used to identify which receive suspension point
     * the entity is experiencing if there are more than one receive suspension points within the process.
     * The user is responsible for uniqueness.
     * @return the items that meet the criteria in a list
     */
    suspend fun <T : ModelElement.QObject> waitForItems(
        blockingQ: BlockingQueue<T>,
        amount: Int = 1,
        predicate: (T) -> Boolean = alwaysTrue,
        blockingPriority: Int = entity.priority,
        suspensionName: String? = null
    ): List<T>

    /**
     * Permits simpler calling syntax when using a blocking queue within
     * a KSLProcess
     * This method will block (suspend) until the required number of items that meet the criteria
     * become available within the blocking queue.
     *
     * @param amount the number of items needed from the blocking queue that match the criteria
     * @param predicate a functional predicate that tests items in the queue for the criteria
     * @param blockingPriority the rank of the request if it has to wait to receive, used only when the
     * blocking queue's request queue has a ranked discipline. The default is the entity's own priority.
     * The entity's priority is not changed.
     * @param suspensionName the name of the suspension point. can be used to identify which receive suspension point
     * the entity is experiencing if there are more than one receive suspension points within the process.
     * The user is responsible for uniqueness.
     * @return the items that meet the criteria in a list
     */
    suspend fun <T : ModelElement.QObject> BlockingQueue<T>.waitFor(
        amount: Int = 1,
        predicate: (T) -> Boolean = alwaysTrue,
        blockingPriority: Int = entity.priority,
        suspensionName: String? = null
    ): List<T> {
        return waitForItems(this, amount, predicate, blockingPriority, suspensionName)
    }

    /**
     * This method will block (suspend) until at least 1 item that meets the criteria is available
     * within the blocking queue.  If more than one is available, all items meeting the criteria will
     * be returned.
     *
     * @param blockingQ the blocking queue channel that has the items
     * @param predicate a functional predicate that tests items in the queue for the criteria
     * @param blockingPriority the rank of the request if it has to wait to receive, used only when the
     * blocking queue's request queue has a ranked discipline. The default is the entity's own priority.
     * The entity's priority is not changed.
     * @param suspensionName the name of the suspension point. can be used to identify which receive suspension point
     * the entity is experiencing if there are more than one receive suspension points within the process.
     * The user is responsible for uniqueness.
     * @return the items that meet the criteria in a list
     */
    suspend fun <T : ModelElement.QObject> waitForAnyItems(
        blockingQ: BlockingQueue<T>,
        predicate: (T) -> Boolean,
        blockingPriority: Int = entity.priority,
        suspensionName: String? = null
    ): List<T>

    /**
     * Permits simpler calling syntax when using a blocking queue within a KSLProcess
     * This method will block (suspend) until at least 1 item that meets the criteria is available
     * within the blocking queue.  If more than one is available, all items meeting the criteria will
     * be returned.
     *
     * @param predicate a functional predicate that tests items in the queue for the criteria
     * @param blockingPriority the rank of the request if it has to wait to receive, used only when the
     * blocking queue's request queue has a ranked discipline. The default is the entity's own priority.
     * The entity's priority is not changed.
     * @param suspensionName the name of the suspension point. can be used to identify which receive suspension point
     * the entity is experiencing if there are more than one receive suspension points within the process.
     * The user is responsible for uniqueness.
     * @return the items that meet the criteria in a list
     */
    suspend fun <T : ModelElement.QObject> BlockingQueue<T>.waitForAny(
        predicate: (T) -> Boolean,
        blockingPriority: Int = entity.priority,
        suspensionName: String? = null
    ): List<T> {
        return waitForAnyItems(this, predicate, blockingPriority, suspensionName)
    }

    /**
     *  Waits for an amount of items from the blocking queue, as `waitForItems` does, but for at
     *  most [timeout] time units.
     *
     *  The result is satisfied with the items if they are received in time. Otherwise, when the
     *  time runs out, the request leaves the queue's request queue, its wait recorded as any
     *  request's, nothing is taken from the channel, and the result is timed out. While it waits,
     *  the request is in the request queue exactly as the untimed receive's, so it is selected,
     *  counted and recorded in the same way. Items that arrive at the very instant the time runs
     *  out win at the default priorities: the timer runs late in the instant. Give an earlier
     *  [timeoutPriority] to let the time limit win instead.
     *
     *  @param blockingQ the blocking queue to receive from
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param amount the number of items wanted; at least 1
     *  @param predicate selects the items wanted
     *  @param blockingPriority the request's priority in the request queue
     *  @param timeoutPriority the priority of the timer's event
     *  @param suspensionName the name of the suspension point
     *  @return the items, or that the time ran out first
     */
    suspend fun <T : ModelElement.QObject> waitForItemsOrTimeout(
        blockingQ: BlockingQueue<T>,
        timeout: Double,
        amount: Int = 1,
        predicate: (T) -> Boolean = alwaysTrue,
        blockingPriority: Int = entity.priority,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        suspensionName: String? = null
    ): WaitResult<List<T>> {
        val trigger = blockingQ.itemsTrigger(amount, predicate, blockingPriority)
        val result = waitForFirst(trigger, timeout = timeout, timeoutPriority = timeoutPriority, suspensionName = suspensionName)
        return if (result.timedOut) WaitResult.TimedOut(result.timeWaited)
        else WaitResult.Satisfied(result.valueOf(trigger), result.timeWaited)
    }

    /**
     *  Waits for every matching item from the blocking queue, at least one, as `waitForAnyItems`
     *  does, but for at most [timeout] time units.
     *
     *  The result is satisfied with the items if they are received in time. Otherwise, when the
     *  time runs out, the request leaves the queue's request queue, its wait recorded as any
     *  request's, nothing is taken from the channel, and the result is timed out. While it waits,
     *  the request is in the request queue exactly as the untimed receive's, so it is selected,
     *  counted and recorded in the same way. Items that arrive at the very instant the time runs
     *  out win at the default priorities: the timer runs late in the instant. Give an earlier
     *  [timeoutPriority] to let the time limit win instead.
     *
     *  @param blockingQ the blocking queue to receive from
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param predicate selects the items wanted
     *  @param blockingPriority the request's priority in the request queue
     *  @param timeoutPriority the priority of the timer's event
     *  @param suspensionName the name of the suspension point
     *  @return the items, or that the time ran out first
     */
    suspend fun <T : ModelElement.QObject> waitForAnyItemsOrTimeout(
        blockingQ: BlockingQueue<T>,
        timeout: Double,
        predicate: (T) -> Boolean,
        blockingPriority: Int = entity.priority,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        suspensionName: String? = null
    ): WaitResult<List<T>> {
        val trigger = blockingQ.anyItemsTrigger(predicate, blockingPriority)
        val result = waitForFirst(trigger, timeout = timeout, timeoutPriority = timeoutPriority, suspensionName = suspensionName)
        return if (result.timedOut) WaitResult.TimedOut(result.timeWaited)
        else WaitResult.Satisfied(result.valueOf(trigger), result.timeWaited)
    }

    /**
     *  Waits for an amount of items from this blocking queue, for at most [timeout] time units.
     *  The same as `waitForItemsOrTimeout` with this queue.
     *
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param amount the number of items wanted; at least 1
     *  @param predicate selects the items wanted
     *  @param blockingPriority the request's priority in the request queue
     *  @param timeoutPriority the priority of the timer's event
     *  @param suspensionName the name of the suspension point
     *  @return the items, or that the time ran out first
     */
    suspend fun <T : ModelElement.QObject> BlockingQueue<T>.waitForOrTimeout(
        timeout: Double,
        amount: Int = 1,
        predicate: (T) -> Boolean = alwaysTrue,
        blockingPriority: Int = entity.priority,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        suspensionName: String? = null
    ): WaitResult<List<T>> {
        return waitForItemsOrTimeout(this, timeout, amount, predicate, blockingPriority, timeoutPriority, suspensionName)
    }

    /**
     *  Waits for every matching item from this blocking queue, at least one, for at most [timeout]
     *  time units. The same as `waitForAnyItemsOrTimeout` with this queue.
     *
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param predicate selects the items wanted
     *  @param blockingPriority the request's priority in the request queue
     *  @param timeoutPriority the priority of the timer's event
     *  @param suspensionName the name of the suspension point
     *  @return the items, or that the time ran out first
     */
    suspend fun <T : ModelElement.QObject> BlockingQueue<T>.waitForAnyOrTimeout(
        timeout: Double,
        predicate: (T) -> Boolean,
        blockingPriority: Int = entity.priority,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        suspensionName: String? = null
    ): WaitResult<List<T>> {
        return waitForAnyItemsOrTimeout(this, timeout, predicate, blockingPriority, timeoutPriority, suspensionName)
    }

    /** This method will block (suspend) if the blocking queue is full. That is, if the blocking queue
     * has reached its capacity.  When space for the item
     * becomes available, then the item is placed within the blocking queue.
     *
     * @param item the item being placed into the blocking queue
     * @param blockingQ the blocking queue channel that holds the items
     * @param blockingPriority the priority for the entity that must wait to send if the blocking queue is full
     *   The default is the entity's own priority. A priority supplied here is written to the entity if it must wait, and stays.
     * @param suspensionName the name of the possible suspension point. This can be used by the entity to
     * determine which send blocking it might be experiencing when blocked.  It is up to the client to
     * ensure the name is meaningful and possibly unique.
     */
    suspend fun <T : ModelElement.QObject> send(
        item: T,
        blockingQ: BlockingQueue<T>,
        blockingPriority: Int = entity.priority,
        suspensionName: String? = null
    )

    /** This method will block (suspend) if the blocking queue is full. That is, if the blocking queue
     * has reached its capacity.  When space for the item
     * becomes available, then the item is placed within the blocking queue.
     *
     * @param collection the items being placed into the blocking queue
     * @param blockingQ the blocking queue channel that holds the items
     * @param blockingPriority the priority for the entity that must wait to send if the blocking queue is full
     *   The default is the entity's own priority. A priority supplied here is written to the entity if it must wait, and stays.
     * @param suspensionName the name of the possible suspension point. This can be used by the entity to
     * determine which send blocking it might be experiencing when blocked.  It is up to the client to
     * ensure the name is meaningful and possibly unique.
     */
    suspend fun <T : ModelElement.QObject> sendItems(
        collection: Collection<T>,
        blockingQ: BlockingQueue<T>,
        blockingPriority: Int = entity.priority,
        suspensionName: String? = null
    ) {
        for (item in collection) {
            send(item, blockingQ, blockingPriority, suspensionName)
        }
    }

    /**
     * Permits simpler calling syntax when using a blocking queue within a KSLProcess
     * This method will block (suspend) if the blocking queue is full. That is, if the blocking queue
     * has reached its capacity.  When space for the item
     * becomes available, then the item is placed within the blocking queue.
     *
     * @param item the item being placed into the blocking queue
     * @param blockingPriority the priority for the entity that must wait to send if the blocking queue is full
     *   The default is the entity's own priority. A priority supplied here is written to the entity if it must wait, and stays.
     * @param suspensionName the name of the possible suspension point. This can be used by the entity to
     * determine which send blocking it might be experiencing when blocked.  It is up to the client to
     * ensure the name is meaningful and possibly unique.
     */
    suspend fun <T : ModelElement.QObject> BlockingQueue<T>.send(
        item: T,
        blockingPriority: Int = entity.priority,
        suspensionName: String? = null
    ) {
        send(item, this, blockingPriority, suspensionName)
    }

    /**
     * The purpose of this suspending function is to allow a batching entity
     * to wait for a batch to be formed.  If a batch can be formed using the
     * candidate entity, then the batch is formed and the function returns false.
     * If the batch cannot be formed, the candidate entity waits in the batch queue
     * and suspends. If the batch can be formed, the batch is attached to the batching
     * entity using the supplied batch name. The batching entity will hold the batched
     * entities in a list associated with the supplied batch name via a map. The entities entering
     * the batch queue wait until the number of entities satisfying the supplied predicate
     * is equal to the supplied batch size. The returned Boolean value associated with the
     * function indicates if the entity is part of the batch and if so, it must exit
     * from the process. The entity that caused the batch to form, will cause the function
     * to return false, when it returns from its suspension.  All entities that enter
     * this suspending function will suspend. The resumption of the suspension is predicated
     * on the formation of the batch.
     *
     * Notice that the associated BatchingQueue must hold entities that are the same
     * type (subclass) of BatchingEntity. Only entities of the same type can be batched
     * together via this functionality.
     *
     * **WARNING**
     * The proper use of this method must have the following form:
     * ```
     *  // within a process()
     *
     *  if (waitedForBatch(candidate, batchingQ, batchName, batchSize, predicate, suspensionName)) {
     *      return@process
     *  }
     *  // the continuing entity is the one that caused the batch to be formed
     * ```
     * That is, you **must** wrap the usage of this suspending function within an if-statement construct.
     *
     * Note the use of the [explicitly labeled return](https://kotlinlang.org/docs/returns.html#return-to-labels) to
     * exit from the process. This is essential.
     * The entities that waited for the batch because the if statement was true, will be resumed when
     * the batch is formed and must be allowed to return from the process and not continue with the current process.
     *
     * @param candidateForBatch this must be the current entity, and it must be a batching entity
     * @param batchingQ the queue from which to form the batch
     * @param batchName the name to associate with the batch. By default, this will be the
     * name of the batch queue.
     * @param batchSize the number of elements to form into a batch. The default is specified by
     * the batch queue's batch size property.
     * @param predicate the predicate governing which entities from the queue are selected for
     * the batch. By default, this is the specified by the batching predicate from the batch queue,
     * which is an always true predicate. Thus, the default is to form a batch of the specified size
     * from whatever is in the queue.
     * @param suspensionName the name of the possible suspension point. This can be used by the entity to
     * determine which send blocking it might be experiencing when blocked.  It is up to the client to
     * ensure the name is meaningful and possibly unique.
     * @return the returned Boolean indicates whether the suspending entity should exit from its
     * process as a result of the call to the suspending function. The caller must cause the exit
     * from the process for the entities within the batch.
     */
    suspend fun <T: BatchingEntity<T>> waitedForBatch(
        candidateForBatch: T,
        batchingQ: BatchQueue<T>,
        batchName: String = batchingQ.name,
        batchSize: Int = batchingQ.batchSize,
        predicate: (T) -> Boolean = batchingQ.batchingPredicate,
        suspensionName: String? = null
    ) : Boolean

    /**
     *  Requests a number of units of the indicated resource.
     *
     *  To give up waiting after a time limit (reneging), use `seizeOrTimeout`.
     *
     *  @param amountNeeded the number of units of the resource needed for the request.
     *   The default is 1 unit.
     *  @param resource the resource from which the units are being requested.
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param queue the queue that will hold the entity if the amount needed cannot immediately be supplied by the resource. If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling seize.
     *  @param suspensionName the name of the suspension point. can be used to identify which seize the entity is experiencing if there
     *   are more than one seize suspension points within the process. The user is responsible for uniqueness.
     *  @return the Allocation representing the request for the Resource. After returning, the allocation indicates that the units
     *  of the resource have been allocated to the entity making the request. An allocation should not be returned until
     *  all requested units of the resource have been allocated.
     */
    suspend fun seize(
        resource: Resource,
        amountNeeded: Int = 1,
        seizePriority: Int = SEIZE_PRIORITY,
        queue: RequestQ,
        suspensionName: String? = null
    ): Allocation

    /**
     *  Requests a number of units of the indicated resource.
     *  The queue that will hold the entity is internal to the resource.  If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling seize.
     *  To give up waiting after a time limit (reneging), use `seizeOrTimeout`.
     *
     *  @param amountNeeded the number of units of the resource needed for the request.
     *   The default is 1 unit.
     *  @param resource the resource from which the units are being requested.
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param suspensionName the name of the suspension point. can be used to identify which seize the entity is experiencing if there
     *   are more than one seize suspension points within the process. The user is responsible for uniqueness.
     *  @return the Allocation representing the request for the Resource. After returning, the allocation indicates that the units
     *  of the resource have been allocated to the entity making the request. An allocation should not be returned until
     *  all requested units of the resource have been allocated.
     */
    suspend fun seize(
        resource: ResourceWithQ,
        amountNeeded: Int = 1,
        seizePriority: Int = SEIZE_PRIORITY,
        suspensionName: String? = null
    ): Allocation {
        return seize(resource, amountNeeded, seizePriority, resource.myWaitingQ, suspensionName)
    }

    /**
     *  Requests a number of units of the indicated movable resource.
     *
     *  To give up waiting after a time limit (reneging), use `seizeOrTimeout`.
     *
     *  @param resource the resource from which the units are being requested.
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param queue the queue that will hold the entity if the amount needed cannot immediately be supplied by the resource. If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling seize.
     *  @param suspensionName the name of the suspension point. can be used to identify which seize the entity is experiencing if there
     *   are more than one seize suspension points within the process. The user is responsible for uniqueness.
     *  @return the Allocation representing the request for the Resource. After returning, the allocation indicates that the units
     *  of the resource have been allocated to the entity making the request. An allocation should not be returned until
     *  all requested units of the resource have been allocated.
     */
    suspend fun seize(
        resource: MovableResource,
        seizePriority: Int = SEIZE_PRIORITY,
        queue: RequestQ,
        suspensionName: String? = null
    ): Allocation {
        return seize(resource, amountNeeded = 1, seizePriority, queue, suspensionName)
    }

    /**
     *  Requests a number of units of the indicated movable resource.
     *
     *  To give up waiting after a time limit (reneging), use `seizeOrTimeout`.
     *
     *  @param resource the resource from which the units are being requested.
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param suspensionName the name of the suspension point. can be used to identify which seize the entity is experiencing if there
     *   are more than one seize suspension points within the process. The user is responsible for uniqueness.
     *  @return the Allocation representing the request for the Resource. After returning, the allocation indicates that the units
     *  of the resource have been allocated to the entity making the request. An allocation should not be returned until
     *  all requested units of the resource have been allocated.
     */
    suspend fun seize(
        resource: MovableResourceWithQ,
        seizePriority: Int = SEIZE_PRIORITY,
        suspensionName: String? = null
    ): Allocation {
        return seize(resource, amountNeeded = 1, seizePriority, resource.myWaitingQ, suspensionName)
    }

    /**
     *  Seizes units of the resource, as `seize` does, but waits for at most [timeout] time units:
     *  reneging, when the time runs out.
     *
     *  The result is satisfied with the allocation if the units are allocated in time; release it as any
     *  other. Otherwise, when the time runs out, the request leaves the queue, nothing is allocated, and
     *  the result is timed out. While it waits, the request is in the queue exactly as a `seize`
     *  request, so it is served in the same order and counted in the same way. A release at the very
     *  instant the time runs out serves it at the default priorities: the timer runs late in the
     *  instant. A request is served as its units are allocated, when its queue serves it; from then it holds
     *  them, and a failure or a capacity change in the same instant meets it as a holder. A model counts its
     *  own reneges, from `timedOut`.
     *
     *  [recordRenegedWait] decides whether a request that leaves without service records its wait in the
     *  queue's time in queue. With false, the queue's number in queue has counted the request while its
     *  time in queue leaves it out, so the two no longer agree as Little's law requires.
     *
     *  @param resource the resource to seize
     *  @param amountNeeded the number of units wanted; at least 1
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param seizePriority the priority of the yield before the request is placed, as `seize` yields
     *  @param queue the queue the request waits in
     *  @param timeoutPriority the priority of the timer's event
     *  @param recordRenegedWait whether a reneged wait is recorded in the queue's time in queue
     *  @param suspensionName the name of the suspension point
     *  @return the allocation, or that the time ran out first
     */
    suspend fun seizeOrTimeout(
        resource: Resource,
        amountNeeded: Int = 1,
        timeout: Double,
        seizePriority: Int = SEIZE_PRIORITY,
        queue: RequestQ,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        recordRenegedWait: Boolean = true,
        suspensionName: String? = null
    ): WaitResult<Allocation> {
        val trigger = resource.seizeTrigger(amountNeeded, seizePriority, queue, recordRenegedWait)
        val result = waitForFirst(trigger, timeout = timeout, timeoutPriority = timeoutPriority, suspensionName = suspensionName)
        return if (result.timedOut) WaitResult.TimedOut(result.timeWaited)
        else WaitResult.Satisfied(result.valueOf(trigger), result.timeWaited)
    }

    /**
     *  Seizes units of the resource, waiting in its own queue for at most [timeout] time units. As the
     *  form taking a queue.
     *
     *  @param resource the resource to seize
     *  @param amountNeeded the number of units wanted; at least 1
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param seizePriority the priority of the yield before the request is placed
     *  @param timeoutPriority the priority of the timer's event
     *  @param recordRenegedWait whether a reneged wait is recorded in the queue's time in queue
     *  @param suspensionName the name of the suspension point
     *  @return the allocation, or that the time ran out first
     */
    suspend fun seizeOrTimeout(
        resource: ResourceWithQ,
        amountNeeded: Int = 1,
        timeout: Double,
        seizePriority: Int = SEIZE_PRIORITY,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        recordRenegedWait: Boolean = true,
        suspensionName: String? = null
    ): WaitResult<Allocation> {
        return seizeOrTimeout(resource, amountNeeded, timeout, seizePriority, resource.myWaitingQ,
            timeoutPriority, recordRenegedWait, suspensionName)
    }

    /**
     *  Seizes the movable resource, waiting in [queue] for at most [timeout] time units. As the form
     *  for a resource, with one unit.
     *
     *  @param resource the movable resource to seize
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param seizePriority the priority of the yield before the request is placed
     *  @param queue the queue the request waits in
     *  @param timeoutPriority the priority of the timer's event
     *  @param recordRenegedWait whether a reneged wait is recorded in the queue's time in queue
     *  @param suspensionName the name of the suspension point
     *  @return the allocation, or that the time ran out first
     */
    suspend fun seizeOrTimeout(
        resource: MovableResource,
        timeout: Double,
        seizePriority: Int = SEIZE_PRIORITY,
        queue: RequestQ,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        recordRenegedWait: Boolean = true,
        suspensionName: String? = null
    ): WaitResult<Allocation> {
        return seizeOrTimeout(resource, 1, timeout, seizePriority, queue, timeoutPriority, recordRenegedWait, suspensionName)
    }

    /**
     *  Seizes the movable resource, waiting in its own queue for at most [timeout] time units.
     *
     *  @param resource the movable resource to seize
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param seizePriority the priority of the yield before the request is placed
     *  @param timeoutPriority the priority of the timer's event
     *  @param recordRenegedWait whether a reneged wait is recorded in the queue's time in queue
     *  @param suspensionName the name of the suspension point
     *  @return the allocation, or that the time ran out first
     */
    suspend fun seizeOrTimeout(
        resource: MovableResourceWithQ,
        timeout: Double,
        seizePriority: Int = SEIZE_PRIORITY,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        recordRenegedWait: Boolean = true,
        suspensionName: String? = null
    ): WaitResult<Allocation> {
        return seizeOrTimeout(resource, 1, timeout, seizePriority, resource.myWaitingQ,
            timeoutPriority, recordRenegedWait, suspensionName)
    }

    /**
     *  Requests a number of units from the indicated pool of resources
     *
     *  To give up waiting after a time limit (reneging), use `seizeOrTimeout`.
     *
     *  @param amountNeeded the number of units of the resource needed for the request.
     *   The default is 1 unit.
     *  @param resourcePool the resource pool from which the units are being requested.
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param queue the queue that will hold the entity if the amount needed cannot immediately be supplied by the resource. If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling seize.
     *  @param resourceSelectionRule The rule to use to select resources to allocate from. By default, the pool's default rule is used.
     *  @param resourceAllocationRule The rule to use to determine the resources to allocate from given the selected resources.
     *  By default, the pool's default rule is used.
     *  @param suspensionName the name of the suspension point. can be used to identify which seize the entity is experiencing if there
     *   are more than one seize suspension points within the process. The user is responsible for uniqueness.
     *  @return the Allocation representing the request for the Resource. After returning, the allocation indicates that the units
     *  of the resource have been allocated to the entity making the request. An allocation should not be returned until
     *  all requested units of the resource have been allocated.
     */
    suspend fun seize(
        resourcePool: ResourcePool,
        amountNeeded: Int = 1,
        seizePriority: Int = SEIZE_PRIORITY,
        queue: RequestQ,
        resourceSelectionRule: ResourceSelectionRuleIfc = resourcePool.defaultResourceSelectionRule,
        resourceAllocationRule: ResourceAllocationRuleIfc = resourcePool.defaultResourceAllocationRule,
        suspensionName: String? = null
    ): ResourcePoolAllocation

    /**
     *  Requests a number of units from the indicated pool of resources
     *  The queue that will hold the entity is internal to the resource pool.  If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling seize.
     *  To give up waiting after a time limit (reneging), use `seizeOrTimeout`.
     *
     *  @param amountNeeded the number of units of the resource needed for the request.
     *   The default is 1 unit.
     *  @param resourcePool the resource pool from which the units are being requested.
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param resourceSelectionRule The rule to use to select resources to allocate from. By default, the pool's default rule is used.
     *  @param resourceAllocationRule The rule to use to determine the resources to allocate from given the selected resources.
     *  By default, the pool's default rule is used.
     *  @param suspensionName the name of the suspension point. can be used to identify which seize the entity is experiencing if there
     *   are more than one seize suspension points within the process. The user is responsible for uniqueness.
     *  @return the Allocation representing the request for the Resource. After returning, the allocation indicates that the units
     *  of the resource have been allocated to the entity making the request. An allocation should not be returned until
     *  all requested units of the resource have been allocated.
     */
    suspend fun seize(
        resourcePool: ResourcePoolWithQ,
        amountNeeded: Int = 1,
        seizePriority: Int = SEIZE_PRIORITY,
        resourceSelectionRule: ResourceSelectionRuleIfc = resourcePool.defaultResourceSelectionRule,
        resourceAllocationRule: ResourceAllocationRuleIfc = resourcePool.defaultResourceAllocationRule,
        suspensionName: String? = null
    ): ResourcePoolAllocation {
        return seize(resourcePool, amountNeeded, seizePriority, resourcePool.myWaitingQ,
            resourceSelectionRule, resourceAllocationRule, suspensionName)
    }

    /**
     *  Requests a movable resource from the indicated pool of resources
     *  The queue that will hold the entity is supplied to the movable resource pool.  The
     *  movable resources in the pool will select requests from the queue. If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority
     *  attribute for use in ranking the queue prior to the calling seize.
     *
     *  To give up waiting after a time limit (reneging), use `seizeOrTimeout`.
     *
     *  @param movableResourcePool the resource pool from which the units are being requested.
     *  @param requestLocation The location of the request. The default is the entity's currentLocation
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param queue the queue that will hold the entity if the amount needed cannot immediately be supplied by the resource. If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling seize.
     *  @param resourceSelectionRule The rule to use to select resources to allocate from. If null is supplied, then
     *  the pool's default rule is used.
     *  @param resourceAllocationRule The rule to use to determine the resources to allocate from given the selected resources.
     *  By default, the pool's default rule is used.
     *  @param suspensionName the name of the suspension point. can be used to identify which seize the entity is experiencing if there
     *   are more than one seize suspension points within the process. The user is responsible for uniqueness.
     *  @return the Allocation representing the request for the Resource. After returning, the allocation indicates that the units
     *  of the resource have been allocated to the entity making the request. An allocation should not be returned until
     *  all requested units of the resource have been allocated.
     */
    suspend fun seize(
        movableResourcePool: MovableResourcePool,
        queue: RequestQ,
        requestLocation: LocationIfc = entity.currentLocation,
        seizePriority: Int = SEIZE_PRIORITY,
        resourceSelectionRule: MovableResourceSelectionRuleIfc = movableResourcePool.defaultMovableResourceSelectionRule,
        resourceAllocationRule: MovableResourceAllocationRuleIfc = movableResourcePool.defaultMovableResourceAllocationRule,
        suspensionName: String? = null
    ): Allocation

    /**
     *  Requests a movable resource from the indicated pool of resources
     *  The queue that will hold the entity is internal to the movable resource pool.  If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority
     *  attribute for use in ranking the queue prior to the calling seize.
     *
     *  To give up waiting after a time limit (reneging), use `seizeOrTimeout`.
     *
     *  @param movableResourcePoolWithQ the resource pool from which the units are being requested.
     *  @param requestLocation The location of the request. The default is the entity's currentLocation
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param resourceSelectionRule The rule to use to select resources to allocate from. By default, the pool's default rule is used.
     *  @param resourceAllocationRule The rule to use to determine the resources to allocate from given the selected resources.
     *  By default, the pool's default rule is used.
     *  @param suspensionName the name of the suspension point. can be used to identify which seize the entity is experiencing if there
     *   are more than one seize suspension points within the process. The user is responsible for uniqueness.
     *  @return the Allocation representing the request for the Resource. After returning, the allocation indicates that the units
     *  of the resource have been allocated to the entity making the request. An allocation should not be returned until
     *  all requested units of the resource have been allocated.
     */
    suspend fun seize(
        movableResourcePoolWithQ: MovableResourcePoolWithQ,
        requestLocation: LocationIfc = entity.currentLocation,
        seizePriority: Int = SEIZE_PRIORITY,
        resourceSelectionRule: MovableResourceSelectionRuleIfc = movableResourcePoolWithQ.defaultMovableResourceSelectionRule,
        resourceAllocationRule: MovableResourceAllocationRuleIfc = movableResourcePoolWithQ.defaultMovableResourceAllocationRule,
        suspensionName: String? = null
    ): Allocation {
        return seize(movableResourcePoolWithQ, movableResourcePoolWithQ.myWaitingQ, requestLocation, seizePriority,
            resourceSelectionRule, resourceAllocationRule, suspensionName)
    }

    /**
     *  Seizes units of the resource pool, as `seize` does, but waits for at most [timeout] time units.
     *  As `seizeOrTimeout` for a resource: the result is satisfied with the allocation if the units
     *  are allocated in time, or timed out; a request that leaves without service records its wait
     *  unless [recordRenegedWait] is false.
     *
     *  @param resourcePool the pool to seize from
     *  @param amountNeeded the number of units wanted; at least 1
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param seizePriority the priority of the yield before the request is placed
     *  @param queue the queue the request waits in
     *  @param resourceSelectionRule the rule that selects the members
     *  @param resourceAllocationRule the rule that allocates among them
     *  @param timeoutPriority the priority of the timer's event
     *  @param recordRenegedWait whether a reneged wait is recorded in the queue's time in queue
     *  @param suspensionName the name of the suspension point
     *  @return the allocation, or that the time ran out first
     */
    suspend fun seizeOrTimeout(
        resourcePool: ResourcePool,
        amountNeeded: Int = 1,
        timeout: Double,
        seizePriority: Int = SEIZE_PRIORITY,
        queue: RequestQ,
        resourceSelectionRule: ResourceSelectionRuleIfc = resourcePool.defaultResourceSelectionRule,
        resourceAllocationRule: ResourceAllocationRuleIfc = resourcePool.defaultResourceAllocationRule,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        recordRenegedWait: Boolean = true,
        suspensionName: String? = null
    ): WaitResult<ResourcePoolAllocation> {
        val trigger = resourcePool.seizeTrigger(amountNeeded, seizePriority, queue, resourceSelectionRule,
            resourceAllocationRule, recordRenegedWait)
        val result = waitForFirst(trigger, timeout = timeout, timeoutPriority = timeoutPriority, suspensionName = suspensionName)
        return if (result.timedOut) WaitResult.TimedOut(result.timeWaited)
        else WaitResult.Satisfied(result.valueOf(trigger), result.timeWaited)
    }

    /**
     *  Seizes units of the resource pool, waiting in its own queue for at most [timeout] time units.
     *
     *  @param resourcePool the pool to seize from
     *  @param amountNeeded the number of units wanted; at least 1
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param seizePriority the priority of the yield before the request is placed
     *  @param resourceSelectionRule the rule that selects the members
     *  @param resourceAllocationRule the rule that allocates among them
     *  @param timeoutPriority the priority of the timer's event
     *  @param recordRenegedWait whether a reneged wait is recorded in the queue's time in queue
     *  @param suspensionName the name of the suspension point
     *  @return the allocation, or that the time ran out first
     */
    suspend fun seizeOrTimeout(
        resourcePool: ResourcePoolWithQ,
        amountNeeded: Int = 1,
        timeout: Double,
        seizePriority: Int = SEIZE_PRIORITY,
        resourceSelectionRule: ResourceSelectionRuleIfc = resourcePool.defaultResourceSelectionRule,
        resourceAllocationRule: ResourceAllocationRuleIfc = resourcePool.defaultResourceAllocationRule,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        recordRenegedWait: Boolean = true,
        suspensionName: String? = null
    ): WaitResult<ResourcePoolAllocation> {
        return seizeOrTimeout(resourcePool, amountNeeded, timeout, seizePriority, resourcePool.myWaitingQ,
            resourceSelectionRule, resourceAllocationRule, timeoutPriority, recordRenegedWait, suspensionName)
    }

    /**
     *  Seizes a movable resource of the pool, as `seize` does, but waits for at most [timeout] time units.
     *  As `seizeOrTimeout` for a resource: the result is satisfied with the allocation if the units
     *  are allocated in time, or timed out; a request that leaves without service records its wait
     *  unless [recordRenegedWait] is false.
     *
     *  @param movableResourcePool the pool to seize from
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param queue the queue the request waits in
     *  @param requestLocation the location the request is made from
     *  @param seizePriority the priority of the yield before the request is placed
     *  @param resourceSelectionRule the rule that selects the movable resource
     *  @param resourceAllocationRule the rule that allocates it
     *  @param timeoutPriority the priority of the timer's event
     *  @param recordRenegedWait whether a reneged wait is recorded in the queue's time in queue
     *  @param suspensionName the name of the suspension point
     *  @return the allocation, or that the time ran out first
     */
    suspend fun seizeOrTimeout(
        movableResourcePool: MovableResourcePool,
        timeout: Double,
        queue: RequestQ,
        requestLocation: LocationIfc = entity.currentLocation,
        seizePriority: Int = SEIZE_PRIORITY,
        resourceSelectionRule: MovableResourceSelectionRuleIfc = movableResourcePool.defaultMovableResourceSelectionRule,
        resourceAllocationRule: MovableResourceAllocationRuleIfc = movableResourcePool.defaultMovableResourceAllocationRule,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        recordRenegedWait: Boolean = true,
        suspensionName: String? = null
    ): WaitResult<Allocation> {
        val trigger = movableResourcePool.seizeTrigger(queue, requestLocation, seizePriority, resourceSelectionRule,
            resourceAllocationRule, recordRenegedWait)
        val result = waitForFirst(trigger, timeout = timeout, timeoutPriority = timeoutPriority, suspensionName = suspensionName)
        return if (result.timedOut) WaitResult.TimedOut(result.timeWaited)
        else WaitResult.Satisfied(result.valueOf(trigger), result.timeWaited)
    }

    /**
     *  Seizes a movable resource of the pool, waiting in its own queue for at most [timeout] time units.
     *
     *  @param movableResourcePoolWithQ the pool to seize from
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param requestLocation the location the request is made from
     *  @param seizePriority the priority of the yield before the request is placed
     *  @param resourceSelectionRule the rule that selects the movable resource
     *  @param resourceAllocationRule the rule that allocates it
     *  @param timeoutPriority the priority of the timer's event
     *  @param recordRenegedWait whether a reneged wait is recorded in the queue's time in queue
     *  @param suspensionName the name of the suspension point
     *  @return the allocation, or that the time ran out first
     */
    suspend fun seizeOrTimeout(
        movableResourcePoolWithQ: MovableResourcePoolWithQ,
        timeout: Double,
        requestLocation: LocationIfc = entity.currentLocation,
        seizePriority: Int = SEIZE_PRIORITY,
        resourceSelectionRule: MovableResourceSelectionRuleIfc = movableResourcePoolWithQ.defaultMovableResourceSelectionRule,
        resourceAllocationRule: MovableResourceAllocationRuleIfc = movableResourcePoolWithQ.defaultMovableResourceAllocationRule,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        recordRenegedWait: Boolean = true,
        suspensionName: String? = null
    ): WaitResult<Allocation> {
        return seizeOrTimeout(movableResourcePoolWithQ, timeout, movableResourcePoolWithQ.myWaitingQ, requestLocation,
            seizePriority, resourceSelectionRule, resourceAllocationRule, timeoutPriority, recordRenegedWait, suspensionName)
    }

    /**
     *  Uses the resource with the amount of units for the delay and then releases it.
     *  Equivalent to: seize(), delay(), release()
     *
     *  @param amountNeeded the number of units of the resource needed for the request.
     *   The default is 1 unit.
     *  @param resource the resource from which the units are being requested.
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param delayDuration, the length of time required before the process continues executing, must not be negative and
     *  must be finite.
     *  @param delayPriority, since the delay is scheduled, a priority can be used to determine the order of events for
     *  delays that might be scheduled to complete at the same time.
     *  @param queue the queue that will hold the entity if the amount needed cannot immediately be supplied by the resource. If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling use.
     */
    suspend fun use(
        resource: Resource,
        amountNeeded: Int = 1,
        seizePriority: Int = SEIZE_PRIORITY,
        delayDuration: Double,
        delayPriority: Int = DELAY_PRIORITY,
        queue: RequestQ
    ) {
        val a = seize(resource, amountNeeded, seizePriority, queue)
        delay(delayDuration, delayPriority)
        release(a)
    }

    /**
     *  Uses the resource with the amount of units for the delay and then releases it.
     *  Equivalent to: seize(), delay(), release()
     *  The queue that will hold the entity is internal to the resource.  If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling use.
     *  @param amountNeeded the number of units of the resource needed for the request.
     *   The default is 1 unit.
     *  @param resource the resource from which the units are being requested.
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param delayDuration, the length of time required before the process continues executing, must not be negative and
     *  must be finite.
     *  @param delayPriority, since the delay is scheduled, a priority can be used to determine the order of events for
     *  delays that might be scheduled to complete at the same time.
     */
    suspend fun use(
        resource: ResourceWithQ,
        amountNeeded: Int = 1,
        seizePriority: Int = SEIZE_PRIORITY,
        delayDuration: Double,
        delayPriority: Int = DELAY_PRIORITY,
    ) {
        val a = seize(resource, amountNeeded, seizePriority, resource.myWaitingQ)
        delay(delayDuration, delayPriority)
        release(a)
    }

    /**
     *  Uses the resource with the amount of units for the delay and then releases it.
     *  Equivalent to: seize(), delay(), release(). The queue that will hold the entity is internal to the resource.  If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling use.
     *
     *  @param amountNeeded the number of units of the resource needed for the request.
     *   The default is 1 unit.
     *  @param resource the resource from which the units are being requested.
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param delayDuration, the length of time required before the process continues executing, must not be negative and
     *  must be finite.
     *  @param delayPriority, since the delay is scheduled, a priority can be used to determine the order of events for
     *  delays that might be scheduled to complete at the same time.
     */
    suspend fun use(
        resource: ResourceWithQ,
        amountNeeded: Int = 1,
        seizePriority: Int = SEIZE_PRIORITY,
        delayDuration: GetValueIfc,
        delayPriority: Int = DELAY_PRIORITY,
    ) {
        val a = seize(resource, amountNeeded, seizePriority)
        delay(delayDuration, delayPriority)
        release(a)
    }

    /**
     *  Uses the resource with the amount of units for the delay and then releases it.
     *  Equivalent to: seize(), delay(), release(). If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling use.
     *
     *  @param amountNeeded the number of units of the resource needed for the request.
     *   The default is 1 unit.
     *  @param resourcePool the resource from which the units are being requested.
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param delayDuration, the length of time required before the process continues executing, must not be negative and
     *  must be finite.
     *  @param delayPriority, since the delay is scheduled, a priority can be used to determine the order of events for
     *  delays that might be scheduled to complete at the same time.
     *  @param queue the queue that will hold the entity if the amount needed cannot immediately be supplied by the resource. If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling use.
     */
    suspend fun use(
        resourcePool: ResourcePool,
        amountNeeded: Int = 1,
        seizePriority: Int = SEIZE_PRIORITY,
        delayDuration: Double,
        delayPriority: Int = DELAY_PRIORITY,
        queue: RequestQ
    ) {
        val a = seize(resourcePool, amountNeeded, seizePriority, queue)
        delay(delayDuration, delayPriority)
        release(a)
    }

    /**
     *  Uses the resource with the amount of units for the delay and then releases it.
     *  Equivalent to: seize(), delay(), release(). If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling use.
     *
     *  @param amountNeeded the number of units of the resource needed for the request.
     *   The default is 1 unit.
     *  @param resourcePool the resource from which the units are being requested.
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param delayDuration, the length of time required before the process continues executing, must not be negative and
     *  must be finite.
     *  @param delayPriority, since the delay is scheduled, a priority can be used to determine the order of events for
     *  delays that might be scheduled to complete at the same time.
     *  @param queue the queue that will hold the entity if the amount needed cannot immediately be supplied by the resource. If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling use.
     */
    suspend fun use(
        resourcePool: ResourcePool,
        amountNeeded: Int = 1,
        seizePriority: Int = SEIZE_PRIORITY,
        delayDuration: GetValueIfc,
        delayPriority: Int = DELAY_PRIORITY,
        queue: RequestQ
    ) {
        val a = seize(resourcePool, amountNeeded, seizePriority, queue)
        delay(delayDuration, delayPriority)
        release(a)
    }

    /**
     *  Uses the resource with the amount of units for the delay and then releases it.
     *  Equivalent to: seize(), delay(), release()
     *  The queue that will hold the entity is internal to the resource pool.  If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling use.
     *  @param amountNeeded the number of units of the resource needed for the request.
     *   The default is 1 unit.
     *  @param resourcePool the resource from which the units are being requested.
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param delayDuration, the length of time required before the process continues executing, must not be negative and
     *  must be finite.
     *  @param delayPriority, since the delay is scheduled, a priority can be used to determine the order of events for
     *  delays that might be scheduled to complete at the same time.
     */
    suspend fun use(
        resourcePool: ResourcePoolWithQ,
        amountNeeded: Int = 1,
        seizePriority: Int = SEIZE_PRIORITY,
        delayDuration: Double,
        delayPriority: Int = DELAY_PRIORITY,
    ) {
        val a = seize(resourcePool, amountNeeded, seizePriority)
        delay(delayDuration, delayPriority)
        release(a)
    }

    /**
     *  Uses the resource with the amount of units for the delay and then releases it.
     *  Equivalent to: seize(), delay(), release()
     *  The queue that will hold the entity is internal to the resource pool.  If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling use.
     *  @param amountNeeded the number of units of the resource needed for the request.
     *   The default is 1 unit.
     *  @param resourcePool the resource from which the units are being requested.
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param delayDuration, the length of time required before the process continues executing, must not be negative and
     *  must be finite.
     *  @param delayPriority, since the delay is scheduled, a priority can be used to determine the order of events for
     *  delays that might be scheduled to complete at the same time.
     */
    suspend fun use(
        resourcePool: ResourcePoolWithQ,
        amountNeeded: Int = 1,
        seizePriority: Int = SEIZE_PRIORITY,
        delayDuration: GetValueIfc,
        delayPriority: Int = DELAY_PRIORITY,
    ) {
        val a = seize(resourcePool, amountNeeded, seizePriority)
        delay(delayDuration, delayPriority)
        release(a)
    }

    /**
     *  Uses the resource with the amount of units for the delay and then releases it.
     *  Equivalent to: seize(), delay(), release()
     *
     *  @param amountNeeded the number of units of the resource needed for the request.
     *   The default is 1 unit.
     *  @param resource the resource from which the units are being requested.
     *  @param seizePriority the priority of the event that makes the request, which orders seizes made at
     *  the same simulated instant. It does not set the request's position in the queue: that comes from the
     *  entity's `priority`, and only when the queue's discipline is RANKED.
     *  @param delayDuration, the length of time required before the process continues executing, must not be negative and
     *  must be finite.
     *  @param delayPriority, since the delay is scheduled, a priority can be used to determine the order of events for
     *  delays that might be scheduled to complete at the same time.
     *  @param queue the queue that will hold the entity if the amount needed cannot immediately be supplied by the resource. If the queue
     *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
     *  prior to the calling use.
     */
    suspend fun use(
        resource: Resource,
        amountNeeded: Int = 1,
        seizePriority: Int = SEIZE_PRIORITY,
        delayDuration: GetValueIfc,
        delayPriority: Int = DELAY_PRIORITY,
        queue: RequestQ
    ) {
        val a = seize(resource, amountNeeded, seizePriority, queue)
        delay(delayDuration, delayPriority)
        release(a)
    }

    /**
     *  A delay that reports an interruption instead of freezing. It runs as `delay` does, but if units of an
     *  allocation it depends on go missing, to a failure or a preemption under `RESUME` or `RESTART`, it ends
     *  at once and returns `DelayResult.Interrupted`, saying which allocation, why, and how much time was left.
     *  The units are usually still missing when the process runs, but may have come back in the same instant;
     *  the allocation's `hasMissingUnits` says which. The process decides what to do, for example wait for them
     *  with `restoredTrigger()` on the allocation, release it and seize another, or carry on with what it holds.
     *  When it runs to its end it returns `DelayResult.Completed`.
     *
     *  It depends on [uses], or on every allocation the entity holds when [uses] is null; an empty collection
     *  means no resource can end it. If units of one it depends on are already missing when it is called, it
     *  returns `Interrupted` at once, with nothing done and no delay, even for a duration of 0. A process
     *  interrupt holds it as it holds any delay; units going missing while it is held end it at once. Units
     *  going missing at the instant its end is due do not end it: it completes, as a plain delay does. A delay
     *  held by a process interrupt has no end due while held, so units going missing then end it, even when
     *  no time was left on it when the interrupt came.
     *
     *  @param delayDuration the length of the delay, at least 0 and finite
     *  @param uses the allocations the work depends on, each allocated to this entity; null for all it holds
     *  @param delayPriority the priority of the event that ends the delay
     *  @param suspensionName the name of the delay
     *  @return how the delay ended
     */
    suspend fun delayOrInterrupt(
        delayDuration: Double,
        uses: Collection<Allocation>? = null,
        delayPriority: Int = DELAY_PRIORITY,
        suspensionName: String? = null
    ): DelayResult

    /**
     *  As the [delayOrInterrupt] for a [Double] duration, with the duration sampled once from [delayDuration].
     *
     *  @param delayDuration the source of the length of the delay
     *  @param uses the allocations the work depends on, each allocated to this entity; null for all it holds
     *  @param delayPriority the priority of the event that ends the delay
     *  @param suspensionName the name of the delay
     *  @return how the delay ended
     */
    suspend fun delayOrInterrupt(
        delayDuration: GetValueIfc,
        uses: Collection<Allocation>? = null,
        delayPriority: Int = DELAY_PRIORITY,
        suspensionName: String? = null
    ): DelayResult {
        return delayOrInterrupt(delayDuration.value, uses, delayPriority, suspensionName)
    }

    /**
     *  Seizes [amountNeeded] units of [resource] as `seize` does, taking them from holders of lower priority
     *  when too few are free. The entity's `priority` decides: a holder whose entity's priority is a larger
     *  number is lower. Free units are taken first; then units of the lowest-priority holders, the most
     *  recently allocated first among equals, only as many as are still needed. A holder of equal or higher
     *  priority is never preempted, and the entity's own allocations never are.
     *
     *  What happens to a holder's work follows [rule]:
     *  - `RESUME` and `RESTART`: the units are taken now. The holder's delay that depends on them is held,
     *    and goes on with the time left, or starts again, when the units come back.
     *  - `FINISH`: nothing is taken in service. The entity is promised the free units and takes the rest as
     *    units of the resource are released, ahead of the waiting requests it outranks, including units
     *    going back from a loan to a holder it outranks when, with the free units, they complete what it needs
     *    (the holder is held already and stays held; units completing only part of it go back). Several such
     *    entities take released units in the order below.
     *
     *  The holder keeps its allocation. When the entity releases its allocation, the units it took go back
     *  to their holders first, the last taken first (of one preemption's holders, the earliest allocated first,
     *  since the most recently allocated was taken from first), before the queue, unless a waiting entity outranks the holder
     *  and can then take all it needs (below). A holder that releases while its units are
     *  taken ends that loan, and the units go to the queue when the entity releases them.
     *
     *  When the free units and the units of all lower-priority holders together are still too few, when the
     *  resource's capacity is less than [amountNeeded] (as off shift), or when the resource is failed or
     *  inactive, nothing is taken: the entity waits as a `seize` waits. It plans again whenever units come
     *  free or come back: at a release, at the end of a loan, at a repair, on a return to shift and at a
     *  capacity increase; at the end of a loan of a lower-priority holder, the units going back count as the
     *  holder's. So a holder never resumes ahead of a waiting entity that outranks it and can take what it needs.
     *
     *  Whenever units come free or come back, and whenever a request arrives, one order decides who gets them.
     *  The claimants are the waiting entities that called `preempt`, the `FINISH` entities still collecting
     *  their units, and the request next in line in each request queue of the resource (the first, in the
     *  queue's own order, that the free units can serve). The preempting
     *  entities are ranked by priority; among equals, one still collecting comes first, then the earliest to
     *  begin waiting, then the first. Each comes before the request next in line when it is more urgent, or
     *  equally urgent and ahead of it (by the queue's discipline in the same queue, else by the time each
     *  entered its queue). The first claimant that can be served now is served, and the order is walked again
     *  from the front. A more urgent request further back does not hold the entity back. With several request
     *  queues on the resource, the request next in line is the one that entered its queue first under the
     *  default notification rule. An arriving call is served at once exactly when this order would serve it.
     *  The entities served resume at the priority of the release or capacity change that made the units
     *  available; after any other change, at a high priority of the library's own. A movable
     *  resource cannot be preempted; use `seize` for it.
     *
     *  @param resource the resource to take units of
     *  @param amountNeeded the number of units, at least 1
     *  @param seizePriority the priority of the yield before the request is made, as for `seize`
     *  @param queue the queue the request waits in
     *  @param rule what happens to the work of the holders; by default the resource's `interruptRule`
     *  @param suspensionName the name of the suspension point
     *  @return the allocation of the units
     */
    suspend fun preempt(
        resource: Resource,
        amountNeeded: Int = 1,
        seizePriority: Int = SEIZE_PRIORITY,
        queue: RequestQ,
        rule: InterruptRule = resource.interruptRule,
        suspensionName: String? = null
    ): Allocation

    /**
     *  As the [preempt] that names a queue, waiting in the resource's own queue.
     *
     *  @param resource the resource to take units of
     *  @param amountNeeded the number of units, at least 1
     *  @param seizePriority the priority of the yield before the request is made, as for `seize`
     *  @param rule what happens to the work of the holders; by default the resource's `interruptRule`
     *  @param suspensionName the name of the suspension point
     *  @return the allocation of the units
     */
    suspend fun preempt(
        resource: ResourceWithQ,
        amountNeeded: Int = 1,
        seizePriority: Int = SEIZE_PRIORITY,
        rule: InterruptRule = resource.interruptRule,
        suspensionName: String? = null
    ): Allocation {
        return preempt(resource, amountNeeded, seizePriority, resource.myWaitingQ, rule, suspensionName)
    }

    /**
     *  Causes the process to delay (suspend execution) for the specified amount of time.
     *
     *  The delay depends on every resource the entity holds: if units of any of them go missing, to a
     *  failure or a preemption under `RESUME` or `RESTART`, the delay is held until they come back, and
     *  a delay that starts while they are missing begins held. The delay that names what it uses limits
     *  this to the allocations it names. The process is not told; to be told and decide, use
     *  `delayOrInterrupt`.
     *
     *  @param delayDuration, the length of time required before the process continues executing, must not be negative and
     *  must be finite.
     *  @param delayPriority, since the delay is scheduled, a priority can be used to determine the order of events for
     *  delays that might be scheduled to complete at the same time.
     *  @param suspensionName the name of the delay. can be used to identify which delay the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun delay(
        delayDuration: Double,
        delayPriority: Int = DELAY_PRIORITY,
        suspensionName: String? = null
    )

    /**
     *  @param delayDuration, the length of time required before the process continues executing, must not be negative and
     *  must be finite.
     *  @param delayPriority, since the delay is scheduled, a priority can be used to determine the order of events for
     *  delays that might be scheduled to complete at the same time.
     *  @param suspensionName the name of the delay. can be used to identify which delay the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun delay(
        delayDuration: GetValueIfc,
        delayPriority: Int = DELAY_PRIORITY,
        suspensionName: String? = null
    ) {
        delay(delayDuration.value, delayPriority, suspensionName)
    }

    /**
     *  Causes the process to delay for the specified amount of time, as work that depends only on the named
     *  allocations. The delay is frozen only when one of [uses] loses units, to a failure or to preemption;
     *  units of another resource the entity holds going missing do not affect it. A delay without [uses]
     *  depends on every allocation the entity holds. If units of one of [uses] are already missing when the
     *  delay begins, it begins frozen and starts when they come back.
     *
     *  @param delayDuration the length of time required before the process continues executing, must not be
     *  negative and must be finite.
     *  @param uses the allocations the work depends on; each must be allocated to this entity.
     *  @param delayPriority the priority of the event that ends the delay.
     *  @param suspensionName the name of the delay.
     */
    suspend fun delay(
        delayDuration: Double,
        uses: Collection<Allocation>,
        delayPriority: Int = DELAY_PRIORITY,
        suspensionName: String? = null
    )

    /**
     *  As the delay with [uses] for a [Double] duration, with the duration drawn from [delayDuration].
     *
     *  @param delayDuration the source of the length of the delay.
     *  @param uses the allocations the work depends on; each must be allocated to this entity.
     *  @param delayPriority the priority of the event that ends the delay.
     *  @param suspensionName the name of the delay.
     */
    suspend fun delay(
        delayDuration: GetValueIfc,
        uses: Collection<Allocation>,
        delayPriority: Int = DELAY_PRIORITY,
        suspensionName: String? = null
    ) {
        delay(delayDuration.value, uses, delayPriority, suspensionName)
    }

    /**
     *  Causes movement of the entity from the specified location to the specified location at
     *  the supplied velocity.  If the entity is not currently at [fromLoc] then its
     *  current location is quietly set to [fromLoc], without movement before the move commences.
     *  To move directly from the current location, use moveTo().
     *  @param fromLoc, the location from which the entity is supposed to move
     *  @param toLoc the location to which the entity is supposed to move
     *  @param velocity the velocity associated with the movement
     *  @param movePriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param suspensionName the name of the delay. can be used to identify which delay the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun move(
        fromLoc: LocationIfc,
        toLoc: LocationIfc,
        velocity: Double = entity.velocity.value,
        movePriority: Int = MOVE_PRIORITY,
        suspensionName: String? = null
    )

    /**
     *  Causes movement of the entity from the specified location to the specified location at
     *  the supplied velocity.  If the entity is not currently at [fromLoc] then its
     *  current location is quietly set to [fromLoc], without movement before the move commences.
     *  To move directly from the current location, use moveTo().
     *  @param fromLoc, the location from which the entity is supposed to move
     *  @param toLoc the location to which the entity is supposed to move
     *  @param velocity the velocity associated with the movement
     *  @param movePriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param suspensionName the name of the delay. can be used to identify which delay the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun move(
        fromLoc: LocationIfc,
        toLoc: LocationIfc,
        velocity: GetValueIfc = entity.velocity,
        movePriority: Int = MOVE_PRIORITY,
        suspensionName: String? = null
    ) {
        move(fromLoc, toLoc, velocity.value, movePriority, suspensionName)
    }

    /**
     *  Causes movement of the spatial element from its current location to the specified location at
     *  the supplied velocity.  The entity will experience the time needed to move the spatial element.
     *
     *  @param spatialElement, the spatial element that will be moved
     *  @param toLoc the location to which the entity is supposed to move
     *  @param velocity the velocity associated with the movement
     *  @param movePriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param suspensionName the name of the delay. can be used to identify which delay the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun move(
        spatialElement: SpatialElementIfc,
        toLoc: LocationIfc,
        velocity: Double,
        movePriority: Int = MOVE_PRIORITY,
        suspensionName: String? = null
    )

    /**
     *  Causes movement of the movable resource from its current location to the specified location at
     *  the supplied velocity. The entity experiences the time needed for the movable resource to move
     *  to the specified location.
     *
     *  @param movableResource, the spatial element that will be moved
     *  @param toLoc the location to which the entity is supposed to move
     *  @param velocity the velocity associated with the movement
     *  @param movePriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param suspensionName the name of the delay. can be used to identify which delay the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun move(
        movableResource: MovableResource,
        toLoc: LocationIfc,
        velocity: Double = movableResource.velocity.value,
        movePriority: Int = MOVE_PRIORITY,
        suspensionName: String? = null
    ) {
        movableResource.isMovingEmpty = true
        move(movableResource as SpatialElementIfc, toLoc, velocity, movePriority, suspensionName)
        movableResource.isMovingEmpty = false
    }

    /**
     *  Causes movement of the movable resource from its current location to the specified location at
     *  the supplied velocity. The entity experiences the time needed for the movable resource to move
     *  to the specified location.
     *
     *  @param movableResourceWithQ, the spatial element that will be moved
     *  @param toLoc the location to which the entity is supposed to move
     *  @param velocity the velocity associated with the movement
     *  @param movePriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param suspensionName the name of the delay. can be used to identify which delay the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun move(
        movableResourceWithQ: MovableResourceWithQ,
        toLoc: LocationIfc,
        velocity: Double = movableResourceWithQ.velocity.value,
        movePriority: Int = MOVE_PRIORITY,
        suspensionName: String? = null
    ) {
        movableResourceWithQ.isMovingEmpty = true
        move(movableResourceWithQ as SpatialElementIfc, toLoc, velocity, movePriority, suspensionName)
        movableResourceWithQ.isMovingEmpty = false
    }

    /**
     *  Causes movement of the entity and the spatial element from the current location to the specified location at
     *  the supplied velocity. The entity and the spatial element must be at the same location to start the movement.
     *  If not specified, the default velocity of the spatial element is used for the movement.
     *
     *  @param spatialElement, the spatial element that will be moved
     *  @param toLoc the location to which the entity is supposed to move
     *  @param velocity the velocity associated with the movement
     *  @param movePriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param suspensionName the name of the delay. can be used to identify which delay the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun moveWith(
        spatialElement: SpatialElementIfc,
        toLoc: LocationIfc,
        velocity: Double,
        movePriority: Int = MOVE_PRIORITY,
        suspensionName: String? = null
    )

    /**
     *  Causes movement of the entity and the movable resource from the current location to the specified location at
     *  the supplied velocity. The entity and the movable resource must be at the same location to start the movement.
     *  If not specified, the default velocity of the spatial element is used for the movement.
     *
     *  @param movableResource, the spatial element that will be moved
     *  @param toLoc the location to which the entity is supposed to move
     *  @param velocity the velocity associated with the movement
     *  @param movePriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param suspensionName the name of the delay. can be used to identify which delay the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun moveWith(
        movableResource: MovableResource,
        toLoc: LocationIfc,
        velocity: Double = movableResource.velocity.value,
        movePriority: Int = MOVE_PRIORITY,
        suspensionName: String? = null
    )

    /**
     *  Causes movement of the entity and the movable resource from the current location to the specified location at
     *  the supplied velocity. The entity and the movable resource must be at the same location to start the movement.
     *  If not specified, the default velocity of the spatial element is used for the movement.
     *
     *  @param movableResourceWithQ, the spatial element that will be moved
     *  @param toLoc the location to which the entity is supposed to move
     *  @param velocity the velocity associated with the movement
     *  @param movePriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param suspensionName the name of the delay. can be used to identify which delay the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun moveWith(
        movableResourceWithQ: MovableResourceWithQ,
        toLoc: LocationIfc,
        velocity: Double = movableResourceWithQ.velocity.value,
        movePriority: Int = MOVE_PRIORITY,
        suspensionName: String? = null
    )

    /**
     *  Causes transport of the entity via the movable resource from the entity's current location to the specified location at
     *  the supplied velocities.  The entity experiences the time for the movable resource to move to its current location.
     *  If not specified, the default velocity of the movable resource is used for the movement.  If the home base option is
     *  specified, the entity does not experience the time for the movable resource to proceed to its home base after
     *  the entity releases the movable resource.
     *
     *  If the queue is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute \
     *  for use in ranking the queue prior to the calling for transport.
     *
     *  @param movableResource, the spatial element that will be moved
     *  @param toLoc the location to which the entity is supposed to move
     *  @param emptyVelocity the velocity associated with the movement to the entity's location
     *  @param transportVelocity the velocity associated with the movement to the desired location
     *  @param transportQ the queue that the entity waits in if the resource is busy
     *  @param requestPriority a priority can be used to determine the priority of the underlying (seize) call
     *  associated with the transport request. This is not the priority associated with waiting in a queue.
     *  @param emptyMovePriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param transportPriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param sendToHomeBaseOption If true, and there are no pending requests, and the selected movable resource has a home base,
     *  it will be sent to the home base after the transport. The default is false.
     */
    suspend fun transportWith(
        movableResource: MovableResource,
        toLoc: LocationIfc,
        emptyVelocity: Double = movableResource.velocity.value,
        transportVelocity: Double = movableResource.velocity.value,
        transportQ: RequestQ,
        loadingDelay: GetValueIfc = ConstantRV.ZERO,
        unLoadingDelay: GetValueIfc = ConstantRV.ZERO,
        requestPriority: Int = TRANSPORT_REQUEST_PRIORITY,
        emptyMovePriority: Int = MOVE_PRIORITY,
        loadingPriority: Int = DELAY_PRIORITY,
        transportPriority: Int = MOVE_PRIORITY,
        unLoadingPriority: Int = DELAY_PRIORITY,
        sendToHomeBaseOption: Boolean = false
    ) {
        val a = seize(movableResource, seizePriority = requestPriority, queue = transportQ)
        move(movableResource, entity.currentLocation, emptyVelocity, emptyMovePriority)
        if (loadingDelay != ConstantRV.ZERO) {
            delay(loadingDelay, loadingPriority)
        }
        moveWith(movableResource, toLoc, transportVelocity, transportPriority)
        if (unLoadingDelay != ConstantRV.ZERO) {
            delay(unLoadingDelay, unLoadingPriority)
        }
        release(a)
        if (sendToHomeBaseOption){
            if (movableResource.hasHomeBase){
                if (transportQ.isEmpty){
                    movableResource.sendToHomeBase()
                    yield()
                }
            }
        }
    }

    /**
     *  Causes transport of the entity via the movable resource from the entity's current location to the specified location at
     *  the supplied velocities.  The entity experiences the time for the movable resource to move to its current location.
     *  If not specified, the default velocity of the movable resource is used for the movement.  If the home base option is
     *  specified, the entity does not experience the time for the movable resource to proceed to its home base after
     *  the entity releases the movable resource.
     *
     *  If the queue is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute \
     *  for use in ranking the queue prior to the calling for transport.
     *
     *  @param movableResourceWithQ, the spatial element that will be moved
     *  @param toLoc the location to which the entity is supposed to move
     *  @param emptyVelocity the velocity associated with the movement to the entity's location
     *  @param transportVelocity the velocity associated with the movement to the desired location
     *  @param requestPriority a priority can be used to determine the priority of the underlying (seize) call
     *  associated with the transport request. This is not the priority associated with waiting in a queue.
     *  @param emptyMovePriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param transportPriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param sendToHomeBaseOption If true, and there are no pending requests, and the selected movable resource has a home base,
     *  it will be sent to the home base after the transport. The default is false.
     */
    suspend fun transportWith(
        movableResourceWithQ: MovableResourceWithQ,
        toLoc: LocationIfc,
        emptyVelocity: Double = movableResourceWithQ.velocity.value,
        transportVelocity: Double = movableResourceWithQ.velocity.value,
        loadingDelay: GetValueIfc = ConstantRV.ZERO,
        unLoadingDelay: GetValueIfc = ConstantRV.ZERO,
        requestPriority: Int = TRANSPORT_REQUEST_PRIORITY,
        emptyMovePriority: Int = MOVE_PRIORITY,
        loadingPriority: Int = DELAY_PRIORITY,
        transportPriority: Int = MOVE_PRIORITY,
        unLoadingPriority: Int = DELAY_PRIORITY,
        sendToHomeBaseOption: Boolean = false
    ) {
        val a = seize(movableResourceWithQ, seizePriority = requestPriority)
        move(movableResourceWithQ, entity.currentLocation, emptyVelocity, emptyMovePriority)
        if (loadingDelay != ConstantRV.ZERO) {
            delay(loadingDelay, loadingPriority)
        }
        moveWith(movableResourceWithQ, toLoc, transportVelocity, transportPriority)
        if (unLoadingDelay != ConstantRV.ZERO) {
            delay(unLoadingDelay, unLoadingPriority)
        }
        release(a)
        if (sendToHomeBaseOption){
            if (movableResourceWithQ.hasHomeBase){
                if (movableResourceWithQ.waitingQ.isEmpty){
                    movableResourceWithQ.sendToHomeBase()
                    yield()
                }
            }
        }
    }

    /**
     *  Causes transport of the entity via a movable resource within the fleet from the entity's current location to the specified location at
     *  the supplied velocities.
     *  If not specified, the default velocity of the movable resource is used for the movement.
     *
     *  If the queue is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute \
     *  for use in ranking the queue prior to the calling for transport.
     *
     *  @param fleet, the pool of movable resources
     *  @param toLoc the location to which the entity is supposed to move
     *  @param emptyVelocity the velocity associated with the movement to the entity's location
     *  @param transportVelocity the velocity associated with the movement to the desired location
     *  @param requestPriority a priority can be used to determine the priority of the underlying (seize) call
     *  associated with the transport request. This is not the priority associated with waiting in a queue.
     *  @param emptyMovePriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param transportPriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param sendToHomeBaseOption If true, and there are no pending requests, and the selected movable resource has a home base,
     *  it will be sent to the home base after the transport. The default is false.
     */
    suspend fun transportWith(
        fleet: MovableResourcePool,
        toLoc: LocationIfc,
        emptyVelocity: Double = fleet.velocity.value,
        transportVelocity: Double = fleet.velocity.value,
        transportQ: RequestQ,
        loadingDelay: GetValueIfc = ConstantRV.ZERO,
        unLoadingDelay: GetValueIfc = ConstantRV.ZERO,
        requestPriority: Int = TRANSPORT_REQUEST_PRIORITY,
        emptyMovePriority: Int = MOVE_PRIORITY,
        loadingPriority: Int = DELAY_PRIORITY,
        transportPriority: Int = MOVE_PRIORITY,
        unLoadingPriority: Int = DELAY_PRIORITY,
        resourceSelectionRule: MovableResourceSelectionRuleIfc = fleet.defaultMovableResourceSelectionRule,
        resourceAllocationRule: MovableResourceAllocationRuleIfc = fleet.defaultMovableResourceAllocationRule,
        sendToHomeBaseOption: Boolean = false
    ) {
        val a = seize(fleet, seizePriority = requestPriority, queue = transportQ,
            resourceSelectionRule = resourceSelectionRule, resourceAllocationRule = resourceAllocationRule)
        // must be 1 allocation for 1 unit seized
        val movableResource = a.myResource as MovableResource
        move(movableResource, entity.currentLocation, emptyVelocity, emptyMovePriority)
        if (loadingDelay != ConstantRV.ZERO) {
            delay(loadingDelay, loadingPriority)
        }
        moveWith(movableResource, toLoc, transportVelocity, transportPriority)
        if (unLoadingDelay != ConstantRV.ZERO) {
            delay(unLoadingDelay, unLoadingPriority)
        }
        release(a)
        if (sendToHomeBaseOption){
            if (movableResource.hasHomeBase){
                if (transportQ.isEmpty){
                    movableResource.sendToHomeBase()
                    yield()
                }
            }
        }
    }

    /**
     *  Causes transport of the entity via a movable resource within the fleet from the entity's current location to the specified location at
     *  the supplied velocities.
     *  If not specified, the default velocity of the movable resource is used for the movement.
     *
     *  If the queue is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute \
     *  for use in ranking the queue prior to the calling for transport.
     *
     *  @param fleet, the pool of movable resources
     *  @param toLoc the location to which the entity is supposed to move
     *  @param emptyVelocity the velocity associated with the movement to the entity's location
     *  @param transportVelocity the velocity associated with the movement to the desired location
     *  @param requestPriority a priority can be used to determine the priority of the underlying (seize) call
     *  associated with the transport request. This is not the priority associated with waiting in a queue.
     *  @param emptyMovePriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param transportPriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param sendToHomeBaseOption If true, and there are no pending requests, and the selected movable resource has a home base,
     *  it will be sent to the home base after the transport
     */
    suspend fun transportWith(
        fleet: MovableResourcePoolWithQ,
        toLoc: LocationIfc,
        emptyVelocity: Double = fleet.velocity.value,
        transportVelocity: Double = fleet.velocity.value,
        loadingDelay: GetValueIfc = ConstantRV.ZERO,
        unLoadingDelay: GetValueIfc = ConstantRV.ZERO,
        requestPriority: Int = TRANSPORT_REQUEST_PRIORITY,
        emptyMovePriority: Int = MOVE_PRIORITY,
        loadingPriority: Int = DELAY_PRIORITY,
        transportPriority: Int = MOVE_PRIORITY,
        unLoadingPriority: Int = DELAY_PRIORITY,
        resourceSelectionRule: MovableResourceSelectionRuleIfc = fleet.defaultMovableResourceSelectionRule,
        resourceAllocationRule: MovableResourceAllocationRuleIfc = fleet.defaultMovableResourceAllocationRule,
        sendToHomeBaseOption: Boolean = false
    ) {
        val a = seize(fleet, seizePriority = requestPriority, queue = fleet.myWaitingQ,
            resourceSelectionRule = resourceSelectionRule, resourceAllocationRule = resourceAllocationRule)
        // must be 1 allocation for 1 unit seized because there is only 1 unit in each
        val movableResource = a.myResource as MovableResource
        move(movableResource, entity.currentLocation, emptyVelocity, emptyMovePriority)
        if (loadingDelay != ConstantRV.ZERO) {
            delay(loadingDelay, loadingPriority)
        }
        moveWith(movableResource, toLoc, transportVelocity, transportPriority)
        if (unLoadingDelay != ConstantRV.ZERO) {
            delay(unLoadingDelay, unLoadingPriority)
        }
        release(a)
        if (sendToHomeBaseOption){
            if (movableResource.hasHomeBase){
                if (fleet.myWaitingQ.isEmpty){
                    movableResource.sendToHomeBase()
                    yield()
                }
            }
        }
    }

    /**
     *  Causes movement of the entity from its current location to the specified location at
     *  the supplied velocity.
     *
     *  When the spatial model is a `GuidedPathNetwork`, `moveTo` uses only its shortest-path distances.
     *  Zones, link types and direction locks govern guided transporters and AGVs, not entities moving
     *  themselves.
     *  @param toLoc the location to which the entity is supposed to move
     *  @param velocity the velocity associated with the movement
     *  @param movePriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param suspensionName the name of the delay. can be used to identify which delay the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun moveTo(
        toLoc: LocationIfc,
        velocity: Double,
        movePriority: Int = MOVE_PRIORITY,
        suspensionName: String? = null
    ) {
        move(entity.currentLocation, toLoc, velocity, movePriority, suspensionName)
    }

    /**
     *  Causes movement of the entity from its current location to the specified location at
     *  the supplied velocity.
     *
     *  When the spatial model is a `GuidedPathNetwork`, `moveTo` uses only its shortest-path distances.
     *  Zones, link types and direction locks govern guided transporters and AGVs, not entities moving
     *  themselves.
     *  @param toLoc the location to which the entity is supposed to move
     *  @param velocity the velocity associated with the movement
     *  @param movePriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param suspensionName the name of the delay. can be used to identify which delay the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun moveTo(
        toLoc: LocationIfc,
        velocity: GetValueIfc = entity.velocity,
        movePriority: Int = MOVE_PRIORITY,
        suspensionName: String? = null
    ) {
        moveTo(toLoc, velocity.value, movePriority, suspensionName)
    }

    /**
     *  Causes movement of the entity from its current location to the specified location
     *  using the entity's default velocity.
     *
     *  When the spatial model is a `GuidedPathNetwork`, `moveTo` uses only its shortest-path distances.
     *  Zones, link types and direction locks govern guided transporters and AGVs, not entities moving
     *  themselves.
     *
     *  @param toLoc the location to which the entity is supposed to move
     *  @param movePriority, since the move is scheduled, a priority can be used to determine the order of events for
     *  moves that might be scheduled to complete at the same time.
     *  @param suspensionName the name of the delay. can be used to identify which delay the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     */
    suspend fun moveTo(
        toLoc: LocationIfc,
        movePriority: Int = MOVE_PRIORITY,
        suspensionName: String? = null
    ) {
        move(entity.currentLocation, toLoc, entity.velocity, movePriority, suspensionName)
    }

    /**
     *  Moves the entity to the location named [locationName] in its own spatial model (the model of
     *  its current location) at the supplied velocity. See the `moveTo` that takes a location.
     *
     *  @param locationName the name of the location, as that spatial model's `requireLocation` knows it
     *  @param velocity the velocity associated with the movement
     *  @param movePriority a priority for moves scheduled to complete at the same time
     *  @param suspensionName the name of the delay
     *  @throws IllegalArgumentException when the spatial model has no location by that name
     */
    suspend fun moveTo(
        locationName: String,
        velocity: Double,
        movePriority: Int = MOVE_PRIORITY,
        suspensionName: String? = null
    ) {
        moveTo(entity.currentLocation.spatialModel.requireLocation(locationName), velocity, movePriority, suspensionName)
    }

    /**
     *  Moves the entity to the location named [locationName] in its own spatial model (the model of
     *  its current location), drawing the velocity from [velocity]. See the `moveTo` that takes a
     *  location.
     *
     *  @param locationName the name of the location, as that spatial model's `requireLocation` knows it
     *  @param velocity the velocity associated with the movement
     *  @param movePriority a priority for moves scheduled to complete at the same time
     *  @param suspensionName the name of the delay
     *  @throws IllegalArgumentException when the spatial model has no location by that name
     */
    suspend fun moveTo(
        locationName: String,
        velocity: GetValueIfc = entity.velocity,
        movePriority: Int = MOVE_PRIORITY,
        suspensionName: String? = null
    ) {
        moveTo(entity.currentLocation.spatialModel.requireLocation(locationName), velocity, movePriority, suspensionName)
    }

    /**
     *  Moves the entity to the location named [locationName] in its own spatial model (the model of
     *  its current location) at the entity's default velocity. See the `moveTo` that takes a location.
     *
     *  @param locationName the name of the location, as that spatial model's `requireLocation` knows it
     *  @param movePriority a priority for moves scheduled to complete at the same time
     *  @param suspensionName the name of the delay
     *  @throws IllegalArgumentException when the spatial model has no location by that name
     */
    suspend fun moveTo(
        locationName: String,
        movePriority: Int = MOVE_PRIORITY,
        suspensionName: String? = null
    ) {
        moveTo(entity.currentLocation.spatialModel.requireLocation(locationName), movePriority, suspensionName)
    }

    /**
     *  Releases the allocation of the resource
     *
     *  If the allocation was made to satisfy a request against a *pool*, the waiting requests in
     *  the queue name the pool rather than the member that happened to be allocated, so the release
     *  processes that queue on the pool's behalf. The allocation records which pool it came from, so
     *  this is automatic and the caller does not choose. Releasing a member allocation of a pool
     *  therefore still wakes the entities queued for that pool.
     *
     *  An allocation made by `preempt` gives the units it took back to the holders it took them from
     *  first, and they go on with their work; only the rest reach the waiting requests. Releasing an
     *  allocation whose units are taken by a preemption ends that loan: those units reach the queue
     *  when the preemptor releases them.
     *
     *  @param allocation represents an allocation of so many units of a resource to an entity
     *  @param releasePriority the priority associated with this release. This priority is used
     *  to order the resumption events associated with the release. If multiple releases occur at the same
     *  simulated time, this priority can be used to order the associated resumption of dependent processes.
     */
    fun release(allocation: Allocation, releasePriority: Int = RELEASE_PRIORITY)

    /**
     *  Releases ANY(ALL) allocations related to the resource that are allocated
     *  to the entity currently executing this process
     *
     *  @param resource the resource to release
     *  @param releasePriority the priority associated with this release. This priority is used
     *  to order the resumption events associated with the release. If multiple releases occur at the same
     *  simulated time, this priority can be used to order the associated resumption of dependent processes.
     */
    fun release(resource: Resource, releasePriority: Int = RELEASE_PRIORITY)

    /**
     *  Releases ALL the resources that the entity has currently allocated to it
     *  @param releasePriority the priority associated with this release. This priority is used
     *  to order the resumption events associated with the release. If multiple releases occur at the same
     *  simulated time, this priority can be used to order the associated resumption of dependent processes.
     */
    fun releaseAllResources(releasePriority: Int = RELEASE_PRIORITY)

    /**
     * Releases the allocations associated with using a ResourcePool
     *  @param releasePriority the priority associated with this release. This priority is used
     *  to order the resumption events associated with the release. If multiple releases occur at the same
     *  simulated time, this priority can be used to order the associated resumption of dependent processes.
     */
    fun release(pooledAllocation: ResourcePoolAllocation, releasePriority: Int = RELEASE_PRIORITY)

    /**
     *  Releases [pooledAllocation] and moves every member it covered into [into], in one step: the members leave the
     *  allocation's pool, are released, join [into], and are then offered to the requests waiting for [into]. The
     *  old pool's waiting requests are offered nothing, since the members are no longer its own. A member whose
     *  failure falls due at the release joins [into] failed. Releasing into the allocation's own pool is an ordinary
     *  release. A model that wants only some members to move moves the others back with `ResourcePool.transfer`.
     *
     *  @param pooledAllocation the allocation to release
     *  @param into the pool the members join
     *  @param releasePriority the priority of the resumptions the offer makes, as for any release
     *  @throws IllegalArgumentException when `pooledAllocation.canReleaseInto(into)` is false, naming the rule
     */
    fun release(pooledAllocation: ResourcePoolAllocation, into: ResourcePool, releasePriority: Int = RELEASE_PRIORITY)

    /**
     *  Releases [allocation], made by a movable resource pool, and moves its resource into the movable pool [into],
     *  in one step: the resource leaves the allocation's pool, is released, joins [into], takes [into]'s velocity
     *  for the rest of the replication, and is then offered to the requests waiting for [into]. Releasing into the
     *  allocation's own pool is an ordinary release.
     *
     *  @param allocation the allocation to release
     *  @param into the movable pool the resource joins
     *  @param releasePriority the priority of the resumptions the offer makes, as for any release
     *  @throws IllegalArgumentException when `allocation.canReleaseInto(into)` is false, naming the rule
     */
    fun release(allocation: Allocation, into: MovableResourcePool, releasePriority: Int = RELEASE_PRIORITY)

    /**
     *  Takes a resource from [depot]: seizes one unit of a resource at the depot, waiting in the depot's take queue
     *  until one can be taken, as a seize waits. The resource is taken whole: it is offered to no other take until
     *  it is returned. Give it back with `returnTo`, at this depot or another.
     *
     *  @param depot the depot to take from
     *  @param seizePriority the priority of the yield before the request is placed, as for `seize`
     *  @param takeRule which resource at the depot to take; null for the depot's `defaultTakeRule`
     *  @param suspensionName the name of the suspension point
     *  @return the allocation of the resource
     */
    suspend fun take(
        depot: ResourceDepot,
        seizePriority: Int = SEIZE_PRIORITY,
        takeRule: ResourceSelectionRuleIfc? = null,
        suspensionName: String? = null
    ): ResourcePoolAllocation = seize(
        depot.myPool, 1, seizePriority, depot.myTakeQueue, takeRule ?: depot.defaultTakeRule,
        depot.myPool.defaultResourceAllocationRule, suspensionName
    )

    /**
     *  Takes a resource from [depot], waiting at most [timeout] time units, as `take`.
     *
     *  @param depot the depot to take from
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param seizePriority the priority of the yield before the request is placed
     *  @param takeRule which resource at the depot to take; null for the depot's `defaultTakeRule`
     *  @param timeoutPriority the priority of the timer's event
     *  @param recordRenegedWait whether a request that leaves without service records its wait in the take queue
     *  @param suspensionName the name of the suspension point
     *  @return the allocation, or that the time ran out first
     */
    suspend fun takeOrTimeout(
        depot: ResourceDepot,
        timeout: Double,
        seizePriority: Int = SEIZE_PRIORITY,
        takeRule: ResourceSelectionRuleIfc? = null,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        recordRenegedWait: Boolean = true,
        suspensionName: String? = null
    ): WaitResult<ResourcePoolAllocation> {
        val trigger = depot.takeTrigger(seizePriority, takeRule, recordRenegedWait)
        val result = waitForFirst(trigger, timeout = timeout, timeoutPriority = timeoutPriority, suspensionName = suspensionName)
        return if (result.timedOut) WaitResult.TimedOut(result.timeWaited)
        else WaitResult.Satisfied(result.valueOf(trigger), result.timeWaited)
    }

    /**
     *  Returns the resource of [allocation] into [depot], waiting for a space. With a space free and no returning
     *  entity waiting, the resource is returned at once; otherwise the entity waits in the depot's return queue,
     *  first come, first served, and a space is reserved for it when one frees. A resource taken from this depot is
     *  released as an ordinary release; one taken elsewhere is released into the depot's pool.
     *
     *  @param allocation the allocation of the resource; `depot.canReturnTo(allocation)` is the check
     *  @param depot the depot to return it into
     *  @param returnPriority the priority at which the entity resumes when a space is reserved for it
     *  @param releasePriority the priority of the release, as for any release
     *  @param suspensionName the name of the suspension point
     *  @throws IllegalArgumentException when `depot.canReturnTo(allocation)` is false
     *  @throws IllegalStateException when the entity is in a queue, since it waits in the depot's return queue;
     *  `entity.isQueued` is the check
     */
    suspend fun returnTo(
        allocation: ResourcePoolAllocation,
        depot: ResourceDepot,
        returnPriority: Int = SEIZE_PRIORITY,
        releasePriority: Int = RELEASE_PRIORITY,
        suspensionName: String? = null
    ) {
        val trigger = depot.returnTrigger(allocation, returnPriority, releasePriority, recordRenegedWait = true)
        waitForFirst(trigger, suspensionName = suspensionName)
    }

    /**
     *  Returns the resource of [allocation] into [depot], waiting at most [timeout] time units for a space, as
     *  `returnTo`. On a timeout the entity still holds the allocation.
     *
     *  @param allocation the allocation of the resource; `depot.canReturnTo(allocation)` is the check
     *  @param depot the depot to return it into
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param returnPriority the priority at which the entity resumes when a space is reserved for it
     *  @param releasePriority the priority of the release
     *  @param timeoutPriority the priority of the timer's event
     *  @param recordRenegedWait whether a return that leaves without a space records its wait in the return queue
     *  @param suspensionName the name of the suspension point
     *  @return satisfied when the resource was returned, or that the time ran out first
     *  @throws IllegalArgumentException when `depot.canReturnTo(allocation)` is false
     *  @throws IllegalStateException when the entity is in a queue, since it waits in the depot's return queue;
     *  `entity.isQueued` is the check
     */
    suspend fun returnToOrTimeout(
        allocation: ResourcePoolAllocation,
        depot: ResourceDepot,
        timeout: Double,
        returnPriority: Int = SEIZE_PRIORITY,
        releasePriority: Int = RELEASE_PRIORITY,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        recordRenegedWait: Boolean = true,
        suspensionName: String? = null
    ): WaitResult<Unit> {
        val trigger = depot.returnTrigger(allocation, returnPriority, releasePriority, recordRenegedWait)
        val result = waitForFirst(trigger, timeout = timeout, timeoutPriority = timeoutPriority, suspensionName = suspensionName)
        return if (result.timedOut) WaitResult.TimedOut(result.timeWaited) else WaitResult.Satisfied(Unit, result.timeWaited)
    }

    /**
     *  Takes a movable resource from the located [depot], waiting in the depot's take queue until one can be taken.
     *  The resource stays at the depot's location; move it with the movement verbs.
     *
     *  @param depot the depot to take from
     *  @param requestLocation where the request is made from, which the take rule may use; the entity's location
     *  by default
     *  @param seizePriority the priority of the yield before the request is placed, as for `seize`
     *  @param takeRule which resource at the depot to take; null for the depot's `defaultTakeRule`
     *  @param suspensionName the name of the suspension point
     *  @return the allocation of the resource
     */
    suspend fun take(
        depot: MovableResourceDepot,
        requestLocation: LocationIfc = entity.currentLocation,
        seizePriority: Int = SEIZE_PRIORITY,
        takeRule: MovableResourceAllocationRuleIfc? = null,
        suspensionName: String? = null
    ): Allocation = seize(
        depot.myPool, depot.myTakeQueue, requestLocation, seizePriority,
        depot.myPool.defaultMovableResourceSelectionRule, takeRule ?: depot.defaultTakeRule, suspensionName
    )

    /**
     *  Takes a movable resource from the located [depot], waiting at most [timeout] time units, as `take`.
     *
     *  @param depot the depot to take from
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param requestLocation where the request is made from; null for the entity's location when the wait starts
     *  @param seizePriority the priority of the yield before the request is placed
     *  @param takeRule which resource at the depot to take; null for the depot's `defaultTakeRule`
     *  @param timeoutPriority the priority of the timer's event
     *  @param recordRenegedWait whether a request that leaves without service records its wait in the take queue
     *  @param suspensionName the name of the suspension point
     *  @return the allocation, or that the time ran out first
     */
    suspend fun takeOrTimeout(
        depot: MovableResourceDepot,
        timeout: Double,
        requestLocation: LocationIfc? = null,
        seizePriority: Int = SEIZE_PRIORITY,
        takeRule: MovableResourceAllocationRuleIfc? = null,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        recordRenegedWait: Boolean = true,
        suspensionName: String? = null
    ): WaitResult<Allocation> {
        val trigger = depot.takeTrigger(requestLocation, seizePriority, takeRule, recordRenegedWait)
        val result = waitForFirst(trigger, timeout = timeout, timeoutPriority = timeoutPriority, suspensionName = suspensionName)
        return if (result.timedOut) WaitResult.TimedOut(result.timeWaited)
        else WaitResult.Satisfied(result.valueOf(trigger), result.timeWaited)
    }

    /**
     *  Returns the movable resource of [allocation] into the located [depot], waiting for a space, as `returnTo` for
     *  an ordinary depot. The resource must already be at the depot's location; it waits there, held by the entity.
     *  A resource taken from another pool takes the depot's velocity.
     *
     *  @param allocation the allocation of the resource; `depot.canReturnTo(allocation)` is the check
     *  @param depot the depot to return it into
     *  @param returnPriority the priority at which the entity resumes when a space is reserved for it
     *  @param releasePriority the priority of the release, as for any release
     *  @param suspensionName the name of the suspension point
     *  @throws IllegalArgumentException when `depot.canReturnTo(allocation)` is false
     *  @throws IllegalStateException when the entity is in a queue, since it waits in the depot's return queue;
     *  `entity.isQueued` is the check
     */
    suspend fun returnTo(
        allocation: Allocation,
        depot: MovableResourceDepot,
        returnPriority: Int = SEIZE_PRIORITY,
        releasePriority: Int = RELEASE_PRIORITY,
        suspensionName: String? = null
    ) {
        val trigger = depot.returnTrigger(allocation, returnPriority, releasePriority, recordRenegedWait = true)
        waitForFirst(trigger, suspensionName = suspensionName)
    }

    /**
     *  Returns the movable resource of [allocation] into the located [depot], waiting at most [timeout] time units
     *  for a space, as `returnTo`. On a timeout the entity still holds the allocation.
     *
     *  @param allocation the allocation of the resource; `depot.canReturnTo(allocation)` is the check
     *  @param depot the depot to return it into
     *  @param timeout the longest time to wait; zero or more, or Double.POSITIVE_INFINITY for no limit
     *  @param returnPriority the priority at which the entity resumes when a space is reserved for it
     *  @param releasePriority the priority of the release
     *  @param timeoutPriority the priority of the timer's event
     *  @param recordRenegedWait whether a return that leaves without a space records its wait in the return queue
     *  @param suspensionName the name of the suspension point
     *  @return satisfied when the resource was returned, or that the time ran out first
     *  @throws IllegalArgumentException when `depot.canReturnTo(allocation)` is false
     *  @throws IllegalStateException when the entity is in a queue, since it waits in the depot's return queue;
     *  `entity.isQueued` is the check
     */
    suspend fun returnToOrTimeout(
        allocation: Allocation,
        depot: MovableResourceDepot,
        timeout: Double,
        returnPriority: Int = SEIZE_PRIORITY,
        releasePriority: Int = RELEASE_PRIORITY,
        timeoutPriority: Int = TIMEOUT_PRIORITY,
        recordRenegedWait: Boolean = true,
        suspensionName: String? = null
    ): WaitResult<Unit> {
        val trigger = depot.returnTrigger(allocation, returnPriority, releasePriority, recordRenegedWait)
        val result = waitForFirst(trigger, timeout = timeout, timeoutPriority = timeoutPriority, suspensionName = suspensionName)
        return if (result.timedOut) WaitResult.TimedOut(result.timeWaited) else WaitResult.Satisfied(Unit, result.timeWaited)
    }

    /**
     * This method allows a process to interrupt another process while that process is
     * experiencing a delay.  The supplied process must be in the named delay: if it is not, an
     * IllegalStateException is thrown, so check first with `isInDelay` on that process. An interrupt
     * of a delay that another process is already interrupting is ignored with a warning. A delay
     * also held by a failure or a preemption goes on only when the last of its reasons ends, and the
     * post-interrupt time given here applies only if this interrupt ends last. The calling process is the one
     * that waits while the target's delay is frozen.  If the supplied process is experiencing the named
     * delay, then its delay is interrupted for the specified interrupt time.  After the interruption
     * time has elapsed, the process experiencing the original delay continues a delay for the specified
     * post interruption delay time.
     *
     * @param process the process with the delay that may be interrupted
     * @param delayName the name of the delay within the process that needs to be interrupted
     * @param interruptTime the length of time associated with the interrupt
     * @param interruptPriority the priority associated with the interrupt event
     * @param postInterruptDelayTime the time to be associated with the original delay, after the
     * interruption is completed
     */
    suspend fun interruptDelay(
        process: KSLProcess,
        delayName: String,
        interruptTime: Double,
        interruptPriority: Int = INTERRUPT_PRIORITY,
        postInterruptDelayTime: Double
    )

    /**
     * This method allows a process to interrupt another process while that process is
     * experiencing a delay.  The supplied process must be in the named delay: if it is not, an
     * IllegalStateException is thrown, so check first with `isInDelay` on that process. An interrupt
     * of a delay that another process is already interrupting is ignored with a warning. A delay
     * also held by a failure or a preemption goes on only when the last of its reasons ends, and the
     * post-interrupt time given here applies only if this interrupt ends last. The calling process is the one
     * that waits while the target's delay is frozen.  If the supplied process is experiencing the named
     * delay, then its delay is interrupted for the specified interrupt time.  After the interruption
     * time has elapsed, the process experiencing the original delay continues a delay for the specified
     * post interruption delay time.
     *
     * @param process the process with the delay that may be interrupted
     * @param delayName the name of the delay within the process that needs to be interrupted
     * @param interruptTime the length of time associated with the interrupt
     * @param interruptPriority the priority associated with the interrupt event
     * @param postInterruptDelayTime the time to be associated with the original delay, after the
     * interruption is completed
     */
    suspend fun interruptDelay(
        process: KSLProcess,
        delayName: String,
        interruptTime: GetValueIfc,
        interruptPriority: Int = INTERRUPT_PRIORITY,
        postInterruptDelayTime: GetValueIfc
    ) {
        interruptDelay(process, delayName, interruptTime.value, interruptPriority, postInterruptDelayTime.value)
    }

    /**
     * This method allows a process to interrupt another process while that process is
     * experiencing a delay.  The supplied process must be in the named delay: if it is not, an
     * IllegalStateException is thrown, so check first with `isInDelay` on that process. An interrupt
     * of a delay that another process is already interrupting is ignored with a warning. A delay
     * also held by a failure or a preemption goes on only when the last of its reasons ends, and then starts again in
     * full whichever reason ends last, since this interrupt asked for a restart. The calling process is the one
     * that waits while the target's delay is frozen.  If the supplied process is experiencing the named
     * delay, then its delay is interrupted for the specified interrupt time.  After the interruption
     * time has elapsed, the process experiencing the original delay continues a delay using its original
     * delay time.  That is, it restarts its original delay.
     *
     * @param process the process with the delay that may be interrupted
     * @param delayName the name of the delay within the process that needs to be interrupted
     * @param interruptTime the length of time associated with the interrupt
     * @param interruptPriority the priority associated with the interrupt event
     */
    suspend fun interruptDelayAndRestart(
        process: KSLProcess,
        delayName: String,
        interruptTime: Double,
        interruptPriority: Int = INTERRUPT_PRIORITY,
    )

    /**
     * This method allows a process to interrupt another process while that process is
     * experiencing a delay.  The supplied process must be in the named delay: if it is not, an
     * IllegalStateException is thrown, so check first with `isInDelay` on that process. An interrupt
     * of a delay that another process is already interrupting is ignored with a warning. A delay
     * also held by a failure or a preemption goes on only when the last of its reasons ends, and then starts again in
     * full whichever reason ends last, since this interrupt asked for a restart. The calling process is the one
     * that waits while the target's delay is frozen.  If the supplied process is experiencing the named
     * delay, then its delay is interrupted for the specified interrupt time.  After the interruption
     * time has elapsed, the process experiencing the original delay continues a delay using its original
     * delay time.  That is, it restarts its original delay.
     *
     * @param process the process with the delay that may be interrupted
     * @param delayName the name of the delay within the process that needs to be interrupted
     * @param interruptTime the length of time associated with the interrupt
     * @param interruptPriority the priority associated with the interrupt event
     */
    suspend fun interruptDelayAndRestart(
        process: KSLProcess,
        delayName: String,
        interruptTime: GetValueIfc,
        interruptPriority: Int = INTERRUPT_PRIORITY,
    ) {
        interruptDelayAndRestart(process, delayName, interruptTime.value, interruptPriority)
    }

    /**
     * This method allows a process to interrupt another process while that process is
     * experiencing a delay.  The supplied process must be in the named delay: if it is not, an
     * IllegalStateException is thrown, so check first with `isInDelay` on that process. An interrupt
     * of a delay that another process is already interrupting is ignored with a warning. A delay
     * also held by a failure or a preemption goes on only when the last of its reasons ends, and the
     * post-interrupt time given here applies only if this interrupt ends last. The calling process is the one
     * that waits while the target's delay is frozen.  If the supplied process is experiencing the named
     * delay, then its delay is interrupted for the specified interrupt time.  After the interruption
     * time has elapsed, the process experiencing the original delay continues with the post
     * interruption time being equal to the time remaining on the original delay at the time
     * of the interruption
     *
     * @param process the process with the delay that may be interrupted
     * @param delayName the name of the delay within the process that needs to be interrupted
     * @param interruptTime the length of time associated with the interrupt
     * @param interruptPriority the priority associated with the interrupt event
     */
    suspend fun interruptDelayAndContinue(
        process: KSLProcess,
        delayName: String,
        interruptTime: Double,
        interruptPriority: Int = INTERRUPT_PRIORITY,
    )

    /**
     * This method allows a process to interrupt another process while that process is
     * experiencing a delay.  The supplied process must be in the named delay: if it is not, an
     * IllegalStateException is thrown, so check first with `isInDelay` on that process. An interrupt
     * of a delay that another process is already interrupting is ignored with a warning. A delay
     * also held by a failure or a preemption goes on only when the last of its reasons ends, and the
     * post-interrupt time given here applies only if this interrupt ends last. The calling process is the one
     * that waits while the target's delay is frozen.  If the supplied process is experiencing the named
     * delay, then its delay is interrupted for the specified interrupt time.  After the interruption
     * time has elapsed, the process experiencing the original delay continues with the post
     * interruption time being equal to the time remaining on the original delay at the time
     * of the interruption
     *
     * @param process the process with the delay that may be interrupted
     * @param delayName the name of the delay within the process that needs to be interrupted
     * @param interruptTime the length of time associated with the interrupt
     * @param interruptPriority the priority associated with the interrupt event
     */
    suspend fun interruptDelayAndContinue(
        process: KSLProcess,
        delayName: String,
        interruptTime: GetValueIfc,
        interruptPriority: Int = INTERRUPT_PRIORITY,
    ) {
        interruptDelayAndContinue(process, delayName, interruptTime.value, interruptPriority)
    }

    /**
     * This method allows a process to interrupt another process while that process is
     * experiencing a delay.  The supplied process must be in the named delay: if it is not, an
     * IllegalStateException is thrown, so check first with `isInDelay` on that process. An interrupt
     * of a delay that another process is already interrupting is ignored with a warning. A delay
     * also held by a failure or a preemption goes on only when the last of its reasons ends, and the
     * post-interrupt time given here applies only if this interrupt ends last. The calling process is the one
     * that waits while the target's delay is frozen.  If the supplied process is experiencing the named
     * delay, then its delay is interrupted while the interrupting process executes to completion.
     * After the interruption process has completed, the process experiencing the original delay
     * continues a delay for the specified post interruption delay time.  Note that this functionality
     * requires three processes 1) to have the interruptDelay() call, 2) the process being interrupted,
     * and 3) the process that is used as the interruption.
     *
     * @param process the process with the delay that may be interrupted
     * @param delayName the name of the delay within the process that needs to be interrupted
     * @param interruptingProcess the process that will interrupt the delay
     * @param interruptPriority the priority associated with the interrupt event
     * @param postInterruptDelayTime the time to be associated with the original delay, after the
     * interruption is completed
     */
    suspend fun interruptDelayWithProcess(
        process: KSLProcess,
        delayName: String,
        interruptingProcess: KSLProcess,
        interruptPriority: Int = INTERRUPT_PRIORITY,
        postInterruptDelayTime: Double
    )

    /**
     * This method allows a process to interrupt another process while that process is
     * experiencing a delay.  The supplied process must be in the named delay: if it is not, an
     * IllegalStateException is thrown, so check first with `isInDelay` on that process. An interrupt
     * of a delay that another process is already interrupting is ignored with a warning. A delay
     * also held by a failure or a preemption goes on only when the last of its reasons ends, and the
     * post-interrupt time given here applies only if this interrupt ends last. The calling process is the one
     * that waits while the target's delay is frozen.  If the supplied process is experiencing the named
     * delay, then its delay is interrupted while the interrupting process executes to completion.
     * After the interruption process has completed, the process experiencing the original delay
     * continues a delay for the specified post interruption delay time.  Note that this functionality
     * requires three processes 1) to have the interruptDelay() call, 2) the process being interrupted,
     * and 3) the process that is used as the interruption.
     *
     * @param process the process with the delay that may be interrupted
     * @param delayName the name of the delay within the process that needs to be interrupted
     * @param interruptingProcess the process that will interrupt the delay
     * @param interruptPriority the priority associated with the interrupt event
     * @param postInterruptDelayTime the time to be associated with the original delay, after the
     * interruption is completed
     */
    suspend fun interruptDelayWithProcess(
        process: KSLProcess,
        delayName: String,
        interruptingProcess: KSLProcess,
        interruptPriority: Int = INTERRUPT_PRIORITY,
        postInterruptDelayTime: GetValueIfc
    ) {
        interruptDelayWithProcess(
            process,
            delayName,
            interruptingProcess,
            interruptPriority,
            postInterruptDelayTime.value
        )
    }

    /**
     * This method allows a process to interrupt another process while that process is
     * experiencing a delay.  The supplied process must be in the named delay: if it is not, an
     * IllegalStateException is thrown, so check first with `isInDelay` on that process. An interrupt
     * of a delay that another process is already interrupting is ignored with a warning. A delay
     * also held by a failure or a preemption goes on only when the last of its reasons ends, and then starts again in
     * full whichever reason ends last, since this interrupt asked for a restart. The calling process is the one
     * that waits while the target's delay is frozen.  If the supplied process is experiencing the named
     * delay, then its delay is interrupted while the interrupting process executes to completion.
     * After the interruption process has completed, the process experiencing the original delay
     * continues a delay for the full original delay time.  Note that this functionality
     * requires three processes 1) to have the interruptDelay() call, 2) the process being interrupted,
     * and 3) the process that is used as the interruption.
     *
     * @param process the process with the delay that may be interrupted
     * @param delayName the name of the delay within the process that needs to be interrupted
     * @param interruptingProcess the process that will interrupt the delay
     * @param interruptPriority the priority associated with the interrupt event
     */
    suspend fun interruptDelayWithProcessAndRestart(
        process: KSLProcess,
        delayName: String,
        interruptingProcess: KSLProcess,
        interruptPriority: Int = INTERRUPT_PRIORITY,
    )

    /**
     * This method allows a process to interrupt another process while that process is
     * experiencing a delay.  The supplied process must be in the named delay: if it is not, an
     * IllegalStateException is thrown, so check first with `isInDelay` on that process. An interrupt
     * of a delay that another process is already interrupting is ignored with a warning. A delay
     * also held by a failure or a preemption goes on only when the last of its reasons ends, and the
     * post-interrupt time given here applies only if this interrupt ends last. The calling process is the one
     * that waits while the target's delay is frozen.  If the supplied process is experiencing the named
     * delay, then its delay is interrupted while the interrupting process executes to completion.
     * After the interruption process has completed, the process experiencing the original delay
     * continues a delay for time remaining on its original delay.  Note that this functionality
     * requires three processes 1) to have the interruptDelay() call, 2) the process being interrupted,
     * and 3) the process that is used as the interruption.
     *
     * @param process the process with the delay that may be interrupted
     * @param delayName the name of the delay within the process that needs to be interrupted
     * @param interruptingProcess the process that will interrupt the delay
     * @param interruptPriority the priority associated with the interrupt event
     */
    suspend fun interruptDelayWithProcessAndContinue(
        process: KSLProcess,
        delayName: String,
        interruptingProcess: KSLProcess,
        interruptPriority: Int = INTERRUPT_PRIORITY,
    )

    /**
     * This suspending function requests the number of cells indicated at the entry location of the conveyor.
     * If the number of cells are not immediately available the process is suspended until
     * the number of cells can be allocated (in full).  The request for the cells will
     * wait for the allocation in the queue associated with the start of the segment associated
     * with the entry location of the conveyor. The request first in line may take control of the entry cell while
     * the item ahead is still leaving it, so that items enter nose to tail. After this suspending function
     * returns, the entity holds the cells in the returned cell allocation, but the entity is
     * not on the conveyor. The entity can then decide to ride on the conveyor using the cell allocation or
     * release the cell allocation by exiting the conveyor without riding. The behavior of the
     * conveyor during access is governed by the type of conveyor.  A blockage occurs at the
     * entry point of the segment while the entity has the allocated cells and before exiting or riding.
     *
     * @param conveyor the conveyor to access
     * @param entryLocation the location on the conveyor at which the cells are requested
     * @param numCellsNeeded the number of cells needed (requested)
     * @param requestPriority the priority of the access. If there are multiple entities that
     * access the conveyor at the same time, this priority determines which goes first. Similar to
     * the priority used to seize resources.
     * @param suspensionName the name of the suspension point the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     * @return a representation of the allocated cells on the conveyor. The user should use this as a ticket
     * to ride on the conveyor and to eventually release the allocated cells by exiting the conveyor.
     */
    suspend fun requestConveyor(
        conveyor: Conveyor,
        entryLocation: String,
        numCellsNeeded: Int = 1,
        requestPriority: Int = CONVEYOR_REQUEST_PRIORITY,
        requestResumePriority: Int = RESUME_PRIORITY,
        suspensionName: String? = null
    ): ConveyorRequestIfc

    /** This suspending function causes the entity to be associated with an item that occupies the allocated
     * cells on the conveyor. The item will move on the conveyor until it reaches the supplied destination.
     * After this suspending function returns, the item associated with the entity will be occupying the
     * cells it requires at the exit location of the segment associated with the destination. The item
     * will remain on the conveyor until the entity indicates that the cells are to be released by using
     * the exit function. The behavior of the conveyor during the ride and when the item reaches its
     * destination is governed by the type of conveyor. A blockage occurs at the destination location of the segment
     * while the entity occupies the final cells before exiting or riding again. A conveyor's locations are names:
     * riding does not change the entity's current location, which the model updates itself if it uses one.
     *
     * A ride that begins at the entry location must end no nearer than the item is long: the destination must be
     * at least as many cells from the entry cell as the item needs, so that the item is fully on the conveyor when
     * it arrives. A shorter ride is an error; [Conveyor.canRide] checks a ride beforehand.
     *
     * @param conveyorRequest the permission to ride on the conveyor in the form of a valid cell allocation
     * @param destination the location to which to ride
     * @param ridePriority the priority associated with ride request
     * @param suspensionName the name of the suspension point the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     * @return the time that it took to reach the destination. This may include time spent on the conveyor waiting
     * due to blockages and the time moving through cells on the conveyor during the ride
     */
    suspend fun rideConveyor(
        conveyorRequest: ConveyorRequestIfc,
        destination: String,
        ridePriority: Int = CONVEYOR_REQUEST_PRIORITY,
        suspensionName: String? = null
    ): Double

    /** This suspending function causes the entity to be associated with an item that occupies the allocated
     * cells on the conveyor. The item will move on the conveyor until it reaches the supplied destination.
     * After this suspending function returns, the item associated with the entity will be occupying the
     * cells it requires at the exit location of the segment associated with the destination. The item
     * will remain on the conveyor until the entity indicates that the cells are to be released by using
     * the exit function. The behavior of the conveyor during the ride and when the item reaches its
     * destination is governed by the type of conveyor. A blockage occurs at the destination location of the segment
     * while the entity occupies the final cells before exiting or riding again. A conveyor's locations are names:
     * riding does not change the entity's current location, which the model updates itself if it uses one.
     *
     * A ride that begins at the entry location must end no nearer than the item is long: the destination must be
     * at least as many cells from the entry cell as the item needs, so that the item is fully on the conveyor when
     * it arrives. A shorter ride is an error; [Conveyor.canRide] checks a ride beforehand.
     *
     * @param destination the location to which to ride
     * @param ridePriority the priority associated with ride request
     * @param suspensionName the name of the suspension point the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     * @return the time that it took to reach the destination. This may include time spent on the conveyor waiting
     * due to blockages and the time moving through cells on the conveyor during the ride
     */
    suspend fun rideConveyor(
        destination: String,
        ridePriority: Int = CONVEYOR_REQUEST_PRIORITY,
        suspensionName: String? = null
    ): Double {
        require(entity.conveyorRequest != null) { "The entity attempted to ride without using the conveyor." }
        return rideConveyor(entity.conveyorRequest!!, destination, ridePriority, suspensionName)
    }

    /** This suspending function causes the item associated with the allocated cells to exit the conveyor.
     * If there is no item associated with the allocated cells, the cells are immediately released without
     * a time delay.  If there is an item occupying the associated cells there will be a delay while
     * the item moves through the deallocated cells and then the cells are deallocated.  After
     * exiting the conveyor, the cell allocation is deallocated and cannot be used for further interaction
     * with the conveyor.
     *
     * @param conveyorRequest the cell allocation that will be released during the exiting process
     * @param exitPriority the priority associated with the exit
     * @param suspensionName the name of the suspension point the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     * @return the returned item encapsulates what happened during the ride and contains information about
     * the origin point, the destination, etc.
     */
    suspend fun exitConveyor(
        conveyorRequest: ConveyorRequestIfc,
        exitPriority: Int = CONVEYOR_EXIT_PRIORITY,
        suspensionName: String? = null
    )

    /** This suspending function causes the item associated with the allocated cells to exit the conveyor.
     * If there is no item associated with the allocated cells, the cells are immediately released without
     * a time delay.  If there is an item occupying the associated cells there will be a delay while
     * the item moves through the deallocated cells and then the cells are deallocated.  After
     * exiting the conveyor, the cell allocation is deallocated and cannot be used for further interaction
     * with the conveyor.
     *
     * @param suspensionName the name of the suspension point the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     * @param exitPriority the priority associated with the exit
     * @return the returned item encapsulates what happened during the ride and contains information about
     * the origin point, the destination, etc.
     */
    suspend fun exitConveyor(
        exitPriority: Int = CONVEYOR_EXIT_PRIORITY,
        suspensionName: String? = null
    ) {
        require(entity.conveyorRequest != null) { "The entity attempted to exit without using the conveyor." }
        exitConveyor(entity.conveyorRequest!!, exitPriority, suspensionName)
    }

    /**
     * This suspending function combines requestConveyor(), rideConveyor(), and exit() into one suspending function.
     *
     * @param conveyor the conveyor to access
     * @param entryLocation the location on the conveyor at which the cells are requested
     * @param destination the location to which to ride
     * @param numCellsNeeded the number of cells needed (requested)
     * @param requestPriority the priority of the access. If there are multiple entities that
     * access the conveyor at the same time this priority determines which goes first. Similar to
     * the priority used to seize resources.
     * @param suspensionName the name of the suspension point the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     * @return the returned item encapsulates what happened during the ride and contains information about
     * the origin point, the destination, etc.
     */
    suspend fun convey(
        conveyor: Conveyor,
        entryLocation: String,
        destination: String,
        numCellsNeeded: Int = 1,
        requestPriority: Int = CONVEYOR_REQUEST_PRIORITY,
        requestResumePriority: Int = RESUME_PRIORITY,
        suspensionName: String? = null
    ): ConveyorRequestIfc {
        val ca = requestConveyor(
            conveyor,
            entryLocation,
            numCellsNeeded,
            requestPriority,
            requestResumePriority,
            suspensionName
        )
        rideConveyor(ca, destination)
        exitConveyor(ca)
        return ca
    }

    /**
     * This suspending function combines requestConveyor(), rideConveyor(), and exit() into one suspending function.
     *
     * @param conveyor the conveyor to access
     * @param entryLocation the location on the conveyor at which the cells are requested
     * @param loadingTime the time that it takes to load onto the conveyor
     * @param destination the location to which to ride
     * @param unloadingTime the time that it takes to unload from the conveyor
     * @param numCellsNeeded the number of cells needed (requested)
     * @param requestPriority the priority of the access. If there are multiple entities that
     * access the conveyor at the same time this priority determines which goes first. Similar to
     * the priority used to seize resources.
     * @param suspensionName the name of the suspension point the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     * @return the returned item encapsulates what happened during the ride and contains information about
     * the origin point, the destination, etc.
     */
    suspend fun convey(
        conveyor: Conveyor,
        entryLocation: String,
        loadingTime: Double = 0.0,
        destination: String,
        unloadingTime: Double = 0.0,
        numCellsNeeded: Int = 1,
        requestPriority: Int = CONVEYOR_REQUEST_PRIORITY,
        requestResumePriority: Int = RESUME_PRIORITY,
        suspensionName: String? = null
    ): ConveyorRequestIfc {
        val ca = requestConveyor(
            conveyor,
            entryLocation,
            numCellsNeeded,
            requestPriority,
            requestResumePriority,
            suspensionName
        )
        delay(loadingTime)
        rideConveyor(ca, destination)
        delay(unloadingTime)
        exitConveyor(ca)
        return ca
    }

    /**
     * This suspending function combines access(), ride(), and exit() into one suspending function.
     *
     * @param conveyor the conveyor to access
     * @param entryLocation the location on the conveyor at which the cells are requested
     * @param loadingTime the time that it takes to load onto the conveyor
     * @param destination the location to which to ride
     * @param unloadingTime the time that it takes to unload from the conveyor
     * @param numCellsNeeded the number of cells needed (requested)
     * @param requestPriority the priority of the access. If there are multiple entities that
     * access the conveyor at the same time this priority determines which goes first. Similar to
     * the `seize()` function resource priority.
     * @param suspensionName the name of the suspension point the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     * @return the returned item encapsulates what happened during the ride and contains information about
     * the origin point, the destination, etc.
     */
    suspend fun convey(
        conveyor: Conveyor,
        entryLocation: String,
        loadingTime: GetValueIfc = ConstantRV.ZERO,
        destination: String,
        unloadingTime: GetValueIfc = ConstantRV.ZERO,
        numCellsNeeded: Int = 1,
        requestPriority: Int = CONVEYOR_REQUEST_PRIORITY,
        requestResumePriority: Int = RESUME_PRIORITY,
        suspensionName: String? = null
    ): ConveyorRequestIfc {
        return convey(
            conveyor,
            entryLocation,
            loadingTime.value,
            destination,
            unloadingTime.value,
            numCellsNeeded,
            requestPriority,
            requestResumePriority,
            suspensionName
        )
    }

    /**
     *  Causes the entity to transfer from one conveyor to another.
     *
     *  The entity suspends while it gains access to the entry cell of the next conveyor. Access follows that
     *  conveyor's rules: requests at an entry are served in turn, and riding items go first unless entering priority
     *  is set there. On an accumulating conveyor access may be granted while the item covering the entry cell
     *  leaves it on that conveyor's next move; on a non-accumulating conveyor the entry cell must be empty.
     *
     *  The item then leaves its current conveyor, and its move off that conveyor is its move onto the next. It is
     *  pushed off as an exiting item is, but it leaves only when it can land: if the entry cell is still covered
     *  when its push-off would end, it waits on its current conveyor, holding the exit cell, until the cell is free.
     *
     *  After this function returns, the entity blocks the entry cell of the next conveyor and must then execute a
     *  rideConveyor() function to move on the new conveyor (or exitConveyor() to leave without riding). When it
     *  rides, the item lands at once on the entry cell and, if it needs more than one cell, on the free cells ahead
     *  of it, up to its length: it spends no further moves getting on. A transfer therefore costs the push-off from
     *  the current conveyor and any waiting for the entry cell, and a line of conveyors passes items at the rate of
     *  its slowest conveyor. A transfer onto a non-accumulating conveyor stops that conveyor while the item is
     *  pushed across, as any blockage of a non-accumulating conveyor does.
     *
     *  Pre-conditions for this function:
     *  - the entity must currently be on a different conveyor than the one to which it is transferring
     *  - the entity must currently be occupying an exit cell of its current conveyor
     *  - the exit location of the entity's current conveyor must correspond to the entry location for the next conveyor
     *
     * @param conveyorRequest the entity's current conveyor request. This is required to exit the current conveyor.
     *  @param nextConveyor the conveyor to transfer to
     *  @param entryLocation the entry location on the conveyor to access
     *  @param exitPriority the priority associated with exiting the current conveyor
     *  @param requestPriority the priority associated with the conveyor access request
     *  @param requestResumePriority the priority for resuming after accessing the conveyor
     *  @param suspensionName the name of the suspension point the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     * @return the returned item encapsulates what happened during the transfer and contains information about
     * the origin point, and can be used by the entity to control its movement on the new conveyor.
     */
    suspend fun transferTo(
        conveyorRequest: ConveyorRequestIfc,
        nextConveyor: Conveyor,
        entryLocation: String,
        exitPriority: Int = CONVEYOR_EXIT_PRIORITY,
        requestPriority: Int = CONVEYOR_REQUEST_PRIORITY,
        requestResumePriority: Int = RESUME_PRIORITY,
        suspensionName: String? = null
    ) : ConveyorRequestIfc

    /**
     *  Causes the entity to transfer from its current conveyor to another.
     *
     *  The entity suspends while it gains access to the entry cell of the next conveyor. Access follows that
     *  conveyor's rules: requests at an entry are served in turn, and riding items go first unless entering priority
     *  is set there. On an accumulating conveyor access may be granted while the item covering the entry cell
     *  leaves it on that conveyor's next move; on a non-accumulating conveyor the entry cell must be empty.
     *
     *  The item then leaves its current conveyor, and its move off that conveyor is its move onto the next. It is
     *  pushed off as an exiting item is, but it leaves only when it can land: if the entry cell is still covered
     *  when its push-off would end, it waits on its current conveyor, holding the exit cell, until the cell is free.
     *
     *  After this function returns, the entity blocks the entry cell of the next conveyor and must then execute a
     *  rideConveyor() function to move on the new conveyor (or exitConveyor() to leave without riding). When it
     *  rides, the item lands at once on the entry cell and, if it needs more than one cell, on the free cells ahead
     *  of it, up to its length: it spends no further moves getting on. A transfer therefore costs the push-off from
     *  the current conveyor and any waiting for the entry cell, and a line of conveyors passes items at the rate of
     *  its slowest conveyor. A transfer onto a non-accumulating conveyor stops that conveyor while the item is
     *  pushed across, as any blockage of a non-accumulating conveyor does.
     *
     *  Pre-conditions for this function:
     *  - the entity must currently be on a different conveyor than the one to which it is transferring
     *  - the entity must currently be occupying an exit cell of its current conveyor
     *  - the exit location of the entity's current conveyor must correspond to the entry location for the next conveyor
     *
     *  @param nextConveyor the conveyor to transfer to
     *  @param entryLocation the entry location on the conveyor to access
     *  @param exitPriority the priority associated with exiting the current conveyor
     *  @param requestPriority the priority associated with the conveyor access request
     *  @param requestResumePriority the priority for resuming after accessing the conveyor
     *  @param suspensionName the name of the suspension point the entity is experiencing if there
     *   are more than one delay suspension points within the process. The user is responsible for uniqueness.
     * @return the returned item encapsulates what happened during the transfer and contains information about
     * the origin point, and can be used by the entity to control its movement on the new conveyor.
     */
    suspend fun transferTo(
        nextConveyor: Conveyor,
        entryLocation: String,
        exitPriority: Int = CONVEYOR_EXIT_PRIORITY,
        requestPriority: Int = CONVEYOR_REQUEST_PRIORITY,
        requestResumePriority: Int = RESUME_PRIORITY,
        suspensionName: String? = null
    ) : ConveyorRequestIfc {
        require(entity.conveyorRequest != null) { "The entity attempted to exit without using the conveyor." }
        return transferTo(entity.conveyorRequest!!, nextConveyor,
            entryLocation, exitPriority, requestPriority, requestResumePriority, suspensionName)
    }

    // ---- guided path transporters -------------------------------------------------------------
    //
    // These sit beside transportWith(), and are written in the same shape, because they answer the
    // same question at a higher fidelity: transportWith() moves a resource that passes through
    // everything in its way, while these move one that has to claim the space ahead of it before it
    // can go there. A model that cares about congestion needs the second and cannot get it from the
    // first.

    /**
     * Asks for a transporter from a pool and waits until one has come to collect the entity.
     *
     * The entity waits twice, and for two different things: first for a transporter to become free
     * at all, then for the one chosen to travel to the pickup. Both are ordinary waiting and both
     * are reflected in the pool's and the transporter's statistics.
     *
     * The returned request is the entity's claim on that transporter. Hold it until the journey is
     * done, then release it.
     *
     * @param pool the transporters to ask
     * @param pickupLocation the junction or station the transporter should come to
     * @param requestPriority orders this request against others made at the same instant
     * @param suspensionName names this suspension point when a process has several
     * @return the claim on the transporter that came
     */
    /**
     *  Requests any transporter of a guided-path pool, waiting for one if the fleet is busy.
     *
     *  The same shape as the seize of a resource pool or a movable resource pool, and for the same
     *  reasons: the request is queued whether or not it waits, so its wait is observed even when it
     *  is zero; the release of a transporter reserves the pool's availability for whoever is next;
     *  and *which* transporter is chosen is decided at allocation rather than when the request
     *  queues, so an entity that has waited is given the transporter that is best for it now.
     *
     *  @param pool the fleet to request from
     *  @param pickup where the transporter is wanted, which is what the allocation rule ranks by
     *  @param seizePriority orders this request against others made at the same instant
     *  @param suspensionName names this suspension point when a process has several
     *  @return the allocation of the chosen transporter
     */
    suspend fun seize(
        pool: GuidedTransporterPoolWithQ,
        pickup: GuidedPathNetwork.Intersection,
        seizePriority: Int = SEIZE_PRIORITY,
        suspensionName: String? = null
    ): Allocation

    suspend fun requestGuidedTransporter(
        pool: GuidedTransporterPoolWithQ,
        pickupLocation: String,
        requestPriority: Int = TRANSPORT_REQUEST_PRIORITY,
        suspensionName: String? = null
    ): GuidedTransportRequest {
        val system = pool.system
        val pickup = system.network.requireLocation(pickupLocation)
        val requestedAt = pool.time
        // One seize against the pool, exactly as a resource pool or a movable resource pool is
        // seized. The entity queues whether or not it waits, and which transporter it gets is
        // decided when one is allocated rather than when it joined the queue -- so it is never
        // committed to a particular transporter before a nearer one comes back.
        val allocation = seize(pool, pickup, requestPriority, suspensionName)
        val chosen = allocation.myResource as GuidedTransporter
        val request = GuidedTransportRequest(chosen, entity, pool, allocation, pool.time)
        request.requestedAt = requestedAt
        // Taken before the empty move, so that blocking on the way to collect the entity counts
        // against the journey it belongs to.
        request.blockedAtAllocation = chosen.cumulativeBlockedTime
        // Fetch the entity. A transporter already standing there has nothing to do.
        val startedEmpty = pool.time
        val fetching = system.beginJourney(
            chosen, pickupLocation, MovePurpose.SERVICE, entity, MovementWait.AWAITING_PICKUP
        )
        if (fetching != null) {
            hold(fetching, suspensionName = "$suspensionName:emptyMove:${chosen.name}")
        }
        request.approachTime = pool.time - startedEmpty
        return request
    }

    /**
     * Carries the entity to a destination on the transporter it has claimed.
     *
     * The loading and unloading delays are the time the entity spends being put on and taken off,
     * during which the transporter is stationary and still holding its space -- which is why they
     * belong here rather than being left to a separate delay: a transporter loading in a junction
     * blocks that junction for exactly as long.
     *
     * `transportBy` carries the calling entity. To move a vehicle you have claimed without boarding
     * anything, for example an agent driving its own vehicle, use `driveTo(vehicle, destination)`,
     * which returns false when a gate halts the vehicle. `transportBy` instead waits through a halt:
     * the entity stays aboard and arrives once the transporter is resumed, the halt counted in the
     * ride time.
     *
     * @param request the claim obtained from requestGuidedTransporter
     * @param destination the junction or station to be carried to
     * @param loadingDelay how long it takes to load the entity
     * @param unLoadingDelay how long it takes to unload it
     * @param loadingPriority orders the loading delay against other events at the same instant
     * @param unLoadingPriority orders the unloading delay likewise
     * @param suspensionName names this suspension point when a process has several. The loading, ride and
     *   unloading steps are named from it, or from the transporter's name when it is null
     * @return what the journey cost, including any time spent unable to claim the space ahead
     */
    suspend fun transportBy(
        request: GuidedTransportRequest,
        destination: String,
        loadingDelay: GetValueIfc = ConstantRV.ZERO,
        unLoadingDelay: GetValueIfc = ConstantRV.ZERO,
        loadingPriority: Int = DELAY_PRIORITY,
        unLoadingPriority: Int = DELAY_PRIORITY,
        suspensionName: String? = null
    ): GuidedTransportResult {
        request.requireUsable("carry entity (${entity.name}) to ($destination)")
        require(request.entity === entity) {
            "Entity (${entity.name}) tried to be carried using a request belonging to entity " +
                    "(${request.entity.name})."
        }
        val transporter = request.transporter
        // the steps below are named from this, so that a call that gives no name still produces
        // names a layout can bind to, rather than "null:loading"
        val stepName = suspensionName ?: transporter.name
        // The space layer, for the journey; the pool's transport system, for the total. They are the
        // same object in a passive model -- a transport system *is* a space -- but only the second
        // has the figure this paradigm reports.
        val system = transporter.system
        if (loadingDelay != ConstantRV.ZERO) {
            // Reported to the animation only: the transporter's own state, and the statistics built
            // on it, are unchanged by loading, so no existing figure moves.
            system.emitTransporterState(transporter, ksl.modeling.guidedpath.TransporterState.LOADING)
            delay(loadingDelay, loadingPriority, "$stepName:loading")
        }
        val startedLoaded = system.time
        // Aboard before the journey begins, which is what makes the loaded state a fact about the
        // manifest rather than an assertion this call makes about itself.
        transporter.board(entity)
        val riding = system.beginJourney(
            transporter, destination, MovePurpose.SERVICE, entity, MovementWait.RIDING
        )
        // Read while the journey is under way. The route is cleared on arrival, so asking after the
        // hold returns nothing and the journey appears to have covered no ground at all.
        val route = transporter.currentRoute
        if (riding != null) {
            hold(riding, suspensionName = "$stepName:transport:${transporter.name}")
        }
        request.rideTime = system.time - startedLoaded
        request.zonesTraversed = route?.zonesTraversed ?: 0
        request.routeLength = route?.totalLength ?: 0.0
        // The entity is where the transporter is, which is what makes distance-based logic later in
        // the process work without the modeler having to say so.
        entity.currentLocation = transporter.currentLocation
        if (unLoadingDelay != ConstantRV.ZERO) {
            system.emitTransporterState(transporter, ksl.modeling.guidedpath.TransporterState.UNLOADING)
            delay(unLoadingDelay, unLoadingPriority, "$stepName:unloading")
        }
        transporter.alight(entity)
        // Back to what the transporter is actually doing, now the animation-only phase is over.
        system.emitTransporterState(transporter, transporter.transporterState)
        val result = GuidedTransportResult(
            totalTime = system.time - request.requestedAt,
            approachTime = request.approachTime,
            rideTime = request.rideTime,
            blockedTime = (transporter.cumulativeBlockedTime - request.blockedAtAllocation).coerceAtLeast(0.0),
            zonesTraversed = request.zonesTraversed,
            routeLength = request.routeLength
        )
        // Reported to the process and accumulated for the fleet, so that neither a per-entity
        // tabulation nor a fleet summary needs an observer written for it.
        request.pool.system.collectTransportResult(result)
        return result
    }

    /**
     * Gives the transporter back to its pool.
     *
     * If anything is waiting for a transporter, this one goes straight to whoever has waited
     * longest and the idle rule is not consulted: sending it off to a home base while work waits
     * would be worse than useless. Otherwise the pool's idle rule decides where it waits, and the
     * entity does not wait for it to get there.
     *
     * The request is inert afterwards.
     *
     * @param request the claim to give up
     * @param pool the pool the transporter came from
     * @param suspensionName names this suspension point when a process has several
     */
    suspend fun releaseGuidedTransporter(
        request: GuidedTransportRequest,
        pool: GuidedTransporterPoolWithQ,
        suspensionName: String? = null
    ) {
        request.requireUsable("release transporter (${request.transporter.name})")
        val transporter = request.transporter
        // The release processes the pool's queue on the pool's behalf, because the allocation
        // records the pool it came from -- so whoever is next is offered the transporter before any
        // question of sending it home arises.
        release(request.allocation)
        request.state = GuidedTransportRequestState.COMPLETED
        pool.disposeIfUnwanted(transporter)
    }

    /**
     * Asks for a transporter, is carried to a destination, and gives the transporter back.
     *
     * The whole of an ordinary transport in one call, and the form most models want. Where a
     * process has to do something between being loaded and being unloaded, use the three verbs it
     * is built from instead.
     *
     * Name the arguments. The destination comes before the pickup, so a positional call such as
     * `guidedTransport(pool, "Workstation", "Entry")` reads backwards: it is a trip from Entry to
     * Workstation.
     *
     * @param pool the transporters to ask
     * @param destination the junction or station to be carried to
     * @param pickupLocation where the transporter should collect the entity, by default wherever
     *   the entity already is. An entity that never set its location is where it was created: at the
     *   location given to its constructor, or else at the spatial model's default location, which for
     *   a guide-path network is the first intersection declared
     * @param loadingDelay how long it takes to load the entity
     * @param unLoadingDelay how long it takes to unload it
     * @param requestPriority orders this request against others made at the same instant
     * @param loadingPriority orders the loading delay against other events at the same instant
     * @param unLoadingPriority orders the unloading delay likewise
     * @param suspensionName names this suspension point when a process has several
     * @return what the journey cost
     */
    suspend fun guidedTransport(
        pool: GuidedTransporterPoolWithQ,
        destination: String,
        pickupLocation: String = entity.currentLocation.name,
        loadingDelay: GetValueIfc = ConstantRV.ZERO,
        unLoadingDelay: GetValueIfc = ConstantRV.ZERO,
        requestPriority: Int = TRANSPORT_REQUEST_PRIORITY,
        loadingPriority: Int = DELAY_PRIORITY,
        unLoadingPriority: Int = DELAY_PRIORITY,
        suspensionName: String? = null
    ): GuidedTransportResult {
        val request = requestGuidedTransporter(pool, pickupLocation, requestPriority, suspensionName)
        val result = transportBy(
            request, destination, loadingDelay, unLoadingDelay,
            loadingPriority, unLoadingPriority, suspensionName
        )
        releaseGuidedTransporter(request, pool, suspensionName)
        return result
    }



    // ---- holding guide-path space, without being a vehicle -------------------------------------
    //
    // The process face of general occupancy. A spill, a picker at a rack face, a crew closing an
    // aisle: each is an entity that takes guide-path space, works, and gives it back, and each
    // arrives at run time in numbers nobody states in advance. The event-scheduling route --
    // GuidedPathSpace.requestZones and holdZonesFor -- is the same mechanism seen from the other
    // side and is not a lesser one; these verbs are built on those calls rather than beside them.
    //
    // The holder is the entity and is implicit, as it is in seize(), and the queue is required, as
    // it is in seize().

    /**
     * Takes a zone, waiting for whatever is in it to leave, and suspends until the zone is held.
     *
     * Nothing is evicted. Whatever vehicle is crossing the zone finishes crossing and leaves in its
     * own time, and only then does this entity have the zone -- which is why this suspends at all.
     * A zone that was already empty is granted inside the call and the process does not suspend.
     *
     * @param space the guide path whose space is wanted
     * @param zone the zone to take, which must be on that guide path
     * @param queue where to wait while the zone drains
     * @param requestPriority orders this entity against others queued at the same instant. The default is the
     *   entity's own priority. A priority supplied here is written to the entity if it must wait, and stays.
     * @param suspensionName names this suspension point when a process has several
     * @return the hold, which names the zone and when the hold began
     */
    suspend fun seizeZone(
        space: GuidedPathSpace,
        zone: Zone,
        queue: HoldQueue,
        requestPriority: Int = entity.priority,
        suspensionName: String? = null,
        onOverlap: ZoneOverlap = ZoneOverlap.RAISE
    ): ZoneAllocation =
        seizeZones(space, listOf(zone), queue, requestPriority, suspensionName, onOverlap)

    /**
     * Takes a set of zones **together**, waiting for all of them to drain, and suspends until held.
     *
     * All or nothing, and that is a rule rather than a convenience: an entity that held part of a
     * region while waiting for the rest could be waiting on a vehicle that is waiting on the part
     * it holds. The rule prevents that outright, and it is also why
     * [ProcessModel.Entity.awaitedZone] can honestly be null -- an entity is never both holding
     * space and queuing for more. Traffic already inside the region is let out rather than trapped,
     * which is what makes the drain terminate however busy the region is.
     *
     * The extent is chosen here, at run time, and costs nothing: a link's zones by name, a
     * junction's zone, a zone at a station, or a sample drawn from the network.
     *
     * ```
     * inner class Spill : Entity() {
     *     val cleanup = process {
     *         val aisle = network.link("Aisle${myAisle.value.toInt()}")!!
     *         seizeZones(system, aisle.zones.take(myExtent.value.toInt()), cleanupQ)
     *         delay(myCleanupTime)
     *         releaseZones(system)
     *     }
     * }
     * ```
     *
     * @param space the guide path whose space is wanted
     * @param zones the zones to take, all on that guide path, distinct, at least one
     * @param queue where to wait while they drain
     * @param requestPriority orders this entity against others queued at the same instant. The default is the
     *   entity's own priority. A priority supplied here is written to the entity if it must wait, and stays.
     * @param suspensionName names this suspension point when a process has several
     * @return the hold, which names the zones and when the hold began
     */
    suspend fun seizeZones(
        space: GuidedPathSpace,
        zones: List<Zone>,
        queue: HoldQueue,
        requestPriority: Int = entity.priority,
        suspensionName: String? = null,
        onOverlap: ZoneOverlap = ZoneOverlap.RAISE
    ): ZoneAllocation {
        val request = space.requestZones(entity, zones, ZoneSeizeAction(entity, queue), onOverlap)
        // Suspending only when there was something to drain is the same contract a journey has:
        // space that was free is held in the instant it was asked for, and a process that suspended
        // anyway would need somebody to wake it for nothing.
        if (!request.isGranted) {
            hold(queue, requestPriority, suspensionName)
        }
        return request.allocation!!
    }

    /**
     * Takes a set of zones, and answers **null** when some zone of it is already promised.
     *
     * [seizeZones] with the one refusable condition turned into an answer, and the form a model
     * wants whenever a closure lands where it lands rather than where it was told to. A zone
     * carries one promise at a time, and by default a second asker is refused rather than queued
     * behind the first -- `ZoneOverlap.QUEUE` is the opt-in for waiting instead. So a model with
     * spills at random locations has to say what an overlap means. This is how it says it, in
     * one call that cannot be got wrong.
     *
     * ```
     * inner class Spill : Entity() {
     *     val cleanup = process {
     *         val extent = aisle.zones.take(myExtent.value.toInt())
     *         // A spill landing where one is already being dealt with is part of that spill.
     *         if (trySeizeZones(system, extent, spillQ) == null) {
     *             myAbsorbed.increment()
     *             return@process
     *         }
     *         delay(myCleanupTime)
     *         releaseZones(system)
     *     }
     * }
     * ```
     *
     * Null is answered without suspending. A zone another holder already **holds** is not an
     * overlap and does not answer null: that is the ordinary case, and this waits for the hold to
     * end exactly as [seizeZones] would.
     *
     * @param space the guide path whose space is wanted
     * @param zones the zones to take, all on that guide path, distinct, at least one
     * @param queue where to wait while they drain
     * @param requestPriority orders this entity against others queued at the same instant. The default is the
     *   entity's own priority. A priority supplied here is written to the entity if it must wait, and stays.
     * @param suspensionName names this suspension point when a process has several
     * @return the hold, or null when some zone of the set is already promised to another holder
     */
    suspend fun trySeizeZones(
        space: GuidedPathSpace,
        zones: List<Zone>,
        queue: HoldQueue,
        requestPriority: Int = entity.priority,
        suspensionName: String? = null
    ): ZoneAllocation? {
        val request = space.tryRequestZones(entity, zones, ZoneSeizeAction(entity, queue))
            ?: return null
        if (!request.isGranted) {
            hold(queue, requestPriority, suspensionName)
        }
        return request.allocation!!
    }

    /**
     * Takes one zone unless it is already promised to another holder, in which case: null.
     *
     * [trySeizeZones] with one zone. Null means an overlap -- another closure has been promised
     * this zone and has not yet been granted it -- and is a question for the model rather than a
     * failure. A zone another holder merely **holds** is not an overlap: this waits for the hold to
     * end exactly as [seizeZone] would.
     *
     * @param space the guide path whose space is wanted
     * @param zone the zone to take, which must be on that guide path
     * @param queue where to wait while it drains
     * @param requestPriority orders this entity against others queued at the same instant. The default is the
     *   entity's own priority. A priority supplied here is written to the entity if it must wait, and stays.
     * @param suspensionName names this suspension point when a process has several
     * @return the hold, or null when the zone is already promised to another holder
     */
    suspend fun trySeizeZone(
        space: GuidedPathSpace,
        zone: Zone,
        queue: HoldQueue,
        requestPriority: Int = entity.priority,
        suspensionName: String? = null
    ): ZoneAllocation? = trySeizeZones(space, listOf(zone), queue, requestPriority, suspensionName)

    /**
     * Gives back every zone this entity holds on the guide path, and wakes whoever was waiting.
     *
     * Harmless when it holds none, which is what lets a process release unconditionally rather than
     * asking first. On space asked for and still draining, this gives up the request instead.
     *
     * Not suspending: giving space back takes no time, and whoever gets it next is woken through
     * the same handover a vehicle's release uses.
     *
     * @param space the guide path to give the space back to
     */
    fun releaseZones(space: GuidedPathSpace) {
        space.releaseZones(entity)
    }

    /**
     * Waits for a turn, crosses guide-path space on foot, and steps off the other side.
     *
     * The whole of a pedestrian's part in a crossing, in one verb, because the three steps have to
     * happen together: joining the queue, stepping on once the crossing's arbiter opens a turn, and
     * -- above all -- **stepping off**. A walker that steps on and does not step off leaves a
     * population behind that no vehicle can pass, which is the error the construct exists to make
     * unlikely, so the verb does not offer the halves separately.
     *
     * Does not suspend at all when a turn is already open and the arbiter admits: the walker steps
     * on in the instant it arrives, waits `crossingTime`, and steps off.
     *
     * Whether the walker waits, and for how long, is the [ZoneCrossing]'s arbiter's business, not
     * this verb's -- which is the point of the arbiter being substitutable. The walk itself is a
     * plain delay: the crossing is space, not a server.
     *
     * ```
     * inner class Pedestrian : Entity() {
     *     val walk = process {
     *         crossOnFoot(crossing, crossingTime, crossingQ)
     *     }
     * }
     * ```
     *
     * @param crossing the crossing to use
     * @param crossingTime how long this walker takes to get across, strictly positive
     * @param queue where to wait for a turn
     * @param requestPriority orders this walker against others queued at the same instant. The default is the
     *   entity's own priority. A priority supplied here is written to the entity if it must wait, and stays.
     * @param suspensionName names this suspension point when a process has several
     */
    suspend fun crossOnFoot(
        crossing: ZoneCrossing,
        crossingTime: Double,
        queue: HoldQueue,
        requestPriority: Int = entity.priority,
        suspensionName: String? = null
    ) {
        require(crossingTime > 0.0) {
            "Entity ${entity.id} was given $crossingTime to cross (${crossing.name}), which is " +
                    "not a duration."
        }
        entity.crossingJoined(crossing)
        if (!crossing.joinAndTryToCross(entity, queue)) {
            hold(queue, requestPriority, suspensionName)
            crossing.stepOnAfterWaiting()
        }
        delay(crossingTime, suspensionName = suspensionName)
        crossing.stepOff()
        entity.crossingLeft(crossing)
    }

    // ---- active guided vehicles ---------------------------------------------------------------
    //
    // These sit beside the guided-path verbs above and answer the same question under a different
    // modelling paradigm. There, the entity holds a claim on a particular transporter and steers
    // it: request one, be carried, release it. Here the entity states what it needs and suspends.
    // It never chooses a vehicle, never waits for a particular one, and cannot tell which came --
    // because the choice belongs to a dispatcher that can see the whole fleet and the whole board,
    // and can take time to decide.
    //
    // The shorter surface is the point. The passive verbs expose a protocol because the entity
    // drives it; these expose a request because it does not.

    /**
     * Asks for transport and waits until it has been delivered.
     *
     * The entity waits twice and for two different things -- for a vehicle to be assigned and to
     * arrive, then for the ride itself -- but both are the same suspension from the process's point
     * of view, which is why this is one verb rather than three. Use
     * [requestFleetTransport]/[awaitFleetTransport] when the process must act in between.
     *
     * @param system the fleet to ask
     * @param destination the junction or station to be delivered to
     * @param origin where the vehicle should collect the entity; where it is now by default
     * @param loadingDelay how long it takes to put the entity aboard, during which the vehicle is
     *   stationary and still holding its space
     * @param unLoadingDelay how long it takes to take it off
     * @param priority orders this request against others posted at the same instant
     * @param suspensionName names this suspension point when a process has several
     * @return what the transport cost
     */
    suspend fun transportByFleet(
        system: FleetSystem,
        destination: String,
        origin: String = entity.currentLocation.name,
        loadingDelay: GetValueIfc = ConstantRV.ZERO,
        unLoadingDelay: GetValueIfc = ConstantRV.ZERO,
        priority: Int = TRANSPORT_REQUEST_PRIORITY,
        suspensionName: String? = null
    ): FleetTransportResult {
        val task = requestFleetTransport(
            system, destination, origin, loadingDelay, unLoadingDelay, priority
        )
        return awaitFleetTransport(task, suspensionName)
    }

    /**
     * Posts a transport request and returns immediately, without waiting for it.
     *
     * For a process that must do something between asking and being carried -- finishing an
     * operation, releasing a machine -- so that the vehicle can be on its way while that happens.
     * The returned task must be passed to [awaitFleetTransport]. A vehicle that reaches the pickup
     * before then waits there for it, and starts loading when the entity begins to wait; abandoning
     * the task would leave that vehicle waiting for the rest of the replication.
     *
     * @return the posted task, which is also where its wait is recorded
     */
    suspend fun requestFleetTransport(
        system: FleetSystem,
        destination: String,
        origin: String = entity.currentLocation.name,
        loadingDelay: GetValueIfc = ConstantRV.ZERO,
        unLoadingDelay: GetValueIfc = ConstantRV.ZERO,
        priority: Int = TRANSPORT_REQUEST_PRIORITY
    ): Dispatcher.TransportTask {
        // The dispatcher is the factory as well as the owner of the wait: posting enqueues the task
        // on its queue, which is where the reported waiting statistics accrue. There is deliberately
        // no window in which a caller holds an unposted task.
        return system.dispatcher.postTransport(
            entity, origin, destination, loadingDelay, unLoadingDelay, priority
        ).also { entity.myFleetTasks.add(it) }
    }

    /**
     * Waits until a task posted by [requestFleetTransport] has been delivered.
     *
     * @param task the task returned by [requestFleetTransport]
     * @param suspensionName names this suspension point when a process has several
     * @return what the transport cost
     */
    suspend fun awaitFleetTransport(
        task: Dispatcher.TransportTask,
        suspensionName: String? = null
    ): FleetTransportResult {
        require(task.load === entity) {
            "Entity (${entity.name}) tried to wait on a transport task belonging to entity " +
                    "(${task.load.name})."
        }
        val system = task.dispatcher.system
        val posted = task.timeEnteredQueue
        // Two holds, and neither reports anything: they carry the suspension, while the wait itself
        // is recorded on the task in the dispatcher's queue. Making these the statistics would put
        // two rows on the report that look like waiting lines, one of which -- riding -- is not one.
        // A vehicle that got to the pickup first is waiting for this; it starts loading now.
        task.isLoadWaiting = true
        system.releaseVehicleAwaiting(task)
        hold(system.awaitingPickupHoldQ, suspensionName = "$suspensionName:awaitingVehicle")
        val pickedUp = system.time
        // A load set down in the instant it was picked up is already delivered.
        if (task.state != TaskState.COMPLETED) {
            hold(system.inTransitHoldQ, suspensionName = "$suspensionName:riding")
        }
        entity.myFleetTasks.remove(task)
        // The vehicle resumed us, having set currentLocation before doing so.
        val delivered = system.time
        system.recordTimeAboard(delivered - pickedUp)
        // What the carry cost the guide path, reported to the layer that owns those five responses
        // so that an active model publishes them as a passive one does. The vehicle recorded the
        // pieces on the task as it went; nothing is recomputed here.
        system.recordCarry(task)
        // The assignment instant is read off the task rather than recomputed, so the decomposition
        // cannot drift from the queue's own figure: the two waits sum to pickedUp - posted, which
        // is exactly the task's time in queue.
        return FleetTransportResult(
            totalTime = delivered - posted,
            waitForAssignment = task.assignedAt - posted,
            waitForArrival = pickedUp - task.assignedAt,
            timeAboard = delivered - pickedUp,
            blockedTime = task.blockedTime,
            failedTime = task.failedTime,
            routeLength = task.loadedRouteLength,
            vehicleName = task.carriedBy?.name ?: "",
            numReassignments = task.numReassignments
        )
    }

    // ---- driving a vehicle through the movement seam --------------------------------------------

    /**
     *  Sends [vehicle] to [destination] and waits for the journey to end, however it ends.
     *
     *  The one verb written against [ksl.modeling.spatial.VehicleMovementIfc] rather than against a
     *  substrate, so a process that drives a vehicle does not have to know whether it runs on a
     *  guide path, a continuous projection or a free path. What it buys over `move` is that the
     *  journey **can be stopped part way**: a breakdown, a flat battery or a controller's recall
     *  ends the wait short of the destination, and this reports that rather than pretending it
     *  arrived.
     *
     *  `move`, `moveWith` and `transportWith` are unchanged and are still the way to move a
     *  resource directly; they are a single delay to the destination and cannot be interrupted.
     *
     *  @param vehicle whatever is being moved
     *  @param destination where it is to go
     *  @param purpose what the journey is for. Never what the vehicle is carrying, which the
     *    substrate reads for itself
     *  @param suspensionName names this suspension point when a process has several
     *  @return true when it arrived, false when something stopped it short. A caller that ignores
     *    the answer gets the behaviour `move` has always had
     */
    suspend fun driveTo(
        vehicle: ksl.modeling.spatial.VehicleMovementIfc,
        destination: ksl.modeling.spatial.LocationIfc,
        purpose: ksl.modeling.spatial.MovePurpose = ksl.modeling.spatial.MovePurpose.SERVICE,
        suspensionName: String? = null
    ): Boolean {
        if (vehicle is MovableResource) requireHeldIfAtDepot(entity, vehicle)
        val q = vehicle.beginTravelTo(destination, purpose, entity) ?: return true
        hold(q, suspensionName = suspensionName ?: "drivingTo:${destination.name}")
        return !vehicle.isHalted
    }

    // ---- riding a declared service -------------------------------------------------------------
    //
    // The third protocol, and the one that is neither of the other two. Under the passive verbs the
    // entity holds a claim on a particular transporter and steers it. Under the active verbs it
    // states what it needs and a dispatcher decides who comes. Here it does neither: it stands at a
    // stop and gets on whatever comes past with room and somewhere useful to go. Nothing is posted,
    // nothing is assigned, and the wait is a function of headway and capacity rather than of any
    // decision -- which is why a stop reports its own waiting line rather than sharing the
    // dispatcher's (`A11`).

    /**
     * Waits at a stop for a service going to [destination], rides it, and gets off there.
     *
     * The whole of an ordinary ride in one call. Use [requestRide]/[awaitRide] where the process
     * must act between joining the line and being carried.
     *
     * **A vehicle takes it only if the vehicle is going where it is going**, which is read from
     * that vehicle's remaining tour rather than from any timetable. A destination no service calls
     * at is therefore not an error and not a hang that raises: it is a load that stands at the stop
     * for the rest of the replication and is reported, by the stop's queue, as having done so.
     *
     * @param stop where to wait
     * @param destination the location to be carried to
     * @param suspensionName names this suspension point when a process has several
     * @return what the ride cost
     */
    suspend fun rideFrom(
        stop: Stop,
        destination: String,
        suspensionName: String? = null
    ): TransitResult = awaitRide(requestRide(stop, destination), suspensionName)

    /**
     * Joins the line at a stop and returns immediately, without waiting to be carried.
     *
     * For a process that must do something between joining and boarding. The returned ride must be
     * passed to [awaitRide]. Until it is, the entity stands in the line but no vehicle takes it: a
     * vehicle that comes past in the meantime leaves it for a later one.
     *
     * @return the ride, which is also where its wait is recorded
     */
    suspend fun requestRide(stop: Stop, destination: String): Stop.Ride =
        stop.join(entity, destination).also { entity.myRides.add(it) }

    /**
     * Waits until a ride joined by [requestRide] has been taken and completed.
     *
     * @param ride the ride returned by [requestRide]
     * @param suspensionName names this suspension point when a process has several
     * @return what the ride cost
     */
    suspend fun awaitRide(
        ride: Stop.Ride,
        suspensionName: String? = null
    ): TransitResult {
        require(ride.rider === entity) {
            "Entity (${entity.name}) tried to wait on a ride belonging to entity " +
                    "(${ride.rider.name})."
        }
        val system = ride.stop.system
        val joined = ride.timeEnteredQueue
        // Two holds, neither of which reports anything: the wait itself is recorded by the stop's
        // own queue, and riding is not a waiting line at all.
        ride.stop.startedWaiting(ride)
        hold(system.awaitingBoardingHoldQ, suspensionName = "$suspensionName:awaitingVehicle")
        val boarded = system.time
        // A rider put down in the instant it boarded has already arrived.
        if (!ride.hasAlighted) {
            hold(system.inTransitHoldQ, suspensionName = "$suspensionName:riding")
        }
        entity.myRides.remove(ride)
        // The vehicle resumed us, having set currentLocation before doing so.
        val alighted = system.time
        return TransitResult(
            totalTime = alighted - joined,
            waitForVehicle = boarded - joined,
            timeAboard = alighted - boarded,
            origin = ride.stop.location,
            destination = entity.currentLocation.name,
            vehicleName = ride.carriedBy?.name ?: "",
            numVehiclesPassed = ride.numVehiclesPassed
        )
    }

}

/**
 * Pushes a stopped vehicle along the guide path to somewhere it is out of the way, and waits for it
 * to get there.
 *
 * **The vehicle stays on the guide path throughout**, claiming and giving up zones exactly as a
 * driving one does. That is not a simplification: a vehicle being pushed down an aisle blocks that
 * aisle every bit as much as one driving down it, and a model in which it did not would understate
 * what a breakdown costs. What changes at the far end is where it ends up -- on a spur, in a
 * cross-aisle, at a maintenance bay -- and therefore what it is standing on for the rest of the
 * repair.
 *
 * **A vehicle under tow is exempt from its own faults.** It is not deciding anything and it is not
 * driving; somebody is pushing it. So neither a flat battery nor the failure it is being towed away
 * from may stop it part way, and the movement gate lets it through every boundary until it arrives.
 *
 * The velocity is the *pusher's*, not the vehicle's, and overrides its velocity distribution
 * entirely for the duration. How fast a person can move a dead AGV has nothing to do with how fast
 * it drives.
 *
 * Called from an [ksl.modeling.fleet.InterruptionPolicyIfc], which runs inside the vehicle's own agent -- which is what
 * makes this a plain suspension rather than a message to somebody else. When it returns, the vehicle
 * is at [to] and its tour, if it had one, is untouched: the tour names stops, not routes, so it
 * finishes from wherever the vehicle now stands.
 *
 * @param vehicle the vehicle to move
 * @param to an intersection name or station alias to push it to
 * @param atVelocity how fast it is pushed, in the network's length units per model time unit
 * @param suspensionName a name for the wait, for tracing
 */
suspend fun KSLProcessBuilder.tow(
    vehicle: FleetVehicle,
    to: String,
    atVelocity: Double,
    suspensionName: String? = null
) {
    require(atVelocity > 0.0) {
        "Vehicle (${vehicle.name}) cannot be towed at $atVelocity. A tow velocity must be > 0.0."
    }
    val agent = vehicle.agent
    checkNotNull(agent) {
        "Vehicle (${vehicle.name}) has no live agent, so it cannot be towed. `tow` is called from " +
                "an interruption policy, which runs inside the vehicle's own agent; calling it from " +
                "anywhere else has nothing to suspend."
    }
    val queue = vehicle.beginTow(to, atVelocity, agent)
    if (queue != null) {
        hold(queue, suspensionName = suspensionName ?: "${vehicle.name}:towedTo:$to")
    }
    vehicle.endTow()
}

/**
 * Holds a vehicle on a charger until its battery is full, and waits.
 *
 * The vehicle must already be at a charger -- this does not move it, because moving a vehicle that
 * cannot drive is [tow] and moving one that can is the dispatcher's business. What it does is the
 * part that is not movement: work out how long a full charge takes from where the battery actually
 * is, wait that long, and put the charge back.
 *
 * The duration is **net of the hotel load**, which keeps drawing while the vehicle sits on the
 * charger. A [ksl.modeling.fleet.Battery] refuses a charging rate that does not outpace its own idle draw, so the
 * answer is always positive and finite.
 *
 * Harmless on a vehicle with no battery: there is nothing to charge and no time passes.
 *
 * @param vehicle the vehicle on the charger
 * @param suspensionName a name for the wait, for tracing
 */
suspend fun KSLProcessBuilder.charge(vehicle: FleetVehicle, suspensionName: String? = null) {
    if (vehicle.battery == null) return
    val duration = vehicle.beginCharging()
    if (duration > 0.0) {
        delay(duration, suspensionName = suspensionName ?: "${vehicle.name}:charging")
    }
    vehicle.endCharging()
}

/**
 * Wakes the entity when the guide path has finished draining and the space is its own.
 *
 * The suspending verbs and the event-scheduling verbs are the same mechanism, and this is the whole
 * of the difference between them: where an event-driven model supplies its own action and decides
 * what to do next, a process *is* what happens next, so the action's only job is to let it continue.
 *
 * Nothing to do on the ending side, and that is the point rather than an omission: the process
 * itself releases and carries straight on from the call, so there is nobody to tell.
 */
private class ZoneSeizeAction(
    private val entity: ProcessModel.Entity,
    private val queue: HoldQueue
) : ZoneHoldActionIfc {

    override fun holdBegan(allocation: ZoneAllocation) {
        // Only when the process actually suspended. Space that was free is granted inside
        // seizeZones, before the entity has queued, and there is then nothing to resume.
        if (entity.isQueued) {
            queue.removeAndResume(entity)
        }
    }

    override fun holdEnded(allocation: ZoneAllocation) {}
}
