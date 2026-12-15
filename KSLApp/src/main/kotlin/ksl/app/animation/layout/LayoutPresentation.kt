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

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/*
 * Layers, areas and views: how a modeler groups, hides and frames the parts of one layout; and each element's
 * appearance and the layout's world scale, which say how big things are and which way they face. They are
 * presentation, owned by the animation applications, and stored as extra top-level entries of the layout file. This
 * file is compiled for the JVM and for the browser, so it holds plain data and the JSON reading only.
 */

/**
 * The kinds of thing in a layout a layer or an area can hold. A thing is named as the layout names it: a queue,
 * resource, station, location, storage, conveyor, movable resource, guide path, guided transporter or path by its
 * name, an object class by its type name, a space by its name, a display by the response it shows, and a background
 * shape or a clock, which have no name, by their position in the layout's list, counted from 0.
 */
@Serializable
enum class MemberKind {
    QUEUE, RESOURCE, STATION, LOCATION, STORAGE, CONVEYOR, MOVABLE_RESOURCE, GUIDED_PATH, GUIDED_TRANSPORTER,
    OBJECT_CLASS, PATH, SPACE, BACKGROUND, CLOCK, BAR, PLOT, VALUE, SUMMARY, HISTOGRAM
}

/** One thing in a layout, named by its [kind] and [name] (see [MemberKind] for what names each kind). */
@Serializable
data class MemberRef(val kind: MemberKind, val name: String) {
    override fun toString(): String = "${kind.name.lowercase()} $name"
}

/** A rectangle of the world, in world units, from its least corner ([minX], [minY]) to its greatest. */
@Serializable
data class WorldRect(val minX: Double, val minY: Double, val maxX: Double, val maxY: Double) {
    val width: Double get() = maxX - minX
    val height: Double get() = maxY - minY

    /** Whether the point lies inside this rectangle or on its edge. */
    fun contains(x: Double, y: Double): Boolean = x in minX..maxX && y in minY..maxY
}

/**
 * A layer: a group of things drawn together. Layers are drawn in the order the layout lists them, and a thing no
 * layer lists is in the default layer, drawn first. Within a layer, things are drawn in the usual order of their
 * kinds (a queue under its members, a resource under its state ring).
 *
 * @property name the layer's name, unique in the layout
 * @property visible whether it is drawn in the whole layout, as shown when no view is chosen; a view draws every
 *   layer it does not hide, so a view that should leave this layer out lists it among its hidden layers
 * @property members what it holds
 */
@Serializable
data class LayoutLayer(
    val name: String,
    val visible: Boolean = true,
    val members: List<MemberRef> = emptyList(),
)

/**
 * An area: a named region of the world, which may hold areas of its own. Collapsed, it is drawn as one block with
 * its title and the number of entities inside it, and nothing inside its region is drawn.
 *
 * @property name the area's name, unique in the layout
 * @property parent the name of the area that holds it, or null for an area at the top
 * @property members the things it holds
 * @property boundary its drawn boundary; without one, its region is the box around its members and sub-areas
 * @property title the text shown on it, its name when null
 * @property outlined whether its region is outlined and titled when expanded
 */
@Serializable
data class LayoutArea(
    val name: String,
    val parent: String? = null,
    val members: List<MemberRef> = emptyList(),
    val boundary: WorldRect? = null,
    val title: String? = null,
    val outlined: Boolean = false,
)

/** How a view looks at the world. */
@Serializable
enum class ViewProjection { PLAN, ISOMETRIC }

/**
 * The corner of the floor an isometric view is seen from, named as the plan is read: north at the top, where y is
 * smallest, and east at the right, where x is largest.
 *
 * @property quarterTurns how many quarter turns, clockwise as the plan is drawn, the floor is turned so that this
 * corner comes to the south-east, where the isometric view looks from
 */
@Serializable
enum class ViewCorner(val quarterTurns: Int) {
    SOUTH_EAST(0), NORTH_EAST(1), NORTH_WEST(2), SOUTH_WEST(3);

