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

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * The root of the strongly-typed animation event hierarchy. Each concrete
 * subclass describes one thing that happened during a simulation run that a
 * replay renderer may want to visualize.
 *
 * Design contract (see the animation implementation plan, requirement F3):
 *  - Every event records the simulated time at which it occurred via [simTime].
 *  - Every field is a primitive, a `String`, or an enum-like `String` tag. No
 *    field references a live KSL object. This keeps events safe to hand to
 *    another thread and trivial to serialize.
 *  - An entity (or any `QObject`) is identified by its native numeric id as a
 *    `Long` (e.g. `entityId`); no integer-to-string conversion is performed on
 *    the simulation thread. Model elements (queues, resources, stations,
 *    signals, ...) and agents are identified by their `String` name, which is
 *    already their natural identity. No identifier incurs a per-event
 *    numeric-to-string conversion.
 *  - Spatial events carry `x`/`y`/`z`. `z` defaults to `0.0` so 2D models read
 *    naturally while 3D agent models (Dynamics3D, Voxel, Travel3D) are supported
 *    without a later breaking change (decision D7).
 *
 * The hierarchy is `sealed` so the compiler can check that event-handling
 * `when` blocks are exhaustive, and so `kotlinx.serialization` can emit and read
 * the events polymorphically. Each subclass is tagged with a stable, short
 * [SerialName] that becomes the value of the `"event"` discriminator field in the
 * JSON form. The serial names are part of the on-disk trace format and must not
 * be changed casually; the Kotlin class names may be refactored freely.
 *
 * @property simTime the simulated time, in the model's base time unit, at which
 *           the event occurred
 */
/** Why a movable/transport resource is moving (10.8/C2): repositioning empty, carrying an entity, or going home. */
@Serializable
enum class MoverMode { EMPTY, TRANSPORTING, RETURNING_HOME }

@Serializable
sealed class AnimationEvent {

    abstract val simTime: Double

    // ──────────────────────────────────────────────────────────────────────
    //  Simulation lifecycle
    // ──────────────────────────────────────────────────────────────────────

    /** The experiment (a set of replications) has begun. */
    @Serializable
    @SerialName("ExperimentStarted")
    data class ExperimentStarted(
        override val simTime: Double,
        val experimentName: String,
        val numberOfReplications: Int
    ) : AnimationEvent()

    /** A replication has begun. Delimits a replication block in the trace stream. */
    @Serializable
    @SerialName("ReplicationStarted")
    data class ReplicationStarted(
        override val simTime: Double,
        val replicationNumber: Int
    ) : AnimationEvent()

    /** A replication has ended. */
    @Serializable
    @SerialName("ReplicationEnded")
    data class ReplicationEnded(
        override val simTime: Double,
        val replicationNumber: Int
    ) : AnimationEvent()

    /** The experiment has ended; no further events follow for this run. */
    @Serializable
    @SerialName("ExperimentEnded")
    data class ExperimentEnded(
        override val simTime: Double,
        val experimentName: String
    ) : AnimationEvent()

    /**
     *  The run stopped by throwing an exception: no [ReplicationEnded] or [ExperimentEnded] follows.
     *  It is the last line of such a trace, written when the capture is closed, so a player can say
     *  that the run ended abnormally at [simTime]. A run that ends normally has no such event.
     *
     *  @param simTime the simulation time when the run stopped
     *  @param replicationNumber the replication that was running, 0 if none had started. It is given even
     *    when the capture left that replication out, so the trace may hold none of its events.
     */
    @Serializable
    @SerialName("RunEndedAbnormally")
    data class RunEndedAbnormally(
        override val simTime: Double,
        val replicationNumber: Int = 0
    ) : AnimationEvent()

    // ──────────────────────────────────────────────────────────────────────
    //  Entity lifecycle
    // ──────────────────────────────────────────────────────────────────────

    /** A new entity has been created. [entityType] is the entity's class/type label. */
    @Serializable
    @SerialName("EntityCreated")
    data class EntityCreated(
        override val simTime: Double,
        val entityId: Long,
        val entityType: String
    ) : AnimationEvent()

    /** An entity has been disposed normally (it finished its process). */
    @Serializable
    @SerialName("EntityDisposed")
    data class EntityDisposed(
        override val simTime: Double,
        val entityId: Long
    ) : AnimationEvent()

    /** An entity's process ended abnormally (terminated/failed). */
    @Serializable
    @SerialName("EntityTerminated")
    data class EntityTerminated(
        override val simTime: Double,
        val entityId: Long
    ) : AnimationEvent()

    // ──────────────────────────────────────────────────────────────────────
    //  Process lifecycle
    // ──────────────────────────────────────────────────────────────────────

    /** A process coroutine has been activated for an entity. */
    @Serializable
    @SerialName("ProcessActivated")
    data class ProcessActivated(
        override val simTime: Double,
        val entityId: Long,
        val processName: String
    ) : AnimationEvent()

    /** A process coroutine has run to completion for an entity. */
    @Serializable
    @SerialName("ProcessCompleted")
    data class ProcessCompleted(
        override val simTime: Double,
        val entityId: Long,
        val processName: String
    ) : AnimationEvent()

    // ──────────────────────────────────────────────────────────────────────
    //  Delays
    // ──────────────────────────────────────────────────────────────────────

    /**
     * An entity has started a timed delay. [arrivalTime] is the simulated time at
     * which the delay will end (`simTime + duration`); carrying it lets the
     * renderer drive a progress indicator without re-deriving it.
     */
    @Serializable
    @SerialName("DelayStarted")
    data class DelayStarted(
        override val simTime: Double,
        val entityId: Long,
        val duration: Double,
        val arrivalTime: Double,
        val suspensionName: String? = null
    ) : AnimationEvent()

    /** An entity's delay has ended. */
    @Serializable
    @SerialName("DelayEnded")
    data class DelayEnded(
        override val simTime: Double,
        val entityId: Long,
        val suspensionName: String? = null
    ) : AnimationEvent()

    /**
     *  An entity's `delayOrInterrupt` ended early because units of a resource it depends on went missing;
     *  emitted after its `DelayEnded`. The cause is `FAILURE` or `PREEMPTION`.
     */
    @Serializable
    @SerialName("DelayInterrupted")
    data class DelayInterrupted(
        override val simTime: Double,
        val entityId: Long,
        val suspensionName: String?,
        val resourceName: String,
        val cause: String
    ) : AnimationEvent()

    // ──────────────────────────────────────────────────────────────────────
    //  Seize / release of resources
    // ──────────────────────────────────────────────────────────────────────

    /** An entity's seize request was enqueued waiting for a resource. */
    @Serializable
    @SerialName("SeizeQueued")
    data class SeizeQueued(
        override val simTime: Double,
        val entityId: Long,
        val resourceName: String,
        val queueName: String,
        val amountRequested: Int
    ) : AnimationEvent()

