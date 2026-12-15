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
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */


package ksl.service.capability.layout

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import ksl.app.animation.layout.AnchorRef
import ksl.app.animation.layout.ElementAppearance
import ksl.app.animation.layout.LayoutDocument
import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.layout.LayoutView
import ksl.app.animation.layout.ViewCorner
import ksl.app.animation.layout.ViewProjection
import ksl.app.animation.layout.MemberKind
import ksl.app.animation.layout.MemberRef
import ksl.app.animation.layout.TimeWindow
import ksl.app.animation.layout.WorldRect
import ksl.app.animation.layout.addToArea
import ksl.app.animation.layout.addToLayer
import ksl.app.animation.layout.areaChain
import ksl.app.animation.layout.memberRefs
import ksl.app.animation.layout.prunedTo
import ksl.app.animation.layout.putAppearance
import ksl.app.animation.layout.putArea
import ksl.app.animation.layout.putLayer
import ksl.app.animation.layout.putView
import ksl.app.animation.layout.removeArea
import ksl.app.animation.layout.removeLayer
import ksl.app.animation.layout.removeView
import ksl.app.animation.layout.takeOut
import ksl.app.animation.layout.validate
import ksl.app.animation.layout.AnimationLayout
import ksl.app.animation.layout.ClockDisplayElement
import ksl.animation.ElementKind
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.LayoutShape
import ksl.app.animation.layout.StorageStyle
import ksl.app.animation.layout.ResponseDisplay
import ksl.app.animation.layout.isPlaced
import ksl.app.animation.layout.labelFor
import ksl.app.animation.layout.positionOf
import ksl.app.animation.layout.responseDisplayOf
import ksl.app.animation.layout.withAgentStateColor
import ksl.app.animation.layout.withBackgroundText
import ksl.app.animation.layout.withBarStyle
import ksl.app.animation.layout.withClockReplacedAt
import ksl.app.animation.layout.withPlotStyle
import ksl.app.animation.layout.withCanvasSize
import ksl.app.animation.layout.withElementAdded
import ksl.app.animation.layout.withElementLabel
import ksl.app.animation.layout.withElementMoved
import ksl.app.animation.layout.withElementRemoved
import ksl.app.animation.layout.withFunctionalPath
import ksl.app.animation.layout.withGuidedTransporterColor
import ksl.app.animation.layout.withMovableResourceColor
import ksl.app.animation.layout.withHistogramStyle
import ksl.app.animation.layout.withObjectClass
import ksl.app.animation.layout.withProcessColor
import ksl.app.animation.layout.withQueueProperties
import ksl.app.animation.layout.withResourceShowValue
import ksl.app.animation.layout.withResourceSize
import ksl.app.animation.layout.withResponseDisplay
import ksl.app.animation.layout.withStorageMoved
import ksl.app.animation.layout.withStorageProperties
import ksl.app.animation.layout.withStorageRemoved

/** An edit that cannot be applied: the [index] of the operation in its list, and why. */
class LayoutEditException(val index: Int, message: String) : IllegalArgumentException("operation $index: $message")

/** A layout after a list of edits, and one line per edit saying what it changed. */
data class LayoutEditOutcome(val layout: AnimationLayout, val changes: List<String>)

/** A layout with its layers, areas and views after a list of edits, and one line per edit saying what it changed. */
data class LayoutDocumentEditOutcome(val document: LayoutDocument, val changes: List<String>)

