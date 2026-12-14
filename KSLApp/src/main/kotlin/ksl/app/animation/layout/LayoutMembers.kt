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

import ksl.animation.AnchorKind
import ksl.animation.AnchorRef
import ksl.animation.AnimationLayout
import ksl.animation.ElementKind
import ksl.animation.LayoutPoint
import ksl.animation.SpatialSpaceDescriptor
import kotlin.math.max
import kotlin.math.min

/*
 * What a layout holds, named as layers and areas name it, and where each thing is. Compiled for the JVM and for the
 * browser, against the layout type of each.
 */

/** Every thing this layout holds, named as a layer or an area names it, in the layout's order. */
fun AnimationLayout.memberRefs(): List<MemberRef> = buildList {
    fun add(kind: MemberKind, names: List<String>) = names.forEach { add(MemberRef(kind, it)) }
    add(MemberKind.BACKGROUND, background.indices.map { it.toString() })
    add(MemberKind.SPACE, spaces.map { it.name })
    add(MemberKind.PATH, paths.map { it.name })
    add(MemberKind.GUIDED_PATH, guidedPaths.map { it.spaceName })
    add(MemberKind.CONVEYOR, conveyors.map { it.conveyorName })
    add(MemberKind.STATION, stations.map { it.stationName })
    add(MemberKind.LOCATION, locations.map { it.locationName })
    add(MemberKind.QUEUE, queues.map { it.queueName })
    add(MemberKind.STORAGE, storages.map { it.suspensionName })
    add(MemberKind.RESOURCE, resources.map { it.resourceName })
    add(MemberKind.MOVABLE_RESOURCE, movableResources.map { it.name })
    add(MemberKind.GUIDED_TRANSPORTER, guidedTransporters.map { it.name })
    add(MemberKind.OBJECT_CLASS, objectClasses.map { it.typeName })
    add(MemberKind.BAR, bars.map { it.responseName })
    add(MemberKind.PLOT, plots.map { it.responseName })
    add(MemberKind.HISTOGRAM, histograms.map { it.responseName })
    add(MemberKind.VALUE, values.map { it.responseName })
    add(MemberKind.SUMMARY, summaries.map { it.responseName })
    add(MemberKind.CLOCK, clocks.indices.map { it.toString() })
}

/**
 * The corners of the rectangle from ([minX], [minY]) to ([maxX], [maxY]) turned [degrees] about its middle,
 * clockwise on screen as an appearance's rotation is; its two opposite corners when [degrees] is null or not a number.
 */
fun turnedCorners(minX: Double, minY: Double, maxX: Double, maxY: Double, degrees: Double?): List<LayoutPoint> {
    if (degrees == null || !degrees.isFinite()) return listOf(LayoutPoint(minX, minY), LayoutPoint(maxX, maxY))
    val turn = degrees * kotlin.math.PI / 180.0
    val c = kotlin.math.cos(turn)
    val s = kotlin.math.sin(turn)
    val mx = (minX + maxX) / 2
    val my = (minY + maxY) / 2
    return listOf(minX to minY, maxX to minY, maxX to maxY, minX to maxY).map { (x, y) ->
        LayoutPoint(mx + (x - mx) * c - (y - my) * s, my + (x - mx) * s + (y - my) * c)
    }
}

/**
 * The points of the world [ref] covers in this layout, empty when it is not in the layout or has no place of its
 * own: an object class, a guided transporter, and a guide path, whose geometry is the model's, are drawn where the
 * run puts them. A storage or background image that [presentation] turns covers its turned corners.
 */
