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

import kotlinx.serialization.Serializable
import ksl.modeling.agent.AgentModel
import ksl.modeling.agent.ContinuousProjection
import ksl.modeling.agent.ContinuousVolume
import ksl.modeling.agent.GridGeometrySpec
import ksl.modeling.agent.GridProjection
import ksl.modeling.agent.VoxelProjection
import ksl.modeling.agent.VoxelGeometrySpec
import ksl.modeling.agv.AgvSystem
import ksl.modeling.agv.bodyNameOf
import ksl.modeling.entity.Conveyor
import ksl.modeling.fleet.FleetSystem
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.guidedpath.GuidedPathSpace
import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.guidedpath.intersectionDefs
import ksl.modeling.guidedpath.linkDefs
import ksl.modeling.guidedpath.toDef
import ksl.modeling.entity.EntityType
import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.entity.AbstractResourceDepot
import ksl.modeling.entity.Resource
import ksl.modeling.entity.ResourcePool
import ksl.modeling.spatial.MovableResourcePool
import ksl.modeling.queue.Queue
import ksl.modeling.spatial.MovableResource
import ksl.modeling.station.NetworkEgress
import ksl.modeling.station.NetworkIngress
import ksl.modeling.station.SResource
import ksl.modeling.station.Station
import ksl.modeling.variable.TWResponse
import ksl.modeling.station.StationNetwork
import ksl.simulation.Model
import ksl.simulation.ModelElement
import kotlin.reflect.KClass
import kotlin.reflect.full.allSuperclasses
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.isSubclassOf

/** A spatial space derived from an agent projection (its name + dimensions), for the layout side (9A.3). */
@Serializable
data class SpaceInfo(
    val name: String,
    val kind: SpaceKind,
    val cols: Int? = null,
    val rows: Int? = null,
    val xMin: Double? = null,
    val xMax: Double? = null,
    val yMin: Double? = null,
    val yMax: Double? = null,
    val torus: Boolean = false,
    /** Obstacle/cost geometry extracted from a graph the modeler linked via `Context.attachGeometry` (P5a/G2). */
    val geometry: GridGeometrySpec? = null,
    /** A continuous volume's lowest height; null for a flat space. */
    val zMin: Double? = null,
    /** A continuous volume's highest height; null for a flat space. */
    val zMax: Double? = null,
    /** A voxel space's number of layers over its columns and rows; null for a flat space. */
    val layers: Int? = null,
    /**
     * The voxel obstacles and costs attached to a 3D space with the voxel overload of `Context.attachGeometry`;
     * the 2D [geometry] then holds their footprints, so a 2D player still draws them.
     */
    val voxelGeometry: VoxelGeometrySpec? = null
) {
    @Serializable
    enum class SpaceKind { GRID, CONTINUOUS }
}

/** An animatable process of an entity type (10.1b): its trace [name] and whether it is animated/captured. */
@Serializable
data class ProcessInfo(val name: String, val include: Boolean = true)

/**
 * A queue's reporting intent (P5/C1), read pre-run from the model's [ksl.modeling.queue.Queue]. [reporting]
 * mirrors `defaultReportingOption` and [waitTimeStats] mirrors `waitTimeStatOption`. The editor uses these as
 * a hint: non-reporting queues (e.g. a movable resource's internal `:HomeBaseQ`) are captured but not
 * auto-placed.
 */
@Serializable
data class QueueInfo(val name: String, val reporting: Boolean = true, val waitTimeStats: Boolean = true)

/** One chained segment of a conveyor (10.5a): its named [entryLocation]→[exitLocation] anchors and cell length. */
@Serializable
data class SegmentInfo(val entryLocation: String, val exitLocation: String, val lengthCells: Int)

/**
 * A conveyor's structure exposed pre-run from the built [ksl.modeling.entity.Conveyor] (10.5a): its [cellSize],
 * whether it is [accumulating], and its ordered, chained [segments]. Lets the editor route the belt against the
 * stations/locations its segments connect before any run.
 */
