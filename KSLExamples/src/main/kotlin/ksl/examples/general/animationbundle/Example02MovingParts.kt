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

import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.entity.ResourceWithQ
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.variable.RandomVariable
import ksl.modeling.variable.Response
import ksl.modeling.variable.TWResponse
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ExponentialRV

/**
 * Example 2 — movement in isolation. A tiny, hand-authored model whose only purpose is to exercise
 * the spatial pipeline: a part is created at an entry, **walks** to station 1, is served, **walks**
 * to station 2, is served, then **walks** to the exit. The walks are real moves on a
 * [Euclidean2DPlane], so each emits a `MoveStarted` event with concrete from/to coordinates; the
 * renderer interpolates the part smoothly along the straight line between stations.
 *
 * This is the make-or-break test for the spatial half of the design: unlike the process-view
 * pharmacy (Example 1, no geometry), here entities actually traverse the layout. Between moves a
 * part holds at its station while it is in service.
 */
object Example02MovingParts {

    private const val MODEL_NAME = "MovingParts"

    /** A part walks Enter -> Station1 -> Station2 -> Exit, served at each station. */
    private class TwoStationLine(parent: ModelElement, name: String) : ProcessModel(parent, name) {
        private val plane = Euclidean2DPlane()

        // Coordinates chosen to match the shipped layout (world units).
        private val enter = plane.Point(80.0, 380.0, "Enter")
        private val s1 = plane.Point(300.0, 180.0, "Station1")
        private val s2 = plane.Point(560.0, 180.0, "Station2")
        private val exit = plane.Point(760.0, 380.0, "Exit")

        init {
            spatialModel = plane
        }

        private val worker1 = ResourceWithQ(this, "Worker1")
        private val worker2 = ResourceWithQ(this, "Worker2")
        private val st = RandomVariable(this, ExponentialRV(2.5, 2))
        private val tba = ExponentialRV(3.0, 1)
        private val wip = TWResponse(this, "$MODEL_NAME:NumInSystem")
        private val tip = Response(this, "$MODEL_NAME:TimeInSystem")

        @Suppress("unused")
        private val generator = EntityGenerator(::Part, tba, tba)

        private inner class Part : Entity() {
            @Suppress("unused")
            val line: KSLProcess = process(isDefaultProcess = true) {
                wip.increment()
                val arrived = time
                currentLocation = enter
                moveTo(s1, velocity = 30.0)
                val a1 = seize(worker1)
                delay(st)
                release(a1)
                moveTo(s2, velocity = 30.0)
                val a2 = seize(worker2)
                delay(st)
                release(a2)
                moveTo(exit, velocity = 30.0)
                tip.value = time - arrived
                wip.decrement()
            }
        }
    }

    fun buildModel(): Model {
        val m = Model("${MODEL_NAME}Model")
        TwoStationLine(m, MODEL_NAME)
        m.numberOfReplications = 1
        m.lengthOfReplication = 80.0
        return m
    }

}
