/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2024  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.animation

import ksl.animation.emitters.QueueAnimationEmitter
import ksl.animation.emitters.ResourceAnimationEmitter
import ksl.animation.emitters.ResponseAnimationEmitter
import ksl.animation.emitters.agent.AgentAnimationCoordinator
import ksl.animation.emitters.station.NetworkAnimationEmitter
import ksl.animation.emitters.station.SResourceAnimationEmitter
import ksl.animation.emitters.station.StationAnimationEmitter
import ksl.modeling.agent.AgentModel
import ksl.modeling.entity.Resource
import ksl.modeling.queue.Queue
import ksl.modeling.station.SResource
import ksl.modeling.station.Station
import ksl.modeling.station.StationNetwork
import ksl.observers.ModelElementObserver
import ksl.simulation.Model
import ksl.simulation.ModelElement
import java.io.Closeable
import java.nio.file.Path

/**
 *  Captures an animation trace for a run of [model] and writes it to [output] (a `.atf` writer).
 *  This is the self-contained, renderer-agnostic capture mechanism of the animation core: it wires
 *  a sink onto the model, drives the sink's replication/experiment lifecycle, emits the
 *  experiment/replication marker events a renderer uses to delimit the trace, registers the automatic
 *  per-element emitters so the trace captures real activity, and cleans everything up on [close].
 *
 *  It self-wires against a [Model] and depends only on the simulation core, so it is usable directly
 *  from the published KSLCore library — no application layer required. Construct it just before a run
 *  (its `init` installs the sink and observers) and [close] it after the run (releases the sink and
 *  closes the writer); the app-tier `RunAttachmentIfc` adapter does exactly this around a run's
 *  lifecycle.
 *
 *  Sink composition (outside-in): an optional [ReplicationSelectingSink] (to capture only chosen
 *  replications) wrapping an optional [WindowedAnimationSink] (a time window) wrapping the base sink
 *  chosen by [mode] — [Mode.MEMORY] (buffer a replication, flush the batch to the writer; best for
 *  post-processing replay) or [Mode.ASYNC] (stream events off the simulation thread via a writer
 *  thread; best for watching long runs).
 *
 *  Lifecycle (all on the simulation thread, via a [ModelElementObserver] on the model):
 *   - `beforeExperiment` emits [AnimationEvent.ExperimentStarted]
 *   - `beforeReplication` calls `sink.onReplicationStart`, emits [AnimationEvent.ReplicationStarted], then an
 *     [AnimationEvent.SpatialModelDefined] for each spatial model the model's elements use
 *   - `afterReplication` emits [AnimationEvent.ReplicationEnded] then `sink.onReplicationEnd` (flush)
 *   - `afterExperiment` emits [AnimationEvent.ExperimentEnded] then `sink.onExperimentEnd` (drain/flush)
 *   - [close], after a run that threw (so `afterExperiment` never ran), drains the sink the same way and
 *     writes [AnimationEvent.RunEndedAbnormally] last
 *
 * @param model the model to capture
 * @param output the destination writer; its header is written on construction and it is closed by [close]
 * @param mode the base sink strategy; defaults to [Mode.MEMORY]
 * @param capturedReplications replication numbers to capture; `null` captures all. Defaults to
 *        replication 1 — the usual choice for an animation run.
 * @param captureSpec selective-capture spec (elements to include/exclude, and an optional time window)
 * @param overlays overlay-capture spec passed to the agent coordinators
 * @param asyncCapacity bounded-queue capacity used in [Mode.ASYNC]
 * @param description optional label written into the trace header (defaults to the model name)
 * @param kslVersion the library version written into the trace header; defaults to the version in the
 *   KSLCore jar's manifest, which is null when running from classes
 * @throws IllegalArgumentException if two guide paths of the model share a key, as
 *   [AnimationInventory.guidedPathKeyConflicts] reports
 */