/**
 * One change at a time to an animation layout, named the way a person asks for it: move this, retitle or hide
 * that label, restyle, resize or recolour something. Each operation is a JSON object whose `op` names it; the
 * other fields name the element and the new values, and a value left out keeps what the layout has. A list is
 * applied in order and as a whole: if one operation names an element the layout does not have, or a value it
 * cannot take, nothing is applied. So "fix only this" changes only this, and the list of changes is an account
 * of what was done. The operations are the layout editor's own functions. A field given as null clears it
 * where clearing means something (a plot's window, a label's text, a caption-less clock).
 *
 * The operations and their fields (kind is one of queue, resource, station, location, response, counter,
 * movable_resource, or storage where noted):
 * <pre>
 * move         kind, name, x, y                        (storage too)
 * add          kind, name, x, y                        a default-styled element
 * remove       kind, name                              (storage too)
 * label        kind, name, text, dx, dy, visible, valueDx, valueDy, valueVisible   (not response or counter)
 * queue        name, growthDegrees, spacing, maxShown
 * resource     name, size, showValue
 * storage      name, style, width, height, growthDegrees, spacing, maxShown, capacity, byType, label
 * display      name, display (value, bar, plot, summary, histogram), x, y, discrete
 * entityStyle  type, shape, color, size, image             (color needed for a type not yet styled)
 * stateColor   state, color
 * processColor process, color
 * bar          name, maxValue, color, width, height       a response already shown as a bar
 * plot         name, color, window, width, height         a response already shown as a plot
 * caption      text, x, y, fontSize, color                text drawn on the layout
 * clock        x, y, label, format, fontSize              the clock, added when there is none
 * mover        name, color                                a movable resource's colour
 * transporter  name, color                                a guided transporter's colour
 * route        from, to                                   a straight route between two placed places
 * canvas       width, height
 * title        title (empty removes it)
 * </pre>
 *
 * Applied to a whole layout document, the operations also change its layers, areas and views. A member is an
 * object with a kind (queue, resource, station, location, storage, conveyor, mover, guide_path, transporter,
 * entity_type, route, space, background, clock, bar, plot, value, summary, histogram) and a name (a background shape
 * or clock is named by its place in its list, from 0). A rectangle is an object with minX, minY, maxX and maxY.
 * <pre>
 * layer        name, members, visible                  members are put in it and taken out of any other layer
 * area         name, members, parent, boundary, title, outlined   likewise for areas; a null boundary is dropped
 * view         name, frame, area, hiddenLayers, collapsedAreas, start, end, projection, corner
 *                                                      the first view listed is the home view; projection is plan
 *                                                      or isometric, and an isometric view is seen from its corner,
 *                                                      south-east, north-east, north-west or south-west
 * takeOut      members                                 out of every layer and area
 * removeLayer  name
 * removeArea   name                                    its sub-areas go to its parent
 * removeView   name
 * appearance   kind, name, height, rotation, asset, idleAsset, busyAsset, failedAsset, inactiveAsset
 * worldScale   metres                                  one layout unit's length in metres; null removes it
 * </pre>
 * An appearance is an element's height in world units, the way it faces in degrees (from the x axis toward y,
 * clockwise on screen) and the 3D model that stands for it; a field given as null clears it, and an appearance left
 * with nothing removed. Removing an element takes it out of its layer and area, and drops its appearance, too.
 */
object LayoutEdits {

    /** The operation names, for a caller's description of what it can ask. */
    val OPERATIONS: List<String> = listOf(
        "move", "add", "remove", "label", "queue", "resource", "storage", "display", "entityStyle",
        "stateColor", "processColor", "bar", "plot", "caption", "clock", "mover", "transporter", "route", "canvas", "title"
    )

    /** A member's kind, by the word an operation uses for it. */
    private val MEMBER_KINDS: Map<String, MemberKind> = mapOf(
        "queue" to MemberKind.QUEUE, "resource" to MemberKind.RESOURCE, "station" to MemberKind.STATION,
        "location" to MemberKind.LOCATION, "storage" to MemberKind.STORAGE, "conveyor" to MemberKind.CONVEYOR,
        "mover" to MemberKind.MOVABLE_RESOURCE, "movable_resource" to MemberKind.MOVABLE_RESOURCE,
        "guide_path" to MemberKind.GUIDED_PATH, "transporter" to MemberKind.GUIDED_TRANSPORTER,
        "entity_type" to MemberKind.OBJECT_CLASS, "route" to MemberKind.PATH, "space" to MemberKind.SPACE,
        "background" to MemberKind.BACKGROUND, "clock" to MemberKind.CLOCK, "bar" to MemberKind.BAR,
        "plot" to MemberKind.PLOT, "value" to MemberKind.VALUE, "summary" to MemberKind.SUMMARY, "histogram" to MemberKind.HISTOGRAM,
    )

    /** The operations on a layout's layers, areas and views. */
    val PRESENTATION_OPERATIONS: List<String> =
        listOf("layer", "area", "view", "takeOut", "removeLayer", "removeArea", "removeView", "appearance", "worldScale")

