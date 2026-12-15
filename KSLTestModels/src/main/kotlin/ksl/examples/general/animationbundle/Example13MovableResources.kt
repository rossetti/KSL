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

package ksl.examples.general.animationbundle

import ksl.examples.book.chapter8.TestAndRepairShopWithMovableResources
import ksl.simulation.Model

/**
 * Example 13 — **movable resources as on-screen actors** (8K.5). Parts are carried between a diagnostic
 * station, three test stations and a repair station by a pool of 3 **transport workers**. Today the
 * workers would be invisible — only the entity riding along animates — and *empty* repositioning
 * (returning for the next part) shows nothing at all. With 8K.5 each worker emits its own
 * `SpatialElementMoved` stream and is drawn as a moving triangle, including empty moves.
 *
 * The model's spatial model is a coordinate-free `DistancesModel`, so the worker moves carry only
 * location **names** (NaN coordinates); the renderer resolves them against the placed `station(...)`
 * markers (8H.3), exactly like coordinate-free entity moves.
 */
object Example13MovableResources {

    fun buildModel(): Model {
        val m = Model("MovableResourcesModel")
        TestAndRepairShopWithMovableResources(m, "TestAndRepair")
        m.numberOfReplications = 1
        m.lengthOfReplication = 480.0
        return m
    }

}
