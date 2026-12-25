package ksl.modeling.station

import ksl.modeling.variable.Counter
import ksl.modeling.variable.CounterCIfc
import ksl.modeling.variable.RandomVariable
import ksl.modeling.variable.TWResponse
import ksl.modeling.variable.TWResponseCIfc
import ksl.simulation.KSLEvent
import ksl.simulation.ModelElement
import ksl.utilities.GetValueIfc
import ksl.utilities.random.rvariable.RVariableIfc

/**
 *  How an in-service unit is treated when a failure occurs:
 *  - [PREEMPT_RESUME]: interrupt the in-service work immediately; bank its
 *    remaining time and resume it (for that remaining time) after repair.
 *  - [FINISH_THEN_FAIL]: let in-service work complete first, then take the
 *    resource down for repair.
 */
enum class FailureEffect { PREEMPT_RESUME, FINISH_THEN_FAIL }

/**
 *  Notified when a resource fails so that a station can preempt its in-service
 *  work (cancel the in-service event, bank the remaining time, and free the
 *  unit). Resumption and queue service happen on repair via the
 *  [UnitsAvailableListenerIfc].
 */
fun interface ResourceFailureListenerIfc {
    fun resourceFailed(resource: StationResourceIfc)
}

/**
 *  The read-only view of a station resource that can fail.
 */
interface SResourceWithFailuresCIfc : SResourceWithScheduleCIfc {

    /** True if the resource is currently failed (down for repair). */
    val isFailed: Boolean

    /** The effect of a failure on in-service work. */
    val failureEffect: FailureEffect

    /** Counts the number of failures (downtimes) experienced. */
    val numTimesFailed: CounterCIfc

    /**
     *  Time-weighted 0/1 indicator of the failed state; its average is the
     *  long-run fraction of time failed (unavailability due to failure).
     */
    val failedStateProportion: TWResponseCIfc
}

/**
 *  A station resource that can fail, and whose capacity can also change during a run
 *  (see [SResourceWithSchedule]). A failure takes the whole resource down for a sampled
 *  repair time. One failure clock is used, set before the run:
 *  - [useTimeBasedFailures]: calendar time between failures, busy or idle;
 *  - [useCountBasedFailures]: a number of completed services between failures;
 *  - [useOperatingTimeBasedFailures]: busy time between failures, the clock pausing while
 *    idle, off shift or failed.
 *
 *  The times to failure and repair (and a random count to failure) are drawn through random
 *  variables of this resource (`TimeToFailure`, `TimeToRepair`, `CountToFailure`,
 *  `OperatingTimeToFailure`), so, like any model random variable, their streams start over
 *  with each run and move to the next sub-stream with each replication.
 *
 *  What a failure does to work in service is the [failureEffect]. The default is
 *  [FailureEffect.PREEMPT_RESUME]: in-service work is interrupted, and resumes for its
 *  remaining time after repair. [FailureEffect.FINISH_THEN_FAIL] lets in-service work
 *  complete first, starting no new work, and then takes the resource down.
 *
 *  Besides the responses of a resource with a schedule it reports `NumFailures` and
 *  `FailedState`, and its state partition gains the failed state, which takes precedence
 *  over the others. A station uses it when it is passed as the station's resource, and
 *  preempts its in-service work when the resource fails under preempt-resume. A
 *  [SeizeStation] cannot preempt the work of the entities holding the resource, so it
 *  refuses a resource that would (see [preemptsWorkInService]).
 *
 *  @param parent the model element serving as this element's parent
 *  @param capacity the initial capacity; must be at least 1
 *  @param name the name of the resource
 */
