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
package ksl.modeling.nhpp

import ksl.controls.ControlType
import ksl.controls.KSLControl
import ksl.modeling.elements.*
import ksl.modeling.elements.EventGenerator.Companion.EVENT_PRIORITY
import ksl.simulation.KSLEvent
import ksl.simulation.ModelElement
import ksl.utilities.GetValueIfc
import ksl.utilities.random.rvariable.ConstantRV

/**
 * @param parent the parent
 * @param generatorAction   the listener for generation
 * @param nhpp the non-homogeneous Poisson process
 * @param maxNumberOfEvents A long that supplies the maximum number of events to
 * generate. Each time an event is to be scheduled the maximum number of
 * events is checked. If the maximum has been reached, then the generator is
 * turned off. The default is Long.MAX_VALUE. This parameter cannot be
 * Long.MAX_VALUE when the time until next always returns a value of 0.0
 * @param timeOfTheLastEvent A double that supplies a time to stop generating
 * events. When the generator is created, this variable is used to set the
 * ending time of the generator. Each time an event is to be scheduled the
 * ending time is checked. If the time of the next event is past this time,
 * then the generator is turned off and the event won't be scheduled. The
 * default is Double.POSITIVE_INFINITY.
 * @param name the name of the generator
 */
open class NHPPEventGenerator (
    parent: ModelElement,
    override var generatorAction: GeneratorActionIfc?,
    nhpp: NHPPTimeBtwEventRV,
    maxNumberOfEvents: Long = Long.MAX_VALUE,
    timeOfTheLastEvent: Double = Double.POSITIVE_INFINITY,
    name: String? = null
) : ModelElement(parent, name), EventGeneratorIfc, EventGeneratorInitializationCIfc {

    init {
        require(maxNumberOfEvents >= 0) { "The maximum number of events to generate was < 0!" }
        require(timeOfTheLastEvent >= 0) { "The time of the last event was < 0!" }
    }

    /**
     * @param parent the parent
     * @param generatorAction   the listener for generation
     * @param rateFunction the rate function
     * @param streamNum the stream number for the underlying NHPP
     * @param lastRate  the last rate
     * @param maxNumberOfEvents A long that supplies the maximum number of events to
     * generate. Each time an event is to be scheduled the maximum number of
     * events is checked. If the maximum has been reached, then the generator is
     * turned off. The default is Long.MAX_VALUE. This parameter cannot be
     * Long.MAX_VALUE when the time until next always returns a value of 0.0
     * @param timeOfTheLastEvent A double that supplies a time to stop generating
     * events. When the generator is created, this variable is used to set the
     * ending time of the generator. Each time an event is to be scheduled the
     * ending time is checked. If the time of the next event is past this time,
     * then the generator is turned off and the event won't be scheduled. The
     * default is Double.POSITIVE_INFINITY.
     * @param name the name of the generator
     */
    constructor(
        parent: ModelElement,
        generatorAction: GeneratorActionIfc?,
        rateFunction: InvertibleCumulativeRateFunctionIfc,
        streamNum: Int = 0,
        lastRate: Double = Double.NaN,
        maxNumberOfEvents: Long = Long.MAX_VALUE,
        timeOfTheLastEvent: Double = Double.POSITIVE_INFINITY,
        name: String? = null
    ) : this(parent, generatorAction,
        NHPPTimeBtwEventRV(parent, rateFunction, lastRate, streamNum),
        maxNumberOfEvents, timeOfTheLastEvent, name
    )

    private var myMaxNumEvents: Long = maxNumberOfEvents

    override var maximumNumberOfEvents: Long
        get() = myMaxNumEvents
        set(value) {
            require(value >= 0) { "The maximum number of events to generate was < 0!" }
            startForReplication()
            myMaxNumEvents = value
        }

    private var myInitialMaxNumEvents: Long = maxNumberOfEvents

    override var initialMaximumNumberOfEvents: Long
        get() = myInitialMaxNumEvents
        set(value) {
            require(model.isNotRunning) {"The model must not be running when changing the initial maximum number of events."}
            require(value >= 0) { "The initial maximum number of events to generate was < 0!" }
            myInitialMaxNumEvents = value
        }

    protected var myNHPPRV : NHPPTimeBtwEventRV = nhpp

    init {
        nhpp.rateMultiplierListener = ::rateMultiplierChanged
    }

    /**
     *  Multiplies every rate of the arrival process for the current replication; see
     *  [NHPPTimeBtwEventRV.rateMultiplier]. Set in an `initialize()` override, it applies from the first
     *  event: one the generator has already scheduled by then is rescheduled from the same random draw. It
     *  returns to 1 after each replication.
     */
    var rateMultiplier: Double
        get() = myNHPPRV.rateMultiplier
        set(value) {
            myNHPPRV.rateMultiplier = value
        }

    /**
     *  Multiplies every rate of the arrival process in every replication: with a scale of s, arrivals follow s
     *  times the rate function (and s times the last rate, if there is one). It combines with the per-replication
     *  [rateMultiplier]: the rate in force is rateScale × rateMultiplier × λ(t). Set it before the run, directly or
     *  as a control from a run configuration (the key is the generator's name and "rateScale", so name the
     *  generator to keep the key stable); setting it again replaces the value. Unlike [rateMultiplier] it is not
     *  reset after a replication. It must be positive and finite and cannot change while the model runs;
     *  [canSetRateScale] says whether a value can be set now.
     */
    @set:KSLControl(controlType = ControlType.DOUBLE, lowerBound = Double.MIN_VALUE)
    var rateScale: Double
        get() = myNHPPRV.rateScale
        set(value) {
            require(model.isNotRunning) { "The rate scale of $name cannot change while the model is running" }
            require(value > 0.0 && value.isFinite()) { "The rate scale of $name must be positive and finite: $value" }
            myNHPPRV.rateScale = value
        }

    /** Whether [rateScale] can be set to [value] now: the model is not running and the value is positive and finite. */
    fun canSetRateScale(value: Double): Boolean = model.isNotRunning && value > 0.0 && value.isFinite()

    /**
     *  Redraws the time to the next event when it was drawn at the current instant, whether or not its event was
     *  placed: a gap that ran past the end of the replication, or past the ending time, may not do so at the new rate.
     */
    private fun rateMultiplierChanged(previousMultiplier: Double) {
        if (myAwaitsStart) {
            // the first gap is drawn at the new rate
            startForReplication()
            return
        }
        if (isSuspended) return
        if (!myTurnedOffByGap) {
            val event = myNextEvent ?: return
            if (isDone || event.cancel || event.timeCreated != time) return
            // an event that has already happened is not the next one
            if (!event.isScheduled && event.time <= time) return
        }
        val t = myNHPPRV.redrawWithCurrentMultiplier(previousMultiplier) ?: return
        if (myTurnedOffByGap) {
            turnBackOnAfterGap()
        } else if (isEventPending) {
            myNextEvent!!.cancel = true
        }
        scheduleAfterGap(t)
    }

    /** True while the generator is off only because the last gap drawn ran past the ending time. */
    private var myTurnedOffByGap = false

    /** What [isStarted] was before the last gap drawn turned the generator off. */
    private var myStartedBeforeGap = false

    /** When the event that the last gap placed past the ending time would have happened. */
    private var myTimePastEnd = Double.NaN

    /** Turns the generator off because its next event, at [eventTime], is past the ending time. */
    private fun turnOffForGapUntil(eventTime: Double) {
        val alreadyOff = isDone
        myStartedBeforeGap = isStarted
        turnOffGenerator()
        myTurnedOffByGap = !alreadyOff
        myTimePastEnd = eventTime
    }

    /** Undoes [turnOffForGapUntil]. */
    private fun turnBackOnAfterGap() {
        myTurnedOffByGap = false
        isDone = false
        isStarted = myStartedBeforeGap
    }

    /** Schedules the next event after the gap [t] just drawn, or turns the generator off when it is past the ending time. */
    private fun scheduleAfterGap(t: Double) {
        myNextGapDrawn = true
        if (t + time > endingTime) turnOffForGapUntil(t + time)
        if (!isDone && !isSuspended) {
            myNextEvent = myEventHandler.schedule(t, priority = eventPriority)
        }
    }

    protected val myTimeBtwEvents: GetValueIfc
        get() = myNHPPRV

    /**
     *  Allows the changing of the rate function only if the
     *  model is not running.
     */
    var rateFunction: InvertibleCumulativeRateFunctionIfc
        get() = myNHPPRV.rateFunction
        set(value) {
            myNHPPRV.rateFunction = value
        }

    /**
     *  Can be used to supply logic to invoke when the generator's
     *  ending time is finite and the generator is turned off.
     */
    override var endGeneratorAction: EndGeneratorActionIfc? = null

    /**
     * Determines the priority of the event generator's events The default is
     * DEFAULT_PRIORITY - 1 A lower number implies higher priority.
     */
    var eventPriority : Int = EVENT_PRIORITY

    /**
     * The time to stop generating in the current replication. A change takes effect at once and lasts only for the
     * current replication: each replication starts with [initialEndingTime]. A time before the current time turns
     * the generator off. Otherwise the end moves to the new time: an event pending after it is taken back, and an
     * event taken back or not placed because it was past the old time happens after all when it is not past the new
     * one. Once the generator has ended, it stays ended.
     */
    override var endingTime: Double = timeOfTheLastEvent
        set(value) {
            require(value >= 0.0) { "The ending time was < 0.0!" }
            startForReplication()
            if (value < time) {
                turnOffGenerator()
            } else {// now set the time to turn off
                field = value
                endingTimeChanged()
            }
        }

    /** The event that ends the generator at its ending time, or null when the ending time is not finite. */
    private var myEndEvent: KSLEvent<Nothing>? = null

    /** True from the generator's start for the replication until it ends: while a new ending time moves the end. */
    private var myEndIsAhead = false

    /** Moves the end to the new ending time, and takes back or brings back the next event as that asks. */
    private fun endingTimeChanged() {
        if (!myEndIsAhead || model.isNotRunning || executive.isEnded) return
        myEndEvent?.let { if (it.isScheduled) it.cancel = true }
        myEndEvent = if (endingTime.isFinite()) schedule(this::endGeneratorAction, endingTime - time) else null
        if (isEventPending && myNextEvent!!.time > endingTime) {
            turnOffForGapUntil(myNextEvent!!.time)
        } else if (myTurnedOffByGap && !isSuspended && myTimePastEnd <= endingTime) {
            turnBackOnAfterGap()
            myNextEvent = myEventHandler.schedule(myTimePastEnd - time, priority = eventPriority)
        }
    }

    /**
     * The ending time that every replication starts with. It can be changed only between simulation runs, not
     * while the model is running. To change the ending time during a replication, use [endingTime].
     */
    @set:KSLControl(
        controlType = ControlType.DOUBLE,
        name = "initialEndingTime",
        lowerBound = 0.0
    )
    override var initialEndingTime: Double = timeOfTheLastEvent
        set(value) {
            require(model.isNotRunning) { "The model should not be running when changing the initial ending time of the generator." }
            require(value >= 0.0) { "The time until last was < 0.0!" }
            field = value
        }

    /**
     * The next event to be executed for the generator
     */
    private var myNextEvent: KSLEvent<Nothing>? = null

    /**
     * Whether the generator starts by itself at the beginning of every replication. By default, this option is
     * true. It can be changed only between simulation runs, not while the model is running, and it remains at
     * the set value until changed again. To start or stop the generator during a replication, use
     * [turnOnGenerator] or [turnOffGenerator].
     */
    @set:KSLControl(
        controlType = ControlType.BOOLEAN,
        name = "startOnInitializeOption",
    )
    override var startOnInitializeOption : Boolean = true
        set(value) {
            require(model.isNotRunning) { "The model should not be running when changing whether the generator starts on initialization." }
            field = value
        }

    private val myEventHandler: EventHandler = EventHandler()

    /**
     * indicates whether the generator has been started (turned on)
     */
    override var isStarted : Boolean = false
        protected set

    // now set the time to turn off

    /**
     * The number of events currently generated during the replication
     */
    override var eventCount: Long = 0
        protected set

    override fun turnOnGenerator(t: Double) {
        if (!myIsReplicating || executive.isEnded) {
            return
        }
        startForReplication()
        if (isSuspended) {
            return
        }
        if (isDone) {
            return
        }
        if (myMaxNumEvents == 0L) {
            return
        }
        if (eventCount >= myMaxNumEvents) {
            return
        }
        if (myNextEvent != null) {
            return
        }
        isStarted = true
        myRestartAtNextEvent = true
        scheduleFirstEvent(t)
    }

    /** Set when the generator is turned on with a given time until its first event: at that event the
     *  nonhomogeneous process is moved to the event's time before the next time between events is drawn. */
    private var myRestartAtNextEvent = false

    override fun turnOffGenerator() {
        startForReplication()
        myTurnedOffByGap = false
        isDone = true
        isStarted = false
        if (myNextEvent != null) {
            if (myNextEvent!!.isScheduled) {
                myNextEvent!!.cancel = true
            }
        }
    }

    // must be scheduled and not canceled to be pending
    override val isEventPending: Boolean
        get() = if (myNextEvent == null) {
            false
        } else {
            // must be scheduled and not canceled to be pending
            myNextEvent!!.isScheduled && !myNextEvent!!.cancel
        }

    override fun suspend() {
        startForReplication()
        isSuspended = true
        if (myNextEvent != null) {
            if (myNextEvent!!.isScheduled) {
                myNextEvent!!.cancel = true
            }
        }
    }

    /**
     * Whether the generator has been suspended
     */
    override var isSuspended: Boolean = false
        protected set

    override fun resume() {
        if (isSuspended && myIsReplicating && !executive.isEnded) {
            isSuspended = false
            // a gap that ran past the ending time is redrawn, as one that did not is
            if (myTurnedOffByGap) turnBackOnAfterGap()
            // the process runs from now, not from where it was suspended
            myNHPPRV.restartAtCurrentTime()
            // get the time until next event
            scheduleAfterGap(myTimeBtwEvents.value)
        }
    }

    /**
     * Whether the generator is done generating
     */
    override var isDone: Boolean = false
        protected set

    /** True from the reset before a replication until its after-replication actions. Outside it no event is scheduled. */
    private var myIsReplicating = false

    /** Forgets the events of the replication that has ended; the executive clears its calendar before the next. */
    private fun forgetEvents() {
        myIsReplicating = false
        myAwaitsStart = false
        myNextEvent = null
        myEndEvent = null
        myEndIsAhead = false
        myTurnedOffByGap = false
    }

    override fun beforeExperiment() {
        super.beforeExperiment()
        forgetEvents()
    }

    override fun afterReplication() {
        super.afterReplication()
        forgetEvents()
    }

    /**
     *  Puts the generator back to its starting state, before any element is initialized. A subclass that overrides
     *  this must call `super`.
     */
    override fun beforeReplication() {
        super.beforeReplication()
        forgetEvents()
        isDone = false
        isStarted = false
        isSuspended = false
        eventCount = 0
        myRestartAtNextEvent = false
        // the initial settings, which hold until something changes them during the replication
        endingTime = initialEndingTime
        myMaxNumEvents = myInitialMaxNumEvents
        myIsReplicating = true
        myAwaitsStart = model.replicationInitializationOption
    }

    /** True from the reset before a replication until the generator starts for it. */
    private var myAwaitsStart = false

    /**
     *  Starts the generator for the replication, once: when it is initialized, or before that when another element's
     *  `initialize()` asks something of it. Every request thus finds the generator started, so its effect does not
     *  depend on which of the two elements is initialized first.
     */
    private fun startForReplication() {
        if (!myAwaitsStart || !initializationOption || model.isNotRunning) return
        myAwaitsStart = false
        if (startOnInitializeOption && myMaxNumEvents > 0) {
            scheduleFirstEvent(myTimeBtwEvents)
        }
        myEndEvent = if (endingTime.isFinite()) schedule(this::endGeneratorAction, endingTime - time) else null
        myEndIsAhead = true
    }

    override fun initialize() {
        startForReplication()
    }

    @Suppress("UNUSED_PARAMETER")
    private fun endGeneratorAction(event: KSLEvent<Nothing>) {
        myEndIsAhead = false
        turnOffGenerator()
        endGeneratorAction?.endGeneration(this) ?: endGeneration()
    }

    /**
     * Schedules the first event at current time + r.getValue()
     *
     * @param r the time to the first event
     */
    private fun scheduleFirstEvent(r: GetValueIfc) {
        scheduleFirstEvent(r.value)
    }

    /**
     * Schedules the first event at current time + t
     *
     * @param t the time to the first event
     */
    private fun scheduleFirstEvent(t: Double) {
        scheduleAfterGap(t)
    }

    /**
     * Increments the number of actions and checks if the number of actions is
     * greater than the maximum number of actions. If so, the generator is told
     * to shut down.
     */
    private fun incrementNumberOfEvents() {
        eventCount++
        if (eventCount > myMaxNumEvents) {
            turnOffGenerator()
        }
    }

    /** True once the action under way has drawn the next gap, by resuming the generator. */
    private var myNextGapDrawn = false

    private inner class EventHandler : EventAction<Nothing>() {
        override fun action(event: KSLEvent<Nothing>) {
            incrementNumberOfEvents()
            if (!isDone) {
                if (myRestartAtNextEvent) {
                    // turned on after the start: the process runs from now
                    myRestartAtNextEvent = false
                    myNHPPRV.restartAtCurrentTime()
                }
                myNextGapDrawn = false
                generatorAction?.generate(this@NHPPEventGenerator) ?: generate()
                if (myNextGapDrawn) return
                // get the time until next event
                scheduleAfterGap(myTimeBtwEvents.value)
            }
        }
    }

    protected open fun generate() {
    }

    protected open fun endGeneration() {
    }
}