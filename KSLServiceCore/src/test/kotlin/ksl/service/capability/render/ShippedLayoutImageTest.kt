package ksl.service.capability.render

import ksl.app.animation.layout.AnimationLayout
import ksl.animation.AnimationTraceHeader
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.replay.ReplayModel
import ksl.app.animation.scene.Java2dSurface
import ksl.app.animation.scene.SceneBuilder
import ksl.app.animation.scene.SceneOptions
import ksl.app.animation.scene.SceneRenderer
import ksl.app.animation.scene.Viewport
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The server's layout image of every shipped layout is the shared static scene, pixel for pixel: drawn here on
 * its own, at the size the server chose, it gives the same image. This is the server's counterpart of the
 * desktop canvas's renderer comparison.
 */
class ShippedLayoutImageTest {

    private val root: Path = listOf(Path.of("..", "docs", "animations", "layouts"), Path.of("docs", "animations", "layouts"))
        .first { Files.isDirectory(it) }

    private fun shippedLayouts(): List<Path> = Files.walk(root, 2).use { paths ->
        paths.filter { it.name.endsWith(".lay.toml") && it.extension == "toml" }.sorted().toList()
    }

    private fun sceneImage(layout: AnimationLayout, w: Int, h: Int): BufferedImage {
        val builder = SceneBuilder(
            ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), emptyList())),
            SceneOptions(showLegend = true, showTitle = true)
        )
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
        val scene = builder.buildStatic(Viewport(w.toDouble(), h.toDouble()))
        SceneRenderer.render(scene, Java2dSurface(g, w.toDouble(), h.toDouble()), builder.homeView(w.toDouble(), h.toDouble()))
        g.dispose()
        return img
    }

    @Test
    fun everyShippedLayoutImageIsTheStaticScene() {
        val files = shippedLayouts()
        assertTrue(files.size >= 25, "the shipped layouts are found under $root; found ${files.size}")
        for (file in files) {
            val layout = AnimationLayout.fromToml(file.readText())
            val server = AnimationLayoutRenderer.renderToImage(layout)
            val scene = sceneImage(layout, server.width, server.height)
            var differing = 0
            var drawn = 0
            for (y in 0 until server.height) for (x in 0 until server.width) {
                val p = server.getRGB(x, y)
                if (p != scene.getRGB(x, y)) differing++
                if (p and 0xFFFFFF != 0xFFFFFF) drawn++
            }
            assertEquals(0, differing, "${file.name}: the server image differs from the static scene")
            assertTrue(drawn > 1000, "${file.name}: the image shows the layout ($drawn pixels drawn)")
        }
    }
}
