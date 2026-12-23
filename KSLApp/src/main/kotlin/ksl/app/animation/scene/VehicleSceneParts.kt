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

package ksl.app.animation.scene

import ksl.app.animation.layout.GuidedPathLayoutElement
import ksl.app.animation.layout.GuidedTransporterLayoutElement
import ksl.app.animation.layout.ElementAppearance
import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.layout.MemberKind
import ksl.app.animation.layout.MemberRef
import ksl.app.animation.replay.GuidedPathGeometry
import ksl.app.animation.replay.ReplayModel
import ksl.app.animation.replay.WorldPoint
import ksl.app.animation.style.RgbaColor
import ksl.app.animation.style.VisualStyle
import kotlin.math.sqrt

/**
 * The drawing decisions for vehicles: guide paths with their zones and closures, and guided transporters
 * coloured by what they are doing, carrying their loads. Kept apart from [SceneBuilder] because it is a
 * self-contained concern, and shared with the browser build like the rest of the scene.
 *
 * The rules a viewer relies on:
 *  - a link is a line between its two intersections; a one-way link carries an arrow at its midpoint, a
 *    two-way link none, and a spur is drawn lighter, so the features that shape congestion are visible;
 *  - a closed zone is shaded in the path's closure colour, faint while the closure is still draining
 *    (RESERVED) and solid once it holds (HELD), so a cart stopped by space that looks empty has a reason
 *    on screen;
 *  - a transporter is coloured loaded, blocked or halted from its layout entry, and when that entry gives no
 *    colour for the stillness it is in, a ring says so instead: red for blocked, grey for halted. The two
 *    stillnesses mean opposite things about a design and must not look alike;
 *  - a load is drawn on the cart carrying it, with a count when more than one is aboard (decision D2);
 *  - an assigned fleet vehicle has a faint line to where its task sends it next: the pickup until its load
 *    is aboard, then the drop-off. An assignment has no position of its own, and without the line nothing
 *    on screen says why that vehicle, rather than a nearer one, is heading where it is (AGV decision 4).
 */
