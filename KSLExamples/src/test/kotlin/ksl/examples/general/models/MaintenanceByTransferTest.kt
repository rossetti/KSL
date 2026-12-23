package ksl.examples.general.models

import ksl.simulation.Model
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** The maintenance example on cases worked by hand: inspections at 60 and 120, fifteen minutes of maintenance. */
class MaintenanceByTransferTest {

    private fun run(between: Double, service: Double, length: Double = 130.0): MaintenanceByTransfer {
        val m = Model("Maintenance${System.nanoTime()}", autoCSVReports = false)
        val a = MaintenanceByTransfer(m, ConstantRV(between), ConstantRV(service), 60.0, 15.0)
        m.numberOfReplications = 2
        m.lengthOfReplication = length
        m.simulate()
        return a
    }

    @Test
    @DisplayName("With the machines idle, each inspection moves one to maintenance and back")
    fun idleMachinesAreMaintained() {
        // no job arrives before the end; the inspections at 60 and 120 find M1 idle, and it is back at 75 and 135
        val a = run(between = 1.0e6, service = 1.0, length = 140.0)
        assertEquals(2.0, a.maintained.acrossReplicationStatistic.average, 0.0)
        assertEquals(0.0, a.skipped.acrossReplicationStatistic.average, 0.0)
    }

    @Test
    @DisplayName("With every machine busy, the inspection is skipped")
    fun busyMachinesAreNotMoved() {
        // jobs arrive at 1, 2, 3, ... and each holds a machine for 200, so all three are busy from 3 on
        val a = run(between = 1.0, service = 200.0)
        assertEquals(0.0, a.maintained.acrossReplicationStatistic.average, 0.0)
        assertEquals(2.0, a.skipped.acrossReplicationStatistic.average, 0.0)
    }
}
