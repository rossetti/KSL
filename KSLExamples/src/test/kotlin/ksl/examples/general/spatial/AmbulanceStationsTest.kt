package ksl.examples.general.spatial

import ksl.simulation.Model
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 *  The ambulance example on small cases worked by hand, with ten minutes on scene and calls placed at set times.
 *  Station A is 2 miles from zone 1 and 8 from zone 2; station B is 7 from zone 1 and 3 from zone 2; the stations are
 *  6 apart. Ambulances drive a mile a minute.
 */
class AmbulanceStationsTest {

    private fun run(atA: Int, atB: Int, calls: (AmbulanceStations) -> Unit): AmbulanceStations {
        val m = Model("Ambulances${System.nanoTime()}", autoCSVReports = false)
        val a = AmbulanceStations(m, atA, atB, spaces = 3, callArrivals = null, onScene = ConstantRV(10.0))
        calls(a)
        m.numberOfReplications = 1
        m.lengthOfReplication = 100.0
        m.simulate()
        return a
    }

    @Test
    @DisplayName("Each call takes from the closest station that has an ambulance")
    fun closestStationWithAnAmbulance() {
        // at 0 a zone 1 call takes A1 from A, 2 away; at 1 another finds A empty and takes B1, 7 away
        val a = run(1, 1) { it.placeCall(0.0, it.zone1); it.placeCall(1.0, it.zone1) }
        assertEquals(4.5, a.responseTime.acrossReplicationStatistic.average, 1.0e-12)
        assertEquals(0.0, a.relocations.acrossReplicationStatistic.average, 0.0)
    }

    @Test
    @DisplayName("An emptied station gets an ambulance relocated from a station that has two")
    fun relocationFillsAnEmptiedStation() {
        // at 0 a zone 2 call takes B1 (3 away) and empties B, so A1 is relocated, reaching B at 6;
        // at 1 a zone 2 call finds B empty and takes A2 from A (8 away); at 7 one takes A1 at B (3 away)
        val a = run(2, 1) {
            it.placeCall(0.0, it.zone2)
            it.placeCall(1.0, it.zone2)
            it.placeCall(7.0, it.zone2)
        }
        assertEquals(14.0 / 3.0, a.responseTime.acrossReplicationStatistic.average, 1.0e-12)
        assertEquals(1.0, a.relocations.acrossReplicationStatistic.average, 0.0)
    }
}
