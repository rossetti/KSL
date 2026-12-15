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

package ksl.app.animation.replay

import ksl.animation.AnimationEvent
import ksl.app.animation.geom.BoundingBox
import ksl.app.animation.layout.AnimationLayout
import ksl.app.animation.layout.ConveyorLayoutElement
import ksl.app.animation.layout.GuidedPathLayoutElement
import ksl.app.animation.layout.GuidedTransporterLayoutElement
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.LocationLayoutElement
import ksl.app.animation.layout.MovableResourceLayoutElement
import ksl.app.animation.layout.QueueLayoutElement
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.layout.NetworkStationLayoutElement
import ksl.app.animation.layout.StorageLayoutElement
import ksl.app.animation.layout.PathDefinition
import ksl.app.animation.layout.AnchorRef
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Builds an [AnimationLayout] from what a trace contains, so a trace opened with no accompanying layout (an
 * opened trace, or the unified Auto Layout fallback) still animates instead of showing a blank canvas. A
 * single streaming pass mines the trace (see the trace accumulators): movable/transport resources become
 * `movableResource` glyphs seeded at their mined home position; the named locations they travel between become
 * station anchors at their real centroids (the renderer interpolates movers between those); and the canvas is
 * framed to the declared spatial space unioned with where movement actually happened (9F.6 / UX U3).
 *
 * Non-Cartesian models (distance-, network-, conveyor-based) emit `NaN` coordinates (see `LocationIfc.x`), so
 * they carry no extent or centroids; for those the layout uses flow-ordered columns of resources/queues, plus
 * network stations (from `StationEntered`) in a left-to-right flow lane and conveyors (from `ConveyorDefined`)
 * as straight belts spaced by cell index, with any remaining name-only mover locations on a ring. Response
 * statistics are not placed (a model can expose dozens, crushing the auto-grid).
 */
