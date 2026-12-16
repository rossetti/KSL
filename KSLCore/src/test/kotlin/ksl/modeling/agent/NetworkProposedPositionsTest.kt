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
import org.junit.jupiter.api.Test
import java.io.StringWriter
import kotlin.test.assertTrue

/**
 *  A network projection has no positions of its own, so the positions its trace event gives are KSL's
 *  proposal, and the event says so, at the replication start and at a capture window's start.
 */
class NetworkProposedPositionsTest {

    private class Friends(parent: ModelElement) : AgentModel(parent, "Friends") {
        val context: Context<Agent> = Context("people")
        val net: NetworkProjection<Agent> = NetworkProjection(context)
        val a = Agent("a")
        val b = Agent("b")
        val c = Agent("c")

        override fun initialize() {
            super.initialize()
            for (p in listOf(a, b, c)) context.add(p)
            net.connect(a, b)
            net.connect(b, c)
        }
    }

    private fun networkEvents(window: CaptureWindow?): List<AnimationEvent.NetworkDefined> {
        val model = Model("ProposedPositions", autoCSVReports = false)
        Friends(model)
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
    fun aCapturedNetworksPositionsAreMarkedProposed() {
        val live = networkEvents(window = null)
        assertTrue(live.isNotEmpty())
        assertTrue(live.all { it.positionsProposed })
        val windowed = networkEvents(window = CaptureWindow(5.0, 20.0))
        assertTrue(windowed.isNotEmpty())
        assertTrue(windowed.all { it.positionsProposed && it.simTime >= 5.0 })
    }
}