@Serializable
data class ConveyorInfo(
    val name: String,
    val cellSize: Int,
    val accumulating: Boolean,
    val segments: List<SegmentInfo> = emptyList()
)

/**
 * An animatable entity/agent **type** (10.1b): its [typeName] (the class `simpleName`, matching
 * `EntityCreated.entityType`) and the [processes] declared on it (from `@KSLAnimatedProcess`, or — when none are
 * annotated — a best-effort list of its `KSLProcess`-valued properties, keyed by property name).
 */
@Serializable
data class EntityTypeInfo(
    val typeName: String,
    val processes: List<ProcessInfo> = emptyList(),
    /** Whether the type is animated/captured; `false` from `@KSLAnimatedEntity(include=false)` (10.1d). */
    val include: Boolean = true,
    /** True when the type is an agent (an `AgentModel.Agent` subclass): its visual-ness is runtime-conditional
     *  (drawn only if projected/moved), unlike a process entity which the process-view machinery always draws (G3). */
    val isAgent: Boolean = false
) {
    /** True when the library itself creates the type for an element, such as the entity that runs a resource's
     *  behavior: it is captured, but it is not one of the model's own entity types to lay out or animate. A
     *  property of the body rather than the constructor, so the constructor and `copy` keep their signatures;
     *  `copy` does not carry it. Not serialized, so that an inventory written by this release is read by a
     *  release that does not know it; an inventory read back from its serialized form reports false. */
    @kotlinx.serialization.Transient
    var isInternal: Boolean = false
        internal set
}

/**
 * A named spatial location (landmark / point of interest) an agent context declared via `Context.location(...)`
 * (G1): its [name] and, when the coordinates are known, its ([x], [y]) — so auto-layout can place it. A
 * coordinate-free location (e.g. a `DistancesModel` name) has null [x]/[y]; the application places it.
 */
@Serializable
data class LocationInfo(
    val name: String,
    val x: Double? = null,
    val y: Double? = null,
    /** The height of an agent location declared at a 3D point above or below zero; null otherwise. */
    val z: Double? = null
)

/**
 * A guide path known before a run: its network, laid out (intersections always have coordinates once
 * the network is built), its links and its transporters, in the same vocabulary the trace uses so a
 * preview, a capture selection and a layout check all name the same things.
 *
 * A guide path is keyed by [spaceName]: the name of its guide-path space, or, for a [bare] network that
 * no space uses (a model or element's spatial model only), the network's own name. The capture
 * selection, the layout and the trace all use that key.
 */
@Serializable
data class GuidedPathInfo(
    val networkName: String,
    val spaceName: String,
    val intersections: List<GuidedPathIntersectionDef> = emptyList(),
    val links: List<GuidedPathLinkDef> = emptyList(),
    val transporters: List<GuidedTransporterDef> = emptyList(),
    /** True when KSL laid the network out because it was built without coordinates. */
    val positionsProposed: Boolean = false,
    /** True for a network no guide-path space uses; it has no transporters, and [spaceName] is its own name. */
    val bare: Boolean = false
)

/** A fleet vehicle: [bodyName] is what moves (the name movement events carry), [agentName] its controller. */
@Serializable
data class FleetVehicleInfo(
    val name: String,
    val bodyName: String? = null,
    val agentName: String? = null,
    val loadCapacity: Int = 1
)

/**
 * A fleet system known before a run. [kind] is `AGV` for a guided-path fleet and `FREE_PATH` for one that
 * moves over a spatial model; [networkName] names the guide path an AGV fleet runs on.
 *
 * A fleet dispatches through agents of its own: [dispatcherAgentName] and each vehicle's `agentName`.
 * They appear in a trace as registered agents, but they are control machinery rather than things to
 * draw, so a viewer should hide them; their names are listed here so it can.
 */
