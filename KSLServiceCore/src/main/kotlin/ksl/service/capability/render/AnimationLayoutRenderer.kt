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

package ksl.service.capability.render

import ksl.app.animation.layout.LayoutView
import ksl.app.animation.layout.ViewProjection
import ksl.app.animation.layout.LayoutPresentation
import ksl.animation.AnimationEvent
import ksl.app.animation.layout.AnimationLayout
import ksl.animation.AnimationTraceHeader
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.geom.ViewTransform
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.replay.ReplayModel
import ksl.app.animation.scene.Java2dSurface
import ksl.app.animation.scene.SceneBuilder
import ksl.app.animation.scene.SceneOptions
import ksl.app.animation.scene.SceneRenderer
import ksl.app.animation.scene.Viewport
import java.awt.RenderingHints
import java.awt.geom.Point2D
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.roundToInt

/**
 * Renders an [AnimationLayout] to a static image: every element at rest, as the desktop app's Layout tab and
 * the browser player show it before a run. It is the "look" step of the propose, render, look, revise loop,
 * and a way to check a layout without running a replay.
 *
 * The picture is the shared scene's ([SceneBuilder.buildStatic]) drawn through a [Java2dSurface], so it is
 * the same picture every other viewer draws; this object only chooses the image's size and writes the file.
 * The image has a pixel size of its own, [DEFAULT_WIDTH] wide unless told otherwise, and the layout's world
 * is fitted into it, so a layout drawn in metres gets as legible an image as one drawn in pixels. It carries
 * the layout's title, since a standalone image has no frame to name it. Images are not loaded: an object's
 * image is drawn as its shape, a resource's as its colour, and a background image is left out.
 */
object AnimationLayoutRenderer {

    /** The image's width in pixels when the caller names none. */
    const val DEFAULT_WIDTH: Int = 1200

    /** The smallest and largest image side, in pixels, whether chosen here or asked for. */
    const val MIN_SIDE: Int = 200
    const val MAX_SIDE: Int = 4000

    /** The bounds of a height chosen from the world's shape, so a long, thin layout still gives a usable image. */
    private const val MIN_AUTO_HEIGHT: Int = 300
    private const val MAX_AUTO_HEIGHT: Int = 2400

    /**
     * Renders [layout] to a [BufferedImage].
     *
     * A layout styles a guide path and routes a conveyor but does not carry what the model knows about them.
     * [modelEvents] supplies it: the definitions synthesized from a built model (`guidedPathPreviewEvents`,
     * `conveyorDefinedEvents`). They are drawn through the same replay and scene as a run, so the preview of a
     * guide path or a belt is what a run shows. Without them a guide path is not drawn and a conveyor is drawn
     * along its route.
     *
     * [presentation] is the layout's appearances, layers and areas; the image shows the whole layout, every layer
     * and area as the layout editor does, with each element turned as its appearance says.
     *
     * @param widthPx the image's width; [DEFAULT_WIDTH] when null
     * @param heightPx the image's height; when null, the height that fits the layout's world at that width
     */
    fun renderToImage(
        layout: AnimationLayout,
        modelEvents: List<AnimationEvent> = emptyList(),
        widthPx: Int? = null,
        heightPx: Int? = null,
        presentation: LayoutPresentation = LayoutPresentation(),
    ): BufferedImage {
        val builder = builderFor(layout, modelEvents, presentation)
        val (w, h) = imageSize(builder, widthPx, heightPx)
        return draw(builder, w, h) { viewport, _ -> builder.buildStatic(viewport) }
    }

