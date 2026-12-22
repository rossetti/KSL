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

package ksl.modeling.agent

import ksl.animation.AnimationCapture
import ksl.animation.AnimationEvent
import ksl.animation.CaptureSpec
import ksl.animation.CaptureWindow
import ksl.animation.JsonLinesAnimationOutput
import ksl.animation.OverlaySpec
import ksl.simulation.Model
import ksl.simulation.ModelElement
import java.io.StringWriter

/** Agent models for the overlay tests: one in a 3D volume and one on a flat floor, each with every overlay source. */
internal object OverlayFixtures {

    /** One agent in a 30 m cube flying at (1, 2, 3), a 3D flow field, and a 3D path and pulse reported at time 1. */
    class Volume(parent: ModelElement) : AgentModel(parent, "Volume") {
        val ctx: Context<Agent> = Context("flyers")
        val air: ContinuousVolume<Agent> = ContinuousVolume(ctx, 0.0..30.0, 0.0..30.0, 0.0..30.0, name = "air")
        val graph = VoxelGraph(3, 3, 3)
        val field = FlowField3D(graph, setOf(Voxel(0, 0, 0)), cellSize = 10.0, origin = Point3D(0.0, 0.0, 5.0))
        val flyer = Agent("flyer")
        private val report = EventActionIfc<Nothing> { reportAt() }

        override fun initialize() {
            super.initialize()
            ctx.add(flyer)
            air.placeAt(flyer, Point3D(5.0, 5.0, 5.0))
            val dynamics = Dynamics3D(air, mass = { 1.0 }, maxSpeed = 100.0, minSpeed = 0.0)
            dynamics.setVelocity(flyer, Point3D(1.0, 2.0, 3.0))
            ctx.attachDynamics(dynamics)
            ctx.attachFlowField("air", field)
            schedule(report, 1.0)
        }

        private fun reportAt() {
            reportPlannedPath3D("flyer", listOf(Point3D(5.0, 5.0, 5.0), Point3D(25.0, 25.0, 15.0)))
            reportMarkerPulse(Point3D(25.0, 25.0, 15.0), label = "drop")
        }
    }

    /** One agent on a 30 by 30 floor moving at (1, 2), a 2D flow field, and a 2D path and pulse reported at time 1. */
    class Floor(parent: ModelElement) : AgentModel(parent, "Floor") {
        val ctx: Context<Agent> = Context("walkers")
        val floor: ContinuousProjection<Agent> = ContinuousProjection(ctx, 0.0..30.0, 0.0..30.0, name = "floor")
        val field = FlowField(GridGraph(3, 3), setOf(Cell(0, 0)), cellSize = 10.0)
        val walker = Agent("walker")
        private val report = EventActionIfc<Nothing> { reportAt() }

        override fun initialize() {
            super.initialize()
            ctx.add(walker)
            floor.placeAt(walker, Point2D(5.0, 5.0))
            val dynamics = Dynamics(floor, mass = { 1.0 }, maxSpeed = 100.0, minSpeed = 0.0)
            dynamics.setVelocity(walker, Point2D(1.0, 2.0))
            ctx.attachDynamics(dynamics)
            ctx.attachFlowField("floor", field)
            schedule(report, 1.0)
        }

        private fun reportAt() {
            reportPlannedPath("walker", listOf(Point2D(5.0, 5.0), Point2D(25.0, 25.0)))
            reportMarkerPulse(25.0, 25.0, label = "drop")
        }
    }

    val ALL = OverlaySpec(velocities = true, forces = true, flowField = true, plannedPaths = true, markerPulses = true)

    /** Captures one replication of length 3 of the model [build] makes, with [overlays] and an optional [window]. */
    fun capture(overlays: OverlaySpec, window: CaptureWindow? = null, build: (Model) -> Unit): List<AnimationEvent> {
        val model = Model("Overlays", autoCSVReports = false)
        build(model)
        model.numberOfReplications = 1
        model.lengthOfReplication = 3.0
        val text = StringWriter()
        AnimationCapture(
            model, JsonLinesAnimationOutput(text), captureSpec = CaptureSpec(captureWindow = window), overlays = overlays
        ).use { model.simulate() }
        return text.toString().lines().drop(1).filter { it.isNotBlank() }.map { AnimationEvent.decodeFromLine(it) }
    }
}
