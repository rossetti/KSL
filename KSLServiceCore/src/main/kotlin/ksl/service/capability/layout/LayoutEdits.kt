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
import ksl.animation.AnchorRef
import ksl.animation.AnimationLayout
import ksl.animation.ClockDisplayElement
import ksl.animation.ElementKind
import ksl.animation.LayoutPoint
import ksl.animation.LayoutShape
import ksl.animation.StorageStyle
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
 */
object LayoutEdits {

    /** The operation names, for a caller's description of what it can ask. */
    val OPERATIONS: List<String> = listOf(
        "move", "add", "remove", "label", "queue", "resource", "storage", "display", "entityStyle",
        "stateColor", "processColor", "bar", "plot", "caption", "clock", "mover", "transporter", "route", "canvas", "title"
    )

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
            ?: throw IllegalArgumentException("unknown $what '$text' (one of ${enumValues<E>().joinToString { it.name.lowercase() }})")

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
        /** The fields of [keys] this operation gave, for its account of the change. */
        fun given(vararg keys: String): String = keys.filter { it in o }.joinToString(", ").ifEmpty { "nothing given" }
    }
}