    /** An entity is suspended waiting for units of a resource to become available. */
    @Serializable
    @SerialName("SeizeWaiting")
    data class SeizeWaiting(
        override val simTime: Double,
        val entityId: Long,
        val resourceName: String
    ) : AnimationEvent()

    /**
     * An entity's seize request left the queue named [queueName] without being given units of
     * [resourceName], and the entity goes on: the request was one of several things the entity waited
     * for and another came first or the time ran out, or the request was moved to wait for something
     * else. A request that leaves because its entity's process was terminated is not reported here;
     * `EntityTerminated` reports that.
     */
    @Serializable
    @SerialName("SeizeWithdrawn")
    data class SeizeWithdrawn(
        override val simTime: Double,
        val entityId: Long,
        val resourceName: String,
        val queueName: String
    ) : AnimationEvent()

    /** Units of a resource have been allocated to an entity. */
    @Serializable
    @SerialName("SeizeAllocated")
    data class SeizeAllocated(
        override val simTime: Double,
        val entityId: Long,
        val resourceName: String,
        val amountAllocated: Int
    ) : AnimationEvent()

    /** An entity has released units of a resource. */
    @Serializable
    @SerialName("Released")
    data class Released(
        override val simTime: Double,
        val entityId: Long,
        val resourceName: String,
        val amountReleased: Int
    ) : AnimationEvent()

    /**
     * A preemption took [amount] units of a resource from the entity [lenderEntityId], which keeps its
     * allocation but is held, and lent them to the entity [borrowerEntityId]. The units are drawn with the
     * borrower, whose `SeizeAllocated` counts them, until an [AnimationEvent.ResourceUnitsReturned] gives them back. A reader
     * that does not know this event skips it, and draws the lender at the units too.
     *
     * When the borrower releases and the units pass straight to a waiting preemptor that outranks the lender, no
     * event says so: the lender's units stay lent, and the borrower's `Released` and the new borrower's
     * `SeizeAllocated` move them to the new borrower. [borrowerEntityId] then no longer names who holds them.
     */
    @Serializable
    @SerialName("ResourceUnitsLent")
    data class ResourceUnitsLent(
        override val simTime: Double,
        val resourceName: String,
        val lenderEntityId: Long,
        val borrowerEntityId: Long,
        val amount: Int
    ) : AnimationEvent()

    /** [amount] units lent from the entity [entityId] came back to it at the end of a loan. */
    @Serializable
    @SerialName("ResourceUnitsReturned")
    data class ResourceUnitsReturned(
        override val simTime: Double,
        val resourceName: String,
        val entityId: Long,
        val amount: Int
    ) : AnimationEvent()

    // ──────────────────────────────────────────────────────────────────────
    //  Resource and queue state
    // ──────────────────────────────────────────────────────────────────────

    /**
     * A resource changed state. Covers both the process-view `Resource` and the
     * station-package `SResource`. [state] is a `String` tag (e.g. "Busy",
     * "Idle", "Failed", "Inactive") so the renderer needs no enum dependency.
     */
    @Serializable
    @SerialName("ResourceStateChanged")
    data class ResourceStateChanged(
        override val simTime: Double,
        val resourceName: String,
        val state: String,
        val busyUnits: Int,
        val capacity: Int
    ) : AnimationEvent()

    /**
     * A resource joined or left a pool. Written when a resource moves between pools during a run (a transfer or a
     * release into another pool), with both pools named; when a located depot's resource is left away from the depot
     * by a terminated taker and so belongs to no pool, with [toPool] null; and at each replication's start, once for each member of
     * each captured pool with [fromPool] null, so a trace alone places every member. An event with no [fromPool]
     * adds a membership and replaces none: a resource in several pools reads as several memberships. A player
     * clears every pool's membership at each `ReplicationStarted`, before that replication's membership events.
     */
    @Serializable
    @SerialName("PoolMembershipChanged")
    data class PoolMembershipChanged(
        override val simTime: Double,
        val resourceName: String,
        val fromPool: String? = null,
        val toPool: String? = null
    ) : AnimationEvent()

    /**
     * A depot as it stands at the start of a replication: its own pool, its spaces and its two queues, and for a
     * depot at a location, the location's name. Written at each replication's start before the membership events,
     * because a depot's spaces may differ from run to run.
     */
    @Serializable
    @SerialName("DepotDefined")
    data class DepotDefined(
        override val simTime: Double,
        val name: String,
        val poolName: String,
        val spaces: Int,
        val takeQueueName: String,
        val returnQueueName: String,
        val locationName: String? = null
    ) : AnimationEvent()

    /** A queue's length changed. Covers every queue type (one shared event). */
    @Serializable
    @SerialName("QueueLengthChanged")
    data class QueueLengthChanged(
        override val simTime: Double,
        val queueName: String,
        val length: Int
    ) : AnimationEvent()

    /**
     * A specific QObject/entity entered a queue. Lets a renderer show the *identified* members of any
     * queue (and style them by type), not just a count (8C.2). Covers every queue type.
     */
    @Serializable
    @SerialName("QObjectEnqueued")
    data class QObjectEnqueued(
        override val simTime: Double,
        val entityId: Long,
        val queueName: String
    ) : AnimationEvent()

    /** A specific QObject/entity left a queue (8C.2). */
    @Serializable
    @SerialName("QObjectDequeued")
    data class QObjectDequeued(
        override val simTime: Double,
        val entityId: Long,
        val queueName: String
    ) : AnimationEvent()

    // ──────────────────────────────────────────────────────────────────────
    //  Hold / signal
    // ──────────────────────────────────────────────────────────────────────

    /** An entity entered a hold queue. */
    @Serializable
    @SerialName("HoldEntered")
    data class HoldEntered(
        override val simTime: Double,
        val entityId: Long,
        val holdName: String
    ) : AnimationEvent()

    /** An entity was released from a hold queue. */
    @Serializable
    @SerialName("HoldReleased")
    data class HoldReleased(
        override val simTime: Double,
        val entityId: Long,
        val holdName: String
    ) : AnimationEvent()

    /** An entity is waiting for a signal. */
    @Serializable
    @SerialName("WaitingForSignal")
    data class WaitingForSignal(
        override val simTime: Double,
        val entityId: Long,
        val signalName: String
    ) : AnimationEvent()

    /** An entity received the signal it was waiting for. */
    @Serializable
    @SerialName("SignalReceived")
    data class SignalReceived(
        override val simTime: Double,
        val entityId: Long,
        val signalName: String
    ) : AnimationEvent()

    /**
     * A wait with a time limit ended because the time ran out, before anything it was waiting for
     * happened. The entity continues its process at this time.
     */
    @Serializable
    @SerialName("WaitTimedOut")
    data class WaitTimedOut(
        override val simTime: Double,
        val entityId: Long,
        val suspensionName: String?
    ) : AnimationEvent()

    // ──────────────────────────────────────────────────────────────────────
    //  Spatial movement (process view)
    // ──────────────────────────────────────────────────────────────────────