    /**
     * Applies [operations] to [document] in order, all or none, the layout's operations and those on its layers,
     * areas and views alike; throws [LayoutEditException] naming the first that fails.
     */
    fun apply(document: LayoutDocument, operations: JsonArray): LayoutDocumentEditOutcome {
        var current = document
        val changes = ArrayList<String>()
        operations.forEachIndexed { i, element ->
            val op = (element as? JsonObject) ?: throw LayoutEditException(i, "expected an object with an 'op'")
            val (next, change) = try {
                val f = Fields(op)
                if (f.text("op") in PRESENTATION_OPERATIONS) {
                    val (p, c) = applyToPresentation(current, f)
                    current.copy(presentation = p) to c
                } else {
                    val (layout, c) = applyOne(current.layout, f)
                    // Removing an element takes it out of its layer and area. (No operation removes a background
                    // shape or clock, whose members are named by their place in a list.)
                    current.copy(layout = layout, presentation = current.presentation.prunedTo(layout)) to c
                }
            } catch (e: LayoutEditException) {
                throw e
            } catch (e: IllegalArgumentException) {
                throw LayoutEditException(i, e.message ?: "invalid operation")
            }
            current = next
            changes += change
        }
        return LayoutDocumentEditOutcome(current, changes)
    }

    private fun applyToPresentation(document: LayoutDocument, f: Fields): Pair<LayoutPresentation, String> {
        val p = document.presentation
        val layout = document.layout
        val name = if (f.text("op") == "takeOut" || f.text("op") == "worldScale") "" else f.required("name")
        return when (val op = f.required("op")) {
            "layer" -> {
                val members = f.members(layout)
                val added = p.addToLayer(name, members)
                val layer = added.layer(name)!!.let { l -> f.bool("visible")?.let { l.copy(visible = it) } ?: l }
                val made = if (p.layer(name) == null) "made layer $name" else "changed layer $name"
                added.putLayer(layer) to "$made (${f.given("members", "visible")})"
            }
            "area" -> {
                val parent = if (f.has("parent")) f.text("parent") else p.area(name)?.parent
                parent?.let { requireNotNull(p.area(it)) { "there is no area '$it' to hold area '$name'" } }
                require(parent == null || parent != name && p.areaChain(parent).none { it.name == name }) {
                    "area '$name' cannot be held by '$parent', which it holds"
                }
                val added = p.addToArea(name, f.members(layout))
                val old = added.area(name)!!
                val area = old.copy(
                    parent = parent,
                    boundary = if (f.has("boundary")) f.rect("boundary") else old.boundary,
                    title = if (f.has("title")) f.text("title") else old.title,
                    outlined = f.bool("outlined") ?: old.outlined,
                )
                val made = if (p.area(name) == null) "made area $name" else "changed area $name"
                added.putArea(area) to "$made (${f.given("members", "parent", "boundary", "title", "outlined")})"
            }
            "view" -> {
                val old = p.view(name) ?: LayoutView(name)
                val area = if (f.has("area")) f.text("area") else old.area
                area?.let { requireNotNull(p.area(it)) { "there is no area '$it' for view '$name' to frame" } }
                val hidden = f.names("hiddenLayers") ?: old.hiddenLayers
                hidden.forEach { requireNotNull(p.layer(it)) { "there is no layer '$it' for view '$name' to hide" } }
                val collapsed = f.names("collapsedAreas") ?: old.collapsedAreas
                collapsed.forEach { requireNotNull(p.area(it)) { "there is no area '$it' for view '$name' to collapse" } }
                val start = if (f.has("start")) f.number("start") else old.timeWindow?.start
                val end = if (f.has("end")) f.number("end") else old.timeWindow?.end
                require((start == null) == (end == null)) { "give both 'start' and 'end' for a view's part of the run, or neither" }
                if (start != null && end != null) require(start < end) { "a view's 'start' must come before its 'end'" }
                // A view frames a rectangle or an area: the one given replaces the other.
                val givenFrame = if (f.has("frame")) f.rect("frame") else null
                require(givenFrame == null || !f.has("area") || area == null) { "give view '$name' a frame or an area, not both" }
                val frame = when {
                    f.has("frame") -> givenFrame
                    f.has("area") && area != null -> null
                    else -> old.frame
                }
                // Seen from above, or from one corner: a plan has no corner, and the south-east one is stored as none.
                val projection = f.text("projection")?.let { enumOf<ViewProjection>(it, "projection") } ?: old.projection
                val corner = f.text("corner")?.let { enumOf<ViewCorner>(it, "corner") }
                require(corner == null || projection == ViewProjection.ISOMETRIC) {
                    "a corner applies only to an isometric view; view '$name' is seen from above"
                }
                // A plan view made isometric with no corner given is seen from the default corner, not from one
                // its file may still carry from before.
                val seen = when {
                    projection == ViewProjection.PLAN -> old.copy(projection = projection, corner = null)
                    corner != null -> old.copy(projection = projection).withCorner(corner)
                    old.projection == ViewProjection.PLAN -> old.copy(projection = projection, corner = null)
                    else -> old.copy(projection = projection)
                }
                val view = seen.copy(
                    frame = frame,
                    area = if (givenFrame != null) null else area,
                    hiddenLayers = hidden,
                    collapsedAreas = collapsed,
                    timeWindow = if (start != null && end != null) TimeWindow(start, end) else null,
                )
                val made = if (p.view(name) == null) "made view $name" else "changed view $name"
                p.putView(view) to "$made (${f.given("frame", "area", "hiddenLayers", "collapsedAreas", "start", "end", "projection", "corner")})"
            }
            "takeOut" -> {
                val members = f.members(layout)
                p.takeOut(members) to "took ${members.joinToString()} out of their layers and areas"
            }
            "removeLayer" -> { requireNotNull(p.layer(name)) { "there is no layer '$name'" }; p.removeLayer(name) to "removed layer $name" }
            "removeArea" -> { requireNotNull(p.area(name)) { "there is no area '$name'" }; p.removeArea(name, layout) to "removed area $name" }
            "removeView" -> { requireNotNull(p.view(name)) { "there is no view '$name'" }; p.removeView(name) to "removed view $name" }
            "appearance" -> {
                val ref = f.member(layout, name)
                val old = p.appearanceOf(ref) ?: ElementAppearance(ref.kind, ref.name)
                fun asset(key: String, was: String?): String? =
                    if (f.has(key)) f.text(key)?.also { require(it.isNotBlank()) { "'$key' must name an asset, or be null" } } else was
                val look = old.copy(
                    height = if (f.has("height")) f.number("height")?.also { require(it > 0.0) { "'height' must be above 0" } } else old.height,
                    rotation = if (f.has("rotation")) f.number("rotation") else old.rotation,
                    asset = asset("asset", old.asset),
                    idleAsset = asset("idleAsset", old.idleAsset),
                    busyAsset = asset("busyAsset", old.busyAsset),
                    failedAsset = asset("failedAsset", old.failedAsset),
                    inactiveAsset = asset("inactiveAsset", old.inactiveAsset),
                )
                val next = p.putAppearance(look)
                // What the validation says of this one appearance is what the operation refuses.
                next.copy(layers = emptyList(), areas = emptyList(), views = emptyList(), worldScale = null,
                    appearance = listOfNotNull(next.appearanceOf(ref)))
                    .validate(layout).firstOrNull()?.let { throw IllegalArgumentException(it.message) }
                val what = f.given("height", "rotation", "asset", "idleAsset", "busyAsset", "failedAsset", "inactiveAsset")
                next to (if (look.isBlank) "removed the appearance of $ref" else "set the appearance of $ref ($what)")
            }
            "worldScale" -> {
                require(f.has("metres")) { "missing 'metres' (null removes the scale)" }
                val metres = f.number("metres")
                require(metres == null || metres > 0.0) { "'metres' must be above 0" }
                p.copy(worldScale = metres) to (metres?.let { "set the world scale to $it metres per layout unit" } ?: "removed the world scale")
            }
            else -> throw IllegalArgumentException("unknown op '$op'")
        }
    }