fun ReplayModel.autoLayout(
    events: List<AnimationEvent>,
    title: String? = null,
    excludedEntityTypes: Set<String> = emptySet()
): AnimationLayout {
    // One streaming pass mines positions, named travel locations, movers, and agent states. Non-Cartesian
    // models emit NaN coordinates, which the accumulators skip — so observed/centroids/homes are populated
    // only for coordinate-based models (see TraceAccumulators).
    val extentAcc = ObservedExtent()
    val locationAcc = LocationCentroids()
    val moverAcc = MoverHomes()
    val stateAcc = AgentStateNames()
    val flowAcc = FlowOrder()
    val typeAcc = ObjectTypeNames()
    val stationFlowAcc = StationFlow()
    val conveyorAcc = ConveyorAnchors()
    val storageAcc = DelayStorages(excludedEntityTypes)
    val storagePeakAcc = StoragePeaks()
    val capacityAcc = ResourceCapacities()
    val queuePeakAcc = QueuePeaks()
    val routeAcc = EntityRoutes()
    StreamingTraceMiner(
        listOf(
            extentAcc, locationAcc, moverAcc, stateAcc, flowAcc, typeAcc, stationFlowAcc, conveyorAcc,
            storageAcc, storagePeakAcc, capacityAcc, queuePeakAcc, routeAcc
        )
    ).run(events.asSequence())

    val observed = extentAcc.result()
    val location = locationAcc.result()
    val mover = moverAcc.result()
    val flow = flowAcc.result()
    val stationFlow = stationFlowAcc.result()
    val conveyorAnchors = conveyorAcc.result()
    val entityRoutes = routeAcc.result()

    /** The routes entities travelled, as layout paths, for whichever of their endpoints got placed. */
    fun pathsAmong(placedNames: Set<String>): List<PathDefinition> =
        entityRoutes.filter { (a, b) -> a in placedNames && b in placedNames }
            .map { (a, b) ->
                PathDefinition(name = "$a->$b", points = emptyList(),
                    from = AnchorRef.location(a), to = AnchorRef.location(b))
            }
    val storageKeys = storageAcc.result()
    val capacity = capacityAcc.result()
    val queuePeak = queuePeakAcc.result()

    // A resource draws as one cell per unit of capacity, centred on its position, so its half-width is
    // capacity x size / 2. Reserving only size / 2 tucks a multi-server resource's queue head under its own
    // block -- invisible on a single-server model, which is why it went unnoticed.
    fun halfWidthOf(name: String, size: Double): Double = (capacity[name] ?: 1).coerceAtLeast(1) * size / 2

    // A queue's extent line is spacing x maxShown, so a generous default draws the longest line on the screen
    // advertising a length the queue never reaches. The observed peak is the honest bound; a little headroom
    // keeps a queue from looking full whenever it hits its own record.
    fun maxShownFor(name: String): Int = ((queuePeak[name] ?: 0) + 2).coerceIn(3, 30)

    // Agent-resources (MovableAgentResource/AgentResource) emit resource + queue events AND animate as agents, so
    // don't auto-place a static resource glyph + request queue for them (they'd double the moving-agent glyph). A
    // modeler can still add either from the editor's Resource/Queue tools. Their resource name == their agent name
    // (both agent.name); their default request queue is "<name>:Q".
    //
    // A guided transporter is a capacity-one resource too, and it is drawn on its guide path; a resource box
    // for it would show the same vehicle twice, once standing still.
    // A fleet vehicle's body is a resource as well, drawn as the mover it is.
    val transporterNames = vehicles.transporterNames
    val staticResources = resourceNames.filterNot {
        it in agentNames || it in transporterNames || it in vehicles.fleetVehicleNames
    }
    // Conveyor internal hold/access queues animate as part of the belt, so don't auto-place them either (still
    // editor-placeable). Match their stable name suffixes, scoped to a mined conveyor prefix to avoid false hits.
    val conveyorNames = conveyorAnchors.keys
    val conveyorQueueSuffixes = listOf(":ExitingHoldQ", ":RidingHoldQ", ":AccessingHoldQ", ":AccessQ")
    // Guide path and fleet hold queues are bookkeeping for loads drawn elsewhere, so they are not auto-placed.
    val staticQueues = queueNames
        .filterNot { qn -> agentNames.any { qn == "$it:Q" } }
        .filterNot { qn -> conveyorQueueSuffixes.any { qn.endsWith(it) } &&
            (conveyorNames.isEmpty() || conveyorNames.any { qn.startsWith("$it:") }) }
        .filterNot { vehicles.isVehicleInternalQueue(it) }

    // Seed an editable, space-scaled object-class per discovered entity/agent type, so glyphs are sized to the
    // model (not the invisible default) and appearance becomes explicit, persisted layout data (C1).
    // A fleet's control agents are entities too, and would otherwise be listed in the legend as though they
    // were drawn: the types seen only in the fleet's own queues are left out.
    val controlTypes = events.asSequence()
        .filterIsInstance<AnimationEvent.QObjectEnqueued>()
        .filter { vehicles.isVehicleInternalQueue(it.queueName) && !vehicles.isVehicleHoldQueue(it.queueName) }
        .mapNotNull { entityTypeOf(it.entityId) }.toSet()
    val objectTypes = typeAcc.result() - controlTypes - excludedEntityTypes
    val glyphSize = objectGlyphSize(effectiveSpaces)

    // Agent state colors from the trace, so agent-state coloring works in Quick view (P5): assign a palette to the
    // distinct states the trace reports (the renderer falls back to the type color for any unmapped state). Sort the
    // states first so the assignment is deterministic across runs, not dependent on trace first-seen order.
    val agentStateColors = stateAcc.result().sorted().mapIndexed { i, s -> s to PALETTE[i % PALETTE.size] }.associate { it }

    // Movers carry their mined home position where the trace had finite coordinates; name-only movers
    // (non-Cartesian) get no spot and animate by path.
    val movers = mover.names.sorted().map { MovableResourceLayoutElement(name = it, position = mover.homes[it]) }

    // Frame the canvas to the declared spatial space (grid/continuous), if any, unioned with where movement
    // actually happened — so agents/movers fill the view instead of clumping in a corner (P5).
    val spaceBox = effectiveSpaces.mapNotNull { spaceBounds(it) }
        .reduceOrNull { a, b -> a.union(b) }
    // A guide path carries its own coordinates, so it frames the canvas the way movement does. A path that
    // climbs is separated into floors first, so the frame is the one the floors will actually be drawn in.
    val guidedPaths = vehicles.guidePaths.keys.sorted().map { key ->
        val floors = vehicles.guidePaths.getValue(key).suggestedFloorOffset()
        if (floors == null) GuidedPathLayoutElement(spaceName = key)
        else GuidedPathLayoutElement(spaceName = key, offset = floors.second, floorOffsetPerZ = floors.first)
    }
    val placedPathBounds = BoundingBox.of(
        guidedPaths.asSequence().flatMap { style ->
            vehicles.guidePaths.getValue(style.spaceName).definition.intersections.asSequence().map { i ->
                (style.offset.x + style.scale * i.x + i.z * (style.floorOffsetPerZ?.x ?: 0.0)) to
                    (style.offset.y + style.scale * i.y + i.z * (style.floorOffsetPerZ?.y ?: 0.0))
            }
        }
    )
    val frame = listOfNotNull(spaceBox, observed, placedPathBounds)
        .reduceOrNull { a, b -> a.union(b) }
    if (frame != null) {
        // Coordinate-aware layout: process elements go in a side strip scaled to the frame; named locations are
        // placed at their real centroids (the renderer interpolates movers between them).
        val margin = (maxOf(frame.width, frame.height) * 0.08).coerceAtLeast(1.0)
        val unit = (frame.height / 16.0).coerceAtLeast(0.5)   // element/glyph size relative to the frame
        val rowGap = unit * 1.8
        // Servers sit at the right of the strip; each queue's head is just to their left with members growing
        // further left, so a row reads "members -> head -> server" (fixes the server-left-of-its-queue-head look).
        val rowY = { i: Int -> frame.minY + margin + i * rowGap }
        val qHeadX = frame.maxX + margin + unit * 8   // queue-head column (members fill the gap to its left)
        val resColX = qHeadX + unit * 3               // servers, to the right of their queue head
        val resourceRow = staticResources.sorted().withIndex().associate { (i, n) -> n to i }
        val resources = staticResources.sorted().mapIndexed { i, name ->
            ResourceLayoutElement(resourceName = name, position = LayoutPoint(resColX, rowY(i)), size = unit)
        }
        val placedQueues = mutableSetOf<String>()
        val queues = mutableListOf<QueueLayoutElement>()
        staticResources.sorted().forEach { r ->
            flow.queueOfResource[r]?.let { q ->
                queues += QueueLayoutElement(
                    queueName = q,
                    position = LayoutPoint(resColX - halfWidthOf(r, unit) - unit * 0.6, rowY(resourceRow.getValue(r))),
                    growthDegrees = 180.0, spacing = unit * 0.7, maxShown = maxShownFor(q)
                )
                placedQueues += q
            }
        }
        var extraRow = staticResources.size
        staticQueues.filter { it !in placedQueues }.sorted().forEach { q ->
            queues += QueueLayoutElement(queueName = q, position = LayoutPoint(qHeadX, rowY(extraRow++)), growthDegrees = 180.0, spacing = unit * 0.7, maxShown = maxShownFor(q))
        }
        // Named travel locations with a mined centroid become location anchors at their true positions (Phase 5:
        // these are locations, not network stations; the renderer interpolates movers between them).
        val locations = location.names.sorted().mapNotNull { name ->
            location.centroids[name]?.let { LocationLayoutElement(locationName = name, position = it, label = name) }
        }
        // The stations a guide path names (its intersections' aliases) are the places a reader looks for, and
        // where an assignment's origin and destination are drawn; place them on the path, where they are.
        val placedLocationNames = locations.map { it.locationName }.toSet()
        // Places the run actually used -- where loads boarded or were set down, where assignments began and
        // ended -- name stations too, even when a station is an intersection with no alias. A junction nobody
        // stops at is drawn by the path and needs no label; an intersection with an alias is labelled by it.
        val usedPlaces = HashSet<String>()
        for (e in events) when (e) {
            is AnimationEvent.VehicleLoadBoarded -> e.locationName?.let { usedPlaces += it }
            is AnimationEvent.VehicleLoadAlighted -> e.locationName?.let { usedPlaces += it }
            is AnimationEvent.AgvAssignmentMade -> { usedPlaces += e.origin; usedPlaces += e.destination }
            else -> {}
        }
        val stationLocations = guidedPaths.flatMap { style ->
            val g = vehicles.guidePaths.getValue(style.spaceName)
            g.definition.intersections.flatMap { i ->
                val p = LayoutPoint(
                    style.offset.x + style.scale * i.x + i.z * (style.floorOffsetPerZ?.x ?: 0.0),
                    style.offset.y + style.scale * i.y + i.z * (style.floorOffsetPerZ?.y ?: 0.0)
                )
                val names = if (i.aliases.isNotEmpty()) i.aliases else listOf(i.name).filter { it in usedPlaces }
                names.map { it to p }
            }
        }.filter { (name, _) -> name !in placedLocationNames }
            .distinctBy { it.first }
            .map { (name, p) -> LocationLayoutElement(locationName = name, position = p, label = name) }
        // A transporter is drawn about as long as the zones it covers, so a cart reads as a cart on its path
        // rather than a marker the size of an aisle; bounded by the strip's element size.
        val guidedTransporters = vehicles.transporterNames.sorted().map { name ->
            val zones = (vehicles.transporterDef(name)?.lengthInZones ?: 1).coerceAtLeast(1)
            val zoneLength = vehicles.transporterGuidePath(name)?.let { vehicles.guidePaths[it] }?.meanZoneLength()
            val size = zoneLength?.let { (it * zones * 0.8).coerceIn(unit * 0.3, unit) } ?: unit
            GuidedTransporterLayoutElement(name = name, size = size)
        }
        val rightExtent = if (queues.isEmpty() && resources.isEmpty()) frame.maxX + margin else resColX + unit * 3
        return AnimationLayout(
            title = title ?: "Replay",
            width = rightExtent.coerceAtLeast(frame.maxX + margin),
            height = (frame.maxY + margin),
            spaces = effectiveSpaces,
            agentStateColors = agentStateColors,
            resources = resources,
            queues = queues,
            locations = locations + stationLocations,
            paths = pathsAmong(locations.map { it.locationName }.toSet()),
            movableResources = movers,
            guidedPaths = guidedPaths,
            guidedTransporters = guidedTransporters
        ).withSeededObjectClasses(objectTypes, glyphSize)
    }

    // No spatial space and no planar coordinates (non-Cartesian / process-view): resources in flow-ordered
    // columns (left to right by observed seize order) with each queue beside its server, and any named travel
    // locations placed on a ring so name-resolved movement / conveyors animate.
    val originX = 80.0; val originY = 80.0; val rowGap = 70.0; val columnGap = 240.0
    // Elements sized to the grid they sit in rather than left at the type default. The default was chosen
    // against no particular canvas, so on this branch's 70-unit row pitch it drew servers a third the size
    // they should be -- specks with acres between them.
    val elementSize = rowGap * 0.42
    val firstColX = originX + 160.0
    // Group resources into flow-stage columns; resources never seized in the trace trail as a final column.
    val maxRank = flow.ranks.values.maxOrNull() ?: -1
    val byRank = staticResources.groupBy { flow.ranks[it] ?: (maxRank + 1) }.toList().sortedBy { it.first }.toMap()
    val resources = mutableListOf<ResourceLayoutElement>()
    val queues = mutableListOf<QueueLayoutElement>()
    val placedQueues = mutableSetOf<String>()
    var maxRows = 1
    byRank.forEach { (rank, names) ->
        val colX = firstColX + rank * columnGap
        names.sorted().forEachIndexed { i, name ->
            val y = originY + i * rowGap
            resources += ResourceLayoutElement(resourceName = name, position = LayoutPoint(colX, y), size = elementSize)
            // Place this resource's queue just to its left, growing back to the left so entities read queue -> server.
            flow.queueOfResource[name]?.let { q ->
                queues += QueueLayoutElement(
                    queueName = q,
                    position = LayoutPoint(colX - halfWidthOf(name, elementSize) - elementSize * 0.6, y),
                    growthDegrees = 180.0, spacing = elementSize * 0.7, maxShown = maxShownFor(q)
                )
                placedQueues += q
            }
        }
        maxRows = maxOf(maxRows, names.size)
    }
    // Queues with no observed server (never seen in a SeizeQueued) fall back to a left column.
    staticQueues.filter { it !in placedQueues }.sorted().forEachIndexed { i, name ->
        queues += QueueLayoutElement(
            queueName = name, position = LayoutPoint(originX, originY + i * rowGap),
            growthDegrees = 180.0, spacing = elementSize * 0.7, maxShown = maxShownFor(name)
        )
        maxRows = maxOf(maxRows, i + 1)
    }
    val lastRank = byRank.keys.maxOrNull() ?: 0

    // B1: network stations (from StationEntered) placed left-to-right by observed flow, in a lane below the
    // resources — the renderer draws station-network entities at these positions, so they finally render (07).
    var laneY = originY + maxRows * rowGap + 60.0
    val stationOrder = stationFlow.keys.sortedWith(compareBy({ stationFlow[it] ?: 0 }, { it }))
    val stationGap = 150.0
    val networkStations = if (stationOrder.isEmpty()) emptyList() else {
        val y = laneY; laneY += 90.0
        stationOrder.mapIndexed { i, name ->
            NetworkStationLayoutElement(stationName = name, position = LayoutPoint(firstColX + i * stationGap, y), label = name)
        }
    }

    // B2: conveyors (from ConveyorDefined). A straight horizontal line by default, anchors spaced by cell
    // index, so the belt resolves and draws; a synthesized route adds color + direction arrows (08).
    //
    // A *circular* belt is placed on a ring instead. The original note here said "not a meaningless ring",
    // which is true of a linear belt and was applied to every belt: a loop then drew as a line that stopped
    // at its last station, asserting an end the model does not have. The closing anchor was discarded
    // outright, since a loop's anchor list repeats its first location at the end and `getOrPut` keeps the
    // first placement.
    //
    // The loop is *stated* in the trace rather than guessed -- first anchor name == last -- and needs no new
    // drawing: the renderer already walks the anchors in cell order, so a ring closes itself.
    //
    // Honest about what it is: a ring is the truth about the belt's TOPOLOGY and a guess about its geometry.
    // A real floor is rarely a circle, so polishing still moves stations to where they physically are. What
    // changes is that the starting point no longer says something false.
    val beltSpan = 600.0
    // The widest horizontal extent any belt claimed, so the canvas fits a ring as well as a line.
    var conveyorSpan = 0.0
    val conveyorAnchorPos = LinkedHashMap<String, LayoutPoint>()
    val conveyorElements = mutableListOf<ConveyorLayoutElement>()
    conveyorAnchors.forEach { (conveyorName, anchors) ->
        val maxCell = (anchors.maxOfOrNull { it.second } ?: 0).coerceAtLeast(1)
        val distinctNames = anchors.map { it.first }.distinct()
        // Three or more distinct stations: a ring of two is a line drawn the long way round.
        val isLoop = anchors.size >= 2 &&
            anchors.first().first == anchors.last().first &&
            distinctNames.size >= 3
        if (isLoop) {
            // Circumference carries the cell count, so a long belt is a wider loop and cells stay legible --
            // bounded, because a 130-cell belt should not dictate the size of the canvas.
            val radius = (maxCell * CONVEYOR_CELL_PITCH / (2.0 * PI)).coerceIn(140.0, 320.0)
            val cx = firstColX + radius
            val cy = laneY + radius
            anchors.forEach { (loc, cell) ->
                conveyorAnchorPos.getOrPut(loc) {
                    // cell 0 at the left, then clockwise on screen: left -> top -> right -> bottom. Puts the
                    // belt's start where a reader begins and sends flow rightwards along the top, which is
                    // how the process views in this app already read.
                    val t = cell.toDouble() / maxCell
                    LayoutPoint(cx - radius * cos(2.0 * PI * t), cy - radius * sin(2.0 * PI * t))
                }
            }
            laneY += 2.0 * radius + 60.0
            conveyorSpan = maxOf(conveyorSpan, 2.0 * radius)
        } else {
            val y = laneY; laneY += 80.0
            anchors.forEach { (loc, cell) ->
                conveyorAnchorPos.getOrPut(loc) { LayoutPoint(firstColX + beltSpan * cell / maxCell, y) }
            }
            conveyorSpan = maxOf(conveyorSpan, beltSpan)
        }
        conveyorElements += ConveyorLayoutElement(conveyorName = conveyorName, showDirection = true)
    }
    // Conveyor anchors are locations, not network stations (Phase 5); exclude any name that is a network station.
    val stationNameSet = stationOrder.toSet()
    val conveyorLocations = conveyorAnchorPos.filterKeys { it !in stationNameSet }
        .map { (loc, p) -> LocationLayoutElement(locationName = loc, position = p, label = loc) }

    val width = (maxOf(
        firstColX + lastRank * columnGap,
        firstColX + conveyorSpan,
        firstColX + (stationOrder.size - 1).coerceAtLeast(0) * stationGap
    ) + 320.0).coerceAtLeast(800.0)

    // D1: storages for named delays + entity-types with bare-delay activity, as a wrapping row below the lanes.
    val (storages, storageBottom) = layoutStorages(storageKeys, storagePeakAcc.result(), originX, laneY + 30.0, width)

    val height = (maxOf(storageBottom, laneY, originY + maxRows * rowGap) + 80.0).coerceAtLeast(400.0)

    // Remaining named travel locations (name-only SpatialElementMoved movers) not already placed as a network
    // station or a conveyor anchor: a ring, so name-resolved mover movement still animates.
    val placedNames = stationNameSet + conveyorAnchorPos.keys
    val ringNames = location.names.filter { it !in placedNames }.sorted()
    // Coordinate-free travel locations on a ring (Phase 5: locations, not stations). A DistancesModel's MDS
    // positions later override these via withModelLocations (inventory positions are authoritative).
    val ringLocations = if (ringNames.isEmpty()) emptyList() else {
        val cx = width / 2.0; val cy = height / 2.0
        val radius = minOf(width, height) * 0.32
        ringNames.toList().mapIndexed { i, name ->
            val a = 2.0 * kotlin.math.PI * i / ringNames.size - kotlin.math.PI / 2.0 // first location at top
            LocationLayoutElement(locationName = name, position = LayoutPoint(cx + radius * cos(a), cy + radius * sin(a)), label = name)
        }
    }
    return AnimationLayout(
        title = title ?: "Replay",
        width = width,
        height = height,
        agentStateColors = agentStateColors,
        // No auto-placed clock: the clock is an opt-in element the user adds from the Layout palette.
        resources = resources,
        queues = queues,
        stations = networkStations,
        locations = conveyorLocations + ringLocations,
        paths = pathsAmong((conveyorLocations + ringLocations).map { it.locationName }.toSet()),
        conveyors = conveyorElements,
        storages = storages,
        movableResources = movers
    ).withSeededObjectClasses(objectTypes, glyphSize)
}

