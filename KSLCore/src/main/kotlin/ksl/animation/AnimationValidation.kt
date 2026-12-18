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

@file:Suppress("DEPRECATION")
// The capture checks and the deprecated layout checks compile into one class, so that code compiled
// before they were split into two files still finds them where it did.
@file:JvmName("AnimationValidationKt")
@file:JvmMultifileClass

package ksl.animation

import ksl.modeling.fleet.FleetSystem
import ksl.modeling.guidedpath.GuidedPathSpace
import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.entity.HoldQueue
import ksl.modeling.agent.AgentLike
import ksl.modeling.entity.Conveyor
import ksl.modeling.entity.Resource
import ksl.modeling.entity.ResourceWithQCIfc
import ksl.modeling.queue.Queue
import ksl.modeling.spatial.DistancesModel
import ksl.modeling.spatial.MovableResource
import ksl.modeling.station.Station
import ksl.simulation.Model
import ksl.simulation.ModelElement

/**
 * Validates this layout against [model] by delegating to the [AnimationInventory] path
 * ([validateAgainst]`(inventory)`) — the inventory is the single identifier space (9A.3/9A.5) that both
 * capture selection and layout binding key off, so validation can't drift from what the emitters expose.
 */
@Deprecated(LAYOUT_LEAVES_CORE)
fun AnimationLayout.validateAgainst(model: Model): ValidationReport =
    validateAgainst(model.animationInventory())

/**
 * Validates this layout against [inventory]: every queue/resource/movableResource/response binding is
 * checked against the names the model exposes (the same element kinds the animation emitters attach to),
 * and unmatched names are reported with a nearest-name "did you mean?" hint (8K.2a). Response-style
 * bindings (bar/plot/value/summary/histogram) match against responses ∪ counters (both emit response
 * values).
 *
 * **Not checked here:** `station(...)` markers, `space(...)` backdrops, and `objectClass(...)` type
 * names. A station marker is a free-form position/label anchor — most aren't `Station` *model elements*
 * (they label Euclidean points, conveyor anchors, `DistancesModel` locations, etc.), so name-based
 * checking false-positives; space names aren't structural keys. Station names and entity/agent type
 * names are validated against a produced **trace** instead (8K.2b, deferred), since the trace records
 * the names that actually emitted.
 */
@Deprecated(LAYOUT_LEAVES_CORE)
fun AnimationLayout.validateAgainst(inventory: AnimationInventory): ValidationReport {
    val queueNames = inventory.queues.toSet()
    val resourceNames = inventory.resources.toSet()
    val movableNames = inventory.movableResources.toSet()
    val guidedPathNames = inventory.guidedPaths.map { it.spaceName }.toSet()
    val guidedTransporterNames = inventory.guidedTransporters.toSet()
    val responseNames = (inventory.responses + inventory.counters).toSet()
    val issues = mutableListOf<ValidationIssue>()

    fun check(name: String, known: Set<String>, kind: ValidationIssue.Kind, what: String) {
        if (name !in known) {
            issues += ValidationIssue(kind, name, "$what '$name' has no match in the model.${didYouMean(name, known)}")
        }
    }

    queues.forEach { check(it.queueName, queueNames, ValidationIssue.Kind.UNMATCHED_QUEUE, "queue") }
    resources.forEach { check(it.resourceName, resourceNames, ValidationIssue.Kind.UNMATCHED_RESOURCE, "resource") }
    // A guided transporter styled as a movable resource is accepted: it moves, and a layout written before
    // the guided sections existed still validates. Its own section is `guidedTransporters`.
    movableResources.forEach {
        check(it.name, movableNames + guidedTransporterNames, ValidationIssue.Kind.UNMATCHED_MOVABLE_RESOURCE, "movable resource")
    }
    guidedPaths.forEach { check(it.spaceName, guidedPathNames, ValidationIssue.Kind.UNMATCHED_GUIDED_PATH, "guided path") }
    guidedTransporters.forEach {
        check(it.name, guidedTransporterNames, ValidationIssue.Kind.UNMATCHED_GUIDED_TRANSPORTER, "guided transporter")
    }
    bars.forEach { check(it.responseName, responseNames, ValidationIssue.Kind.UNMATCHED_RESPONSE, "bar response") }
    plots.forEach { check(it.responseName, responseNames, ValidationIssue.Kind.UNMATCHED_RESPONSE, "plot response") }
    values.forEach { check(it.responseName, responseNames, ValidationIssue.Kind.UNMATCHED_RESPONSE, "value response") }
    summaries.forEach { check(it.responseName, responseNames, ValidationIssue.Kind.UNMATCHED_RESPONSE, "summary response") }
    histograms.forEach { check(it.responseName, responseNames, ValidationIssue.Kind.UNMATCHED_RESPONSE, "histogram response") }

    return ValidationReport(issues)
}

