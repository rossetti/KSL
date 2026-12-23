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

import ksl.modeling.entity.AbstractResourceDepot
import ksl.modeling.entity.AbstractResourcePool
import ksl.modeling.spatial.MovableResourceDepot
import ksl.modeling.spatial.MovableResourcePool
import ksl.simulation.Model

/** The pools of [model] that have an element kind, in parent-child order. */
private fun tracedPools(model: Model): List<AbstractResourcePool<*>> =
    model.animatableModelElements().filter { elementKindOf(it) == ElementKind.RESOURCE_POOL }.map { it as AbstractResourcePool<*> }

/** The depots of [model], in parent-child order. */
private fun tracedDepots(model: Model): List<AbstractResourceDepot> =
    model.animatableModelElements().filterIsInstance<AbstractResourceDepot>()

/** The inventory record of each pool of [model], with its members as they stand now. */
internal fun poolInfos(model: Model): List<PoolInfo> =
    tracedPools(model).map { p -> PoolInfo(p.name, p is MovableResourcePool, p.resources.map { it.name }) }

/** The inventory record of each depot of [model]. */
internal fun depotInfos(model: Model): List<DepotInfo> = tracedDepots(model).map { d ->
    val loc = (d as? MovableResourceDepot)?.location
    DepotInfo(
        d.name, d.depotPool.name, d.spaces, d.takeQueue.name, d.returnQueue.name,
        loc?.name, loc?.x, loc?.y, loc?.z
    )
}

/**
 * The events that state the pools and depots of [model] as they stand at [time], under [spec]'s selection: each
 * captured depot's `DepotDefined`, then one `PoolMembershipChanged` with no source pool for each member of each
 * captured pool. Written at each replication's start and restated by a windowed capture's opening keyframe.
 */
internal fun poolStateEvents(model: Model, time: Double, spec: CaptureSpec?): List<AnimationEvent> {
    val events = mutableListOf<AnimationEvent>()
    for (d in tracedDepots(model)) {
        if (spec != null && !spec.captures(ElementKind.RESOURCE_DEPOT, d.name)) continue
        events += AnimationEvent.DepotDefined(
            time, d.name, d.depotPool.name, d.spaces, d.takeQueue.name, d.returnQueue.name,
            (d as? MovableResourceDepot)?.location?.name
        )
    }
    for (p in tracedPools(model)) {
        if (spec != null && !spec.captures(ElementKind.RESOURCE_POOL, p.name)) continue
        for (r in p.resources) events += AnimationEvent.PoolMembershipChanged(time, r.name, null, p.name)
    }
    return events
}