    /**
     * An entity began a point-to-point move at constant [velocity]. The renderer
     * reconstructs the entity's position at any replay time by interpolating from
     * `(fromX, fromY, fromZ)` to `(toX, toY, toZ)` between [simTime] and [arrivalTime],
     * along the [waypoints] when there are any and in a straight line otherwise. This same
     * contract covers the agent-layer travel primitives, whose legs are straight-line
     * constant-velocity.
     *
     * [spatialModelName] names the spatial model the move is in: the name of a
     * [SpatialModelDefined] event, or for a guide path the network's name
     * (`GuidedPathDefined.networkName`, not its `spaceName`). On a great-circle model the
     * coordinates are NaN and [fromGeo] and [toGeo] give the latitude and longitude.
     */
    @Serializable
    @SerialName("MoveStarted")
    data class MoveStarted(
        override val simTime: Double,
        val entityId: Long,
        val fromX: Double,
        val fromY: Double,
        val toX: Double,
        val toY: Double,
        val velocity: Double,
        val duration: Double,
        val arrivalTime: Double,
        val fromZ: Double = 0.0,
        val toZ: Double = 0.0,
        /**
         * Names of the origin/destination locations, when the move is between named locations.
         * Carried so a renderer can place the move by **name** for spatial models that have no
         * coordinates (e.g. `DistancesModel`, whose `from*`/`to*` are `NaN`): the renderer resolves
         * the names against the layout (decision 8H.3). Null for coordinate-only moves.
         */
        val fromLocationName: String? = null,
        val toLocationName: String? = null,
        /** The points the move passes through, in order, ends excluded; empty for a straight move. */
        val waypoints: List<MoveWaypoint> = emptyList(),
        /** The spatial model of the move; null in a trace written before it was recorded. */
        val spatialModelName: String? = null,
        /** The origin's latitude and longitude on a great-circle model; null otherwise. */
        val fromGeo: GeoPoint? = null,
        /** The destination's latitude and longitude on a great-circle model; null otherwise. */
        val toGeo: GeoPoint? = null
    ) : AnimationEvent()

    /**
     * An entity completed a move and is at rest at `(toX, toY, toZ)`, in the spatial model named
     * [spatialModelName]; [toGeo] gives the latitude and longitude on a great-circle model.
     * [toLocationName] names the location it reached, as [MoveStarted.toLocationName] does; it is null
     * for a point the move stopped at part way along a leg, and in a trace written before it was recorded.
     */
    @Serializable
    @SerialName("MoveCompleted")
    data class MoveCompleted(
        override val simTime: Double,
        val entityId: Long,
        val toX: Double,
        val toY: Double,
        val toZ: Double = 0.0,
        val spatialModelName: String? = null,
        val toGeo: GeoPoint? = null,
        val toLocationName: String? = null
    ) : AnimationEvent()

    /**
     * A named spatial element (e.g. a movable/transport resource) started moving (8K.5). Mirrors
     * [MoveStarted] but is keyed by [name] (the spatial element's name) rather than an entity id, so
     * the renderer can animate the resource itself — including *empty* repositioning that carries no
     * entity. Carries location names so coordinate-free spaces (DistancesModel) resolve by name (8H.3).
     * Its [waypoints], [spatialModelName], [fromGeo] and [toGeo] mean what they mean on [MoveStarted]; a
     * free-path fleet's body moves are linked to their space by [spatialModelName].
     */
    @Serializable
    @SerialName("SpatialElementMoved")
    data class SpatialElementMoved(
        override val simTime: Double,
        val name: String,
        val fromX: Double, val fromY: Double, val fromZ: Double = 0.0,
        val toX: Double, val toY: Double, val toZ: Double = 0.0,
        val velocity: Double,
        val duration: Double,
        val arrivalTime: Double,
        val fromLocationName: String? = null,
        val toLocationName: String? = null,
        /** Why the mover is moving (10.8/C2): EMPTY repositioning, TRANSPORTING an entity, or RETURNING_HOME. */
        val mode: MoverMode = MoverMode.EMPTY,
        /** The carried entity when [mode] is TRANSPORTING (else null), so the renderer can draw it on the mover. */
        val carriedEntityId: Long? = null,
        val carriedEntityType: String? = null,
        val waypoints: List<MoveWaypoint> = emptyList(),
        val spatialModelName: String? = null,
        val fromGeo: GeoPoint? = null,
        val toGeo: GeoPoint? = null
    ) : AnimationEvent()

    /**
     * A named spatial element finished moving (8K.5), in the spatial model named [spatialModelName];
     * [toGeo] gives the latitude and longitude on a great-circle model. [toLocationName] names the
     * location it reached, as [SpatialElementMoved.toLocationName] does; it is null for a point the move
     * stopped at part way along a leg, and in a trace written before it was recorded.
     */
    @Serializable
    @SerialName("SpatialElementMoveCompleted")
    data class SpatialElementMoveCompleted(
        override val simTime: Double,
        val name: String,
        val toX: Double, val toY: Double, val toZ: Double = 0.0,
        val spatialModelName: String? = null,
        val toGeo: GeoPoint? = null,
        val toLocationName: String? = null
    ) : AnimationEvent()

    /**
     * Records an agent projection's spatial dimensions (8K.6a), so the renderer can draw the space
     * backdrop **from the trace** when the layout omits a `gridSpace`/`continuousSpace`. [kind] is
     * "Grid" (uses [cols]/[rows]/[cellSize]) or "Continuous" (uses [xMin]/[xMax]/[yMin]/[yMax]).
     * [units] says what the coordinates count: `SpaceUnits.CELLS` for a grid (a cell has no physical
     * size; a layout supplies one), `SpaceUnits.WORLD` for a continuous space, and empty in a trace
     * written before it was recorded.
     *
     * A space with height says so in three more fields: a continuous volume gives its height range
     * ([zMin], [zMax]), and a voxel space keeps the kind "Grid" and gives a positive number of [layers]
     * stacked over its columns and rows. A flat space leaves all three at zero, as a trace written before
     * they were recorded does.
     */
    @Serializable
    @SerialName("SpaceDefined")
    data class SpaceDefined(
        override val simTime: Double,
        val name: String,
        val kind: String,
        val cols: Int = 0, val rows: Int = 0, val cellSize: Double = 1.0,
        val xMin: Double = 0.0, val xMax: Double = 0.0, val yMin: Double = 0.0, val yMax: Double = 0.0,
        val torus: Boolean = false,
        val units: String = "",
        val zMin: Double = 0.0,
        val zMax: Double = 0.0,
        val layers: Int = 0
    ) : AnimationEvent()