class VehicleSceneParts(
    private val model: ReplayModel,
    private val style: VisualStyle,
    private val presentation: LayoutPresentation = LayoutPresentation(),
) {
    private val vehicles = model.vehicles

    private fun lookOf(kind: MemberKind, name: String): ElementAppearance? = presentation.appearanceOf(MemberRef(kind, name))

    private fun pathStyle(key: String): GuidedPathLayoutElement =
        model.layout?.guidedPaths?.firstOrNull { it.spaceName == key } ?: GuidedPathLayoutElement(key)

    private fun transporterStyle(name: String): GuidedTransporterLayoutElement? =
        model.layout?.guidedTransporters?.firstOrNull { it.name == name }

    /** The guide paths: links, zone ticks, direction arrows, intersections, and (when not static) closures. */
    fun guidePathCommands(t: Double, static: Boolean): List<DrawCmd> = guidePathParts(t, static).flatMap { it.second }

    /** The guide paths' drawing, each with the name of the guide path it draws. */
    internal fun guidePathParts(t: Double, static: Boolean): List<Pair<String, List<DrawCmd>>> =
        vehicles.guidePaths.keys.map { key -> key to guidePathCommands(key, t, static) }

    private fun guidePathCommands(key: String, t: Double, static: Boolean): List<DrawCmd> {
        val cmds = ArrayList<DrawCmd>()
        val geom = vehicles.guidePaths.getValue(key)
        run {
            val s = pathStyle(key)
            val color = RgbaColor.parse(s.linkColor)
            val spurColor = color.fade(0.5)
            for (link in geom.definition.links) {
                val (a, b) = geom.linkEnds(link.name) ?: continue
                val c = if (link.spur) spurColor else color
                cmds.add(DrawCmd.Polyline(listOf(a.x to a.y, b.x to b.y), c, s.linkWidth))
                val n = link.numZones.coerceAtLeast(1)
                val length = dist(a, b)
                if (s.showZones && n > 1 && length > 0.0) {
                    // A short tick across the link at each interior zone boundary.
                    val half = length / n * ZONE_TICK_SHARE
                    val nx = -(b.y - a.y) / length
                    val ny = (b.x - a.x) / length
                    for (k in 1 until n) {
                        val p = lerp(a, b, k.toDouble() / n)
                        cmds.add(DrawCmd.Polyline(listOf((p.x - nx * half) to (p.y - ny * half), (p.x + nx * half) to (p.y + ny * half)), c))
                    }
                }
                if (!link.bidirectional && length > 0.0) {
                    val m = lerp(a, b, 0.5)
                    cmds.add(DrawCmd.ArrowHead(m.x, m.y, b.x - a.x, b.y - a.y, c))
                }
            }
            if (s.showIntersections) {
                for ((_, p) in geom.intersectionPoints) {
                    cmds.add(DrawCmd.Circle(p.x, p.y, Extent.px(s.linkWidth + 1.5), fill = RgbaColor.WHITE, stroke = color, strokeWidth = 1.0))
                }
            }
            if (!static) cmds.addAll(closureCommands(key, geom, s, t))
            s.label?.let { text ->
                geom.intersectionPoints.values.firstOrNull()?.let { p ->
                    cmds.add(DrawCmd.Text(p.x, p.y, text, LABEL, screenOffsetY = -10.0))
                }
            }
        }
        return cmds
    }

    private fun closureCommands(key: String, geom: GuidedPathGeometry, s: GuidedPathLayoutElement, t: Double): List<DrawCmd> {
        val closures = vehicles.closuresAt(key, t)
        if (closures.isEmpty()) return emptyList()
        val base = RgbaColor.parse(s.closureColor)
        val links = geom.definition.links.associateBy { it.name }
        val cmds = ArrayList<DrawCmd>()
        for (closure in closures) {
            val c = base.withAlpha(if (closure.state == "HELD") HELD_ALPHA else RESERVED_ALPHA)
            for (zone in closure.zoneNames) {
                val at = geom.intersectionPoint(zone)
                if (at != null) {
                    cmds.add(DrawCmd.Circle(at.x, at.y, Extent.px(s.linkWidth * 2.5 + 2.0), fill = c))
                    continue
                }
                val linkName = zone.substringBeforeLast(".Zone", "")
                val link = links[linkName] ?: continue
                val k = zone.substringAfterLast(".Zone").toIntOrNull() ?: continue
                val (a, b) = geom.linkEnds(linkName) ?: continue
                val n = link.numZones.coerceAtLeast(1)
                val p = lerp(a, b, (k - 1.0) / n)
                val q = lerp(a, b, k.toDouble() / n)
                cmds.add(DrawCmd.Polyline(listOf(p.x to p.y, q.x to q.y), c, s.linkWidth * 3.0 + 2.0))
            }
        }
        return cmds
    }

    /** The drawn size of transporter [name]: its layout entry's, else about as long as the zones it covers. */
    private fun transporterSize(name: String): Double {
        transporterStyle(name)?.let { return it.size }
        val zones = (vehicles.transporterDef(name)?.lengthInZones ?: 1).coerceAtLeast(1)
        val zoneLength = vehicles.transporterGuidePath(name)?.let { vehicles.guidePaths[it] }?.meanZoneLength()
        return zoneLength?.let { it * zones * 0.8 } ?: DEFAULT_TRANSPORTER_SIZE
    }

    /** Every guided transporter at [t] (at its first placement when [static]), with its state and its loads. */
    internal fun transporterItems(t: Double, static: Boolean): List<WorldItem> {
        val items = ArrayList<WorldItem>()
        for (name in vehicles.transporterNames.sorted()) {
            val at = if (static) vehicles.transporterPositionAt(name, Double.NEGATIVE_INFINITY) else vehicles.transporterPositionAt(name, t)
            val p = at ?: continue
            if (p.x.isNaN() || p.y.isNaN()) continue
            val s = transporterStyle(name) ?: GuidedTransporterLayoutElement(name)
            val size = transporterSize(name)
            val snap = if (static) null else vehicles.transporterStateAt(name, t)
            val loads = if (static) emptyList() else vehicles.loadsAboardAt(name, t)
            val blocked = snap?.state == "BLOCKED"
            val halted = snap?.halted == true
            val loaded = loads.isNotEmpty() || snap?.state == "MOVING_LOADED"
            val colorHex = when {
                halted -> s.haltedColor
                blocked -> s.blockedColor
                loaded -> s.loadedColor
                else -> null
            } ?: s.color
            val color = RgbaColor.parse(colorHex)
            if (!static && (vehicles.transporterDef(name)?.lengthInZones ?: 1) > 1) {
                val body = vehicles.transporterBodyAt(name, t)
                if (body.size >= 2) {
                    items.add(WorldItem.Flat(DrawCmd.Polyline(body.map { it.x to it.y }, color.fade(0.6), BODY_WIDTH), follows = "transporter/$name"))
                }
            }
            // A state with no colour of its own in the layout is shown by a mark instead.
            val marks = ArrayList<StateMark>()
            if (blocked && s.blockedColor == null) marks.add(StateMark(ObjectState.BLOCKED, BLOCKED_RING))
            if (halted && s.haltedColor == null) marks.add(StateMark(ObjectState.HALTED, HALTED_RING))
            val id = "transporter/$name"
            val heading = if (static) null else vehicles.transporterHeadingAt(name, t)
            val look = lookOf(MemberKind.GUIDED_TRANSPORTER, name)
            items.add(
                WorldItem.Placed(
                    PlacedObject(
                        id, ObjectKind.TRANSPORTER, p.x, p.y, p.z, heading = heading, moving = !static && vehicles.transporterMovingAt(name, t),
                        width = size, height = look?.height ?: size, shape = s.shape, color = color, imageRef = s.imageRef,
                        asset = look?.asset,
                        state = when {
                            snap == null -> null
                            halted -> ObjectState.HALTED
                            blocked -> ObjectState.BLOCKED
                            loaded -> ObjectState.LOADED
                            else -> ObjectState.IDLE
                        },
                        marks = marks
                    )
                )
            )
            if (loads.isNotEmpty()) items.add(WorldItem.Placed(loadOn(loads, p, size, id).copy(heading = heading)))
            s.label?.let { items.add(WorldItem.Flat(DrawCmd.Text(p.x, p.y, it, LABEL, anchor = TextAnchor.MIDDLE, screenOffsetY = -12.0), follows = id)) }
        }
        return items
    }

    /** A faint line from every assigned vehicle to its task's next stop. */
    fun assignmentCommands(t: Double): List<DrawCmd> {
        val cmds = ArrayList<DrawCmd>()
        for (body in vehicles.assignedVehicles) {
            val a = vehicles.assignmentAt(body, t) ?: continue
            val from = vehicles.transporterPositionAt(body, t) ?: model.spatialElementPositionAt(body, t) ?: continue
            val carrying = a.loadEntityId?.let { vehicles.vehicleCarryingAt(it, t) == body } ?: vehicles.loadsAboardAt(body, t).isNotEmpty()
            val to = (if (carrying) a.destinationPoint else a.originPoint) ?: continue
            if (from.x.isNaN() || from.y.isNaN() || (from.x == to.x && from.y == to.y)) continue
            cmds.add(DrawCmd.Polyline(listOf(from.x to from.y, to.x to to.y), ASSIGNMENT, 1.0))
            cmds.add(DrawCmd.Circle(to.x, to.y, Extent.px(5.0), stroke = ASSIGNMENT, strokeWidth = 1.0))
        }
        return cmds
    }

    /** The loads aboard vehicle [vehicle]: the first load's type, seated on it, and how many there are. */
    internal fun loadOn(loads: List<Long>, p: WorldPoint, vehicleSize: Double, vehicle: String): PlacedObject {
        val key = model.entityTypeOf(loads.first()) ?: DEFAULT_LOAD_TYPE
        val look = lookOf(MemberKind.OBJECT_CLASS, key)
        return PlacedObject(
            "entity/${loads.first()}", ObjectKind.LOAD, p.x, p.y, width = vehicleSize * 0.5, height = look?.height ?: (vehicleSize * 0.5),
            shape = style.objectShape(key), color = style.objectColor(key), imageRef = style.objectImageRef(key),
            asset = look?.asset, count = loads.size, parent = vehicle
        )
    }

    /**
     * The mark on a free-path fleet vehicle whose fleet has taken it out of work (failed, flat, under tow, out of
     * service) or is charging it. A free-path vehicle is drawn as a mover, and a broken-down mover otherwise
     * looks exactly like a parked one.
     */
    internal fun fleetStateMark(name: String, t: Double): StateMark? =
        when (vehicles.fleetStateAt(name, t)?.state ?: return null) {
            "CHARGING" -> StateMark(ObjectState.CHARGING, CHARGING_RING)
            // stopped by a modeler's movement gate until resumed: the ring a halted transporter gets
            "HALTED" -> StateMark(ObjectState.HALTED, HALTED_RING)
            "FAILED", "OUT_OF_CHARGE", "UNDER_TOW", "OUT_OF_SERVICE" -> StateMark(ObjectState.OUT_OF_SERVICE, HALTED_RING)
            else -> null
        }

    private fun dist(a: WorldPoint, b: WorldPoint): Double = sqrt((b.x - a.x) * (b.x - a.x) + (b.y - a.y) * (b.y - a.y))

    private fun lerp(a: WorldPoint, b: WorldPoint, f: Double) =
        WorldPoint(a.x + f * (b.x - a.x), a.y + f * (b.y - a.y), a.z + f * (b.z - a.z))

    companion object {
        private const val DEFAULT_LOAD_TYPE = "QObject"
        private const val DEFAULT_TRANSPORTER_SIZE = 14.0
        private const val ZONE_TICK_SHARE = 0.18
        private const val BODY_WIDTH = 5.0
        private const val HELD_ALPHA = 0xaa
        private const val RESERVED_ALPHA = 0x44
        private val LABEL = RgbaColor(0x33, 0x33, 0x33)
        private val BLOCKED_RING = RgbaColor(0xd6, 0x27, 0x28)
        private val HALTED_RING = RgbaColor(0x7f, 0x7f, 0x7f)
        private val CHARGING_RING = RgbaColor(0xff, 0x7f, 0x0e)
        private val ASSIGNMENT = RgbaColor(0x15, 0x6e, 0xc8, 0x88)
    }
}