/**
 * Builds a starter [AnimationLayout] for this model with the resources, queues and stations auto-placed on
 * a simple grid (8K.2c), so authoring begins from a populated, self-consistent file instead of a blank one.
 * Responses and counters are deliberately *not* placed — a model can expose dozens, which overwhelm the
 * starter layout; the author adds the stats they want (value/bar/plot displays).
 * Movable/transport resources are placed as `movableResource(...)` glyphs
 * (not static boxes), and when the model moves them over a [DistancesModel] its named locations are
 * placed as station anchors (via `placeStations`) so the transporters animate between them. The
 * placement is deliberately rough — the author then drags elements into their final positions. No
 * `objectClass` styling is emitted (entity/agent types are runtime; the renderer falls back to
 * defaults). By construction `scaffoldLayout().validateAgainst(model).isValid`.
 */
@Deprecated(LAYOUT_LEAVES_CORE)
fun Model.scaffoldLayout(
    title: String = name,
    width: Double = 1000.0,
    height: Double = 700.0,
    originX: Double = 80.0,
    originY: Double = 80.0,
    columnGap: Double = 240.0,
    rowGap: Double = 70.0
): AnimationLayout {
    val elements = animatableModelElements()
    fun parentOf(element: ModelElement): ModelElement? = element.parentName?.let { getModelElement(it) }
    // Movable/transport resources and agent-resources (AgentResource/MovableAgentResource) are Resources, but they
    // animate as moving glyphs (movers) or agents — not static boxes — so keep them out of the auto-placed resource
    // column (movers are placed as movableResource(...) below; agent-resources animate from the trace). A modeler
    // can still add either from the editor's Resource/Queue tools.
    val movableList = elements.filterIsInstance<MovableResource>()
    // Guided transporters are Resources too, but they are drawn on their guide path (placed below), not in a box.
    val resourceList = elements.filterIsInstance<Resource>()
        .filterNot { it is MovableResource || it is AgentLike || it is GuidedTransporter }
    val guidedSpaces = elements.filterIsInstance<GuidedPathSpace>()
    val allQueues = elements.filterIsInstance<Queue<*>>()
    val stationList = elements.filterIsInstance<Station>()
    // The DistancesModel (if any) whose named locations the movers travel between; used to place those
    // locations as station anchors so name-resolved movement (8H.3) has positions to interpolate against.
    val distances: DistancesModel? = (spatialModel as? DistancesModel)
        ?: movableList.firstNotNullOfOrNull { it.spatialModel as? DistancesModel }
        ?: elements.firstNotNullOfOrNull { it.spatialModel as? DistancesModel }
    // Queues owned by a ResourceWithQ are placed by resourceWithQ(); don't also place them standalone.
    val consumed = resourceList.filterIsInstance<ResourceWithQCIfc>().map { it.waitingQ.name }.toSet()
    // Agent-resources' request queues aren't auto-placed either (their owners animate as agents); still editor-placeable.
    val agentQueues = elements.filterIsInstance<ResourceWithQCIfc>().filter { it is AgentLike }.map { it.waitingQ.name }.toSet()
    // Conveyor internal hold/access queues (children of a Conveyor) animate as part of the belt; not auto-placed
    // (their reporting AccessQ would otherwise leak into the starter layout), but still editor-placeable.
    val conveyorQueues = allQueues.filter { parentOf(it) is Conveyor }.map { it.name }.toSet()
    // Honor each queue's reporting intent (P5): non-reporting queues (e.g. a movable resource's internal
    // :HomeBaseQ) are still captured, but not auto-placed — they otherwise clutter the starter layout.
    // Guide path and fleet hold queues (riding, driving, awaiting pickup, in transit) are the machinery of
    // transport: an entity in one is on or waiting for a vehicle, which the guide path drawing shows.
    val transportQueues = allQueues.filter {
        parentOf(it) is GuidedPathSpace || (it is HoldQueue && parentOf(it) is FleetSystem)
    }.map { it.name }.toSet()
    val standaloneQueues = allQueues.filter {
        it.name !in consumed && it.name !in agentQueues && it.name !in conveyorQueues &&
                it.name !in transportQueues && it.defaultReportingOption
    }
    // Conveyors: place their chained entry/exit anchor locations (in the builder below) so the belt renders on the
    // pre-run Layout tab too — the app synthesizes belt geometry from the inventory but needs the anchors placed.
    val conveyors = elements.filterIsInstance<Conveyor>()
    val distanceLocationNames = distances?.locations?.map { it.name }?.toSet() ?: emptySet()
    val resTitle = title

    return animation {
        this.title = resTitle
        size(width, height)
        // No auto-placed clock: the clock is an opt-in element the user adds from the Layout palette.

        // Column 1 — resources (with their queues when ResourceWithQ).
        val resColX = originX + 160.0
        var ry = originY
        for (r in resourceList) {
            if (r is ResourceWithQCIfc) resourceWithQ(r, resColX, ry) else resource(r, resColX, ry)
            ry += rowGap
        }

        // Column 2 — standalone queues (request/hold/blocking/station queues).
        val qColX = resColX + columnGap
        var qy = originY
        for (q in standaloneQueues) { queue(q, qColX, qy); qy += rowGap }

        // Responses and counters are intentionally NOT placed: a model exposes dozens, which overwhelm the
        // starter layout. The author adds the stats they want as value/bar/plot displays.

        // Bottom row — flow-network stations.
        var sx = originX
        val sy = height - 100.0
        for (s in stationList) { station(s, sx, sy, label = s.name); sx += 140.0 }

        // Spatial layer — place the DistancesModel's named locations (MDS) and declare the movable/transport
        // resources, so transporters animate between resolved locations (Regime A / Phase 5: these are locations).
        distances?.let { placeLocations(it) }
        for (mr in movableList) movableResource(mr.name)

        // Guide paths: fit each network's coordinates into the canvas below the columns. A multi-floor network
        // draws its floors side by side (each unit of height shifts right by the network's own width), so they
        // do not overlap. Transporters get default styling; their positions come from the trace.
        for (space in guidedSpaces) {
            val ints = space.network.intersections
            val xMin = ints.minOf { it.x }; val xMax = ints.maxOf { it.x }
            val yMin = ints.minOf { it.y }; val yMax = ints.maxOf { it.y }
            val zMax = ints.maxOf { it.z }
            val floors = if (zMax > 0.0) 2.0 else 1.0
            val spanX = (xMax - xMin).coerceAtLeast(1e-9) * floors
            val spanY = (yMax - yMin).coerceAtLeast(1e-9)
            val scale = minOf((width - 2 * originX) / spanX, (height * 0.5 - originY) / spanY)
            val offset = LayoutPoint(originX - xMin * scale, height * 0.45 - yMin * scale)
            val floorShift = if (zMax > 0.0) LayoutPoint((xMax - xMin) * scale * 1.1 / zMax, 0.0) else null
            guidedPath(GuidedPathLayoutElement(space.name, offset, scale, floorShift, label = space.name))
            for (t in space.transporters) guidedTransporter(GuidedTransporterLayoutElement(t.name))
        }

        // Conveyor belt anchors: place each conveyor's chained entry→exit locations in a horizontal lane, spaced by
        // cumulative cell length, so the belt (synthesized from the inventory) resolves and draws before the first
        // run. Skip an anchor a DistancesModel already placed via MDS above; dedup shared entry/exit names.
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
                location(locName, originX + (c.toDouble() / total) * beltWidth, beltY)
            }
            beltY += rowGap
        }
    }.withScaffoldOverlapsNudged()
}

