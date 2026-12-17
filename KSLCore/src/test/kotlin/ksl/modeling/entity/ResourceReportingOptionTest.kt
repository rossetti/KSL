package ksl.modeling.entity

import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.guidedpath.GuidedPathTransportSystem
import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.guidedpath.TransporterPlacement
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.MovableResource
import ksl.modeling.spatial.MovableResourceWithQ
import ksl.modeling.variable.DefaultReportingOptionIfc
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A resource's `defaultReportingOption` reaches every statistic of the resource's own, and of its own queue:
 * false hides them all, true gives back each one's own choice. The state statistics report only when the
 * state reporting option is true as well.
 */
class ResourceReportingOptionTest {

    private val defaults = listOf("InstantaneousUtil", "NumBusyUnits", "ScheduledUtil", "SeizeCount")
    private val states = listOf("NumActiveUnits", "PTimeInactive", "PTimeIdle", "PTimeBusy")

    private fun shown(m: Model, name: String): Boolean =
        (m.getModelElement(name) as DefaultReportingOptionIfc).defaultReportingOption

    private fun shownOf(m: Model, prefix: String, stats: List<String>): List<Boolean> =
        stats.map { shown(m, "$prefix:$it") }

    @Test
    fun falseHidesEveryStatisticOfTheResource() {
        val m = Model("RRO1", autoCSVReports = false)
        val r = Resource(m, name = "R")
        r.defaultReportingOption = false
        assertEquals(List(4) { false }, shownOf(m, "R", defaults))
        assertEquals(List(4) { false }, shownOf(m, "R", states))
    }

    @Test
    fun failureStatisticsAreHiddenWhetherDeclaredBeforeOrAfter() {
        val m = Model("RRO2", autoCSVReports = false)
        val before = Resource(m, name = "Before")
        before.defaultReportingOption = false
        before.collectFailureStatistics()
        val after = Resource(m, name = "After")
        after.collectFailureStatistics()
        after.defaultReportingOption = false
        for (p in listOf("Before", "After")) {
            assertFalse(shown(m, "$p:PTimeFailed"), p)
            assertFalse(shown(m, "$p:NumFailures"), p)
        }
    }

    @Test
    fun aScheduleDoesNotTurnTheStateStatisticsOnForAHiddenResource() {
        val m = Model("RRO3", autoCSVReports = false)
        val r = Resource(m, name = "R")
        r.defaultReportingOption = false
        r.useSchedule(CapacitySchedule(m, 0.0, name = "S"), CapacityChangeRule.IGNORE)
        assertEquals(List(4) { false }, shownOf(m, "R", states))
    }

    @Test
    fun replacingAScheduleKeepsTheStateStatisticsOn() {
        val m = Model("RRO4", autoCSVReports = false)
        val r = Resource(m, name = "R")
        r.useSchedule(CapacitySchedule(m, 0.0, name = "A"), CapacityChangeRule.IGNORE)
        r.useSchedule(CapacitySchedule(m, 0.0, name = "B"), CapacityChangeRule.IGNORE)
        assertTrue(r.stateReportingOption)
        assertEquals(List(4) { true }, shownOf(m, "R", states))
    }

    @Test
    fun trueGivesBackTheDefaultsAndLeavesTheStateStatisticsAsTheyWere() {
        val m = Model("RRO5", autoCSVReports = false)
        val plain = Resource(m, name = "Plain")
        plain.defaultReportingOption = false
        plain.defaultReportingOption = true
        assertEquals(List(4) { true }, shownOf(m, "Plain", defaults))
        assertEquals(List(4) { false }, shownOf(m, "Plain", states))

        val scheduled = Resource(m, name = "Scheduled")
        scheduled.useSchedule(CapacitySchedule(m, 0.0, name = "S"), CapacityChangeRule.IGNORE)
        scheduled.defaultReportingOption = false
        scheduled.defaultReportingOption = true
        assertEquals(List(4) { true }, shownOf(m, "Scheduled", states))
    }

    @Test
    fun aStatisticHiddenOnItsOwnStaysHidden() {
        val m = Model("RRO6", autoCSVReports = false)
        val r = Resource(m, name = "R")
        (m.getModelElement("R:SeizeCount") as DefaultReportingOptionIfc).defaultReportingOption = false
        r.defaultReportingOption = false
        r.defaultReportingOption = true
        assertFalse(shown(m, "R:SeizeCount"))
        assertTrue(shown(m, "R:NumBusyUnits"))
    }

