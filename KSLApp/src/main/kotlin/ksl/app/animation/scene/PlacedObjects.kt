/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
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
 *     along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package ksl.app.animation.scene

import ksl.animation.ElementKind
import ksl.app.animation.layout.LayoutShape
import ksl.app.animation.layout.MemberKind
import ksl.app.animation.layout.MemberRef
import ksl.app.animation.style.RgbaColor
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** What a placed object is: the thing in the model it stands for. */
enum class ObjectKind {
    /** An entity moving or resting in free space. */
    ENTITY,

    /** A station-network object at its station or in transit between stations. */
    NETWORK_ENTITY,

    /** A member of a queue, in its place in the line. */
    QUEUE_MEMBER,

    /** A member of a storage. */
    STORAGE_MEMBER,

    /** An entity held by something else: in a resource's unit, or carried on a mover. */
    OCCUPANT,

    /** The loads aboard a fleet vehicle, shown as the first load and how many there are. */
    LOAD,

    /** An agent. */
    AGENT,

    /** One unit of a resource's capacity. */
    RESOURCE_UNIT,

    /** A network station's marker. */
    STATION,

    /** A spatial location's marker. */
    LOCATION,

    /** A storage's region on the floor. */
    STORAGE,

    /** A movable resource or free-path vehicle. */
    MOVER,

    /** A guided transporter. */
    TRANSPORTER,

    /** One cell of a conveyor. */
    CONVEYOR_CELL,
}

/** The state of a placed object, as the replay knows it at the frame's time. */
enum class ObjectState {
    IDLE, BUSY, FAILED, INACTIVE, BLOCKED, HALTED, CARRYING, LOADED, CHARGING, OUT_OF_SERVICE, OCCUPIED, EMPTY
}

/**
 * A state shown on an object by a mark of its own, in [color], rather than by the object's colour: a blocked
 * entity, a mover that is carrying, a fleet vehicle out of service. The plan view draws it as a ring.
 */
data class StateMark(val state: ObjectState, val color: RgbaColor)

/**
 * A thing in the world at one moment of the replay, before it is drawn: where it is, how large, what it looks
 * like and what state it is in. The scene's world layers are built as placed objects and then projected into
 * draw commands, so another projection (or another renderer) can draw the same objects its own way.
 *
 * Plain data, stable across frames by [id] and [parent], so a renderer that keeps its objects can update them
 * rather than rebuild them. An entity can be drawn in two places at once (holding one resource while it waits in
 * another's queue), so it is the id together with the parent that is unique within a frame.
 *
 * @property id the same from frame to frame: `entity/<id>` for an entity wherever it is drawn, `agent/<name>`,
 *   `mover/<name>`, `transporter/<name>`, `resource/<name>/<unit>`, `station/<name>`, `location/<name>`,
 *   `storage/<name>`, `conveyor/<name>/<cell>`, `queue/<name>/<place>` for a queue member the trace does not
 *   identify, and `mover/<name>/carried` for what a mover carries when the trace does not say which entity
 * @property kind what the object stands for
 * @property x the object's centre on the floor, in world units
 * @property y the object's centre on the floor, in world units
 * @property z its height above the floor, in world units
 * @property heading the direction it faces on the floor, in radians from the world's x axis toward its y axis
 *   (clockwise on screen, since y grows down), or null when it has none: the way it last moved, so a thing at
 *   rest keeps the heading it arrived with; a queue's members face its head; a belt's cells lie along the belt;
 *   a resource's units, a station and a storage face the way the layout's appearance turns them, and a mover
 *   faces that way until it first moves
 * @property moving whether it is moving at this time, rather than resting with the heading it last moved with
 * @property width its size on the floor along x, in world units; zero for a marker drawn at a fixed screen size
 * @property depth its size on the floor along y, in world units
 * @property height its size above the floor: the height the layout's appearance states for it (or for its
 *   object class), else derived from its size
 * @property shape the glyph it is drawn as; null for a plain dot, or for a kind with a form of its own
 * @property color its colour, state and process colouring already applied
 * @property imageRef an image to draw in place of the shape
 * @property asset the name of the 3D model the layout's appearance gives it (for a resource unit, the one for its
 *   state), carried through uninterpreted by the plan view
 * @property state its state, or null when it has none or the frame is static
 * @property marks states shown by a mark of their own, in drawing order
 * @property caption text that belongs to the object, such as a storage's name and count
 * @property level how full it is, from 0 to 1, when it is shown as a gauge rather than by its members
 * @property count how many it stands for or holds: the loads aboard a vehicle, the members of a storage
 * @property parent what it is in or on, or null: the id of a placed object (a resource unit, a mover, a
 *   transporter, a storage, a station), or the element whose parts are placed (`queue/<name>`,
 *   `resource/<name>`, `conveyor/<name>`)
 * @property objectClass the object class it is drawn as, for an entity drawn by its type, or null
 */
