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

import ksl.app.animation.geom.BoundingBox
import ksl.app.animation.style.RgbaColor
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The isometric view's projection: the floor seen from above one corner, at the 2:1 angle of isometric drawing.
 *
 * A world point (x, y) on the floor at height z goes to (u, v), with u = (x - y) times [C] and v = (x + y) times [S]
 * minus z times [Z]. The world's y grows down the page, so the corner nearest the viewer is the one where x and y
 * are both largest, and what is nearer is lower on the screen. The projection keeps lengths of one world unit along
 * the floor's diagonals and is uniform in scale, so the projected coordinates are drawn by the same view transform,
 * pan and zoom as the plan's.
 */
object IsoProjection {
    /** How far one unit along the floor's x axis moves a point across the screen. */
    val C: Double = sqrt(0.5)

    /** How far one unit along the floor's x or y axis moves a point down the screen: half of [C]. */
    val S: Double = sqrt(0.5) / 2.0

    /** How far one unit of height moves a point up the screen. */
    val Z: Double = sqrt(3.0) / 2.0

    /** The projected u of the world point ([x], [y]) at any height. */
    fun u(x: Double, y: Double): Double = (x - y) * C

    /** The projected v of the world point ([x], [y], [z]). */
    fun v(x: Double, y: Double, z: Double = 0.0): Double = (x + y) * S - z * Z

    /** The world point ([x], [y], [z]) projected. */
    fun project(x: Double, y: Double, z: Double = 0.0): Pair<Double, Double> = u(x, y) to v(x, y, z)

    /** The floor point that projects to ([u], [v]): the inverse of [project] at height zero. */
    fun floorPoint(u: Double, v: Double): Pair<Double, Double> {
        val d = u / C
        val s = v / S
        return (s + d) / 2.0 to (s - d) / 2.0
    }

    /** The screen direction, in radians, of a floor heading [h] (radians from x toward y). */
    fun heading(h: Double): Double {
        val dx = cos(h)
        val dy = sin(h)
        return atan2((dx + dy) * S, (dx - dy) * C)
    }

    /** The box round [box] on the floor, with everything up to [top] high above it, once projected. */
    fun bounds(box: BoundingBox, top: Double): BoundingBox {
        val corners = listOf(box.minX to box.minY, box.maxX to box.minY, box.maxX to box.maxY, box.minX to box.maxY)
        val us = corners.map { u(it.first, it.second) }
        val vs = corners.flatMap { listOf(v(it.first, it.second, 0.0), v(it.first, it.second, top)) }
        return BoundingBox(us.min(), vs.min(), us.max(), vs.max())
    }
}

/**
 * The isometric view: placed objects stood up on a projected floor, drawn back to front.
 *
 * A resource unit is a raised block, its height the one its appearance states or else its size, its top in its own
 * colour and its two near sides darker, with a shadow on the floor; an image on the unit lies on its top. What
 * moves or waits (entities, queue and storage members, agents, movers, transporters) stands upright as its glyph,
 * a triangle turned to the way it faces as seen from this angle, with a shadow at its feet; what a unit holds stands
 * on the unit, and what a vehicle carries rides on it. Stations, locations, belt cells and storages lie on the floor.
 * Everything else in the world, the background, spaces, paths and outlines, is projected flat onto the floor.
 */
internal class IsometricProjector(private val plan: PlanProjector) {

    /** One object's upright drawing, with the depth it is sorted by: the nearer, the later. */
    class Piece(val depth: Double, val order: Int, val commands: List<DrawCmd>)

    /** What projecting one frame's placed objects gives: floor drawing, upright pieces, and captions over them. */
    class Placed(val floor: List<DrawCmd>, val pieces: List<Piece>, val captions: List<DrawCmd>)

    /** The objects of the whole frame by id, so a held object can find what holds it, whichever layer it is in. */
    private var byId: Map<String, PlacedObject> = emptyMap()
    private val glyphCentre = HashMap<String, Pair<Double, Double>>()
    private var order = 0

