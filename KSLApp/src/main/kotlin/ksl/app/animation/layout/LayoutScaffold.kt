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

package ksl.app.animation.layout

import ksl.animation.AnimationInventory
import ksl.animation.animatableModelElements
import ksl.animation.animationInventory
import ksl.modeling.agent.AgentLike
import ksl.modeling.entity.Conveyor
import ksl.modeling.entity.HoldQueue
import ksl.modeling.entity.Resource
import ksl.modeling.entity.ResourceWithQCIfc
import ksl.modeling.fleet.FleetSystem
import ksl.modeling.guidedpath.GuidedPathSpace
import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.queue.Queue
import ksl.modeling.spatial.DistancesModel
import ksl.modeling.spatial.MovableResource
import ksl.modeling.station.Station
import ksl.simulation.Model
import ksl.simulation.ModelElement
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Builds a starter [AnimationLayout] for this model, with its resources, queues and stations placed on a simple
 * grid, so a layout begins from a populated, self-consistent file instead of a blank one.
 *
 * Resources go in a first column (a resource with a queue gets its queue ahead of it), standalone queues in a
 * second, and flow-network stations along the bottom. Responses and counters are not placed: a model can expose
 * dozens, which would swamp the starter layout, so the author adds the ones wanted.
 *
 * Movable resources are declared without a position, since they are drawn where the trace says they are. When
 * the model moves things over a [DistancesModel], its named locations are placed by [proposeCoordinates], so the
 * movers have places to travel between. Each guide path is fitted below the columns, a multi-floor network with
 * its floors side by side, and each conveyor's entry and exit locations are laid along a lane, so the belt draws
 * before the first run. No object class styling is written; the renderer's defaults apply.
 *
 * The layout records the model's base time unit for the renderer. The placement is rough: the author then moves
 * elements to their final positions. By construction the result validates against the model.
 *
 * @param inventory the model's animation inventory, when the caller has built it already; its guide paths, those of
 *   guide-path spaces and networks used without one, are the guide paths placed
 */