data class PlacedObject(
    val id: String,
    val kind: ObjectKind,
    val x: Double,
    val y: Double,
    val z: Double = 0.0,
    val heading: Double? = null,
    val moving: Boolean = false,
    val width: Double,
    val depth: Double = width,
    val height: Double = width,
    val shape: LayoutShape? = null,
    val color: RgbaColor,
    val imageRef: String? = null,
    val asset: String? = null,
    val state: ObjectState? = null,
    val marks: List<StateMark> = emptyList(),
    val caption: String? = null,
    val level: Double? = null,
    val count: Int = 1,
    val parent: String? = null,
    val objectClass: String? = null,
)

/**
 * A label as drawn: the [text] command, the element it belongs to ([kind] and [name]), and whether it shows the
 * element's value (a queue's count, a resource's busy units) rather than its name.
 */
internal data class ElementLabelText(val kind: ElementKind, val name: String, val isValue: Boolean, val text: DrawCmd.Text)

/**
 * A response display as drawn (a bar, plot, histogram, summary or value): the response it shows, which kind of
 * display it is, and its [commands].
 */
internal data class ResponseDisplayCommands(val responseName: String, val kind: MemberKind, val commands: List<DrawCmd>)

/**
 * One item of a world layer: a placed object, or flat geometry on the floor drawn as it is. A flat item names the
 * layout thing it belongs to ([WorldItem.Flat.owner]) and, when it is part of a placed object (a vehicle's body, a label that
 * rides on it), that object's id ([WorldItem.Flat.follows]), so it is shown and hidden with what it belongs to.
 */
internal sealed interface WorldItem {
    data class Placed(val obj: PlacedObject) : WorldItem
    data class Flat(val cmd: DrawCmd, val owner: MemberRef? = null, val follows: String? = null) : WorldItem
}

/**
 * The plan view: placed objects seen from above, drawn as they always have been. Flat items pass through.
 *
 * @param options the scene options that decide what an object shows, such as an agent's heading
 */
internal class PlanProjector(private val options: SceneOptions) {

    fun project(items: List<WorldItem>): List<DrawCmd> {
        val cmds = ArrayList<DrawCmd>(items.size)
        // A mover's state marks other than carrying are drawn over what it carries, so they wait for its last part.
        var held: PlacedObject? = null
        for (item in items) {
            val h = held
            if (h != null && (item !is WorldItem.Placed || item.obj.parent != h.id)) {
                marks(h, cmds, h.marks.filter { it.state != ObjectState.CARRYING })
                held = null
            }
            when (item) {
                is WorldItem.Flat -> cmds.add(item.cmd)
                is WorldItem.Placed -> {
                    draw(item.obj, cmds)
                    if (item.obj.kind == ObjectKind.MOVER && item.obj.marks.any { it.state != ObjectState.CARRYING }) held = item.obj
                }
            }
        }
        held?.let { h -> marks(h, cmds, h.marks.filter { it.state != ObjectState.CARRYING }) }
        return cmds
    }