    /** Begins a frame whose placed objects are [all]. */
    fun begin(all: List<PlacedObject>) {
        byId = all.associateBy { it.id }
        glyphCentre.clear()
        order = 0
    }

    /** [objects], in the order they were placed, projected; their pieces are sorted by the caller with the frame's others. */
    fun place(objects: List<PlacedObject>): Placed {
        val floor = ArrayList<DrawCmd>()
        val pieces = ArrayList<Piece>()
        val captions = ArrayList<DrawCmd>()
        for (o in objects) {
            when (o.kind) {
                ObjectKind.STATION, ObjectKind.LOCATION, ObjectKind.CONVEYOR_CELL, ObjectKind.STORAGE ->
                    for (c in plan.project(listOf(WorldItem.Placed(o)))) {
                        if (c is DrawCmd.Text) captions.add(flat(c)) else floor.add(flat(c))
                    }
                ObjectKind.RESOURCE_UNIT -> block(o, floor, pieces)
                else -> upright(o, floor, pieces)
            }
        }
        return Placed(floor, pieces, captions)
    }

    /** A resource unit as a block standing on its footprint, with its shadow on the floor. */
    private fun block(o: PlacedObject, floor: MutableList<DrawCmd>, pieces: MutableList<Piece>) {
        val h = o.height.takeIf { it > 0.0 && it.isFinite() } ?: o.width
        val half = o.width / 2
        val turn = o.heading ?: 0.0
        val c = cos(turn)
        val s = sin(turn)
        // The footprint's corners clockwise on screen: top-left, top-right, bottom-right, bottom-left, turned.
        val corners = listOf(-half to -half, half to -half, half to half, -half to half).map { (dx, dy) ->
            (o.x + dx * c - dy * s) to (o.y + dx * s + dy * c)
        }
        floor.add(DrawCmd.Polyline(corners.map { (x, y) -> IsoProjection.project(x + h * SHADOW_SHARE, y - h * SHADOW_SHARE) }, SHADOW, closed = true, fill = SHADOW))
        val cmds = ArrayList<DrawCmd>()
        for (i in corners.indices) {
            val a = corners[i]
            val b = corners[(i + 1) % corners.size]
            // An outward normal of a clockwise edge (y down) is (dy, -dx); a side is seen when it faces the viewer's corner.
            val nx = b.second - a.second
            val ny = -(b.first - a.first)
            if (nx + ny <= 1e-12) continue
            val shade = if (nx > ny) SIDE_EAST else SIDE_SOUTH
            val face = listOf(
                IsoProjection.project(a.first, a.second, 0.0), IsoProjection.project(b.first, b.second, 0.0),
                IsoProjection.project(b.first, b.second, h), IsoProjection.project(a.first, a.second, h),
            )
            cmds.add(DrawCmd.Polyline(face, EDGE, closed = true, fill = darker(o.color, shade)))
        }
        val top = corners.map { (x, y) -> IsoProjection.project(x, y, h) }
        val image = o.imageRef
        if (image != null) {
            val (ax, ay) = top[0]
            cmds.add(
                DrawCmd.Image(
                    ax, ay, Extent.world(o.width), Extent.world(o.width), image, fallbackFill = o.color,
                    skew = Skew(IsoProjection.C * c - IsoProjection.C * s, IsoProjection.S * c + IsoProjection.S * s,
                        -IsoProjection.C * s - IsoProjection.C * c, -IsoProjection.S * s + IsoProjection.S * c)
                )
            )
            cmds.add(DrawCmd.Polyline(top, EDGE, closed = true))
        } else {
            cmds.add(DrawCmd.Polyline(top, EDGE, closed = true, fill = o.color))
        }
        pieces.add(Piece(o.x + o.y, order++, cmds))
        glyphCentre[o.id] = IsoProjection.project(o.x, o.y, h)
    }