/** A standard categorical palette for assigning colors to agent states discovered in a trace (P5). */
/**
 * World units of belt per conveyor cell, used to size a circular belt's ring.
 *
 * Only the ring's radius depends on it: circumference is taken as cells x pitch, so a longer belt becomes a
 * wider loop and its cells stay individually legible instead of crowding. The straight-belt path spaces
 * anchors across a fixed span and does not need it.
 */
private const val CONVEYOR_CELL_PITCH = 14.0

private val PALETTE = listOf(
    "#1f77b4", "#d62728", "#2ca02c", "#ff7f0e", "#9467bd", "#8c564b", "#e377c2", "#7f7f7f", "#bcbd22", "#17becf"
)

/** The world bounding box of a spatial space descriptor (grid/continuous); null for spaces without planar bounds. */
private fun spaceBounds(s: ksl.app.animation.layout.SpatialSpaceDescriptor): BoundingBox? = when (s) {
    is ksl.app.animation.layout.SpatialSpaceDescriptor.Grid ->
        BoundingBox(s.originX, s.originY, s.originX + s.cols * s.cellSize, s.originY + s.rows * s.cellSize)
    is ksl.app.animation.layout.SpatialSpaceDescriptor.Continuous ->
        BoundingBox(s.xMin, s.yMin, s.xMax, s.yMax)
    is ksl.app.animation.layout.SpatialSpaceDescriptor.Network -> if (s.nodes.isEmpty()) null else {
        val xs = s.nodes.map { it.position.x }; val ys = s.nodes.map { it.position.y }
        BoundingBox(xs.min(), ys.min(), xs.max(), ys.max())
    }
}

/**
 * Lays storages out as a wrapping row of boxes from ([x0], [y0]) within [maxX]; returns the placed elements and
 * the bottom y they reach, so the caller can grow the canvas to fit them (D1).
 */
private fun layoutStorages(
    keys: List<String>, peaks: Map<String, Int>, x0: Double, y0: Double, maxX: Double
): Pair<List<StorageLayoutElement>, Double> {
    if (keys.isEmpty()) return emptyList<StorageLayoutElement>() to y0
    val w = 160.0; val h = 48.0; val gap = 24.0
    var x = x0; var y = y0
    val out = keys.map { key ->
        if (x + w > maxX && x > x0) { x = x0; y += h + gap } // wrap to the next row
        val e = StorageLayoutElement(
            suspensionName = key, position = LayoutPoint(x, y), width = w, height = h, label = key,
            // Big enough for the crowd this storage actually held, with a little headroom. Past maxShown
            // the renderer stops drawing members and falls back to a gauge, so a default well under the
            // observed peak silently turns a crowd into a bar.
            maxShown = ((peaks[key] ?: 0) + 2).coerceIn(4, 60)
        )
        x += w + gap
        e
    }
    return out to (y + h)
}
