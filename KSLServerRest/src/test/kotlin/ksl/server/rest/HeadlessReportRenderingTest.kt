/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.server.rest

import ksl.utilities.io.plotting.PlotIfc
import ksl.utilities.io.plotting.ScatterPlot
import ksl.app.single.results.TraceManifest
import ksl.examples.book.appendixD.GIGcQueue
import ksl.observers.ResponseTrace
import ksl.observers.welch.WelchFileObserver
import ksl.service.capability.report.ReportArtifactService
import ksl.service.capability.report.ReportRequest
import ksl.service.capability.report.TraceReport
import ksl.service.capability.report.WelchReport
import ksl.simulation.Model
import ksl.utilities.io.OutputDirectory
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertTrue

/**
 * The server renders reports and plots on a headless JVM, with no display. KSLCore brings no lets-plot
 * display frontend (the Batik one, whose static initializer probes for a display and throws without one), so
 * Welch and trace reports render, and a plot saves as PNG through lets-plot's AWT platform module.
 *
 * `java.awt.headless=true` is forced before any lets-plot class loads (the server's production target is
 * headless), and the test asserts the display frontend's class is absent, so it fails if a dependency change
 * brings the frontend back onto the class path. The build's headless test task also runs this class in a JVM
 * started headless.
 */
class HeadlessReportRenderingTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun forceHeadless() {
            System.setProperty("java.awt.headless", "true")
            check(GraphicsEnvironment.isHeadless()) { "could not force headless mode for the test fork" }
        }
    }

    private fun runCapture(outDir: Path) {
        val m = Model("HeadlessServerReportModel", autoCSVReports = false)
        m.outputDirectory = OutputDirectory(outDir, "kslOutput.txt")
        m.numberOfReplications = 3
        m.lengthOfReplication = 2000.0
        GIGcQueue(m, numServers = 1, name = "Q")
        val observers = listOf<AutoCloseable>(
            WelchFileObserver(m.response("System Time")!!, 1.0),
            ResponseTrace(m.response("System Time")!!),
            ResponseTrace(m.response("Num in System")!!)
        )
        m.simulate()
        // Close the capture observers so their trace/Welch handles are released and @TempDir can be
        // deleted (on Windows an open handle blocks temp-dir cleanup; invisible on Unix).
        observers.forEach { it.close() }
        TraceManifest.write(outDir, mapOf("System Time" to false, "Num in System" to true))
    }

    @Test
    @DisplayName("the lets-plot display frontend is not on the server's class path")
    fun swingFrontendIsExcluded() {
        val present = runCatching {
            Class.forName("org.jetbrains.letsPlot.batik.plot.component.PlotViewerWindowBatik")
        }.isSuccess
        assertTrue(!present, "lets-plot Swing frontend must NOT be on the server classpath (it breaks headless)")
    }

    @Test
    @DisplayName("a plot saves as PNG on a headless JVM")
    fun pngSavesHeadless(@TempDir tempDir: Path) {
        val file = ScatterPlot(DoubleArray(20) { it.toDouble() }, DoubleArray(20) { it * 2.0 })
            .saveToFile("headless", tempDir, extType = PlotIfc.ExtType.PNG)
        val bytes = file.readBytes()
        val png = listOf(0x89, 0x50, 0x4E, 0x47)
        assertTrue(bytes.size > png.size && png.indices.all { (bytes[it].toInt() and 0xFF) == png[it] }, "a PNG file: $file")
    }

    @Test
    @DisplayName("Welch and trace reports render headless")
    fun reportsRenderHeadless(@TempDir tempDir: Path) {
        val outDir = tempDir.resolve("output").also { Files.createDirectories(it) }
        runCapture(outDir)

        val written = ReportArtifactService().materialize(
            tempDir.resolve("artifacts"), outDir,
            ReportRequest(welch = WelchReport(), trace = TraceReport()),
        )
        val names = written.map { it.fileName.toString() }
        assertTrue(names.contains("welch.html"), "expected welch.html headless; wrote $names")
        assertTrue(names.contains("trace.html"), "expected trace.html headless; wrote $names")
        assertTrue(written.all { Files.size(it) > 0 }, "headless-rendered reports must be non-empty")
    }
}
