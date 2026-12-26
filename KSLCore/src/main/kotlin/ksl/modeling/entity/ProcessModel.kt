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

import io.github.oshai.kotlinlogging.KLogger
import ksl.animation.AnimationEvent
import ksl.animation.geoPointOrNull
import ksl.animation.moveWaypoints
import ksl.modeling.elements.EventGenerator
import ksl.modeling.queue.Queue
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.GetValueIfc
import ksl.utilities.IdentityIfc
import io.github.oshai.kotlinlogging.KotlinLogging
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.nhpp.NHPPEventGenerator
import ksl.modeling.nhpp.NHPPPiecewiseRateFunctionTimeBtwEventRV
import ksl.modeling.nhpp.NHPPTimeBtwEventRV
import ksl.modeling.nhpp.PiecewiseRateFunction
import ksl.modeling.guidedpath.GuidedTransporterPoolWithQ
import ksl.modeling.guidedpath.GuidedPathSpace
import ksl.modeling.guidedpath.Zone
import ksl.modeling.guidedpath.ZoneCrossing
import ksl.modeling.guidedpath.ZoneHolderIfc
import ksl.modeling.guidedpath.ZoneHolderRecordIfc
import ksl.modeling.spatial.*
import ksl.utilities.Identity
import ksl.utilities.random.rvariable.RVariableIfc
import kotlin.IllegalStateException
import kotlin.coroutines.*
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.createCoroutineUnintercepted
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

internal enum class ResumeSource(val mayResumeDelay: Boolean = false) {
    EXTERNAL,
    REQUEST_Q_RESOURCE_RELEASE,
    REQUEST_Q_RESOURCE_POOL_RELEASE,
    REQUEST_Q_CAPACITY_INCREASE,
    REQUEST_MOVED_TO_RESOURCE,
    REQUEST_MOVED_TO_RESOURCE_POOL,
    REQUEST_MOVED_TO_MOVABLE_POOL,
    HOLD_QUEUE,
    SIGNAL,
    BATCH_QUEUE,
    BLOCKING_QUEUE_RECEIVER,
    BLOCKING_QUEUE_SENDER,
    BLOCK_UNTIL_PROCESS_COMPLETED,
    WAIT_FOR_CALLED_PROCESS,
    SUSPENSION_OBJECT,
    BLOCKAGE_END,
    TIMEOUT,
    MAILBOX,
    /** A delayOrInterrupt ended because units it depends on went missing: the one source that may end a delay. */
    DELAY_REPORTED(mayResumeDelay = true),
    /** A wait on an allocation's trigger: its units went missing, or came back. */
    ALLOCATION,
    UNKNOWN_INTERNAL
}

private data class ResumeIntent(
    val source: ResumeSource,
    val detail: String?,
    val scheduledForProcessId: Int,
    val scheduledAtTime: Double,
    val scheduledSuspendType: SuspendType,
    val scheduledSuspendName: String?,
    val scheduledDelayEventId: Long?,
    val scheduledDelayEventTime: Double?
)

/**
 * A process model facilitates the modeling of entities experiencing processes via the
 * process view of simulation. A ProcessModel has inner classes (Entity, EntityGenerator, etc.)
 * that can be used to describe entities and the processes that they experience. The key class
 * is Entity, which has a function process() that uses a builder to describe the entity's
 * process in the form of a coroutine.  An entity can have many processes described that it
 * may follow based on different modeling logic. A process model facilitates the running
 * of a sequence of processes that are stored in an entity's processSequence property.
 * An entity can experience only one process at a time. If using a sequence, after completing a process,
 * the entity will try to use its sequence to run the next process (if available). Individual
 * processes can be activated for specific entities.
 *
 * See **[KSLProcessBuilder]** for documentation on the functionality provided for processes.
 *
 * @param parent the parent model element
 * @param name an optional name for the process model
 */
open class ProcessModel(parent: ModelElement, name: String? = null) : ModelElement(parent, name) {

    private val suspendedEntities = mutableSetOf<Entity>()

    /**
     * A point-in-time copy of the entities whose process coroutine is currently suspended (waiting in a
     * delay, queue, seize, hold, signal, or conveyor request). At any *scheduled event instant* every
     * in-flight entity is suspended — the only running coroutine, if any, has already been removed by
     * `Suspended.resume()` before its continuation runs — so when read from a plain scheduled action
     * (not entity-process code) this is exactly the set of live in-flight entities. Consumed by the
     * animation opening-frame snapshotter; module-internal, not part of the public modeling API.
     */
    internal val suspendedEntitiesSnapshot: Set<Entity>
        get() = suspendedEntities.toSet()

    /** Note that an EntityGenerator relies on the entity having a defined default process.
     *  The generator will create the entity and activate the default process.  If the
     * entity does not have a default process then an illegal state exception will occur.
     * You can specify the default process via the isDefaultProcess parameter of the
     * process() function or directly via the defaultProcess property of the entity.
     *
     * @param entityCreator the thing that creates the entities of the particular type. Typically,
     * a reference to the constructor of the class
     * @param timeUntilTheFirstEntity the time until the first entity creation
     * @param timeBtwEvents the time between entity creation
     * @param maxNumberOfEvents the maximum number of entities to create
     * @param timeOfTheLastEvent the time of the last entity creation
     * @param activationPriority the priority for the activation of the entity
     * @param name a name for the generator
     * @see NHPPEntityGenerator for entities that arrive at a rate that varies over time
     */
    protected inner class EntityGenerator<T : Entity>(
        private val entityCreator: () -> T,
        timeUntilTheFirstEntity: RVariableIfc,
        timeBtwEvents: RVariableIfc,
        maxNumberOfEvents: Long = Long.MAX_VALUE,
        timeOfTheLastEvent: Double = Double.POSITIVE_INFINITY,
        var activationPriority: Int = KSLEvent.DEFAULT_PRIORITY + 1,
        name: String? = null
    ) : EventGenerator(
        this@ProcessModel, null, timeUntilTheFirstEntity,
        timeBtwEvents, maxNumberOfEvents, timeOfTheLastEvent, name
    ) {

        override fun generate() {
            val entity = entityCreator()
            require(entity.defaultProcess != null) { "There was no default process specified for the entity. Ensure that the `defaultProcess` property is set via the process() function or directly." }
            activate(entity.defaultProcess!!, priority = activationPriority)
        }

    }

    /** Creates entities whose arrivals follow a nonhomogeneous Poisson process, a rate that varies
     *  over time, and activates each entity's default process, as an [EntityGenerator] does for
     *  arrivals with a fixed distribution. The time-varying process also gives the time of the
     *  first entity, so there is one time argument.
     *
     *  With a piecewise rate function, the second constructor builds the times between entities:
     *  ```
     *  private val myArrivals = NHPPEntityGenerator(::Specimen, myDemandRateFn, streamNum = 3)
     *  ```
     *  The entity must have a default process, as for an [EntityGenerator].
     *
     * @param entityCreator the thing that creates the entities of the particular type. Typically,
     * a reference to the constructor of the class
     * @param timeBetweenEntities the times between entity creations, from a rate function
     * @param maxNumberOfEvents the maximum number of entities to create
     * @param timeOfTheLastEvent the time of the last entity creation
     * @param activationPriority the priority for the activation of the entity
     * @param name a name for the generator
     */
    protected inner class NHPPEntityGenerator<T : Entity>(
        private val entityCreator: () -> T,
        timeBetweenEntities: NHPPTimeBtwEventRV,
        maxNumberOfEvents: Long = Long.MAX_VALUE,
        timeOfTheLastEvent: Double = Double.POSITIVE_INFINITY,
        var activationPriority: Int = KSLEvent.DEFAULT_PRIORITY + 1,
        name: String? = null
    ) : NHPPEventGenerator(
        this@ProcessModel, null, timeBetweenEntities,
        maxNumberOfEvents, timeOfTheLastEvent, name
    ) {

        /**
         * @param entityCreator the thing that creates the entities of the particular type
         * @param rateFunction the piecewise rate function of the arrivals
         * @param streamNum the random number stream number, 0 for the next stream
         * @param lastRate `Double.NaN` (the default) repeats the rate function's pattern; a number
         * is the rate used from the end of the pattern onwards
         * @param maxNumberOfEvents the maximum number of entities to create
         * @param timeOfTheLastEvent the time of the last entity creation
         * @param activationPriority the priority for the activation of the entity
         * @param name a name for the generator
         */
        constructor(
            entityCreator: () -> T,
            rateFunction: PiecewiseRateFunction,
            streamNum: Int = 0,
            lastRate: Double = Double.NaN,
            maxNumberOfEvents: Long = Long.MAX_VALUE,
            timeOfTheLastEvent: Double = Double.POSITIVE_INFINITY,
            activationPriority: Int = KSLEvent.DEFAULT_PRIORITY + 1,
            name: String? = null
        ) : this(
            entityCreator,
            NHPPPiecewiseRateFunctionTimeBtwEventRV(this@ProcessModel, rateFunction, lastRate, streamNum),
            maxNumberOfEvents, timeOfTheLastEvent, activationPriority, name
        )

        override fun generate() {
            val entity = entityCreator()
            require(entity.defaultProcess != null) { "There was no default process specified for the entity. Ensure that the `defaultProcess` property is set via the process() function or directly." }
            activate(entity.defaultProcess!!, priority = activationPriority)
        }

    }

    /**
     *  This class will activate the entity's default process or the process provided by the process name argument.
     *  When the increment counter reaches the supplied initial count limit the entity's process will be activated.
     *  If the reset count option is true the internal counter is reset and additional entities will be created
     *  and activated when the count again reaches the limit.  If the supplied process name is null (or not a
     *  named process for the entity), then the entity's default process will be activated.  If both
     *  are unspecified, then an error occurs.
     *
     *  This class works similarly to an EntityGenerator, except it is based on counts rather than time.
     *
     * @param entityCreator the thing that creates the entities of the particular type. Typically,
     * a reference to the constructor of the class
     * @param initialCountLimit the limit to use to indicate when to activate the entity
     * @param processName the name of the process, from the process() function that will be activated
     * @param resetCountOption if true the counter will be reset after an activation occurs. True is the default.
     * True allows multiple activations based on the count limit.
     * @param activationPriority the priority for scheduling the activation at the time the counter is reached
     * @param name the model element name, must be unique.
     */
    protected inner class ProcessActivator<T : Entity>(
        private val entityCreator: () -> T,
        initialCountLimit: Int = 1,
        var processName: String? = null,
        var resetCountOption: Boolean = true,
        var activationPriority: Int = KSLEvent.DEFAULT_PRIORITY,
        name: String? = null
    ) : ModelElement(this@ProcessModel, name) {

        init {
            require(initialCountLimit > 0) { "The initial count limit must be >= 1" }
        }

        /**
         *  The count limit for activation, which can be changed only when the model is not running
         *  This is the limit that specifies when the entity will be created and the process activated.
         */
        var initialActivationCountLimit = initialCountLimit
            set(value) {
                require(value >= 1) { "The initial count limit must be >= 1" }
                require(model.isNotRunning) { "The model must not be running when changing the initial activation count limit" }
                field = value
            }

        /**
         *  The default initialization option that specifies that the activator is on or off when the
         *  model element is initialized. The default is true.
         */
        var onAtInitializationOption: Boolean = true
            set(value) {
                require(model.isNotRunning) { "The model must not be running when changing the on at initialization option" }
                field = value
            }

        /**
         *  False will turn the activator off during a replication. True means that it is on.
         *  This will be reset to the onAtInitializationOption so that each replication starts with
         *  the same specification.
         */
        var turnActivatorOn = onAtInitializationOption

        private var activationCountLimit = initialCountLimit

        /**
         *  The current count towards activation. If the reset count option is true, this will be
         *  reset each time the limit is reached and an entity is created and activated.
         */
        var count = 0
            private set

        override fun beforeReplication() {
            super.beforeReplication()
            count = 0
            activationCountLimit = initialActivationCountLimit
            turnActivatorOn = onAtInitializationOption
            lastActivatedEntity = null
        }

        /**
         *  If not null, this property holds a reference to the entity created during the activation process.
         */
        var lastActivatedEntity: T? = null
            private set

        /**
         *  Causes the activation counter to be incremented. Once the counter reaches the
         *  limit the entity will be created and the entity's process is activated. If the reset count option is true,
         *  the counter will be reset to allow additional entities to be activated.
         *  @return true if an activation occurred, false if an activation did not occur
         */
        fun increment(): Boolean {
            if (turnActivatorOn) {
                count++
                if (count == activationCountLimit) {
                    if (resetCountOption) {
                        count = 0
                    }
                    lastActivatedEntity = activateProcess()
                    return true
                } else {
                    lastActivatedEntity = null
                }
            }
            return false
        }

        private fun activateProcess(): T {
            val entity = entityCreator()
            require((processName != null) || (entity.defaultProcess != null)) { "The supplied process name and the entity's default process cannot both be null" }
            if (processName != null) {
                if (entity.processes.contains(processName)) {
                    val p = entity.processes[processName]!!
                    activate(p, priority = activationPriority)
                }
            } else {
                if (entity.defaultProcess != null) {
                    activate(entity.defaultProcess!!, priority = activationPriority)
                }
            }
            return entity
        }

    }

    /** Note that an EntitySequenceGenerator relies on the entity having at least one process
     * that has been added to its process sequence and the entity's addToSequence
     * property being true. The generator will create the entity and
     * activate the process that is listed first in its process sequence.  If the
     * entity does not have any processes in its process sequence
     * then an illegal state exception will occur.
     *
     * @param entityCreator the thing that creates the entities of the particular type. Typically,
     * a reference to the constructor of the class
     * @param timeUntilTheFirstEntity the time until the first entity creation
     * @param timeBtwEvents the time between entity creation
     * @param maxNumberOfEvents the maximum number of entities to create
     * @param timeOfTheLastEvent the time of the last entity creation
     * @param activationPriority the priority for the activation of the entity
     * @param name a name for the generator
     */
    protected inner class EntitySequenceGenerator<T : Entity>(
        private val entityCreator: () -> T,
        timeUntilTheFirstEntity: RVariableIfc,
        timeBtwEvents: RVariableIfc,
        maxNumberOfEvents: Long = Long.MAX_VALUE,
        timeOfTheLastEvent: Double = Double.POSITIVE_INFINITY,
        var activationPriority: Int = KSLEvent.DEFAULT_PRIORITY + 1,
        name: String? = null
    ) : EventGenerator(
        this@ProcessModel, null, timeUntilTheFirstEntity,
        timeBtwEvents, maxNumberOfEvents, timeOfTheLastEvent, name
    ) {

        override fun generate() {
            val entity = entityCreator()
            require(entity.useProcessSequence) { "Cannot start the sequence because the entity ${entity.name} does not use a sequence" }
            require(entity.processSequence.isNotEmpty()) { "Use process sequence was on, but no processes are in the sequence" }
            startProcessSequence(entity, priority = activationPriority)
        }
    }

    /** Cause the entity to start the process sequence in the order specified by the sequence.
     *  The activation of the first process is governed by an event that is scheduled
     *  to occur based on the time until activation parameter.
     *
     * @param entity the entity to start the sequence
     * @param timeUntilActivation the time until the first process in the sequence activates
     * @param priority the priority associated with the event to start the first process
     * @return the scheduled activation event or null if there were no processes to start.
     */
    fun <T : Entity> startProcessSequence(
        entity: T,
        timeUntilActivation: Double = 0.0,
        priority: Int = KSLEvent.DEFAULT_PRIORITY,
    ): KSLEvent<KSLProcess>? {
        require(entity.useProcessSequence) { "The entity.useProcessSequence property must be true to start the sequence." }
        require(entity.processSequence.isNotEmpty()) { "Use process sequence was on, but no processes are in the sequence" }
        entity.processSequenceIterator = entity.processSequence.listIterator()
        if (entity.processSequenceIterator.hasNext()) {
            val event = activate(entity.processSequenceIterator.next(), timeUntilActivation, priority)
            event.entity = entity
            return event
        }
        return null
    }

    /** Cause the entity to start the process sequence in the order specified by the sequence.
     *  The activation of the first process is governed by an event that is scheduled
     *  to occur at the specified activation time.
     *
     * @param entity the entity to start the sequence
     * @param timeUnitActivation the time until the start of the first process in the sequence
     * @param priority the priority associated with the event to start the first process
     * @return the scheduled activation event or null if there were no processes to start.
     */
    fun <T : Entity> startProcessSequence(
        entity: T,
        timeUnitActivation: GetValueIfc,
        priority: Int = KSLEvent.DEFAULT_PRIORITY,
    ): KSLEvent<KSLProcess>? {
        return startProcessSequence(entity, timeUnitActivation.value, priority)
    }

    /** Cause the entity to start the process.
     *  The activation of the process is governed by an event that is scheduled
     *  to occur at the specified activation time.
     *
     *  Asked for while the entities are terminated at the end of a replication (`isReplicationEnding`), as from a
     *  termination hook, the activation is dropped: the event returned is not on the calendar, and the entity is
     *  left as it was.
     *
     * @param process the process to start for an entity
     * @param timeUntilActivation the time until the start of the process
     * @param priority the priority associated with the event to start the process
     * @return the scheduled activation event
     */
    fun activate(
        process: KSLProcess,
        timeUntilActivation: GetValueIfc,
        priority: Int = KSLEvent.DEFAULT_PRIORITY
    ): KSLEvent<KSLProcess> {
        return activate(process, timeUntilActivation.value, priority)
    }

    /** Cause the entity to start the process.
     *  The activation of the process is governed by an event that is scheduled
     *  to occur at the specified activation time.
     *
     *  Asked for while the entities are terminated at the end of a replication (`isReplicationEnding`), as from a
     *  termination hook, the activation is dropped: the event returned is not on the calendar, and the entity is
     *  left as it was.
     *
     * @param process the process to start for an entity
     * @param timeUntilActivation the time until the start the process
     * @param priority the priority associated with the event to start the process
     * @return the scheduled activation event. While a replication's entities are terminated at its end
     * (`isReplicationEnding`), no event can happen: the activation is dropped and the event returned is not
     * scheduled.
     */
    fun activate(
        process: KSLProcess,
        timeUntilActivation: Double = 0.0,
        priority: Int = KSLEvent.DEFAULT_PRIORITY
    ): KSLEvent<KSLProcess> {
        val c = process as Entity.ProcessCoroutine
        val event = c.activate(timeUntilActivation, priority)
        event.entity = c.entity
        return event
    }

    /**
     *  This method is called when the entity has been activated, run at least
     *  one process and has no further processes to run.  Subclasses can
     *  override this method to provide logic after all processes have been
     *  completed by the entity. By default, nothing happens.
     *
     *  @param entity  The entity that just completed all of its processes
     */
    protected open fun dispose(entity: Entity) {

    }

    /**
     *  True while the entities still waiting at the end of a replication are terminated, and their finally
     *  blocks and termination hooks (`Entity.handleTerminatedProcess`) run. A wake-up or an activation asked for
     *  then is dropped, since no event can happen any more; a termination hook can read this to skip building a
     *  recovery entity. At any other time after the replication's events have ended, scheduling is an error.
     */
    val isReplicationEnding: Boolean
        get() = model.isTerminatingEntities

    /**
     *  True once the replication's events have ended, from `replicationEnded()` on: nothing can be resumed, so a
     *  wait is claimed by nothing (see `WaitGroup.claim`), and the releases that end-of-replication termination
     *  makes schedule nothing.
     */
    internal val isRunEnded: Boolean
        get() = executive.isEnded

    /**
     *  It is essential that subclasses that override this function call the super.
     *  This ensures that suspended entities are cleaned up after a replication
     */
    override fun afterReplication() {
        // make a copy of the set for iteration purposes
        val set = suspendedEntities.toHashSet()
        Model.logger.debug { "After Replication for ${this.name}: terminating ${set.size} suspended entities" }
        for (entity in set) {
            if (entity.isSuspended) {
                // This check necessary because a terminating process may terminate its calling process and
                // that termination does not remove the suspended entity from the local copy of the set of suspended entities.
                // So, only terminate those processes that are suspended and skip those that are already terminated
                entity.terminateProcess()
            }
        }
        suspendedEntities.clear()
    }