    /**
     * The corner the view is seen from after the picture is turned a quarter turn: clockwise on the screen when
     * [clockwise] is true, and the other way when it is false.
     */
    fun turned(clockwise: Boolean): ViewCorner = entries[(quarterTurns + if (clockwise) 1 else 3) % 4]
}

/**
 * A 3D camera, used only by a 3D viewer: where it stands, what it looks at, and its vertical field of view in
 * degrees. Without one, a 3D viewer derives its camera from the view's frame.
 */
@Serializable
data class ViewCamera(
    val x: Double, val y: Double, val z: Double,
    val targetX: Double, val targetY: Double, val targetZ: Double,
    val fieldOfView: Double,
)

/** A stretch of simulated time, from [start] to [end]. */
@Serializable
data class TimeWindow(val start: Double, val end: Double)

/**
 * A view: a named starting point for looking at the animation. After choosing one, the viewer can still pan, zoom,
 * show and hide.
 *
 * @property name the view's name, unique in the layout
 * @property frame the rectangle of the world it frames; null frames the whole world, unless [area] is given
 * @property area an area whose region it frames, in place of [frame]
 * @property projection plan or isometric
 * @property camera the 3D camera, used only by a 3D viewer
 * @property hiddenLayers the layers it hides
 * @property collapsedAreas the areas it shows collapsed
 * @property timeWindow the part of the run it shows, or null for all of it
 * @property corner the corner an isometric view is seen from; null for the south-east one, where x and y are largest
 */
@Serializable
data class LayoutView(
    val name: String,
    val frame: WorldRect? = null,
    val area: String? = null,
    val projection: ViewProjection = ViewProjection.PLAN,
    val camera: ViewCamera? = null,
    val hiddenLayers: List<String> = emptyList(),
    val collapsedAreas: List<String> = emptyList(),
    val timeWindow: TimeWindow? = null,
    val corner: ViewCorner? = null,
) {
    /** The corner an isometric view of this is seen from. */
    val seenFrom: ViewCorner get() = corner ?: ViewCorner.SOUTH_EAST

    /** This view seen from [to]; a view seen from the south-east corner states none, so its file is as before. */
    fun withCorner(to: ViewCorner): LayoutView = copy(corner = to.takeIf { it != ViewCorner.SOUTH_EAST })
}

/**
 * How one element of a layout looks beyond what the layout itself says: how tall it is, which way it is turned and
 * which 3D model stands for it. Every value is optional; one left out is derived as before (a height from the
 * element's size, no turn, no model).
 *
 * The element is named as a layer names its members ([MemberKind]). Not every kind takes every value: see
 * `TAKES_HEIGHT`, `TAKES_ROTATION` and `TAKES_ASSET`; a background shape is turned only when it is an image.
 *
 * @property kind the kind of element
 * @property name its name, as [MemberKind] says for its kind
 * @property height its height above the floor, in world units
 * @property rotation the way it faces, in degrees from the world's x axis toward its y axis, so clockwise on
 *   screen, where y grows down. The whole element turns about its position with its parts; a mover faces this
 *   way until it first moves.
 * @property asset the name of the 3D model that stands for it; the plan view draws none
 * @property idleAsset a resource's model while idle, in place of [asset]
 * @property busyAsset a resource's model while busy, in place of [asset]
 * @property failedAsset a resource's model while failed, in place of [asset]
 * @property inactiveAsset a resource's model while inactive, in place of [asset]
 */
