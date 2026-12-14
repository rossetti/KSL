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

/*
 * Changes to a layout's layers, areas and views. Each returns a new presentation and leaves it valid when it was:
 * a thing stays in at most one layer and one area, and nothing names a layer, area or view that is gone.
 */

/** [refs] put in layer [name], made at the end when there is none, and taken out of any other layer. */
fun LayoutPresentation.addToLayer(name: String, refs: Collection<MemberRef>): LayoutPresentation {
    val others = layers.map { if (it.name == name) it else it.copy(members = it.members - refs.toSet()) }
    val target = others.firstOrNull { it.name == name } ?: LayoutLayer(name)
    val placed = target.copy(members = target.members + refs.filter { it !in target.members })
    return copy(layers = if (layer(name) == null) others + placed else others.map { if (it.name == name) placed else it })
}

/**
 * [refs] put in area [name], made at the end inside [parent] when there is none, and taken out of any other area.
 * [parent] is ignored for an area there is.
 */
fun LayoutPresentation.addToArea(name: String, refs: Collection<MemberRef>, parent: String? = null): LayoutPresentation {
    val others = areas.map { if (it.name == name) it else it.copy(members = it.members - refs.toSet()) }
    val target = others.firstOrNull { it.name == name } ?: LayoutArea(name, parent = parent?.takeIf { area(it) != null })
    val placed = target.copy(members = target.members + refs.filter { it !in target.members })
    return copy(areas = if (area(name) == null) others + placed else others.map { if (it.name == name) placed else it })
}

/** [refs] taken out of every layer and area. */
fun LayoutPresentation.takeOut(refs: Collection<MemberRef>): LayoutPresentation {
    val gone = refs.toSet()
    return copy(
        layers = layers.map { it.copy(members = it.members - gone) },
        areas = areas.map { it.copy(members = it.members - gone) },
    )
}

/** [layer] in place of the layer of its name, or added at the end. */
fun LayoutPresentation.putLayer(layer: LayoutLayer): LayoutPresentation =
    copy(layers = if (layer(layer.name) == null) layers + layer else layers.map { if (it.name == layer.name) layer else it })

/** [area] in place of the area of its name, or added at the end. */
fun LayoutPresentation.putArea(area: LayoutArea): LayoutPresentation =
    copy(areas = if (area(area.name) == null) areas + area else areas.map { if (it.name == area.name) area else it })

/** [view] in place of the view of its name, or added at the end. */
fun LayoutPresentation.putView(view: LayoutView): LayoutPresentation =
    copy(views = if (view(view.name) == null) views + view else views.map { if (it.name == view.name) view else it })

/** Without layer [name]; the views stop hiding it and what it held is drawn with the things in no layer. */
fun LayoutPresentation.removeLayer(name: String): LayoutPresentation = copy(
    layers = layers.filter { it.name != name },
    views = views.map { it.copy(hiddenLayers = it.hiddenLayers - name) },
)

/**
 * Without area [name]: the areas it held are held by its parent, the views stop collapsing it, and a view that
 * framed it frames the place it covered.
 */
fun LayoutPresentation.removeArea(name: String, layout: ksl.animation.AnimationLayout? = null): LayoutPresentation {
    val gone = area(name) ?: return this
    val covered = layout?.let { regionOf(name, it) }
    return copy(
        areas = areas.filter { it.name != name }.map { if (it.parent == name) it.copy(parent = gone.parent) else it },
        views = views.map { v ->
            v.copy(
                collapsedAreas = v.collapsedAreas - name,
                area = v.area.takeIf { it != name },
                frame = if (v.area == name) v.frame ?: covered else v.frame,
            )
        },
    )
}

/** Without view [name]. */
fun LayoutPresentation.removeView(name: String): LayoutPresentation = copy(views = views.filter { it.name != name })

/**
 * The boundaries of the areas whose every member is among [moved] shifted by ([dx], [dy]), so an area moves with
 * its contents when they are moved together.
 */
