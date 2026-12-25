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
package ksl.modeling.variable

import ksl.observers.ModelElementObserver
import ksl.simulation.KSLEvent
import ksl.simulation.ModelElement
import ksl.utilities.Interval
import ksl.utilities.io.D2FORMAT
import ksl.utilities.statistic.State
import ksl.utilities.statistic.StateFrequency

/**
 * Collects statistics on whether a specific level associated with a variable is
 * maintained.  Basic statistics collected include:
 *  - StateFrequency above and below the level
 *  - time spent above and below the level
 *  - the distance above and below the level
 *  - the time-weighted deviation above and below the level
 *  - the time-weighted deviation from the level
 *  - the maximum deviation above and below the level
 *  - the percentage of time above and below the level
 *  - the total time above and below the level
 *  - the total absolute deviation from the level
 *  - the proportion of the deviation above and below the level
 *  - the relative positive and negative deviation from the level
 *
 *  Extra statistics collected if the statistics option is true:
 *
 *  - the average time spent above and below the level
 *  - the maximum time spent above and below the level
 *  - the probability transitions from above to below, above to above, below to above, and below to below
 *  - the number of transitions from above to below, above to above, below to above, and below to below
 *
 * @param variable the response to observe
 * @param theLevel    the level to associate with the response
 * @param stats    whether detailed state change statistics are collected
 * @param theName     the name of the response
 */