    /**
     * Defines a spatial model that moves are made in (a plane, a rectangular grid, a table of
     * distances, the earth's surface, or a guide-path network that no guide-path space draws), so a
     * reader knows what the move events' coordinates are. Emitted at each replication start for every
     * spatial model the model's elements use, and restated at a capture window's start. Move events
     * name it through their `spatialModelName`.
     *
     * [kind] is "Plane", "RectangularGrid", "Distances", "GreatCircle" or "GuidedPathNetwork". [units]
     * is one of the `SpaceUnits` tags: `WORLD` coordinates, `NAMES` (no coordinates; places are
     * resolved by name), or `DEGREES` (latitude and longitude, carried in the move events' `GeoPoint`s).
     * A rectangular grid also gives [rows], [cols], [cellWidth], [cellHeight], its upper-left corner
     * ([originX], [originY]), [width] and [height], and [yDown] is true: y increases downward.
     */
    @Serializable
    @SerialName("SpatialModelDefined")
    data class SpatialModelDefined(
        override val simTime: Double,
        val name: String,
        val kind: String,
        val units: String = "",
        val yDown: Boolean = false,
        val rows: Int = 0,
        val cols: Int = 0,
        val cellWidth: Double = Double.NaN,
        val cellHeight: Double = Double.NaN,
        val originX: Double = 0.0,
        val originY: Double = 0.0,
        val width: Double = Double.NaN,
        val height: Double = Double.NaN
    ) : AnimationEvent()

    /**
     * Defines a network (graph) backdrop with auto-laid-out [nodes] and weighted [edges] (G7). Emitted once per
     * replication after the model wires the graph (e.g. in `initialize()`), since a
     * [ksl.modeling.agent.NetworkProjection] is non-spatial — node positions are assigned by a layout at
     * snapshot time. Agents are emitted at the same node positions ([AgentPositionChanged]) so their state
     * colors render on top of the edges. [positionsProposed] is true for such a network: KSL placed the
     * nodes, so an application may lay the network out again.
     */
    @Serializable
    @SerialName("NetworkDefined")
    data class NetworkDefined(
        override val simTime: Double,
        val name: String,
        val nodes: List<NetworkNodeDef> = emptyList(),
        val edges: List<NetworkEdgeDef> = emptyList(),
        /** True when KSL placed the positions (the model gave none); an application may lay the space out again. */
        val positionsProposed: Boolean = false,
        /** True when each edge runs from its first node to its second only; false when edges run both ways. */
        val directed: Boolean = false
    ) : AnimationEvent()

    /**
     * A flow-field distance gradient over the grid space [spaceName] (G11): a one-time per-replication
     * snapshot (the field is computed once at initialize()). [cells] gives reachable cells with their
     * distance-to-goal; [maxDistance] anchors the heatmap color ramp; [cellSize]/[originX]/[originY] place
     * the grid in world coordinates. Opt-in (off by default) — an "agent debugging / teaching" overlay.
     * A field over a voxel space gives its number of [layers], each reachable voxel's layer in its cell, and
     * the bottom layer's height [originZ]; layer k spans k·cellSize to (k+1)·cellSize above it. A field over
     * a flat grid leaves both at zero.
     */
    @Serializable
    @SerialName("FlowFieldDefined")
    data class FlowFieldDefined(
        override val simTime: Double,
        val spaceName: String,
        val cols: Int,
        val rows: Int,
        val cellSize: Double,
        val originX: Double,
        val originY: Double,
        val cells: List<FlowCell> = emptyList(),
        val maxDistance: Double = 0.0,
        val layers: Int = 0,
        val originZ: Double = 0.0
    ) : AnimationEvent()

    /**
     * A route the model planned for an agent (G12): the polyline [points] in world coordinates, reported by the
     * model right after it computes a path (e.g. A-star / network shortest path). Opt-in (off by default), emitted
     * only when the model calls reportPlannedPath — a teaching/debugging overlay showing intended vs actual.
     */
    @Serializable
    @SerialName("PlannedPath")
    data class PlannedPath(
        override val simTime: Double,
        val agentName: String,
        val points: List<PathPoint> = emptyList()
    ) : AnimationEvent()

    /**
     * A transient highlight ("pulse") the model reports at a world location when something noteworthy happens
     * there — e.g. a delivery completes at a drop-off point (G-animated). Reported by the model via
     * `reportMarkerPulse`; opt-in (off by default), so a normal run pays zero cost. The renderer draws an
     * expanding, fading ring centered on ([x],[y]) over the window `[simTime, simTime + holdTime]` (model time);
     * [label] and [colorHex] (e.g. "#1f77b4") are optional styling. A teaching/demo overlay — it visualizes a
     * domain event, not agent internals, but rides the same capture/display gates as G10–G12.
     */
    @Serializable
    @SerialName("MarkerPulsed")
    data class MarkerPulsed(
        override val simTime: Double,
        val x: Double,
        val y: Double,
        val z: Double = 0.0,
        val holdTime: Double = 1.0,
        val label: String? = null,
        val colorHex: String? = null
    ) : AnimationEvent()

    /**
     * A sampled per-agent velocity ([vx],[vy],[vz]) and/or net steering force ([fx],[fy],[fz]) for the vector
     * overlay. Rate-limited by the sampler's interval (default 5/sec), decoupled from the model's
     * integration step. A NaN component means it wasn't captured; 2D dynamics leave [vz] and [fz] NaN.
     * Opt-in (off by default) — the volume-sensitive overlay.
     */
    @Serializable
    @SerialName("AgentVectorSampled")
    data class AgentVectorSampled(
        override val simTime: Double,
        val agentName: String,
        val projectionName: String,
        val vx: Double = Double.NaN,
        val vy: Double = Double.NaN,
        val fx: Double = Double.NaN,
        val fy: Double = Double.NaN,
        val vz: Double = Double.NaN,
        val fz: Double = Double.NaN
    ) : AnimationEvent()

    // ──────────────────────────────────────────────────────────────────────
    //  Conveyor
    // ──────────────────────────────────────────────────────────────────────

    /** An entity requested access to a conveyor at an entry location. */
    @Serializable
    @SerialName("ConveyorAccessRequested")
    data class ConveyorAccessRequested(
        override val simTime: Double,
        val entityId: Long,
        val conveyorName: String,
        val entryLocation: String
    ) : AnimationEvent()

    /** An entity's conveyor entry was blocked (could not board yet). */
    @Serializable
    @SerialName("ConveyorEntryBlocked")
    data class ConveyorEntryBlocked(
        override val simTime: Double,
        val entityId: Long,
        val conveyorName: String,
        val entryLocation: String
    ) : AnimationEvent()

    /** An entity began riding a conveyor from one location toward another. */
    @Serializable
    @SerialName("ConveyorRideStarted")
    data class ConveyorRideStarted(
        override val simTime: Double,
        val entityId: Long,
        val conveyorName: String,
        val fromLocation: String,
        val toLocation: String
    ) : AnimationEvent()

    /** An entity reached its conveyor destination. */
    @Serializable
    @SerialName("ConveyorDestinationReached")
    data class ConveyorDestinationReached(
        override val simTime: Double,
        val entityId: Long,
        val conveyorName: String,
        val location: String
    ) : AnimationEvent()