@Serializable
data class FleetInfo(
    val name: String,
    val kind: String,
    val networkName: String? = null,
    val vehicles: List<FleetVehicleInfo> = emptyList(),
    val dispatcherAgentName: String? = null
) {
    /** Every control agent this fleet registers: the dispatcher's and each vehicle's. */
    val controlAgentNames: List<String>
        get() = listOfNotNull(dispatcherAgentName) + vehicles.mapNotNull { it.agentName }
}

/**
 * The animatable elements a model exposes (9A.3): the structural model elements, plus spatial spaces
 * (from agent projections) and location names (from any `DistancesModel`). Built from a *probe* model —
 * no simulation — and used to drive the editor pick-lists and author-time validation (9A.5), so capture
 * selection and layout key off one identifier space ([ElementKind]).
 *
 * **Not included (runtime, not structural):** entity/agent **type** names (transient `QObject`s; types
 * appear only in the trace) and storage `suspensionName`s. Those are validated against a produced trace
 * (8K.2b), not the inventory.
 */
@Serializable
data class AnimationInventory(
    val queues: List<String> = emptyList(),
    val queueInfos: List<QueueInfo> = emptyList(),
    val resources: List<String> = emptyList(),          // process Resource (incl. ResourceWithQ) + station SResource
    val movableResources: List<String> = emptyList(),
    val movableHomeBases: Map<String, String> = emptyMap(),
    val responses: List<String> = emptyList(),
    val timeWeightedResponses: List<String> = emptyList(), // subset of [responses] backed by a TWResponse
    val counters: List<String> = emptyList(),
    val stations: List<String> = emptyList(),
    val networks: List<String> = emptyList(),
    val conveyors: List<String> = emptyList(),
    val conveyorInfos: List<ConveyorInfo> = emptyList(),
    val agentModels: List<String> = emptyList(),        // agent-capture granularity (individual agents are runtime)
    val spaces: List<SpaceInfo> = emptyList(),
    val locations: List<String> = emptyList(),           // named spatial locations (DistancesModel + agent Context.location)
    val entityTypes: List<EntityTypeInfo> = emptyList(),  // entity/agent types + their processes (10.1a/10.1b)
    val locationInfos: List<LocationInfo> = emptyList(),  // named locations with positions where known (G1)
    val guidedPaths: List<GuidedPathInfo> = emptyList(),  // guide paths, keyed by space name (a bare network by its own)
    val guidedTransporters: List<String> = emptyList(),   // transporters on guide paths (not in resources)
    val fleets: List<FleetInfo> = emptyList(),            // fleet systems (not in agentModels)
    val notCapturedByDefault: List<String> = emptyList(), // statistics a capture of everything leaves out
    val pools: List<PoolInfo> = emptyList(),              // ordinary and movable pools, a depot's own pool included
    val depots: List<DepotInfo> = emptyList()             // ordinary and located depots
) {
    companion object {
        /**
         * The guide-path key clashes in [model], one message for each: a bare guide-path network (one no
         * guide-path space uses) is keyed by its own name, which nothing else checks for uniqueness, so it
         * must differ from every guide-path space's name and from every other bare network's. The inventory
         * leaves a clashing network out of its guide paths, an animation capture of the model is refused, and
         * a layout check reports each clash.
         */
        fun guidedPathKeyConflicts(model: Model): List<String> {
            val spaceNames = guidedPathSpaceNames(model)
            val messages = mutableListOf<String>()
            val bare = bareGuidedPathNetworks(model)
            for (network in bare) {
                if (network.name in spaceNames) {
                    messages += "The guide-path network '${network.name}', used without a guide-path space, has the " +
                        "name of the guide-path space '${network.name}'; rename one of them."
                }
            }
            for ((name, same) in bare.groupBy { it.name }) {
                if (same.size > 1) {
                    messages += "${same.size} guide-path networks used without a guide-path space are named '$name'; " +
                        "rename all but one."
                }
            }
            return messages
        }
    }

    /** True when [responseName] is backed by a time-weighted response (`TWResponse`) rather than a tally. */
    fun isTimeWeighted(responseName: String): Boolean = responseName in timeWeightedResponses

    /** Whether queue [name] is a reporting queue (default true); false ⇒ captured but not auto-placed (P5). */
    fun queueReports(name: String): Boolean = queueInfos.firstOrNull { it.name == name }?.reporting ?: true

    /** The element names of the given [kind], for matching a [CaptureSpec] selector or layout binding. */
    fun namesOf(kind: ElementKind): List<String> = when (kind) {
        ElementKind.QUEUE -> queues
        ElementKind.RESOURCE -> resources
        ElementKind.MOVABLE_RESOURCE -> movableResources
        ElementKind.RESPONSE -> responses
        ElementKind.COUNTER -> counters
        ElementKind.STATION -> stations
        ElementKind.NETWORK -> networks
        ElementKind.CONVEYOR -> conveyors
        ElementKind.AGENT -> agentModels
        ElementKind.SPACE -> spaces.map { it.name }
        ElementKind.ENTITY_TYPE -> entityTypes.map { it.typeName }
        // The PROCESS vocabulary is the composite "Type.process" identity (10.1d), disambiguating
        // same-named processes across types via the entityId -> type join.
        ElementKind.PROCESS -> entityTypes.flatMap { t -> t.processes.map { "${t.typeName}.${it.name}" } }
        ElementKind.LOCATION -> locations
        ElementKind.GUIDED_PATH -> guidedPaths.map { it.spaceName }
        ElementKind.GUIDED_TRANSPORTER -> guidedTransporters
        ElementKind.FLEET -> fleets.map { it.name }
        ElementKind.RESOURCE_POOL -> pools.map { it.name }
        ElementKind.RESOURCE_DEPOT -> depots.map { it.name }
    }
}