    /** Applies [operations] to [layout] in order, all or none; throws [LayoutEditException] naming the first that fails. */
    fun apply(layout: AnimationLayout, operations: JsonArray): LayoutEditOutcome {
        var current = layout
        val changes = ArrayList<String>()
        operations.forEachIndexed { i, element ->
            val op = (element as? JsonObject) ?: throw LayoutEditException(i, "expected an object with an 'op'")
            val (next, change) = try {
                applyOne(current, Fields(op))
            } catch (e: LayoutEditException) {
                throw e
            } catch (e: IllegalArgumentException) {
                throw LayoutEditException(i, e.message ?: "invalid operation")
            }
            current = next
            changes += change
        }
        return LayoutEditOutcome(current, changes)
    }

    private fun applyOne(layout: AnimationLayout, f: Fields): Pair<AnimationLayout, String> =
        when (val op = f.text("op") ?: throw IllegalArgumentException("missing 'op' (one of $OPERATIONS)")) {
            "move" -> {
                val name = f.required("name")
                val x = f.requiredNumber("x")
                val y = f.requiredNumber("y")
                if (f.isStorage()) {
                    val s = layout.storages.firstOrNull { it.suspensionName == name } ?: absent("storage", name)
                    layout.withStorageMoved(name, x, y) to
                        "moved storage $name from ${at(s.position.x, s.position.y)} to ${at(x, y)}"
                } else {
                    val kind = f.kind()
                    val from = layout.positionOf(kind, name) ?: absent(kind, name)
                    layout.withElementMoved(kind, name, x, y) to "moved ${word(kind)} $name from ${at(from.x, from.y)} to ${at(x, y)}"
                }
            }
            "add" -> {
                val kind = f.kind()
                val name = f.required("name")
                require(!layout.isPlaced(kind, name)) { "${word(kind)} '$name' is already placed; move it instead" }
                val x = f.requiredNumber("x")
                val y = f.requiredNumber("y")
                layout.withElementAdded(kind, name, x, y) to "added ${word(kind)} $name at ${at(x, y)}"
            }
            "remove" -> {
                val name = f.required("name")
                if (f.isStorage()) {
                    layout.storages.firstOrNull { it.suspensionName == name } ?: absent("storage", name)
                    layout.withStorageRemoved(name) to "removed storage $name"
                } else {
                    val kind = f.kind()
                    if (!layout.isPlaced(kind, name)) absent(kind, name)
                    layout.withElementRemoved(kind, name) to "removed ${word(kind)} $name"
                }
            }
            "label" -> {
                val kind = f.kind()
                require(kind in LABELLED_KINDS) {
                    "a ${word(kind)} has no element label to change (labels are on " +
                        LABELLED_KINDS.joinToString { word(it) } + "); a display's caption is its own"
                }
                val name = f.required("name")
                if (!layout.isPlaced(kind, name)) absent(kind, name)
                val old = layout.labelFor(kind, name)
                val text = if (f.has("text")) f.text("text") else old?.text
                val next = layout.withElementLabel(
                    kind, name, text,
                    f.number("dx") ?: old?.dx ?: 0.0, f.number("dy") ?: old?.dy ?: DEFAULT_LABEL_DY,
                    f.bool("visible") ?: old?.visible ?: true,
                    f.number("valueDx") ?: old?.valueDx ?: 0.0, f.number("valueDy") ?: old?.valueDy ?: DEFAULT_VALUE_DY,
                    f.bool("valueVisible") ?: old?.valueVisible ?: true
                )
                next to "changed the label of ${word(kind)} $name (${f.given("text", "dx", "dy", "visible", "valueDx", "valueDy", "valueVisible")})"
            }
            "queue" -> {
                val name = f.required("name")
                val q = layout.queues.firstOrNull { it.queueName == name } ?: absent(ElementKind.QUEUE, name)
                layout.withQueueProperties(
                    name, f.number("growthDegrees") ?: q.growthDegrees, f.number("spacing") ?: q.spacing,
                    f.int("maxShown") ?: q.maxShown
                ) to "changed queue $name (${f.given("growthDegrees", "spacing", "maxShown")})"
            }
            "resource" -> {
                val name = f.required("name")
                layout.resources.firstOrNull { it.resourceName == name } ?: absent(ElementKind.RESOURCE, name)
                var next = layout
                f.number("size")?.let { next = next.withResourceSize(name, it) }
                f.bool("showValue")?.let { next = next.withResourceShowValue(name, it) }
                next to "changed resource $name (${f.given("size", "showValue")})"
            }
            "storage" -> {
                val name = f.required("name")
                val s = layout.storages.firstOrNull { it.suspensionName == name } ?: absent("storage", name)
                val style = f.text("style")?.let { enumOf<StorageStyle>(it, "storage style") } ?: s.style
                layout.withStorageProperties(
                    name, s.position.x, s.position.y, style,
                    f.number("width") ?: s.width, f.number("height") ?: s.height,
                    f.number("growthDegrees") ?: s.growthDegrees, f.number("spacing") ?: s.spacing,
                    f.int("maxShown") ?: s.maxShown, f.int("capacity") ?: s.capacity,
                    f.bool("byType") ?: s.byType, if (f.has("label")) f.text("label") else s.label
                ) to "changed storage $name (${f.given("style", "width", "height", "growthDegrees", "spacing", "maxShown", "capacity", "byType", "label")})"
            }
            "display" -> {
                val name = f.required("name")
                val kind = if (layout.isPlaced(ElementKind.COUNTER, name)) ElementKind.COUNTER else ElementKind.RESPONSE
                val shown = layout.responseDisplayOf(name)
                val at = layout.positionOf(kind, name)
                val display = enumOf<ResponseDisplay>(f.required("display"), "display")
                val x = f.number("x") ?: at?.x ?: throw IllegalArgumentException("'$name' is not shown yet; give x and y")
                val y = f.number("y") ?: at?.y ?: throw IllegalArgumentException("'$name' is not shown yet; give x and y")
                if (display == shown) {
                    // Already shown this way: only move it (and change a histogram's form when asked), so its
                    // style is kept.
                    var next = layout.withElementMoved(kind, name, x, y)
                    val h = next.histograms.firstOrNull { it.responseName == name }
                    val discrete = f.bool("discrete")
                    if (h != null && discrete != null) next = next.withHistogramStyle(name, h.bins, h.color, h.width, h.height, discrete)
                    next to "moved the ${display.name.lowercase()} of $name to ${at(x, y)}"
                } else {
                    layout.withResponseDisplay(name, display, x, y, f.bool("discrete") ?: false) to
                        "showed $name as ${display.name.lowercase()}" + (shown?.let { " (was ${it.name.lowercase()})" } ?: "")
                }
            }
            "entityStyle" -> {
                val type = f.required("type")
                val old = layout.objectClasses.firstOrNull { it.typeName == type }
                val shape = f.text("shape")?.let { enumOf<LayoutShape>(it, "shape") } ?: old?.shape ?: LayoutShape.CIRCLE
                // An unstyled type's colour is assigned by the order the replay meets it, which the layout does not
                // know, so a first style must say its colour.
                val color = f.color("color") ?: old?.color
                    ?: throw IllegalArgumentException("'$type' has no style yet; give its 'color'")
                layout.withObjectClass(
                    type, shape, color, f.number("size") ?: old?.size ?: 10.0,
                    if (f.has("image")) f.text("image") else old?.imageRef
                ) to "styled $type (${f.given("shape", "color", "size", "image")})"
            }
            "stateColor" -> {
                val state = f.required("state")
                val color = f.color("color") ?: throw IllegalArgumentException("missing 'color'")
                layout.withAgentStateColor(state, color) to "coloured state $state $color"
            }
            "processColor" -> {
                val process = f.required("process")
                val color = f.color("color") ?: throw IllegalArgumentException("missing 'color'")
                layout.withProcessColor(process, color) to "coloured process $process $color"
            }
            "canvas" -> {
                val w = f.number("width") ?: layout.width
                val h = f.number("height") ?: layout.height
                layout.withCanvasSize(w, h).let { it to "set the canvas to ${fmt(it.width)} by ${fmt(it.height)}" }
            }
            "bar" -> {
                val name = f.required("name")
                val b = layout.bars.firstOrNull { it.responseName == name } ?: absent("bar", name)
                layout.withBarStyle(
                    name, f.number("maxValue") ?: b.maxValue, f.color("color") ?: b.color,
                    f.number("width") ?: b.width, f.number("height") ?: b.height
                ) to "changed bar $name (${f.given("maxValue", "color", "width", "height")})"
            }
            "plot" -> {
                val name = f.required("name")
                val p = layout.plots.firstOrNull { it.responseName == name } ?: absent("plot", name)
                layout.withPlotStyle(
                    name, f.color("color") ?: p.color, if (f.has("window")) f.number("window") else p.windowDuration,
                    f.number("width") ?: p.width, f.number("height") ?: p.height
                ) to "changed plot $name (${f.given("color", "window", "width", "height")})"
            }
            "caption" -> {
                val text = f.required("text")
                val x = f.requiredNumber("x")
                val y = f.requiredNumber("y")
                layout.withBackgroundText(x, y, text, f.color("color") ?: "#666666", f.number("fontSize") ?: 13.0) to
                    "added the caption '$text' at ${at(x, y)}"
            }
            "clock" -> {
                val old = layout.clocks.firstOrNull()
                val x = f.number("x") ?: old?.position?.x ?: throw IllegalArgumentException("missing 'x'")
                val y = f.number("y") ?: old?.position?.y ?: throw IllegalArgumentException("missing 'y'")
                val clock = ClockDisplayElement(
                    LayoutPoint(x, y), f.text("format") ?: old?.format ?: "0.0",
                    if (f.has("label")) f.text("label") else if (old != null) old.label else "Time",
                    f.number("fontSize") ?: old?.fontSize ?: 12.0
                )
                if (old == null) layout.copy(clocks = listOf(clock)) to "added a clock at ${at(x, y)}"
                else layout.withClockReplacedAt(0, clock) to "changed the clock (${f.given("x", "y", "format", "label", "fontSize")})"
            }
            "mover" -> {
                val name = f.required("name")
                layout.movableResources.firstOrNull { it.name == name } ?: absent(ElementKind.MOVABLE_RESOURCE, name)
                val color = f.color("color") ?: throw IllegalArgumentException("missing 'color'")
                layout.withMovableResourceColor(name, color) to "coloured mover $name $color"
            }
            "transporter" -> {
                val name = f.required("name")
                val color = f.color("color") ?: throw IllegalArgumentException("missing 'color'")
                layout.withGuidedTransporterColor(name, color) to "coloured transporter $name $color"
            }
            "route" -> {
                val from = anchor(layout, f.required("from"))
                val to = anchor(layout, f.required("to"))
                require(from.name != to.name) { "a route joins two different places" }
                layout.withFunctionalPath("${from.name}->${to.name}", from, to, emptyList()) to
                    "drew the route from ${from.name} to ${to.name}"
            }
            "title" -> {
                val title = f.text("title")?.ifBlank { null }
                layout.copy(title = title) to (title?.let { "titled the layout '$it'" } ?: "removed the title")
            }
            else -> throw IllegalArgumentException("unknown op '$op' (one of $OPERATIONS)")
        }

