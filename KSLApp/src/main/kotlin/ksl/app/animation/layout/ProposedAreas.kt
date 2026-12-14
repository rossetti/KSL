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

import ksl.animation.AnimationLayout
import ksl.simulation.Model

/**
 * The areas this model's structure suggests for [layout]: one for each part of the model that holds things the
 * layout draws, nested as the parts are. A thing the layout draws belongs to the nearest part above it that is not
 * itself drawn, so a resource's own queue goes with the resource's part rather than making the resource an area. The
 * model itself is not an area, and a part that holds nothing of its own and exactly one other part is passed over.
 */
fun Model.proposedAreas(layout: AnimationLayout): List<LayoutArea> = proposedAreas(layout) { getModelElement(it)?.parentName }

/**
 * The areas suggested for [layout] by a model's structure, given [parentOf], the name of the part that holds a named
 * part or drawn thing (null for the model itself, or for a name the model does not have). The rules are those of the
 * same function on a model.
 */
fun proposedAreas(layout: AnimationLayout, parentOf: (String) -> String?): List<LayoutArea> {
    val members = layout.memberRefs().filter { parentOf(it.name) != null }
    val drawn = members.map { it.name }.toSet()

    /** The nearest part above [name] that is not drawn and is not the model, or null. */
    fun areaAbove(name: String): String? {
        val seen = HashSet<String>()
        var p = parentOf(name)
        while (p != null && seen.add(p)) {
            val next = parentOf(p) ?: return null // p is the model
            if (p !in drawn) return p
            p = next
        }
        return null
    }

    val held = LinkedHashMap<String, MutableList<MemberRef>>()
    val parent = HashMap<String, String?>()
    fun register(area: String) {
        if (area in parent) return
        parent[area] = null
        held.getOrPut(area) { ArrayList() }
        val above = areaAbove(area)
        parent[area] = above
        above?.let { register(it) }
    }
    for (m in members) {
        val area = areaAbove(m.name) ?: continue
        register(area)
        held.getValue(area).add(m)
    }

    // A part with nothing of its own that holds exactly one other part adds only a level: pass over it.
    while (true) {
        val passed = held.keys.firstOrNull { a -> held.getValue(a).isEmpty() && parent.values.count { it == a } == 1 } ?: break
        val child = parent.entries.first { it.value == passed }.key
        parent[child] = parent[passed]
        parent.remove(passed)
        held.remove(passed)
    }
    return held.map { (name, list) -> LayoutArea(name, parent = parent[name], members = list) }
}