class LevelResponse @JvmOverloads constructor(
    variable: Variable,
    theLevel: Double,
    stats: Boolean = true,
    theName: String? = null
) : ModelElement(variable, theName) {

    init {
        require(variable.domain.contains(theLevel))
        { "The supplied level $theLevel was outside the range of the variable's limits ${variable.domain}" }
    }

    private val myObserver: ModelElementObserver = TheObserver()

    private val myVariable: Variable = variable
    val variable: VariableIfc
        get() = myVariable

    val level: Double = theLevel

    /**
     * true if detailed state change statistics are collected
     */
    val statisticsOption: Boolean = stats

    private val myStateFreq: StateFrequency = StateFrequency(2)
    private val myAbove: State = myStateFreq.states[0]
    private val myBelow: State = myStateFreq.states[1]
    private var myCurrentState: State = if (myVariable.initialValue >= level) {
        myAbove
    } else {
        myBelow
    }

    init {
        myAbove.label = ("${myVariable.name}:$name:+")
        myBelow.label = ("${myVariable.name}:$name:-")
        myAbove.sojournTimeCollectionFlag = true
        myBelow.sojournTimeCollectionFlag = true
        myVariable.attachModelElementObserver(myObserver)
    }

    /** True while the variable is observed: over the replication, or over the observation interval if there is one. */
    private var myIsObserving = false

    /** A distance from the level, whose statistic starts again when the level response says so. */
    private inner class Distance(name: String) : Response(this@LevelResponse, name) {
        fun restart() = super.warmUp()
        override fun warmUp() {}
    }

    /** A deviation from the level over time, which passes only while the variable is observed. */
    private inner class Deviation(name: String, domain: Interval = Interval(0.0, Double.POSITIVE_INFINITY)) :
        TWResponse(this@LevelResponse, name, allowedDomain = domain) {
        fun restart() = super.warmUp()
        override fun warmUp() {}
        override fun assignValue(newValue: Double) {
            if (myIsObserving) super.assignValue(newValue)
        }
    }

    // collected during the replication
    private val myDistanceAbove = Distance("${myVariable.name}:$name:DistAboveLevel:${D2FORMAT.format(theLevel)}")
    val distanceAboveLevel: ResponseCIfc
        get() = myDistanceAbove
    private val myDistanceBelow = Distance("${myVariable.name}:$name:DistBelowLevel:${D2FORMAT.format(theLevel)}")
    val distanceBelowLevel: ResponseCIfc
        get() = myDistanceBelow

    private val myDevAboveLevel =
        Deviation("${myVariable.name}:$name:DevAboveLevel:${D2FORMAT.format(theLevel)}")
    val deviationAboveLevel: TWResponseCIfc
        get() = myDevAboveLevel
    private val myDevBelowLevel =
        Deviation("${myVariable.name}:$name:DevBelowLevel:${D2FORMAT.format(theLevel)}")
    val deviationBelowLevel: TWResponseCIfc
        get() = myDevBelowLevel

    private val myDeviationFromLevel =
        Deviation("${myVariable.name}:$name:DevFromLevel:${D2FORMAT.format(theLevel)}", Interval())
    val deviationFromLevel: TWResponseCIfc
        get() = myDeviationFromLevel

    private val myMaxDistanceAbove =
        Response(this, "${myVariable.name}:$name:MaxDistAboveLevel:${D2FORMAT.format(theLevel)}")
    val maxDistanceAboveLevel: ResponseCIfc
        get() = myMaxDistanceAbove

    private val myMaxDistanceBelow =
        Response(this, "${myVariable.name}:$name:MaxDistBelowLevel:${D2FORMAT.format(theLevel)}")
    val maxDistanceBelowLevel: ResponseCIfc
        get() = myMaxDistanceBelow

    private val myPctTimeAbove = Response(this, "${myVariable.name}:$name:PctTimeAbove:${D2FORMAT.format(theLevel)}")
    val percentTimeAboveLevel: ResponseCIfc
        get() = myPctTimeAbove

    private val myPctTimeBelow = Response(this, "${myVariable.name}:$name:PctTimeBelow:${D2FORMAT.format(theLevel)}")
    val percentTimeBelowLevel: ResponseCIfc
        get() = myPctTimeBelow

    private val myTotalTimeAbove =
        Response(this, "${myVariable.name}:$name:TotalTimeAbove:${D2FORMAT.format(theLevel)}")
    val totalTimeAboveLevel: ResponseCIfc
        get() = myTotalTimeAbove

    private val myTotalTimeBelow =
        Response(this, "${myVariable.name}:$name:TotalTimeBelow:${D2FORMAT.format(theLevel)}")
    val totalTimeBelowLevel: ResponseCIfc
        get() = myTotalTimeBelow

    private val myTotalAbsDeviationFromLevel =
        Response(this, "${myVariable.name}:$name:TotalAbsDevFromLevel:${D2FORMAT.format(theLevel)}")
    val totalAbsoluteDeviationFromLevel: ResponseCIfc
        get() = myTotalAbsDeviationFromLevel

    private val myProportionDevFromAboveLevel =
        Response(this, "${myVariable.name}:$name:PctDevAboveLevel:${D2FORMAT.format(theLevel)}")
    val proportionDeviationFromAboveLevel: ResponseCIfc
        get() = myProportionDevFromAboveLevel

    private val myProportionDevFromBelowLevel =
        Response(this, "${myVariable.name}:$name:PctDevBelowLevel:${D2FORMAT.format(theLevel)}")
    val proportionDeviationFromBelowLevel: ResponseCIfc
        get() = myProportionDevFromBelowLevel

    private val myRelDevFromLevel =
        Response(this, "${myVariable.name}:$name:RelDevFromLevel:${D2FORMAT.format(theLevel)}")
    val relativeDeviationFromLevel: ResponseCIfc
        get() = myRelDevFromLevel

    private val myRelPosDevFromLevel =
        Response(this, "${myVariable.name}:$name:RelPosDevFromLevel:${D2FORMAT.format(theLevel)}")
    val relativePositiveDeviationFromLevel: ResponseCIfc
        get() = myRelPosDevFromLevel

    private val myRelNegDevFromLevel =
        Response(this, "${myVariable.name}:$name:RelNegDevFromLevel:${D2FORMAT.format(theLevel)}")
    val relativeNegativeDeviationFromLevel: ResponseCIfc
        get() = myRelNegDevFromLevel

    // all these are collected within replicationEnded()
    private var myAvgTimeAbove: Response? = null
    val averageTimeAboveLevel: ResponseCIfc?
        get() = myAvgTimeAbove

    private var myAvgTimeBelow: Response? = null
    val averageTimeBelowLevel: ResponseCIfc?
        get() = myAvgTimeBelow
    private var myMaxTimeAbove: Response? = null
    val maximumTimeAboveLevel: ResponseCIfc?
        get() = myMaxTimeAbove
    private var myMaxTimeBelow: Response? = null
    val maximumTimeBelowLevel: ResponseCIfc?
        get() = myMaxTimeBelow

    private var myPAA: Response? = null
    val probabilityFromAboveToAboveLevel: ResponseCIfc?
        get() = myPAA

    private var myPAB: Response? = null
    val probabilityFromAboveToBelowLevel: ResponseCIfc?
        get() = myPAB

    private var myPBB: Response? = null
    val probabilityFromBelowToBelowLevel: ResponseCIfc?
        get() = myPBB
    private var myPBA: Response? = null
    val probabilityFromBelowToAboveLevel: ResponseCIfc?
        get() = myPBA
    private var myNAA: Response? = null
    val numberOfTimesAboveToAboveLevel: ResponseCIfc?
        get() = myNAA
    private var myNAB: Response? = null
    val numberOfTimesAboveToBelowLevel: ResponseCIfc?
        get() = myNAB
    private var myNBB: Response? = null
    val numberOfTimesBelowToBelowLevel: ResponseCIfc?
        get() = myNBB
    private var myNBA: Response? = null
    val numberOfTimesBelowToAboveevel: ResponseCIfc?
        get() = myNBA

    init {
        // collected after the replication ends
        if (statisticsOption) {
            myAvgTimeAbove = Response(this, "${myVariable.name}:$name:AvgTimeAboveLevel:${D2FORMAT.format(theLevel)}")
            myAvgTimeBelow = Response(this, "${myVariable.name}:$name:AvgTimeBelowLevel:${D2FORMAT.format(theLevel)}")
            myMaxTimeAbove = Response(this, "${myVariable.name}:$name:MaxTimeAboveLevel:${D2FORMAT.format(theLevel)}")
            myMaxTimeBelow = Response(this, "${myVariable.name}:$name:MaxTimeBelowLevel:${D2FORMAT.format(theLevel)}")
            myPAA = Response(this, "${myVariable.name}:$name:P(AboveToAbove)")
            myPAB = Response(this, "${myVariable.name}:$name:P(AboveToBelow)")
            myPBB = Response(this, "${myVariable.name}:$name:P(BelowToBelow)")
            myPBA = Response(this, "${myVariable.name}:$name:P(BelowToAbove)")
            myNAA = Response(this, "${myVariable.name}:$name:#(AboveToAbove)")
            myNAB = Response(this, "${myVariable.name}:$name:#(AboveToBelow)")
            myNBB = Response(this, "${myVariable.name}:$name:#(BelowToBelow)")
            myNBA = Response(this, "${myVariable.name}:$name:#(BelowToAbove)")
        }
    }

    private var myInitTime = 0.0
    private var myObservationIntervalStartTime = 0.0
    private var myObservationIntervalDuration = 0.0
    private var myObservationIntervalStartEvent: KSLEvent<Nothing>? = null
    private var myObservationIntervalEndEvent: KSLEvent<Nothing>? = null
    private var myHasObservationIntervalFlag = false

    /** True once the interval is cancelled in the current replication, perhaps before its events are scheduled. */
    private var myIsIntervalCancelled = false

    /**
     * Causes an observation interval to be specified. An observation interval is
     * an interval of time over which the response statistics will be collected. They are
     * reported at its end, or at the end of the replication if that is sooner. This
     * method will cause events to be scheduled (at the start of the simulation) that
     * represent the interval.
     *
     * @param startTime the time to start the interval, must be greater than or equal to 0.0
     * @param duration  the duration of the observation interval, must be greater than 0.0
     */
    fun scheduleObservationInterval(startTime: Double, duration: Double) {
        require(startTime >= 0.0) { "Start time must be non-negative" }
        require(duration > 0.0) { "Duration must be greater than zero" }
        myObservationIntervalStartTime = startTime
        myObservationIntervalDuration = duration
        myHasObservationIntervalFlag = true
        myIsIntervalCancelled = false
    }

    /**
     * @return true if scheduleObservationInterval() has been previously called
     */
    fun hasObservationInterval(): Boolean {
        return myHasObservationIntervalFlag
    }

    /**
     * Cancels what is left of the observation interval in the current replication: the interval does not
     * start or, if it has started, lasts until the replication ends. It may be called in another element's
     * `initialize()`. A later call of [scheduleObservationInterval] before the replication starts asks for
     * the interval again.
     */
    fun cancelObservationInterval() {
        myIsIntervalCancelled = true
        for (event in listOf(myObservationIntervalStartEvent, myObservationIntervalEndEvent)) {
            // an event already executed, or due after the replication, is not on the calendar
            if (event != null && event.isScheduled) event.cancel = true
        }
    }

    private inner class StartObservationIntervalAction : EventAction<Nothing>() {
        override fun action(event: KSLEvent<Nothing>) {
            startObserving()
        }
    }

    private inner class EndObservationIntervalAction : EventAction<Nothing>() {
        override fun action(event: KSLEvent<Nothing>) {
            stopObserving()
        }
    }

    private inner class TheObserver : ModelElementObserver() {
        override fun update(modelElement: ModelElement) {
            variableUpdated()
        }

        override fun replicationEnded(modelElement: ModelElement) {
            stopObserving()
        }
    }

    /** True if the variable's value holds over time, rather than being one observation after another. */
    private val myValuePersists: Boolean = variable !is Response || variable is TWResponse

    private fun variableUpdated() {
        if (!myIsObserving) return
        // a time-weighted variable assigns its value again to bring its statistics up to date, which is no change
        if (myVariable is TWResponse && myVariable.value == myVariable.previousValue) return
        // a starting value replaced at the instant the observation started was never observed
        if (myValuePersists && time == myInitTime) startObserving() else stateUpdate()
    }

    private fun recordDeviations() {
        val deviation = myVariable.value - level
        myDeviationFromLevel.value = deviation
        myDevAboveLevel.value = maxOf(deviation, 0.0)
        myDevBelowLevel.value = maxOf(-deviation, 0.0)
    }

    private fun recordObservation() {
        if (myCurrentState === myAbove) {
            myDistanceAbove.value = myVariable.value - level
        } else {
            myDistanceBelow.value = level - myVariable.value
        }
        myStateFreq.collect(myCurrentState)
    }

    private fun stateAtVariable(): State = if (myVariable.value >= level) myAbove else myBelow

    private fun stateUpdate() {
        recordDeviations()
        val nextState = stateAtVariable()
        if (myCurrentState !== nextState) {
            // a side left at the instant the observation started was never visited
            if (time > myInitTime) myCurrentState.exit(time) else myCurrentState.initialize()
            nextState.enter(time)
            myCurrentState = nextState
        }
        recordObservation()
    }

    override fun beforeReplication() {
        super.beforeReplication()
        myIsObserving = false
        myIsIntervalCancelled = false
    }

    /**
     *  The observation, or its interval, starts here: every element has been initialized, so the variable has its
     *  value at time zero, and the interval has been asked for, whatever the order they were initialized in.
     */
    override fun registerConditionalActions() {
        super.registerConditionalActions()
        if (hasObservationInterval()) {
            if (myIsIntervalCancelled) return
            // before the ordinary events of its instant, so that what they observe counts
            myObservationIntervalStartEvent = schedule(
                StartObservationIntervalAction(), myObservationIntervalStartTime, priority = KSLEvent.VERY_HIGH_PRIORITY
            )
            myObservationIntervalEndEvent = schedule(
                EndObservationIntervalAction(),
                myObservationIntervalStartTime + myObservationIntervalDuration
            )
        } else {
            startObserving()
        }
    }

    /** Clears what has been collected and, if the variable is being observed, starts again from its current value. */
    override fun warmUp() {
        super.warmUp()
        if (myIsObserving) startObserving() else restartCollection()
    }

    private fun restartCollection() {
        myDistanceAbove.restart()
        myDistanceBelow.restart()
        myDevAboveLevel.restart()
        myDevBelowLevel.restart()
        myDeviationFromLevel.restart()
        myAbove.initialize()
        myBelow.initialize()
        myStateFreq.reset()
    }

    /** Starts the statistics from the variable's current value. */
    private fun startObserving() {
        restartCollection()
        myIsObserving = true
        myInitTime = time
        myCurrentState = stateAtVariable()
        myCurrentState.enter(time)
        recordDeviations()
        // the value of a response is its last observation, made before the start
        if (myValuePersists) recordObservation()
    }

    /** Ends the statistics at the current time and reports them; does nothing if the variable is not observed. */
    private fun stopObserving() {
        if (!myIsObserving) return
        // an observation that lasted no time has nothing to report
        if (time > myInitTime) {
            recordDeviations()
            reportStatistics()
        }
        myIsObserving = false
    }

    private fun reportStatistics() {
        myCurrentState.exit(time)
        // need to get statistics to the end of the simulation, act like exiting current state
        myMaxDistanceAbove.value = (myDistanceAbove.withinReplicationStatistic.max)
        myMaxDistanceBelow.value = (myDistanceBelow.withinReplicationStatistic.max)
        val avgDevAbove = myDevAboveLevel.withinReplicationStatistic.weightedAverage
        val avgDevBelow = myDevBelowLevel.withinReplicationStatistic.weightedAverage
        val avgTotalDev = avgDevAbove + avgDevBelow
        myTotalAbsDeviationFromLevel.value = avgTotalDev
        if (avgTotalDev > 0.0) {
            myProportionDevFromAboveLevel.value = (avgDevAbove / avgTotalDev)
            myProportionDevFromBelowLevel.value = (avgDevBelow / avgTotalDev)
        }
        if (level != 0.0) {
            myRelDevFromLevel.value = (myDeviationFromLevel.withinReplicationStatistic.weightedAverage / level)
            myRelPosDevFromLevel.value = (avgDevAbove / level)
            myRelNegDevFromLevel.value = (avgDevBelow / level)
        }
        if (myAbove.sojournTimeStatistic != null) {
            val totalTimeInState: Double = myAbove.totalTimeInState
            myPctTimeAbove.value = (totalTimeInState / (time - myInitTime))
            myTotalTimeAbove.value = totalTimeInState
        }
        if (myBelow.sojournTimeStatistic != null) {
            val totalTimeInState: Double = myBelow.totalTimeInState
            myPctTimeBelow.value = (totalTimeInState / (time - myInitTime))
            myTotalTimeBelow.value = totalTimeInState
        }
        // collect state statistics
        if (statisticsOption) {
            // a side of the level that was never visited has no average or maximum time to report
            if (myAbove.numberOfTimesExited > 0.0) {
                myAvgTimeAbove!!.value = myAbove.sojournTimeStatistic!!.average
                myMaxTimeAbove!!.value = myAbove.sojournTimeStatistic!!.max
            }
            if (myBelow.numberOfTimesExited > 0.0) {
                myAvgTimeBelow!!.value = myBelow.sojournTimeStatistic!!.average
                myMaxTimeBelow!!.value = myBelow.sojournTimeStatistic!!.max
            }
            val p: Array<DoubleArray> = myStateFreq.transitionProportions
            myPAA!!.value = p[0][0]
            myPAB!!.value = p[0][1]
            myPBB!!.value = p[1][1]
            myPBA!!.value = p[1][0]
            val n: Array<IntArray> = myStateFreq.transitionCounts
            myNAA!!.value = n[0][0].toDouble()
            myNAB!!.value = n[0][1].toDouble()
            myNBB!!.value = n[1][1].toDouble()
            myNBA!!.value = n[1][0].toDouble()
        }
    }
}