    private fun draw(o: PlacedObject, cmds: MutableList<DrawCmd>) {
        when (o.kind) {
            ObjectKind.STATION -> cmds.add(DrawCmd.Circle(o.x, o.y, MARKER_RADIUS, fill = o.color))
            ObjectKind.LOCATION ->
                cmds.add(DrawCmd.Rect(o.x, o.y, LOCATION_SIDE, LOCATION_SIDE, stroke = o.color, strokeWidth = 1.5, centered = true))
            ObjectKind.RESOURCE_UNIT -> {
                // Turned about its middle with its resource.
                val half = o.width / 2
                val side = Extent.world(o.width, minPx = 6.0)
                val turn = o.heading ?: 0.0
                cmds.add(
                    if (o.imageRef != null) DrawCmd.Image(o.x - half, o.y - half, side, side, o.imageRef, fallbackFill = o.color, rotation = turn)
                    else DrawCmd.Rect(o.x - half, o.y - half, side, side, fill = o.color, stroke = RgbaColor.BLACK, rotation = turn)
                )
            }
            ObjectKind.CONVEYOR_CELL -> {
                // Centred and turned square to the belt, so a cell on a slanting belt lies along it.
                val side = Extent.world(o.width, minPx = 3.0)
                val turn = o.heading ?: 0.0
                cmds.add(
                    if (o.state == ObjectState.OCCUPIED) DrawCmd.Rect(o.x, o.y, side, side, fill = o.color, centered = true, rotation = turn)
                    else DrawCmd.Rect(o.x, o.y, side, side, stroke = o.color, centered = true, rotation = turn)
                )
            }
            ObjectKind.STORAGE -> {
                val turn = o.heading
                if (turn != null) {
                    storageTurned(o, turn, cmds)
                    return
                }
                val left = o.x - o.width / 2
                val top = o.y - o.depth / 2
                cmds.add(
                    DrawCmd.Rect(
                        left, top, Extent.world(o.width, minPx = 12.0), Extent.world(o.depth, minPx = 10.0),
                        fill = o.color, stroke = STORAGE_BORDER
                    )
                )
                o.caption?.let { cmds.add(DrawCmd.Text(left, top, it, RgbaColor.DARK_GRAY, screenOffsetY = -6.0)) }
                o.level?.let {
                    cmds.add(DrawCmd.Rect(left, top, Extent.world(o.width * it), Extent.world(o.depth * 0.35), fill = GAUGE))
                }
            }
            ObjectKind.QUEUE_MEMBER, ObjectKind.STORAGE_MEMBER -> {
                val shape = o.shape
                if (shape != null) cmds.add(glyph(o, shape, 3.0))
                else cmds.add(DrawCmd.Circle(o.x, o.y, Extent.world(o.width / 2, minPx = if (o.kind == ObjectKind.QUEUE_MEMBER) 1.5 else 2.0), fill = o.color))
            }
            ObjectKind.LOAD -> {
                // Seated on a white disc: a load's class colour is often the vehicle's own, and would vanish into it.
                cmds.add(DrawCmd.Circle(o.x, o.y, Extent.world(o.width * LOAD_DISC_SHARE, minPx = 2.5), fill = RgbaColor.WHITE))
                cmds.add(glyph(o, o.shape ?: LayoutShape.CIRCLE, 3.0))
                if (o.count > 1) {
                    cmds.add(DrawCmd.Text(o.x, o.y, o.count.toString(), LOAD_COUNT, bold = true, screenOffsetX = 7.0, screenOffsetY = -6.0))
                }
            }
            ObjectKind.AGENT -> {
                cmds.add(glyph(o, o.shape ?: LayoutShape.CIRCLE, 3.0))
                val h = o.heading
                if (h != null && o.moving && options.showHeadings) {
                    cmds.add(
                        DrawCmd.Polyline(
                            listOf(o.x to o.y, (o.x + cos(h) * o.width) to (o.y + sin(h) * o.width)),
                            RgbaColor.BLACK, width = 1.5
                        )
                    )
                }
            }
            ObjectKind.TRANSPORTER -> {
                cmds.add(glyph(o, o.shape ?: LayoutShape.CIRCLE, 4.0))
                marks(o, cmds, o.marks)
            }
            ObjectKind.MOVER -> {
                cmds.add(glyph(o, o.shape ?: LayoutShape.CIRCLE, 3.0))
                marks(o, cmds, o.marks.filter { it.state == ObjectState.CARRYING })
            }
            else -> { // ENTITY, NETWORK_ENTITY, OCCUPANT: a glyph and its marks
                cmds.add(glyph(o, o.shape ?: LayoutShape.CIRCLE, 3.0))
                marks(o, cmds, o.marks)
            }
        }
    }