    /** An entity is something that can experience processes and as such may wait in queue. It is a
     * subclass of QObject.  The general approach is to use the process() function to define
     * a process that a subclass of Entity can follow.  Entity instances may use resources, signals,
     * hold queues, etc. as shared mutable state.  Entities may follow a process sequence if defined.
     *
     * A new entity is placed at the spatial model's default location, which for a guide-path network is
     * the first intersection declared, unless it is given a location of its own when it is created or
     * its process sets `currentLocation`.
     */
    open inner class Entity private constructor(
        aName: String?,
        private val mySpatialElement: SpatialElement
    ) : QObject(aName),
        SpatialElementIfc by mySpatialElement, VelocityIfc,
        ZoneHolderIfc, ZoneHolderRecordIfc {

        /**
         * Creates an entity at the spatial model's default location.
         *
         * @param aName an optional name for the entity
         */
        constructor(aName: String? = null) : this(aName, SpatialElement(this@ProcessModel))

        /**
         * Creates an entity that starts at [initialLocation] rather than at the spatial model's default
         * location, so where it starts does not depend on the order in which locations were declared.
         *
         * @param aName an optional name for the entity
         * @param initialLocation where the entity starts; a location of this model's spatial model
         */
        constructor(aName: String?, initialLocation: LocationIfc) :
                this(aName, SpatialElement(this@ProcessModel, initialLocation)) {
            require(spatialModel.isValid(initialLocation)) {
                "The location ${initialLocation.name} is not valid for spatial model ${spatialModel.name}"
            }
        }

        // ---- holding guide-path space ----------------------------------------------------------

        /**
         *  Always null: an entity holding guide-path space waits for no more of it.
         *
         *  The queuing edge of the guide path's wait-for graph, and it is honestly null because a
         *  set of zones is taken together or not at all: an entity is never both holding space and
         *  queuing for more, so it has no zone to name. A vehicle stopped behind an entity that is
         *  merely holding space is obstructed, not deadlocked.
         *
         *  This is not a claim that nothing can deadlock through an entity holding space. What a
         *  *pending* request waits for is every vehicle in its reserved zones, and the detector
         *  follows that through the reservation rather than through this property.
         *
         *  An entity riding a transporter is a separate matter: the *transporter* holds the zones
         *  and waits for the next one, and it is the transporter that appears in the graph.
         */
        final override val awaitedZone: Zone?
            get() = null

        /**
         *  Which guide paths this entity holds space on, so that space can be given back when the
         *  process ends -- however it ends.
         *
         *  A back-pointer and nothing more: what is held stays the space's, which is the single
         *  owner of that. This is the same two-sidedness as [resourceAllocations], and for the same
         *  reason -- the space needs its records to guarantee exclusivity, and the entity needs to
         *  know whom to ask when somebody else decides its life is over.
         */
        private val myZoneSpaces: MutableSet<GuidedPathSpace> = mutableSetOf()

        override fun zoneSpaceEngaged(space: GuidedPathSpace) {
            myZoneSpaces.add(space)
        }

        override fun zoneSpaceFinished(space: GuidedPathSpace) {
            myZoneSpaces.remove(space)
        }

        /**
         *  True while this entity holds space on any guide path, or has asked for some and is
         *  waiting for it to drain.
         *
         *  Both count, because both leave the guide path worse off if the entity vanishes: a hold
         *  denies the zones, and a reservation that is never taken up denies them just as
         *  completely and with nothing named as the holder.
         */
        val usesZoneSpace: Boolean
            get() = myZoneSpaces.isNotEmpty()

        /** Names what is held or asked for and where, for the message when a process ends. */
        fun zoneSpaceAsString(): String = myZoneSpaces.joinToString(System.lineSeparator()) { space ->
            val holds = space.allocationFor(this)?.zones?.joinToString { it.name }
            val wants = space.requestFor(this)?.zones?.joinToString { it.name }
            when {
                holds != null -> "\t${space.name} : holding $holds"
                wants != null -> "\t${space.name} : waiting for $wants to drain"
                else -> "\t${space.name} : nothing"
            }
        }

        /**
         *  Gives back every zone this entity holds, on every guide path it holds space on.
         *
         *  Harmless when it holds none, and it also gives up a request still draining, which is the
         *  state a terminated entity is most likely to be caught in: asked for an aisle, waiting for
         *  it to empty, and killed in between. A reservation left behind would close that aisle to
         *  traffic for the rest of the replication with nothing holding it and nothing coming to
         *  release it.
         */
        // ---- standing on a crossing ------------------------------------------------------

        private val myCrossings: MutableSet<ZoneCrossing> = mutableSetOf()

        internal fun crossingJoined(crossing: ZoneCrossing) {
            myCrossings.add(crossing)
        }

        internal fun crossingLeft(crossing: ZoneCrossing) {
            myCrossings.remove(crossing)
        }

        /** True while this entity is waiting for, or standing on, a crossing. */
        val isUsingCrossing: Boolean
            get() = myCrossings.isNotEmpty()

        /**
         *  Takes this entity off every crossing it is waiting for or standing on.
         *
         *  The population edge is the most likely error in hand-rolled crossing code: a
         *  walker that is interrupted or destroyed must still leave the count, or the crossing
         *  stays shut to vehicles for the rest of the replication with nobody on it and nothing
         *  coming to say so.
         */
        fun leaveAllCrossings() {
            for (crossing in myCrossings.toList()) {
                crossing.abandon(this)
            }
            myCrossings.clear()
        }

        fun releaseAllZones() {
            // Copied, because each release calls back to remove the space from the set.
            for (space in myZoneSpaces.toList()) {
                space.releaseZones(this)
            }
            myZoneSpaces.clear()
        }

        /** True while this entity is waiting for guide-path space to drain. */
        val isWaitingForZoneSpace: Boolean
            get() = myZoneSpaces.any { it.isWaitingForZones(this) }

        /**
         * The default velocity for the entity's movement within the spatial model
         * of its ProcessModel
         */
        override var velocity: GetValueIfc = this@ProcessModel.spatialModel.defaultVelocity

        /**
         *  If supplied, this process will be the process activated by an EntityGenerator
         *  that creates and activates the entity.
         */
        var defaultProcess: KSLProcess? = null

        /**
         *  Holds the named processes for the entity
         */
        private val myProcesses = mutableMapOf<String, KSLProcess>()

        /**
         *  Provides access to the entity's processes by name
         */
        val processes: Map<String, KSLProcess>
            get() = myProcesses

        /**
         *  Controls whether the entity uses an assigned process sequence via the processSequence property
         *  at the end of successfully completing a process to determine the next process to experience.
         *  The default is false.
         */
        var useProcessSequence = false

        /**
         *  An iterator over the entity's current process sequence.  If a process sequence is supplied
         *  and the property useProcessSequence is true then the iterator is used to determine the
         *  next process for the entity to execute.
         */
        var processSequenceIterator: ListIterator<KSLProcess> = emptyList<KSLProcess>().listIterator()
            internal set

        /**
         *  Provides a list of processes for the entity to follow before being disposed
         */
        var processSequence: MutableList<KSLProcess> = mutableListOf()
            set(list) {
                for (process in list) {
                    require(process.entity == this) { "The process $process does not belong to entity $this in entity type $processModel" }
                }
                field = list
            }

        /**
         *  Controls whether the entity goes through the function dispose() of its containing ProcessModel.
         *  The default is true. An agent (`ksl.modeling.agent.AgentModel.Agent`) whose statechart is
         *  running, or scheduled to start, when its last process ends is not disposed then: its disposal waits until the agent
         *  calls `dispose()` or its statechart reaches a final state, so the statechart keeps governing
         *  the agent after the process.
         */
        var autoDispose = true

        /** True if this entity's disposal must wait when its last process ends; see [autoDispose]. */
        internal open val defersAutoDispose: Boolean
            get() = false

        /** Set when the disposal waited for [completeDeferredDisposal]. */
        private var myDisposalDeferred = false

        /**
         *  Completes a disposal that waited when the entity's last process ended, if the entity is not
         *  running another process now. Does nothing if no disposal is waiting.
         */
        internal fun completeDeferredDisposal() {
            if (myDisposalDeferred && !hasCurrentProcess && !hasPendingProcess) {
                completeDisposal()
            }
        }

        /**
         *  Forgets a disposal that waited and was never completed, so it does not carry into the next
         *  replication of an entity that lives across replications.
         */
        internal fun forgetDeferredDisposal() {
            myDisposalDeferred = false
        }

        private fun completeDisposal() {
            myDisposalDeferred = false
            logger.trace { "r = ${model.currentReplicationNumber} : $time > entity $id is being disposed by ${processModel.name}" }
            emitAnimation { AnimationEvent.EntityDisposed(time, id) }
            dispose(this)
        }

//        var defaultFailureActions: ResourceFailureActionsIfc = DefaultFailureActions()

        private var processCounter = 0
        val processModel = this@ProcessModel
        private val myCreatedState = CreatedState()
        private val myScheduledState = Scheduled()
        private val myWaitingForSignalState = WaitingForSignal()
        private val myInHoldQueueState = InHoldQueue()
        private val myActiveState = Active()
        private val myWaitingForResourceState = WaitingForResource()
        private val myWaitingForBatchState = WaitingForBatch()
        private val myWaitingForConveyorState = WaitingForConveyor()
        private val myProcessEndedState = ProcessEndedState()
        private val myBlockedReceivingState = BlockedReceiving()
        private val myBlockedSendingState = BlockedSending()
        private val myWaitForProcessState = WaitForProcess()
        private val myBlockedUntilCompletion = BlockedUntilCompletion()
        private val myWaitingForFirstState = WaitingForFirst()
        private var state: EntityState = myCreatedState

        /**
         *  Emits [event] to the model's animation sink only when animation is active.
         *  The lambda builds the event lazily, so when animation is disabled (the default
         *  [ksl.animation.NullAnimationSink]) no event object is constructed — the cost is
         *  effectively zero. Used at the entity/process emission points throughout this class.
         */
        internal inline fun emitAnimation(event: () -> AnimationEvent) {
            val sink = model.animationSink
            if (sink.isActive) sink.emit(event())
        }

        /**
         *  Announces a request that was moved from one queue to another: withdrawn from the one it left,
         *  and queued in the one it joined for what it now asks for.
         */
        private fun emitRequestMoved(request: Request, oldTarget: ResourceIfc, oldQueue: RequestQ, newQueue: RequestQ) {
            emitAnimation { AnimationEvent.SeizeWithdrawn(time, id, oldTarget.name, oldQueue.name) }
            emitAnimation { AnimationEvent.SeizeQueued(time, id, request.resource.name, newQueue.name, request.amountRequested) }
        }

        /**
         *  The first step of a seize of a resource: registers the queue on the resource, makes the request
         *  at this entity's priority, places it in the queue and announces it. Shared by `seize` and a
         *  resource's seize trigger.
         */
        internal fun enqueueResourceRequest(
            resource: Resource,
            amountNeeded: Int,
            queue: RequestQ,
            requestPriority: Int = priority,
            suspensionName: String? = null,
            beforeQueued: (ResourceRequest) -> Unit = {}
        ): ResourceRequest {
            require(resource.depot == null) {
                "Resource ${resource.name} is at depot ${resource.depot?.name}; a depot's member is used only through " +
                        "the depot: take it with take. Check resource.depot == null before seizing a resource directly."
            }
            // a queue a seize waits in is offered the resource's freed units, whichever way they are freed
            resource.registerCapacityChangeQueue(queue)
            val request = ResourceRequest(amountNeeded, resource)
            request.priority = requestPriority
            request.suspensionName = suspensionName
            beforeQueued(request)
            // announced before it enters: the queue's listeners can run model code that withdraws it at once
            emitAnimation { AnimationEvent.SeizeQueued(time, id, resource.name, queue.name, amountNeeded) }
            queue.enqueue(request) // put the request in the queue
            return request
        }

        /**
         *  The first step of a seize of a resource pool: registers the queue on the members, makes the
         *  request with its rules at this entity's priority, places it in the queue and announces it.
         */
        internal fun enqueuePoolRequest(
            resourcePool: ResourcePool,
            amountNeeded: Int,
            queue: RequestQ,
            resourceSelectionRule: ResourceSelectionRuleIfc,
            resourceAllocationRule: ResourceAllocationRuleIfc,
            requestPriority: Int = priority,
            suspensionName: String? = null,
            beforeQueued: (ResourcePoolRequest) -> Unit = {}
        ): ResourcePoolRequest {
            // a queue a seize waits in is offered the members' freed units, whichever way they are freed
            resourcePool.registerQueueOnMembers(queue)
            val request = ResourcePoolRequest(amountNeeded, resourcePool)
            request.selectionRule = resourceSelectionRule
            request.allocationRule = resourceAllocationRule
            request.priority = requestPriority
            request.suspensionName = suspensionName
            beforeQueued(request)
            // announced before it enters: the queue's listeners can run model code that withdraws it at once
            emitAnimation { AnimationEvent.SeizeQueued(time, id, resourcePool.name, queue.name, amountNeeded) }
            queue.enqueue(request) // put the request in the queue
            return request
        }

        /**
         *  The first step of a seize of a movable resource pool: as for a resource pool, with the location
         *  the request is made from.
         */
        internal fun enqueueMovablePoolRequest(
            movableResourcePool: MovableResourcePool,
            queue: RequestQ,
            requestLocation: LocationIfc,
            resourceSelectionRule: MovableResourceSelectionRuleIfc,
            resourceAllocationRule: MovableResourceAllocationRuleIfc,
            requestPriority: Int = priority,
            suspensionName: String? = null,
            beforeQueued: (MovableResourcePoolRequest) -> Unit = {}
        ): MovableResourcePoolRequest {
            // a queue a seize waits in is offered the members' freed units, whichever way they are freed
            movableResourcePool.registerQueueOnMembers(queue)
            val request = MovableResourcePoolRequest(myMovableResourcePool = movableResourcePool)
            request.requestLocation = requestLocation
            request.selectionRule = resourceSelectionRule
            request.allocationRule = resourceAllocationRule
            request.priority = requestPriority
            request.suspensionName = suspensionName
            beforeQueued(request)
            // announced before it enters: the queue's listeners can run model code that withdraws it at once
            emitAnimation { AnimationEvent.SeizeQueued(time, id, movableResourcePool.name, queue.name, 1) }
            queue.enqueue(request) // put the request in the queue
            return request
        }

        /**
         *  True when a request just placed can take its units at once: the resource's one walk of claimants
         *  (`Resource.arrivalDecision`) reaches it and can serve it from the free units.
         */
        internal fun canTakeResourceNow(request: ResourceRequest, queue: RequestQ): Boolean =
            request.myResource.arrivalDecision(request) is Resource.ArrivalDecision.Take

        init {
            // Entity has come into existence: emit EntityCreated (only when animating).
            emitAnimation { AnimationEvent.EntityCreated(time, id, javaClass.simpleName.ifEmpty { "Entity" }) }
        }

        val isCreated: Boolean
            get() = state == myCreatedState
        val isScheduled: Boolean
            get() = state == myScheduledState
        val isWaitingForSignal: Boolean
            get() = state == myWaitingForSignalState
        val isInHoldQueue: Boolean
            get() = state == myInHoldQueueState
        val isActive: Boolean
            get() = state == myActiveState
        val isWaitingForResource: Boolean
            get() = state == myWaitingForResourceState
        val isWaitingForConveyor: Boolean
            get() = state == myWaitingForConveyorState

        /**
         *  True when the entity's process has ended, by completing or by being terminated, and the
         *  entity has not yet been given another one. This is the only state from which an idle
         *  entity may be scheduled into a new process, so it is the state an entity rests in between
         *  processes.
         */
        val isProcessEnded: Boolean
            get() = state == myProcessEndedState
        val isBlockedSending: Boolean
            get() = state == myBlockedSendingState
        val isBlockedReceiving: Boolean
            get() = state == myBlockedReceivingState
        val isWaitingForProcess: Boolean
            get() = state == myWaitForProcessState
        val isBlockedUntilCompletion: Boolean
            get() = state == myBlockedUntilCompletion
        val isWaitingForBatch: Boolean
            get() = state == myWaitingForBatchState

        /**
         *  True while the entity waits for the first of several things with `waitForFirst`. A wait for
         *  one thing reports the state of that thing's own wait instead.
         */
        val isWaitingForFirst: Boolean
            get() = state == myWaitingForFirstState

        /**
         * If the entity is in a HoldQueue return the queue
         */
        fun holdQueue(): HoldQueue? {
            return if (isInHoldQueue) {
                when (this.queue) {
                    null -> {
                        null
                    }

                    is HoldQueue -> {
                        this.queue as HoldQueue
                    }

                    else -> {
                        null
                    }
                }
            } else {
                null
            }
        }

        val isSuspended: Boolean
            get() {
                if (myCurrentProcess != null) {
                    return myCurrentProcess!!.isSuspended
                }
                return isScheduled || isWaitingForSignal || isInHoldQueue || isWaitingForResource
                        || isBlockedSending || isBlockedReceiving || isWaitingForProcess || isWaitingForFirst
            }

        var currentSuspendName: String? = null
            private set
        var currentSuspendType: SuspendType = SuspendType.NONE
            private set

        /**
         *  When an entity enters a time delayed state, this property captures the event associated
         *  with the delay action
         */
        private var myDelayEvent: KSLEvent<Nothing>? = null

        /** The length of the delay as it was started, so that a restart after an interrupt means that length. */
        private var myDelayDuration: Double = Double.NaN

        // The freeze of the current delay. A delay is frozen while it has at least one reason: a process
        // interrupt, or an allocation it depends on with units missing. The time left is banked at the first
        // reason and the delay is rescheduled when the last one ends, in full if some reason asked for a
        // restart, else for the time left.

        /** Counts the entity's delays; a process interrupt records it so its removal reaches only the delay it froze. */
        private var myDelayToken: Long = 0L

        /** The token of the delay a process interrupt froze. */
        private var myFreezeToken: Long = -1L

        /** The allocations holding the current delay frozen. */
        internal val myFrozenBy: MutableSet<Allocation> = mutableSetOf()

        /** A process interrupt is one of the reasons. */
        private var myProcessInterruptActive: Boolean = false

        /** Some reason of this freeze asked for a restart. */
        private var myFreezeRestart: Boolean = false

        /** The time left, banked at the first reason. */
        private var myFrozenRemaining: Double = Double.NaN

        /** The priority of the current delay's event, for the reschedule. */
        private var myDelayPriority: Int = KSLEvent.DEFAULT_PRIORITY

        /** How the current delay meets a missing unit. */
        private var myDelayMode: DelayMode = DelayMode.FREEZE

        /** The allocations the current delay depends on; null means every allocation the entity holds. */
        private var myDelayUses: Set<Allocation>? = null

        /** The report of a delayOrInterrupt that units going missing ended; null otherwise. */
        private var myDelayReport: DelayResult.Interrupted? = null

        /** When the current delayOrInterrupt began. */
        private var myDelayStartTime: Double = Double.NaN

        /** When the current delay's event was scheduled, and for how long; NaN when it has no event. */
        private var mySegmentStart: Double = Double.NaN
        private var mySegmentLength: Double = Double.NaN

        /** Records that the current delay's event was just scheduled for [length]. */
        private fun startSegment(length: Double) {
            mySegmentStart = processModel.time
            mySegmentLength = length
        }

        /**
         *  The time left before [event], the current delay's event. At the instant the event was scheduled it is
         *  the length it was scheduled for, exactly: recovering that from the event's time by a subtraction can
         *  round, and a delay held, or reported, and then restarted at one instant would drift from one that was
         *  not.
         */
        private fun timeLeftOn(event: KSLEvent<*>): Double =
            if (processModel.time == mySegmentStart && event.time == mySegmentStart + mySegmentLength) mySegmentLength
            else maxOf(0.0, event.time - processModel.time)

        /**
         *  True while the end of the current delay is on the calendar and will happen; read by the invariant
         *  checks. A cancelled event stays on the calendar, marked scheduled, until the executive discards it.
         */
        internal val hasScheduledDelayEvent: Boolean
            get() = myDelayEvent?.let { it.isScheduled && !it.cancel } == true

        /** True while the entity is in a delayOrInterrupt; read by the tests' checks. */
        internal val isInReportingDelay: Boolean
            get() = myDelayMode == DelayMode.REPORT && currentSuspendType == SuspendType.DELAY

        /**
         *  The allocations among [uses], or among all this entity holds when [uses] is null, that have units
         *  missing. Called at every delay, so it builds no list unless one is found.
         */
        internal fun allocationsWithMissingUnits(uses: Collection<Allocation>?): List<Allocation> {
            var found: MutableList<Allocation>? = null
            if (uses != null) {
                for (a in uses) if (a.missingUnits > 0) (found ?: mutableListOf<Allocation>().also { found = it }).add(a)
            } else {
                for (list in resourceAllocations.values) {
                    for (a in list) if (a.missingUnits > 0) (found ?: mutableListOf<Allocation>().also { found = it }).add(a)
                }
            }
            return found ?: emptyList()
        }

        /** How many reasons hold the current delay frozen. */
        internal val freezeCount: Int
            get() = myFrozenBy.size + (if (myProcessInterruptActive) 1 else 0)

        /** True while the current delay is frozen. */
        internal val isDelayFrozen: Boolean
            get() = freezeCount > 0

        /** Clears the freeze state: at the start of each delay and when a process is terminated. */
        private fun resetFreezeState() {
            myFreezeToken = -1L
            myFrozenBy.clear()
            myProcessInterruptActive = false
            myFreezeRestart = false
            myFrozenRemaining = Double.NaN
        }

        /**
         *  Adds a reason to freeze the current delay: [by] is the allocation with units missing, or null for a
         *  process interrupt. Nothing happens unless the entity is in a delay that is not a move or a yield.
         *  At the first reason the time left is banked and the delay's event is cancelled.
         */
        internal fun addFreezeReason(by: Allocation?, restart: Boolean, cause: InterruptCause? = null) {
            val process = myCurrentProcess ?: return
            if (currentSuspendType != SuspendType.DELAY || process.inMoveDelay || process.inYieldDelay) return
            // a delay that names what it uses is frozen only by those
            val uses = myDelayUses
            if (by != null && uses != null && by !in uses) return
            when (myDelayMode) {
                DelayMode.FREEZE -> {}
                DelayMode.REPORT -> if (by != null) {
                    // a delayOrInterrupt ends and reports rather than freezing; a process interrupt still freezes it
                    reportInterruption(by, restart, cause ?: InterruptCause.FAILURE)
                    return
                }
            }
            // a delay whose end is due at this instant has done its work: units going missing now do not hold
            // it, as they do not end a delayOrInterrupt. A process interrupt still holds it, as it always has.
            if (by != null && freezeCount == 0 && delayTimeLeft == 0.0) return
            if (freezeCount == 0) {
                val event = myDelayEvent
                if (event != null) {
                    myFrozenRemaining = timeLeftOn(event)
                    // a delay ending after the run's end was never placed on the calendar, so there is nothing to cancel
                    if (event.isScheduled) event.cancel = true
                }
            }
            if (by != null) {
                myFrozenBy.add(by)
            } else {
                myProcessInterruptActive = true
                myFreezeToken = myDelayToken
            }
            myFreezeRestart = myFreezeRestart || restart
        }

        /**
         *  Removes a reason; when the last ends, the delay is rescheduled for [postTime] when given (a process
         *  interrupt's explicit time, used only if it ends last), else in full after a restart, else for the
         *  time left. A process interrupt's removal reaches only the delay it froze ([token]). Nothing is
         *  rescheduled once the run has ended, or for a process that has been terminated: its resources are
         *  released before its freeze state is cleared, and its delay is over.
         */
        internal fun removeFreezeReason(by: Allocation?, postTime: Double?, token: Long? = null) {
            if (by != null) {
                if (!myFrozenBy.remove(by)) return
            } else {
                if (!myProcessInterruptActive || token != myFreezeToken) return
                myProcessInterruptActive = false
            }
            if (freezeCount > 0) return
            val duration = postTime ?: (if (myFreezeRestart) myDelayDuration else myFrozenRemaining)
            myFreezeRestart = false
            val process = myCurrentProcess ?: return
            if (currentSuspendType != SuspendType.DELAY || processModel.executive.isEnded || process.isTerminated) return
            val eName = "Delay Event: duration = $duration suspension name = $currentSuspendName (after an interrupt)"
            val delayEvent = process.scheduleDelayEnd(duration, myDelayPriority, eName)
            delayEvent.entity = this
            myDelayEvent = delayEvent
            startSegment(duration)
            emitAnimation { AnimationEvent.DelayStarted(processModel.time, id, duration, delayEvent.time, currentSuspendName) }
        }

        /**
         *  Ends the current delayOrInterrupt because units of [by] went missing: records the report, cancels the
         *  delay's event, drops a process interrupt's hold on it, and schedules the resume. The first allocation
         *  reported wins. Nothing is reported when the delay's end event is due at this instant: it completes.
         *  A delay held by a process interrupt has no end event while held, so it is reported even when no
         *  time was left on it when the interrupt came.
         */
        private fun reportInterruption(by: Allocation, restart: Boolean, cause: InterruptCause) {
            if (myDelayReport != null) return
            val remaining = delayTimeLeft
            if (remaining == 0.0 && !isDelayFrozen) return
            myDelayReport = DelayResult.Interrupted(
                duration = myDelayDuration,
                timeElapsed = processModel.time - myDelayStartTime,
                timeRemaining = remaining,
                by = by,
                cause = cause,
                rule = if (restart) InterruptRule.RESTART else InterruptRule.RESUME
            )
            val event = myDelayEvent
            if (event != null && event.isScheduled) event.cancel = true
            myFrozenBy.clear()
            myProcessInterruptActive = false
            myDelayEvent = null
            scheduleResumeProcess(
                0.0, RESUME_PRIORITY, ResumeSource.DELAY_REPORTED,
                "delayOrInterrupt reported: units of allocation ${by.id} of ${by.myResource.name} went missing ($cause)"
            )
        }

        /** The current delay's token, recorded by a process interrupt when it freezes the delay. */
        internal val currentDelayToken: Long
            get() = myDelayToken

        /** The time left in the current delay: banked when frozen, else to its event. */
        internal val delayTimeLeft: Double
            get() = if (isDelayFrozen) myFrozenRemaining else myDelayEvent?.let { timeLeftOn(it) } ?: 0.0

        private val myResumeAction = ResumeAction()

        private val myTimeoutAction = TimeoutAction()

        /**
         *  The wait with a time limit, or for the first of several things, that the entity is in; null
         *  otherwise. Set before the entity suspends and cleared on every exit from the wait.
         */
        internal var myWaitGroup: WaitGroup? = null

        /**
         *  True when the entity's process is suspended and may be resumed with resumeProcess(): it is
         *  not in a delay, which ends on its own (use `interruptDelay` to end one early), nor in a wait
         *  with a time limit or for the first of several things, which must be ended through one of the
         *  things it waits for, and no resume is already scheduled for it. False once the replication's events
         *  have ended (as in `replicationEnded()`), when nothing can be resumed.
         */
        val canResumeProcess: Boolean
            get() = isSuspended && currentSuspendType != SuspendType.DELAY && myWaitGroup == null &&
                myPendingResume == null && !isRunEnded

        /**
         *  The resume scheduled for the entity's current suspension and not yet carried out; null when
         *  there is none. A suspension point receives at most one resume, whatever its source, so a
         *  second is refused while this is set.
         */
        private var myPendingResume: ResumeIntent? = null

        /** True while a resume has been scheduled for the entity's current suspension and has not yet happened. */
        internal val hasPendingResume: Boolean
            get() = myPendingResume != null

        private var myCurrentProcess: ProcessCoroutine? = null // track the currently executing process
        val currentProcess: KSLProcess?
            get() = myCurrentProcess

        val hasCurrentProcess: Boolean
            get() = myCurrentProcess != null
        val currentProcessName: String?
            get() = myCurrentProcess?.name
        private var myPendingProcess: ProcessCoroutine? = null // if a process has been scheduled to activate

        /**
         *  True if a process has been scheduled to activate
         */
        val hasPendingProcess: Boolean
            get() = myPendingProcess != null
        val pendingProcess: KSLProcess?
            get() = myPendingProcess

        /**
         *  If not null, the name of the process scheduled to activate
         */
        val pendingProcessName: String?
            get() = myPendingProcess?.name

        var previousProcess: KSLProcess? = null
            private set

        /**
         *  This list holds the instances of Blockage that are created by the entity.
         *  An entity can have 0 or more blockages. A blockage must be associated with
         *  one and only 1 entity. The entity can use the blockage to denote "code"
         *  that causes other entities to block via the waitFor(blockage: Blockage) suspending function.
         *  When an entity completes a process that uses a blockage, the blockage must not be active.
         *  That is, all blockages must be cleared within the same process that started them.
         *  If any blockages are active when the entity completes a process, then it is an error.
         *  This is similar to how there can be no allocations of a resource when the process completes.
         *  When the entity completes a process and there are no further processes to complete,
         *  a check for active blockages will occur.
         */
        private var myActiveBlockages: MutableList<Blockage>? = null

        /**
         *  Indicates if the entity has active (started) blockages within a process.
         *  A blockage is considered active if it has been started within a process routine.
         *  If no blockages have been created or started, this will return false.
         */
        val hasActiveBlockages: Boolean
            get() {
                return if (myActiveBlockages == null) {
                    false
                } else {
                    myActiveBlockages!!.isNotEmpty()
                }
            }

        /**  An entity can be using 0 or more resources.
         *  The key to this map represents the resources that are allocated to this entity.
         *  The element of this map represents the list of allocations allocated to the entity for the give resource.
         */
        private val resourceAllocations: MutableMap<Resource, MutableList<Allocation>> = mutableMapOf()

        /**
         *  Represents some amount of units needed from 1 or more resources
         *
         * @param amountRequested the amount needed to fill the request
         */
        abstract inner class Request internal constructor(
            val amountRequested: Int = 1
        ) : QObject() {
            init {
                require(amountRequested >= 1) { "The amount requested for the request must be >= 1" }
            }
            val entity = this@Entity

            abstract val resource: ResourceIfc

            /** The request's place in a wait for the first of several things; null for an untimed seize. */
            internal var registration: Registration? = null

            /**
             *  The suspension name of the seize or preempt that made the request, which names the allocation it is
             *  served; a seize trigger's request is named by its wait's suspension name instead.
             */
            internal var suspensionName: String? = null

            /**
             *  True when the offers of units pass this request over: it was woken already and is on its way (a guided
             *  transporter pool's request, which that pool wakes without serving), it is a preemption's reservation,
             *  its wait is held, claimed and not yet released or while a ready trigger of it fires
             *  (`Registration.isHeld`), or its entity
             *  already has a resume coming (the model's `resumeProcess`), when it takes its units itself.
             */
            internal val isPassedOver: Boolean
                get() = resumePending || isReserved || registration?.isHeld == true || entity.hasPendingResume

            internal var resumePending: Boolean = false
                private set
            internal var resumePendingSource: ResumeSource? = null
                private set
            internal var resumePendingDetail: String? = null
                private set

            internal fun markResumePending(source: ResumeSource, detail: String?) {
                require(!resumePending) {
                    "r = ${model.currentReplicationNumber} : $time > Duplicate resume scheduled for request_id = $id, " +
                            "entity_id = ${entity.id}, resource = ${resource.name}, amount = $amountRequested, " +
                            "previousSource = $resumePendingSource, previousDetail = $resumePendingDetail, " +
                            "newSource = $source, newDetail = $detail"
                }
                resumePending = true
                resumePendingSource = source
                resumePendingDetail = detail
            }

            internal fun clearResumePending() {
                resumePending = false
                resumePendingSource = null
                resumePendingDetail = null
            }

            private val myPromises: MutableMap<Resource, Int> = mutableMapOf()

            /** The units promised to this request, by the resource that promised them. */
            internal val promises: Map<Resource, Int>
                get() = myPromises

            /** Promises [amount] units of [member] to this request; they stop being available to anyone else. */
            internal fun promise(member: Resource, amount: Int) {
                require(amount in 1..member.numAvailableUnits) {
                    "r = ${model.currentReplicationNumber} : $time > cannot promise $amount units of ${member.name} " +
                            "to request_id = $id: ${member.numAvailableUnits} are available"
                }
                myPromises[member] = (myPromises[member] ?: 0) + amount
                member.myPromisedUnits += amount
            }

            /** A preemption's reservation of the units its victims still use; null for any other request. */
            internal var reservation: Resource.Reservation? = null

            /**
             *  For a `preempt` that waits: its rule. One that found nothing to take plans again under it when units
             *  come free or come back; one that reserved under `FINISH` records it so that a move of its request
             *  finds it. Null for any other request.
             */
            internal var waitingPreemptRule: InterruptRule? = null

            /**
             *  The allocation made when the library served this request (`RequestQ.serve`), or gave a waiting
             *  preemptor or a FINISH reservation its units; the process takes it when it resumes.
             */
            internal var passedAllocation: Allocation? = null

            /** True while this request waits on a reservation; the queue's selection passes over it. */
            internal val isReserved: Boolean
                get() = reservation != null

            /** Withdraws [amount] of the units of [member] promised to this request, making them available again. */
            internal fun withdrawPromise(member: Resource, amount: Int) {
                val held = myPromises[member] ?: 0
                require(amount in 1..held) { "cannot withdraw $amount units of ${member.name} from request_id = $id, which holds $held" }
                if (held == amount) myPromises.remove(member) else myPromises[member] = held - amount
                member.myPromisedUnits -= amount
            }

            /** Withdraws this request's promises, making the units available again. */
            internal fun clearPromises() {
                for ((member, amount) in myPromises) {
                    member.myPromisedUnits -= amount
                }
                myPromises.clear()
            }
        }

        inner class ResourceRequest internal constructor (
            amountRequested: Int = 1,
            internal var myResource: Resource
        ) : Request(amountRequested){

            override val resource: ResourceIfc
                get() = myResource

        }

        inner class ResourcePoolRequest internal constructor (
            amountRequested: Int = 1,
            internal var myResourcePool: ResourcePool
        ) : Request(amountRequested){
            override val resource: ResourceIfc
                get() = myResourcePool

            /** The rules the seize named, so that members are chosen as the seize would choose them. */
            internal var selectionRule: ResourceSelectionRuleIfc? = null
            internal var allocationRule: ResourceAllocationRuleIfc? = null

            /** The pool allocation made when the library served this request; the process takes it when it resumes. */
            internal var passedPoolAllocation: ResourcePoolAllocation? = null
        }

        inner class MovableResourcePoolRequest internal constructor (
            internal var myMovableResourcePool: MovableResourcePool
        ) : Request(amountRequested = 1){
            override val resource: ResourceIfc
                get() = myMovableResourcePool

            /** Where and by which rules the seize asked, so that a member is chosen as it would be. */
            internal var requestLocation: LocationIfc? = null
            internal var selectionRule: MovableResourceSelectionRuleIfc? = null
            internal var allocationRule: MovableResourceAllocationRuleIfc? = null
        }

        /**
         *  A request for any transporter of a guided-path pool. Names the **pool**, because which
         *  transporter is chosen is decided at allocation rather than when the request queues.
         */
        inner class GuidedTransporterPoolRequest internal constructor (
            internal var myGuidedTransporterPool: GuidedTransporterPoolWithQ
        ) : Request(amountRequested = 1){
            override val resource: ResourceIfc
                get() = myGuidedTransporterPool
        }

        /**
         *  A string representation of the allocations held by the entity. Useful for printing and
         *  diagnostics.
         */
        fun allocationsAsString(): String {
            val str = StringBuilder()
            for (entry in resourceAllocations) {
                str.append("Resource: ${entry.key.name}")
                str.appendLine()
                for (allocation in entry.value) {
                    str.append("\t $allocation")
                    str.appendLine()
                }
            }
            return str.toString()
        }

        /**
         *  A string representation of the active blockages for the entity. Useful for printing and
         *  diagnostics.
         */
        fun blockagesAsString(): String {
            if (myActiveBlockages == null) {
                return ""
            }
            if (myActiveBlockages!!.isEmpty()) {
                return ""
            }
            val str = StringBuilder()
            str.append("Active Blockages: ")
            for (blockage in myActiveBlockages!!) {
                str.append("${blockage.name}, ")
            }
            str.appendLine()
            return str.toString()
        }

        /**
         *  Checks if the entity is using (has allocated units) the specified resource.
         */
        fun isUsing(resource: Resource): Boolean {
            return resourceAllocations.contains(resource)
        }

        /**
         *  Computes the number of different allocations of the resource held by the entity.
         */
        fun numberOfAllocations(resource: Resource): Int {
            return if (!isUsing(resource)) {
                0
            } else {
                resourceAllocations[resource]!!.size
            }
        }

        val hasAllocations: Boolean
            get() = resourceAllocations.isNotEmpty()

        /**
         * Computes the total number of units of the specified resource that are allocated
         * to the entity.
         */
        fun totalAmountAllocated(resource: Resource): Int {
            return if (!isUsing(resource)) {
                0
            } else {
                var sum = 0
                for (allocation in resourceAllocations[resource]!!) {
                    sum = sum + allocation.amount
                }
                sum
            }
        }

        /** Indicates to the entity that it has received an allocation from a resource
         *  This internal method is called from the Resource class.
         *
         * @param allocation the allocation created by the resource for the entity
         */
        internal fun allocate(allocation: Allocation) {
            if (!resourceAllocations.contains(allocation.myResource)) {
                resourceAllocations[allocation.myResource] = mutableListOf()
            }
            resourceAllocations[allocation.myResource]!!.add(allocation)
        }

        /**
         * This internal method is called from the Resource class, when the allocation is
         * released on the resource.
         *
         * @param allocation the allocation to be removed (deallocated) from the entity
         */
        internal fun deallocate(allocation: Allocation) {
            resourceAllocations[allocation.myResource]!!.remove(allocation)
            if (resourceAllocations[allocation.myResource]!!.isEmpty()) {
                resourceAllocations.remove(allocation.myResource)
            }
        }

        /**
         *  If an entity is using a conveyor (has requested and received cells) this returns
         *  the request. If null, then the entity should not be using a conveyor. This is
         *  set via the requestConveyor() suspending function to the request and to null when
         *  the entity exits the conveyor.
         */
        var conveyorRequest: ConveyorRequestIfc? = null
            private set

        /** The guided transporters the entity is aboard, from boarding (after loading) to alighting (after unloading). */
        internal val myAboard: MutableList<ksl.modeling.guidedpath.GuidedTransporter> = mutableListOf()

        /** The guided transporter whose journey the entity waits on, as the one the arrival will wake; null when none. */
        internal var myJourney: ksl.modeling.guidedpath.GuidedTransporter? = null

        /** The fleet transports the entity asked for, each from its request until the wait for it returns. */
        internal val myFleetTasks: MutableList<ksl.modeling.fleet.Dispatcher.TransportTask> = mutableListOf()

        /** The rides the entity asked for at stops, each from joining the line until the wait for it returns. */
        internal val myRides: MutableList<ksl.modeling.fleet.Stop.Ride> = mutableListOf()

        /** The request the entity waits on for an entry cell, until it is granted and becomes its conveyorRequest. */
        internal var myPendingConveyorRequest: Conveyor.ConveyorRequest? = null

        /**
         *  The helper of a transfer in progress, from before it starts until the request it made on the next
         *  conveyor becomes the entity's own: through it, the entity owns what the transfer asked for or holds.
         */
        internal var myTransferHelper: CTransferEntity? = null

        /**
         *  This function is used to define via a builder for a process for the entity.
         *
         *  Creates the coroutine and immediately suspends it.  To start executing
         *  the created coroutine use the methods for activating processes.
         *
         *  Note that a process defined by this function could be specified as
         *  the entity's default initial process. To use an EntityGenerator the entity
         *  must have a default initial process. There can only be 1 default process for an entity.
         *  Calling this function more than once with [isDefaultProcess] true will set the default
         *  process via the last called function. You can also set the default process directly
         *  via the `defaultProcess` property of the Entity.
         *
         *  @param processName the name of the process
         *  @param isDefaultProcess whether to set the process to the entity's default initial process. The default
         *  value is false. The process will not be used as the entity's default initial process.
         */
        protected fun process(
            processName: String? = null,
            isDefaultProcess: Boolean = false,
            block: suspend KSLProcessBuilder.() -> Unit
        ): KSLProcess {
            // if processName is null, a standard name for the coroutine based on the ID will be formed
            val coroutine = ProcessCoroutine(processName)
            // only add to the map if processName was not null, overwrite if name is the same.
            if (processName != null) {
                myProcesses[coroutine.name] = coroutine
            }
            if (isDefaultProcess) {
                defaultProcess = coroutine
            }
            coroutine.continuation = block.createCoroutineUnintercepted(receiver = coroutine, completion = coroutine)
            return coroutine
        }

        //TODO Consider requiring the name of the suspension to ensure that the resume matches it????
        // will need an internal resume for the 9 current uses of it that does not need the name
        // and an external facing one that requires the name

        /**
         *  If the entity is executing a process and the process is suspended, then
         *  the process is scheduled to resume at the specified simulation time. This schedules an event
         *  that eventually resumes the process.
         *
         *  @param timeUntilResumption the time until the resumption will occur. The default is 0.0
         *  @param priority the priority parameter can be used to provide an ordering to the
         *  scheduled resumption events, if multiple events are scheduled at the same time
         */
        fun resumeProcess(timeUntilResumption: Double = 0.0, priority: Int = RESUME_PRIORITY) {
            check(myWaitGroup == null) {
                "Entity ${name} (id = $id) is in a wait with a time limit, or for the first of several things " +
                    "(suspension name = ${myWaitGroup?.suspensionName}). Such a wait cannot be ended by resumeProcess(); " +
                    "end it through one of the things it waits for, or let its time limit run out. " +
                    "Check canResumeProcess before calling resumeProcess()."
            }
            check(currentSuspendType != SuspendType.DELAY) {
                "Entity ${name} (id = $id) is in a DELAY (suspension name = $currentSuspendName), which ends on its own; " +
                    "resumeProcess() cannot end it, at once or later. Use interruptDelay to end a delay early. " +
                    "Check canResumeProcess before calling resumeProcess()."
            }
            // while the replication's entities are terminated the resume is dropped (scheduleResumeProcess); at any
            // other time after the replication's events have ended, it is refused here, before anything is recorded
            check(!isRunEnded || model.isTerminatingEntities) {
                "Entity ${name} (id = $id) cannot be resumed: the replication's events have ended, and the entity " +
                    "is about to be terminated. Resume it before the end of the replication. " +
                    "Check canResumeProcess before calling resumeProcess()."
            }
            scheduleResumeProcess(
                timeUntilResumption = timeUntilResumption,
                priority = priority,
                source = ResumeSource.EXTERNAL,
                detail = "Entity.resumeProcess()"
            )
        }

        internal fun scheduleResumeProcess(
            timeUntilResumption: Double = 0.0,
            priority: Int = RESUME_PRIORITY,
            source: ResumeSource = ResumeSource.UNKNOWN_INTERNAL,
            detail: String? = null
        ) {
            // entity must be in a process and suspended. While the entities still waiting at the end of a
            // replication are terminated no event can happen: a wake-up asked for then (from a finally block or a
            // termination hook) is dropped, and the entity is terminated in its turn
            if (myCurrentProcess != null && !model.isTerminatingEntities) {
                val intent = ResumeIntent(
                    source = source,
                    detail = detail,
                    // which process this wakeup belongs to; ResumeAction drops it if the entity has
                    // moved on to a different one by the time the event fires
                    scheduledForProcessId = myCurrentProcess!!.id,
                    scheduledAtTime = time,
                    scheduledSuspendType = currentSuspendType,
                    scheduledSuspendName = currentSuspendName,
                    scheduledDelayEventId = myDelayEvent?.id,
                    scheduledDelayEventTime = myDelayEvent?.time
                )
                checkNoPendingResume("$source ($detail)")
                myPendingResume = intent
                val event = myResumeAction.schedule(timeUntilResumption, message = intent, priority = priority)
                logger.trace { "r = ${model.currentReplicationNumber} : $time > SCHEDULED : event_id = ${event.id} : resumeProcess(): entity_id = $id: scheduled resume action for time ${time + timeUntilResumption}, time to resumption: $timeUntilResumption : intent = $intent" }
            }
        }

        /**
         *  Refuses a second resume of the current suspension. A resume is an event, so a second one
         *  scheduled before the first has run would wake the entity from whatever it waits in next.
         */
        private fun checkNoPendingResume(newResume: String) {
            val pending = myPendingResume ?: return
            throw IllegalStateException(
                "r = ${model.currentReplicationNumber} : $time > entity ${name} (id = $id) already has a pending resume " +
                    "(source = ${pending.source}, ${pending.detail}, scheduled at time ${pending.scheduledAtTime}); " +
                    "a second resume, from $newResume, would wake the entity from whatever it waits in next. " +
                    "Check canResumeProcess before calling resumeProcess()."
            )
        }

        /**
         *  This function causes the process to immediately resume the captured continuation. An underlying state pattern
         *  enforces that the process coroutine can only be resumed if it has been suspended. This function
         *  allows the entity to immediately resume a suspended process with no simulated time delay. That is, no event is scheduled
         *  and processed to perform the resumption. This is in contrast with the Entity.resumeProcess() function, which
         *  forces (at least a 0.0) time delay and thus releases control back to the event loop to cause the process
         *  to be resumed.  An understanding of when a process should be resumed within an event loop is necessary
         *  to effectively use this function.  In some cases, resuming through the event loop will not provide
         *  the fine-grained control for the sequence of calls necessary. Thus, this method can be used internally
         *  when needed in those (rare) cases.
         */
        internal fun immediateResume() {
            // who calls this?
            // called from 1) HoldQueue.removeAndImmediateResume()
            // 2) private inner class ResumeAction : EventAction<Nothing>
            // what schedules the ResumeAction???: the resumeProcess() function, which is called many places
            // ResumeAction is the event based resumption, which must eventually directly resume the continuation
            //
            // Deliberately NOT given the staleness check that ResumeAction has: there is no
            // ResumeIntent here to compare against, and both queue-based callers remove the entity
            // from the queue immediately before calling, so a terminated entity cannot be selected.
            // Adding a liveness check here would silence genuine state-machine errors on the one
            // resume path that has no provenance. If a third caller is ever added, revisit this.
            // dropped while the entities are terminated at the end of a replication, as a scheduled resume is
            if (myCurrentProcess != null && !model.isTerminatingEntities) {
                // an immediate resume must not overtake one that is already scheduled
                checkNoPendingResume("an immediate resume")
//                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = $id: called IMMEDIATE resume" }
                myCurrentProcess!!.resumeContinuation()
//                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = $id: after the IMMEDIATE resume call" }
            }
        }

        /**
         *  If the entity is executing a process and the process is suspended, then
         *  the process routine is terminated. This causes the currently suspended
         *  process to exit, essentially with an error condition.  No further
         *  processing within the process will execute. The process ends (is terminated).
         *  All resources that the entity has allocated will be deallocated.  If the entity was
         *  waiting in a queue, the entity is removed from the queue and no statistics
         *  are collected on its queueing.  If the entity is experiencing a delay,
         *  then the event associated with the delay is cancelled.
         *
         *  Termination also releases the **entity**, not only the things it was entangled with. The
         *  entity stops being bound to the terminated process and is left in the process-ended state,
         *  exactly as it would be after a process completed normally. It may therefore be given a new
         *  process instance, and the natural place to do that is the handleTerminatedProcess()
         *  function or the afterTermination argument below, both of which run after the release.
         *
         *  The process instance itself remains one-shot: a terminated process cannot be activated
         *  again, for this entity or any other. Repeating the behavior means creating a new process
         *  instance for the entity.
         *
         *  If the entity has additional processes in
         *  its process sequence they are not automatically executed. If the user
         *  requires specific behavior to occur for the entity after termination, then
         *  the user should override the Entity's handleTerminatedProcess() function to
         *  supply specific logic.  Termination happens immediately, with no time delay.
         *
         *  Calling this function when the entity is not currently executing a process, or when its process is
         *  already being terminated, does nothing. At the end of a replication every entity still suspended is
         *  terminated this way, and a wake-up or activation its termination asks for is dropped.
         *
         *  @param afterTermination a function to invoke after the process is successfully terminated.
         *  The entity supplied to it has already been released and may be given a new process.
         */
        fun terminateProcess(afterTermination: ((entity: Entity) -> Unit)? = null) {
            // a process already terminated is still bound to its entity until its clean-up has finished: a
            // termination hook run by that clean-up may ask again, and there is nothing more to do
            if (myCurrentProcess != null && !myCurrentProcess!!.isTerminated) {
                myCurrentProcess!!.terminate(afterTermination)
            }
        }

        private inner class ResumeAction : EventAction<ResumeIntent>() {
            override fun action(event: KSLEvent<ResumeIntent>) {
                val intent = event.message
                // The process this resume was scheduled for may have ended in the interval. A
                // terminated process leaves no way to recall an event already on the calendar, and
                // the entity may since have been given a different process, which must not be
                // resumed by someone else's wakeup. The check is on process identity, not on state,
                // so a resume that is genuinely wrong for a live process still reaches the state
                // machine and still raises. Checked ahead of the DELAY guard below because that
                // guard reads currentSuspendType, which now describes whatever process is current --
                // a stale resume would otherwise be reported as a bogus DELAY violation.
                if (intent != null && myCurrentProcess?.id != intent.scheduledForProcessId) {
                    logger.warn { "r = ${model.currentReplicationNumber} : $time > STALE RESUME DROPPED : event_id = ${event.id} : entity_id = $id : scheduled for process_id = ${intent.scheduledForProcessId}, current process = ${myCurrentProcess?.name} (id = ${myCurrentProcess?.id}) : intent = $intent" }
                    return
                }
                if (currentSuspendType == SuspendType.DELAY && intent?.source?.mayResumeDelay != true) {
                    val message = "r = ${model.currentReplicationNumber} : $time > ResumeAction event_id = ${event.id} " +
                            "from source = ${intent?.source} attempted to resume a DELAY for entity_id = $id. " +
                            "intent = $intent : currentSuspendName = $currentSuspendName : " +
                            "delayEventId = ${myDelayEvent?.id}, delayEventTime = ${myDelayEvent?.time}, " +
                            "delayEventIsScheduled = ${myDelayEvent?.isScheduled}, delayEventCancel = ${myDelayEvent?.cancel}"
                    throw IllegalStateException(message)
                }
                logger.trace { "r = ${model.currentReplicationNumber} : $time > EVENT : *** EXECUTING ... : event_id = ${event.id} : entity_id = $id : ResumeAction : before immediateResume() : intent = $intent" }
                // this intent is being carried out, so it is no longer pending
                myPendingResume = null
                immediateResume()
                logger.trace { "r = ${model.currentReplicationNumber} : $time > EVENT : *** COMPLETED! : event_id = ${event.id} : entity_id = $id : ResumeAction : after immediateResume() : intent = $intent" }
            }
        }

        /**
         *  The timer of a wait with a time limit. It claims the wait only if the entity is still in the
         *  wait the timer was set for, so a timer left from a wait that has ended does nothing.
         */
        private inner class TimeoutAction : EventAction<WaitGroup>() {
            override fun action(event: KSLEvent<WaitGroup>) {
                val group = event.message ?: return
                if (myWaitGroup !== group) {
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > TIMEOUT IGNORED : event_id = ${event.id} : entity_id = $id : the wait it was set for has ended" }
                    return
                }
                logger.trace { "r = ${model.currentReplicationNumber} : $time > EVENT : TIMEOUT : event_id = ${event.id} : entity_id = $id : suspension name = ${group.suspensionName}" }
                group.claim(null, null, ResumeSource.TIMEOUT, RESUME_PRIORITY)
            }
        }

        /**
         *  Subclasses can override this method and provide logic for the supplied
         *  process that will be executed right before the process runs to is first suspension point.
         *  For example, this method could be used to make assignments to the entity before
         *  the entity starts running the process. By default, this method does nothing.
         *
         *  @param process  This is actually the pending process. The process that will run next but has not
         *  started running
         */
        protected open fun beforeRunningProcess(process: KSLProcess) {

        }

        /**
         *  Can be used by subclasses to perform some logic when (after) the
         *  current process is completed, but before deciding to execute
         *  the next process (if there is one). Called right before determineNextProcess()
         *
         *  By default, this method does nothing.
         *
         *  @param completedProcess  This is actually the process that just completed.
         */
        protected open fun afterRunningProcess(completedProcess: KSLProcess) {

        }

        /**
         *  If the useProcessSequence property is true, this method automatically uses
         *  the current processSequenceIterator. If the iterator has a next element it is
         *  returned, else null is returned. Subclasses may override this implementation
         *  to provide a more general approach to determining the next process to run.
         *  @param completedProcess the process just completed
         *  @return the next process to activate or null if none to activate
         */
        protected open fun determineNextProcess(completedProcess: KSLProcess): KSLProcess? {
            if (useProcessSequence) {
                if (processSequenceIterator.hasNext()) {
                    return processSequenceIterator.next()
                }
            }
            return null
        }

        /**
         *  This function is called if there are no more processes to run for the entity
         *  after successfully completing a process.  This method provides subclasses
         *  the ability to release any allocations or do clean up before the entity is
         *  passed to its EntityType for handling.  By default, this method does nothing.
         *  @param completedProcess the process just completed
         */
        protected open fun dispose(completedProcess: KSLProcess) {

        }

        /** This method is called from ProcessCoroutine to clean up the entity when
         *  the process has successfully completed (run through its last coroutine suspension point or returned).
         *
         *  Need to automatically dispose of entity at end of processes and check if it still has allocations.
         * It is an error to dispose of an entity that has allocations. Disposing an entity is not the same as ending a process.
         * An entity that has no more processes to execute cannot end its last process with allocations.
         */
        private fun afterSuccessfulProcessCompletion(completedProcess: KSLProcess) {
            logger.trace { "r = ${model.currentReplicationNumber} : $time > entity $id completed process = $completedProcess" }
            emitAnimation { AnimationEvent.ProcessCompleted(time, id, completedProcess.name) }
            // must clear the current process so next can be run if there is one
            myCurrentProcess = null
            // Both ways a process can end now leave the entity in the one state that means "ended,
            // may be scheduled again". A completed entity used to stay Active -- a state defined as
            // executing non-suspending code within its process, which it is not -- and re-activation
            // worked there only because Active happens to implement schedule(). Note there is no
            // this@Entity qualifier here and none is wanted: this function is declared on Entity, so
            // a bare state is already the entity's. The mirror-image line in
            // afterTerminatedProcessCompletion sits inside ProcessCoroutine and does need it.
            state.processEnded()
            afterRunningProcess(completedProcess)
            // do not permit blockages to carry over to another process, there can be no active blockages when the process completes
            if (hasActiveBlockages) {
                val msg = StringBuilder()
                msg.append("r = ${model.currentReplicationNumber} : $time > entity $id had 1 or more active blockages when ending process $completedProcess")
                msg.appendLine()
                msg.appendLine("You likely did not match a startBlockage(blockage) with a clearBlockage(blockage) call.")
                msg.appendLine(blockagesAsString())
                throw IllegalStateException(msg.toString())
            }
            val np = determineNextProcess(completedProcess)
            if (np != null) {
                previousProcess = completedProcess
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity $id to activate process = $np next" }
                activate(np)
            } else {
                // no next process to run, entity must not have any allocations
                dispose(completedProcess)
                if (hasAllocations) {
                    val msg = StringBuilder()
                    msg.append("r = ${model.currentReplicationNumber} : $time > entity $id had allocations when ending process $completedProcess")
                    msg.appendLine()
                    msg.append(allocationsAsString())
                    throw IllegalStateException(msg.toString())
                }
                // The same rule for guide-path space, and it has to be the same rule: space that is
                // never given back stays closed to traffic for the rest of the replication with
                // nothing holding it, which does not raise anywhere and shows up only as a guide
                // path that quietly stopped moving.
                if (usesZoneSpace) {
                    val msg = StringBuilder()
                    msg.append("r = ${model.currentReplicationNumber} : $time > entity $id held guide-path space when ending process $completedProcess")
                    msg.appendLine()
                    msg.appendLine("You likely did not match a seizeZones() with a releaseZones() call.")
                    msg.appendLine(zoneSpaceAsString())
                    throw IllegalStateException(msg.toString())
                }
                // A crossing needs no check of its own here, and the absence is deliberate.
                // Seizing and releasing guide-path space are two verbs a model can fail to pair;
                // crossing is one verb that steps on, walks and steps off, so completing a process
                // while still on a crossing is not something a model can express. The termination
                // path below is a different matter -- an unwound process never reaches its own
                // step-off -- and that one does clean up.
                // okay to dispose of the entity
                if (autoDispose) {
                    if (defersAutoDispose) {
                        logger.trace { "r = ${model.currentReplicationNumber} : $time > entity $id disposal waits" }
                        myDisposalDeferred = true
                    } else {
                        completeDisposal()
                    }
                }
            }
        }

        /**
         *  Subclasses of Entity can use this method to clean up after a process is terminated
         *  for the entity. By default, it does nothing.
         *
         *  The entity has already been released by the time this is called: it is no longer bound to
         *  the terminated process and is in the process-ended state. So this is the place to decide
         *  what the entity does next, including activating a new process instance on it — abandon
         *  the task that was terminated and start a recovery task, for example. The terminated
         *  process instance itself cannot be reused; create a new one.
         *
         *  It is also called for every entity still waiting when a replication ends, as the entities are
         *  terminated then. A process activated or a wake-up asked for at that time is dropped, since no event
         *  can happen; `isReplicationEnding` on the process model tells the two cases apart.
         *
         *  @param terminatedProcess the process that was terminated.
         */
        protected open fun handleTerminatedProcess(terminatedProcess: KSLProcess) {

        }

        internal fun resourceBecameInactiveWhileWaitingInQueueWithSeizeRequestInternal(
            requestQ: RequestQ,
            resource: Resource,
            request: Request
        ) {
            resourceBecameInactiveWhileWaitingInQueueWithSeizeRequest(requestQ, resource, request)
        }

        /**
         * Subclasses of entity can override this method to provide behavior if a request associated
         * with the entity has its requested resource become inactive while its request
         * was waiting in the request queue.  This is not a trivial thing to do since the entity
         * will be suspended after seizing a resource.  If the entity wants to stop waiting, then
         * the process will have to be terminated and the termination logic will need to handle
         * what to do after the termination.  However, if the entity can wait for a different
         * resource, it is possible to remove the request from its current queue and place
         * the request in a different queue that supports a different (active) resource.
         *
         * @param queue the queue holding the request
         * @param resource the involved resource that became inactive
         * @param request the involved request
         */
        protected open fun resourceBecameInactiveWhileWaitingInQueueWithSeizeRequest(
            queue: RequestQ, resource: Resource, request: Request
        ) {
        }

        /**
         *  True when [request] can be moved by [moveRequestToResource] now: it is this entity's, it is queued,
         *  the entity is suspended, and it has not already been given an allocation to take when it resumes.
         */
        protected fun canMoveRequestToResource(request: ResourceRequest): Boolean =
            request.entity == this && request.isQueued && isSuspended && request.passedAllocation == null

        /**
         *  A request, in a request queue, is there because it's entity is suspended. This function
         *  will remove the supplied request from the specified queue and place it in the queue
         *  associated with the specified resource. If the resource has units of capacity available to satisfy
         *  the request, and the resource's queue would choose this request next (as for a seize arriving now),
         *  then the entity is resumed to allow the units to be allocated. Otherwise the entity stays suspended
         *  within the resource's queue and will be processed as a normal request for the resource. A waiting
         *  preemptor moved here preempts at the new resource as one arriving there would, under the rule it was
         *  called with: a `preempt` that named no rule keeps the rule of the resource it called for.
         *
         *  The specified resource must not be associated with the request. The request must be queued and
         *  in the specified queue. The entity must currently be suspended and must be associated with
         *  the supplied request.  The request must be for a resource to be moved to a resource with a queue.
         *  A request that has been served, in the instant before its entity resumes to take the allocation, is no
         *  longer in its queue and cannot be moved: it has the units it waited for. Use [canMoveRequestToResource] to
         *  check.
         *
         *  @param request the request to move
         *  @param currentQueue the queue that the request is currently in
         *  @param resource the new resource that the request to be for
         *  @param resumePriority the priority of the resume if the request can be resumed
         *  @param waitStats indicated whether the removal of the request from its current queue will cause
         *  waiting time statistics to be collected for that queue. The default is false.
         */
        protected fun moveRequestToResource(
            request: ResourceRequest,
            currentQueue: RequestQ,
            resource: ResourceWithQ,
            resumePriority: Int,
            waitStats: Boolean = false
        ) {
            require(request.isQueued) { "The request must be queued to move it" }
            require(request.passedAllocation == null) {
                "The request ${request.id} of entity $name was already given its allocation of " +
                        "${request.resource.name}, to take when it resumes, so it cannot be moved. " +
                        "Check canMoveRequestToResource() first."
            }
            require(currentQueue == request.queue) { "The supplied queue is not the queue associated with the request that is moving" }
            require(request.entity == this) { "The request to move is not from this entity" }
            require(request.entity.isSuspended) { "The entity must be suspended" }
//            require(request.resource != null) { "Cannot move the request to ${resource.name} because the request is not for a resource" }
            require(request.resource != resource) { "The supplied resource ${resource.name} must not be associated with the request." }
            // a request the library has served has left its queue, so a queued one has no resume pending
            check(!request.resumePending) { "The queued request ${request.id} has a resume pending." }
            // what it was promised and what it asked for, so the units it leaves can be offered on after the move
            val withdrawn = request.promises.toMap()
            val oldTarget = request.resource
            currentQueue.remove(request, waitStats)
            // its promised units go on first, before anything here may promise them again
            currentQueue.handOnWithdrawn(withdrawn)
            val newQ = resource.myWaitingQ
            // the request asks for the new resource, and is announced, before it enters: the queue's listeners can run
            // model code
            request.myResource = resource
            emitRequestMoved(request, oldTarget, currentQueue, newQ)
            newQ.enqueue(request, request.priority)
            // a preempt that was waiting goes on waiting as one, for the new resource; the resource it left
            // drops it when it next plans
            request.waitingPreemptRule?.let { rule -> resource.waitAsPreemptor(request, rule) }
            val detail = "request_id=${request.id}, moved_to_resource=${resource.name}, amount=${request.amountRequested}"
            // served at once when a seize arriving now would be: the resource can allocate and the new queue would
            // choose this request next, by the resource's walk of claimants (`Resource.arrivalDecision`). A request
            // whose wait is held, claimed and not yet released, is never chosen (it is passed over), so it
            // only changes queues, and leaves with the rest of its wait. A waiting preempt is not served here; it waits
            // on as one, below.
            val canServe = request.waitingPreemptRule == null && request.registration?.isHeld != true &&
                    resource.arrivalDecision(request) is Resource.ArrivalDecision.Take
            if (canServe) {
                // the resource can allocate and the new queue would choose this request next: served now, as at a wake
                newQ.serve(request, resumePriority, ResumeSource.REQUEST_MOVED_TO_RESOURCE, detail)
            } else if (request.waitingPreemptRule != null) {
                // a preempt plans at its new resource as one arriving there would: it takes the units of holders it
                // outranks, or reserves them under FINISH, or goes on waiting. With free units and a rule, the offer
                // lets the rule choose among the waiting requests, and the preemptors plan first in it.
                if (resource.canAllocate(request.amountRequested) && newQ.requestSelectionRule != null) {
                    newQ.offerFreeUnitsUnderRule(resource, "request_moved_not_chosen_$detail")
                } else {
                    resource.preemptorMovedIn()
                }
            } else if (resource.canAllocate(request.amountRequested)) {
                newQ.offerFreeUnitsUnderRule(resource, "request_moved_not_chosen_$detail")
            }
            currentQueue.afterMovedAway(withdrawn, oldTarget, "request_moved_away_$detail")
        }

        /**
         *  A request, in a request queue, is there because it's entity is suspended. This function
         *  will remove the supplied request from the specified queue and place it in the queue
         *  associated with the specified resource pool. If the resource pool has units of capacity available to satisfy
         *  the request, then the entity is resumed to allow the units to be allocated. If the resource pool
         *  does not have sufficient units to satisfy the request, the entity stays suspended within the
         *  resource pool's queue and will be processed as a normal request for the resource pool.
         *
         *  The specified resource pool must not be associated with the request. The request must be queued and
         *  in the specified queue. The entity must currently be suspended and must be associated with
         *  the supplied request.  The request must be a request for a resource pool to move to another pool.
         *
         *  @param request the request to move
         *  @param currentQueue the queue that the request is currently in
         *  @param pool the new resource pool that the request to be for
         *  @param resourceSelectionRule the resource selection rule to use when checking if the request
         *  can be allocated units from its new pool
         *  @param resumePriority the priority of the resume if the request can be resumed
         *  @param waitStats indicated whether the removal of the request from its current queue will cause
         *  waiting time statistics to be collected for that queue. The default is false.
         */
        protected fun moveRequestToResourcePool(
            request: ResourcePoolRequest,
            currentQueue: RequestQ,
            pool: ResourcePoolWithQ,
            resourceSelectionRule: ResourceSelectionRuleIfc,
            resumePriority: Int,
            waitStats: Boolean = false
        ) {
            require(request.isQueued) { "The request must be queued to move it" }
            require(currentQueue == request.queue) { "The supplied queue is not the queue associated with the request that is moving" }
            require(request.entity == this) { "The request to move is not from this entity" }
            require(request.entity.isSuspended) { "The entity must be suspended" }
//            require(request.myResourcePool != null) { "Cannot move the request to ${pool.name} because the request is not for a resource pool" }
            require(request.myResourcePool != pool) { "The supplied resource pool ${pool.name} must not be associated with the request." }
            // a request the library has served has left its queue, so a queued one has no resume pending
            check(!request.resumePending) { "The queued request ${request.id} has a resume pending." }
            // what it was promised and what it asked for, so the units it leaves can be offered on after the move
            val withdrawn = request.promises.toMap()
            val oldTarget = request.resource
            currentQueue.remove(request, waitStats)
            // its promised units go on first, before anything here may promise them again
            currentQueue.handOnWithdrawn(withdrawn)
            val newQ = pool.myWaitingQ
            // the request asks for the new pool, under the rule given for the move, which chooses its members now and
            // when it is served later; it is announced before it enters, as the queue's listeners can run model code
            request.myResourcePool = pool
            request.selectionRule = resourceSelectionRule
            emitRequestMoved(request, oldTarget, currentQueue, newQ)
            newQ.enqueue(request, request.priority)
            val detail = "request_id=${request.id}, moved_to_resource_pool=${pool.name}, amount=${request.amountRequested}"
            // served at once when a pool seize arriving now would be: the pool can allocate and the new queue would
            // choose this request next
            val canAllocate = pool.canAllocate(resourceSelectionRule, request.amountRequested)
            // a request whose wait is held is never chosen, so it only changes queues (see moveRequestToResource)
            val canServe = canAllocate && newQ.nextRequestForResource(pool) === request
            if (canServe) {
                // served now, as at a wake
                newQ.serve(request, resumePriority, ResumeSource.REQUEST_MOVED_TO_RESOURCE_POOL, detail)
            } else if (canAllocate) {
                newQ.offerFreeUnitsUnderRule(pool, "request_moved_not_chosen_$detail")
            }
            currentQueue.afterMovedAway(withdrawn, oldTarget, "request_moved_away_$detail")
        }

        /**
         *  A request, in a request queue, is there because it's entity is suspended. This function
         *  will remove the supplied request from the specified queue and place it in the queue
         *  associated with the specified movable resource pool. If the movable resource pool has a unit of capacity available to satisfy
         *  the request, then the entity is resumed to allow the unit to be allocated. If the movable resource pool
         *  does not have a unit to satisfy the request, the entity stays suspended within the
         *  movable resource pool's queue and will be processed as a normal request for the movable resource pool.
         *
         *  The specified movable resource pool must not be associated with the request. The request must be queued and
         *  in the specified queue. The entity must currently be suspended and must be associated with
         *  the supplied request.  The request must be a request for a movable resource pool to move to another movable resource pool.
         *
         *  @param request the request to move
         *  @param currentQueue the queue that the request is currently in
         *  @param pool the new resource pool that the request to be for
         *  @param resourceSelectionRule the resource selection rule to use when checking if the request
         *  can be allocated from its new pool
         *  @param resumePriority the priority of the resume if the request can be resumed
         *  @param waitStats indicated whether the removal of the request from its current queue will cause
         *  waiting time statistics to be collected for that queue. The default is false.
         */
        protected fun moveRequestToMovableResourcePool(
            request: MovableResourcePoolRequest,
            currentQueue: RequestQ,
            pool: MovableResourcePoolWithQ,
            resourceSelectionRule: MovableResourceSelectionRuleIfc,
            resumePriority: Int,
            waitStats: Boolean = false
        ) {
            require(request.isQueued) { "The request must be queued to move it" }
            require(currentQueue == request.queue) { "The supplied queue is not the queue associated with the request that is moving" }
            require(request.entity == this) { "The request to move is not from this entity" }
            require(request.entity.isSuspended) { "The entity must be suspended" }
 //           require(request.myMovableResourcePool != null) { "Cannot move the request to ${pool.name} because the request is not for a movable resource pool" }
            require(request.myMovableResourcePool != pool) { "The supplied movable resource pool ${pool.name} must not be associated with the request." }
            // a request the library has served has left its queue, so a queued one has no resume pending
            check(!request.resumePending) { "The queued request ${request.id} has a resume pending." }
            // what it was promised and what it asked for, so the units it leaves can be offered on after the move
            val withdrawn = request.promises.toMap()
            val oldTarget = request.resource
            currentQueue.remove(request, waitStats)
            // its promised units go on first, before anything here may promise them again
            currentQueue.handOnWithdrawn(withdrawn)
            val newQ = pool.myWaitingQ
            // the request asks for the new pool, under the rule given for the move, which chooses its member now and
            // when it is served later; it is announced before it enters, as the queue's listeners can run model code
            request.myMovableResourcePool = pool
            request.selectionRule = resourceSelectionRule
            emitRequestMoved(request, oldTarget, currentQueue, newQ)
            newQ.enqueue(request, request.priority)
            val detail = "request_id=${request.id}, moved_to_movable_resource_pool=${pool.name}, amount=${request.amountRequested}"
            // served at once when a movable pool seize arriving now would be: the pool can allocate and the new queue
            // would choose this request next
            val canAllocate = pool.canAllocate(resourceSelectionRule)
            // a request whose wait is held is never chosen, so it only changes queues (see moveRequestToResource)
            val canServe = canAllocate && newQ.nextRequestForResource(pool) === request
            if (canServe) {
                // served now, as at a wake
                newQ.serve(request, resumePriority, ResumeSource.REQUEST_MOVED_TO_MOVABLE_POOL, detail)
            } else if (canAllocate) {
                newQ.offerFreeUnitsUnderRule(pool, "request_moved_not_chosen_$detail")
            }
            currentQueue.afterMovedAway(withdrawn, oldTarget, "request_moved_away_$detail")
        }

        /**
         * Subclasses of entity can override this method to provide behavior if a request associated
         * with the entity has its requested resource become inactive while its request
         * was waiting in the request queue.  This is not a trivial thing to do since the entity
         * will be suspended after seizing a resource.  If the entity wants to stop waiting, then
         * the process will have to be terminated and the termination logic will need to handle
         * what to do after the termination.  However, if the entity can wait for a different
         * resource, it is possible to remove the request from its current queue and place
         * the request in a different queue that supports a different (active) resource.
         *
         * @param queue the queue holding the request
         * @param resource the involved resource
         * @param request the involved request
         */
        protected open fun resourceBecameInactiveWhileWaitingInQueueWithSeizeRequest(
            queue: RequestQ, resource: MovableResource, request: Request
        ) {
        }

        /**
         *  A state pattern implementation to ensure that the entity only transitions to
         *  valid states from its current state.
         */
        private abstract inner class EntityState(val name: String) {
            open fun create() {
                errorMessage("create the entity")
            }

            open fun activate() {
                errorMessage("activate the entity")
            }

            open fun schedule() {
                errorMessage("schedule the entity")
            }

            open fun waitForSignal() {
                errorMessage("wait for signal for the entity")
            }

            open fun holdInQueue() {
                errorMessage("hold in queue for the entity")
            }

            open fun waitForResource() {
                errorMessage("wait for resource for the entity")
            }

            open fun waitForBatch() {
                errorMessage("wait for resource for the entity")
            }

            open fun waitForConveyor() {
                errorMessage("wait for resource for the entity")
            }

            open fun processEnded() {
                errorMessage("end process of the entity")
            }

            open fun blockedSending() {
                errorMessage("block sending the entity")
            }

            open fun blockedReceiving() {
                errorMessage("block receiving the entity")
            }

            open fun waitForProcess() {
                errorMessage("wait for process for the entity")
            }

            open fun blockUntilCompletion() {
                errorMessage("block until the process is completed")
            }

            open fun waitForFirst() {
                errorMessage("wait for the first of several things for the entity")
            }

            private fun errorMessage(message: String) {
                val sb = StringBuilder()
                sb.appendLine()
                sb.append("Tried to $message ")
                sb.append(name)
                sb.append(" from an illegal state: ")
                sb.append(state.toString())
                sb.appendLine()
                sb.append(this@Entity.toString())
                throw IllegalStateException(sb.toString())
            }

            override fun toString(): String {
                return name
            }
        }

        private inner class CreatedState : EntityState("Created") {

            override fun schedule() {
                state = myScheduledState
            }
        }

        private inner class ProcessEndedState : EntityState("ProcessEnded") {

            override fun schedule() {
                state = myScheduledState
            }
        }

        private inner class Active : EntityState("Active") {

            override fun schedule() {
                state = myScheduledState
            }

            override fun waitForSignal() {
                state = myWaitingForSignalState
            }

            override fun holdInQueue() {
                state = myInHoldQueueState
            }

            override fun waitForResource() {
                state = myWaitingForResourceState
            }

            override fun waitForBatch() {
                state = myWaitingForBatchState
            }

            override fun waitForConveyor() {
                state = myWaitingForConveyorState
            }

            override fun processEnded() {
                state = myProcessEndedState
            }

            override fun blockedSending() {
                state = myBlockedSendingState
            }

            override fun blockedReceiving() {
                state = myBlockedReceivingState
            }

            override fun waitForProcess() {
                state = myWaitForProcessState
            }

            override fun blockUntilCompletion() {
                state = myBlockedUntilCompletion
            }

            override fun waitForFirst() {
                state = myWaitingForFirstState
            }
        }

        // Every suspended state accepts processEnded(): a process can end while the entity is
        // suspended, because terminating it unwinds the coroutine from its suspension point. The
        // entity must then be left in a state that will accept schedule() again. The base
        // EntityState.processEnded() still raises, so a suspension kind that leaves the entity
        // somewhere unexpected fails a test rather than transitioning silently.
        private inner class Scheduled : EntityState("Scheduled") {
            override fun activate() {
                state = myActiveState
            }

            override fun processEnded() {
                state = myProcessEndedState
            }
        }

        private inner class WaitingForSignal : EntityState("WaitingForSignal") {
            override fun activate() {
                state = myActiveState
            }

            override fun processEnded() {
                state = myProcessEndedState
            }
        }

        private inner class InHoldQueue : EntityState("InHoldQueue") {
            override fun activate() {
                state = myActiveState
            }

            override fun processEnded() {
                state = myProcessEndedState
            }
        }

        private inner class WaitingForResource : EntityState("WaitingForResource") {
            override fun activate() {
                state = myActiveState
            }

            override fun processEnded() {
                state = myProcessEndedState
            }
        }

        private inner class WaitingForBatch : EntityState("WaitingForBatch") {
            override fun activate() {
                state = myActiveState
            }

            override fun processEnded() {
                state = myProcessEndedState
            }
        }

        // Unreachable: waitForConveyor() has no call sites anywhere. requestConveyor, rideConveyor
        // and exit suspend through hold(), so a conveyor-suspended entity is InHoldQueue. Kept for
        // uniformity with the other suspended states.
        private inner class WaitingForConveyor : EntityState("WaitingForConveyor") {
            override fun activate() {
                state = myActiveState
            }

            override fun processEnded() {
                state = myProcessEndedState
            }
        }

        private inner class BlockedSending : EntityState("BlockedSending") {
            override fun activate() {
                state = myActiveState
            }

            override fun processEnded() {
                state = myProcessEndedState
            }
        }

        private inner class BlockedReceiving : EntityState("BlockedReceiving") {
            override fun activate() {
                state = myActiveState
            }

            override fun processEnded() {
                state = myProcessEndedState
            }
        }

        private inner class WaitForProcess : EntityState("WaitForProcess") {
            override fun activate() {
                state = myActiveState
            }

            override fun processEnded() {
                state = myProcessEndedState
            }
        }

        private inner class BlockedUntilCompletion : EntityState("BlockedUntilCompletion") {
            override fun activate() {
                state = myActiveState
            }

            override fun processEnded() {
                state = myProcessEndedState
            }
        }

        private inner class WaitingForFirst : EntityState("WaitingForFirst") {
            override fun activate() {
                state = myActiveState
            }

            override fun processEnded() {
                state = myProcessEndedState
            }
        }

        /**
         *  The main implementation of the coroutine magic.
         */
        internal inner class ProcessCoroutine(processName: String? = null) : KSLProcessBuilder, KSLProcess,
            Continuation<Unit> {
            override val id = (++processCounter)
            override val name: String = processName ?: ("PROCESS_$id")
            internal var continuation: Continuation<Unit>? = null //set with suspending function
            override val context: CoroutineContext get() = EmptyCoroutineContext

            internal var callingProcess: ProcessCoroutine? = null  // for normal waitFor
            internal var calledProcess: ProcessCoroutine? = null

            // can be used internally to control the priority of resuming after a suspension
            internal var resumptionPriority: Int = RESUME_PRIORITY

            // need a set to hold processes that are blocked waiting on the completion of this process
            private var blockedUntilCompletionListeners: MutableSet<ProcessCoroutine>? = null

            // need a set to hold the processes that this process might be blocking until they complete
            private var blockingUntilCompletedSet: MutableSet<ProcessCoroutine>? = null

            override var isActivated: Boolean = false
                private set
            private val created = Created()
            private val suspended = Suspended()
            private val terminated = Terminated()
            private val completed = Completed()
            private val running = Running()
            private var state: ProcessState = created
            override val currentStateName: String
                get() = state.processStateName
            override val isCreated: Boolean
                get() = state == created
            override val isSuspended: Boolean
                get() = state == suspended
            override val isTerminated: Boolean
                get() = state == terminated
            override val isCompleted: Boolean
                get() = state == completed
            override val isRunning: Boolean
                get() = state == running

            override val entity: Entity = this@Entity // to facilitate which entity is in the process routine

            override var processStartTime: Double = Double.NaN
                private set

            override var processCompletionTime: Double = Double.NaN
                private set

            private val delayAction = DelayAction()

            /** Schedules the end of this process's current delay, after a freeze, for [duration] at [priority]. */
            internal fun scheduleDelayEnd(duration: Double, priority: Int, name: String): KSLEvent<Nothing> =
                delayAction.schedule(duration, priority = priority, name = name)

            // True while the delay below is the internal delay of a move(): used to
            // suppress DelayStarted/DelayEnded so a move emits MoveStarted/MoveCompleted
            // (the spatial event the renderer interpolates) rather than a bare delay.
            internal var inMoveDelay: Boolean = false

            // True while a hold() below is an internal hold of a conveyor request/ride/exit:
            // used to suppress HoldEntered/HoldReleased so the conveyor emits its own events
            // rather than the internal hold on a conveyor hold queue.
            private var inConveyorHold: Boolean = false

            /** The spatial element this process is moving, from the start of the move to its arrival. */
            private var myMovedElement: SpatialElementIfc? = null

            // True while the delay below is the internal 0.0-time delay of yield() (used only to
            // order seize/yield resumptions in the event calendar): suppress its DelayStarted/
            // DelayEnded so this purely internal ordering step never surfaces as a modeler-visible
            // delay (e.g. an auto-placed storage or noise in the suspension-name harvest).
            internal var inYieldDelay: Boolean = false

            /**
             *  Used to invoke activation of a process
             */
            private val myActivationAction: ActivateAction = ActivateAction()

            /**
             *  Activates the process. Causes the process to be scheduled to start at the present time or some time
             *  into the future. This schedules an event.
             *
             *  @param timeUntilActivation the time into the future at which the process should be activated (started) for
             *  the supplied entity
             *  @param priority used to indicate priority of activation if there are activations at the same time.
             *  Lower priority goes first.
             *  @return KSLEvent the event used to schedule the activation
             *  @throws IllegalStateException if this process has already completed or been terminated. A
             *  KSLProcess is one-shot; repeating behavior requires a new process instance.
             */
            internal fun activate(
                timeUntilActivation: Double = 0.0,
                priority: Int = KSLEvent.DEFAULT_PRIORITY
            ): KSLEvent<KSLProcess> {
                // A KSLProcess is one-shot. Checked here, ahead of the pending/current checks, because
                // neither of those reports the actual cause. A terminated process leaves myCurrentProcess
                // set (it is cleared only on successful completion), so re-activating one reports "already
                // running a process" about a process that is not running. A completed process passes both
                // checks and instead fails later, inside the activation event, from the coroutine state
                // machine ("Tried to start process ... from an illegal state: Completed") -- detached from
                // the activate() call that caused it. Both are the same modeling error, and both now fail
                // here, at the call site, naming the remedy.
                check(!isCompleted && !isTerminated) {
                    "The process '$name' cannot be activated for entity_id = ${entity.id} because it has already " +
                        "${if (isCompleted) "completed" else "been terminated"}. A KSLProcess is one-shot: to repeat " +
                        "the behavior, create a new process instance and activate that. A process held in a property " +
                        "built once (e.g. a field of the model) cannot be re-activated in a later replication."
                }
                check(!hasPendingProcess) { "The $this process cannot be activated for the entity because the entity already has a pending process: ${pendingProcess?.name}" }
                // hasCurrentProcess gets set to false (currentProcess get set to null) in afterSuccessfulProcessCompletion()
                check(!hasCurrentProcess) {
                    val cp = currentProcess
                    if (cp != null && (cp.isTerminated || cp.isCompleted)) {
                        // The entity is bound to a process that is no longer running. Only successful
                        // completion clears that binding, so this is reachable after a termination.
                        "The process '$name' cannot be activated for entity_id = ${entity.id} because the entity's " +
                            "process '${cp.name}' has ${if (cp.isTerminated) "been terminated" else "completed"} and " +
                            "the entity is still bound to it. Activate the new process on a new entity."
                    } else {
                        "The $this process cannot be activated for the entity because the entity is already running a process: ${cp?.name}"
                    }
                }
                if (model.isTerminatingEntities) {
                    // asked for while the replication's entities are terminated at its end: no event can happen,
                    // so the activation is dropped and the entity is left as it was
                    return executive.unscheduledEvent(this@ProcessModel, myActivationAction, timeUntilActivation, this, priority)
                }
                myPendingProcess = this
                entity.state.schedule()
                //logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} scheduling process $this to start at time ${time + timeUntilActivation}" }
                val evt = myActivationAction.schedule(timeUntilActivation, this, priority)
                myActivationEvent = evt
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} scheduling process $this to start at time ${time + timeUntilActivation} : Event : event_id = ${evt.id}" }
                return evt
            }

            private inner class ActivateAction : EventAction<KSLProcess>() {
                override fun action(event: KSLEvent<KSLProcess>) {
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > EVENT : *** EXECUTING ... : event_id = ${event.id} : ActivateAction : entity_id = ${entity.id}" }
                    beforeRunningProcess(myPendingProcess!!)
                    activateProcess()
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > EVENT : *** COMPLETED! : event_id = ${event.id} : ActivateAction : entity_id = ${entity.id}" }
                }
            }

            /**
             * This method is called when the entity's current process is activated for the
             * first time.
             */
            private fun activateProcess() {
                myActivationEvent = null
                myPendingProcess = null
                myPendingResume = null
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} activating and running process, ($this)" }
                entity.state.activate()// was scheduled, now entity is active for running
                emitAnimation { AnimationEvent.ProcessActivated(time, entity.id, name) }
                start() // starts the coroutine from the created state
            }