    /**
     * Renders a run: [source]'s replay as it stands at each of [times], one image each, all the same size and
     * framed alike so they can be compared side by side. This is what a viewer shows at those moments, drawn
     * through the same scene; the frames carry the layout's title and legend, as the layout image does.
     *
     * A frame shows the layout as one of its views does: [view], the name of one of [source]'s views, or its home
     * view when null; it frames what the view frames, hides its hidden layers and collapses its collapsed areas.
     * [projection], when given, draws it in plan or isometric in place of the view's own projection.
     *
     * @param widthPx the images' width; [DEFAULT_WIDTH] when null
     * @param heightPx the images' height; when null, the height that fits the world at that width
     * @throws IllegalArgumentException when the layout has no view named [view]
     */
    fun renderFrames(
        source: AnimationSource,
        times: List<Double>,
        widthPx: Int? = null,
        heightPx: Int? = null,
        view: String? = null,
        projection: ViewProjection? = null,
    ): List<BufferedImage> {
        val presentation = source.presentation
        val shown = if (view == null) presentation.initialView()
        else requireNotNull(presentation.view(view)) {
            "the layout has no view named '$view'" +
                if (presentation.views.isEmpty()) "; it has no views" else "; its views are ${presentation.views.joinToString { "'${it.name}'" }}"
        }
        val builder = SceneBuilder(
            ReplayModel.build(source), SceneOptions(showLegend = true, showTitle = true, projection = projection),
            presentation = presentation, view = shown,
        )
        val (w, h) = imageSize(builder, widthPx, heightPx)
        return times.map { t -> draw(builder, w, h) { viewport, scale -> builder.build(t, viewport, scale) } }
    }

    /** Draws the scene [build] makes for a [w] by [h] viewport, framed on [builder]'s home view. */
    private fun draw(builder: SceneBuilder, w: Int, h: Int, build: (Viewport, Double) -> ksl.app.animation.scene.Scene): BufferedImage {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            val view = builder.homeView(w.toDouble(), h.toDouble())
            val scene = build(Viewport(w.toDouble(), h.toDouble()), view.scale)
            SceneRenderer.render(scene, Java2dSurface(g, w.toDouble(), h.toDouble()), view)
        } finally {
            g.dispose()
        }
        return img
    }

    /** Renders [layout] to a PNG at [path]; see [renderToImage] for the other parameters. */
    fun renderToPng(
        layout: AnimationLayout,
        path: Path,
        modelEvents: List<AnimationEvent> = emptyList(),
        widthPx: Int? = null,
        heightPx: Int? = null,
        presentation: LayoutPresentation = LayoutPresentation(),
    ) {
        ImageIO.write(renderToImage(layout, modelEvents, widthPx, heightPx, presentation), "png", path.toFile())
    }

    private fun builderFor(layout: AnimationLayout, modelEvents: List<AnimationEvent>, presentation: LayoutPresentation): SceneBuilder =
        SceneBuilder(
            ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), modelEvents)),
            SceneOptions(showLegend = true, showTitle = true),
            presentation = presentation, view = LayoutView(""),
        )

    /**
     * The image's pixel size: the asked-for sides, clamped; a missing width is [DEFAULT_WIDTH]; a missing height
     * is what the world needs at that width, beside the legend's column, between the margins.
     */
    private fun imageSize(builder: SceneBuilder, widthPx: Int?, heightPx: Int?): Pair<Int, Int> {
        val w = (widthPx ?: DEFAULT_WIDTH).coerceIn(MIN_SIDE, MAX_SIDE)
        if (heightPx != null) return w to heightPx.coerceIn(MIN_SIDE, MAX_SIDE)
        val world = builder.viewWorld()
        val legend = builder.legendFootprint()
        val reserved = (legend?.widthPx ?: 0.0).coerceAtMost(w * SceneBuilder.MAX_LEGEND_SHARE)
        val margin = ViewTransform.DEFAULT_MARGIN
        val drawingWidth = (w - reserved - 2 * margin).coerceAtLeast(1.0)
        val aspect = world.height / world.width.coerceAtLeast(1e-9)
        val fitted = (drawingWidth * aspect + 2 * margin).roundToInt()
        val floor = maxOf(MIN_AUTO_HEIGHT, legend?.heightPx?.roundToInt() ?: 0).coerceAtMost(MAX_AUTO_HEIGHT)
        return w to fitted.coerceIn(floor, MAX_AUTO_HEIGHT)
    }

    /**
     * Diagnostic hook: the world-to-screen mapping [renderToImage] uses for [layout] at its default size, so a
     * test can check that an element is drawn at its placed position.
     */
    internal fun screenMapping(layout: AnimationLayout, modelEvents: List<AnimationEvent> = emptyList()): (LayoutPoint) -> Point2D {
        val builder = builderFor(layout, modelEvents, LayoutPresentation())
        val (w, h) = imageSize(builder, null, null)
        val view = builder.homeView(w.toDouble(), h.toDouble())
        return { p -> Point2D.Double(view.toScreenX(p.x), view.toScreenY(p.y)) }
    }
}