fun LayoutPresentation.moveAreasWith(moved: Collection<MemberRef>, dx: Double, dy: Double): LayoutPresentation {
    val set = moved.toSet()
    return copy(areas = areas.map { a ->
        val b = a.boundary
        if (b != null && a.members.isNotEmpty() && set.containsAll(a.members))
            a.copy(boundary = WorldRect(b.minX + dx, b.minY + dy, b.maxX + dx, b.maxY + dy))
        else a
    })
}

/**
 * In step with a layout after [index] of its background shapes ([MemberKind.BACKGROUND]) or clocks
 * ([MemberKind.CLOCK]) was removed: the removed one is taken out, and the ones after it, which are named by their
 * place in the list, move down one.
 */
fun LayoutPresentation.afterIndexRemoved(kind: MemberKind, index: Int): LayoutPresentation {
    fun shift(refs: List<MemberRef>): List<MemberRef> = refs.mapNotNull { r ->
        val i = if (r.kind == kind) r.name.toIntOrNull() else null
        when {
            i == null || i < index -> r
            i == index -> null
            else -> r.copy(name = (i - 1).toString())
        }
    }
    val looks = appearance.mapNotNull { a -> shift(listOf(a.ref)).singleOrNull()?.let { a.copy(name = it.name) } }
    return copy(
        layers = layers.map { it.copy(members = shift(it.members)) },
        areas = areas.map { it.copy(members = shift(it.members)) },
        appearance = looks,
    )
}

/**
 * [look] in place of the appearance stated for its element, or added at the end; an appearance that states nothing
 * removes the one there was.
 */
fun LayoutPresentation.putAppearance(look: ElementAppearance): LayoutPresentation {
    if (look.isBlank) return removeAppearance(look.ref)
    val i = appearance.indexOfFirst { it.ref == look.ref }
    return copy(appearance = if (i < 0) appearance + look else appearance.toMutableList().also { it[i] = look })
}

/** Without the appearance stated for [ref]. */
fun LayoutPresentation.removeAppearance(ref: MemberRef): LayoutPresentation = copy(appearance = appearance.filter { it.ref != ref })

/**
 * Without the members [layout] no longer has, and with views that name only the layers and areas there are, so
 * nothing names a thing that is gone. An area's parent that is gone leaves the area at the top.
 */
fun LayoutPresentation.prunedTo(layout: ksl.animation.AnimationLayout): LayoutPresentation {
    if (isEmpty) return this
    val present = layout.memberRefs().toSet()
    val gone = (layers.flatMap { it.members } + areas.flatMap { it.members }).filter { it !in present }
    val pruned = (if (gone.isEmpty()) this else takeOut(gone)).let { p ->
        p.copy(appearance = p.appearance.filter { it.ref in present })
    }
    val layerNames = pruned.layers.map { it.name }.toSet()
    val areaNames = pruned.areas.map { it.name }.toSet()
    val cleaned = pruned.copy(
        areas = pruned.areas.map { if (it.parent != null && it.parent !in areaNames) it.copy(parent = null) else it },
        views = pruned.views.map { v ->
            v.copy(
                hiddenLayers = v.hiddenLayers.filter { it in layerNames },
                collapsedAreas = v.collapsedAreas.filter { it in areaNames },
                area = v.area?.takeIf { it in areaNames },
            )
        },
    )
    return if (cleaned == this) this else cleaned
}

/**
 * Without the background shapes and clocks, in the layers and areas and among the appearances: they are named by
 * their place in their lists, so in a layout that replaces the one they were named in, they would name other shapes.
 */
fun LayoutPresentation.withoutPlacesInLists(): LayoutPresentation {
    fun placed(r: MemberRef) = r.kind == MemberKind.BACKGROUND || r.kind == MemberKind.CLOCK
    return takeOut((layers.flatMap { it.members } + areas.flatMap { it.members }).filter { placed(it) })
        .let { it.copy(appearance = it.appearance.filter { a -> !placed(a.ref) }) }
}