    /** An entity exited (fully off) a conveyor. */
    @Serializable
    @SerialName("ConveyorExited")
    data class ConveyorExited(
        override val simTime: Double,
        val entityId: Long,
        val conveyorName: String,
        val location: String
    ) : AnimationEvent()

    /**
     * The static cell structure of a conveyor (emitted once per replication, at the conveyor's
     * initialize). [anchorLocations] and [anchorCells] are parallel lists giving each named entry/
     * exit location and its cell index along the belt, so a renderer can map any cell index to a
     * world position by interpolating between the (layout-positioned) named anchors (8G.6).
     */
    @Serializable
    @SerialName("ConveyorDefined")
    data class ConveyorDefined(
        override val simTime: Double,
        val conveyorName: String,
        val anchorLocations: List<String>,
        val anchorCells: List<Int>
    ) : AnimationEvent()

    /**
     * A conveyed item advanced to cell [cellIndex] of its conveyor (the single
     * `ConveyorRequest.moveForwardOneCell` chokepoint). The renderer maps the cell index to a world
     * position via the conveyor's [ConveyorDefined] anchors and interpolates between consecutive
     * samples — the conveyor analog of the agent position stream (8G.5). Captures accumulation and
     * blocking for free: when an item cannot advance, no event fires and it holds on the belt.
     */
    @Serializable
    @SerialName("ConveyorItemMoved")
    data class ConveyorItemMoved(
        override val simTime: Double,
        val entityId: Long,
        val conveyorName: String,
        val cellIndex: Int
    ) : AnimationEvent()

    // ──────────────────────────────────────────────────────────────────────
    //  Guided path transporters
    // ──────────────────────────────────────────────────────────────────────

    /**
     * The static guide path of a `GuidedPathTransportSystem` (emitted once per replication, at the
     * system's initialize). [intersections] carry world coordinates, so unlike a conveyor the guide
     * path needs no authored layout: a link is drawn between the two intersections it names, and a
     * transporter reported on zone *k* of a link with *n* zones is placed by interpolating that
     * fraction along it. When a network is built without coordinates, KSL lays it out from its link
     * lengths, so the coordinates are always finite. [links] also say which are two-way and which are
     * spurs, because those are the two features a viewer most needs to see when reading congestion.
     *
     * [transporters] describes each vehicle's size and capacity, so a multi-zone vehicle can be drawn
     * covering its zones. [spaceName] is the owning space element's unique name; every guided event
     * carries it, so two networks that happen to share a name stay distinct. Key on it, not on
     * [networkName]. A network that no guide-path space uses has no [spaceName] and no transporters,
     * and is keyed by its [networkName]. [positionsProposed] is true when the network was built without coordinates and KSL
     * laid it out, so an application may lay it out again.
     */
    @Serializable
    @SerialName("GuidedPathDefined")
    data class GuidedPathDefined(
        override val simTime: Double,
        val networkName: String,
        val intersections: List<GuidedPathIntersectionDef> = emptyList(),
        val links: List<GuidedPathLinkDef> = emptyList(),
        val transporters: List<GuidedTransporterDef> = emptyList(),
        val spaceName: String? = null,
        /** True when KSL placed the positions (the model gave none); an application may lay the space out again. */
        val positionsProposed: Boolean = false
    ) : AnimationEvent()

    /**
     * A transporter took possession of a zone, which is the guided-path analogue of
     * [ConveyorItemMoved] and the same trick: the renderer interpolates between consecutive
     * samples rather than being told a continuous position.
     *
     * [linkName] is null when the transporter is standing at an intersection, where [zoneIndex] has
     * no meaning and is zero; on a link, [zoneIndex] is one-based from the link's begin end.
     *
     * Blocking needs no event of its own here, and that is the point of sampling on entry: a
     * transporter that cannot claim the space ahead simply emits nothing and stays where the
     * renderer last put it, so congestion appears as stillness without anything having to say so.
     *
     * Zone names follow one rule, unique within a network: a link zone is named
     * `<link name>.Zone<k>` and an intersection zone takes the intersection's name.
     */
    @Serializable
    @SerialName("GuidedTransporterMoved")
    data class GuidedTransporterMoved(
        override val simTime: Double,
        val transporterName: String,
        val networkName: String,
        val zoneName: String,
        val linkName: String? = null,
        val zoneIndex: Int = 0,
        val spaceName: String? = null
    ) : AnimationEvent()

    /**
     * A transporter changed what it is doing: travelling empty, carrying, returning, blocked, or
     * idle. [state] is the transporter state's own name.
     *
     * This is what lets a viewer tell the two kinds of stillness apart. A transporter parked with
     * nothing to do and one stopped because the path ahead is taken look identical on a canvas, and
     * they mean opposite things about the design.
     */
    @Serializable
    @SerialName("GuidedTransporterStateChanged")
    data class GuidedTransporterStateChanged(
        override val simTime: Double,
        val transporterName: String,
        val networkName: String,
        val state: String,
        val spaceName: String? = null,
        /** True when the transporter was stopped by something outside it (a breakdown, a flat battery,
         *  a gate) rather than being idle; the state then reads IDLE. */
        val halted: Boolean = false,
        /** While BLOCKED, the zone it is waiting to enter. */
        val awaitedZoneName: String? = null,
        /** While BLOCKED on a link rather than a zone, the link. */
        val awaitedLinkName: String? = null,
        /** While BLOCKED, why: ZONE (another vehicle holds it), CLOSURE (a closure holds or is draining
         *  it), DIRECTION_LOCK (a two-way link is in use the other way) or SPUR_RESERVATION (another
         *  vehicle has reserved the spur). */
        val blockReason: String? = null
    ) : AnimationEvent()

    /**
     * Guide-path space was taken, or given back, by something that is not a vehicle.
     *
     * The gap this fills is the one kind of stillness a viewer could not otherwise account for.
     * Transporter events explain a cart that is parked and a cart that is blocked, but a cart held
     * up by a **closure** — a spill, a maintenance window, a crossing — is blocked by space that
     * looks empty on the canvas, because nothing is standing in it. Without this the recording
     * shows carts stopping for no visible reason.
     *
     * [state] is one of:
     *
     * - `RESERVED` — the zones are closing. No new claim succeeds, and whatever is already inside
     *   them is finishing and leaving. The holder does **not** have them yet.
     * - `HELD` — the drain finished and the holder has taken them all, together.
     * - `RELEASED` — they are open again. Also emitted when a request that was still draining is
     *   given up, so a reservation is never left shaded on a canvas after it has gone.
     *
     * A set that was free when it was asked for emits `RESERVED` and `HELD` in the same instant,
     * which is true rather than redundant: the reservation is what the grant is taken up from, and
     * a viewer that shades the two differently should see both.
     *
     * [zoneNames] is the whole set, because a closure is taken all at once or not at all and a
     * renderer shading half of one would be drawing a state the guide path cannot be in. The names
     * follow the rule given on [AnimationEvent.GuidedTransporterMoved].
     */
    @Serializable
    @SerialName("GuidedPathClosureChanged")
    data class GuidedPathClosureChanged(
        override val simTime: Double,
        val holderName: String,
        val networkName: String,
        val zoneNames: List<String>,
        val state: String,
        val spaceName: String? = null,
        /** What holds the closure: ENTITY, CROSSING, CLOSURE (a closure driver) or OTHER. */
        val holderKind: String? = null,
        /** The holding entity's id when `holderKind` is ENTITY. Not an entity event: filtering an
         *  entity type out of the capture must not remove the shading of the path it closed. */
        val holderEntityId: Long? = null
    ) : AnimationEvent()