    @Test
    fun aResourceWithAQueueHidesItsQueueAndItsWip() {
        val m = Model("RRO7", autoCSVReports = false)
        val r = ResourceWithQ(m, name = "R")
        r.defaultReportingOption = false
        assertEquals(List(4) { false }, shownOf(m, "R", defaults))
        assertFalse(shown(m, "R:WIP"))
        assertFalse(shown(m, "R:Q:NumInQ"))
        assertFalse(shown(m, "R:Q:TimeInQ"))
    }

    /** A queue given to a resource is not the resource's to hide, so resources sharing one cannot fight over it. */
    @Test
    fun aQueueGivenToAResourceIsLeftToWhoeverMadeIt() {
        val m = Model("RRO10", autoCSVReports = false)
        val q = RequestQ(m, "Shared")
        val r1 = ResourceWithQ(m, name = "R1", queue = q)
        val r2 = ResourceWithQ(m, name = "R2", queue = q)
        r1.defaultReportingOption = false
        r2.defaultReportingOption = false
        assertTrue(shown(m, "Shared:NumInQ"))
        assertFalse(shown(m, "R1:WIP"))
        q.defaultReportingOption = false
        r1.defaultReportingOption = true
        r2.defaultReportingOption = true
        assertFalse(shown(m, "Shared:NumInQ"))
        // its own queue's statistics are restored one by one
        val own = ResourceWithQ(m, name = "Own")
        (m.getModelElement("Own:Q:TimeInQ") as DefaultReportingOptionIfc).defaultReportingOption = false
        own.defaultReportingOption = false
        own.defaultReportingOption = true
        assertTrue(shown(m, "Own:Q:NumInQ"))
        assertFalse(shown(m, "Own:Q:TimeInQ"))
    }

    @Test
    fun aMovableResourceHidesItsOwnStatisticsButNotItsHomeBaseQueue() {
        val m = Model("RRO8", autoCSVReports = false)
        val plane = Euclidean2DPlane()
        val a = plane.Point(0.0, 0.0, "A")
        val r = MovableResourceWithQ(m, a, ConstantRV(1.0), name = "MR")
        val own = listOf("FracTimeMoving", "FracTimeTransporting", "FracTimeMovingEmpty", "WIP", "Q:NumInQ", "Q:TimeInQ")
        r.defaultReportingOption = false
        assertEquals(List(own.size) { false }, shownOf(m, "MR", own))
        r.defaultReportingOption = true
        assertEquals(List(own.size) { true }, shownOf(m, "MR", own))
        // governed by its own function, whatever the resource's option does
        r.homeQStatistics(true)
        r.defaultReportingOption = false
        assertTrue(shown(m, "MR:HomeBaseQ:NumInQ"))
        r.homeQStatistics(false)
        r.defaultReportingOption = true
        assertFalse(shown(m, "MR:HomeBaseQ:NumInQ"))
        val plain = MovableResource(m, a, ConstantRV(1.0), name = "Plain")
        plain.defaultReportingOption = false
        assertFalse(shown(m, "Plain:FracTimeMoving"))
    }

    @Test
    fun aGuidedTransporterHidesItsOwnStatistics() {
        val m = Model("RRO9", autoCSVReports = false)
        val net = GuidedPathNetwork.builder("Line")
            .link("AB", "A", "B", length = 10.0, zoneLength = 10.0)
            .link("BA", "B", "A", length = 10.0, zoneLength = 10.0)
            .build()
        val holder = object : ModelElement(m, "Holder") {}
        val sys = GuidedPathTransportSystem(holder, net, name = "Sys")
        val t = GuidedTransporter(sys, TransporterPlacement.At("A"), ConstantRV(1.0), name = "T", loadCapacity = 2)
        t.defaultReportingOption = false
        val own = listOf(
            "FracTimeMoving", "FracTimeTransporting", "FracTimeMovingEmpty", "FracTimeBlocked",
            "FracTimeInStagingQueue", "NumTimesBlocked", "NumLoadsAboard", "CapacityUtilization",
            "FracTimeAtCapacity", "LoadsPerLoadedMove"
        )
        assertEquals(List(own.size) { false }, shownOf(m, "T", own))
        assertEquals(List(4) { false }, shownOf(m, "T", defaults))
    }
}