            /**
             *  Must be called only when coroutine is in its created state. Causes the coroutine to
             *  resume its continuation and run until its first suspension point.
             */
            private fun start() {
                // The coroutine is told to resume its continuation. Thus, it runs until its first suspension point.
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} : has been told to start : process, ($this)" }
                state.start() // this is the coroutine state, can only start process (coroutine) from the created state
            }

            /**
             *  This causes the process to immediately resume the captured continuation. A state pattern
             *  enforces that the process coroutine can only be resumed if it has been suspended. This process
             *  routine is immediately resumed with no simulated time delay. That is, no event is scheduled
             *  and processed to perform the resumption. This is in contrast with the Entity.resumeProcess() function, which
             *  forces (at least a 0.0) time delay and thus release back to the event loop to cause the process
             *  to be resumed.
             */
            internal fun resumeContinuation() {
                state.resume()
            }

            /**
             * @param afterTermination a function to invoke after the process is successfully terminated
             */
            internal fun terminate(afterTermination: ((entity: Entity) -> Unit)? = null) {
                state.terminate(afterTermination)
            }

            /** The event that will start this process, while it is scheduled and has not started. */
            private var myActivationEvent: KSLEvent<KSLProcess>? = null

            /**
             *  Cancels the scheduled start of this process, which has not started: it stays created, and its
             *  entity is left with no process, as at the end of one. Used when the process that called it ends
             *  before it starts.
             */
            internal fun cancelActivation() {
                val event = myActivationEvent ?: return
                event.cancel = true
                myActivationEvent = null
                if (myPendingProcess === this) myPendingProcess = null
                entity.state.processEnded()
            }

            @Deprecated(
                "The general suspend function is error prone and may be replaced with other constructs in future releases",
                level = DeprecationLevel.WARNING
            )
            override suspend fun suspend(suspensionName: String?) {
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.SUSPEND
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} suspended process, ($this) for suspension named: $currentSuspendName" }
                //  suspensionObserver.attach(entity)
                suspend()
                //  suspensionObserver.detach(entity)
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} suspended process, ($this) resumed from suspension named: $currentSuspendName" }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
            }

            override suspend fun suspendFor(suspension: Suspension) {
                currentSuspendName = suspension.name
                currentSuspendType = SuspendType.SUSPEND
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} suspended process, ($this) for suspension named: $currentSuspendName" }
                suspension.suspending(this@Entity)
                try {
                    suspend()
                } finally {
                    // Abnormal exit only. Suspension.resume() nulls suspendedEntity synchronously
                    // when it schedules the resume, so this is a no-op on the normal path. It
                    // deliberately does not set isResumed: a wait ended by termination is not a
                    // completed one, and leaving that flag false lets a recovery process pass the
                    // same Suspension through suspendFor again.
                    suspension.abandon()
                }
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} suspended process, ($this) resumed from suspension named: $currentSuspendName" }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
            }

            private fun requireTimeout(timeout: Double) {
                require(!timeout.isNaN() && timeout >= 0.0) {
                    "The timeout of a wait must be zero or more (or infinite, for no time limit); it was $timeout."
                }
            }

            override suspend fun suspendForOrTimeout(
                suspension: Suspension,
                timeout: Double,
                timeoutPriority: Int
            ): WaitResult<Unit> {
                requireTimeout(timeout)
                currentSuspendName = suspension.name
                currentSuspendType = SuspendType.SUSPEND
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} suspended process, ($this) for suspension named: $currentSuspendName, with timeout $timeout" }
                suspension.suspending(this@Entity)
                val group = WaitGroup(this@Entity, id, emptyList(), time, suspension.name)
                group.timeoutPriority = timeoutPriority
                group.suspension = suspension
                suspension.myTimedGroup = group
                // on termination, as suspendFor, the suspension is abandoned, not resumed
                suspendInWait(group, timeout, afterWait = null) { suspension.abandon() }
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} suspended process, ($this) resumed from suspension named: $currentSuspendName, timed out = ${group.timedOut}" }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
                val waited = time - group.startTime
                return if (group.timedOut) WaitResult.TimedOut(waited) else WaitResult.Satisfied(Unit, waited)
            }

            override suspend fun waitForFirst(
                vararg triggers: WaitTrigger<*>,
                timeout: Double,
                timeoutPriority: Int,
                suspensionName: String?
            ): WaitForFirstResult {
                return waitForFirst(triggers.asList(), timeout, timeoutPriority, suspensionName)
            }

            override suspend fun waitForFirst(
                triggers: List<WaitTrigger<*>>,
                timeout: Double,
                timeoutPriority: Int,
                suspensionName: String?
            ): WaitForFirstResult {
                // The checks come before the yield, so a wrong call fails where it is made.
                require(triggers.isNotEmpty()) { "waitForFirst needs at least one trigger." }
                for (i in triggers.indices) {
                    for (j in 0 until i) {
                        require(triggers[i] !== triggers[j]) {
                            "The trigger ${triggers[i]} was passed to waitForFirst more than once (positions $j and $i)."
                        }
                    }
                }
                require(triggers.count { it is SignalTrigger } <= 1) {
                    "A wait may include at most one signal trigger, because an entity can wait in only one queue; " +
                        "it was given ${triggers.count { it is SignalTrigger }}."
                }
                requireTimeout(timeout)
                for (trigger in triggers) trigger.validate(this@Entity)
                val yieldAt = triggers.mapNotNull { it.yieldPriority }.minOrNull()
                if (yieldAt != null) {
                    yield(yieldAt, "yield before waitForFirst: $suspensionName")
                    // other events of this instant run during the yield, and may release an allocation checked above
                    for (trigger in triggers) trigger.validate(this@Entity)
                }
                // Fast path: a trigger that can fire at once, in argument order, ends the wait without suspending.
                for (trigger in triggers) {
                    if (trigger.decidesWhenQueued) break
                    if (trigger.canFireNow(this@Entity)) {
                        val value = trigger.fireNow(this, suspensionName)
                        logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} waitForFirst ended at once by $trigger, ($this)" }
                        return WaitForFirstResult(triggers.toList(), trigger, value, 0.0)
                    }
                }
                val group = WaitGroup(this@Entity, id, triggers.toList(), time, suspensionName)
                group.deadline = time + timeout
                group.timeoutPriority = timeoutPriority
                // In argument order. A trigger decided only once it is queued registers first, and claims the wait
                // if it can. A trigger after it that can fire at once then wins at once, only the queued requests
                // before it losing: some triggers only add a waiter when they register and would not notice they
                // are ready. The triggers before the first queued one could not fire (the fast path above). The
                // rest register last, in argument order.
                val registered = mutableSetOf<WaitTrigger<*>>()
                try {
                    for (trigger in triggers) {
                        if (trigger.decidesWhenQueued) {
                            trigger.register(group)
                            registered.add(trigger)
                            if (group.claimed) break
                        } else if (registered.isNotEmpty() && trigger.canFireNow(this@Entity)) {
                            // the wait is closed while it fires, so that nothing its firing sets off can claim it
                            // for a queued trigger it beat, and the queued requests are let go only afterwards
                            val value = group.claimAround(ResumeSource.UNKNOWN_INTERNAL, RESUME_PRIORITY) {
                                trigger.fireNow(this, suspensionName)
                            }
                            logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} waitForFirst ended at once by $trigger, ($this)" }
                            return WaitForFirstResult(triggers.toList(), trigger, value, 0.0)
                        }
                    }
                    if (!group.claimed) {
                        for (trigger in triggers) {
                            if (trigger in registered) continue
                            trigger.register(group)
                            if (group.claimed) break
                        }
                    }
                } catch (e: Throwable) {
                    // a registration that fails leaves none of the wait behind: the ones made are withdrawn,
                    // recording nothing, the wait is closed so nothing can claim it, and the requests behind the
                    // withdrawn ones are looked at again, once per source, as at a termination
                    group.closeOnTermination()
                    for (registration in group.registrations.toList()) registration.releaseOnTermination()
                    group.registrations.filter { it.deferredNotificationSource != null }
                        .distinctBy { it.deferredNotificationSource }
                        .forEach { it.notifyDeferred() }
                    throw e
                }
                try {
                    if (!group.claimed) {
                        currentSuspendName = suspensionName
                        // several triggers wait for the first; one takes the suspend type of its untimed form
                        currentSuspendType = if (triggers.size > 1) SuspendType.WAIT_FOR_FIRST else triggers[0].aloneState.suspendType
                        logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} waitForFirst of ${triggers.size} trigger(s), timeout $timeout, ($this)" }
                        // the wait stays current until the winner has produced its value, below
                        suspendInWait(group, timeout, afterWait = group)
                    } else {
                        group.resumedNormally = true
                    }
                    val winner = group.winner
                    var value = group.value
                    val registration = group.winnerRegistration
                    if (registration != null) {
                        value = (with(registration) { afterWinningResume() } as AfterResume.Value).value
                    }
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} waitForFirst ended by ${winner ?: "timeout"}, ($this)" }
                    currentSuspendName = null
                    currentSuspendType = SuspendType.NONE
                    return WaitForFirstResult(group.triggers, winner, value, time - group.startTime)
                } finally {
                    myWaitGroup = null
                }
            }

            override fun startBlockage(blockage: Blockage) {
                blockage.start(this, entity)
            }

            override fun clearBlockage(blockage: Blockage, priority: Int) {
                blockage.end(this, entity, priority)
            }

            override suspend fun waitFor(
                blockage: Blockage,
                queue: Queue<Entity>?,
                yieldBeforeWaiting: Boolean,
                yieldPriority: Int,
                suspensionName: String?
            ) {
                if (yieldBeforeWaiting) {
                    yield(yieldPriority)
                }
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.BLOCK_UNTIL_COMPLETION
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} blocking for ${blockage.name} in process, ($this)" }
                queue?.enqueue(this@Entity)
                if (blockage.isActive) {
                    blockage.addBlockedEntity(this@Entity)
                    entity.state.blockUntilCompletion()
                    try {
                        suspend()
                        entity.state.activate()
                    } finally {
                        // Abnormal exit only. Blockage.end() resumes every entity in its blocked list
                        // and relies on each one removing itself after resuming, which a terminated
                        // entity never does -- so the blockage would keep trying to resume a dead
                        // process every time it is cleared. entity.state.activate() stays inside the
                        // try so termination skips it: the entity must remain in
                        // BlockedUntilCompletion for the termination cleanup to see it.
                        blockage.removeBlockedEntity(this@Entity)
                    }
                }
                // statistic-bearing, and left outside the try on purpose: the entity's own queue
                // membership is already undone by afterTerminatedProcessCompletion's isQueued branch
                queue?.remove(this@Entity)
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} unblocked from ${blockage.name} in process, ($this)" }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
            }

            /**
             *  The critical method. This method uses suspendCoroutineUninterceptedOrReturn() to capture
             *  the continuation for future resumption. Places the state of the process into the suspended state.
             */
            private suspend fun suspend() {
                //logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id}: suspension name = $currentSuspendName: suspending process, ($this) ..." }
                state.suspend()
                logger.trace { "r = ${model.currentReplicationNumber} : $time > ProcessCoroutine.suspend(): entity_id = ${entity.id}: *** COROUTINE SUSPEND ***: process = (${this@ProcessCoroutine})" }
                logger.trace { "r = ${model.currentReplicationNumber} : $time > ProcessCoroutine.suspend(): entity_id = ${entity.id}: suspension name = $currentSuspendName: suspending..." }
                return suspendCoroutineUninterceptedOrReturn<Unit> { cont ->
                    continuation = cont
                    COROUTINE_SUSPENDED
                }
            }

            override suspend fun waitFor(
                process: KSLProcess,
                timeUntilActivation: Double,
                priority: Int,
                suspensionName: String?
            ) {
                require(currentProcess != process) { "The process ${process.name} is the same as the current process! " }
                require(process.isCreated) { "The supplied process ${process.name} must be in the created state. It's state was: ${process.currentStateName}" }
                val p = process as ProcessCoroutine
                require(p.callingProcess == null) { "The process to wait on already has a calling process" }
                p.callingProcess = this
                calledProcess = p
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.WAIT_FOR_PROCESS
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} waiting for ${process.name} in process, ($this)" }
                p.activate(timeUntilActivation, priority)
                entity.state.waitForProcess()
                emitAnimation { AnimationEvent.WaitingForProcess(time, entity.id, process.name) }
                suspend()
                calledProcess = null
                entity.state.activate()
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} ended wait for ${process.name} in process, ($this)" }
                emitAnimation { AnimationEvent.WaitForProcessCompleted(time, entity.id, process.name) }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
            }

            override suspend fun waitFor(
                signal: Signal,
                waitPriority: Int,
                waitStats: Boolean,
                suspensionName: String?
            ) {
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.WAIT_FOR_SIGNAL
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} waiting for ${signal.name} in process, ($this)" }
                entity.state.waitForSignal()
                signal.hold(entity, waitPriority)
                emitAnimation { AnimationEvent.WaitingForSignal(time, entity.id, signal.name) }
                suspend()
                signal.release(entity, waitStats)
                entity.state.activate()
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} released from ${signal.name} in process, ($this)" }
                emitAnimation { AnimationEvent.SignalReceived(time, entity.id, signal.name) }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
            }

            private fun attachBlockingCompletionListener(listener: KSLProcess) {
                if (blockedUntilCompletionListeners == null) {
                    blockedUntilCompletionListeners = mutableSetOf()
                }
                blockedUntilCompletionListeners!!.add(listener as ProcessCoroutine)
            }

            private fun detachBlockingCompletionListener(listener: KSLProcess) {
                blockedUntilCompletionListeners?.remove(listener)
            }

            override suspend fun blockUntilAllCompleted(
                processes: Set<KSLProcess>,
                resumptionPriority: Int,
                suspensionName: String?
            ) {
                for (process in processes) {
                    require(currentProcess != process) { "The supplied process ${process.name} is the same as the current process! " }
                    require(!process.isTerminated) { "The supplied process ${process.name} is terminated! Cannot block for a terminated process." }
                    require(process.entity.isScheduled || process.isActivated) { "The supplied process ${process.name} must be scheduled or activated in order to block the current process! " }
                }
                val processSet = mutableSetOf<ProcessCoroutine>()
                for (process in processes) {
                    if (!process.isCompleted) {
                        processSet.add(process as ProcessCoroutine)
                    }
                }
                if (processSet.isEmpty()) {
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} did not block until all completed for $suspensionName, because all processes were completed, in process, ($this)" }
                    return
                }
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.BLOCK_UNTIL_COMPLETION
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} blocking until all complete for suspension $currentSuspendName, in process, ($this)" }
                entity.state.blockUntilCompletion()
                this.resumptionPriority = resumptionPriority
                blockingUntilCompletedSet = processSet
                // tell each completing process to remember that the current process (this) is blocking until it completes
                for (completingProcess in blockingUntilCompletedSet!!) {
                    completingProcess.attachBlockingCompletionListener(this)
                }
                // Capture the names now: the set is emptied as the processes complete, so it is
                // empty by the time this process resumes below.
                val blockedProcessNames = blockingUntilCompletedSet!!.map { it.name }
                for (n in blockedProcessNames) emitAnimation { AnimationEvent.WaitingForProcess(time, entity.id, n) }
                // suspend this current process while the supplied processes complete
                suspend()
                // tell each completing process to forget that this current process was blocking for it
                for (completedProcess in blockingUntilCompletedSet!!) {
                    completedProcess.detachBlockingCompletionListener(this)
                }
                for (n in blockedProcessNames) emitAnimation { AnimationEvent.WaitForProcessCompleted(time, entity.id, n) }
                // done blocking on the process so make sure that set is clear
                blockingUntilCompletedSet?.clear()
                blockingUntilCompletedSet = null
                this.resumptionPriority = RESUME_PRIORITY
                entity.state.activate()
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} stopped blocking until all complete for suspension $currentSuspendName, in process, ($this)" }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
            }

            override suspend fun blockUntilCompleted(
                process: KSLProcess,
                resumptionPriority: Int,
                suspensionName: String?
            ) {
                blockUntilAllCompleted(setOf(process), resumptionPriority, suspensionName)
            }

            override suspend fun hold(queue: HoldQueue, priority: Int, suspensionName: String?) {
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.HOLD
                logger.trace { "r = ${model.currentReplicationNumber} : $time > BEGIN : HOLD : entity_id = ${entity.id} : entering holdQ = ${queue.name} : suspension name = $suspensionName : in process, ($this)" }
                entity.state.holdInQueue()
                queue.enqueue(entity, priority)
                if (!inConveyorHold) emitAnimation { AnimationEvent.HoldEntered(time, entity.id, queue.name) }
                suspend()
                entity.state.activate()
                logger.trace { "r = ${model.currentReplicationNumber} : $time > END : HOLD: entity_id = ${entity.id} : released from holdQ = ${queue.name} : suspension name = $suspensionName" }
                if (!inConveyorHold) emitAnimation { AnimationEvent.HoldReleased(time, entity.id, queue.name) }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
            }

            override suspend fun <T : QObject> waitForItems(
                blockingQ: BlockingQueue<T>,
                amount: Int,
                predicate: (T) -> Boolean,
                blockingPriority: Int,
                suspensionName: String?
            ): List<T> {
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.WAIT_FOR_ITEMS
                // enqueue the amount request so that it is a candidate for selection
                val request = blockingQ.enqueueAmountRequest(entity,
                    predicate, amount, blockingPriority)
                val list = try {
                    waitForRequestedItems(blockingQ, request)
                    // The entity wanting the items has been resumed because it can be filled or
                    // because its request can be immediately filled. The request should be able to be filled.
                    // This next call also removes the request from the blocking queue's requestQ of requests waiting for items.
                    blockingQ.fill(request)
                } finally {
                    // Abnormal exit only. Termination unwinds through the suspend() inside
                    // waitForRequestedItems, so the fill above never runs. A leaked request is
                    // selected by notifyWaitingRequests ahead of any live receiver, so the item is
                    // offered to a dead process and no live receiver ever sees it. A no-op on the
                    // normal path, where fill() has already removed the request.
                    blockingQ.removeRequest(request)
                }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
                return list
            }

            override suspend fun <T : QObject> waitForAnyItems(
                blockingQ: BlockingQueue<T>,
                predicate: (T) -> Boolean,
                blockingPriority: Int,
                suspensionName: String?
            ): List<T> {
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.WAIT_FOR_ANY_ITEMS
                // enqueue the channel request so that it is a candidate for selection
                val request = blockingQ.enqueueChannelRequest(entity,
                    predicate, blockingPriority)
                val list = try {
                    waitForRequestedItems(blockingQ, request)
                    // The entity wanting the items has been resumed because it can be filled or
                    // because its request can be immediately filled. The request should be able to be filled.
                    // This next call also removes the request from the blocking queue's requestQ of requests waiting for items.
                    blockingQ.fill(request)
                } finally {
                    // Abnormal exit only; see waitForItems for the full reasoning.
                    blockingQ.removeRequest(request)
                }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
                return list
            }

            private suspend fun <T : QObject> waitForRequestedItems(
                blockingQ: BlockingQueue<T>,
                request: BlockingQueue<T>.ChannelRequest
            ) {
                // The arriving request might not be able to be filled, and might not be the one the selector chooses;
                // the selector may now choose an earlier request, which is then served.
                if (!blockingQ.requestJoined(request)) {
                    // The incoming request must wait until it is selected to be filled.
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} blocked receiving to ${blockingQ.name} in process, ($this)" }
                    entity.state.blockedReceiving()
                    suspend()
                    entity.state.activate()
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} unblocked receiving to ${blockingQ.name} in process, ($this)" }
                }
            }

            override suspend fun <T : QObject> send(
                item: T,
                blockingQ: BlockingQueue<T>,
                blockingPriority: Int,
                suspensionName: String?
            ) {
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.SEND
                // always enqueue to capture wait statistics of those that do not wait
                blockingQ.enqueueSender(entity, blockingPriority)
                try {
                    // A sender told to resume has a slot it can rely on, so there is nothing to check again.
                    if (!blockingQ.canSendWithoutWaiting) {
                        logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} blocked sending to ${blockingQ.name} in process, ($this)" }
                        entity.state.blockedSending()
                        suspend()
                        entity.state.activate()
                        logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} unblocked sending to ${blockingQ.name} in process, ($this)" }
                    }
                    blockingQ.dequeSender(entity)
                } finally {
                    // Abnormal exit only: a sender terminated here must not be resumed, or hold up
                    // those behind it. A no-op on the normal path, where it has already left.
                    blockingQ.removeSender(entity)
                }
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} sending ${item.name} to ${blockingQ.name} in process, ($this)" }
                blockingQ.sendToChannel(item)
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
            }

            override suspend fun <T : BatchingEntity<T>> waitedForBatch(
                candidateForBatch: T,
                batchingQ: BatchQueue<T>,
                batchName: String,
                batchSize: Int,
                predicate: (T) -> Boolean,
                suspensionName: String?
            ): Boolean {
                require(entity == candidateForBatch) { "The candidate for the batch ${candidateForBatch.name} is not the entity ${entity.name}" }
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.BATCHING
                //always enter the queue to get waiting time statistics
                batchingQ.enqueue(candidateForBatch, priority = entity.priority)
                val possibleBatch = batchingQ.selectBatch(batchSize, predicate)
                // those that wait need to be suspended and will be part of the eventual batch
                val waited = if (possibleBatch.size < batchSize) {
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > \t SUSPENDED : WAIT FOR BATCH: ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                    entity.state.waitForBatch()
                    suspend()
                    entity.state.activate()
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > \t RESUMED : WAIT FOR BATCH: ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                    true
                } else {
                    // batch size has been met
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > \t WAIT FOR BATCH: ENTITY: entity_id = ${entity.id}: triggered the batching." }
                    val batch = possibleBatch.take(batchSize).toMutableList()
                    require(batch.contains(candidateForBatch)) { "The formed batch did not contain the candidate ${candidateForBatch.name}" }
                    if (!candidateForBatch.batchesIncludeSelf) {
                        batch.remove(candidateForBatch)
                    }
                    // collect the elements into the batch for the candidate to carry
                    candidateForBatch.addBatch(batchName, batch)
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > \t WAIT FOR BATCH: ENTITY: entity_id = ${entity.id}: batched ${batch.size} elements in batch $batchName." }
                    // just remove the candidate (active) entity from the queue, not need to resume
                    batchingQ.remove(candidateForBatch)
                    // now remove and resume the batched entities
                    for (batchedEntity in batch) {
                        if (batchedEntity != candidateForBatch) {
                            batchingQ.removeAndResume(batchedEntity)
                            logger.trace { "r = ${model.currentReplicationNumber} : $time > \t WAIT FOR BATCH: ENTITY: entity_id = ${batchedEntity.id}: in batch $batchName was resumed." }
                        }
                    }
                    // now cause the candidate (active) entity to yield to allow batched entities to finish their process
                    yield()
                    false
                }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
                return waited
            }

            override suspend fun yield(
                yieldPriority: Int,
                suspensionName: String?
            ) {
                logger.trace { "r = ${model.currentReplicationNumber} : $time > BEGIN : YIELD: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                inYieldDelay = true // internal ordering delay only — suppress its Delay animation events
                delay(0.0, yieldPriority, suspensionName = "DELAY for YIELD: $suspensionName")
                inYieldDelay = false
                logger.trace { "r = ${model.currentReplicationNumber} : $time > END : YIELD: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
            }

            override suspend fun seize(
                resource: Resource,
                amountNeeded: Int,
                seizePriority: Int,
                queue: RequestQ,
                suspensionName: String?
            ): Allocation {
                require(amountNeeded >= 1) { "The amount to allocate must be >= 1" }
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.SEIZE
                logger.trace { "r = ${model.currentReplicationNumber} : $time > BEGIN: SEIZE: RESOURCE: ${resource.name} ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                yield(seizePriority, "SEIZE yield for resource ${resource.name}")
                val request = entity.enqueueResourceRequest(resource, amountNeeded, queue, suspensionName = suspensionName)
                val allocation = try {
                    // served at once when the resource's walk of claimants reaches it and can serve it; else it waits
                    if (!entity.canTakeResourceNow(request, queue)) waitForResource(request, resource, queue)
                    takeResource(request, resource, queue, suspensionName)
                } finally {
                    // Abnormal exit only. Termination resumes the continuation with a
                    // ProcessTerminatedException, which unwinds through the suspend() inside
                    // waitForResource, so the removal above never runs. Without this the request
                    // outlives its process: the next release of the resource marks it resume-pending,
                    // and since only RequestQ.remove clears that flag, the resource stays permanently
                    // short by amountRequested for every other request waiting in this queue.
                    // A no-op on the normal path -- Queue.remove has already nulled request.queue --
                    // so no second waiting-time observation is recorded. Swept through request.queue
                    // rather than the queue parameter because the request may have been moved.
                    (request.queue as? RequestQ)?.removeAbandoned(request)
                }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
                return allocation
            }

            override suspend fun preempt(
                resource: Resource,
                amountNeeded: Int,
                seizePriority: Int,
                queue: RequestQ,
                rule: InterruptRule,
                suspensionName: String?
            ): Allocation {
                require(amountNeeded >= 1) { "The amount to allocate must be >= 1" }
                require(resource !is MovableResource && resource !is ksl.modeling.guidedpath.GuidedTransporter) {
                    "${resource.name} is a movable resource or a guided transporter; preempt takes units of a resource that does not move. Use seize for it."
                }
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.SEIZE
                logger.trace { "r = ${model.currentReplicationNumber} : $time > BEGIN: PREEMPT: RESOURCE: ${resource.name} ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                yield(seizePriority, "PREEMPT yield for resource ${resource.name}")
                val request = entity.enqueueResourceRequest(resource, amountNeeded, queue, suspensionName = suspensionName)
                val allocation = try {
                    preemptAsArriving(request, resource, queue, rule, suspensionName)
                } finally {
                    // abnormal exit only, as for seize: a terminated preemptor's request, promise and
                    // reservation are dropped and what it was promised is offered on
                    (request.queue as? RequestQ)?.removeAbandoned(request)
                }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
                return allocation
            }

            /**
             *  A preempt arriving at [resource], its [request] just placed in [queue]: the resource's one walk of
             *  claimants decides whether it takes units at once, reserves them under `FINISH`, or waits; it then takes
             *  its allocation, waiting first if it must.
             */
            private suspend fun preemptAsArriving(
                request: ResourceRequest,
                resource: Resource,
                queue: RequestQ,
                rule: InterruptRule,
                suspensionName: String?
            ): Allocation {
                val amountNeeded = request.amountRequested
                return when (val decision = resource.arrivalDecision(request, rule)) {
                    is Resource.ArrivalDecision.Take -> if (decision.plan.takes.isEmpty()) {
                        // the free units are enough: no one is preempted
                        takeResource(request, resource, queue, suspensionName)
                    } else {
                        // taken at once: the request leaves its queue with a wait of zero
                        (request.queue as? RequestQ ?: queue).remove(request)
                        val a = resource.allocateWithLoans(entity, amountNeeded, decision.plan, queue, rule, suspensionName)
                        logger.trace { "r = ${model.currentReplicationNumber} : $time > END: PREEMPT: RESOURCE: ${resource.name} ENTITY: entity_id = ${entity.id}: allocation_id = ${a.id}" }
                        a
                    }
                    else -> {
                        // under FINISH the victims' units are reserved as they release them. Otherwise it waits
                        // as a seize waits, and is served by a later offer: resumed with its allocation made,
                        // or, under FINISH, it reserves then
                        if (decision is Resource.ArrivalDecision.Reserve) resource.reserve(request, decision.free)
                        else resource.waitAsPreemptor(request, rule)
                        waitForResource(request, resource, queue)
                        takeAsPreemptor(request, resource, queue, suspensionName)
                    }
                }
            }

            /**
             *  The last step of a seize of a resource: the allocation the library made when it served the request
             *  (`RequestQ.serve`), which has already left its queue. A request resumed some other way waits, if it
             *  must, until it can take its units, then leaves its queue and allocates.
             */
            internal suspend fun takeResource(
                request: ResourceRequest,
                resource: Resource,
                queue: RequestQ,
                suspensionName: String?
            ): Allocation {
                val amountNeeded = request.amountRequested
                waitUntilItCanTake(request, settled = { request.passedAllocation != null }) {
                    request.myResource.canAllocate(amountNeeded)
                }
                // served when the library chose it: the request has already left its queue
                request.passedAllocation?.let { return it }
                return completeResourceSeize(request, resource, queue, suspensionName)
            }

            /**
             *  The last step of a preempt that waited: the allocation its resource made and passed to it when it
             *  gave the preemptor its units, or completed its FINISH reservation. A preemptor resumed some other way
             *  completes its seize as any request does.
             */
            private suspend fun takeAsPreemptor(
                request: ResourceRequest,
                resource: Resource,
                queue: RequestQ,
                suspensionName: String?
            ): Allocation {
                val amountNeeded = request.amountRequested
                // stops as soon as an allocation is passed: its units are allocated, so there is nothing to choose
                waitUntilItCanTake(request, settled = { request.passedAllocation != null }) {
                    request.myResource.canAllocate(amountNeeded)
                }
                // given its allocation by its resource, it left its queue then, and the offer went on without it
                request.passedAllocation?.let { return it }
                return completeResourceSeize(request, resource, queue, suspensionName)
            }

            /** Takes the request out of the queue it is in and allocates its units; they can be allocated now. */
            internal fun completeResourceSeize(
                request: ResourceRequest,
                resource: Resource,
                queue: RequestQ,
                suspensionName: String?
            ): Allocation {
                val amountNeeded = request.amountRequested
                check(request.passedAllocation == null) {
                    "Request ${request.id} of entity ${entity.id} was given allocation ${request.passedAllocation?.id} of " +
                        "${request.myResource.name} while it waited as a preemptor; it must take that allocation, not allocate again."
                }
                // entity has been told to resume or the request was selected for allocation
                // out of the queue the request is in now: a moved request waits in its new queue, and must leave
                // it here rather than be swept up as if its process had ended
                val servedFrom = request.queue as? RequestQ ?: queue
                if (servedFrom.waitTimeStatOption && servedFrom.contains(request)) request.registration?.let { it.group.noteRecorded(it.trigger, servedFrom.name) }
                servedFrom.remove(request)
                logger.trace { "r = ${model.currentReplicationNumber} : $time > ENTITY: entity_id = ${entity.id} waited ${request.timeInQueue} units" }
                if (request.myResource != resource) {
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > ENTITY: entity_id = ${entity.id} switched from resource ${resource.name} to resource ${request.resource.name}" }
                }
                // the resource could be different because the request could have been moved, use the resource attached to the request
                val theResource = request.myResource
                // a probably redundant check to ensure the resource can actually allocate the units
                require(theResource.canAllocate(amountNeeded)) { "r = ${model.currentReplicationNumber} : $time > Amount cannot be allocated! to entity_id = ${entity.id} resuming after waiting for $amountNeeded units of ${theResource.name}" }
                val allocation = theResource.allocate(entity, amountNeeded, servedFrom, suspensionName)
                theResource.afterSeizeTook(servedFrom)
                logger.trace { "r = ${model.currentReplicationNumber} : $time > ENTITY: entity_id = ${entity.id}: allocated $amountNeeded units of ${theResource.name} : allocation_id = ${allocation.id}" }
                logger.trace { "r = ${model.currentReplicationNumber} : $time > END: SEIZE: RESOURCE: ${theResource.name} ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                return allocation
            }

            /**
             *  Waits on in the queue until the request can be finished. A request the library served resumes with its
             *  allocation passed to it, and [settled] says so: this returns at once. A request that never waited, or that
             *  the model resumed itself (`resumeProcess`), takes its units when [canAllocateNow] holds and, if the library
             *  woke it, its queue would choose it now; a guided transporter pool's request, which that pool wakes without
             *  serving, is one. Otherwise the request waits on, and the units of what it asks for are offered on, so the
             *  request its queue's rule chose is served.
             *
             *  A `FINISH` preemptor the model resumed itself while its reservation still collects units waits on as it
             *  was, its reservation and the units it has collected kept: when the reservation completes, its units are
             *  allocated and passed to it. A reservation does not complete while its entity has a resume coming, so it
             *  is offered the free units as the process resumes, and may complete then.
             */
            private suspend fun waitUntilItCanTake(
                request: Request,
                settled: () -> Boolean = { false },
                canAllocateNow: () -> Boolean
            ) {
                while (true) {
                    if (settled()) return
                    val collecting = request.reservation != null
                    // a request the library woke without serving it takes the units only if its queue would choose it
                    // now, as an arriving seize's; a resume the model asks for itself is the model's decision
                    val wokenByLibrary = request.resumePending
                    val chosen = { !wokenByLibrary || ((request.queue as? RequestQ)?.wouldChoose(request) ?: true) }
                    if (!collecting && canAllocateNow() && chosen()) return
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id}: request_id = ${request.id} cannot take its units now; it waits again" }
                    request.clearResumePending()
                    if (collecting) {
                        // a reservation does not complete while its entity has a resume coming; it may complete now,
                        // and is then passed its allocation, which resumes the process again
                        (request.resource as Resource).offerFreedUnits(
                            RESUME_PRIORITY, ResumeSource.UNKNOWN_INTERNAL, "reservation_resumed_request_id=${request.id}"
                        )
                    } else {
                        // a request not chosen offers the units of what it asks for, so the request its queue's rule
                        // chose is served now
                        (request.queue as? RequestQ)?.offerFreeUnitsUnderRule(request.resource, "not_chosen_at_resume_request_id=${request.id}")
                    }
                    entity.state.waitForResource()
                    suspend()
                    entity.state.activate()
                }
            }

            /**
             *  Suspends the process in [group], a wait whose registrations, if it has any, are already made. The
             *  one place a timed wait suspends: `waitForFirst` and `suspendForOrTimeout` both come here.
             *
             *  The group's timer is scheduled for [timeLeft] when it is finite, the group becomes the entity's
             *  current wait, and the entity takes the state `waitForFirst` gives the group's triggers: waiting for
             *  the first of several, the untimed form's state for one, unchanged for none. The claim that ends the
             *  wait schedules the resume. On a normal resume the entity is active again. On termination, every
             *  registration still held is released recording nothing, the timer is cancelled, and [onTermination]
             *  runs. On every exit the entity's current wait becomes [afterWait].
             *
             *  @param group the wait, with its registrations made and not yet claimed
             *  @param timeLeft the time until the timer runs out; infinite for no timer
             *  @param afterWait the entity's current wait once this one ends
             *  @param onTermination what else to undo when the process is terminated in the wait
             */
            private suspend fun suspendInWait(
                group: WaitGroup,
                timeLeft: Double,
                afterWait: WaitGroup?,
                onTermination: () -> Unit = {}
            ) {
                if (timeLeft.isFinite()) {
                    group.timerEvent = myTimeoutAction.schedule(timeLeft, group, group.timeoutPriority)
                }
                myWaitGroup = group
                val stateChanged = when (group.triggers.size) {
                    0 -> false
                    1 -> enterAloneState(group.triggers[0].aloneState)
                    else -> {
                        entity.state.waitForFirst()
                        true
                    }
                }
                group.isSuspending = true
                try {
                    suspend()
                    group.resumedNormally = true
                } finally {
                    if (!group.resumedNormally) {
                        // closed first: releasing one registration can wake requests behind it, among them another of
                        // this wait's own, which must not claim a wait whose process has ended
                        group.closeOnTermination()
                        for (registration in group.registrations) {
                            registration.releaseOnTermination()
                        }
                        // then the requests behind them, once per source, as a claim does
                        group.registrations.filter { it.deferredNotificationSource != null }
                            .distinctBy { it.deferredNotificationSource }
                            .forEach { it.notifyDeferred() }
                        group.cancelTimer()
                        onTermination()
                    }
                    myWaitGroup = afterWait
                }
                if (stateChanged) entity.state.activate()
            }

            /** Puts the entity in the state of [alone]; true if that changed the state. */
            private fun enterAloneState(alone: AloneState): Boolean {
                when (alone) {
                    AloneState.ACTIVE -> return false
                    AloneState.WAITING_FOR_SIGNAL -> entity.state.waitForSignal()
                    AloneState.BLOCKED_RECEIVING_ITEMS,
                    AloneState.BLOCKED_RECEIVING_ANY_ITEMS -> entity.state.blockedReceiving()
                    AloneState.WAITING_FOR_RESOURCE -> entity.state.waitForResource()
                }
                return true
            }

            /**
             *  Waits for a request the resource's walk of claimants did not serve at its arrival (`canTakeResourceNow`,
             *  `Resource.arrivalDecision`): the walk has already offered the free units to whoever it reached, so the
             *  request only waits, to be woken by a later offer.
             */
            private suspend fun waitForResource(
                request: ResourceRequest,
                resource: Resource,
                queue: RequestQ
            ) {
                logger.trace { "r = ${model.currentReplicationNumber} : $time > \t SUSPENDED : SEIZE: ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                emitAnimation { AnimationEvent.SeizeWaiting(time, entity.id, resource.name) }
                entity.state.waitForResource()
                suspend()
                entity.state.activate()
                logger.trace { "r = ${model.currentReplicationNumber} : $time > \t RESUMED : SEIZE: ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
            }

            override suspend fun seize(
                resourcePool: ResourcePool,
                amountNeeded: Int,
                seizePriority: Int,
                queue: RequestQ,
                resourceSelectionRule: ResourceSelectionRuleIfc,
                resourceAllocationRule: ResourceAllocationRuleIfc,
                suspensionName: String?
            ): ResourcePoolAllocation {
                require(amountNeeded >= 1) { "The amount to allocate must be >= 1" }
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.SEIZE
                logger.trace { "r = ${model.currentReplicationNumber} : $time > BEGIN : SEIZE: RESOURCE POOL: ${resourcePool.name} : ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                yield(seizePriority, "SEIZE yield for resource pool ${resourcePool.name}")
                val request = entity.enqueuePoolRequest(
                    resourcePool, amountNeeded, queue, resourceSelectionRule, resourceAllocationRule,
                    suspensionName = suspensionName
                )
                // this causes the selection rule to be invoked to see if resources are available
                //TODO: The current implementation does not facilitate partial filling
                val allocation = try {
                    // served at once only as a seize of a resource is: the pool can allocate, and the queue would
                    // choose this request next, by its discipline or its request selection rule
                    val canAllocate = resourcePool.canAllocate(resourceSelectionRule, request.amountRequested)
                    if (!(canAllocate && queue.nextRequestForResource(resourcePool) === request)) {
                        if (canAllocate) queue.offerFreeUnitsUnderRule(resourcePool, "pool_seize_arrived_not_chosen")
                        logger.trace { "r = ${model.currentReplicationNumber} : $time > \t SUSPENDED : SEIZE: ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                        emitAnimation { AnimationEvent.SeizeWaiting(time, entity.id, resourcePool.name) }
                        entity.state.waitForResource()
                        suspend()
                        entity.state.activate()
                        logger.trace { "r = ${model.currentReplicationNumber} : $time > \t RESUMED : SEIZE: ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                    }
                    takePool(request, resourcePool, queue, suspensionName)
                } finally {
                    // Abnormal exit only; see seize(resource: Resource, ...) for the full reasoning.
                    // A no-op on the normal path, so it records no second waiting-time observation.
                    (request.queue as? RequestQ)?.removeAbandoned(request)
                }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
                return allocation
            }

            /**
             *  The last step of a seize of a resource pool: the pool allocation the library made when it served the
             *  request (`RequestQ.serve`), which has already left its queue. A request resumed some other way waits,
             *  if it must, until the pool can supply it, then leaves its queue and allocates.
             */
            internal suspend fun takePool(
                request: ResourcePoolRequest,
                resourcePool: ResourcePool,
                queue: RequestQ,
                suspensionName: String?
            ): ResourcePoolAllocation {
                val resourceSelectionRule = request.selectionRule!!
                waitUntilItCanTake(request, settled = { request.passedPoolAllocation != null }) {
                    request.myResourcePool.canAllocate(resourceSelectionRule, request.amountRequested)
                }
                request.passedPoolAllocation?.let { return it }
                return completePoolSeize(request, resourcePool, queue, suspensionName)
            }

            /** Takes a pool request out of the queue it is in and allocates; the units can be allocated now. */
            internal fun completePoolSeize(
                request: ResourcePoolRequest,
                resourcePool: ResourcePool,
                queue: RequestQ,
                suspensionName: String?
            ): ResourcePoolAllocation {
                val amountNeeded = request.amountRequested
                val resourceSelectionRule = request.selectionRule!!
                val resourceAllocationRule = request.allocationRule!!
                // out of the queue the request is in now: a moved request waits in its new queue, and must leave
                // it here rather than be swept up as if its process had ended
                val servedFrom = request.queue as? RequestQ ?: queue
                servedFrom.remove(request)
                logger.trace { "r = ${model.currentReplicationNumber} : $time > ENTITY: entity_id = ${entity.id} waited ${request.timeInQueue} units" }
                if (request.myResourcePool != resourcePool) {
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > ENTITY: entity_id = ${entity.id} switched from resource pool ${resourcePool.name} to resource pool ${request.myResourcePool.name}" }
                }
                // the resource pool could be different because the request could have been moved, use the resource pool attached to the request
                val thePool = request.myResourcePool
                // check to ensure the resource pool can actually allocate the units
                // this check ensures that an entity that was resumed due to resource availability (deallocation/release) can actually be
                // allocated by the time that the resumption occurs
                require(thePool.canAllocate(resourceSelectionRule, amountNeeded))
                { "replication = ${model.currentReplicationNumber} : $time > Amount cannot be allocated! to entity_id = ${entity.id} resuming after waiting for $amountNeeded units of ${thePool.name} \n $thePool" }
                // as for an entity that did not wait, the selection and allocation rules choose
                val allocation = thePool.allocate(
                    entity, amountNeeded, servedFrom,
                    resourceSelectionRule, resourceAllocationRule, suspensionName
                )
                // as for a seize of one resource: a waiting preemptor of a member may now take from this allocation, and
                // a selection rule that chose this request again while it waited to resume held back the ones behind
                // it; now it has left, every member is offered again, since the units still free may be another's
                for (m in thePool.resources) (m as? Resource)?.afterSeizeTook(servedFrom)
                logger.trace { "r = ${model.currentReplicationNumber} : $time > ENTITY: entity_id = ${entity.id}: allocated $amountNeeded units of ${thePool.name} : allocation_id = ${allocation.id}" }
                logger.trace { "r = ${model.currentReplicationNumber} : $time > END : SEIZE: RESOURCE POOL: ${thePool.name} : ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                return allocation
            }

            override suspend fun seize(
                movableResourcePool: MovableResourcePool,
                queue: RequestQ,
                requestLocation: LocationIfc,
                seizePriority: Int,
                resourceSelectionRule: MovableResourceSelectionRuleIfc,
                resourceAllocationRule: MovableResourceAllocationRuleIfc,
                suspensionName: String?
            ): Allocation {
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.SEIZE
                logger.trace { "r = ${model.currentReplicationNumber} : $time > BEGIN : SEIZE: RESOURCE POOL: ${movableResourcePool.name} : ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                yield(seizePriority, "SEIZE yield for resource pool ${movableResourcePool.name}")
                val request = entity.enqueueMovablePoolRequest(
                    movableResourcePool, queue, requestLocation, resourceSelectionRule, resourceAllocationRule,
                    suspensionName = suspensionName
                )
                // this causes the selection rule to be invoked to see if resources are available
                val allocation = try {
                    // served at once only as a seize of a resource is: the pool can allocate, and the queue would
                    // choose this request next, by its discipline or its request selection rule
                    val canAllocate = movableResourcePool.canAllocate(resourceSelectionRule)
                    if (!(canAllocate && queue.nextRequestForResource(movableResourcePool) === request)) {
                        if (canAllocate) queue.offerFreeUnitsUnderRule(movableResourcePool, "pool_seize_arrived_not_chosen")
                        logger.trace { "r = ${model.currentReplicationNumber} : $time > \t SUSPENDED : SEIZE: ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                        emitAnimation { AnimationEvent.SeizeWaiting(time, entity.id, movableResourcePool.name) }
                        entity.state.waitForResource()
                        suspend()
                        entity.state.activate()
                        logger.trace { "r = ${model.currentReplicationNumber} : $time > \t RESUMED : SEIZE: ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                    }
                    takeMovablePool(request, movableResourcePool, queue, suspensionName)
                } finally {
                    // Abnormal exit only; see seize(resource: Resource, ...) for the full reasoning.
                    // A no-op on the normal path, so it records no second waiting-time observation.
                    (request.queue as? RequestQ)?.removeAbandoned(request)
                }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
                return allocation
            }

            /** The last step of a seize of a movable resource pool, as `takePool`. */
            internal suspend fun takeMovablePool(
                request: MovableResourcePoolRequest,
                movableResourcePool: MovableResourcePool,
                queue: RequestQ,
                suspensionName: String?
            ): Allocation {
                val resourceSelectionRule = request.selectionRule!!
                waitUntilItCanTake(request, settled = { request.passedAllocation != null }) {
                    request.myMovableResourcePool.canAllocate(resourceSelectionRule)
                }
                request.passedAllocation?.let { return it }
                return completeMovablePoolSeize(request, movableResourcePool, queue, suspensionName)
            }

            /** Takes a movable pool request out of the queue it is in and allocates; a unit can be allocated now. */
            internal fun completeMovablePoolSeize(
                request: MovableResourcePoolRequest,
                movableResourcePool: MovableResourcePool,
                queue: RequestQ,
                suspensionName: String?
            ): Allocation {
                val resourceSelectionRule = request.selectionRule!!
                val resourceAllocationRule = request.allocationRule!!
                val requestLocation = request.requestLocation!!
                // out of the queue the request is in now: a moved request waits in its new queue, and must leave
                // it here rather than be swept up as if its process had ended
                val servedFrom = request.queue as? RequestQ ?: queue
                servedFrom.remove(request)
                logger.trace { "r = ${model.currentReplicationNumber} : $time > ENTITY: entity_id = ${entity.id} waited ${request.timeInQueue} units" }
                if (request.myMovableResourcePool != movableResourcePool) {
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > ENTITY: entity_id = ${entity.id} switched from resource pool ${movableResourcePool.name} to resource pool ${request.myMovableResourcePool.name}" }
                }
                // the resource pool could be different because the request could have been moved, use the resource pool attached to the request
                val thePool = request.myMovableResourcePool
                // a probably redundant check to ensure the resource pool can actually allocate the units
                require(thePool.canAllocate(resourceSelectionRule)) { "r = ${model.currentReplicationNumber} : $time > Amount cannot be allocated! to entity_id = ${entity.id} resuming after waiting for 1 unit of ${thePool.name}" }
                // as for an entity that did not wait, the selection and allocation rules choose
                val allocation = thePool.allocate(
                    entity,
                    requestLocation,
                    servedFrom,
                    resourceSelectionRule,
                    resourceAllocationRule,
                    suspensionName
                )
                // a selection rule that chose this request again while it waited to resume held back the ones behind
                // it; now it has left, every member is offered again, since the units still free may be another's
                for (m in thePool.resources) (m as? Resource)?.afterSeizeTook(servedFrom)
                logger.trace { "r = ${model.currentReplicationNumber} : $time > ENTITY: entity_id = ${entity.id}: allocated 1 unit of ${thePool.name} : allocation_id = ${allocation.id}" }
                logger.trace { "r = ${model.currentReplicationNumber} : $time > END : SEIZE: MOVABLE RESOURCE POOL: ${thePool.name} : ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                return allocation
            }

            override suspend fun seize(
                pool: GuidedTransporterPoolWithQ,
                pickup: GuidedPathNetwork.Intersection,
                seizePriority: Int,
                suspensionName: String?
            ): Allocation {
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.SEIZE
                logger.trace { "r = ${model.currentReplicationNumber} : $time > BEGIN : SEIZE: GUIDED TRANSPORTER POOL: ${pool.name} : ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                yield(seizePriority, "SEIZE yield for guided transporter pool ${pool.name}")
                val queue = pool.myWaitingQ
                val request = GuidedTransporterPoolRequest(myGuidedTransporterPool = pool)
                request.priority = entity.priority
                // announced before it enters, as every seize's request is
                emitAnimation { AnimationEvent.SeizeQueued(time, entity.id, pool.name, queue.name, 1) }
                queue.enqueue(request) // put the request in the queue, whether or not it will wait
                try {
                    // a guided pool promises nothing to a request it wakes, so the transporters it is owed are counted
                    // here: an arrival takes only one that no woken request is about to resume for
                    if (queue.effectiveAvailableFor(pool) <= 0) {
                        logger.trace { "r = ${model.currentReplicationNumber} : $time > \t SUSPENDED : SEIZE: ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                        emitAnimation { AnimationEvent.SeizeWaiting(time, entity.id, pool.name) }
                        entity.state.waitForResource()
                        suspend()
                        entity.state.activate()
                        logger.trace { "r = ${model.currentReplicationNumber} : $time > \t RESUMED : SEIZE: ENTITY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                    }
                    // A guided pool promises nothing at the wake, so the transporter that woke the request may
                    // have gone off shift or failed before this resume: the request then waits again, in its
                    // place in the queue, until a transporter is offered to the pool.
                    waitUntilItCanTake(request) { pool.hasIdleTransporter }
                    queue.remove(request) // take the request out of the queue after possible wait
                } finally {
                    // Abnormal exit only; see seize(resource: Resource, ...) for the full reasoning.
                    (request.queue as? RequestQ)?.removeAbandoned(request)
                }
                logger.trace { "r = ${model.currentReplicationNumber} : $time > ENTITY: entity_id = ${entity.id} waited ${request.timeInQueue} units" }
                val thePool = request.myGuidedTransporterPool
                require(thePool.hasIdleTransporter) { "r = ${model.currentReplicationNumber} : $time > No transporter can be allocated to entity_id = ${entity.id} resuming after waiting for pool ${thePool.name}" }
                // The allocation rule runs here rather than when the request queued, so an entity
                // that has waited gets the transporter that is best for it now.
                val allocation = thePool.allocateFor(entity, pickup, suspensionName)
                logger.trace { "r = ${model.currentReplicationNumber} : $time > ENTITY: entity_id = ${entity.id}: allocated transporter ${allocation.myResource.name} : allocation_id = ${allocation.id}" }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
                return allocation
            }

            override suspend fun delay(delayDuration: Double, delayPriority: Int, suspensionName: String?) {
                beginDelay(delayDuration, delayPriority, suspensionName, DelayMode.FREEZE, null)
                suspend()
                endDelay()
            }

            override suspend fun delay(
                delayDuration: Double,
                uses: Collection<Allocation>,
                delayPriority: Int,
                suspensionName: String?
            ) {
                checkUses(uses)
                beginDelay(delayDuration, delayPriority, suspensionName, DelayMode.FREEZE, uses.toSet())
                suspend()
                endDelay()
            }

            /** Requires each allocation a delay names in its uses to be allocated to this entity. */
            private fun checkUses(uses: Collection<Allocation>) {
                for (a in uses) {
                    require(a.myEntity === entity && a.isAllocated) {
                        "The delay of entity_id = ${entity.id} names allocation ${a.id} of ${a.myResource.name} in uses, " +
                                "which is not allocated to it."
                    }
                }
            }

            override suspend fun delayOrInterrupt(
                delayDuration: Double,
                uses: Collection<Allocation>?,
                delayPriority: Int,
                suspensionName: String?
            ): DelayResult {
                require(delayDuration >= 0.0) { "The duration of the delay must be >= 0.0 in process, ($this)" }
                require(delayDuration.isFinite()) { "The duration of the delay must be finite (cannot be infinite) in process, ($this)" }
                val useSet = uses?.let { checkUses(it); it.toSet() }
                // already interrupted: report at once, with no delay and no delay events
                val missing = allocationsWithMissingUnits(useSet).firstOrNull()
                if (missing != null) {
                    return DelayResult.Interrupted(
                        duration = delayDuration,
                        timeElapsed = 0.0,
                        timeRemaining = delayDuration,
                        by = missing,
                        cause = if (missing.missingByFailure > 0) InterruptCause.FAILURE else InterruptCause.PREEMPTION,
                        rule = if (missing.freezeRestart) InterruptRule.RESTART else InterruptRule.RESUME
                    )
                }
                myDelayStartTime = time
                myDelayReport = null
                beginDelay(delayDuration, delayPriority, suspensionName, DelayMode.REPORT, useSet)
                suspend()
                val report = myDelayReport
                val result = if (report != null) {
                    entity.state.activate()
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > END : DELAY: entity_id = ${entity.id}: suspension name = $currentSuspendName : reported $report" }
                    emitAnimation { AnimationEvent.DelayEnded(time, entity.id, currentSuspendName) }
                    emitAnimation {
                        AnimationEvent.DelayInterrupted(time, entity.id, currentSuspendName, report.by.myResource.name, report.cause.name)
                    }
                    myDelayReport = null
                    myDelayUses = null
                    currentSuspendName = null
                    currentSuspendType = SuspendType.NONE
                    report
                } else {
                    endDelay()
                    DelayResult.Completed(delayDuration, time - myDelayStartTime)
                }
                myDelayMode = DelayMode.FREEZE
                return result
            }

            /**
             *  The start of a delay: the checks, the suspend name and type, the entity's state, and either the
             *  event that ends it or, when an allocation the delay depends on has units missing, a delay begun
             *  frozen, with its full length banked and no event until the units come back.
             */
            private fun beginDelay(
                delayDuration: Double,
                delayPriority: Int,
                suspensionName: String?,
                mode: DelayMode,
                uses: Set<Allocation>?
            ) {
                require(delayDuration >= 0.0) { "The duration of the delay must be >= 0.0 in process, ($this)" }
                require(delayDuration.isFinite()) { "The duration of the delay must be finite (cannot be infinite) in process, ($this)" }
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.DELAY
                logger.trace { "r = ${model.currentReplicationNumber} : $time > BEGIN : DELAY: entity_id = ${entity.id}: suspension name = $currentSuspendName" }
                // capture the event for possible cancellation
                entity.state.schedule()
                val eName = "Delay Event: duration = $delayDuration suspension name = $suspensionName"
                myDelayDuration = delayDuration
                resetFreezeState()
                myDelayToken++
                myDelayMode = mode
                myDelayUses = uses
                myDelayPriority = delayPriority
                val missing = if (inMoveDelay || inYieldDelay) emptyList()
                else allocationsWithMissingUnits(uses)
                if (missing.isNotEmpty()) {
                    // begun frozen: nothing ends it until the units it depends on are back
                    myDelayEvent = null
                    myFrozenRemaining = delayDuration
                    myFrozenBy.addAll(missing)
                    myFreezeRestart = missing.any { it.freezeRestart }
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id}: DELAY for ($delayDuration) STARTED frozen: units it depends on are missing" }
                    emitAnimation { AnimationEvent.DelayStarted(time, entity.id, delayDuration, time + delayDuration, suspensionName) }
                    return
                }
                myDelayEvent = delayAction.schedule(delayDuration, priority = delayPriority, name = eName)
                myDelayEvent!!.entity = entity
                startSegment(delayDuration)
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id}: SCHEDULED end of delay: event_id = ${myDelayEvent!!.id}, time = ${myDelayEvent!!.time} : DELAY for ($delayDuration) STARTED" }
                if (!inMoveDelay && !inYieldDelay) emitAnimation { AnimationEvent.DelayStarted(time, entity.id, delayDuration, myDelayEvent!!.time, suspensionName) }
            }

            /** The end of a delay: the entity's state, the trace, the check of the time, and the reset. */
            private fun endDelay() {
                entity.state.activate()
                logger.trace { "r = ${model.currentReplicationNumber} : $time > END : DELAY: entity_id = ${entity.id}: suspension name = $currentSuspendName : event_id = ${myDelayEvent!!.id}, time = ${myDelayEvent!!.time}" }
                if (!inMoveDelay && !inYieldDelay) emitAnimation { AnimationEvent.DelayEnded(time, entity.id, currentSuspendName) }
                require(time == myDelayEvent!!.time) { "r = ${model.currentReplicationNumber} : $time > END : DELAY: suspension name = $currentSuspendName : entity_id = ${entity.id} : the actual event time ($time) was not the same as the scheduled delay event time (${myDelayEvent!!.time})" }
                // the delay is over: a finished delay must not be mistaken for a current one
                myDelayEvent = null
                myDelayUses = null
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
            }

            override suspend fun move(
                fromLoc: LocationIfc,
                toLoc: LocationIfc,
                velocity: Double,
                movePriority: Int,
                suspensionName: String?
            ) {
                require(!isMoving) { "The entity_id = ${entity.id} is already moving" }
                require(velocity > 0.0) { "The velocity of the movement must be > 0.0 in process, ($this)" }
                if (currentLocation != fromLoc) {
                    currentLocation = fromLoc
                }
                val d = fromLoc.distanceTo(toLoc)
                val t = d / velocity
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} MOVING from ${fromLoc.name} to ${toLoc.name} suspending process, ($this) ..." }
                emitAnimation {
                    AnimationEvent.MoveStarted(
                        time, entity.id,
                        fromX = fromLoc.x, fromY = fromLoc.y, toX = toLoc.x, toY = toLoc.y,
                        velocity = velocity, duration = t, arrivalTime = time + t,
                        fromZ = fromLoc.z, toZ = toLoc.z,
                        fromLocationName = fromLoc.animationStartName, toLocationName = toLoc.name,
                        waypoints = moveWaypoints(fromLoc, toLoc),
                        spatialModelName = fromLoc.spatialModel.name,
                        fromGeo = fromLoc.geoPointOrNull(), toGeo = toLoc.geoPointOrNull()
                    )
                }
                isMoving = true
                inMoveDelay = true // suppress the internal delay's Delay events; this is a move
                delay(t, movePriority, suspensionName)
                inMoveDelay = false
                currentLocation = toLoc
                isMoving = false
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} completed move from ${fromLoc.name} to ${toLoc.name}" }
                emitAnimation { AnimationEvent.MoveCompleted(time, entity.id, toLoc.x, toLoc.y, toLoc.z, toLoc.spatialModel.name, toLoc.geoPointOrNull(), toLoc.animationName) }
            }

            override suspend fun move(
                spatialElement: SpatialElementIfc,
                toLoc: LocationIfc,
                velocity: Double,
                movePriority: Int,
                suspensionName: String?
            ) {
                require(!spatialElement.isMoving) { "Spatial element ${spatialElement.spatialName} is already moving!" }
                if (spatialElement is MovableResource) requireHeldIfAtDepot(entity, spatialElement)
                require(velocity > 0.0) { "The velocity of the movement must be > 0.0 in process, ($this)" }
                val fromLoc = spatialElement.currentLocation
                val d = fromLoc.distanceTo(toLoc)
                val t = d / velocity
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} is moving ${spatialElement.spatialName} from ${fromLoc.name} to ${toLoc.name} suspending process, ($this) ..." }
                // Animate the spatial element itself (e.g. a movable/transport resource). The mover's own state
                // flags say why it is moving — transporting an entity, repositioning empty, or returning home —
                // so the renderer can style it and draw the carried entity. Guarded; no cost without a sink.
                // A selected capture that leaves this mover out omits its motion.
                val moverCaptured = model.animationSink.captureSpec?.captures(
                    ksl.animation.ElementKind.MOVABLE_RESOURCE, spatialElement.spatialName
                ) ?: true
                if (moverCaptured) emitAnimation {
                    val mover = spatialElement.modelElement as? ksl.modeling.spatial.MovableResource
                    val mode = when {
                        mover?.isReturningHome == true -> ksl.animation.MoverMode.RETURNING_HOME
                        mover?.isTransporting == true -> ksl.animation.MoverMode.TRANSPORTING
                        else -> ksl.animation.MoverMode.EMPTY
                    }
                    val carrying = mode == ksl.animation.MoverMode.TRANSPORTING
                    AnimationEvent.SpatialElementMoved(
                        time, spatialElement.spatialName,
                        fromX = fromLoc.x, fromY = fromLoc.y, fromZ = fromLoc.z,
                        toX = toLoc.x, toY = toLoc.y, toZ = toLoc.z,
                        velocity = velocity, duration = t, arrivalTime = time + t,
                        fromLocationName = fromLoc.animationStartName, toLocationName = toLoc.name,
                        mode = mode,
                        carriedEntityId = if (carrying) entity.id else null,
                        carriedEntityType = if (carrying) entity.javaClass.simpleName.ifEmpty { "Entity" } else null,
                        waypoints = moveWaypoints(fromLoc, toLoc),
                        spatialModelName = fromLoc.spatialModel.name,
                        fromGeo = fromLoc.geoPointOrNull(), toGeo = toLoc.geoPointOrNull()
                    )
                }
                spatialElement.isMoving = true
                myMovedElement = spatialElement
                inMoveDelay = true // suppress the internal delay's Delay events; this is a move
                delay(t, movePriority, suspensionName)
                inMoveDelay = false
                spatialElement.currentLocation = toLoc
                spatialElement.isMoving = false
                myMovedElement = null
                // A movable resource's odometers are about the resource, not about which verb
                // happened to move it. This path is a single delay and does not go through the
                // movement seam's clockwork, so the journey is booked here instead; without it a
                // model that uses `move` would report a vehicle that never travelled.
                (spatialElement.modelElement as? ksl.modeling.spatial.MovableResource)
                    ?.recordMove(d, t)
                logger.trace { "r = ${model.currentReplicationNumber} : $time > spatial element ${spatialElement.spatialName} completed move to ${toLoc.name}" }
                if (moverCaptured) {
                    emitAnimation { AnimationEvent.SpatialElementMoveCompleted(time, spatialElement.spatialName, toLoc.x, toLoc.y, toLoc.z, toLoc.spatialModel.name, toLoc.geoPointOrNull(), toLoc.animationName) }
                }
            }

            override suspend fun moveWith(
                spatialElement: SpatialElementIfc,
                toLoc: LocationIfc,
                velocity: Double,
                movePriority: Int,
                suspensionName: String?
            ) {
                require(!isMoving) { "The entity_id = ${entity.id} is already moving" }
                require(currentLocation.isLocationEqualTo(spatialElement.currentLocation)) { "The location of the entity and the spatial element must be the same" }
                // The entity rides along with the spatial element: emit the entity's move.
                // (The inner move(spatialElement) does the delay, suppressed via inMoveDelay,
                // and does not itself emit a Move event.)
                val moveDuration = currentLocation.distanceTo(toLoc) / velocity
                emitAnimation {
                    AnimationEvent.MoveStarted(
                        time, entity.id,
                        fromX = currentLocation.x, fromY = currentLocation.y, toX = toLoc.x, toY = toLoc.y,
                        velocity = velocity, duration = moveDuration, arrivalTime = time + moveDuration,
                        fromZ = currentLocation.z, toZ = toLoc.z,
                        fromLocationName = currentLocation.animationStartName, toLocationName = toLoc.name,
                        waypoints = moveWaypoints(currentLocation, toLoc),
                        spatialModelName = currentLocation.spatialModel.name,
                        fromGeo = currentLocation.geoPointOrNull(), toGeo = toLoc.geoPointOrNull()
                    )
                }
                isMoving = true
                move(spatialElement, toLoc, velocity, movePriority, suspensionName)
                isMoving = false
                currentLocation = toLoc
                emitAnimation { AnimationEvent.MoveCompleted(time, entity.id, toLoc.x, toLoc.y, toLoc.z, toLoc.spatialModel.name, toLoc.geoPointOrNull(), toLoc.animationName) }
            }

            override suspend fun moveWith(
                movableResource: MovableResource,
                toLoc: LocationIfc,
                velocity: Double,
                movePriority: Int,
                suspensionName: String?
            ) {
                require(entity.isUsing(movableResource)) { "The entity is not using the movable resource. Thus, it cannot move with it." }
                movableResource.isTransporting = true
                moveWith(movableResource as SpatialElementIfc, toLoc, velocity, movePriority, suspensionName)
                movableResource.isTransporting = false
            }

            override suspend fun moveWith(
                movableResourceWithQ: MovableResourceWithQ,
                toLoc: LocationIfc,
                velocity: Double,
                movePriority: Int,
                suspensionName: String?
            ) {
                require(entity.isUsing(movableResourceWithQ)) { "The entity is not using the movable resource. Thus, it cannot move with it." }
                movableResourceWithQ.isTransporting = true
                moveWith(movableResourceWithQ as SpatialElementIfc, toLoc, velocity, movePriority, suspensionName)
                movableResourceWithQ.isTransporting = false
            }

            /** True while the process's termination releases its resources, which cannot wait for a depot's space. */
            private var myTerminationRelease = false

            /** True while a returning entity releases into the space reserved for it, which needs no other space. */
            internal var myReservedRelease = false

            /**
             *  Refuses a release of a take allocation that has no space at its depot: a free one, or the reservation
             *  the process's return was given and has already turned into a free one. Not while the process is being
             *  terminated, which returns the resource over the depot's spaces.
             */
            private fun requireDepotSpace(resource: Resource) {
                if (myTerminationRelease || myReservedRelease || model.isTerminatingEntities) return
                val depot = resource.depot ?: return
                if (!depot.depotPool.isMember(resource)) return
                depot.releaseProblem(resource)?.let {
                    throw IllegalArgumentException("Resource ${resource.name} cannot be released at depot ${depot.name}: $it")
                }
            }

            override fun release(allocation: Allocation, releasePriority: Int) {
                logger.trace { "r = ${model.currentReplicationNumber} : $time > BEGIN: RELEASE : entity_id = ${entity.id}: ${allocation.amount} units of ${allocation.myResource.name}" }
                requireDepotSpace(allocation.myResource)
                // we cannot assume that a resource has a queue; the release's priority orders the resumes of any
                // offer the release makes as it ends a loan
                val resource = allocation.myResource
                resource.myReleasePriority = releasePriority
                try {
                    resource.deallocate(allocation)
                } finally {
                    resource.myReleasePriority = RELEASE_PRIORITY
                }
                // get the queue from the allocation being released and process any waiting requests
                // note that the released amount may allow multiple requests to proceed
                // this may be a problem depending on how numAvailableUnits is defined
                if (!executive.isEnded) {
                    // The freed units are offered to every request that may want them: those naming
                    // the resource and those naming a pool it belongs to, in whichever queue they wait.
                    val pool = allocation.originatingPool
                    val detail = "released_by_entity_id=${entity.id}, allocation_id=${allocation.id}"
                    if (pool == null || pool is ResourcePool || pool is MovableResourcePool) {
                        allocation.myResource.offerFreedUnits(
                            releasePriority,
                            if (pool != null) ResumeSource.REQUEST_Q_RESOURCE_POOL_RELEASE
                            else ResumeSource.REQUEST_Q_RESOURCE_RELEASE,
                            detail,
                            alsoQueue = allocation.myQueue
                        )
                    } else {
                        // a guided transporter pool keeps its own accounting and wakes its own queue
                        allocation.myQueue.processWaitingRequestsForResource(
                            pool, releasePriority, ResumeSource.REQUEST_Q_RESOURCE_POOL_RELEASE, detail
                        )
                    }
                }
                logger.trace { "r = ${model.currentReplicationNumber} : $time > END : RELEASE: entity_id = ${entity.id} : allocation_id = ${allocation.id}" }

            }

            override fun release(resource: Resource, releasePriority: Int) {
                logger.trace {
                    "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} RELEASE all ${
                        entity.totalAmountAllocated(
                            resource
                        )
                    } units of ${resource.name} allocated in process, ($this)"
                }
                // get the allocations of this entity for this resource
                val list = resource.allocations(entity)
                for (allocation in list) {
                    release(allocation, releasePriority)
                }
            }

            override fun releaseAllResources(releasePriority: Int) {
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} RELEASE all units of every allocated resource in process, ($this)" }
                val rList = resourceAllocations.keys.toList()
                for (r in rList) {
                    release(r, releasePriority)
                }
            }

            override fun release(pooledAllocation: ResourcePoolAllocation, releasePriority: Int) {
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} RELEASE ${pooledAllocation.amount} units of ${pooledAllocation.resourcePool.name} in process, ($this)" }
                for (a in pooledAllocation.allocations) requireDepotSpace(a.myResource)
                // ask the resource pool to deallocate the resources
                val members = pooledAllocation.allocations.map { it.myResource }
                pooledAllocation.resourcePool.deallocate(pooledAllocation)
                // then offer each freed member to whoever is waiting for it, by any route
                if (!executive.isEnded) {
                    for (member in members.distinct()) {
                        member.offerFreedUnits(
                            releasePriority,
                            ResumeSource.REQUEST_Q_RESOURCE_POOL_RELEASE,
                            "released_by_entity_id=${entity.id}, pooled_allocation_id=${pooledAllocation.id}",
                            alsoQueue = pooledAllocation.queue
                        )
                    }
                }
            }

            override fun release(pooledAllocation: ResourcePoolAllocation, into: ResourcePool, releasePriority: Int) {
                val problem = pooledAllocation.releaseIntoProblem(into, ignoreSpace = myReservedRelease)
                require(problem == null) {
                    "The allocation of pool ${pooledAllocation.resourcePool.name} cannot be released into pool ${into.name}: $problem"
                }
                val from = pooledAllocation.resourcePool
                if (into === from) {
                    release(pooledAllocation, releasePriority)
                    return
                }
                logger.trace { "r = ${model.currentReplicationNumber} : $time > entity_id = ${entity.id} RELEASE ${pooledAllocation.amount} units of ${from.name} INTO ${into.name}, ($this)" }
                val members = pooledAllocation.allocations.map { it.myResource }.distinct()
                // the members leave first, so that no count of the old pool sees a member released but still listed
                for (member in members) {
                    from.leave(member)
                    from.leftDuringRun(member)
                }
                // loans are refused, so the deallocation offers nothing; a failure due at the release applies here
                for (member in members) member.myReleasePriority = releasePriority
                try {
                    from.deallocate(pooledAllocation)
                } finally {
                    for (member in members) member.myReleasePriority = RELEASE_PRIORITY
                }
                for (member in members) {
                    into.join(member)
                    into.joinedDuringRun(member)
                    from.emitMembershipChange(member, from.name, into.name)
                }
                if (!executive.isEnded) {
                    for (member in members) {
                        member.offerFreedUnits(
                            releasePriority,
                            ResumeSource.REQUEST_Q_RESOURCE_POOL_RELEASE,
                            "released_by_entity_id=${entity.id}, pooled_allocation_id=${pooledAllocation.id}, into_pool=${into.name}"
                        )
                    }
                }
            }

            override fun release(allocation: Allocation, into: MovableResourcePool, releasePriority: Int) {
                val problem = allocation.releaseIntoProblem(into, ignoreSpace = myReservedRelease)
                require(problem == null) {
                    "The allocation of ${allocation.myResource.name} cannot be released into pool ${into.name}: $problem"
                }
                val from = allocation.originatingPool as MovableResourcePool
                if (into === from) {
                    release(allocation, releasePriority)
                    return
                }
                val member = allocation.myResource as MovableResource
                from.leave(member)
                from.leftDuringRun(member)
                member.myReleasePriority = releasePriority
                try {
                    member.deallocate(allocation)
                } finally {
                    member.myReleasePriority = RELEASE_PRIORITY
                }
                into.join(member)
                member.adoptVelocitySource(into.currentVelocitySource)
                into.joinedDuringRun(member)
                from.emitMembershipChange(member, from.name, into.name)
                if (!executive.isEnded) {
                    member.offerFreedUnits(
                        releasePriority,
                        ResumeSource.REQUEST_Q_RESOURCE_POOL_RELEASE,
                        "released_by_entity_id=${entity.id}, allocation_id=${allocation.id}, into_pool=${into.name}"
                    )
                }
            }

            override fun isInDelay(name: String): Boolean =
                entity.currentProcess === this && entity.isScheduled &&
                        entity.currentSuspendType == SuspendType.DELAY && !inMoveDelay && !inYieldDelay &&
                        entity.currentSuspendName == name && (entity.myDelayEvent != null || entity.isDelayFrozen)

            /** What the entity is doing, in words, for the error when an interrupt finds it elsewhere. */
            private fun delayStateDescription(): String = when {
                entity.currentProcess !== this -> "it is not executing this process"
                entity.currentSuspendType == SuspendType.DELAY && inMoveDelay -> "it is moving"
                entity.currentSuspendType == SuspendType.DELAY && inYieldDelay -> "it is yielding"
                entity.currentSuspendType == SuspendType.DELAY -> "it is in delay '${entity.currentSuspendName}'"
                entity.currentSuspendType == SuspendType.NONE -> "it is not suspended"
                else -> "it is suspended (${entity.currentSuspendType}) as '${entity.currentSuspendName}'"
            }

            /**
             *  The process to interrupt, once it is known to be in the named delay, or null when that delay is
             *  already frozen by another interrupt, which is ignored with a warning.
             */
            private fun interruptTarget(process: KSLProcess, delayName: String): ProcessCoroutine? {
                require(this != process) { "A process cannot interrupt itself!" }
                val target = process as ProcessCoroutine
                check(target.isInDelay(delayName)) {
                    "r = ${model.currentReplicationNumber} : $time > cannot interrupt delay '$delayName' of " +
                            "entity_id = ${target.entity.id}: ${target.delayStateDescription()}. " +
                            "Check with isInDelay(\"$delayName\") before interrupting."
                }
                if (target.entity.myProcessInterruptActive) {
                    logger.warn {
                        "r = ${model.currentReplicationNumber} : $time > delay '$delayName' of entity_id = " +
                                "${target.entity.id} is already interrupted; this interrupt is ignored"
                    }
                    return null
                }
                return target
            }

            override suspend fun interruptDelay(
                process: KSLProcess,
                delayName: String,
                interruptTime: Double,
                interruptPriority: Int,
                postInterruptDelayTime: Double
            ) {
                require(interruptTime >= 0.0) { "The interrupt time must be >= 0.0" }
                require(postInterruptDelayTime >= 0.0) { "The post interrupt delay time must be >= 0.0" }
                val target = interruptTarget(process, delayName) ?: return
                holdDelayFor(target, restart = false, postTime = postInterruptDelayTime) { delay(interruptTime, interruptPriority) }
            }

            /**
             *  Holds the delay of [target] while [interruption] runs, as one reason among any others. A restart is
             *  recorded in the delay's frozen state, so it holds whichever reason ends last; an explicit [postTime]
             *  is used only if this interruption is the last reason to end. The hold ends also when this process is
             *  terminated mid-interruption, so the target is not left frozen.
             */
            private suspend fun holdDelayFor(
                target: KSLProcess,
                restart: Boolean,
                postTime: Double?,
                interruption: suspend KSLProcessBuilder.() -> Unit
            ) {
                val e = target.entity
                val token = e.currentDelayToken
                e.addFreezeReason(null, restart = restart)
                try {
                    this.interruption()
                } finally {
                    e.removeFreezeReason(null, postTime, token)
                }
            }

            override suspend fun interruptDelayAndRestart(
                process: KSLProcess,
                delayName: String,
                interruptTime: Double,
                interruptPriority: Int
            ) {
                require(interruptTime >= 0.0) { "The interrupt time must be >= 0.0" }
                val target = interruptTarget(process, delayName) ?: return
                // a restart asked for: it holds even if another reason, such as a failure, outlasts this interrupt
                holdDelayFor(target, restart = true, postTime = null) { delay(interruptTime, interruptPriority) }
            }

            override suspend fun interruptDelayAndContinue(
                process: KSLProcess,
                delayName: String,
                interruptTime: Double,
                interruptPriority: Int
            ) {
                val target = interruptTarget(process, delayName) ?: return
                // the time left, banked if a missing unit has already frozen the delay
                val remaining = target.entity.delayTimeLeft
                interruptDelay(target, delayName, interruptTime, interruptPriority, remaining)
            }

            override suspend fun interruptDelayWithProcess(
                process: KSLProcess,
                delayName: String,
                interruptingProcess: KSLProcess,
                interruptPriority: Int,
                postInterruptDelayTime: Double
            ) {
                require(this != interruptingProcess) { "This process cannot be used as the interrupting process" }
                require(interruptingProcess != process) { "The interrupting process cannot be the same as the process being interrupted" }
                require(postInterruptDelayTime >= 0.0) { "The post interrupt delay time must be >= 0.0" }
                val target = interruptTarget(process, delayName) ?: return
                holdDelayFor(target, restart = false, postTime = postInterruptDelayTime) {
                    waitFor(interruptingProcess, priority = interruptPriority)
                }
            }

            override suspend fun interruptDelayWithProcessAndRestart(
                process: KSLProcess,
                delayName: String,
                interruptingProcess: KSLProcess,
                interruptPriority: Int
            ) {
                require(this != interruptingProcess) { "This process cannot be used as the interrupting process" }
                require(interruptingProcess != process) { "The interrupting process cannot be the same as the process being interrupted" }
                val target = interruptTarget(process, delayName) ?: return
                // a restart asked for: it holds even if another reason, such as a failure, outlasts this interrupt
                holdDelayFor(target, restart = true, postTime = null) {
                    waitFor(interruptingProcess, priority = interruptPriority)
                }
            }

            override suspend fun interruptDelayWithProcessAndContinue(
                process: KSLProcess,
                delayName: String,
                interruptingProcess: KSLProcess,
                interruptPriority: Int
            ) {
                val target = interruptTarget(process, delayName) ?: return
                val remaining = target.entity.delayTimeLeft
                interruptDelayWithProcess(target, delayName, interruptingProcess, interruptPriority, remaining)
            }

            //TODO conveyor process commands

            override suspend fun requestConveyor(
                conveyor: Conveyor,
                entryLocation: String,
                numCellsNeeded: Int,
                requestPriority: Int,
                requestResumePriority: Int,
                suspensionName: String?
            ): ConveyorRequestIfc {
                require(entity.conveyorRequest == null) {
                    "Attempted to access ${conveyor.name} when already allocated to conveyor: ${entity.conveyorRequest?.conveyor?.name}." +
                            "An entity can access only one conveyor at a time. Use exit() to stop accessing a conveyor."
                }
                require(conveyor.entryLocations.contains(entryLocation)) {
                    "The location (${entryLocation}) " +
                            "is not an entry location for (${conveyor.name})"
                }
                require(numCellsNeeded >= 1) { "The amount of cells to allocate must be >= 1" }
                require(numCellsNeeded <= conveyor.maxEntityCellsAllowed) {
                    "The entity requested more cells ($numCellsNeeded) than " +
                            "the allowed maximum (${conveyor.maxEntityCellsAllowed}) for for conveyor (${conveyor.name}"
                }
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.ACCESS
                logger.trace { "r = ${model.currentReplicationNumber} : $time > BEGIN : REQUEST CONVEYOR : entity_id = ${entity.id} : requesting $numCellsNeeded cells of ${conveyor.name} : suspension name = $currentSuspendName" }
                // schedules the conveyor to receive the request for cells at the current time ordered by request priority
                val conveyorRequest = conveyor.receiveEntity(
                    entity,
                    numCellsNeeded,
                    entryLocation,
                    requestPriority,
                    requestResumePriority
                )
                emitAnimation { AnimationEvent.ConveyorAccessRequested(time, entity.id, conveyor.name, entryLocation) }
                // Animation: if the entry cell can't be entered now (occupied/blocked), the entity will
                // wait at the entry location — emit a blocked event so a renderer can show it.
                if (conveyor.entryCells[entryLocation]?.isUnavailable == true) {
                    emitAnimation { AnimationEvent.ConveyorEntryBlocked(time, entity.id, conveyor.name, entryLocation) }
                }
                // holds the entity until the entry cell is blocked for entry; until then the request is pending, and
                // a termination of the entity withdraws it
                entity.myPendingConveyorRequest = conveyorRequest
                inConveyorHold = true
                hold(
                    conveyor.myAccessingHoldQ,
                    suspensionName = "$suspensionName:requestConveyor():HoldForCells:${conveyor.myAccessingHoldQ.name}"
                )
                inConveyorHold = false
                // ensure that the entity remembers that it is now "using" the conveyor
                entity.myPendingConveyorRequest = null
                entity.conveyorRequest = conveyorRequest
                // entity via the request now blocks (controls) the access cell for entry
                logger.trace { "r = ${model.currentReplicationNumber} : $time > REQUEST CONVEYOR : entity_id = ${entity.id} : BLOCKING ENTRY CELL: suspension name = $currentSuspendName" }
                conveyorRequest.blockEntryLocation()
                logger.trace { "r = ${model.currentReplicationNumber} : $time > END : REQUEST CONVEYOR : entity_id = ${entity.id} : suspension name = $currentSuspendName" }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
                return conveyorRequest
            }

            override suspend fun rideConveyor(
                conveyorRequest: ConveyorRequestIfc,
                destination: String,
                ridePriority: Int,
                suspensionName: String?
            ): Double {
                require(entity.conveyorRequest != null) {
                    "Attempted to ride without having requested the conveyor. The entity.conveyorRequest property was null."
                }
                require(entity.conveyorRequest == conveyorRequest) {
                    "Attempted to ride without owning the supplied conveyor request. \n" +
                            "Entity Request was ${entity.conveyorRequest?.asString()} \n" +
                            "Supplied Request was ${conveyorRequest.asString()}"
                }
                require(conveyorRequest.isBlockingEntry || conveyorRequest.isBlockingExit)
                { "The supplied request is not blocking an entry or exit location" }
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.RIDE
                val conveyor = conveyorRequest.conveyor
                val origin = conveyorRequest.currentLocation
                require(conveyor.isReachable(origin, destination))
                { "The destination (${destination}) is not reachable from entry location (${origin})" }
                if (conveyorRequest.isBlockingEntry) {
                    require(conveyor.canRide(origin, destination, conveyorRequest.numCellsNeeded)) {
                        "The destination (${destination}) is closer to the entry location (${origin}) than the " +
                                "${conveyorRequest.numCellsNeeded} cells the item needs on (${conveyor.name}). " +
                                "Use Conveyor.canRide() to check a ride before asking for it."
                    }
                }
                logger.trace { "r = ${model.currentReplicationNumber} : $time > BEGIN: RIDE CONVEYOR : entity_id = ${entity.id} : conveyor (${conveyor.name}) : from $origin to $destination : suspension name = $currentSuspendName" }
                // schedules the need to ride the conveyor
                conveyor.scheduleConveyAction(conveyorRequest as Conveyor.ConveyorRequest, destination, ridePriority)
                emitAnimation { AnimationEvent.ConveyorRideStarted(time, entity.id, conveyor.name, origin, destination) }
                isMoving = true
                // holds here while request rides on the conveyor
                val timeStarted = time
                inConveyorHold = true
                hold(
                    conveyor.myRidingHoldQ,
                    suspensionName = "$suspensionName:rideConveyor():HOLD DURING RIDE:${conveyor.myRidingHoldQ.name}"
                )
                inConveyorHold = false
                isMoving = false
                emitAnimation { AnimationEvent.ConveyorDestinationReached(time, entity.id, conveyor.name, destination) }
//                if (destination is LocationIfc) { //TODO
//                    currentLocation = destination
//                }
                logger.trace { "r = ${model.currentReplicationNumber} : $time > END: RIDE CONVEYOR : entity_id = ${entity.id} : conveyor (${conveyor.name}) : from $origin to $destination : suspension name = $currentSuspendName" }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
                return (time - timeStarted)
            }

            override suspend fun exitConveyor(
                conveyorRequest: ConveyorRequestIfc,
                exitPriority: Int,
                suspensionName: String?
            ) {
                require(entity.conveyorRequest != null) { "The entity attempted to exit without using the conveyor." }
                require(entity.conveyorRequest == conveyorRequest) { "The exiting entity does not own the supplied conveyor request" }
                require(conveyorRequest.isBlockingEntry || conveyorRequest.isBlockingExit)
                { "The supplied request is not blocking an entry (${conveyorRequest.isBlockingEntry}) or exit (${conveyorRequest.isBlockingExit}) location" }
                currentSuspendName = suspensionName
                currentSuspendType = SuspendType.EXIT
                val conveyor = conveyorRequest.conveyor
                logger.trace { "r = ${model.currentReplicationNumber} : $time > BEGIN: EXIT CONVEYOR : entity_id = ${entity.id} : conveyor = ${conveyor.name} : suspension name = $currentSuspendName" }
                // an entity that never rode has no item to move off the conveyor; its cells are released at once
                val leavingFromEntry = conveyorRequest.isBlockingEntry
                // schedules the need to exit the conveyor
                conveyor.scheduleExitAction(conveyorRequest as Conveyor.ConveyorRequest, exitPriority)
                val exitLocation = conveyorRequest.currentLocation
                if (!leavingFromEntry) {
                    isMoving = true
                    // hold here while entity exits the conveyor
                    inConveyorHold = true
                    hold(conveyor.myExitingHoldQ, suspensionName = "$suspensionName:EXIT:${conveyor.myExitingHoldQ.name}")
                    inConveyorHold = false
                    isMoving = false
                }
                entity.conveyorRequest = null
                emitAnimation { AnimationEvent.ConveyorExited(time, entity.id, conveyor.name, exitLocation) }
                logger.trace { "r = ${model.currentReplicationNumber} : $time > END: EXIT CONVEYOR : entity_id = ${entity.id} : conveyor = ${conveyor.name} : suspension name = $currentSuspendName" }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
            }

            override suspend fun transferTo(
                conveyorRequest: ConveyorRequestIfc,
                nextConveyor: Conveyor,
                entryLocation: String,
                exitPriority: Int,
                requestPriority: Int,
                requestResumePriority: Int,
                suspensionName: String?
            ): ConveyorRequestIfc {
                require(conveyorRequest.conveyor != nextConveyor) { "The current conveyor cannot be the same as the conveyor being transferred to" }
                require(nextConveyor.entryLocations.contains(entryLocation)) {
                    "The location (${entryLocation}) " +
                            "is not an entry location for (${nextConveyor.name})"
                }
                require(entity.conveyorRequest != null) { "The entity attempted to transfer without using a conveyor." }
                require(entity.conveyorRequest == conveyorRequest) { "The transferring entity does not own the supplied conveyor request" }
                require(conveyorRequest.isBlockingExit)
                { "The supplied request is not blocking an exit (${conveyorRequest.isBlockingExit}) location" }
                require(conveyorRequest.destination != null) { "The entity has not reached its destination on its current conveyor." }
                require(conveyorRequest.destination == entryLocation) { "The exit location of the current conveyor does not correspond to an entry location on the next conveyor" }
                currentSuspendName = suspensionName
                logger.trace { "r = ${model.currentReplicationNumber} : $time > BEGIN: TRANSFER : entity_id = ${entity.id} : from conveyor = ${conveyorRequest.conveyor} to conveyor = ${nextConveyor.name} : suspension name = $currentSuspendName" }
                // create the transfer entity for the transfer process
                val te = CTransferEntity(
                    nextConveyor, entryLocation, conveyorRequest.numCellsNeeded,
                    requestPriority, requestResumePriority, suspensionName
                )
                // the entity owns what the transfer asks for or holds until the next conveyor's request is its own
                te.worksFor = entity
                entity.myTransferHelper = te
                //tell the current entity to wait for the transfer to occur, waitFor activates the transfer process
                waitFor(te.transferProcess, suspensionName = suspensionName)
                // the transfer process should be completed, get the request from the transfer entity
                val tr = te.transferRequest
                // the item's move off its current conveyor is its move onto the next one: it leaves only when it
                // can land there, and it lands as it rides, without another move to enter
                (conveyorRequest as Conveyor.ConveyorRequest).myTransferTo = tr
                tr.myArrivesByTransfer = true
                // tell the entity to exit its current conveyor
                exitConveyor(exitPriority)
                // update the request so that it uses the original entity, not the transfer entity
                tr.entity = entity
                // make the entity use the new request; it owns it directly now, not through the transfer
                entity.conveyorRequest = tr
                entity.myTransferHelper = null
                logger.trace { "r = ${model.currentReplicationNumber} : $time > END: TRANSFER CONVEYOR : entity_id = ${entity.id} : conveyor = ${nextConveyor.name} : suspension name = $currentSuspendName" }
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
                // return the new request
                return tr
            }

            /**
             *  This function is called from the Kotlin coroutine resumeWith() function
             *  after a KSL process completes.  If the completing process has processes
             *  that are blocked (until) its completion, then those processes are notified
             *  that the completing process has completed (successfully).  The blocked
             *  processes can then react accordingly.
             */
            private fun notifyBlockedCompletionListenersOfCompletion() {
                // push completion notification to suspended entities
                if (blockedUntilCompletionListeners != null) {
                    for (blockedProcess in blockedUntilCompletionListeners!!) {
                        // call the blocked process with the reference to the completing process
                        blockedProcess.blockingUntilProcessCompleted(this)
                    }
                }
            }

            /**
             *   This function is called when a completing process has processes that are blocked
             *   (until) completion. This function handles what the **blocked** process should do
             *   when the process it is waiting on completes. The functionality in this routine
             *   applied to the blocked process.  The behavior is to resume if all processes
             *   for which this process was blocked for have completed. If so, it resumes itself.
             */
            private fun blockingUntilProcessCompleted(completedProcess: ProcessCoroutine) {
                // ***** we are inside the blocked process *****
                if (blockingUntilCompletedSet != null) {
                    // completed process is completed so remove it from set that this process is blocking for
                    blockingUntilCompletedSet!!.remove(completedProcess)
                    // if all have completed, we can resume
                    if (blockingUntilCompletedSet!!.isEmpty()) {
                        // all processes that this process was blocked for have completed
                        // this process can resume
                        if (isSuspended && entity.isBlockedUntilCompletion) {
                            entity.scheduleResumeProcess(
                                priority = resumptionPriority,
                                source = ResumeSource.BLOCK_UNTIL_PROCESS_COMPLETED,
                                detail = "completed_process=${completedProcess.name}"
                            )
                        }
                    }
                }
            }

            /**
             *  This function is called from within the internal Kotlin coroutine library when the
             *  coroutine has completed. That is, the coroutine has reached it end and returned
             *  a value from its last suspension point (or returned). The result indicates if the coroutine stopped successfully
             *  or with a failure. After this call occurs the coroutine is done.
             */
            override fun resumeWith(result: Result<Unit>) {
                //TODO the coroutine resumeWith function

                // Resumes the execution of the corresponding coroutine passing a successful or failed result
                // as the return value of the last suspension point.
                logger.trace { "r = ${model.currentReplicationNumber} : $time > The coroutine process ${this@ProcessCoroutine} completed with result = $result" }
                result.onSuccess {
                    state.complete()
                    // check if the current process was activated (called) by other process in a waitFor
                    if (callingProcess != null) {
                        // it had a calling process
                        // the calling process must be suspended for it to be resumed
                        // if it was not suspended then it may have been terminated
                        if (callingProcess!!.isSuspended) {
                            // schedules calling process to resume at the current time
                            callingProcess!!.entity.scheduleResumeProcess(
                                source = ResumeSource.WAIT_FOR_CALLED_PROCESS,
                                detail = "completed_process=${this@ProcessCoroutine.name}"
                            )
                        }
                        // called process is completed. it no longer can have calling process
                        callingProcess = null
                    }
                    // notify any blocked completion listeners that the current process completed
                    notifyBlockedCompletionListenersOfCompletion()
                    afterSuccessfulProcessCompletion(this)
                }.onFailure {
                    if (it is ProcessTerminatedException) {
                        emitAnimation { AnimationEvent.EntityTerminated(time, entity.id) }
                        // check if the current process was activated (called) by other process in a waitFor
                        // if so, then because this process was terminated with an exception, we should terminate its caller
                        if (callingProcess != null) {
                            // in here means that this process was called by another process
                            // the calling process must be suspended if it was the caller, but just in case I am checking
                            if (callingProcess!!.isSuspended) {
                                // make the calling process think that it has not called
                                // this is to prevent the calling process from trying to re-terminate the called process
                                // When it is terminated
                                callingProcess!!.calledProcess = null
                                // since the calling process is suspended, it will be in the suspendedEntities list
                                // termination, leaves it in the list
                                // thus terminated entities may be in the suspendedEntities list
                                callingProcess!!.terminate()
                            }
                            callingProcess = null
                        }
                        //commenting allows sub-process to finish
                        // uncommented causes sub-process to terminate
                        // if the main process is waiting on a called process, then terminate that process also
                        if (calledProcess != null) {
                            // the main process has been terminated. We need to terminate the process
                            // that it is waiting on.  That is, it's calledProcess
                            // the called process should be suspended, but just in case I am checking
                            if (calledProcess!!.isSuspended) {
                                // the called process has a calling process, that's the process that
                                // is right now, in this method, being terminated. We set its reference
                                // to null so that when the called process is terminated, it does not
                                // try to terminate its calling process, which has already terminated
                                calledProcess!!.callingProcess = null
                                // now terminate the sub-process
                                // since the called process is suspended, it will be in the suspendedEntities list
                                // thus terminated entities may be in the suspendedEntities list
                                calledProcess!!.terminate()
                            } else if (calledProcess!!.isCreated) {
                                // not started yet: its start is cancelled, so that it does not run with no one
                                // waiting for it
                                calledProcess!!.callingProcess = null
                                calledProcess!!.cancelActivation()
                            }
                            calledProcess = null
                        }
                        // need to terminate any processes that are blocking until its completion via blockUntilCompleted() calls
                        // this terminates any "child" processes that are blocking first and then the parent
                        if (blockedUntilCompletionListeners != null) {
                            for (blockedProcess in blockedUntilCompletionListeners!!) {
                                // call the blocked process with notification of termination
                                if (blockedProcess.isSuspended) {
                                    //println("terminating process $p")
                                    // since the blocked process is suspended, it will be in the suspendedEntities list
                                    // thus terminated entities may be in the suspendedEntities list
                                    blockedProcess.terminate()
                                }
                            }
                            blockedUntilCompletionListeners!!.clear()
                            blockedUntilCompletionListeners = null
                        }
                        afterTerminatedProcessCompletion()
                        handleTerminatedProcess(this)
                        if (it.afterTermination != null) {
                            it.afterTermination.invoke(this@Entity)
                        }
                    } else {
                        // some other exception, rethrow it
                        throw it
                    }
                }
            }

            /**
             *  Gives up the entity's conveyors at its termination: its own request, granted or pending, and, for a
             *  transfer in progress, what the transfer has asked for or holds on the next conveyor. The references
             *  are cleared first, so a second call does nothing; once the run has ended nothing is withdrawn, since
             *  the conveyors start afresh at the next replication.
             */
            private fun leaveConveyors() {
                val helper = entity.myTransferHelper
                entity.myTransferHelper = null
                val request = (entity.conveyorRequest ?: entity.myPendingConveyorRequest) as Conveyor.ConveyorRequest?
                entity.conveyorRequest = null
                entity.myPendingConveyorRequest = null
                if (executive.isEnded) {
                    return
                }
                // the request on the conveyor the entity is on, or is waiting for
                request?.conveyor?.withdraw(request)
                // what a transfer in progress has asked for, or holds, on the next conveyor
                helper?.abandonTransfer()
            }

            /**
             *  Frees the guided transporters of the entity at its termination, before its resources are released, so
             *  that no transporter is offered to a pool still carrying it or waiting to wake it: a journey that names
             *  it as its waiter is left with none, and it is taken off every transporter it is aboard, which moves on
             *  empty if it carries nothing else. Returns the guided transporters it holds, whose pools apply their idle
             *  rule after the release, as at an ordinary release. Once the run has ended, only the records are cleared.
             */
            private fun leaveGuidedJourneys(): List<Pair<ksl.modeling.guidedpath.GuidedTransporter, ksl.modeling.guidedpath.GuidedTransporterPoolWithQ>> {
                val journey = entity.myJourney
                entity.myJourney = null
                val aboard = entity.myAboard.toList()
                if (executive.isEnded) {
                    entity.myAboard.clear()
                    return emptyList()
                }
                if (journey != null && journey.journeyWait?.waiter === entity) journey.journeyWait = null
                for (transporter in aboard) {
                    transporter.alight(entity)
                    transporter.loadLeftMidJourney()
                }
                entity.myAboard.clear()
                // A transporter shown loading or unloading for the entity is shown as it actually is: the delay
                // that showed it so ended with the process, before the line that would have said otherwise.
                val held = entity.resourceAllocations.values.flatten()
                    .mapNotNull { it.myResource as? ksl.modeling.guidedpath.GuidedTransporter }
                for (transporter in (held + aboard).distinct()) {
                    transporter.system.emitTransporterState(transporter, transporter.transporterState)
                }
                return entity.resourceAllocations.values.flatten().mapNotNull { a ->
                    val pool = a.originatingPool as? ksl.modeling.guidedpath.GuidedTransporterPoolWithQ
                    val transporter = a.myResource as? ksl.modeling.guidedpath.GuidedTransporter
                    if (pool != null && transporter != null) transporter to pool else null
                }
            }

            /**
             *  Frees the fleet of the terminated entity. A transport task not yet collected is taken off the board
             *  and cancelled, and a vehicle committed to it is released; a load aboard is taken off where the vehicle
             *  is and its task cancelled. A ride is taken out of the stop's line, or the rider off the vehicle, with
             *  no boarding or alighting counted. Runs after [leaveGuidedJourneys], which has already taken a load
             *  off a guided transporter that carries it. Once the run has ended, only the records are cleared.
             */
            private fun leaveFleet() {
                val tasks = entity.myFleetTasks.toList()
                val rides = entity.myRides.toList()
                entity.myFleetTasks.clear()
                entity.myRides.clear()
                if (executive.isEnded) return
                for (task in tasks) {
                    val vehicle = task.carriedBy
                    if (task.state == ksl.modeling.fleet.TaskState.IN_PROGRESS && vehicle != null &&
                        vehicle.body.manifest.contains(entity)
                    ) {
                        vehicle.body.alight(entity)
                    }
                    task.dispatcher.withdrawTerminated(task)
                }
                for (ride in rides) {
                    val vehicle = ride.carriedBy
                    if (vehicle == null) {
                        ride.stop.leave(ride)
                    } else if (!ride.hasAlighted) {
                        if (vehicle.body.manifest.contains(entity)) vehicle.body.alight(entity)
                        vehicle.rideAlighted(ride)
                        ride.hasAlighted = true
                    }
                }
            }

            /**
             *  Ends any move the terminated process was making. The flags the move set are cleared, on the entity and
             *  on a spatial element it was moving (a movable resource, which other entities go on to use). A move
             *  changes location only on arrival, so a move cut short leaves the element where it set out.
             */
            private fun endMoves() {
                isMoving = false
                val moved = myMovedElement ?: return
                myMovedElement = null
                moved.isMoving = false
                // the animation was told the move would arrive; it is told the move ended where the element stands
                val captured = model.animationSink.captureSpec?.captures(
                    ksl.animation.ElementKind.MOVABLE_RESOURCE, moved.spatialName
                ) ?: true
                if (captured && !executive.isEnded) {
                    val at = moved.currentLocation
                    emitAnimation { AnimationEvent.SpatialElementMoveCompleted(time, moved.spatialName, at.x, at.y, at.z, at.spatialModel.name, at.geoPointOrNull(), at.animationName) }
                }
                if (moved is ksl.modeling.spatial.MovableResource) {
                    moved.isMovingEmpty = false
                    moved.isTransporting = false
                }
            }

            /**
             *  Ends, where they stand, the journeys of the movable resources the terminated entity holds, whether it
             *  or a process it called was driving, so that its release frees none still on its way. Once the run
             *  has ended nothing moves.
             */
            private fun leaveDrivenResources() {
                if (executive.isEnded) return
                for (allocation in entity.resourceAllocations.values.flatten()) {
                    when (val r = allocation.myResource) {
                        is ksl.modeling.spatial.MovableResource -> r.holderTerminated(entity)
                        is ksl.modeling.agent.MovableAgentResource -> r.holderTerminated(entity)
                    }
                }
            }

            /**
             *  Ends every blockage this terminated process started, waking the entities it blocks. Once the
             *  replication's events have ended it wakes no one: the blocked entities are being terminated too, each
             *  leaving the blockage as it ends.
             */
            private fun endBlockagesOfTerminatedProcess() {
                val active = myActiveBlockages?.toList() ?: return
                for (blockage in active) {
                    if (blockage.isActive && blockage.isStartedBy(this)) {
                        blockage.end(this, this@Entity, wakeBlocked = !executive.isEnded)
                    }
                }
            }

            /** This method is called from resumeWith to clean up the entity when
             *  the process has been terminated.
             *
             *  If the entity is executing a process and the process is suspended, then
             *  the process routine is terminated. This causes the currently suspended
             *  process to exit, essentially with an error condition.  No further
             *  processing within the process will execute. The process ends (is terminated).
             *  All resources that the entity has allocated will be deallocated.  If the entity was
             *  waiting in a queue, the entity is removed from the queue and no statistics
             *  are collected on its queueing.  If the entity is experiencing a delay,
             *  then the event associated with the delay is cancelled.
             *
             *  Finally the entity itself is released: unbound from the terminated process, its
             *  suspension-kind fields cleared, and moved to the process-ended state, which is what
             *  allows the hooks that run after this -- handleTerminatedProcess() and the
             *  afterTermination callback -- to give it a new process.
             *
             *  If the entity has additional processes in
             *  its process sequence they are not automatically executed. If the user
             *  requires specific behavior to occur for the entity after termination, then
             *  the user should override the Entity's handleTerminatedProcess() function to
             *  supply specific logic.
             */
            private fun afterTerminatedProcessCompletion() {
                endMoves()
                val guided = leaveGuidedJourneys()
                leaveFleet()
                leaveDrivenResources()
                if (hasAllocations) {
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > Process $this was terminated for Entity $entity releasing all resources." }
                    myTerminationRelease = true
                    try {
                        releaseAllResources()
                    } finally {
                        myTerminationRelease = false
                    }
                }
                // as at an ordinary release of a guided transporter: with nothing waiting, its pool's idle rule decides
                for ((transporter, pool) in guided) pool.disposeIfUnwanted(transporter)
                // And the guide-path space, for the same reason and with the same shape. Done
                // before the isQueued branch below only because that branch may remove the entity
                // from the very HoldQueue it is waiting in for space; either order is correct, and
                // this one keeps the guide path's own bookkeeping closest to the resource layer's.
                if (usesZoneSpace) {
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > Process $this was terminated for Entity $entity releasing all guide-path space." }
                    releaseAllZones()
                }
                if (isUsingCrossing) {
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > Process $this was terminated for Entity $entity leaving all crossings." }
                    leaveAllCrossings()
                }
                // And the conveyors: what the entity waits for, holds or covers on a conveyor, and what a transfer in
                // progress has asked for or holds on the next, is given up in the instant of the termination.
                leaveConveyors()
                // a blockage the terminated process started ends with it: nothing else could end it, and the
                // entities it blocks would wait for good
                endBlockagesOfTerminatedProcess()
                if (isQueued) {
                    //remove it from its queue with no stats
                    @Suppress("UNCHECKED_CAST")
                    // since this is an entity, it must be in a HoldQueue which must hold EntityType.Entity
                    val q = queue!! as Queue<Entity>
                    q.remove(entity, false)
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > Process $this was terminated for Entity $entity removed from queue ${q.name} ." }
                }
                // Independent of the queue: a model may hold the entity in a queue of its own while it delays, and a
                // delay event left on the calendar would resume the dead process when it fires.
                if (myDelayEvent?.isScheduled == true) {
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > Process $this was terminated for Entity $entity delay event was cancelled." }
                    myDelayEvent?.cancel = true
                }
                // a resume scheduled for the dead process will be dropped as stale; it is no longer pending
                myPendingResume = null
                // a terminated delay is over, and nothing that froze it may reschedule it
                myDelayEvent = null
                resetFreezeState()
                myDelayReport = null
                myDelayMode = DelayMode.FREEZE
                // Release the entity itself, not only its entanglements. Successful completion clears
                // the binding in afterSuccessfulProcessCompletion; termination must do the same, and
                // must also leave the suspended state that the exception unwound from -- otherwise the
                // entity is stuck: bound to a dead process, and in a state that will not accept
                // schedule(). The currentSuspend* fields are reset here because the unwind skips every
                // suspending function's own reset, so without this the entity would run its next
                // process while still reporting the suspension kind of the process that died.
                // Deliberately last: the branches above read isQueued and isScheduled, which are
                // entity-state predicates. Note this@Entity.state -- an unqualified state here is the
                // coroutine's ProcessState, and would compile.
                myCurrentProcess = null
                currentSuspendName = null
                currentSuspendType = SuspendType.NONE
                this@Entity.state.processEnded()
            }

            override fun toString(): String {
                return "Process(id=$id, name='$name', state = ${state.processStateName})"
            }

            private inner class DelayAction : EventAction<Nothing>() {
                override fun action(event: KSLEvent<Nothing>) {
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > EVENT : *** EXECUTING ... : event_id = ${event.id} : DelayAction : entity_id = ${entity.id} : suspension name = $currentSuspendName: BEFORE resume()" }
                    resumeContinuation()
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > EVENT : *** COMPLETED! : event_id = ${event.id} : DelayAction : entity_id = ${entity.id} : suspension name = $currentSuspendName: AFTER resume()" }
                }
            }

            private abstract inner class ProcessState(val processStateName: String) {

                open fun start() {
                    errorMessage("start process")
                }

                open fun suspend() {
                    errorMessage("suspend process")
                }

                open fun resume() {
                    errorMessage("resume process")
                }

                /**
                 *  @param afterTermination a function to invoke after the process is successfully terminated
                 */
                open fun terminate(afterTermination: ((entity: Entity) -> Unit)? = null) {
                    errorMessage("terminate process")
                }

                open fun complete() {
                    errorMessage("complete process")
                }

                private fun errorMessage(routineName: String) {
                    val sb = StringBuilder()
                    sb.appendLine()
                    sb.append("Tried to $routineName  ")
                    sb.append("${this@ProcessCoroutine}")
                    sb.append(" from an illegal state: ")
                    sb.append(state.processStateName)
                    sb.appendLine()
                    sb.append("for Entity: ${this@Entity}")
                    throw IllegalStateException(sb.toString())
                }
            }

            private inner class Created : ProcessState("Created") {
                override fun start() {
                    myCurrentProcess = this@ProcessCoroutine
                    isActivated = true
                    state = running
                    // this starts the coroutine for the first time, because I used createCoroutineUnintercepted()
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > ProcessCoroutine.Created.start() : entity_id = ${entity.id} : ---> resuming initial continuation = $continuation" }
                    processStartTime = time
                    continuation?.resume(Unit)
                }
            }

            private inner class Running : ProcessState("Running") {
                override fun suspend() {
                    //capture suspended entities here
                    suspendedEntities.add(entity)
                    state = suspended
                }

                override fun complete() {
                    state = completed
                    processCompletionTime = time
                }
            }

            private inner class Suspended : ProcessState("Suspended") {
                override fun resume() {
                    state = running
                    //un-capture suspended entities here
                    suspendedEntities.remove(entity)
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > ProcessCoroutine.Suspended.resume() : entity_id = ${entity.id} : suspension name = $currentSuspendName : resuming..." }
                    logger.trace { "r = ${model.currentReplicationNumber} :       > ProcessCoroutine.Suspended.resume() : entity_id = ${entity.id} : *** before COROUTINE RESUME *** : process = (${this@ProcessCoroutine})" }
                    logger.trace { "r = ${model.currentReplicationNumber} :       > ProcessCoroutine.Suspended.resume() : entity_id = ${entity.id} : ---> before resuming continuation = $continuation" }
                    continuation?.resume(Unit)
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > ProcessCoroutine.Suspended.resume() : entity_id = ${entity.id} : ---> after resuming continuation = $continuation" }
                    //                    logger.trace { "r = ${model.currentReplicationNumber} : $time > ProcessCoroutine.Suspended.resume() : entity_id = ${entity.id}: *** after COROUTINE RESUME ***: continuation = ${continuation}"}
                    //                    logger.trace { "r = ${model.currentReplicationNumber} : $time > ProcessCoroutine.Suspended.resume() : entity_id = ${entity.id}: suspension name = $currentSuspendName: resumed" }
                }

                /**
                 *  @param afterTermination a function to invoke after the process is successfully terminated
                 */
                override fun terminate(afterTermination: ((entity: Entity) -> Unit)?) {
                    state = terminated
                    //un-capture suspended entities here
                    suspendedEntities.remove(entity)
                    if (blockingUntilCompletedSet != null) {
                        // note that the termination of any process for which it was blocking will have caused its termination
                        // if this process was blocking until other processes completed, then its termination
                        // should cause it to not be blocking and thus its set should be cleared
                        blockingUntilCompletedSet!!.clear()
                        blockingUntilCompletedSet = null
                    }
                    logger.trace { "r = ${model.currentReplicationNumber} : $time > ProcessCoroutine.Suspended.terminate() : entity_id = ${entity.id} terminated process, (${this@ProcessCoroutine}) ..." }
                    //resume with exception
//                    continuation?.resumeWith(Result.failure(ProcessTerminatedException())) // same as below
                    continuation?.resumeWithException(ProcessTerminatedException(afterTermination))
                }
            }

            private inner class Terminated : ProcessState("Terminated")

            private inner class Completed : ProcessState("Completed")
        }

        /**
         *  An abstraction that represents a general suspension point within a process. Suspensions are
         *  one-shot. That is, once resumed they cannot be used again unless passed through
         *  the suspend(suspension: Suspension) function for a KSLProcess.
         *
         *  To be useful, a suspension must be used as an argument of the suspend(suspension: Suspension) function for a KSLProcess.
         *  The main purpose of this class is to better facilitate process interaction coordination between
         *  entities that must suspend and resume each other to try to make the interaction less error-prone.
         *
         *  @param name the name of the suspension. Useful for debugging and
         *  tracking of suspensions. Defaults to null. If null, a useful name is created based on its identity.
         *  @param type the type of suspension. By default, this is the general type, SuspendType.SUSPEND.
         */
        inner class Suspension(
            name: String? = null,
            val type: SuspendType = SuspendType.SUSPEND
        ) : IdentityIfc by Identity(name) {

            private val myEntity: Entity = this@Entity

            /**
             * The entity that is suspended. This property is set by
             * the suspend(suspension: Suspension) function before the entity suspends
             */
            private var suspendedEntity: Entity? = null

            internal fun suspending(suspendingEntity: Entity) {
                require(suspendingEntity == myEntity) { "The suspension $this is not associated with the suspending entity: ${suspendingEntity.id}" }
                isResumed = false
                isAbandoned = false
                myTimedGroup = null
                myTimedOut = false
                suspendedEntity = suspendingEntity
            }

            /** The wait of a suspendForOrTimeout using this suspension; null for an untimed suspendFor. */
            internal var myTimedGroup: WaitGroup? = null

            /** True when the last wait on this suspension ended because its time limit ran out. */
            private var myTimedOut: Boolean = false

            /**
             *  Ends the link to the suspended entity because the wait's time limit ran out. The
             *  suspension is neither resumed nor abandoned: a later resume() by its holder fails, and
             *  isSuspended, which is now false, is the check the holder makes first.
             */
            internal fun endLinkOnTimeout() {
                suspendedEntity = null
                myTimedOut = true
            }

            /**
             *  True indicates that the suspension is suspending for the associated entity.
             */
            val isSuspended: Boolean
                get() = suspendedEntity != null

            /**
             *  A suspension is once only. Once done it cannot be reused.
             *  This flag indicates if the suspension has occurred and been resumed.
             *  True means that the resumption has occurred. False means that
             *  the resumption has not yet occurred.  This flag is set to false
             *  internally by the suspend(suspension: Suspension) function when
             *  the suspension is used.  Once the suspension has been resumed, this property
             *  remains true, unless the suspension is passed again through the suspend(suspension: Suspension) function
             */
            var isResumed: Boolean = false
                private set

            /**
             *  True indicates that the entity's process ended at this suspension point by some path
             *  other than resumption, so nothing is waiting on the suspension any more. Distinct from
             *  isResumed, which means the wait completed normally, and distinct from a suspension that
             *  has never been used. Resuming an abandoned suspension is not an error; it is dropped and
             *  logged. The flag is cleared when the suspension is used again.
             */
            var isAbandoned: Boolean = false
                private set

            /**
             *  True when resume() would wake the process waiting on this suspension: a process is suspended on it,
             *  it has not already been resumed, and the replication's events have not ended. False otherwise, when
             *  resume() either fails (nothing waits on it, it was already resumed, or the replication's events have
             *  ended, as in `replicationEnded()`) or does nothing (its process was terminated at it, or the
             *  replication's entities are being terminated). Check it before resuming.
             */
            val canResume: Boolean
                get() = !isResumed && !isAbandoned && suspendedEntity != null && !isRunEnded

            /**
             *  Causes the suspension to be resumed at the current time (i.e. without any delay).
             *  Errors will result if the suspension is not associated with a suspending entity
             *  via the suspend(suspension: Suspension) function or if the suspension has already
             *  been resumed. If the suspension was abandoned because its entity's process ended at
             *  this suspension point, the resumption is dropped and logged rather than treated as an
             *  error: whoever holds the suspension cannot be expected to know that the waiting process
             *  was terminated. Once the replication's events have ended, a resume is dropped the same way while the
             *  entities are terminated, and refused with an exception before the termination (as from
             *  `replicationEnded()`), timed or not: nothing can be resumed then.
             *
             * @param priority the priority associated with the resume. Can be used
             * to order resumptions that occur at the same time.
             */
            internal fun resume(priority: Int = RESUME_PRIORITY) {
                require(!isResumed) { "The suspension with label $label and type $type associated with entity ${myEntity.name} has already been resumed." }
                if (isAbandoned) {
                    logger.warn { "r = ${model.currentReplicationNumber} : $time > RESUME DROPPED : the suspension with label $label and type $type was abandoned because entity ${myEntity.name} (id = ${myEntity.id}) ended its process at this suspension point. Nothing was waiting on it." }
                    return
                }
                require(suspendedEntity != null) {
                    if (myTimedOut) {
                        "The suspension with label $label and type $type associated with entity ${myEntity.name} cannot be resumed: " +
                            "the wait on it timed out, so nothing is suspended on it any more. Check isSuspended before resuming."
                    } else {
                        "The suspension with label $label and type $type associated with entity ${myEntity.name} is not associated with a suspended entity."
                    }
                }
                if (isRunEnded) {
                    // As any wake-up asked for once the replication's events have ended, timed or not: dropped
                    // while its entities are terminated, and left for the termination to abandon; a misuse at any
                    // other time (from replicationEnded(), say), which would otherwise mark it resumed for nothing.
                    if (model.isTerminatingEntities) {
                        logger.warn { "r = ${model.currentReplicationNumber} : $time > RESUME DROPPED : the suspension with label $label and type $type was resumed while the replication's entities are terminated." }
                        return
                    }
                    throw IllegalStateException(
                        "The suspension with label $label and type $type associated with entity ${myEntity.name} cannot be " +
                            "resumed: the replication's events have ended, and the entity is about to be terminated. " +
                            "Resume it before the end of the replication. Check canResume before resuming."
                    )
                }
                val group = myTimedGroup
                if (group != null) {
                    group.claim(null, Unit, ResumeSource.SUSPENSION_OBJECT, priority)
                } else {
                    suspendedEntity?.scheduleResumeProcess(
                        priority = priority,
                        source = ResumeSource.SUSPENSION_OBJECT,
                        detail = "suspension_id=$id, label=$label, type=$type"
                    )
                }
                isResumed = true
                suspendedEntity = null
            }

            /**
             *  Ends the association with the suspending entity without marking the suspension as
             *  resumed. Called when a process ends at this suspension point by some path other than
             *  resumption -- termination, or any other exception unwinding through it. Leaving
             *  isResumed false keeps a terminated wait distinguishable from a completed one and
             *  allows the suspension to be used again by a later process. The isAbandoned flag is
             *  what lets a later resume() tell this case apart from a suspension that was never used,
             *  which remains an error.
             */
            internal fun abandon() {
                if (suspendedEntity != null) {
                    isAbandoned = true
                    suspendedEntity = null
                }
            }

            override fun toString(): String {
                val sb = StringBuilder()
                sb.appendLine("Suspension: id = $id, label = $label, type = $type, done = $isResumed for entity (id = ${myEntity.id}, name = ${myEntity.name}")
                return sb.toString()
            }
        }

        /**
         *  A blockage is like a semaphore or lock. A blockage can be used
         *  to block (suspend) other entities while they wait for the blockage
         *  to be cleared.  The user can mark process code with the start of a blockage
         *  and a subsequent end of the blockage. While the entity that creates the blockage
         *  is within the blocking code, other entities can be made to wait until the
         *  blockage is cleared.  Only the entity that creates the blockage can start and clear it.
         *  A started blockage must be cleared before the end of the process routine that contains
         *  it; otherwise, an exception will occur. Thus, blockages that are started must always
         *  be cleared, for example with `clearBlockage` in a finally block; at the end of a replication,
         *  when the entity is terminated, the wake-ups that clearing asks for are dropped. A process
         *  terminated with a blockage it started ends that blockage. The primary purpose of this construct is to facilitate process
         *  interaction between entities. Using blockages should be preferred over raw suspend/resume
         *  usage and even the use of Suspension instances.
         */
        inner class Blockage(
            name: String? = null
        ) : IdentityIfc by Identity(name) {
            private val myEntity: Entity = this@Entity

            private val myBlockedEntities = mutableListOf<Entity>()
            private var myBlockingProcess: KSLProcess? = null

            var isCreated: Boolean = true
                private set
            var isActive: Boolean = false
                private set
            var isCompleted: Boolean = false
                private set
            val hasBlockedEntities: Boolean
                get() = myBlockedEntities.isNotEmpty()

            /**
             *  Cause the blockage to indicate that it is active.
             */
            internal fun start(process: KSLProcess, starter: Entity) {
                require(!isActive) { "The blockage ($name) was already active." }
                require(starter == myEntity) { "The entity (${starter.name}) starting the blockage must be its associated entity (${myEntity.name}) that created it." }
                myBlockingProcess = process
                isCreated = false
                isCompleted = false
                isActive = true
                // add the blockage to the entity's management list
                if (myActiveBlockages == null) {
                    myActiveBlockages = mutableListOf()
                }
                myActiveBlockages?.add(this)
            }

            /**
             *  Usage: Add the entity to the blockage and then suspend the entity.
             *  Called from ProcessCoroutine before the entity is suspended.
             */
            internal fun addBlockedEntity(entity: Entity) {
                require(isActive) { "Blockage ($name): Tried to add an entity ${entity.name} to an inactive blockage." }
                require(entity != myEntity) { "The entity ${entity.name} tried to block itself." }
                require(!myBlockedEntities.contains(entity)) { "The entity ${entity.name} is already blocked by the blockage ($name)" }
                myBlockedEntities.add(entity)
            }

            /**
             *  Usage: Removes the entity from the blockage
             *  Called from ProcessCoroutine after the entity is resumed
             */
            internal fun removeBlockedEntity(entity: Entity) {
                myBlockedEntities.remove(entity)
            }

            /** True when [process] started this blockage. */
            internal fun isStartedBy(process: KSLProcess): Boolean = myBlockingProcess == process

            internal fun end(process: KSLProcess, ender: Entity, priority: Int = RESUME_PRIORITY, wakeBlocked: Boolean = true) {
                require(myBlockingProcess == process) { "The process (${myBlockingProcess?.name}) that started the blockage was not the same process attempting to end it." }
                require(isActive) { "The blockage ($name) cannot be ended because it is not active." }
                require(ender == myEntity) { "The entity (${ender.name}) clearing the blockage must be its associated entity (${myEntity.name}) that created it." }
                require(myActiveBlockages != null) { "The entity (${ender.name}) did not have any active blockages to end in ${process.name}" }
                isCompleted = true
                isActive = false
                myBlockingProcess = null
                // once the replication's events have ended no resume can be scheduled; the blocked entities leave as
                // they are terminated
                if (wakeBlocked) {
                    for (blockedEntity in myBlockedEntities) {
                        blockedEntity.scheduleResumeProcess(
                            priority = priority,
                            source = ResumeSource.BLOCKAGE_END,
                            detail = "blockage=$name, blocking_entity_id=${myEntity.id}"
                        )
                        //the entities are responsible for removing themselves using the removeBlockedEntity() function after resuming
                    }
                }
                // remove the blockage from the entity's management list
                if (myActiveBlockages != null) {
                    // this must be true due to the require() check
                    myActiveBlockages?.remove(this)
                    // if there are no more active blockages, we can get rid of the list
                    if (myActiveBlockages!!.isEmpty()) {
                        myActiveBlockages = null
                    }
                }
            }
        }

        /**
         *  A BlockingTask is a task that takes time to complete
         *  and will block the process of an entity that will
         *  wait for it to complete.
         *  @param name the name of the task
         */
        abstract inner class BlockingTask(
            name: String? = null
        ) : IdentityIfc by Identity(name) {
            internal val blockage = Blockage(name)
        }

        /**
         * A BlockingActivity is an activity that may block other
         * entities as they wait for the activity's delay to complete.
         * @param activityTime the time duration of the activity
         * @param activityPriority the priority associated with the time duration
         * @param name the name of the activity
         */
        open inner class BlockingActivity(
            val activityTime: GetValueIfc,
            val activityPriority: Int = DELAY_PRIORITY,
            name: String? = null
        ) : BlockingTask(name) {

            /**
             * A BlockingActivity is an activity that may block other
             * entities as they wait for the activity's delay to complete.
             * @param activityTime the time duration of the activity
             * @param activityPriority the priority associated with the time duration
             * @param name the name of the activity
             */
            constructor(
                activityTime: Double,
                activityPriority: Int = DELAY_PRIORITY,
                name: String? = null
            ) : this(ConstantRV(activityTime), activityPriority, name) {
                require(activityTime >= 0.0) { "The activity time must be >= 0.0" }
            }
        }

        /**
         *  A BlockingResourceUsage represents the usage of a resource
         *  that may block other entities while its usage occurs.
         *  Equivalent to: seize(), delay(), release()
         *
         *  @param amountNeeded the number of units of the resource needed for the request.
         *   The default is 1 unit.
         *  @param resource the resource from which the units are being requested.
         *  @param seizePriority the priority of the request. This is meant to inform any allocation mechanism for
         *  requests that may be competing for the resource.
         *  @param delayDuration, the length of time required before the process continues executing, must not be negative and
         *  must be finite.
         *  @param delayPriority, since the delay is scheduled, a priority can be used to determine the order of events for
         *  delays that might be scheduled to complete at the same time.
         *  @param queue the queue that will hold the entity if the amount needed cannot immediately be supplied by the resource. If the queue
         *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
         *  prior to the calling use.
         */
        inner class BlockingResourceUsage(
            val resource: Resource,
            val amountNeeded: Int = 1,
            val seizePriority: Int = SEIZE_PRIORITY,
            delayDuration: Double,
            delayPriority: Int = DELAY_PRIORITY,
            val queue: RequestQ,
            name: String? = null
        ) : BlockingActivity(delayDuration, delayPriority, name) {

            constructor(
                resource: ResourceWithQ,
                amountNeeded: Int = 1,
                seizePriority: Int = SEIZE_PRIORITY,
                delayDuration: Double,
                delayPriority: Int = DELAY_PRIORITY,
                name: String? = null
            ) : this(
                resource,
                amountNeeded,
                seizePriority,
                delayDuration,
                delayPriority,
                resource.myWaitingQ,
                name
            )
        }

        /**
         *  A BlockingResourcePoolUsage represents the usage of a pool of resources
         *  that may block other entities while the usage occurs.
         *  Equivalent to: seize(), delay(), release()
         *
         *  @param amountNeeded the number of units of the resource needed for the request.
         *   The default is 1 unit.
         *  @param resourcePool the resource from which the units are being requested.
         *  @param seizePriority the priority of the request. This is meant to inform any allocation mechanism for
         *  requests that may be competing for the resource.
         *  @param delayDuration, the length of time required before the process continues executing, must not be negative and
         *  must be finite.
         *  @param delayPriority, since the delay is scheduled, a priority can be used to determine the order of events for
         *  delays that might be scheduled to complete at the same time.
         *  @param queue the queue that will hold the entity if the amount needed cannot immediately be supplied by the resource. If the queue
         *  is priority based (i.e. uses a ranked queue discipline) the user should set the entity's priority attribute for use in ranking the queue
         *  prior to the calling use.
         */
        inner class BlockingResourcePoolUsage(
            val resourcePool: ResourcePool,
            val amountNeeded: Int = 1,
            val seizePriority: Int = SEIZE_PRIORITY,
            delayDuration: Double,
            delayPriority: Int = DELAY_PRIORITY,
            val queue: RequestQ,
            name: String? = null
        ) : BlockingActivity(delayDuration, delayPriority, name) {

            constructor(
                resourcePool: ResourcePoolWithQ,
                amountNeeded: Int = 1,
                seizePriority: Int = SEIZE_PRIORITY,
                delayDuration: Double,
                delayPriority: Int = DELAY_PRIORITY,
                name: String? = null
            ) : this(
                resourcePool,
                amountNeeded,
                seizePriority,
                delayDuration,
                delayPriority,
                resourcePool.myWaitingQ,
                name
            )
        }

        /**
         *  Represents the movement of the entity from the specified location to the specified location at
         *  the supplied velocity.  This wraps the movement within a blockage which will cause
         *  entities that are waiting for the movement to complete to block (suspend) until
         *  the movement is completed.
         *
         *  If the entity is not currently at [fromLoc] then its
         *  current location is quietly set to [fromLoc], without movement before the move commences.
         *  To move directly from the current location, use moveTo().
         *  @param fromLoc, the location from which the entity is supposed to move
         *  @param toLoc the location to which the entity is supposed to move
         *  @param velocity the velocity associated with the movement
         *  @param movePriority, since the move is scheduled, a priority can be used to determine the order of events for
         *  moves that might be scheduled to complete at the same time.
         */
        inner class BlockingMovement(
            val fromLoc: LocationIfc,
            val toLoc: LocationIfc,
            val velocity: GetValueIfc = this@Entity.velocity,
            val movePriority: Int = MOVE_PRIORITY,
            name: String? = null
        ) : BlockingTask(name) {

            /**
             *  Represents the movement of the entity from the specified location to the specified location at
             *  the supplied velocity.  This wraps the movement within a blockage which will cause
             *  entities that are waiting for the movement to complete to block (suspend) until
             *  the movement is completed.
             *
             *  If the entity is not currently at [fromLoc] then its
             *  current location is quietly set to [fromLoc], without movement before the move commences.
             *  @param fromLoc, the location from which the entity is supposed to move
             *  @param toLoc the location to which the entity is supposed to move
             *  @param velocity the velocity associated with the movement, must be greater than 0.0
             *  @param movePriority, since the move is scheduled, a priority can be used to determine the order of events for
             *  moves that might be scheduled to complete at the same time.
             */
            constructor(
                fromLoc: LocationIfc,
                toLoc: LocationIfc,
                velocity: Double,
                movePriority: Int = MOVE_PRIORITY,
                name: String? = null
            ) : this(fromLoc, toLoc, ConstantRV(velocity), movePriority, name) {
                require(velocity > 0.0) { "The velocity must be > 0.0" }
            }

            /**
             *  Represents the movement of the entity from the specified location to the specified location at
             *  the supplied velocity.  This wraps the movement within a blockage which will cause
             *  entities that are waiting for the movement to complete to block (suspend) until
             *  the movement is completed.
             *
             *  The current location of the entity is used at the origin location.
             *  @param toLoc the location to which the entity is supposed to move
             *  @param velocity the velocity associated with the movement, must be greater than 0.0
             *  @param movePriority, since the move is scheduled, a priority can be used to determine the order of events for
             *  moves that might be scheduled to complete at the same time.
             */
            constructor(
                toLoc: LocationIfc,
                velocity: GetValueIfc = this@Entity.velocity,
                movePriority: Int = MOVE_PRIORITY,
                name: String? = null
            ) : this(this@Entity.currentLocation, toLoc, velocity, movePriority, name)

            /**
             *  Represents the movement of the entity from the specified location to the specified location at
             *  the supplied velocity.  This wraps the movement within a blockage which will cause
             *  entities that are waiting for the movement to complete to block (suspend) until
             *  the movement is completed.
             *
             *  The current location of the entity is used at the origin location.
             *  @param toLoc the location to which the entity is supposed to move
             *  @param velocity the velocity associated with the movement, must be greater than 0.0
             *  @param movePriority, since the move is scheduled, a priority can be used to determine the order of events for
             *  moves that might be scheduled to complete at the same time.
             */
            constructor(
                toLoc: LocationIfc,
                velocity: Double,
                movePriority: Int = MOVE_PRIORITY,
                name: String? = null
            ) : this(this@Entity.currentLocation, toLoc, velocity, movePriority, name) {
                require(velocity > 0.0) { "The velocity must be > 0.0" }
            }
        }
    }

    open inner class BatchingEntity<T : BatchingEntity<T>>(
        val batchesIncludeSelf: Boolean = true,
        aName: String? = null
    ) : Entity(aName) {
        internal val myBatches: MutableMap<String, MutableList<T>> = mutableMapOf()
        val batches: Map<String, List<T>>
            get() = myBatches

        fun clearBatches() {
            myBatches.clear()
        }

        fun clearBatch(batchName: String) {
            myBatches.remove(batchName)?.clear()
        }

        operator fun get(name: String): List<T> {
            return myBatches[name] ?: emptyList()
        }

        operator fun contains(name: String): Boolean {
            return myBatches.containsKey(name)
        }

        internal fun addBatch(batchName: String, batch: List<T>) {
            if (batchName !in myBatches) {
                myBatches[batchName] = mutableListOf()
            }
            myBatches[batchName]!!.addAll(batch)
        }

    }

    internal inner class CTransferEntity(
        nextConveyor: Conveyor,
        entryLocation: String,
        numCellsNeeded: Int = 1,
        requestPriority: Int = CONVEYOR_REQUEST_PRIORITY,
        requestResumePriority: Int = RESUME_PRIORITY,
        suspensionName: String? = null
    ) : Entity() {
        lateinit var transferRequest: Conveyor.ConveyorRequest

        /** The entity whose transfer this helper makes. */
        internal var worksFor: Entity? = null

        /** The entity this helper works for was terminated before the helper started. */
        private var myIsAbandoned = false

        val transferProcess = process {
            // the entity it works for has gone: nothing to ask for
            if (myIsAbandoned) return@process
            val r = requestConveyor(
                nextConveyor,
                entryLocation, numCellsNeeded, requestPriority,
                requestResumePriority, suspensionName
            )
            transferRequest = r as Conveyor.ConveyorRequest
        }

        /**
         *  The entity this helper works for was terminated: whatever the helper asked for or holds is given up. A
         *  helper waiting for the next conveyor's entry was terminated with the entity, and withdrew its request
         *  itself; one not yet started will ask for nothing; one done gives up the request it obtained, which was
         *  still its own.
         */
        internal fun abandonTransfer() {
            myIsAbandoned = true
            if (isSuspended) {
                terminateProcess()
                return
            }
            val made = conveyorRequest as Conveyor.ConveyorRequest?
            if (made != null && made.entity === this) {
                made.conveyor.withdraw(made)
            }
        }
    }

    companion object {

        /**
         *  The default queuing priority. By default, it is KSLEvent.MEDIUM_PRIORITY.
         */
        const val QUEUE_PRIORITY : Int = KSLEvent.MEDIUM_PRIORITY

        /**
         *  The default priority for seizing resources. The default is KSLEvent.VERY_HIGH_PRIORITY
         */
        const val SEIZE_PRIORITY : Int = KSLEvent.HIGH_PRIORITY

        /**
         *  The default priority for requesting movable resources. The default is KSLEvent.HIGH_PRIORITY
         */
        const val TRANSPORT_REQUEST_PRIORITY : Int = KSLEvent.MEDIUM_HIGH_PRIORITY

        /**
         *  The default priority for requesting conveyor cells. The default is KSLEvent.HIGH_PRIORITY
         */
        const val CONVEYOR_REQUEST_PRIORITY : Int = KSLEvent.MEDIUM_HIGH_PRIORITY

        /**
         *  The default priority for releasing conveyor cells. The default is KSLEvent.VERY_HIGH_PRIORITY + 9.
         *  This makes the priority slightly less than very high.
         */
        const val CONVEYOR_EXIT_PRIORITY : Int = KSLEvent.HIGH_PRIORITY + 9

        /**
         *  The default priority for time delays. The default is KSLEvent.MEDIUM_PRIORITY
         */
        const val DELAY_PRIORITY : Int = KSLEvent.MEDIUM_PRIORITY

        /**
         *  The default priority for move delays. The default is KSLEvent.MEDIUM_PRIORITY
         */
        const val MOVE_PRIORITY : Int = KSLEvent.MEDIUM_PRIORITY

        /**
         *  The default priority for queueing for signals. By default, it is KSLEvent.MEDIUM_PRIORITY.
         */
        const val WAIT_FOR_PRIORITY : Int = KSLEvent.MEDIUM_PRIORITY

        /**
         *  The default priority for resuming suspends. By default, it is KSLEvent.VERY_HIGH_PRIORITY - 10.
         */
        const val RESUME_PRIORITY : Int = KSLEvent.VERY_HIGH_PRIORITY

        /**
         *  The default priority for resuming suspends. By default, it is KSLEvent.VERY_VERY_HIGH_PRIORITY - 9.
         *  This makes the priority slightly higher than VERY_VERY_HIGH.
         */
        const val RELEASE_PRIORITY : Int = KSLEvent.VERY_HIGH_PRIORITY - 9

        /**
         *  The default priority of the timer that ends a wait with a time limit when nothing else has.
         *  It is KSLEvent.LOW_PRIORITY - 1: after events at the default priority and after yields, and
         *  before warm-up and the end of the replication. So an event at the deadline that would end the
         *  wait does so, by default, before the timer runs out.
         */
        const val TIMEOUT_PRIORITY : Int = KSLEvent.LOW_PRIORITY - 1

        /**
         *  The default priority for interrupt delays. The default is KSLEvent.MEDIUM_PRIORITY
         */
        const val INTERRUPT_PRIORITY : Int = KSLEvent.MEDIUM_PRIORITY

        /**
         *  The default priority for yielding control to the executive. The default is KSLEvent.LOW_PRIORITY.
         */
        const val YIELD_PRIORITY : Int = KSLEvent.MEDIUM_LOW_PRIORITY

        /**
         *  The default priority for resuming from a blockage. The default is KSLEvent.VERY_HIGH_PRIORITY -10
         */
        const val BLOCKAGE_PRIORITY : Int = KSLEvent.HIGH_PRIORITY - 10

        /**
         *  The default priority for a guided path transporter re-attempting its claim on a zone
         *  that has just been released. The default is KSLEvent.HIGH_PRIORITY - 1.
         *
         *  The value is chosen relative to two neighbours. It is a higher priority than
         *  MOVE_PRIORITY so that a woken transporter settles its claim before other transporters
         *  finish traversals at the same instant, which is what keeps the order in which a zone is
         *  freed and re-claimed observable and reproducible. It is a lower priority than
         *  RESUME_PRIORITY so that it never preempts a process resumption already in flight. It is
         *  one step ahead of SEIZE_PRIORITY so that space is settled before resource seizes at the
         *  same instant read transporter state.
         */
        const val ZONE_CLAIM_PRIORITY : Int = KSLEvent.HIGH_PRIORITY - 1

        val logger: KLogger = KotlinLogging.logger {}
    }
}
