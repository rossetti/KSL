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
package ksl.utilities.distributions.fitting.mixture

import ksl.utilities.observers.Emitter
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference

/**
 *  The call a monitor is serving, named in its progress events and in the exception a stop raises.
 */
enum class MixtureFitStage {
    /** A fit: `MixtureModeler.fit`, `fitSpecified`, `fitSpecifiedMultiStart`, `fitMultiStart`, or a procedure's fit. */
    FIT,

    /** `MixtureModeler.testComponentCount`. */
    COMPONENT_COUNT_TEST,

    /** `MixtureModeler.plausibleComponentCounts`. */
    PLAUSIBLE_COUNTS,

    /** `MixtureModeler.assessFitAdequacy`. */
    FIT_ADEQUACY,

    /** `MixtureModeler.partitionStability`. */
    PARTITION_STABILITY,

    /** A component-count bootstrap, on the modeler or in `MixtureBootstrap`. */
    BOOTSTRAP,

    /** The modality analysis of `MixtureModeler.describe` and `MixtureModeler.assessModality`. */
    MODALITY
}

/**
 *  One unit of work finished by a monitored call.
 *
 *  @param stage the call that did the work
 *  @param numComponents the component count the unit concerned, when it concerned one: the count just fitted,
 *  or the count a plausible-counts test is testing
 *  @param generatorName the partition generator that won the count just fitted, after a fit with several
 *  generators; otherwise null
 *  @param replicate the replicate, resample or sample just finished, counted from 1, for the calls that repeat
 *  @param numReplicates how many the call will run
 *  @param completedUnits the units finished so far by this call
 *  @param totalUnits the units this call will run
 *  @param bestForCount after a fit's count, the best mixture at that count, or null when the count was rejected
 */
data class MixtureFitProgress(
    val stage: MixtureFitStage,
    val numComponents: Int?,
    val generatorName: String?,
    val replicate: Int?,
    val numReplicates: Int?,
    val completedUnits: Int,
    val totalUnits: Int,
    val bestForCount: RankedMixture?
)

/**
 *  Thrown by a monitored call that was asked to stop.
 *
 *  A `CancellationException`, so a call made inside a coroutine ends as an ordinary cancellation. No partial
 *  result is returned: what finished before the stop was reported in the monitor's progress events.
 *
 *  @param stage the call that stopped
 *  @param reason the reason given to `MixtureFitMonitor.requestStop`
 */
class MixtureFitStoppedException(
    val stage: MixtureFitStage,
    val reason: String
) : CancellationException("The ${stage.name} call was stopped: $reason")

/**
 *  Carries a stop request into a long mixture call and its progress out.
 *
 *  A monitor serves one job: one call, or several calls running at once on different threads, all stopped by
 *  one request. Pass it as the `monitor` argument of a fit or a diagnostic; null means no progress and no
 *  stop, at no cost.
 *
 *  **Stopping.** `requestStop` may be called from any thread. The call checks between units of work, and
 *  inside the partition generators, refiners and selectors that support it, and throws
 *  `MixtureFitStoppedException` at its next check. A stopped monitor stays stopped: passing it to a new call
 *  stops that call at its first check.
 *
 *  **Progress.** Observers attach to `progress`. Events are built only when something observes them, and
 *  they are emitted on the thread doing the work, so an observer of a monitor shared between threads must
 *  be safe to call from several threads at once.
 */
class MixtureFitMonitor private constructor(
    private val myStop: AtomicReference<String?>,
    /** The call this monitor is serving; a monitor made by the caller is `FIT`. */
    val stage: MixtureFitStage,
    /** The progress events; observers attach to it. */
    val progress: Emitter<MixtureFitProgress>,
    private val myIsQuiet: Boolean
) {

    /** A monitor with stage `FIT`, no stop requested, and no observers. */
    constructor() : this(AtomicReference<String?>(null), MixtureFitStage.FIT, Emitter(), false)

    /** Whether a stop has been requested. */
    val isStopRequested: Boolean
        get() = myStop.get() != null

    /** The reason given with the first stop request, or null when none has been made. */
    val stopReason: String?
        get() = myStop.get()

    /**
     *  Asks every call using this monitor, or a view of it, to stop. Safe from any thread. Later calls keep
     *  the first reason.
     *
     *  @param reason why the stop was requested, named in the exception the call throws
     */
    fun requestStop(reason: String = "stop requested") {
        myStop.compareAndSet(null, reason)
    }

    /**
     *  Throws `MixtureFitStoppedException`, naming this monitor's stage and the reason, when a stop has been
     *  requested; otherwise returns. Public so a partition generator, refiner or selector written by a user
     *  can honor a stop without knowing which call it is in.
     */
    fun checkStop() {
        val reason = myStop.get() ?: return
        throw MixtureFitStoppedException(stage, reason)
    }

    /**
     *  A view sharing this monitor's stop request and progress, with its own stage.
     *
     *  @param stage the stage the view reports
     */
    fun forStage(stage: MixtureFitStage): MixtureFitMonitor = MixtureFitMonitor(myStop, stage, progress, myIsQuiet)

    /**
     *  A view sharing this monitor's stop request, with its own stage and progress events that nobody
     *  observes. A diagnostic passes one to the fits it repeats, so its observers see one stream of events per
     *  call; anyone repeating a procedure inside their own loop can do the same.
     *
     *  @param stage the stage the view reports, and names when it stops
     */
    fun stopOnly(stage: MixtureFitStage): MixtureFitMonitor = MixtureFitMonitor(myStop, stage, Emitter(), true)

    /**
     *  The monitor a call with the supplied stage uses: a view with that stage when this is the caller's own
     *  monitor (stage `FIT`, not a `stopOnly` view), and this monitor otherwise, so that the fits and tests
     *  inside a diagnostic keep the diagnostic's stage.
     */
    internal fun forCall(stage: MixtureFitStage): MixtureFitMonitor =
        if (this.stage == MixtureFitStage.FIT && !myIsQuiet) forStage(stage) else this

    /** Emits the event the function builds, building it only when something observes the progress. */
    internal inline fun emit(build: () -> MixtureFitProgress) {
        if (progress.isObserved) progress.emit(build())
    }

    override fun toString(): String =
        "MixtureFitMonitor(stage=$stage, stopRequested=$isStopRequested)"
}