    /**
     * A dispatcher committed a vehicle to a task.
     *
     * The one thing an active fleet does that a passive one has no equivalent of, and the one thing
     * a viewer cannot infer from watching the vehicles move. Movement, state and zone occupancy are
     * already emitted by the body, so a recording of a passive run and an active run look the same
     * on a canvas: carts going places. What distinguishes them is *why* — a decision was made, by an
     * object, at an instant, and this is that instant.
     *
     * It carries the origin and destination as well as the vehicle, because the interesting question
     * when watching a fleet is usually not which cart moved but why that cart was sent to that
     * pickup rather than a nearer one. A revocation shows up as a second event for the same task
     * with a different vehicle, so re-tasking is visible without a tag of its own.
     */
    @Serializable
    @SerialName("AgvAssignmentMade")
    data class AgvAssignmentMade(
        override val simTime: Double,
        val systemName: String,
        val vehicleName: String,
        val taskId: Long,
        val origin: String,
        val destination: String,
        /** The name of the vehicle's moving body, the name its movement events carry. */
        val bodyName: String? = null,
        /** The guide path network the vehicle runs on; null for a free-path fleet. */
        val networkName: String? = null,
        /** The load's entity id for a transport task; null for a task with no load. */
        val loadEntityId: Long? = null,
        /** The kind of task: TransportTask, LineTask or ServiceTask. */
        val taskKind: String? = null
    ) : AnimationEvent()

    /**
     * A vehicle's commitment to a task ended: `COMPLETED`, `REVOKED` (taken back, and the task returned
     * to the board) or `CANCELLED` (taken back because the task was withdrawn). Without it a viewer
     * cannot tell a finished assignment from one still under way.
     */
    @Serializable
    @SerialName("AgvAssignmentEnded")
    data class AgvAssignmentEnded(
        override val simTime: Double,
        val systemName: String,
        val vehicleName: String,
        val taskId: Long,
        val outcome: String
    ) : AnimationEvent()

    /**
     * What a fleet vehicle is doing, as the fleet sees it: AVAILABLE, ON_TASK, CHARGING, FAILED,
     * OUT_OF_CHARGE, UNDER_TOW, HALTED (stopped by a modeler's movement gate until resumed) or OUT_OF_SERVICE.
     * Emitted when it changes. A broken-down vehicle stopped
     * mid-aisle otherwise draws exactly like a parked one.
     */
    @Serializable
    @SerialName("FleetVehicleStateChanged")
    data class FleetVehicleStateChanged(
        override val simTime: Double,
        val systemName: String,
        val vehicleName: String,
        val bodyName: String? = null,
        val state: String,
        /** The battery's charge, or NaN for a vehicle with no battery. */
        val stateOfCharge: Double = Double.NaN
    ) : AnimationEvent()

    /**
     * An entity went aboard a vehicle (a guided transporter, an AGV or a free-path vehicle). Paired with
     * [AnimationEvent.VehicleLoadAlighted], it is what lets a viewer draw a carried load on its vehicle rather than
     * leaving it where it was picked up. [bodyName] is the name the vehicle's movement events carry.
     */
    @Serializable
    @SerialName("VehicleLoadBoarded")
    data class VehicleLoadBoarded(
        override val simTime: Double,
        val entityId: Long,
        val vehicleName: String,
        val bodyName: String? = null,
        val networkName: String? = null,
        val locationName: String? = null
    ) : AnimationEvent()

    /** An entity was set down from a vehicle at [locationName]. See [AnimationEvent.VehicleLoadBoarded]. */
    @Serializable
    @SerialName("VehicleLoadAlighted")
    data class VehicleLoadAlighted(
        override val simTime: Double,
        val entityId: Long,
        val vehicleName: String,
        val bodyName: String? = null,
        val networkName: String? = null,
        val locationName: String? = null
    ) : AnimationEvent()

    // ──────────────────────────────────────────────────────────────────────
    //  Statistics
    // ──────────────────────────────────────────────────────────────────────

    /**
     * A statistical quantity was observed. Drives live bar charts and time-series
     * plots. Covers `Response`, `TWResponse`, and `Counter` (the renderer does not
     * need to distinguish which). For responses, the current **within-replication**
     * statistics ([count]/[average]/[min]/[max]) are carried so a renderer can show
     * a live summary without recomputing (decision D11); they are `NaN` for counters
     * and any source without within-replication statistics.
     */
    @Serializable
    @SerialName("ResponseObserved")
    data class ResponseObserved(
        override val simTime: Double,
        val responseName: String,
        val value: Double,
        val count: Double = Double.NaN,
        val average: Double = Double.NaN,
        val min: Double = Double.NaN,
        val max: Double = Double.NaN
    ) : AnimationEvent()

    // ──────────────────────────────────────────────────────────────────────
    //  Process interaction
    // ──────────────────────────────────────────────────────────────────────

    /** An entity is waiting for a child process to complete. */
    @Serializable
    @SerialName("WaitingForProcess")
    data class WaitingForProcess(
        override val simTime: Double,
        val entityId: Long,
        val childProcessName: String
    ) : AnimationEvent()

    /** A child process an entity was waiting on has completed. */
    @Serializable
    @SerialName("WaitForProcessCompleted")
    data class WaitForProcessCompleted(
        override val simTime: Double,
        val entityId: Long,
        val childProcessName: String
    ) : AnimationEvent()

    // ──────────────────────────────────────────────────────────────────────
    //  Batching
    // ──────────────────────────────────────────────────────────────────────

    /** A batch of entities was formed into a single batch entity of [size] members. */
    @Serializable
    @SerialName("BatchFormed")
    data class BatchFormed(
        override val simTime: Double,
        val batchEntityId: Long,
        val batchName: String,
        val size: Int
    ) : AnimationEvent()

    // ──────────────────────────────────────────────────────────────────────
    //  Agent-based modeling (ABM)
    // ──────────────────────────────────────────────────────────────────────

    /** An agent joined the model registry. */
    @Serializable
    @SerialName("AgentRegistered")
    data class AgentRegistered(
        override val simTime: Double,
        val agentName: String,
        val agentType: String
    ) : AnimationEvent()

