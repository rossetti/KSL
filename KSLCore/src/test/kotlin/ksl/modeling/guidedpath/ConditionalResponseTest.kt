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

package ksl.modeling.guidedpath

import ksl.modeling.agv.AgvSystem
import ksl.simulation.CatalogValidation
import ksl.simulation.ConditionalResponse
import ksl.simulation.Model
import ksl.simulation.ModelCatalog
import ksl.simulation.ModelElement
import ksl.simulation.NominatedOutput
import ksl.simulation.SettingCondition
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The responses a guide-path space creates only under a setting are listed in the descriptor with that setting. */
class ConditionalResponseTest {

    private fun network(): GuidedPathNetwork = GuidedPathNetwork.builder("Line")
        .link("AB", "A", "B", length = 24.0, zoneLength = 12.0)
        .build()

    private fun byName(m: Model): Map<String, ConditionalResponse> =
        m.modelDescriptor().conditionalResponses!!.associateBy { it.name }

    @Test
    @DisplayName("With the default policy, TimeToDeadlock is listed as present under END_REPLICATION")
    fun deadlockResponseListed() {
        val m = Model("Conditional", autoCSVReports = false)
        GuidedPathTransportSystem(m, network(), name = "Sys")
        val d = m.modelDescriptor()
        assertTrue("Sys:TimeToDeadlock" !in d.responseNames)
        assertEquals(
            listOf(SettingCondition("Sys.deadlockPolicyName", textValue = "END_REPLICATION")),
            byName(m).getValue("Sys:TimeToDeadlock").presentWhen
        )
    }

    @Test
    @DisplayName("Statistics switched on by the builder are both responses and conditional responses")
    fun switchedOnStatisticsAreListedBothWays() {
        val m = Model("Conditional", autoCSVReports = false)
        GuidedPathTransportSystem(m, network(), collectLinkStatistics = true, collectZoneStatistics = true, name = "Sys")
        val d = m.modelDescriptor()
        val conditional = byName(m)
        for (name in listOf("Sys:AB:Utilization", "Sys:AB:NumZonesCovered", "Sys:A:IntersectionCovered", "Sys:AB_Zone1:ZoneCovered")) {
            assertTrue(name in conditional, "$name is listed as conditional; listed: ${conditional.keys}")
        }
        for (name in conditional.keys.filter { !it.endsWith("TimeToDeadlock") }) {
            assertTrue(name in d.responseNames, "$name exists under the builder's settings; responses: ${d.responseNames.filter { it.startsWith("Sys") }}")
        }
        assertEquals(listOf(SettingCondition("Sys.collectZoneStatistics", numericValue = 1.0)),
            conditional.values.first { it.name.endsWith(":ZoneCovered") }.presentWhen)
    }

    @Test
    @DisplayName("An AGV system's responses appear once, with its own key and its space's")
    fun agvSystemListsBothKeys() {
        val m = Model("Conditional", autoCSVReports = false)
        AgvSystem(m, network(), name = "Agv")
        val entry = byName(m).getValue("Agv:Space:TimeToDeadlock")
        assertEquals(
            setOf("Agv.deadlockPolicyName", "Agv:Space.deadlockPolicyName"),
            entry.presentWhen.map { it.controlKey }.toSet()
        )
        assertEquals(1, m.modelDescriptor().conditionalResponses!!.count { it.name == "Agv:Space:TimeToDeadlock" })
    }

    @Test
    @DisplayName("A conditional response can be nominated as an output: the builder, validation and sanitize accept it")
    fun conditionalOutputNominated() {
        val m = Model("Conditional", autoCSVReports = false)
        GuidedPathTransportSystem(m, network(), name = "Sys")
        m.curateCatalog { output("Sys:TimeToDeadlock") }
        val d = m.modelDescriptor()
        assertTrue(d.catalog!!.nominatedOutputs.any { it.name == "Sys:TimeToDeadlock" }, "the builder accepts it")
        val catalog = ModelCatalog(nominatedOutputs = listOf(NominatedOutput("Sys:TimeToDeadlock")))
        val problems = CatalogValidation.validate(catalog, d)
        assertEquals(CatalogValidation.Severity.WARNING, problems.single().severity)
        assertTrue(problems.single().message.contains("Sys.deadlockPolicyName"), problems.single().message)
        assertEquals(catalog, CatalogValidation.sanitize(catalog, d))
    }

    @Test
    @DisplayName("A setting excluded from the controls makes no response conditional, and the descriptor still builds")
    fun excludedSettingIsNotACondition() {
        val m = Model("Conditional", autoCSVReports = false)
        val sys = GuidedPathTransportSystem(m, network(), collectZoneStatistics = true, name = "Sys")
        sys.excludeControls(GuidedPathSpace::deadlockPolicyName, GuidedPathSpace::collectZoneStatistics)
        val conditional = byName(m)
        assertTrue("Sys:TimeToDeadlock" !in conditional, "listed: ${conditional.keys}")
        assertTrue(conditional.keys.none { it.endsWith(":ZoneCovered") }, "listed: ${conditional.keys}")
        assertTrue(conditional.keys.any { it.endsWith(":IntersectionCovered") }, "the link statistics stay conditional")
        val agv = Model("ConditionalAgv", autoCSVReports = false)
        val system = AgvSystem(agv, network(), name = "Agv")
        system.excludeControls(AgvSystem::deadlockPolicyName)
        val entry = byName(agv).getValue("Agv:Space:TimeToDeadlock")
        assertEquals(listOf("Agv:Space.deadlockPolicyName"), entry.presentWhen.map { it.controlKey })
    }

    private class Holder(parent: ModelElement) : ModelElement(parent, "Holder") {
        fun keyOf(property: String): String = controlKeyOf(property)
    }

    @Test
    @DisplayName("controlKeyOf refuses a property that is not one of the element's controls")
    fun controlKeyOfUnknownProperty() {
        val m = Model("Conditional", autoCSVReports = false)
        val h = Holder(m)
        val e = assertThrows<IllegalArgumentException> { h.keyOf("nothing") }
        assertTrue(e.message!!.contains("nothing"))
    }
}