    /** The placed location, or else station, named [name], as a route's end. */
    private fun anchor(layout: AnimationLayout, name: String): AnchorRef = when {
        layout.locations.any { it.locationName == name && it.position != null } -> AnchorRef.location(name)
        layout.stations.any { it.stationName == name } -> AnchorRef.station(name)
        else -> throw IllegalArgumentException("the layout has no placed location or station named '$name'")
    }

    /** The kinds the scene draws an element label for. */
    private val LABELLED_KINDS = setOf(
        ElementKind.QUEUE, ElementKind.RESOURCE, ElementKind.STATION, ElementKind.LOCATION, ElementKind.MOVABLE_RESOURCE
    )

    /** The defaults the scene draws a label at, used when a label is first overridden. */
    private const val DEFAULT_LABEL_DY = -12.0
    private const val DEFAULT_VALUE_DY = 14.0

    private fun absent(kind: ElementKind, name: String): Nothing = absent(word(kind), name)
    private fun absent(kind: String, name: String): Nothing =
        throw IllegalArgumentException("the layout has no $kind named '$name'")

    private fun word(kind: ElementKind): String = kind.name.lowercase().replace('_', ' ')
    private fun fmt(v: Double): String = if (v == Math.rint(v)) v.toLong().toString() else v.toString()
    private fun at(x: Double, y: Double): String = "(${fmt(x)}, ${fmt(y)})"