fun Model.scaffoldLayout(
    title: String = name,
    width: Double = 1000.0,
    height: Double = 700.0,
    originX: Double = 80.0,
    originY: Double = 80.0,
    columnGap: Double = 240.0,
    rowGap: Double = 70.0,
    inventory: AnimationInventory = animationInventory()
): AnimationLayout {
    val elements = animatableModelElements()
    fun parentOf(element: ModelElement): ModelElement? = element.parentName?.let { getModelElement(it) }
    // Movable resources and agent resources are Resources, but they are drawn moving or as agents, not as
    // boxes, so they stay out of the resource column. Guided transporters are drawn on their guide path.
    val movableList = elements.filterIsInstance<MovableResource>()
    val resourceList = elements.filterIsInstance<Resource>()
        .filterNot { it is MovableResource || it is AgentLike || it is GuidedTransporter }
    // Guide paths as the inventory keys them: each guide-path space, and each network used without one.
    val guidedPathInfos = inventory.guidedPaths
    val allQueues = elements.filterIsInstance<Queue<*>>()
    val stationList = elements.filterIsInstance<Station>()
    // The distance model whose named locations the movers travel between, placed so the moves have positions.
    val distances: DistancesModel? = (spatialModel as? DistancesModel)
        ?: movableList.firstNotNullOfOrNull { it.spatialModel as? DistancesModel }
        ?: elements.firstNotNullOfOrNull { it.spatialModel as? DistancesModel }
    // A queue of a resource with a queue is placed with its resource, not again on its own.
    val consumed = resourceList.filterIsInstance<ResourceWithQCIfc>().map { it.waitingQ.name }.toSet()
    // An agent resource's request queue is not placed: its owner is drawn as an agent.
    val agentQueues = elements.filterIsInstance<ResourceWithQCIfc>().filter { it is AgentLike }.map { it.waitingQ.name }.toSet()
    // A conveyor's own queues are drawn as part of the belt.
    val conveyorQueues = allQueues.filter { parentOf(it) is Conveyor }.map { it.name }.toSet()
    // Guide path and fleet hold queues are the machinery of transport: an entity in one is on or waiting for a
    // vehicle, which the guide path drawing shows.
    val transportQueues = allQueues.filter {
        val parent = parentOf(it)
        parent is GuidedPathSpace || (it is HoldQueue && parent is FleetSystem)
    }.map { it.name }.toSet()
    // A queue that does not report (a movable resource's home-base queue, say) is captured but not placed.
    val standaloneQueues = allQueues.filter {
        it.name !in consumed && it.name !in agentQueues && it.name !in conveyorQueues &&
                it.name !in transportQueues && it.defaultReportingOption
    }
    val conveyors = elements.filterIsInstance<Conveyor>()

    val queues = mutableListOf<QueueLayoutElement>()
    val resources = mutableListOf<ResourceLayoutElement>()
    val stations = mutableListOf<NetworkStationLayoutElement>()
    val locations = mutableListOf<LocationLayoutElement>()

    // First column: resources, each with its queue ahead of it when it has one. The queue's head sits a gap to
    // the left and its line grows further left, so the front of the line is nearest the server.
    val resColX = originX + 160.0
    var ry = originY
    for (r in resourceList) {
        resources += ResourceLayoutElement(r.name, LayoutPoint(resColX, ry))
        if (r is ResourceWithQCIfc) {
            val growth = 180.0
            val gap = 60.0
            val rad = Math.toRadians(growth)
            queues += QueueLayoutElement(
                r.waitingQ.name, LayoutPoint(resColX + gap * cos(rad), ry + gap * sin(rad)), growthDegrees = growth
            )
        }
        ry += rowGap
    }

    // Second column: standalone queues.
    val qColX = resColX + columnGap
    var qy = originY
    for (q in standaloneQueues) {
        queues += QueueLayoutElement(q.name, LayoutPoint(qColX, qy))
        qy += rowGap
    }

    // Bottom row: flow-network stations.
    var sx = originX
    val sy = height - 100.0
    for (s in stationList) {
        stations += NetworkStationLayoutElement(s.name, LayoutPoint(sx, sy), s.name)
        sx += 140.0
    }

    // The distance model's named locations, and the movers that travel between them.
    distances?.let { dm ->
        for ((locName, p) in dm.proposeCoordinates(width, height)) {
            locations += LocationLayoutElement(locName, LayoutPoint(p.x, p.y), locName)
        }
    }
    val movables = movableList.map { MovableResourceLayoutElement(it.name) }

    // Guide paths: fit each network's coordinates into the canvas below the columns. A multi-floor network draws
    // its floors side by side (each unit of height shifts right by the network's own width), so they do not
    // overlap. Transporters get default styling; their positions come from the trace.
    val guidedPaths = mutableListOf<GuidedPathLayoutElement>()
    val guidedTransporters = mutableListOf<GuidedTransporterLayoutElement>()
    for (info in guidedPathInfos) {
        val ints = info.intersections
        if (ints.isEmpty()) continue
        val xMin = ints.minOf { it.x }; val xMax = ints.maxOf { it.x }
        val yMin = ints.minOf { it.y }; val yMax = ints.maxOf { it.y }
        val zMax = ints.maxOf { it.z }
        val floors = if (zMax > 0.0) 2.0 else 1.0
        val spanX = (xMax - xMin).coerceAtLeast(1e-9) * floors
        val spanY = (yMax - yMin).coerceAtLeast(1e-9)
        val scale = minOf((width - 2 * originX) / spanX, (height * 0.5 - originY) / spanY)
        val offset = LayoutPoint(originX - xMin * scale, height * 0.45 - yMin * scale)
        val floorShift = if (zMax > 0.0) LayoutPoint((xMax - xMin) * scale * 1.1 / zMax, 0.0) else null
        guidedPaths += GuidedPathLayoutElement(info.spaceName, offset, scale, floorShift, label = info.spaceName)
        for (t in info.transporters) guidedTransporters += GuidedTransporterLayoutElement(t.name)
    }

    // Conveyor anchors: each conveyor's chained entry and exit locations along a horizontal lane, spaced by
    // cumulative cell count. An anchor the distance model already placed, or one already laid, is skipped.
    val distanceLocationNames = distances?.locations?.map { it.name }?.toSet() ?: emptySet()
    val beltWidth = (width - 2 * originX) * 0.9
    var beltY = height * 0.4
    for (conv in conveyors) {
        val ordered = mutableListOf<Pair<String, Int>>()
        var cell = 0
        conv.segments.forEachIndexed { i, seg ->
            if (i == 0) seg.entryCell.location?.let { ordered.add(it to 0) }
            cell += seg.cells.size
            seg.exitCell.location?.let { ordered.add(it to cell) }
        }
        val total = (ordered.lastOrNull()?.second ?: 1).coerceAtLeast(1)
        val seen = HashSet<String>()
        for ((locName, c) in ordered) {
            if (!seen.add(locName) || locName in distanceLocationNames) continue
            locations += LocationLayoutElement(locName, LayoutPoint(originX + (c.toDouble() / total) * beltWidth, beltY))
        }
        beltY += rowGap
    }

    return AnimationLayout(
        title = title,
        baseTimeUnit = baseTimeUnit.name,
        width = width,
        height = height,
        queues = queues,
        resources = resources,
        stations = stations,
        movableResources = movables,
        locations = locations,
        guidedPaths = guidedPaths,
        guidedTransporters = guidedTransporters,
    ).withScaffoldOverlapsNudged()
}

/**
 * Separates scaffold-placed glyphs that landed on top of each other, such as a resource-column position that
 * coincides with a location placed from a distance model, which made the resource impossible to find. Stations
 * keep their positions, since agents and transporters are drawn against them; colliding resources and queues
 * are moved out along a golden-angle spiral until they are at least [minDist] from everything placed before.
 */
fun AnimationLayout.withScaffoldOverlapsNudged(minDist: Double = 48.0): AnimationLayout {
    val placed = ArrayList<LayoutPoint>()
    fun adjust(p: LayoutPoint): LayoutPoint {
        var q = p
        var k = 1
        while (placed.any { hypot(it.x - q.x, it.y - q.y) < minDist } && k <= 60) {
            val ang = k * 2.39996323 // the golden angle, so successive nudges fan out instead of stacking
            val rr = minDist * (1.0 + 0.12 * k)
            q = LayoutPoint(p.x + rr * cos(ang), p.y + rr * sin(ang))
            k++
        }
        placed.add(q)
        return q
    }
    // Stations first, then resources, then queues, so the generic glyphs move, not the station markers.
    val sts = stations.map { it.copy(position = adjust(it.position)) }
    val res = resources.map { it.copy(position = adjust(it.position)) }
    val qs = queues.map { it.copy(position = adjust(it.position)) }
    return copy(stations = sts, resources = res, queues = qs)
}