fun AnimationLayout.pointsOf(ref: MemberRef, presentation: LayoutPresentation? = null): List<LayoutPoint> {
    val name = ref.name
    val degrees = presentation?.appearanceOf(ref)?.rotation
    fun box(p: LayoutPoint, w: Double, h: Double) = listOf(p, LayoutPoint(p.x + w, p.y + h))
    fun square(p: LayoutPoint, size: Double) =
        listOf(LayoutPoint(p.x - size / 2, p.y - size / 2), LayoutPoint(p.x + size / 2, p.y + size / 2))
    fun indexed(n: Int): Int? = name.toIntOrNull()?.takeIf { it in 0 until n }
    return when (ref.kind) {
        MemberKind.QUEUE -> queues.filter { it.queueName == name }.map { it.position }
        MemberKind.RESOURCE -> resources.filter { it.resourceName == name }.flatMap { square(it.position, it.size) }
        MemberKind.STATION -> stations.filter { it.stationName == name }.map { it.position }
        MemberKind.LOCATION -> locations.filter { it.locationName == name }.mapNotNull { it.position }
        MemberKind.STORAGE -> storages.filter { it.suspensionName == name }.flatMap {
            turnedCorners(it.position.x, it.position.y, it.position.x + it.width, it.position.y + it.height, degrees)
        }
        MemberKind.CONVEYOR -> conveyors.filter { it.conveyorName == name }.flatMap { c ->
            c.segments.flatMap { s ->
                listOfNotNull(anchorPosition(AnchorRef(AnchorKind.LOCATION, s.entryLocation))) + s.waypoints +
                    listOfNotNull(anchorPosition(AnchorRef(AnchorKind.LOCATION, s.exitLocation)))
            }
        }
        MemberKind.MOVABLE_RESOURCE -> movableResources.filter { it.name == name }.mapNotNull { it.position }
        MemberKind.PATH -> paths.filter { it.name == name }.flatMap { pathPolyline(it) }
        MemberKind.SPACE -> spaces.filter { it.name == name }.flatMap { spacePoints(it) }
        MemberKind.BACKGROUND -> indexed(background.size)?.let { i ->
            val b = background[i]
            if (b.kind == ksl.animation.BackgroundKind.IMAGE && b.points.size >= 2 && degrees != null) {
                val (a, c) = b.points
                turnedCorners(minOf(a.x, c.x), minOf(a.y, c.y), maxOf(a.x, c.x), maxOf(a.y, c.y), degrees)
            } else b.points
        } ?: emptyList()
        MemberKind.CLOCK -> indexed(clocks.size)?.let { listOf(clocks[it].position) } ?: emptyList()
        MemberKind.BAR -> bars.filter { it.responseName == name }.flatMap { box(it.position, it.width, it.height) }
        MemberKind.PLOT -> plots.filter { it.responseName == name }.flatMap { box(it.position, it.width, it.height) }
        MemberKind.HISTOGRAM -> histograms.filter { it.responseName == name }.flatMap { box(it.position, it.width, it.height) }
        MemberKind.VALUE -> values.filter { it.responseName == name }.map { it.position }
        MemberKind.SUMMARY -> summaries.filter { it.responseName == name }.map { it.position }
        MemberKind.GUIDED_PATH, MemberKind.GUIDED_TRANSPORTER, MemberKind.OBJECT_CLASS -> emptyList()
    }
}

private fun spacePoints(space: SpatialSpaceDescriptor): List<LayoutPoint> = when (space) {
    is SpatialSpaceDescriptor.Continuous -> listOf(LayoutPoint(space.xMin, space.yMin), LayoutPoint(space.xMax, space.yMax))
    is SpatialSpaceDescriptor.Grid -> listOf(
        LayoutPoint(space.originX, space.originY),
        LayoutPoint(space.originX + space.cols * space.cellSize, space.originY + space.rows * space.cellSize),
    )
    is SpatialSpaceDescriptor.Network -> space.nodes.map { it.position }
}

/** The smallest rectangle holding [points], or null when there are none. */
fun rectAround(points: List<LayoutPoint>): WorldRect? {
    if (points.isEmpty()) return null
    var r = WorldRect(points[0].x, points[0].y, points[0].x, points[0].y)
    for (p in points) r = WorldRect(min(r.minX, p.x), min(r.minY, p.y), max(r.maxX, p.x), max(r.maxY, p.y))
    return r
}