    /** An agent left the model registry. */
    @Serializable
    @SerialName("AgentRemoved")
    data class AgentRemoved(
        override val simTime: Double,
        val agentName: String
    ) : AnimationEvent()

    /** An agent's statechart entered a state. */
    @Serializable
    @SerialName("AgentStateEntered")
    data class AgentStateEntered(
        override val simTime: Double,
        val agentName: String,
        val stateName: String
    ) : AnimationEvent()

    /** An agent's statechart exited a state. */
    @Serializable
    @SerialName("AgentStateExited")
    data class AgentStateExited(
        override val simTime: Double,
        val agentName: String,
        val stateName: String
    ) : AnimationEvent()

    /** An agent's statechart transitioned between two states. */
    @Serializable
    @SerialName("AgentTransition")
    data class AgentTransition(
        override val simTime: Double,
        val agentName: String,
        val fromState: String,
        val toState: String
    ) : AnimationEvent()

    /** A message was delivered into an agent's mailbox. [mailboxSize] is the post-delivery size. */
    @Serializable
    @SerialName("AgentMessageDelivered")
    data class AgentMessageDelivered(
        override val simTime: Double,
        val agentName: String,
        val messageType: String,
        val mailboxSize: Int
    ) : AnimationEvent()

    /** A message was consumed from an agent's mailbox. [mailboxSize] is the post-consumption size. */
    @Serializable
    @SerialName("AgentMessageConsumed")
    data class AgentMessageConsumed(
        override val simTime: Double,
        val agentName: String,
        val messageType: String,
        val mailboxSize: Int
    ) : AnimationEvent()

    /**
     * An agent's position in a projection changed. Emitted from the projection's
     * `placeAt`/`moveTo` chokepoint, so it uniformly captures travel, steering
     * dynamics, and manual moves (decision D6, Phase 3A.1).
     */
    @Serializable
    @SerialName("AgentPositionChanged")
    data class AgentPositionChanged(
        override val simTime: Double,
        val agentName: String,
        val projectionName: String,
        val x: Double,
        val y: Double,
        val z: Double = 0.0
    ) : AnimationEvent()

    /**
     * An agent's position as read by a timed sampler (the non-invasive position
     * option, decision D6 option b, Phase 2A.4).
     */
    @Serializable
    @SerialName("AgentPositionSampled")
    data class AgentPositionSampled(
        override val simTime: Double,
        val agentName: String,
        val projectionName: String,
        val x: Double,
        val y: Double,
        val z: Double = 0.0
    ) : AnimationEvent()

    // ──────────────────────────────────────────────────────────────────────
    //  Station (flow-network) package
    // ──────────────────────────────────────────────────────────────────────

    /**
     * An entity entered a station network through an ingress. [qObjectType] is the QObject's
     * integer type id (1 by default; a `QObjectClass.typeId` in multi-class networks) and
     * [qObjectTypeName] is the resolved class name when one is registered (else null), so a
     * renderer can style station entities by class (8G.1).
     */
    @Serializable
    @SerialName("EnteredNetwork")
    data class EnteredNetwork(
        override val simTime: Double,
        val entityId: Long,
        val networkName: String,
        val ingressName: String,
        val qObjectType: Int = 1,
        val qObjectTypeName: String? = null
    ) : AnimationEvent()

    /** An entity left a station network through an egress (disposed). */
    @Serializable
    @SerialName("ExitedNetwork")
    data class ExitedNetwork(
        override val simTime: Double,
        val entityId: Long,
        val networkName: String,
        val egressName: String
    ) : AnimationEvent()

    /** An entity was transferred (handed off) out of a network at an egress. */
    @Serializable
    @SerialName("Transferred")
    data class Transferred(
        override val simTime: Double,
        val entityId: Long,
        val networkName: String,
        val egressName: String
    ) : AnimationEvent()

    /** An entity entered a station. */
    @Serializable
    @SerialName("StationEntered")
    data class StationEntered(
        override val simTime: Double,
        val entityId: Long,
        val stationName: String
    ) : AnimationEvent()

    /** An entity exited a station. */
    @Serializable
    @SerialName("StationExited")
    data class StationExited(
        override val simTime: Double,
        val entityId: Long,
        val stationName: String
    ) : AnimationEvent()

    companion object {
        /**
         * The version of the `.atf` trace format. Written into the
         * [AnimationTraceHeader] that begins every trace file so a renderer can
         * reject or adapt to a file produced by a different format generation.
         * Increment this whenever a change to the event hierarchy or the JSON
         * encoding would break an existing renderer.
         */
        const val FORMAT_VERSION: Int = 1

        /**
         * The canonical JSON configuration for the animation trace format.
         *
         *  - `classDiscriminator = "event"` names the type-tag field, so each line
         *    reads like `{"event":"DelayStarted", ...}`.
         *  - `encodeDefaults = true` writes defaulted fields (e.g. `z = 0.0`,
         *    `suspensionName = null`) so the renderer never has to know the Kotlin
         *    defaults to interpret a line.
         *  - `prettyPrint = false` keeps each event on a single line, as required
         *    by the JSON Lines (`.atf`) format.
         */
        val format: Json = Json {
            classDiscriminator = "event"
            encodeDefaults = true
            prettyPrint = false
            // Coordinate-free spatial models (e.g. DistancesModel) emit NaN positions; the renderer
            // resolves those by location name (8H.3). Allow NaN/Infinity so such traces serialize.
            allowSpecialFloatingPointValues = true
            // A field added to an event after a reader was built must not make that reader fail.
            // Every addition to the format is a defaulted field or a new event type, so an older
            // reader ignores what it does not know and a newer one fills in the default.
            ignoreUnknownKeys = true
        }

        /** Serializes [event] to a single-line JSON string (one `.atf` record). */
        fun encodeToLine(event: AnimationEvent): String = format.encodeToString(event)

        /** Parses one `.atf` record [line] back into a strongly-typed event. */
        fun decodeFromLine(line: String): AnimationEvent = format.decodeFromString(line)
    }
}

/**
 * True for the four experiment/replication lifecycle markers ([AnimationEvent.ExperimentStarted],
 * [AnimationEvent.ReplicationStarted], [AnimationEvent.ReplicationEnded], [AnimationEvent.ExperimentEnded]).
 * These delimit the trace structure and are kept regardless of a capture window (the run's framing is true
 * at its real times); the filtering decorators consult this so markers bypass time-windowing while content
 * events do not.
 */
internal val AnimationEvent.isLifecycleMarker: Boolean
    get() = this is AnimationEvent.ExperimentStarted ||
        this is AnimationEvent.ReplicationStarted ||
        this is AnimationEvent.ReplicationEnded ||
        this is AnimationEvent.ExperimentEnded

/**
 * The id of the entity (a `ProcessModel.Entity`, including transient agents and station QObjects) this event is
 * about, or `null` for events not keyed to an entity (lifecycle markers, resource/queue/response state, named
 * spatial elements, agents-by-name, conveyor/space definitions). Lets capture filters that gate by an entity's
 * type/process recover the entity from any of its events (10.1d). `BatchFormed` reports its batch entity's id.
 */