@Serializable
data class ElementAppearance(
    val kind: MemberKind,
    val name: String,
    val height: Double? = null,
    val rotation: Double? = null,
    val asset: String? = null,
    val idleAsset: String? = null,
    val busyAsset: String? = null,
    val failedAsset: String? = null,
    val inactiveAsset: String? = null,
) {
    /** The element, as a layer or an area would name it. */
    val ref: MemberRef get() = MemberRef(kind, name)

    /** Whether it states nothing at all. */
    val isBlank: Boolean
        get() = height == null && rotation == null && stateAssets.all { it == null }

    /** The model for every state, then for each of idle, busy, failed and inactive. */
    val stateAssets: List<String?> get() = listOf(asset, idleAsset, busyAsset, failedAsset, inactiveAsset)

    companion object {
        /** The kinds that take a height. */
        val TAKES_HEIGHT: Set<MemberKind> = setOf(
            MemberKind.RESOURCE, MemberKind.STATION, MemberKind.STORAGE, MemberKind.MOVABLE_RESOURCE,
            MemberKind.GUIDED_TRANSPORTER, MemberKind.OBJECT_CLASS,
        )

        /** The kinds that take a rotation (a background shape only when it is an image). */
        val TAKES_ROTATION: Set<MemberKind> = setOf(
            MemberKind.RESOURCE, MemberKind.STATION, MemberKind.STORAGE, MemberKind.MOVABLE_RESOURCE, MemberKind.BACKGROUND,
        )

        /** The kinds that take an asset; only a resource takes one for each state. */
        val TAKES_ASSET: Set<MemberKind> = setOf(
            MemberKind.RESOURCE, MemberKind.STATION, MemberKind.MOVABLE_RESOURCE, MemberKind.GUIDED_TRANSPORTER, MemberKind.OBJECT_CLASS,
        )
    }
}

/**
 * A layout's layers, areas and views, each element's [appearance], and the [worldScale]. The first view is the home
 * view, the one a viewer opens on. Empty, a layout draws as it does without them.
 *
 * @property worldScale the length of one layout unit in metres, or null when the layout does not say (a schematic
 *   layout, whose things are sized to their elements)
 */
@Serializable
data class LayoutPresentation(
    val layers: List<LayoutLayer> = emptyList(),
    val areas: List<LayoutArea> = emptyList(),
    val views: List<LayoutView> = emptyList(),
    val appearance: List<ElementAppearance> = emptyList(),
    val worldScale: Double? = null,
) {
    /** Whether there are no layers, areas, views or appearances, and no world scale. */
    val isEmpty: Boolean
        get() = layers.isEmpty() && areas.isEmpty() && views.isEmpty() && appearance.isEmpty() && worldScale == null

    /** The appearance stated for [ref], or null. */
    fun appearanceOf(ref: MemberRef): ElementAppearance? = appearance.firstOrNull { it.kind == ref.kind && it.name == ref.name }

    /** The home view, the first one listed, or null when there are none. */
    val homeView: LayoutView? get() = views.firstOrNull()

    /** The layer named [name], or null. */
    fun layer(name: String): LayoutLayer? = layers.firstOrNull { it.name == name }

    /** The area named [name], or null. */
    fun area(name: String): LayoutArea? = areas.firstOrNull { it.name == name }

    /** The view named [name], or null. */
    fun view(name: String): LayoutView? = views.firstOrNull { it.name == name }

    /**
     * What a viewer shows before anyone chooses a view: the home view, or, when there is none, every layer the
     * layout marks visible and every area expanded.
     */
    fun initialView(): LayoutView = homeView ?: LayoutView(name = "", hiddenLayers = layers.filter { !it.visible }.map { it.name })

    /** The areas [name] holds directly. */
    fun subAreas(name: String): List<LayoutArea> = areas.filter { it.parent == name }

    companion object {
        /** The names of the entries in a layout file that hold these. */
        val TABLE_NAMES: Set<String> = setOf("layers", "areas", "views", "appearance", "worldScale")

        /** The JSON settings for the extra entries: unknown keys are ignored, and defaults are not written. */
        val json: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
            prettyPrint = true
        }

        /** Reads the layers, areas, views, appearances and world scale of a layout file in JSON; a file without them gives none. */
        fun fromLayoutJson(text: String): LayoutPresentation = fromLayoutJson(json.parseToJsonElement(text).jsonObject)

        /** Reads the layers, areas, views, appearances and world scale from the top-level object of a layout file in JSON. */
        fun fromLayoutJson(document: JsonObject): LayoutPresentation =
            json.decodeFromJsonElement(serializer(), JsonObject(document.filterKeys { it in TABLE_NAMES }))
    }
}
