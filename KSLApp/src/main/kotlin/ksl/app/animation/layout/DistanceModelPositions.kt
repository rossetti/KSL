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

import ksl.animation.AnimationInventory
import ksl.animation.LocationInfo
import ksl.animation.animatableModelElements
import ksl.modeling.spatial.DistancesModel
import ksl.simulation.Model

/**
 * This inventory with a position for each location of a [DistancesModel] that it reports without one.
 *
 * The inventory reports a distance model's locations by name only, since they have no coordinates; this
 * places them by [proposeCoordinates] with its defaults, once per distance model, in the order the model's
 * elements are visited. Where two distance models name the same location, the first placement is kept. A
 * location that already has a position keeps it, and a distance model whose placement fails leaves its
 * locations as they are, so that building a layout never fails on a distance model.
 *
 * @param model the model the inventory was taken from
 */
fun AnimationInventory.withDistanceModelPositions(model: Model): AnimationInventory {
    val proposed = HashMap<String, LayoutPoint>()
    val placed = HashSet<DistancesModel>()
    for (element in model.animatableModelElements()) {
        val distances = element.spatialModel as? DistancesModel ?: continue
        if (!placed.add(distances)) continue
        val positions = runCatching { distances.proposeCoordinates() }.getOrDefault(emptyMap())
        for ((name, point) in positions) proposed.putIfAbsent(name, point)
    }
    if (proposed.isEmpty()) return this
    return copy(locationInfos = locationInfos.map { info ->
        if (info.x != null && info.y != null) info
        else proposed[info.name]?.let { LocationInfo(info.name, it.x, it.y) } ?: info
    })
}
