package ksl.modeling.station

import ksl.modeling.entity.CapacitySchedule
import ksl.simulation.Model
import ksl.utilities.random.rvariable.ExponentialRV
import ksl.utilities.random.rvariable.UniformRV
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Seeded runs of a station whose resource has no schedule or failures (an [SResource]), a
 * schedule only (an [SResourceWithSchedule]), each failure clock under each failure effect, and
 * a schedule with failures (an [SResourceWithFailures]). Every response and counter of each run
 * is compared, by name and exactly, with recorded values, so any change to what these resources
 * report, or to the event sequence behind it, shows here. Set the environment variable
 * `KSL_RECORD_CHARACTERIZATION` to record the values afresh after an intended change.
 */
class SResourceCharacterizationTest {

    enum class Case { PLAIN, SCHEDULE, TIME_PREEMPT, TIME_FINISH, COUNT_PREEMPT, COUNT_FINISH,
        OPERATING_PREEMPT, OPERATING_FINISH, SCHEDULE_TIME_PREEMPT, SCHEDULE_COUNT_FINISH }

    private fun run(case: Case): Map<String, Double> {
        val m = Model("Char_${case.name}", autoCSVReports = false)
        val net = StationNetwork(m, "Net")
        val exit = net.sink("Exit")
        val resourceName = "${net.name}:Server:R"
        val resource: SResource? = when (case) {
            Case.PLAIN -> null
            Case.SCHEDULE -> SResourceWithSchedule(net, 2, resourceName)
            else -> SResourceWithFailures(net, 2, resourceName)
        }
        val server = net.singleQStation("Server", ExponentialRV(1.6, 2), capacity = 2, nextReceiver = exit, resource = resource)
        val withSchedule = case == Case.SCHEDULE || case == Case.SCHEDULE_TIME_PREEMPT || case == Case.SCHEDULE_COUNT_FINISH
        if (withSchedule) {
            val schedule = CapacitySchedule(m, repeatable = true)
            schedule.addItem(capacity = 2, duration = 100.0)
            schedule.addItem(capacity = 0, duration = 15.0)
            schedule.addItem(capacity = 3, duration = 60.0)
            (resource as SResourceWithSchedule).useSchedule(schedule)
        }
        val failing = resource as? SResourceWithFailures
        when (case) {
            Case.TIME_PREEMPT, Case.TIME_FINISH, Case.SCHEDULE_TIME_PREEMPT ->
                failing!!.useTimeBasedFailures(ExponentialRV(40.0, 3), UniformRV(2.0, 6.0, 4))
            Case.COUNT_PREEMPT, Case.COUNT_FINISH, Case.SCHEDULE_COUNT_FINISH ->
                failing!!.useCountBasedFailures(UniformRV(10.0, 30.0, 3), UniformRV(2.0, 6.0, 4))
            Case.OPERATING_PREEMPT, Case.OPERATING_FINISH ->
                failing!!.useOperatingTimeBasedFailures(ExponentialRV(30.0, 3), UniformRV(2.0, 6.0, 4))
            else -> {}
        }
        if (case == Case.TIME_FINISH || case == Case.COUNT_FINISH || case == Case.OPERATING_FINISH ||
            case == Case.SCHEDULE_COUNT_FINISH
        ) {
            failing!!.failureEffect = FailureEffect.FINISH_THEN_FAIL
        }
        net.source("Arrivals", ExponentialRV(1.0, 1), firstReceiver = server)
        m.numberOfReplications = 5
        m.lengthOfReplication = 2000.0
        m.simulate()
        val values = sortedMapOf<String, Double>()
        for (r in m.responses) values[r.name] = r.acrossReplicationStatistic.average
        for (c in m.counters) values[c.name] = c.acrossReplicationStatistic.average
        return values
    }

    @Test
    fun recordOrCompare() {
        val file = Paths.get("src/test/resources/ksl/modeling/station/sresource-characterization.txt")
        if (System.getenv("KSL_RECORD_CHARACTERIZATION") != null) {
            Files.createDirectories(file.parent)
            val lines = Case.entries.flatMap { case -> run(case).map { (name, v) -> "${case.name}|$name|$v" } }
            Files.write(file, lines)
            return
        }
        val recorded = Files.readAllLines(file).map { it.split("|") }
            .groupBy({ it[0] }, { it[1] to it[2].toDouble() })
        for (case in Case.entries) {
            val expected = recorded.getValue(case.name).toMap()
            val actual = run(case)
            assertEquals(expected.keys, actual.keys) { "$case responses" }
            for ((name, value) in actual) {
                assertEquals(expected.getValue(name), value, 0.0) { "$case $name" }
            }
        }
        assertTrue(recorded.keys == Case.entries.map { it.name }.toSet())
    }
}