class AnimationCapture(
    private val model: Model,
    private val output: JsonLinesAnimationOutput,
    private val mode: Mode = Mode.MEMORY,
    private val capturedReplications: Set<Int>? = setOf(1),
    private val captureSpec: CaptureSpec = CaptureSpec(),
    private val overlays: OverlaySpec = OverlaySpec.OFF,
    private val asyncCapacity: Int = AsyncAnimationSink.DEFAULT_CAPACITY,
    private val description: String? = null,
    private val kslVersion: String? = libraryVersion
) : Closeable {

    /** The base-sink strategy. */
    enum class Mode { MEMORY, ASYNC }

    private var observer: ModelElementObserver? = null

    /** Set when the experiment starts and when it ends, so [close] can tell a run that threw. */
    private var experimentStarted = false
    private var experimentEnded = false

    /** Set by the first [close]; a later call does nothing. */
    private var closed = false

    /** The sink chain this capture installed on the model; [close] drains and releases this one only. */
    private var installedSink: AnimationSink = NullAnimationSink

    /** Undo actions for every emitter registered in [registerEmitters], run on [close]. */
    private val unregisterActions = mutableListOf<() -> Unit>()

    /** Per-agent-model coordinators, snapshotted at each replication start. */
    private val agentCoordinators = mutableListOf<AgentAnimationCoordinator>()

    init {
        // first, so that a refusal writes nothing and starts no sink
        requireDistinctGuidePathKeys(model)
        output.writeHeader(
            AnimationTraceHeader(
                baseTimeUnit = model.baseTimeUnit.name,
                kslVersion = kslVersion,
                description = description ?: model.name
            )
        )

        val base: AnimationSink = when (mode) {
            Mode.MEMORY -> MemoryBufferedAnimationSink { _, batch -> output.writeAll(batch) }
            Mode.ASYNC -> AsyncAnimationSink(capacity = asyncCapacity) { event -> output.write(event) }
        }
        // Gate by the capture window when one is set, then by replication. The opening-frame
        // keyframe at the window start is the snapshotter's job.
        var sink: AnimationSink = base
        captureSpec.captureWindow?.let { w ->
            sink = WindowedAnimationSink(sink, w.startTime, w.endTime, currentTime = { model.time })
        }
        if (capturedReplications != null) sink = ReplicationSelectingSink(sink, capturedReplications)
        // Exclude entity types / processes from capture. The excluded set is the manifest's
        // include=false entries (@KSLAnimatedEntity / @KSLAnimatedProcess) merged with any explicit
        // CaptureSpec excludes; processes are keyed by the composite "Type.process" identity. Exclusion-only,
        // so the default (nothing excluded) captures everything and structural SELECTED mode is unaffected.
        val inv = model.animationInventory()
        val excludedTypes = (inv.entityTypes.filterNot { it.include }.map { it.typeName } +
            captureSpec.exclude.filter { it.kind == ElementKind.ENTITY_TYPE }.map { it.name }).toSet()
        val excludedProcesses = (inv.entityTypes.flatMap { t ->
            t.processes.filterNot { it.include }.map { "${t.typeName}.${it.name}" }
        } + captureSpec.exclude.filter { it.kind == ElementKind.PROCESS }.map { it.name }).toSet()
        if (excludedTypes.isNotEmpty() || excludedProcesses.isNotEmpty()) {
            sink = EntityCaptureFilteringSink(sink, excludedTypes, excludedProcesses)
        }
        // Elements whose events are not registered per element (guide paths, fleets, conveyor cells,
        // mover moves) read the selection off the sink when they emit. Only a non-default spec is
        // installed, so the common capture-everything case costs nothing.
        if (captureSpec.mode != CaptureMode.ALL || captureSpec.exclude.isNotEmpty()) {
            sink = CaptureSpecSink(sink, captureSpec)
        }
        model.animationSink = sink
        installedSink = sink

        val obs = LifecycleObserver(model)
        model.attachModelElementObserver(obs)
        observer = obs

        registerEmitters(model)

        // Opening-frame keyframe: when a capture window is set, an AnimationStateSnapshotter emits
        // the model's state at the window start, so a mid-run window opens with a correct frame instead of
        // a blank one. It parents to the model and self-schedules; nothing is installed when no window is
        // set (the default), so the common case is unaffected.
        captureSpec.captureWindow?.let { w ->
            AnimationStateSnapshotter(model, captureSpec, w.startTime, overlays = overlays)
        }
    }

    /**
     * Registers the automatic emitters across the model so a trace captures real activity,
     * not just lifecycle markers. Process view: a [QueueAnimationEmitter] on every queue, a
     * [ResourceAnimationEmitter] on every process-view resource, and a shared
     * [ResponseAnimationEmitter] on every response and counter. Station: an
     * [SResourceAnimationEmitter] on every station resource and a [NetworkAnimationEmitter]
     * on every station network. Agent: an [AgentAnimationCoordinator] on every agent model
     * (capturing agents registered during the run). Each registration records its own undo
     * action for [close]. This is the zero-DSL, self-describing default.
     */
    @Suppress("UNCHECKED_CAST")
    private fun registerEmitters(model: Model) {
        val stationEmitter = StationAnimationEmitter() // shared across all stations (stateless)
        for (element in model.animatableModelElements()) {
            // Selective capture: skip non-structural elements and any the CaptureSpec excludes.
            val kind = elementKindOf(element) ?: continue
            if (!captureSpec.captures(kind, element.name)) continue
            when (element) {
                is Queue<*> -> {
                    val queue = element as Queue<ModelElement.QObject>
                    val emitter = QueueAnimationEmitter<ModelElement.QObject>()
                    queue.addQueueListener(emitter)
                    unregisterActions.add { queue.removeQueueListener(emitter) }
                }
                is Resource -> {
                    val emitter = ResourceAnimationEmitter(element)
                    element.addAllocationListener(emitter)
                    unregisterActions.add { element.removeAllocationListener(emitter) }
                }
                is SResource -> {
                    // Station resource: observe the responses whose changes are its state changes
                    // (busy count; capacity and failed state when it has them).
                    val emitter = SResourceAnimationEmitter(element)
                    val observed = SResourceAnimationEmitter.observedResponses(element)
                    observed.forEach { it.attachModelElementObserver(emitter) }
                    unregisterActions.add { observed.forEach { it.detachModelElementObserver(emitter) } }
                }
                is StationNetwork -> {
                    val emitter = NetworkAnimationEmitter(element)
                    element.attachNetworkObserver(emitter)
                    unregisterActions.add { element.detachNetworkObserver(emitter) }
                }
                is Station -> {
                    // Per-station entity flow (the shared, stateless emitter observes all stations).
                    element.attachStationObserver(stationEmitter)
                    unregisterActions.add { element.detachStationObserver(stationEmitter) }
                }
                is AgentModel -> {
                    // Coordinates per-agent animation: announces each agent and wires its
                    // statechart/mailbox emitters. Transient agents are caught as they register;
                    // permanent agents are snapshotted at replication start (see the lifecycle
                    // observer's beforeReplication). Position sampling is still opt-in.
                    val coordinator = AgentAnimationCoordinator(element, overlays)
                    coordinator.attach()
                    agentCoordinators.add(coordinator)
                    unregisterActions.add { coordinator.detach() }
                }
            }
        }
        // Responses and counters come from the model's curated statistical-variable lists.
        val responseEmitter = ResponseAnimationEmitter()
        val offByDefault = model.notCapturedByDefault()
        for (response in model.responses) {
            if (!captureSpec.capturesStatistic(ElementKind.RESPONSE, response.name, offByDefault)) continue
            val element = response as ModelElement
            element.attachModelElementObserver(responseEmitter)
            unregisterActions.add { element.detachModelElementObserver(responseEmitter) }
        }
        for (counter in model.counters) {
            if (!captureSpec.capturesStatistic(ElementKind.COUNTER, counter.name, offByDefault)) continue
            val element = counter as ModelElement
            element.attachModelElementObserver(responseEmitter)
            unregisterActions.add { element.detachModelElementObserver(responseEmitter) }
        }
    }

    /**
     * Runs every emitter undo action, detaches the lifecycle observer, restores the model's null
     * sink, and closes the [output] writer. Idempotent: a second call is a no-op.
     *
     * If the experiment started but did not end (the run threw), it first writes what the sink
     * holds, so the trace keeps the run up to the failure in either [Mode], and then writes
     * [AnimationEvent.RunEndedAbnormally] as the trace's last line. A run that ends normally, or a
     * capture closed before any run, writes no such event.
     */
    override fun close() {
        if (closed) return
        closed = true
        unregisterActions.forEach { runCatching { it() } }
        unregisterActions.clear()
        agentCoordinators.clear()
        observer?.let { model.detachModelElementObserver(it) }
        observer = null
        if (experimentStarted && !experimentEnded) {
            // The run threw, so afterExperiment never ran: flush a MEMORY buffer, or drain the ASYNC
            // queue and join its writer thread, before the marker and the writer close. Every wrapping
            // sink forwards onExperimentEnd to the base sink.
            runCatching { installedSink.onExperimentEnd() }
            runCatching {
                output.write(AnimationEvent.RunEndedAbnormally(model.time, model.currentReplicationNumber))
            }
        }
        // On a normal run the sink's onExperimentEnd already ran in afterExperiment; now release the
        // model's sink, unless another capture has since installed its own, and close the writer.
        if (model.animationSink === installedSink) model.animationSink = NullAnimationSink
        output.close()
    }

    /**
     * Emits experiment/replication marker events and drives the sink lifecycle. All
     * callbacks fire on the simulation thread at the corresponding model boundaries.
     */
    private inner class LifecycleObserver(private val model: Model) : ModelElementObserver() {

        private fun emit(event: AnimationEvent) {
            // Lifecycle markers are structural framing, not windowed content: hand them straight to the
            // sink chain, which decides retention by replication scope (ReplicationSelectingSink) and lets
            // them bypass the time window (WindowedAnimationSink). This observer only exists while animation
            // is on, so there is no "free when off" concern here; content emitters keep their isActive guard.
            model.animationSink.emit(event)
        }

        override fun beforeExperiment(modelElement: ModelElement) {
            experimentStarted = true
            experimentEnded = false
            emit(AnimationEvent.ExperimentStarted(model.time, model.experimentName, model.numberOfReplications))
        }

        override fun beforeReplication(modelElement: ModelElement) {
            val r = model.currentReplicationNumber
            model.animationSink.onReplicationStart(r) // set capture state before emitting markers
            emit(AnimationEvent.ReplicationStarted(model.time, r))
            // Say what the moves' coordinates are, before any move is made.
            for (event in spatialModelDefinitions(model, model.time)) model.animationSink.emit(event)
            // Each depot as it stands, then every pool's members: each replication starts from the declared members.
            for (event in poolStateEvents(model, model.time, captureSpec)) model.animationSink.emit(event)
            // Snapshot permanent agents now that the sink is capturing (they registered at
            // construction, before this capture was installed).
            agentCoordinators.forEach { it.snapshotExistingAgents() }
        }

        override fun afterReplication(modelElement: ModelElement) {
            val r = model.currentReplicationNumber
            emit(AnimationEvent.ReplicationEnded(model.time, r))
            model.animationSink.onReplicationEnd(r) // flush this replication's batch
        }

        override fun afterExperiment(modelElement: ModelElement) {
            experimentEnded = true
            emit(AnimationEvent.ExperimentEnded(model.time, model.experimentName))
            model.animationSink.onExperimentEnd() // drain async / flush trailing events
            // Flush bytes to disk now, while still inside the run, so a consumer awaiting the
            // run result can read a complete trace without racing the writer close in close().
            output.flush()
        }
    }

    companion object {
        /**
         *  The KSLCore version recorded in the jar's manifest, written into each trace header so a
         *  trace says which library produced it. Null when running from classes rather than the jar.
         */
        val libraryVersion: String? by lazy { AnimationCapture::class.java.`package`?.implementationVersion }

        /** Throws when two guide paths of [model] share a key; [AnimationInventory.guidedPathKeyConflicts] is the check. */
        private fun requireDistinctGuidePathKeys(model: Model) {
            val keyConflicts = AnimationInventory.guidedPathKeyConflicts(model)
            require(keyConflicts.isEmpty()) {
                "The guide paths of model '${model.name}' cannot be told apart in a trace: ${keyConflicts.joinToString(" ")}"
            }
        }

        /**
         * Creates a [JsonLinesAnimationOutput] for [traceFile] and captures [model] into it — the
         * common case, so a caller needs only a model and a destination path. A model that cannot be captured is
         * refused before [traceFile] is opened, so a file already there is left as it was.
         *
         * @throws IllegalArgumentException if two guide paths of the model share a key, as
         *   [AnimationInventory.guidedPathKeyConflicts] reports, or if [asyncCapacity] is below 1 in the async mode
         */
        fun toFile(
            model: Model,
            traceFile: Path,
            mode: Mode = Mode.MEMORY,
            capturedReplications: Set<Int>? = setOf(1),
            captureSpec: CaptureSpec = CaptureSpec(),
            overlays: OverlaySpec = OverlaySpec.OFF,
            asyncCapacity: Int = AsyncAnimationSink.DEFAULT_CAPACITY,
            description: String? = null,
            kslVersion: String? = libraryVersion
        ): AnimationCapture {
            requireDistinctGuidePathKeys(model)
            require(mode != Mode.ASYNC || asyncCapacity >= 1) { "asyncCapacity ($asyncCapacity) must be >= 1" }
            return AnimationCapture(
                model, JsonLinesAnimationOutput.toFile(traceFile), mode, capturedReplications,
                captureSpec, overlays, asyncCapacity, description, kslVersion
            )
        }
    }
}

/**
 * Carries the capture selection on the model's sink, so emitters that are not registered per element
 * can honour it. Passes every event through; the selection is applied by the emitters themselves.
 */
private class CaptureSpecSink(
    private val delegate: AnimationSink,
    override val captureSpec: CaptureSpec
) : AnimationSink by delegate
