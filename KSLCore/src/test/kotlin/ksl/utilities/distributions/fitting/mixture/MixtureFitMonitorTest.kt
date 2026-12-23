package ksl.utilities.distributions.fitting.mixture

import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 *  A monitor reports progress and carries one stop request to every call and every inner refit that
 *  shares it.
 */
class MixtureFitMonitorTest {

    private val data = receptionDeskData(200)

    @Test
    @DisplayName("The first stop reason is kept and checking a stopped monitor throws with its stage")
    fun stopKeepsTheFirstReason() {
        val monitor = MixtureFitMonitor()
        assertFalse(monitor.isStopRequested)
        assertNull(monitor.stopReason)
        monitor.checkStop()
        monitor.requestStop("first")
        monitor.requestStop("second")
        assertTrue(monitor.isStopRequested)
        assertEquals("first", monitor.stopReason)
        val stopped = assertFailsWith<MixtureFitStoppedException> { monitor.forStage(MixtureFitStage.BOOTSTRAP).checkStop() }
        assertEquals(MixtureFitStage.BOOTSTRAP, stopped.stage)
        assertEquals("first", stopped.reason)
    }

    @Test
    @DisplayName("Derived monitors share the stop request; a stop-only monitor reports nothing")
    fun derivedMonitorsShareTheStop() {
        val monitor = MixtureFitMonitor()
        val stage = monitor.forStage(MixtureFitStage.FIT_ADEQUACY)
        val quiet = monitor.stopOnly(MixtureFitStage.FIT_ADEQUACY)
        assertTrue(stage.progress === monitor.progress)
        assertFalse(quiet.progress === monitor.progress)
        quiet.requestStop("from inside")
        assertTrue(monitor.isStopRequested)
        assertTrue(stage.isStopRequested)
    }

    @Test
    @DisplayName("A fit reports one event per count, with the best mixture of that count")
    fun fitReportsEachCount() {
        val monitor = MixtureFitMonitor()
        val events = mutableListOf<MixtureFitProgress>()
        monitor.progress.attach { events.add(it) }
        val results = MixtureModeler(data).fit(1..3, monitor = monitor)
        assertEquals(listOf(1, 2, 3), events.map { it.numComponents })
        assertEquals(listOf(1, 2, 3), events.map { it.completedUnits })
        assertTrue(events.all { it.stage == MixtureFitStage.FIT && it.totalUnits == 3 })
        for (event in events) {
            assertEquals(results.bestByNumComponents()[event.numComponents]?.criterionValue, event.bestForCount?.criterionValue)
        }
    }

    @Test
    @DisplayName("A stop requested during a fit ends it at the next check")
    fun stopEndsAFit() {
        val monitor = MixtureFitMonitor()
        monitor.progress.attach { if (it.completedUnits == 1) monitor.requestStop("enough") }
        val stopped = assertFailsWith<MixtureFitStoppedException> { MixtureModeler(data).fit(1..4, monitor = monitor) }
        assertEquals(MixtureFitStage.FIT, stopped.stage)
        assertEquals("enough", stopped.reason)
    }

    @Test
    @DisplayName("A bootstrap reports each resample and its inner fits report nothing")
    fun bootstrapReportsResamplesOnly() {
        val modeler = MixtureModeler(data)
        val baseline = modeler.fit(1..2)
        val monitor = MixtureFitMonitor()
        val events = mutableListOf<MixtureFitProgress>()
        monitor.progress.attach { events.add(it) }
        modeler.bootstrapComponentCount(baseline, numBootstrapSamples = 4, streamNum = 3, monitor = monitor)
        assertEquals(4, events.size)
        assertTrue(events.all { it.stage == MixtureFitStage.BOOTSTRAP })
        assertEquals(listOf(1, 2, 3, 4), events.map { it.replicate })
    }

    @Test
    @DisplayName("A stop requested during a bootstrap ends it, naming the bootstrap")
    fun stopEndsABootstrap() {
        val modeler = MixtureModeler(data)
        val baseline = modeler.fit(1..2)
        val monitor = MixtureFitMonitor()
        monitor.progress.attach { if (it.completedUnits == 2) monitor.requestStop("enough") }
        val stopped = assertFailsWith<MixtureFitStoppedException> {
            modeler.bootstrapComponentCount(baseline, numBootstrapSamples = 10, streamNum = 3, monitor = monitor)
        }
        assertEquals(MixtureFitStage.BOOTSTRAP, stopped.stage)
        assertNotNull(monitor.stopReason)
    }

    @Test
    @DisplayName("The modality analysis reports each sample and ends with all of them done")
    fun modalityReportsEachSample() {
        val monitor = MixtureFitMonitor()
        val events = mutableListOf<MixtureFitProgress>()
        monitor.progress.attach { events.add(it) }
        MixtureModeler(data).assessModality(numBootstrapSamples = 5, streamNumber = 2, monitor = monitor)
        assertTrue(events.all { it.stage == MixtureFitStage.MODALITY })
        assertEquals(listOf(1, 2, 3, 4, 5), events.map { it.completedUnits })
        assertEquals(listOf(1, 2, 3, 4, 5), events.map { it.replicate })
    }
}