/** A resource pool and its members as declared; [movable] for a pool of movable resources. */
@Serializable
data class PoolInfo(val name: String, val movable: Boolean = false, val members: List<String> = emptyList())

/**
 * A depot: its own pool, its spaces as declared, its take and return queues and, for a depot at a location, where
 * it is. The trace's `DepotDefined` gives the spaces of each run.
 */
@Serializable
data class DepotInfo(
    val name: String,
    val poolName: String,
    val spaces: Int,
    val takeQueueName: String,
    val returnQueueName: String,
    val locationName: String? = null,
    val x: Double? = null,
    val y: Double? = null,
    val z: Double? = null
)

/** Whether [cls] is included for animation (a `@KSLAnimatedEntity(include=false)` opts it out). Defensive. */
private fun entityIncluded(cls: KClass<out ProcessModel.Entity>): Boolean =
    try { cls.findAnnotation<KSLAnimatedEntity>()?.include ?: true } catch (_: Throwable) { true }

/** Whether [cls] is an entity type the library creates for an element (marked with `KSLInternalEntity`). */
private fun entityIsInternal(cls: KClass<out ProcessModel.Entity>): Boolean =
    try { cls.findAnnotation<KSLInternalEntity>() != null } catch (_: Throwable) { false }

/** Whether [cls] is an agent type (an `AgentModel.Agent` subclass); its visual-ness is runtime-conditional (G3). */
private fun entityIsAgent(cls: KClass<out ProcessModel.Entity>): Boolean =
    try { cls.isSubclassOf(AgentModel.Agent::class) } catch (_: Throwable) { false }

/**
 * The animatable processes declared on entity class [cls] (10.1b): the `@KSLAnimatedProcess`-annotated
 * properties (using each annotation's `name`, defaulting to the property name, and its `include` flag); or — if
 * none are annotated — a best-effort fallback of the class's declared `KSLProcess`-valued properties, keyed by
 * property name (approximate: the property name may differ from the trace process name). `declaredMemberProperties`
 * (not `memberProperties`) is used so inherited framework process accessors are not mistaken for declarations.
 */