    private inline fun <reified E : Enum<E>> enumOf(text: String, what: String): E =
        enumValues<E>().firstOrNull { it.name.equals(text.replace('-', '_').replace(' ', '_'), ignoreCase = true) }
            ?: throw IllegalArgumentException("unknown $what '$text' (one of ${enumValues<E>().joinToString { it.name.lowercase().replace('_', '-') }})")

    /** An operation's fields, read with the checks every operation shares. */
    private class Fields(private val o: JsonObject) {
        fun has(key: String): Boolean = key in o
        fun text(key: String): String? = (o[key] as? JsonPrimitive)?.takeIf { it.isString || it.content != "null" }?.content
        fun required(key: String): String = text(key)?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("missing '$key'")
        fun number(key: String): Double? = o[key]?.takeIf { it !is JsonNull }?.let {
            (it as? JsonPrimitive)?.doubleOrNull?.takeIf { v -> v.isFinite() } ?: throw IllegalArgumentException("'$key' must be a number")
        }
        fun requiredNumber(key: String): Double = number(key) ?: throw IllegalArgumentException("missing '$key'")
        fun int(key: String): Int? = o[key]?.takeIf { it !is JsonNull }?.let {
            (it as? JsonPrimitive)?.intOrNull ?: throw IllegalArgumentException("'$key' must be a whole number")
        }
        fun bool(key: String): Boolean? = o[key]?.takeIf { it !is JsonNull }?.let {
            (it as? JsonPrimitive)?.booleanOrNull ?: throw IllegalArgumentException("'$key' must be true or false")
        }
        fun color(key: String): String? = text(key)?.also {
            require(Regex("#[0-9a-fA-F]{6}([0-9a-fA-F]{2})?").matches(it)) { "'$key' must be a colour like #1f77b4" }
        }
        fun isStorage(): Boolean = text("kind").equals("storage", ignoreCase = true)
        fun kind(): ElementKind {
            val k = required("kind")
            return ElementKind.entries.firstOrNull { it.name.equals(k.replace(' ', '_'), ignoreCase = true) }
                ?.takeIf { it in ksl.app.animation.layout.SUPPORTED_LAYOUT_KINDS }
                ?: throw IllegalArgumentException(
                    "kind '$k' cannot be edited this way (one of " +
                        ksl.app.animation.layout.SUPPORTED_LAYOUT_KINDS.joinToString { it.name.lowercase() } + ", or storage where noted)"
                )
        }
        /** The members listed under "members", each of which [layout] must hold; none when the field is absent. */
        fun members(layout: AnimationLayout): List<MemberRef> {
            val list = o["members"]?.takeIf { it !is JsonNull } ?: return emptyList()
            require(list is JsonArray) { "'members' must be a list of objects with a kind and a name" }
            val present = layout.memberRefs().toSet()
            return list.map { m ->
                val obj = m as? JsonObject ?: throw IllegalArgumentException("each member must be an object with a kind and a name")
                val k = (obj["kind"] as? JsonPrimitive)?.content ?: throw IllegalArgumentException("a member is missing 'kind'")
                val n = (obj["name"] as? JsonPrimitive)?.content ?: throw IllegalArgumentException("a member is missing 'name'")
                val kind = MEMBER_KINDS[k.lowercase().replace(' ', '_')]
                    ?: throw IllegalArgumentException("'$k' is not a kind of member (one of ${MEMBER_KINDS.keys.joinToString()})")
                MemberRef(kind, n).also { require(it in present) { "the layout has no $it" } }
            }
        }

