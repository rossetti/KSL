/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2026  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.animation

import ksl.modeling.agent.ContinuousProjection
import ksl.modeling.agent.ContinuousVolume
import ksl.modeling.agent.GridProjection
import ksl.modeling.agent.Projection
import ksl.modeling.agent.VoxelProjection
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.guidedpath.GuidedPathSpace
import ksl.modeling.spatial.DistancesModel
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.GreatCircleBasedSpatialModel
import ksl.modeling.spatial.LocationIfc
import ksl.modeling.spatial.RectangularGridSpatialModel2D
import ksl.modeling.spatial.SpatialModel
import ksl.simulation.Model

/*
 *  The engine-side helpers that say, in the trace, what a move's coordinates are: the definition of
 *  each spatial model, a move's waypoints, and the latitude and longitude of a great-circle location.
 *  They live outside AnimationEvent.kt because they need the engine's spatial classes, which the
 *  browser player does not compile.
 */

/** The latitude and longitude of a great-circle location, or null for any other location. */
internal fun LocationIfc.geoPointOrNull(): GeoPoint? =
    (this as? GreatCircleBasedSpatialModel.GPSCoordinate)?.let { GeoPoint(it.latitude, it.longitude) }

/** The points a move from [from] to [to] passes through, ends excluded; empty for a straight move. */
internal fun moveWaypoints(from: LocationIfc, to: LocationIfc): List<MoveWaypoint> =
    from.spatialModel.pathWaypoints(from, to).map { (p, d) -> MoveWaypoint(p.x, p.y, p.z, p.name, d) }

/**
 *  The definition of this spatial model for the trace, or null when it has none: a guide-path network
 *  that a guide-path space draws (that space emits `GuidedPathDefined`), or a modeller's own kind of
 *  spatial model, whose frame the trace leaves unstated.
 *
 *  @param drawnNetworks the guide-path networks that some captured guide-path space of the model uses
 */
internal fun SpatialModel.definedEvent(
    time: Double,
    drawnNetworks: Set<GuidedPathNetwork>
): AnimationEvent.SpatialModelDefined? = when (this) {
    is RectangularGridSpatialModel2D -> AnimationEvent.SpatialModelDefined(
        time, name, "RectangularGrid", SpaceUnits.WORLD,
        yDown = true, rows = numRows, cols = numCols, cellWidth = cellWidth, cellHeight = cellHeight,
        originX = upperX, originY = upperY, width = width, height = height
    )
    is Euclidean2DPlane -> AnimationEvent.SpatialModelDefined(time, name, "Plane", SpaceUnits.WORLD)
    is DistancesModel -> AnimationEvent.SpatialModelDefined(time, name, "Distances", SpaceUnits.NAMES)
    is GreatCircleBasedSpatialModel -> AnimationEvent.SpatialModelDefined(time, name, "GreatCircle", SpaceUnits.DEGREES)
    is GuidedPathNetwork -> if (this in drawnNetworks) null
        else AnimationEvent.SpatialModelDefined(time, name, "GuidedPathNetwork", SpaceUnits.WORLD)
    else -> null
}

/**
 *  The definitions of every distinct spatial model the [model]'s elements use, the model's own
 *  included, in the order the elements are found.
 */
internal fun spatialModelDefinitions(model: Model, time: Double): List<AnimationEvent.SpatialModelDefined> {
    val elements = model.animatableModelElements()
    // A network counts as drawn only when its space is captured: an excluded space emits no definition.
    val spec = model.animationSink.captureSpec
    val drawn = elements.filterIsInstance<GuidedPathSpace>()
        .filter { spec?.captures(ElementKind.GUIDED_PATH, it.name) ?: true }
        .map { it.network }.toSet()
    val seen = LinkedHashSet<SpatialModel>()
    seen.add(model.spatialModel)
    for (element in elements) seen.add(element.spatialModel)
    return seen.mapNotNull { it.definedEvent(time, drawn) }
}

/**
 *  A projection's spatial backdrop as a [AnimationEvent.SpaceDefined], or null for a projection with no
 *  backdrop of its own (a network). Grids count cells; continuous spaces and volumes use world
 *  coordinates, a volume flattened to its x-y footprint.
 */
internal fun Projection<*>.spaceDefinedEvent(time: Double): AnimationEvent.SpaceDefined? = when (this) {
    is GridProjection<*> -> AnimationEvent.SpaceDefined(
        time, name, "Grid", cols = columns, rows = rows, cellSize = 1.0, torus = torus, units = SpaceUnits.CELLS
    )
    is ContinuousProjection<*> -> AnimationEvent.SpaceDefined(
        time, name, "Continuous",
        xMin = xRange.start, xMax = xRange.endInclusive,
        yMin = yRange.start, yMax = yRange.endInclusive, torus = torus, units = SpaceUnits.WORLD
    )
    is ContinuousVolume<*> -> AnimationEvent.SpaceDefined(
        time, name, "Continuous",
        xMin = xRange.start, xMax = xRange.endInclusive,
        yMin = yRange.start, yMax = yRange.endInclusive, torus = torus, units = SpaceUnits.WORLD
    )
    is VoxelProjection<*> -> AnimationEvent.SpaceDefined(
        time, name, "Grid", cols = columns, rows = rows, cellSize = 1.0, torus = torus, units = SpaceUnits.CELLS
    )
    else -> null
}
