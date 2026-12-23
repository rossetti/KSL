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
package ksl.modeling.spatial

import ksl.animation.AnimationEvent
import ksl.animation.AnimationSink
import ksl.examples.book.chapter7.PaintingFlowLineWithAgvs
import ksl.examples.general.guidedpath.SimpleAgvNetwork
import ksl.modeling.agv.AgvSystem
import ksl.modeling.agv.AgvVehicle
import ksl.modeling.entity.ProcessModel
import ksl.modeling.fleet.FreePathFleet
import ksl.modeling.fleet.FreePathVehicle
import ksl.modeling.guidedpath.TransporterPlacement
import ksl.modeling.variable.RandomVariable
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.DUniformRV
import ksl.utilities.random.rvariable.ExponentialRV
import ksl.utilities.random.rvariable.UniformRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 *  Three vehicle models with no speed policy, movement listener, extra gate or mover register: a guide path
 *  served by guided transporters, a free-path fleet on a plane, and a fleet of AGVs. Each run is pinned by every
 *  response and counter at full precision and by the number of trace events of each kind, so a change to the
 *  movement engines that moves anything for a model that uses none of the hooks fails here.
 *
 *  The pins are in `src/test/resources/characterization/no-hooks.txt`. Run with `-Dksl.updatePins=true` to write
 *  them, only for a change of results that is intended and understood.
 */
class NoHooksCharacterizationTest {

    private class CountingSink : AnimationSink {
        val counts = sortedMapOf<String, Int>()
        override val isActive: Boolean = true
        override fun emit(event: AnimationEvent) {
            val kind = event::class.simpleName ?: "?"
            counts[kind] = (counts[kind] ?: 0) + 1
        }
    }

    /** A free-path fleet of three vans carrying loads between four places on a plane. */
    private class Yard(parent: ModelElement) : ProcessModel(parent, "Yard") {
        val plane = Euclidean2DPlane()
        val names = listOf("Depot", "Press", "Paint", "Ship")
        val places = listOf(
            plane.Point(0.0, 0.0, names[0]),
            plane.Point(100.0, 0.0, names[1]),
            plane.Point(100.0, 100.0, names[2]),
            plane.Point(0.0, 100.0, names[3])
        )

        init {
            spatialModel = plane
        }

        val fleet = FreePathFleet(this, plane, places, name = "Fleet")
        val vans = (1..3).map { i ->
            FreePathVehicle(fleet, names[i - 1], UniformRV(8.0, 12.0, 10 + i), name = "Van$i", stepSize = 5.0)
        }
        private val between = RandomVariable(this, ExponentialRV(6.0, 1), "Between")
        private val origin = RandomVariable(this, DUniformRV(0, 3, 2), "Origin")
        private val offset = RandomVariable(this, DUniformRV(1, 3, 3), "Offset")

        inner class Load : Entity() {
            val p = process(isDefaultProcess = true) {
                val o = origin.value.toInt()
                val d = (o + offset.value.toInt()) % 4
                currentLocation = fleet.space.requireLocation(names[o])
                transportByFleet(fleet, names[d], origin = names[o])
            }
        }

        inner class Arrivals : Entity() {
            val p = process(isDefaultProcess = true) {
                while (true) {
                    delay(between)
                    activate(Load().p)
                }
            }
        }

        override fun initialize() {
            activate(Arrivals().p)
        }
    }

    /** Two AGVs carrying parts from an entry station to an exit station. */
    private class AgvShop(parent: ModelElement) : ProcessModel(parent, "AgvShop") {
        val network = SimpleAgvNetwork.create()

        init {
            spatialModel = network
        }

        val agv = AgvSystem(this, network, name = "Agv")
        val carts = listOf(SimpleAgvNetwork.AGV1_HOME, SimpleAgvNetwork.AGV2_HOME).mapIndexed { i, home ->
            AgvVehicle(agv, TransporterPlacement.At(home), UniformRV(8.0, 12.0, 20 + i), name = "Cart${i + 1}")
                .apply { homeBase = home }
        }
        private val between = RandomVariable(this, ExponentialRV(40.0, 1), "Between")

        inner class Part : Entity() {
            val p = process(isDefaultProcess = true) {
                currentLocation = network.requireLocation(SimpleAgvNetwork.ENTRY_STATION)
                transportByFleet(agv, SimpleAgvNetwork.EXIT_STATION, origin = SimpleAgvNetwork.ENTRY_STATION)
            }
        }

        inner class Arrivals : Entity() {
            val p = process(isDefaultProcess = true) {
                while (true) {
                    delay(between)
                    activate(Part().p)
                }
            }
        }

        override fun initialize() {
            activate(Arrivals().p)
        }
    }

    private fun run(name: String, length: Double, build: (Model) -> Unit): List<String> {
        val m = Model("NoHooks$name", autoCSVReports = false)
        build(m)
        val sink = CountingSink()
        m.animationSink = sink
        m.numberOfReplications = 3
        m.lengthOfReplication = length
        m.simulate()
        val lines = mutableListOf<String>()
        for (r in m.responses.sortedBy { it.name }) {
            val s = r.acrossReplicationStatistic
            lines.add("$name|response|${r.name}|${s.count}|${s.average}")
        }
        for (c in m.counters.sortedBy { it.name }) {
            val s = c.acrossReplicationStatistic
            lines.add("$name|counter|${c.name}|${s.count}|${s.average}")
        }
        for ((kind, n) in sink.counts) lines.add("$name|events|$kind|$n")
        return lines
    }

    private fun allLines(): List<String> =
        run("Guided", 2000.0) { PaintingFlowLineWithAgvs(it, numAgvs = 3) } +
            run("FreePath", 2000.0) { Yard(it) } +
            run("Agv", 2000.0) { AgvShop(it) }

    @Test
    @DisplayName("Guided, free-path and fleet models that use no movement hook give their pinned results and traces")
    fun noHooksMeansNoChange() {
        val pins = File("src/test/resources/characterization/no-hooks.txt")
        val actual = allLines()
        if (System.getProperty("ksl.updatePins") == "true") {
            pins.parentFile.mkdirs()
            pins.writeText(actual.joinToString("\n", postfix = "\n"))
            return
        }
        assertTrue(pins.exists(), "no pins at ${pins.path}; run with -Dksl.updatePins=true to make them")
        val expected = pins.readLines().filter { it.isNotBlank() }
        assertEquals(expected.joinToString("\n"), actual.joinToString("\n"))
    }
}