    /** An object standing upright as its glyph: on the floor, on the unit that holds it, or riding the vehicle that carries it. */
    private fun upright(o: PlacedObject, floor: MutableList<DrawCmd>, pieces: MutableList<Piece>) {
        val holder = o.parent?.let { byId[it] }
        val (cx, cy) = when {
            // What a unit holds stands on its top.
            holder != null && holder.kind == ObjectKind.RESOURCE_UNIT -> {
                val top = holder.height.takeIf { it > 0.0 && it.isFinite() } ?: holder.width
                val (u, v) = IsoProjection.project(o.x, o.y, top)
                u to v - o.width / 2
            }
            // What a vehicle carries rides where the vehicle is drawn.
            holder != null && (holder.kind == ObjectKind.MOVER || holder.kind == ObjectKind.TRANSPORTER) ->
                glyphCentre[holder.id] ?: IsoProjection.project(o.x, o.y, o.z).let { (u, v) -> u to v - holder.width / 2 }
            else -> {
                if (o.z == 0.0) floor.add(shadowAt(o.x, o.y, o.width * GLYPH_SHADOW_SHARE))
                val (u, v) = IsoProjection.project(o.x, o.y, o.z)
                u to v - o.width / 2
            }
        }
        glyphCentre[o.id] = cx to cy
        val seen = o.copy(x = cx, y = cy, heading = o.heading?.let { IsoProjection.heading(it) })
        val depth = if (holder != null) holder.x + holder.y else o.x + o.y
        pieces.add(Piece(depth, order++, plan.project(listOf(WorldItem.Placed(seen)))))
    }

    /** A soft round shadow of [radius] on the floor at ([x], [y]). */
    private fun shadowAt(x: Double, y: Double, radius: Double): DrawCmd =
        DrawCmd.Polyline(ellipse(x, y, radius, 0.0), SHADOW, closed = true, fill = SHADOW)

    /** The points of a circle of [radius] about ([x], [y]) on the floor at height [z], projected. */
    private fun ellipse(x: Double, y: Double, radius: Double, z: Double): List<Pair<Double, Double>> =
        (0 until ELLIPSE_POINTS).map { i ->
            val a = 2 * PI * i / ELLIPSE_POINTS
            IsoProjection.project(x + radius * cos(a), y + radius * sin(a), z)
        }

    /** [pieces] in drawing order: the farthest first, and in the order they were placed where they are as far. */
    fun sorted(pieces: List<Piece>): List<DrawCmd> =
        pieces.sortedWith(compareBy<Piece> { it.depth }.thenBy { it.order }).flatMap { it.commands }

