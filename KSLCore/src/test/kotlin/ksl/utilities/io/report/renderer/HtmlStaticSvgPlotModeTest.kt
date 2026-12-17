package ksl.utilities.io.report.renderer

import ksl.utilities.io.plotting.BasePlot
import ksl.utilities.io.plotting.ScatterPlot
import org.jetbrains.letsPlot.geom.geomPoint
import org.jetbrains.letsPlot.intern.Plot
import org.jetbrains.letsPlot.letsPlot
import ksl.utilities.io.report.dsl.report
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 *  An HTML report rendered with `PlotMode.STATIC_SVG` writes each plot as an inline SVG image and loads
 *  no script, so the file opens without a network connection.
 */
class HtmlStaticSvgPlotModeTest {

    @TempDir
    lateinit var tempDir: Path

    private fun plot(slope: Double): ScatterPlot =
        ScatterPlot(DoubleArray(20) { it.toDouble() }, DoubleArray(20) { it * slope })

    private fun render(mode: PlotMode, maxPlotsPerSection: Int = 20): String {
        val doc = report("Static plots") {
            heading("Plots", level = 2)
            plot(plot(2.0), caption = "First plot")
            plot(plot(3.0), caption = "Second plot")
        }
        val renderer = HtmlReportRenderer(
            RenderContext(
                outputDir = tempDir, plotDir = tempDir,
                maxPlotsPerSection = maxPlotsPerSection, plotMode = mode
            )
        )
        doc.accept(renderer)
        return renderer.result()
    }

    private fun countOf(needle: String, haystack: String): Int =
        Regex(Regex.escape(needle), RegexOption.IGNORE_CASE).findAll(haystack).count()

    @Test
    fun aStaticReportHasNoScript() {
        val html = render(PlotMode.STATIC_SVG)
        assertEquals(0, countOf("<script", html))
        assertFalse(html.contains("cdn.jsdelivr"))
        assertFalse(html.contains("letsPlotCall"))
    }

    @Test
    fun eachPlotIsAnInlineSvg() {
        val html = render(PlotMode.STATIC_SVG)
        assertEquals(2, countOf("<svg", html))
        val containers = html.split("""<div class="plot-container">""").drop(1)
        assertEquals(2, containers.size)
        for (c in containers) {
            assertEquals(1, countOf("<svg", c.substringBefore("</div>\n")))
        }
        assertTrue(html.contains("First plot"))
        assertTrue(html.contains("Second plot"))
    }

    @Test
    fun inlineSvgIdsDoNotCollide() {
        val html = render(PlotMode.STATIC_SVG)
        val svgs = html.split("<svg").drop(1)
        val ids = svgs.map { s -> Regex("id=\"([^\"]+)\"").findAll(s).map { it.groupValues[1] }.toSet() }
        assertTrue(ids.all { it.isNotEmpty() })
        assertTrue((ids[0] intersect ids[1]).isEmpty(), "the two plots share element ids")
    }

    @Test
    fun thePlotLimitStillApplies() {
        val html = render(PlotMode.STATIC_SVG, maxPlotsPerSection = 1)
        assertEquals(1, countOf("<svg", html))
        assertEquals(1, countOf("""class="plot-omitted"""", html))
    }

    @Test
    fun theDefaultIsInteractive() {
        assertEquals(PlotMode.INTERACTIVE, RenderContext().plotMode)
        val html = render(PlotMode.INTERACTIVE)
        val head = html.substring(html.indexOf("<head>"), html.indexOf("</head>"))
        assertTrue(head.contains("letsPlotCall"))
        assertEquals(0, countOf("<svg", html))
    }

    /** A plot that maps x to a variable its data does not have, which lets-plot cannot build. */
    private class UnbuildablePlot : BasePlot() {
        override fun buildPlot(): Plot =
            letsPlot(mapOf("a" to listOf(1.0, 2.0))) + geomPoint { x = "missing"; y = "a" }
    }

    @Test
    fun aPlotThatCannotBeBuiltDoesNotStopTheReport() {
        val doc = report("Static plots") {
            plot(UnbuildablePlot(), caption = "Broken plot")
            plot(plot(2.0), caption = "Good plot")
        }
        val renderer = HtmlReportRenderer(RenderContext(outputDir = tempDir, plotDir = tempDir, plotMode = PlotMode.STATIC_SVG))
        doc.accept(renderer)
        val html = renderer.result()
        assertEquals(1, countOf("<svg", html), "the good plot is still drawn")
        assertEquals(1, countOf("""class="plot-omitted plot-error"""", html))
        assertTrue(html.contains("Plot not drawn: Variable not found"))
        assertTrue(html.contains("Broken plot") && html.contains("Good plot"))
    }
}
