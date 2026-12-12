package ksl.app.swing.animation.examples

import ksl.app.animation.geom.ViewTransform
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.io.load
import ksl.app.animation.replay.ReplayModel
import ksl.app.animation.scene.Java2dSurface
import ksl.app.animation.scene.Scene
import ksl.app.animation.scene.SceneBuilder
import ksl.app.animation.scene.SceneOptions
import ksl.app.animation.scene.SceneRenderer
import ksl.app.animation.scene.Viewport
import ksl.app.swing.animation.view.SimulationCanvas
import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

/**
 * Doc-tooling helper: draws every shipped layout with the desktop canvas and with the shared scene, and
 * reports where the two differ. Not part of the app.
 *
 * For each layout under `layouts` (a folder per bundle, one `<model>.lay.toml` per model) with a trace
 * `<model>.atf` under `traces`, at [DEFAULT_TIMES] instants spread evenly over the run, it writes:
 *
 * - `<model>-tN-canvas.png`: the `SimulationCanvas`, as `renderFrames` draws it;
 * - `<model>-tN-scene.png`: the shared scene, framed as the browser player frames it;
 * - `<model>-tN-aligned.png`: the shared scene drawn through the canvas's own transform;
 * - `<model>-tN-diff.png`: canvas against aligned scene; red is drawn only by the canvas, blue only by the
 *   scene, the rest faded;
 * - `<model>-scene.txt`: the scene at each instant, command by command;
 * - `<model>-static-scene.png`: the scene's static view of the layout.
 *
 * and `summary.tsv`, one row per frame with the count of differing pixels each way.
 *
 * The comparison tolerates a shift of up to `tolerance` pixels, so anti-aliasing and sub-pixel text placement
 * drop out and what remains is a real difference in what is drawn.
 *
 * System properties (all optional): -Dtraces=<dir> (default build/showcase), -Dlayouts=<dir> (default
 * docs/animations/layouts), -Dout=<dir> (default build/renderer-comparison), -Dmodels=<name,name>,
 * -Dtimes=<count>, -Dtolerance=<px>, -Dw=<px>, -Dh=<px>.
 */
fun main() {
    System.setProperty("java.awt.headless", "true")
    val traces = File(System.getProperty("traces") ?: "build/showcase")
    val layouts = File(System.getProperty("layouts") ?: "docs/animations/layouts")
    val out = File(System.getProperty("out") ?: "build/renderer-comparison").apply { mkdirs() }
    val only = System.getProperty("models")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
    val comparison = RendererComparison(
        width = System.getProperty("w")?.toIntOrNull() ?: 1200,
        height = System.getProperty("h")?.toIntOrNull() ?: 820,
        times = System.getProperty("times")?.toIntOrNull() ?: DEFAULT_TIMES,
        tolerance = System.getProperty("tolerance")?.toIntOrNull() ?: 2
    )
    require(layouts.isDirectory) { "no layouts at $layouts" }
    val layoutFiles = layouts.walkTopDown().maxDepth(2)
        .filter { it.isFile && it.name.endsWith(".lay.toml") }
        .filter { only == null || it.name.removeSuffix(".lay.toml") in only }
        .sortedBy { it.name }
        .toList()
    val missing = layoutFiles.map { it.name.removeSuffix(".lay.toml") }.filter { !File(traces, "$it.atf").isFile }
    require(missing.isEmpty()) {
        "no trace for ${missing.joinToString()} in $traces; capture them with\n" +
            "  ./gradlew :KSLExamples:showcaseCapture -PmodelName=shipped"
    }
    val rows = ArrayList<String>()
    rows += "model\tframe\ttime\tcanvasOnly\tsceneOnly\tshareOfImage"
    for (layoutFile in layoutFiles) {
        val name = layoutFile.name.removeSuffix(".lay.toml")
        for (r in comparison.compare(name, layoutFile, File(traces, "$name.atf"), out)) {
            rows += "$name\tt${r.frame}\t${"%.3f".format(r.time)}\t${r.canvasOnly}\t${r.sceneOnly}\t${"%.5f".format(r.share)}"
            println("%-45s t%d  t=%10.3f  canvasOnly=%6d  sceneOnly=%6d  (%.3f%%)".format(
                name, r.frame, r.time, r.canvasOnly, r.sceneOnly, 100 * r.share))
        }
    }
    File(out, "summary.tsv").writeText(rows.joinToString("\n", postfix = "\n"))
    println("wrote ${layoutFiles.size} layouts to $out")
}

/** Instants per layout when `-Dtimes` is not given: the start, the end, and two between. */
private const val DEFAULT_TIMES = 4

/** One compared frame: how many pixels only the canvas drew, only the scene drew, and their share of the image. */
internal data class FrameDifference(val frame: Int, val time: Double, val canvasOnly: Int, val sceneOnly: Int, val share: Double)