/**
 * Separates scaffold-placed glyphs that landed on top of each other — e.g. a resource-column position that
 * coincides with an MDS-placed `DistancesModel` station, which made the resource impossible to find (item 5).
 * Stations keep their positions (they anchor agent/transporter rendering); colliding resources and queues are
 * nudged out along a golden-angle spiral until clear.
 */
@Deprecated(LAYOUT_LEAVES_CORE)
fun AnimationLayout.withScaffoldOverlapsNudged(minDist: Double = 48.0): AnimationLayout {
    val placed = ArrayList<LayoutPoint>()
    fun adjust(p: LayoutPoint): LayoutPoint {
        var q = p; var k = 1
        while (placed.any { kotlin.math.hypot(it.x - q.x, it.y - q.y) < minDist } && k <= 60) {
            val ang = k * 2.39996323 // golden angle, so successive nudges fan out instead of stacking
            val rr = minDist * (1.0 + 0.12 * k)
            q = LayoutPoint(p.x + rr * kotlin.math.cos(ang), p.y + rr * kotlin.math.sin(ang))
            k++
        }
        placed.add(q); return q
    }
    // Stations first (authoritative anchors), then resources, then queues — so the generic glyphs move, not the
    // station markers that agents/transporters render against.
    val sts = stations.map { it.copy(position = adjust(it.position)) }
    val res = resources.map { it.copy(position = adjust(it.position)) }
    val qs = queues.map { it.copy(position = adjust(it.position)) }
    return copy(stations = sts, resources = res, queues = qs)
}