        /** The element of the "kind" field (a member kind) named [name], which [layout] must hold. */
        fun member(layout: AnimationLayout, name: String): MemberRef {
            val k = required("kind")
            val kind = MEMBER_KINDS[k.lowercase().replace(' ', '_')]
                ?: throw IllegalArgumentException("'$k' is not a kind of member (one of ${MEMBER_KINDS.keys.joinToString()})")
            return MemberRef(kind, name).also { require(it in layout.memberRefs().toSet()) { "the layout has no $it" } }
        }

        /** The rectangle under [key], or null when it is given as null. */
        fun rect(key: String): WorldRect? {
            val r = o[key]?.takeIf { it !is JsonNull } ?: return null
            require(r is JsonObject) { "'$key' must be an object with minX, minY, maxX and maxY" }
            fun side(s: String): Double = (r[s] as? JsonPrimitive)?.doubleOrNull ?: throw IllegalArgumentException("'$key' is missing '$s'")
            val rect = WorldRect(side("minX"), side("minY"), side("maxX"), side("maxY"))
            require(rect.maxX > rect.minX && rect.maxY > rect.minY) { "'$key' must have maxX above minX and maxY above minY" }
            return rect
        }

        /** The list of names under [key], or null when it is absent. */
        fun names(key: String): List<String>? {
            val l = o[key]?.takeIf { it !is JsonNull } ?: return if (key in o) emptyList() else null
            require(l is JsonArray) { "'$key' must be a list of names" }
            return l.map { (it as? JsonPrimitive)?.content ?: throw IllegalArgumentException("'$key' must be a list of names") }
        }

        /** The fields of [keys] this operation gave, for its account of the change. */
        fun given(vararg keys: String): String = keys.filter { it in o }.joinToString(", ").ifEmpty { "nothing given" }
    }
}