private fun processesOf(cls: KClass<out ProcessModel.Entity>): List<ProcessInfo> = try {
    val annotated = cls.declaredMemberProperties.mapNotNull { p ->
        p.findAnnotation<KSLAnimatedProcess>()?.let { a -> ProcessInfo(a.name.ifBlank { p.name }, a.include) }
    }
    annotated.ifEmpty {
        cls.declaredMemberProperties
            .filter { it.returnType.classifier == KSLProcess::class }
            .map { ProcessInfo(it.name, include = true) }
    }
} catch (_: Throwable) {
    emptyList()
}

/**
 * Enumerates this model's animatable elements (9A.3) by walking [Model.getModelElements] (structural
 * elements), each element's `spatialModel` (DistancesModel locations), and agent projections (spaces).
 * Reads only — no simulation. Safe to call on a probe model built from a bundle.
 */
/**
 * The [ElementKind] of a structural model element (the single source of truth shared by the inventory
 * extractor and the trace attachment's selective emitter registration, so they can't drift). Returns
 * `null` for elements that aren't directly selectable here — e.g. `Response`/`Counter`, which are taken
 * from the model's curated lists. `MovableResource` is matched before `Resource` (it is a `Resource`).
 */
fun elementKindOf(e: ModelElement): ElementKind? = when (e) {
    is EntityType -> ElementKind.ENTITY_TYPE
    is Queue<*> -> ElementKind.QUEUE
    is MovableResource -> ElementKind.MOVABLE_RESOURCE
    // Before Resource: a transporter is a Resource, but it is drawn on its guide path, not in a box.
    is GuidedTransporter -> ElementKind.GUIDED_TRANSPORTER
    is GuidedPathSpace -> ElementKind.GUIDED_PATH
    // Agent-resources (AgentResource, MovableAgentResource) map to RESOURCE, and their request queues to QUEUE, on
    // purpose: auto-layout leaves them out because they animate as agents, but the editor can still add either.
    is Resource -> ElementKind.RESOURCE
    is SResource -> ElementKind.RESOURCE
    is Conveyor -> ElementKind.CONVEYOR
    is StationNetwork -> ElementKind.NETWORK
    is Station -> ElementKind.STATION
    // Network boundary ports (source/sink/transfer/ingress/NHPP-source) are nodes too, but extend ModelElement
    // rather than Station — classify them as placeable stations so the layout editor lists them (G3). They get
    // no station emitter below (they are not `is Station`); their flow is traced via the StationNetwork.
    is NetworkIngress -> ElementKind.STATION
    is NetworkEgress -> ElementKind.STATION
    // Before AgentModel: a fleet system is an agent model internally, but its agents are its own machinery.
    is FleetSystem -> ElementKind.FLEET
    is AgentModel -> ElementKind.AGENT
    // Guided transporter pools have no kind: their membership never changes, and their vehicles are traced by the
    // guided-path events.
    is ResourcePool, is MovableResourcePool -> ElementKind.RESOURCE_POOL
    is AbstractResourceDepot -> ElementKind.RESOURCE_DEPOT
    else -> null
}

/**
 * The model's elements in parent-child order, for animation emitter registration (e.g. the trace
 * attachment). A public, animation-scoped view over the engine-internal element list, so a downstream
 * module can register emitters without `Model.getModelElements()` itself becoming public API.
 */
fun Model.animatableModelElements(): List<ModelElement> = getModelElements()

/** The names of the guide-path spaces of [model]. */
private fun guidedPathSpaceNames(model: Model): Set<String> =
    model.animatableModelElements().filterIsInstance<GuidedPathSpace>().map { it.name }.toSet()

/**
 * The bare guide-path networks of [model] (see [bareGuidedPathNetworks]) whose key clashes with a guide-path
 * space's name or with another bare network's; [AnimationInventory.guidedPathKeyConflicts] describes each clash.
 */
