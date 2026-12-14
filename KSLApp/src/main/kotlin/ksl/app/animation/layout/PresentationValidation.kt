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

/** What is wrong with a layout's layers, areas or views. */
enum class PresentationProblem {
    /** Two layers, two areas or two views share a name. */
    DUPLICATE_NAME,

    /** A layer or an area lists something the layout does not hold. */
    UNKNOWN_MEMBER,

    /** Two layers list the same thing, or two areas do. */
    LISTED_TWICE,

    /** An area names a parent that is not an area. */
    UNKNOWN_PARENT,

    /** Areas hold one another round a cycle. */
    PARENT_CYCLE,

    /** A view names a layer or an area that is not there. */
    UNKNOWN_IN_VIEW,

    /** A view names both a frame and an area, or a frame, boundary or time window that is empty or reversed. */
    BAD_EXTENT,
}

/** One thing wrong with a layout's layers, areas or views, with a [message] that says what and where. */
data class PresentationIssue(val problem: PresentationProblem, val message: String)

/**
 * Checks a layout's layers, areas and views against the layout: names are unique, every member is in the layout and
 * in at most one layer and one area, every parent is an area and none holds itself, every name a view uses is
 * there, and every rectangle and time window runs forward. An empty list means nothing is wrong.
 */
fun LayoutPresentation.validate(layout: AnimationLayout): List<PresentationIssue> {
    val issues = ArrayList<PresentationIssue>()
    fun issue(problem: PresentationProblem, message: String) = issues.add(PresentationIssue(problem, message))

    fun uniqueNames(what: String, names: List<String>) =
        names.groupingBy { it }.eachCount().filter { it.value > 1 }.keys.forEach {
            issue(PresentationProblem.DUPLICATE_NAME, "two ${what}s are named '$it'")
        }
    uniqueNames("layer", layers.map { it.name })
    uniqueNames("area", areas.map { it.name })
    uniqueNames("view", views.map { it.name })

    val held = layout.memberRefs().toSet()
    for ((what, groups) in listOf("layer" to layers.map { it.name to it.members }, "area" to areas.map { it.name to it.members })) {
        val owner = HashMap<MemberRef, String>()
        for ((name, list) in groups) {
            for (m in list) {
                if (m !in held) issue(PresentationProblem.UNKNOWN_MEMBER, "$what '$name' lists $m, which the layout does not hold")
                val first = owner.putIfAbsent(m, name)
                if (first != null && first != name) issue(PresentationProblem.LISTED_TWICE, "$m is in $what '$first' and in $what '$name'")
            }
        }
    }

    val names = areas.map { it.name }.toSet()
    for (a in areas) {
        val p = a.parent ?: continue
        if (p !in names) issue(PresentationProblem.UNKNOWN_PARENT, "area '${a.name}' is held by '$p', which is not an area")
    }
    // An area is in a cycle when following its parents leads back to it.
    val inCycle = areas.filter { a ->
        val seen = HashSet<String>()
        var p = a.parent
        while (p != null && p != a.name && seen.add(p)) p = area(p)?.parent
        p == a.name
    }
    if (inCycle.isNotEmpty()) {
        issue(PresentationProblem.PARENT_CYCLE, "areas hold one another round a cycle: ${inCycle.joinToString { "'${it.name}'" }}")
    }

    for (a in areas) {
        a.boundary?.let { if (it.width <= 0.0 || it.height <= 0.0) issue(PresentationProblem.BAD_EXTENT, "area '${a.name}' has an empty boundary") }
    }
    val layerNames = layers.map { it.name }.toSet()
    for (v in views) {
        v.hiddenLayers.filter { it !in layerNames }.forEach { issue(PresentationProblem.UNKNOWN_IN_VIEW, "view '${v.name}' hides layer '$it', which is not there") }
        v.collapsedAreas.filter { it !in names }.forEach { issue(PresentationProblem.UNKNOWN_IN_VIEW, "view '${v.name}' collapses area '$it', which is not there") }
        v.area?.let { if (it !in names) issue(PresentationProblem.UNKNOWN_IN_VIEW, "view '${v.name}' frames area '$it', which is not there") }
        if (v.area != null && v.frame != null) issue(PresentationProblem.BAD_EXTENT, "view '${v.name}' names both a frame and an area")
        v.frame?.let { if (it.width <= 0.0 || it.height <= 0.0) issue(PresentationProblem.BAD_EXTENT, "view '${v.name}' has an empty frame") }
        v.timeWindow?.let { if (it.end <= it.start) issue(PresentationProblem.BAD_EXTENT, "view '${v.name}' has a time window that does not end after it starts") }
    }
    return issues
}