internal val AnimationEvent.entityIdOrNull: Long?
    get() = when (this) {
        is AnimationEvent.EntityCreated -> entityId
        is AnimationEvent.EntityDisposed -> entityId
        is AnimationEvent.EntityTerminated -> entityId
        is AnimationEvent.ProcessActivated -> entityId
        is AnimationEvent.ProcessCompleted -> entityId
        is AnimationEvent.DelayStarted -> entityId
        is AnimationEvent.DelayEnded -> entityId
        is AnimationEvent.DelayInterrupted -> entityId
        is AnimationEvent.SeizeQueued -> entityId
        is AnimationEvent.SeizeWaiting -> entityId
        is AnimationEvent.SeizeWithdrawn -> entityId
        is AnimationEvent.SeizeAllocated -> entityId
        is AnimationEvent.Released -> entityId
        is AnimationEvent.ResourceUnitsLent -> lenderEntityId
        is AnimationEvent.ResourceUnitsReturned -> entityId
        is AnimationEvent.QObjectEnqueued -> entityId
        is AnimationEvent.QObjectDequeued -> entityId
        is AnimationEvent.HoldEntered -> entityId
        is AnimationEvent.HoldReleased -> entityId
        is AnimationEvent.WaitingForSignal -> entityId
        is AnimationEvent.SignalReceived -> entityId
        is AnimationEvent.WaitTimedOut -> entityId
        is AnimationEvent.MoveStarted -> entityId
        is AnimationEvent.MoveCompleted -> entityId
        is AnimationEvent.ConveyorAccessRequested -> entityId
        is AnimationEvent.ConveyorEntryBlocked -> entityId
        is AnimationEvent.ConveyorRideStarted -> entityId
        is AnimationEvent.ConveyorDestinationReached -> entityId
        is AnimationEvent.ConveyorExited -> entityId
        is AnimationEvent.ConveyorItemMoved -> entityId
        is AnimationEvent.VehicleLoadBoarded -> entityId
        is AnimationEvent.VehicleLoadAlighted -> entityId
        is AnimationEvent.WaitingForProcess -> entityId
        is AnimationEvent.WaitForProcessCompleted -> entityId
        is AnimationEvent.BatchFormed -> batchEntityId
        is AnimationEvent.EnteredNetwork -> entityId
        is AnimationEvent.ExitedNetwork -> entityId
        is AnimationEvent.Transferred -> entityId
        is AnimationEvent.StationEntered -> entityId
        is AnimationEvent.StationExited -> entityId
        else -> null
    }

/**
 * An intersection of a [AnimationEvent.GuidedPathDefined]: [name] at world position ([x],[y],[z]).
 * Coordinates come from the guide path itself, which carries them for exactly this purpose.
 *
 * [z] defaults to zero, so a payload recorded before heights existed decodes as the flat network it
 * described. Nothing else needs a height: a transporter is reported by zone rather than by position,
 * and the renderer interpolates between the two ends of a link -- so a cart on a lift climbs for the
 * same reason a cart on an aisle moves sideways, and there is no second place to get it wrong.
 */
@Serializable
data class GuidedPathIntersectionDef(
    val name: String,
    val x: Double,
    val y: Double,
    val z: Double = 0.0,
    /** The station names that address this intersection, so a place named by an alias can be drawn. */
    val aliases: List<String> = emptyList()
)

/**
 * A link of a [AnimationEvent.GuidedPathDefined], running from intersection [from] to [to] and
 * divided into [numZones] equal zones, named `<link name>.Zone1` to `<link name>.Zone<numZones>` from
 * the [from] end. [bidirectional] and [spur] say which of the two features that most affect
 * congestion this link has. [length] is the travel length, which can differ from the straight line
 * between the two intersections; NaN when unknown.
 */
@Serializable
data class GuidedPathLinkDef(
    val name: String,
    val from: String,
    val to: String,
    val numZones: Int,
    val bidirectional: Boolean = false,
    val spur: Boolean = false,
    val length: Double = Double.NaN
)

/**
 * A transporter on a [AnimationEvent.GuidedPathDefined]: [lengthInZones] zones long when fully on the
 * path, carrying up to [loadCapacity] loads. [vehicleName] is the owning fleet vehicle's name when the
 * transporter is an AGV's body (the name its assignments carry); null otherwise.
 */
@Serializable
data class GuidedTransporterDef(
    val name: String,
    val lengthInZones: Int = 1,
    val loadCapacity: Int = 1,
    val physicalLength: Double = Double.NaN,
    val homeBase: String? = null,
    val vehicleName: String? = null
)

/** A laid-out node in a [AnimationEvent.NetworkDefined]: an agent [id] at world position ([x],[y]) — G7. */
@Serializable
data class NetworkNodeDef(val id: String, val x: Double, val y: Double)

/** A weighted edge in a [AnimationEvent.NetworkDefined], referencing node ids [from] and [to] — G7. */
@Serializable
data class NetworkEdgeDef(val from: String, val to: String, val weight: Double = 1.0)

/** One cell of a [AnimationEvent.FlowFieldDefined] heatmap: grid ([col],[row]) with its [distance] to the
 *  nearest source/goal; over a voxel space, [layer] is the voxel's layer, else 0. */
@Serializable
data class FlowCell(val col: Int, val row: Int, val distance: Double, val layer: Int = 0)

/** One world-coordinate vertex of a [AnimationEvent.PlannedPath] route polyline; [z] is 0 on a flat route. */
@Serializable
data class PathPoint(val x: Double, val y: Double, val z: Double = 0.0)

/**
 * A point a move passes through ([AnimationEvent.MoveStarted.waypoints]): its position, the name of the
 * location there (so a renderer can resolve it against a placed layout, as it does a move's ends), and
 * the travel distance to it from the move's start (so a player can time each leg by path length, which
 * may differ from the straight-line length).
 */
@Serializable
data class MoveWaypoint(
    val x: Double,
    val y: Double,
    val z: Double = 0.0,
    val name: String? = null,
    val distance: Double = Double.NaN
)

/** A latitude and longitude, in degrees, carried by move events on a great-circle spatial model. */
@Serializable
data class GeoPoint(val latitude: Double, val longitude: Double)

/**
 * The tags of [AnimationEvent.SpaceDefined.units] and [AnimationEvent.SpatialModelDefined.units]: what a
 * space's coordinates count. An empty tag means unstated, as in a trace written before units were recorded.
 */
object SpaceUnits {
    /** Grid cells: a cell has no physical size in the trace; a layout supplies one. */
    const val CELLS: String = "CELLS"

    /** The model's own distance units. */
    const val WORLD: String = "WORLD"

    /** No coordinates: places are resolved by name. */
    const val NAMES: String = "NAMES"

    /** Latitude and longitude in degrees. */
    const val DEGREES: String = "DEGREES"
}