class SResourceWithFailures(
    parent: ModelElement,
    capacity: Int = 1,
    name: String? = null
) : SResourceWithSchedule(parent, capacity, name), SResourceWithFailuresCIfc {

    private val myNumFailures = Counter(this, "${this.name}:NumFailures")
    override val numTimesFailed: CounterCIfc
        get() = myNumFailures

    private val myFailedState = TWResponse(this, "${this.name}:FailedState")
    override val failedStateProportion: TWResponseCIfc
        get() = myFailedState

    private val myResourceFailureListeners = mutableListOf<ResourceFailureListenerIfc>()

    /** Registers a listener notified when the resource fails (for preemption). */
    fun attachResourceFailureListener(listener: ResourceFailureListenerIfc) {
        if (!myResourceFailureListeners.contains(listener)) {
            myResourceFailureListeners.add(listener)
        }
    }

    private fun notifyResourceFailed() {
        for (listener in myResourceFailureListeners) {
            listener.resourceFailed(this)
        }
    }

    /**
     *  Frees [amount] busy units because their work was preempted (not completed).
     *  Unlike [release], this does not count as a completion (so it does not
     *  advance count-based failures) but it does update the operating clock.
     */
    internal fun preemptRelease(amount: Int = 1) {
        require(amount > 0) { "The preempt-release amount must be > 0" }
        require(amount <= myNumBusy.value.toInt()) { "Attempted to preempt-release more units than were busy" }
        myNumBusy.decrement(amount.toDouble())
        updateOperatingClock()
        updateStateIndicators()
    }

    /**
     *  The effect of a failure on in-service work. The default is preempt-resume.
     *  Must be set before the model runs.
     */
    override var failureEffect: FailureEffect = FailureEffect.PREEMPT_RESUME
        set(value) {
            require(model.isNotRunning) { "The model must not be running when setting the failure effect." }
            field = value
        }

    /**
     *  True when the resource has a failure clock and the [failureEffect] is preempt-resume:
     *  its work in service is interrupted when it fails. Only a [SingleQStation] can do that,
     *  so a [SeizeStation] refuses such a resource when the run starts; check this first, and
     *  use [FailureEffect.FINISH_THEN_FAIL] for a resource held across stations.
     */
    val preemptsWorkInService: Boolean
        get() = hasFailureClock && failureEffect == FailureEffect.PREEMPT_RESUME

    /** True when one of the failure clocks has been configured. */
    val hasFailureClock: Boolean
        get() = myTimeToFailure != null || myCountToFailure != null || myOperatingTimeToFailure != null

    private var myFailed = false
    private var myFailurePending = false
    // the sampled times and counts in use, each a model random variable of this resource so that
    // its stream starts over with each run and moves to its next sub-stream with each replication
    private var myTimeToFailure: GetValueIfc? = null
    private var myTimeToRepair: GetValueIfc? = null
    private var myCountToFailure: GetValueIfc? = null
    private var myCompletionsSinceFailure = 0
    private var myNextFailureCount = Int.MAX_VALUE

    // operating-time (usage) clock state
    private var myOperatingTimeToFailure: GetValueIfc? = null

    // the random variables, made on first use and given a new source on a later one
    private var myTimeToFailureRV: RandomVariable? = null
    private var myTimeToRepairRV: RandomVariable? = null
    private var myCountToFailureRV: RandomVariable? = null
    private var myOperatingTimeToFailureRV: RandomVariable? = null

    /** The random variable [current] given the [source], or a new one named for this resource and [label]. */
    private fun variableFor(current: RandomVariable?, source: RVariableIfc, label: String): RandomVariable =
        current?.also { it.initialRandomSource = source } ?: RandomVariable(this, source, "${this.name}:$label")

    private fun repairTimes(timeToRepair: RVariableIfc): RandomVariable =
        variableFor(myTimeToRepairRV, timeToRepair, "TimeToRepair").also { myTimeToRepairRV = it }
    private var myRemainingTTF = 0.0
    private var myAccruing = false
    private var myAccrualStart = 0.0
    private var myOperatingFailureEvent: KSLEvent<Nothing>? = null

    override val isFailed: Boolean
        get() = myFailed

    override val isDown: Boolean
        get() = myFailed

    /** No units are available while the resource is failed or about to fail. */
    override val numAvailableUnits: Int
        get() = if (myFailed || myFailurePending) 0 else super.numAvailableUnits

    /**
     *  Configures time-based (calendar-clock) failures: the resource fails after
     *  [timeToFailure] elapses (wall-clock, whether busy or idle) and is down for
     *  [timeToRepair]. A failure takes the whole resource down; what it does to work in
     *  service is the [failureEffect].
     */
    fun useTimeBasedFailures(timeToFailure: RVariableIfc, timeToRepair: RVariableIfc) {
        require(model.isNotRunning) { "The model must not be running when configuring failures." }
        myTimeToFailure = variableFor(myTimeToFailureRV, timeToFailure, "TimeToFailure").also { myTimeToFailureRV = it }
        myTimeToRepair = repairTimes(timeToRepair)
        myCountToFailure = null
        myOperatingTimeToFailure = null
    }

    /**
     *  Configures usage (count) based failures: the resource fails after
     *  [countToFailure] completed services and is down for [timeToRepair]. The
     *  count is re-sampled after each repair. What a failure does to work in service
     *  is the [failureEffect].
     */
    fun useCountBasedFailures(countToFailure: GetValueIfc, timeToRepair: RVariableIfc) {
        require(model.isNotRunning) { "The model must not be running when configuring failures." }
        // a random count is sampled through a random variable of this resource; any other source is used as given
        myCountToFailure = if (countToFailure is RVariableIfc) {
            variableFor(myCountToFailureRV, countToFailure, "CountToFailure").also { myCountToFailureRV = it }
        } else {
            countToFailure
        }
        myTimeToRepair = repairTimes(timeToRepair)
        myTimeToFailure = null
        myOperatingTimeToFailure = null
    }

    /**
     *  Configures operating-time (usage) based failures: the resource fails after
     *  [operatingTimeToFailure] units of *busy* time accumulate, and is down for
     *  [timeToRepair]. The operating clock advances only while the resource is busy
     *  and on shift; it pauses while idle, off-shift (capacity 0), or failed. What a
     *  failure does to work in service is the [failureEffect].
     */
    fun useOperatingTimeBasedFailures(operatingTimeToFailure: RVariableIfc, timeToRepair: RVariableIfc) {
        require(model.isNotRunning) { "The model must not be running when configuring failures." }
        myOperatingTimeToFailure = variableFor(myOperatingTimeToFailureRV, operatingTimeToFailure, "OperatingTimeToFailure")
            .also { myOperatingTimeToFailureRV = it }
        myTimeToRepair = repairTimes(timeToRepair)
        myTimeToFailure = null
        myCountToFailure = null
    }

    /**
     *  Reschedules or pauses the operating-time failure event as the resource's
     *  "accruing" condition changes. Accruing means busy, on shift, and not failed
     *  or about to fail. Called after every state change that can flip that
     *  condition (seize, release, capacity change, fail, repair).
     */
    private fun updateOperatingClock() {
        if (myOperatingTimeToFailure == null) return
        val shouldAccrue = (myNumBusy.value > 0.0) && !myFailed && !myFailurePending && (myCapacity > 0)
        if (shouldAccrue && !myAccruing) {
            drawFirstFailure()
            myAccruing = true
            myAccrualStart = time
            myOperatingFailureEvent = schedule(this::operatingFailureAction, myRemainingTTF)
        } else if (!shouldAccrue && myAccruing) {
            myAccruing = false
            val elapsed = time - myAccrualStart
            myRemainingTTF = (myRemainingTTF - elapsed).coerceAtLeast(0.0)
            myOperatingFailureEvent?.let { if (it.isScheduled) it.cancel = true }
            myOperatingFailureEvent = null
        }
    }

    private fun operatingFailureAction(event: KSLEvent<Nothing>) {
        // the accrued busy time has reached the sampled operating-time-to-failure
        myAccruing = false
        myRemainingTTF = 0.0
        myOperatingFailureEvent = null
        triggerFailure()
        updateOperatingClock()
    }

    private fun scheduleFailure() {
        val ttf = myTimeToFailure ?: return
        schedule(this::failureEventAction, ttf.value)
    }

    private fun failureEventAction(event: KSLEvent<Nothing>) {
        triggerFailure()
    }

    private fun triggerFailure() {
        if (myFailed || myFailurePending) return
        if (failureEffect == FailureEffect.FINISH_THEN_FAIL && myNumBusy.value > 0.0) {
            // finish-then-fail: stop starting new work; go down when the last unit frees
            myFailurePending = true
            updateOperatingClock()
            updateStateIndicators()
        } else {
            // preempt-resume (or idle): go down now
            enterFailed()
        }
    }

    private fun enterFailed() {
        myFailed = true
        myFailurePending = false
        myNumFailures.increment()
        myCompletionsSinceFailure = 0
        updateOperatingClock()
        updateStateIndicators()
        if (failureEffect == FailureEffect.PREEMPT_RESUME) {
            // station preempts its in-service work and frees the units
            notifyResourceFailed()
        }
        val ttr = myTimeToRepair!!.value
        schedule(this::repairEventAction, ttr)
    }

    private fun repairEventAction(event: KSLEvent<Nothing>) {
        myFailed = false
        updateStateIndicators()
        if (myCountToFailure != null) {
            myNextFailureCount = myCountToFailure!!.value.toInt().coerceAtLeast(1)
        }
        if (myOperatingTimeToFailure != null) {
            myRemainingTTF = myOperatingTimeToFailure!!.value
        }
        notifyUnitsAvailable()
        if (myTimeToFailure != null) {
            scheduleFailure()
        }
        updateOperatingClock()
    }

    /** Counts a completion toward a count-based failure, and lets a pending failure take effect. */
    override fun serviceCompleted() {
        drawFirstFailure()
        if (myCountToFailure != null && !myFailed && !myFailurePending) {
            myCompletionsSinceFailure++
            if (myCompletionsSinceFailure >= myNextFailureCount) {
                triggerFailure()
            }
        }
        // a pending failure takes effect once the resource becomes idle
        if (myFailurePending && myNumBusy.value == 0.0) {
            myFailurePending = false
            enterFailed()
        }
    }

    override fun resourceStateChanged() {
        updateOperatingClock()
        super.resourceStateChanged()
    }

    override fun updateStateIndicators() {
        myFailedState.value = if (myFailed) 1.0 else 0.0
        super.updateStateIndicators()
    }

    override fun beforeReplication() {
        super.beforeReplication()
        myFailed = false
        myFailurePending = false
        myCompletionsSinceFailure = 0
        myAccruing = false
        myAccrualStart = 0.0
        myOperatingFailureEvent = null
        myAwaitsFirstFailure = true
    }

    /** True from the reset before a replication until its first count or operating time to failure is drawn. */
    private var myAwaitsFirstFailure = false

    /**
     *  Draws the first count or operating time to failure of the replication, once: when the resource is initialized,
     *  or before that when work starts or completes while another element is initialized, so that the work counts
     *  toward it.
     */
    private fun drawFirstFailure() {
        if (!myAwaitsFirstFailure) return
        myAwaitsFirstFailure = false
        if (myCountToFailure != null) {
            myNextFailureCount = myCountToFailure!!.value.toInt().coerceAtLeast(1)
        }
        if (myOperatingTimeToFailure != null) {
            myRemainingTTF = myOperatingTimeToFailure!!.value
        }
    }

    override fun initialize() {
        super.initialize()
        drawFirstFailure()
        if (myTimeToFailure != null) {
            scheduleFailure()
        }
    }
}