internal fun clashingBareGuidedPathNetworks(model: Model): Set<GuidedPathNetwork> {
    val spaceNames = guidedPathSpaceNames(model)
    val bare = bareGuidedPathNetworks(model)
    val counts = bare.groupingBy { it.name }.eachCount()
    return bare.filter { it.name in spaceNames || counts.getValue(it.name) > 1 }.toSet()
}

fun Model.animationInventory(): AnimationInventory {
    val queues = LinkedHashSet<String>()
    val queueInfos = mutableListOf<QueueInfo>()
    val resources = LinkedHashSet<String>()
    val movableResources = LinkedHashSet<String>()
    val movableHomeBases = LinkedHashMap<String, String>() // mover name -> home-base location name (10.8/C5)
    val stations = LinkedHashSet<String>()
    val networks = LinkedHashSet<String>()
    val conveyors = LinkedHashSet<String>()
    val conveyorInfos = mutableListOf<ConveyorInfo>()
    val agentModels = LinkedHashSet<String>()
    val spaces = LinkedHashMap<String, SpaceInfo>()
    val locations = LinkedHashSet<String>()
    val locationInfos = LinkedHashMap<String, LocationInfo>()
    // Entity types are collected as KClasses (keyed by simpleName) so their @KSLAnimatedProcess members can be
    // reflected (10.1b); EntityType elements are handled here rather than in the when below.
    val entityClasses = LinkedHashMap<String, KClass<out ProcessModel.Entity>>()
    val guidedPaths = mutableListOf<GuidedPathInfo>()
    val guidedTransporters = LinkedHashSet<String>()
    val fleets = mutableListOf<FleetInfo>()

    for (e in getModelElements()) {
        when (elementKindOf(e)) {
            ElementKind.QUEUE -> {
                queues += e.name
                val q = e as ksl.modeling.queue.Queue<*>
                queueInfos += QueueInfo(q.name, reporting = q.defaultReportingOption, waitTimeStats = q.waitTimeStatOption)
            }
            ElementKind.MOVABLE_RESOURCE -> {
                movableResources += e.name
                (e as MovableResource).let { it.initialHomeBase ?: it.homeBase }?.name?.let { movableHomeBases[e.name] = it }
            }
            ElementKind.RESOURCE -> resources += e.name
            ElementKind.GUIDED_TRANSPORTER -> guidedTransporters += e.name
            ElementKind.GUIDED_PATH -> {
                val space = e as GuidedPathSpace
                guidedPaths += GuidedPathInfo(
                    networkName = space.network.name,
                    spaceName = space.name,
                    intersections = space.network.intersectionDefs(),
                    links = space.network.linkDefs(),
                    transporters = space.transporters.map { it.toDef() },
                    positionsProposed = space.network.positionsProposed
                )
                // Station aliases are named places too, at their intersection's position.
                for ((alias, intersection) in space.network.stationAliases) {
                    locations += alias
                    locationInfos.putIfAbsent(alias, LocationInfo(alias, intersection.x, intersection.y))
                }
            }
            ElementKind.FLEET -> {
                val fleet = e as FleetSystem
                fleets += FleetInfo(
                    name = fleet.name,
                    kind = if (fleet is AgvSystem) "AGV" else "FREE_PATH",
                    networkName = (fleet as? AgvSystem)?.network?.name,
                    vehicles = fleet.vehicles.map { v ->
                        FleetVehicleInfo(v.name, bodyNameOf(v), "${v.name}:Agent", v.loadCapacity)
                    },
                    dispatcherAgentName = "${fleet.dispatcher.name}:Agent"
                )
            }
            ElementKind.CONVEYOR -> {
                conveyors += e.name
                val conv = e as Conveyor
                conveyorInfos += ConveyorInfo(
                    name = conv.name, cellSize = conv.cellSize, accumulating = conv.accumulating,
                    segments = conv.segments.map { SegmentInfo(it.entryCell.location ?: "", it.exitCell.location ?: "", it.cells.size) }
                )
            }
            ElementKind.NETWORK -> networks += e.name
            ElementKind.STATION -> stations += e.name
            ElementKind.AGENT -> {
                agentModels += e.name
                for (ctx in (e as AgentModel).animationContexts()) {
                    for (p in ctx.projections) when (p) {
                        is GridProjection<*> ->
                            spaces.putIfAbsent(p.name, SpaceInfo(p.name, SpaceInfo.SpaceKind.GRID, cols = p.columns, rows = p.rows, torus = p.torus,
                                geometry = ctx.geometries[p.name]?.toSpec(p.name)))
                        is ContinuousProjection<*> ->
                            spaces.putIfAbsent(p.name, SpaceInfo(p.name, SpaceInfo.SpaceKind.CONTINUOUS,
                                xMin = p.xRange.start, xMax = p.xRange.endInclusive, yMin = p.yRange.start, yMax = p.yRange.endInclusive, torus = p.torus,
                                geometry = ctx.geometries[p.name]?.toSpec(p.name)))
                        // 3D spaces keep their x-y (col/row) footprint for the 2D players, and say their height:
                        // a volume its z range, a voxel space its layers.
                        is ContinuousVolume<*> -> {
                            val voxels = ctx.voxelGeometries[p.name]
                            spaces.putIfAbsent(p.name, SpaceInfo(p.name, SpaceInfo.SpaceKind.CONTINUOUS,
                                xMin = p.xRange.start, xMax = p.xRange.endInclusive, yMin = p.yRange.start, yMax = p.yRange.endInclusive, torus = p.torus,
                                geometry = voxels?.toFlattenedGridGraph()?.toSpec(p.name) ?: ctx.geometries[p.name]?.toSpec(p.name),
                                zMin = p.zRange.start, zMax = p.zRange.endInclusive,
                                // placed in the volume: its lower corner is voxel (0, 0, 0)'s, and its width sets the voxel size
                                voxelGeometry = voxels?.toSpec(
                                    p.name, originX = p.xRange.start, originY = p.yRange.start, originZ = p.zRange.start,
                                    cellSize = (p.xRange.endInclusive - p.xRange.start) / voxels.columns
                                )))
                        }
                        is VoxelProjection<*> -> {
                            val voxels = ctx.voxelGeometries[p.name]
                            spaces.putIfAbsent(p.name, SpaceInfo(p.name, SpaceInfo.SpaceKind.GRID, cols = p.columns, rows = p.rows, torus = p.torus,
                                geometry = voxels?.toFlattenedGridGraph()?.toSpec(p.name) ?: ctx.geometries[p.name]?.toSpec(p.name),
                                layers = p.layers,
                                voxelGeometry = voxels?.toSpec(p.name)))
                        }
                        else -> {} // Network projections have no drawn backdrop yet
                    }
                    // Named locations (landmarks / points of interest) declared on the context (G1): carry their
                    // positions so auto-layout can place them without any hand-authored layout.
                    for ((locName, pt) in ctx.namedLocations3D) {
                        locations += locName
                        locationInfos.putIfAbsent(locName, LocationInfo(locName, pt.x, pt.y, pt.z.takeIf { it != 0.0 }))
                    }
                }
            }
            else -> {} // RESPONSE/COUNTER come from the curated lists below; SPACE handled per-projection
        }
        // Any SpatialModel's named locations contribute: the name always, and a position when the location has
        // finite coordinates (a Cartesian LocationIfc). A coordinate-free location, such as a DistancesModel's, is
        // reported by name only; placing it is the application's work. An agent Context's own position (added
        // above) wins via putIfAbsent.
        e.spatialModel?.let { sm ->
            for (loc in sm.namedLocations) {
                locations += loc.name
                locationInfos.putIfAbsent(
                    loc.name,
                    if (loc.x.isFinite() && loc.y.isFinite()) LocationInfo(loc.name, loc.x, loc.y) else LocationInfo(loc.name)
                )
            }
        }
    }

    // Entity types (10.1a/b): declared entityType<T>() registrations give the KClass directly; a best-effort
    // reflection fallback adds nested Entity subclasses of each ProcessModel, so an undeclared model still
    // surfaces its types. Keyed by simpleName (== EntityCreated.entityType). Skips the framework base Entity and
    // swallows reflection failures so the probe never breaks.
    for (et in getModelElements().filterIsInstance<EntityType>()) entityClasses.putIfAbsent(et.name, et.entityClass)
    for (pm in getModelElements().filterIsInstance<ProcessModel>()) {
        try {
            for (nested in pm::class.nestedClasses) {
                if (nested == ProcessModel.Entity::class) continue
                if (!nested.isAbstract && nested.isSubclassOf(ProcessModel.Entity::class)) {
                    @Suppress("UNCHECKED_CAST")
                    val k = nested as KClass<out ProcessModel.Entity>
                    k.simpleName?.let { entityClasses.putIfAbsent(it, k) }
                }
            }
            // A superclass's internal or excluded entities are made by this element too. They are recorded, as
            // they are marked, so that a trace that shows one is not reported as an undeclared type. Entity
            // classes a superclass leaves included are not added: they would become new included types.
            for (ancestor in pm::class.allSuperclasses) {
                if (ancestor == ProcessModel::class || !ancestor.isSubclassOf(ProcessModel::class)) continue
                for (nested in ancestor.nestedClasses) {
                    if (nested.isAbstract || !nested.isSubclassOf(ProcessModel.Entity::class)) continue
                    @Suppress("UNCHECKED_CAST")
                    val k = nested as KClass<out ProcessModel.Entity>
                    if (!entityIncluded(k) || entityIsInternal(k)) k.simpleName?.let { entityClasses.putIfAbsent(it, k) }
                }
            }
        } catch (_: Throwable) {
            // reflection unsupported for this ProcessModel's class — skip it
        }
    }
    // Keep all discovered types (10.1d): a @KSLAnimatedEntity(include=false) is recorded with include=false
    // rather than dropped, so the manifest can drive capture exclusion and the editor can show/toggle it.
    val entityTypes = entityClasses
        .map { (name, cls) ->
            EntityTypeInfo(name, processesOf(cls), include = entityIncluded(cls), isAgent = entityIsAgent(cls))
                .also { it.isInternal = entityIsInternal(cls) }
        }

    // A guide-path network used without a guide-path space, keyed by its own name; one whose key clashes is
    // left out, since nothing could tell it apart (guidedPathKeyConflicts lists the clash).
    val clashing = clashingBareGuidedPathNetworks(this)
    for (network in bareGuidedPathNetworks(this)) {
        if (network in clashing) continue
        guidedPaths += GuidedPathInfo(
            networkName = network.name,
            spaceName = network.name,
            intersections = network.intersectionDefs(),
            links = network.linkDefs(),
            positionsProposed = network.positionsProposed,
            bare = true
        )
    }

    return AnimationInventory(
        queues = queues.toList(),
        queueInfos = queueInfos.toList(),
        resources = resources.toList(),
        movableResources = movableResources.toList(),
        movableHomeBases = movableHomeBases.toMap(),
        responses = responses.map { it.name },
        timeWeightedResponses = responses.filterIsInstance<TWResponse>().map { it.name },
        counters = counters.map { it.name },
        stations = stations.toList(),
        networks = networks.toList(),
        conveyors = conveyors.toList(),
        conveyorInfos = conveyorInfos.toList(),
        agentModels = agentModels.toList(),
        spaces = spaces.values.toList(),
        locations = locations.toList(),
        entityTypes = entityTypes,
        locationInfos = locationInfos.values.toList(),
        guidedPaths = guidedPaths.toList(),
        guidedTransporters = guidedTransporters.toList(),
        fleets = fleets.toList(),
        notCapturedByDefault = notCapturedByDefault().toList(),
        pools = poolInfos(this),
        depots = depotInfos(this)
    )
}
