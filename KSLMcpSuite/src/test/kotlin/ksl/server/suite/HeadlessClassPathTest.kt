package ksl.server.suite

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse

/**
 *  The suite server runs on machines with no display, so its class path must not carry lets-plot's display
 *  frontend (the Batik one), whose static initializer probes for a display and throws without one. This module's
 *  class path is the shipped server's: it includes the MCP, search and service modules, so a dependency any of
 *  them adds that brings the frontend back fails here.
 */
class HeadlessClassPathTest {

    @Test
    @DisplayName("the lets-plot display frontend is not on the suite server's class path")
    fun displayFrontendIsAbsent() {
        val present = runCatching {
            Class.forName(
                "org.jetbrains.letsPlot.batik.plot.component.PlotViewerWindowBatik",
                false,
                javaClass.classLoader
            )
        }.isSuccess
        assertFalse(present, "the lets-plot Batik frontend is on the class path; it fails on a headless JVM")
    }
}
