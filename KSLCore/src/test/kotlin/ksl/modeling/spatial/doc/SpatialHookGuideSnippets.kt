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
package ksl.modeling.spatial.doc

import ksl.modeling.entity.ProcessModel
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.FreePathMovementListenerIfc
import ksl.modeling.spatial.LocationIfc
import ksl.modeling.spatial.MovableResource
import ksl.modeling.spatial.MoverRegister
import ksl.modeling.spatial.SpeedPolicyIfc
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV

/**
 * Compile-only host for the spatial guide's snippets of the movement gate, the speed policy, the movement listener,
 * the exact position and the mover register (`docs/guides/ksl-spatial.md`). Compiling it shows each snippet uses
 * real public API. Not run.
 */
@Suppress("UNUSED_VARIABLE", "UNUSED_PARAMETER", "unused")
private class SpatialHookGuideSnippets(parent: ModelElement) : ProcessModel(parent, "Yard") {
    val plane = Euclidean2DPlane()
    val dock = plane.Point(0.0, 0.0, "Dock")
    val forklift = MovableResource(this, dock, ConstantRV(3.0), name = "Forklift", stepSize = 0.5)
    val tug = MovableResource(this, dock, ConstantRV(3.0), name = "Tug", stepSize = 0.5)
    val haltsAt = mutableListOf<String>()

    fun crossingBusy(at: LocationIfc): Boolean = false

    // ...ask where a resource is right now
    fun rightNow() {
        val at = forklift.planarPositionNow
        val gap = at.distanceTo(dock.x, dock.y)
    }

    // ...interrupt or redirect a move
    fun gate() {
        forklift.addMovementGate("crossing") { _, at -> !crossingBusy(at) }
    }

    // ...find the movers near a point
    val register = MoverRegister(this, plane, "Movers").also {
        it.add(forklift)
        it.add(tug)
    }

    fun near() {
        val near = register.within(dock, radius = 20.0)
        val inFront = register.ahead(forklift, radius = 30.0, halfAngleDegrees = 45.0)
    }

    // ...set a free-path vehicle's speed from the state of the model
    fun speed() {
        forklift.speedPolicy = SpeedPolicyIfc { step ->
            if (register.ahead(step.vehicle, 30.0, 45.0).isNotEmpty()) step.sampledVelocity / 2.0
            else step.sampledVelocity
        }
    }

    // ...watch a free-path vehicle move
    fun listen() {
        forklift.attachMovementListener(object : FreePathMovementListenerIfc<MovableResource> {
            override fun halted(vehicle: MovableResource, at: LocationIfc, gateName: String?) {
                haltsAt.add(at.name)
            }
        })
    }
}