    /**
     * [cmd], drawn on the floor in plan, lying on the floor at height [z] once projected: lines and outlines through
     * their points, a world-sized rectangle or circle as the shape it becomes, an image skewed onto the floor, and a
     * mark of a fixed size on screen, or text, at its projected anchor.
     */
    fun flat(cmd: DrawCmd, z: Double = 0.0, textOnFloor: Boolean = false): DrawCmd {
        fun p(x: Double, y: Double) = IsoProjection.project(x, y, z)
        return when (cmd) {
            is DrawCmd.Polyline -> cmd.copy(points = cmd.points.map { (x, y) -> p(x, y) })
            is DrawCmd.Circle -> {
                val r = cmd.radius
                if (r is Extent.World) {
                    DrawCmd.Polyline(ellipse(cmd.cx, cmd.cy, r.value, z), cmd.stroke ?: cmd.fill ?: RgbaColor.BLACK,
                        width = if (cmd.stroke != null) cmd.strokeWidth else 0.0, closed = true, fill = cmd.fill)
                } else p(cmd.cx, cmd.cy).let { (u, v) -> cmd.copy(cx = u, cy = v) }
            }
            is DrawCmd.Rect -> {
                val w = cmd.width
                val h = cmd.height
                if (w is Extent.World && h is Extent.World) {
                    DrawCmd.Polyline(rectCorners(cmd.x, cmd.y, w.value, h.value, cmd.centered, cmd.rotation).map { (x, y) -> p(x, y) },
                        cmd.stroke ?: cmd.fill ?: RgbaColor.BLACK, width = if (cmd.stroke != null) cmd.strokeWidth else 0.0,
                        closed = true, fill = cmd.fill)
                } else p(cmd.x, cmd.y).let { (u, v) -> cmd.copy(x = u, y = v) }
            }
            is DrawCmd.Glyph -> p(cmd.cx, cmd.cy).let { (u, v) -> cmd.copy(cx = u, cy = v) }
            is DrawCmd.Text -> p(cmd.x, cmd.y).let { (u, v) -> cmd.copy(x = u, y = v, skew = if (textOnFloor) FLOOR else null) }
            is DrawCmd.Image -> {
                val w = cmd.width
                val h = cmd.height
                if (w is Extent.World && h is Extent.World) {
                    val c = cos(cmd.rotation)
                    val s = sin(cmd.rotation)
                    // The turned top-left corner, and the floor's map composed with the turn.
                    val mx = cmd.x + w.value / 2
                    val my = cmd.y + h.value / 2
                    val (u, v) = p(mx + (-w.value / 2) * c - (-h.value / 2) * s, my + (-w.value / 2) * s + (-h.value / 2) * c)
                    val C = IsoProjection.C
                    val S = IsoProjection.S
                    cmd.copy(x = u, y = v, rotation = 0.0, skew = Skew(C * c - C * s, S * c + S * s, -C * s - C * c, -S * s + S * c))
                } else p(cmd.x, cmd.y).let { (u, v) -> cmd.copy(x = u, y = v) }
            }
            is DrawCmd.ArrowHead -> p(cmd.x, cmd.y).let { (u, v) ->
                cmd.copy(x = u, y = v, dx = (cmd.dx - cmd.dy) * IsoProjection.C, dy = (cmd.dx + cmd.dy) * IsoProjection.S)
            }
            is DrawCmd.Ring -> p(cmd.cx, cmd.cy).let { (u, v) -> cmd.copy(cx = u, cy = v) }
        }
    }

    private fun rectCorners(x: Double, y: Double, w: Double, h: Double, centered: Boolean, rotation: Double): List<Pair<Double, Double>> {
        val mx = if (centered) x else x + w / 2
        val my = if (centered) y else y + h / 2
        val c = cos(rotation)
        val s = sin(rotation)
        return listOf(-w / 2 to -h / 2, w / 2 to -h / 2, w / 2 to h / 2, -w / 2 to h / 2).map { (dx, dy) ->
            (mx + dx * c - dy * s) to (my + dx * s + dy * c)
        }
    }

    private fun darker(color: RgbaColor, share: Double): RgbaColor =
        RgbaColor((color.r * share).toInt(), (color.g * share).toInt(), (color.b * share).toInt(), color.a)

    companion object {
        /** The floor's map of a line of text: along its baseline goes the floor's x, down its height the floor's y. */
        val FLOOR = Skew(IsoProjection.C, IsoProjection.S, -IsoProjection.C, IsoProjection.S)

        private val SHADOW = RgbaColor(0, 0, 0, 40)
        private val EDGE = RgbaColor(0x33, 0x33, 0x33)

        /** How much darker a block's side facing +x, and one facing +y, is drawn than its top. */
        private const val SIDE_EAST = 0.75
        private const val SIDE_SOUTH = 0.6

        /** How far a block's shadow falls, as a share of its height. */
        private const val SHADOW_SHARE = 0.5

        /** A glyph's shadow's radius, as a share of the glyph's size. */
        private const val GLYPH_SHADOW_SHARE = 0.4

        private const val ELLIPSE_POINTS = 20
    }
}
