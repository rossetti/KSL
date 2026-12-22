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
import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.StringWriter
import kotlin.test.assertTrue

/** A network's trace event says whether its edges have a direction, at the replication start and a window's start. */
class NetworkDirectedTraceTest {

    private class Links(parent: ModelElement, directed: Boolean) : AgentModel(parent, "Links") {
        val context: Context<Agent> = Context("people")
        val net: NetworkProjection<Agent> = NetworkProjection(context, directed = directed)
        val a = Agent("a")
        val b = Agent("b")

        override fun initialize() {
            super.initialize()
            context.add(a)
            context.add(b)
            net.connect(a, b)
        }
    }

    private fun networkEvents(directed: Boolean, window: CaptureWindow?): List<AnimationEvent.NetworkDefined> {
        val model = Model("Directed", autoCSVReports = false)
        Links(model, directed)
        model.numberOfReplications = 1
        model.lengthOfReplication = 20.0
        val text = StringWriter()
        AnimationCapture(model, JsonLinesAnimationOutput(text), captureSpec = CaptureSpec(captureWindow = window))
            .use { model.simulate() }
        return text.toString().lines().drop(1).filter { it.isNotBlank() }
            .map { AnimationEvent.decodeFromLine(it) }
            .filterIsInstance<AnimationEvent.NetworkDefined>()
    }

    @Test
    @DisplayName("A directed projection writes directed true, and an undirected one false")
    fun directionIsWritten() {
        for (window in listOf(null, CaptureWindow(5.0, 20.0))) {
            val directed = networkEvents(true, window)
            assertTrue(directed.isNotEmpty() && directed.all { it.directed }, "window $window")
            val undirected = networkEvents(false, window)
            assertTrue(undirected.isNotEmpty() && undirected.none { it.directed }, "window $window")
        }
    }
}
