package ksl.app.swing.animation.view

import ksl.app.animation.layout.AnimationLayout
import ksl.animation.AnimationTraceHeader
import ksl.app.animation.layout.LayoutShape
import ksl.app.animation.layout.ObjectClassDefinition
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.replay.ReplayModel
import java.awt.image.BufferedImage
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The legend shows in the canvas and its toggle hides it. How co-located agents are fanned is the shared
 * scene's decision and is tested with it.
 */
class LegendAndFanTest {

    private fun renderTopRightNonWhite(showLegend: Boolean): Int {
        val layout = AnimationLayout(
            title = "Legend", width = 300.0, height = 100.0,
            objectClasses = listOf(
                ObjectClassDefinition("Customer", LayoutShape.CIRCLE, color = "#1f77b4", size = 12.0),
                ObjectClassDefinition("Part", LayoutShape.TRIANGLE, color = "#d62728", size = 12.0)
            ),
            agentStateColors = mapOf("Working" to "#2ca02c")
        )
        val model = ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), emptyList()))
        val canvas = SimulationCanvas()
        canvas.setSize(600, 200)
        canvas.replay = model
        canvas.showLegend = showLegend
        val image = BufferedImage(600, 200, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics(); canvas.paint(g); g.dispose()
        // Count non-white pixels in the top-right region where the legend is drawn.
        var n = 0
        for (y in 0 until 140) for (x in 450 until 600)
            if (image.getRGB(x, y) and 0xffffff != 0xffffff) n++
        return n
    }

    @Test
    @DisplayName("legend draws in the top-right and the View toggle hides it")
    fun legendDrawsTopRightAndViewToggleHidesIt() {
        val withLegend = renderTopRightNonWhite(showLegend = true)
        val without = renderTopRightNonWhite(showLegend = false)
        assertTrue(withLegend > 50, "legend should paint swatches/text/border, got $withLegend px")
        assertTrue(without < withLegend, "toggling the legend off should remove its pixels ($without vs $withLegend)")
    }
}