/** This rectangle grown by [by] on every side. */
fun WorldRect.grown(by: Double): WorldRect = WorldRect(minX - by, minY - by, maxX + by, maxY + by)

/** The smallest rectangle holding this one and [other]. */
fun WorldRect.union(other: WorldRect): WorldRect =
    WorldRect(min(minX, other.minX), min(minY, other.minY), max(maxX, other.maxX), max(maxY, other.maxY))

/** The margin around an area's members when it has no drawn boundary, in world units. */
const val AREA_MARGIN: Double = 20.0

/**
 * The region of the area named [name] in [layout]: its drawn boundary when it has one, and otherwise the box around
 * its members and the regions of its sub-areas, grown by [AREA_MARGIN]. Null when the area is unknown or holds
 * nothing with a place. Areas whose parents form a cycle are not followed round it.
 */
fun LayoutPresentation.regionOf(name: String, layout: AnimationLayout): WorldRect? =
    regionOf(name, layout, mutableSetOf())

private fun LayoutPresentation.regionOf(name: String, layout: AnimationLayout, seen: MutableSet<String>): WorldRect? {
    if (!seen.add(name)) return null
    val area = area(name) ?: return null
    area.boundary?.let { return it }
    val own = rectAround(area.members.flatMap { layout.pointsOf(it, this) })?.grown(AREA_MARGIN)
    return subAreas(name).mapNotNull { regionOf(it.name, layout, seen) }.fold(own) { acc, r -> acc?.union(r) ?: r }
}

/**
 * The area [ref] belongs to: the area that lists it, or null when none does. When two areas list it (which
 * validation reports), the first listed wins.
 */
fun LayoutPresentation.areaOf(ref: MemberRef): LayoutArea? = areas.firstOrNull { ref in it.members }

/** The layer [ref] belongs to, or null for the default layer. When two layers list it, the first listed wins. */
fun LayoutPresentation.layerOf(ref: MemberRef): LayoutLayer? = layers.firstOrNull { ref in it.members }

/** The area named [name] and the areas that hold it, from it outward, stopping at a cycle. */
fun LayoutPresentation.areaChain(name: String): List<LayoutArea> {
    val chain = ArrayList<LayoutArea>()
    var next: String? = name
    while (next != null) {
        val a = area(next) ?: break
        if (chain.any { it.name == a.name }) break
        chain.add(a)
        next = a.parent
    }
    return chain
}

/** The member kind of a layout thing of [kind], or null for a kind that names no one thing of the layout. */
fun memberKindOf(kind: ElementKind): MemberKind? = when (kind) {
    ElementKind.QUEUE -> MemberKind.QUEUE
    ElementKind.RESOURCE -> MemberKind.RESOURCE
    ElementKind.STATION -> MemberKind.STATION
    ElementKind.LOCATION -> MemberKind.LOCATION
    ElementKind.CONVEYOR -> MemberKind.CONVEYOR
    ElementKind.MOVABLE_RESOURCE -> MemberKind.MOVABLE_RESOURCE
    ElementKind.GUIDED_PATH -> MemberKind.GUIDED_PATH
    ElementKind.GUIDED_TRANSPORTER -> MemberKind.GUIDED_TRANSPORTER
    else -> null
}

/**
 * The layout thing a [kind] and [name] stand for, as a member of a layer or area, or null when the layout has none.
 * A response or counter is the display that shows it.
 */
fun AnimationLayout.memberRefOf(kind: ElementKind, name: String): MemberRef? {
    val refs = memberRefs()
    memberKindOf(kind)?.let { k -> return MemberRef(k, name).takeIf { it in refs } }
    if (kind != ElementKind.RESPONSE && kind != ElementKind.COUNTER) return null
    val shows = setOf(MemberKind.BAR, MemberKind.PLOT, MemberKind.VALUE, MemberKind.SUMMARY, MemberKind.HISTOGRAM)
    return refs.firstOrNull { it.kind in shows && it.name == name }
}