    /**
     * A storage turned [turn] radians about its middle: its box and its gauge turn with it, and its caption, which
     * stays upright, sits at the box's turned top-left corner.
     */
    private fun storageTurned(o: PlacedObject, turn: Double, cmds: MutableList<DrawCmd>) {
        val c = cos(turn)
        val s = sin(turn)
        fun at(dx: Double, dy: Double) = (o.x + dx * c - dy * s) to (o.y + dx * s + dy * c)
        cmds.add(
            DrawCmd.Rect(
                o.x, o.y, Extent.world(o.width, minPx = 12.0), Extent.world(o.depth, minPx = 10.0),
                fill = o.color, stroke = STORAGE_BORDER, centered = true, rotation = turn
            )
        )
        val (cornerX, cornerY) = at(-o.width / 2, -o.depth / 2)
        o.caption?.let { cmds.add(DrawCmd.Text(cornerX, cornerY, it, RgbaColor.DARK_GRAY, screenOffsetY = -6.0)) }
        o.level?.let {
            val (gx, gy) = at(-o.width / 2 + o.width * it / 2, -o.depth / 2 + o.depth * 0.35 / 2)
            cmds.add(DrawCmd.Rect(gx, gy, Extent.world(o.width * it), Extent.world(o.depth * 0.35), fill = GAUGE, centered = true, rotation = turn))
        }
    }

    private fun glyph(o: PlacedObject, shape: LayoutShape, minPx: Double): DrawCmd =
        DrawCmd.Glyph(o.x, o.y, Extent.world(o.width, minPx = minPx), shape, o.color, o.imageRef, rotation = facing(o, shape))

    /**
     * How far to turn [o]'s glyph so it points where it faces. Only a triangle shows a facing; it points up the
     * page unturned, a heading of minus a quarter turn. Other shapes, and images, are drawn unturned.
     */
    private fun facing(o: PlacedObject, shape: LayoutShape): Double {
        val h = o.heading ?: return 0.0
        return if (shape == LayoutShape.TRIANGLE) h + PI / 2 else 0.0
    }

    /** Each of [marks] as a ring about the object, sized for its kind as the plan view always drew it. */
    private fun marks(o: PlacedObject, cmds: MutableList<DrawCmd>, marks: List<StateMark>) {
        for (m in marks) {
            val (share, minPx, stroke) = when {
                o.kind == ObjectKind.MOVER && m.state == ObjectState.CARRYING -> Triple(0.7, 5.6, 1.0)
                o.kind == ObjectKind.MOVER -> Triple(0.85, 6.5, 2.0)
                o.kind == ObjectKind.TRANSPORTER -> Triple(0.75, 6.0, 2.0)
                else -> Triple(0.75, 5.5, 2.0)
            }
            cmds.add(DrawCmd.Circle(o.x, o.y, Extent.world(o.width * share, minPx = minPx), stroke = m.color, strokeWidth = stroke))
        }
    }

    companion object {
        private val MARKER_RADIUS = Extent.px(4.0)
        private val LOCATION_SIDE = Extent.px(10.0)
        private val STORAGE_BORDER = RgbaColor(0xbb, 0xbb, 0xbb)
        private val GAUGE = RgbaColor(0x33, 0x66, 0xcc)
        private val LOAD_COUNT = RgbaColor(0x33, 0x33, 0x33)

        /** A load's disc, as a share of the load's own size: the disc spans 0.36 of the vehicle, the load 0.5. */
        private const val LOAD_DISC_SHARE = 0.72
    }
}