/** Draws one layout and trace both ways and compares them; see the file's `main` for what is written. */
internal class RendererComparison(
    private val width: Int,
    private val height: Int,
    private val times: Int,
    private val tolerance: Int
) {

    fun compare(name: String, layoutFile: File, traceFile: File, out: File): List<FrameDifference> {
        val source = AnimationSource.load(layoutFile.toPath(), traceFile.toPath())
        val replay = ReplayModel.build(source)
        val start = replay.timeRange.start
        val end = replay.timeRange.endInclusive
        val instants = (0 until times).map { i -> if (times <= 1) end else start + (end - start) * i / (times - 1) }
        val canvas = SimulationCanvas()
        canvas.setSize(width, height)
        canvas.replay = replay
        canvas.showLegend = true
        val builder = SceneBuilder(replay, SceneOptions(showLegend = true))
        val viewport = Viewport(width.toDouble(), height.toDouble())
        val playerView = playerView(builder)
        val dump = StringBuilder()
        val results = ArrayList<FrameDifference>()
        for ((i, t) in instants.withIndex()) {
            canvas.currentTime = t
            val canvasImage = draw { canvas.paint(it) }
            val scene = builder.build(t, viewport)
            val tx = canvas.worldTransform()
            val s = tx.scaleX
            val canvasView = ViewTransform(originX = -tx.translateX / s, originY = -tx.translateY / s, baseScale = s, margin = 0.0)
            val alignedImage = draw { render(scene, it, canvasView) }
            ImageIO.write(canvasImage, "png", File(out, "$name-t$i-canvas.png"))
            ImageIO.write(draw { render(scene, it, playerView) }, "png", File(out, "$name-t$i-scene.png"))
            ImageIO.write(alignedImage, "png", File(out, "$name-t$i-aligned.png"))
            val (diffImage, canvasOnly, sceneOnly) = difference(canvasImage, alignedImage)
            ImageIO.write(diffImage, "png", File(out, "$name-t$i-diff.png"))
            results += FrameDifference(i, t, canvasOnly, sceneOnly, (canvasOnly + sceneOnly).toDouble() / (width * height))
            dump.append("=== t$i = $t\n")
            for (layer in scene.layers) {
                dump.append("--- layer ${layer.name} (${layer.space}) ${layer.commands.size}\n")
                layer.commands.forEach { dump.append(it).append('\n') }
            }
        }
        File(out, "$name-scene.txt").writeText(dump.toString())
        ImageIO.write(draw { render(builder.buildStatic(viewport), it, playerView) }, "png", File(out, "$name-static-scene.png"))
        return results
    }

    /** The browser player's framing: the world fitted beside the legend's column, which takes at most 28% of the width. */
    private fun playerView(builder: SceneBuilder): ViewTransform {
        val legend = builder.legendFootprint()?.widthPx ?: 0.0
        val reserved = legend.coerceAtMost(width * 0.28)
        return ViewTransform.fit(builder.worldBounds(), (width - reserved).coerceAtLeast(1.0), height.toDouble())
    }

    private fun render(scene: Scene, g: Graphics2D, view: ViewTransform) =
        SceneRenderer.render(scene, Java2dSurface(g, width.toDouble(), height.toDouble()), view)

    private fun draw(paint: (Graphics2D) -> Unit): BufferedImage {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = Color.WHITE
        g.fillRect(0, 0, width, height)
        paint(g)
        g.dispose()
        return image
    }

    /** The difference image and the pixel counts drawn only by [a] and only by [b], within the shift tolerance. */
    private fun difference(a: BufferedImage, b: BufferedImage): Triple<BufferedImage, Int, Int> {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        var onlyA = 0
        var onlyB = 0
        for (y in 0 until height) for (x in 0 until width) {
            val rgb = when {
                !matchedNearby(a, b, x, y) -> { onlyA++; ONLY_CANVAS }
                !matchedNearby(b, a, x, y) -> { onlyB++; ONLY_SCENE }
                else -> faded(a.getRGB(x, y))
            }
            image.setRGB(x, y, rgb)
        }
        return Triple(image, onlyA, onlyB)
    }

    /** Whether some pixel of [other] within the tolerance of (x, y) is close in colour to that pixel of [image]. */
    private fun matchedNearby(image: BufferedImage, other: BufferedImage, x: Int, y: Int): Boolean {
        val c = image.getRGB(x, y)
        for (dy in -tolerance..tolerance) for (dx in -tolerance..tolerance) {
            val xx = x + dx
            val yy = y + dy
            if (xx < 0 || yy < 0 || xx >= width || yy >= height) continue
            if (close(c, other.getRGB(xx, yy))) return true
        }
        return false
    }

    private fun close(a: Int, b: Int): Boolean =
        abs((a shr 16 and 255) - (b shr 16 and 255)) + abs((a shr 8 and 255) - (b shr 8 and 255)) + abs((a and 255) - (b and 255)) < COLOUR_TOLERANCE

    private fun faded(rgb: Int): Int = ((rgb and 0xFFFFFF) shr 2 and 0x3F3F3F) + 0xC0C0C0

    private companion object {
        const val ONLY_CANVAS = 0xD62728
        const val ONLY_SCENE = 0x1F77B4
        /** Summed channel difference below which two pixels count as the same colour. */
        const val COLOUR_TOLERANCE = 120
    }
}
