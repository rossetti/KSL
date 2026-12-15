/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2024  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.app.swing.animation.view

import ksl.animation.ElementKind
import ksl.app.animation.geom.BoundingBox
import ksl.app.animation.geom.ViewTransform
import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.layout.LayoutView
import ksl.app.animation.layout.ViewProjection
import ksl.app.animation.layout.pickElement
import ksl.app.animation.replay.ReplayModel
import ksl.app.animation.scene.Java2dSurface
import ksl.app.animation.scene.SceneBuilder
import ksl.app.animation.scene.SceneOptions
import ksl.app.animation.scene.SceneRenderer
import ksl.app.animation.scene.Viewport
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseEvent
import java.awt.geom.AffineTransform
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Point2D
import java.awt.geom.Rectangle2D
import javax.swing.JPanel
import javax.swing.ToolTipManager

/**
 * Paints the animation frame at [currentTime] for a loaded [replay].
 *
 * What the frame shows is the shared scene: [SceneBuilder] decides it and [SceneRenderer] draws it through a
 * [Java2dSurface], so the desktop shows exactly what the browser player and an exported page show. The canvas
 * adds only what belongs to the desktop: the authoring grid, the layout editor's grab handles, mouse zoom and
 * pan, and the name and kind of the element under the pointer.
 *
 * Framing is the scene's own ([SceneBuilder.homeView]), with the canvas's zoom and pan applied on top. The
 * world it frames is taken when a replay is opened and kept until the view is reset, so the layout editor's
 * edits ([replaceReplay]) do not move the picture.
 * Painting is offscreen-safe (works headless via paint into a BufferedImage), which is how the canvas is
 * tested without a display.
 */
class SimulationCanvas : JPanel() {

    /** The replay drawn. Setting it opens it afresh: the view returns home, framed on the new replay's world. */
    var replay: ReplayModel? = null
        set(value) {
            field = value
            builder = null
            imageCache.clear()
            homeWorld = null
            homeLabels = null
            zoom = 1.0; panX = 0.0; panY = 0.0
            repaint()
        }

    /**
     * Draws [model] in place of the current replay without moving the view: the zoom, the pan and the world the
     * home view frames are kept. The layout editor uses this after each edit, so the picture stays still while
     * elements are placed and dragged; "Fit" ([resetView]) frames the edited layout afresh.
     */
    fun replaceReplay(model: ReplayModel?) {
        if (replay == null || model == null) {
            replay = model
            return
        }
        val kept = homeWorld
        val keptLabels = homeLabels
        val (z, px, py) = Triple(zoom, panX, panY)
        replay = model
        homeWorld = kept
        homeLabels = keptLabels
        zoom = z; panX = px; panY = py
    }

    var currentTime: Double = 0.0
        set(value) {
            field = value
            repaint()
        }

    /**
     * Whether to draw the layout at rest, with no replay state, as the Layout tab's preview does. When false
     * (the default) the canvas draws the frame at [currentTime].
     */
    var staticPreview: Boolean = false
        set(value) {
            field = value
            repaint()
        }

    /** Whether to draw the object-class and agent-state legend in the top-right corner. */
    var showLegend: Boolean = true
        set(value) { field = value; optionsChanged() }

    /** Whether to draw the flow-field gradient heatmap when the trace carries one. */
    var showFlowField: Boolean = true
        set(value) { field = value; optionsChanged() }

    /** Whether to draw agents' planned routes when the trace carries them. */
    var showPlannedPaths: Boolean = true
        set(value) { field = value; optionsChanged() }

    /** Whether to draw a faint line from each assigned fleet vehicle to its task's next stop. Off by default. */
    var showAssignments: Boolean = false
        set(value) { field = value; optionsChanged() }

    /** Whether to draw agents' velocity and force arrows when the trace carries them. */
    var showVectors: Boolean = true
        set(value) { field = value; optionsChanged() }

    /** Whether to draw transient marker pulses when the trace carries them. */
    var showMarkerPulses: Boolean = true
        set(value) { field = value; optionsChanged() }

    /**
     * Whether to draw the station-network entities currently at each station. Off by default: the per-station
     * glyphs are noisy and hide the station icons.
     */
    var showStationContents: Boolean = false
        set(value) { field = value; optionsChanged() }

    /**
     * The layout's layers, areas and views. Setting it redraws without moving the view, as an edit to the layout
     * does; set it before [replay] when opening a replay afresh.
     */
    var presentation: LayoutPresentation = LayoutPresentation()
        set(value) { field = value; optionsChanged() }

    /**
     * What is shown: the layers hidden, the areas collapsed and what is framed, or null for the presentation's
     * own first view. Setting it frames the view afresh.
     */
    var layoutView: LayoutView? = null
        set(value) {
            val reframe = value?.frame != field?.frame || value?.area != field?.area || value?.projection != field?.projection ||
                value?.seenFrom != field?.seenFrom
            field = value
            builder = null
            if (reframe) { homeWorld = null; homeLabels = null; zoom = 1.0; panX = 0.0; panY = 0.0 }
            repaint()
        }

    /**
     * The projection drawn in place of the shown view's own, or null to draw the view's.
     */
    var projection: ViewProjection? = null
        set(value) {
            if (field == value) return
            field = value
            builder = null; homeWorld = null; homeLabels = null; zoom = 1.0; panX = 0.0; panY = 0.0
            repaint()
        }

    /** Whether the canvas draws the isometric view. */
    val isometric: Boolean get() = (projection ?: shownView.projection) == ViewProjection.ISOMETRIC

    /** The view drawn: [layoutView], or the presentation's first view. */
    val shownView: LayoutView get() = layoutView ?: presentation.initialView()

    /** The part of the run the shown view covers, or null when nothing is loaded. */
    fun viewTimeRange(): ClosedRange<Double>? = sceneBuilder()?.viewTimeRange()

    /** Whether to draw the authoring grid: light lines with their coordinate values. */
    var showGrid: Boolean = false
        set(value) { field = value; repaint() }

    /** The scene builder for [replay] and the current toggles; dropped whenever either changes. */
    private var builder: SceneBuilder? = null

    /**
     * The world the home view frames, taken from the scene when a replay is opened or the view is reset, then
     * kept, so that replacing the replay (an edit in the layout editor) does not move the view.
     */
    private var homeWorld: BoundingBox? = null

    /** The scene whose element labels the home view makes room for, kept with [homeWorld] for the same reason. */
    private var homeLabels: SceneBuilder? = null

    /** Whether [homeWorld] was taken in the isometric view; a world taken in the other projection is taken afresh. */
    private var homeIsometric: Boolean = false
    private var zoom = 1.0
    private var panX = 0.0
    private var panY = 0.0
    private val imageCache = HashMap<String, java.awt.image.BufferedImage?>()

    init {
        background = Color.WHITE
        isOpaque = true
        installMouseControls()
        ToolTipManager.sharedInstance().registerComponent(this)
    }

    private fun optionsChanged() {
        builder = null
        repaint()
    }

    private fun sceneBuilder(): SceneBuilder? {
        val r = replay ?: return null
        return builder ?: SceneBuilder(
            r,
            SceneOptions(
                showLegend = showLegend,
                showPlannedPaths = showPlannedPaths,
                showMarkerPulses = showMarkerPulses,
                showStationContents = showStationContents,
                showVectors = showVectors,
                showFlowField = showFlowField,
                showAssignments = showAssignments,
                projection = projection,
            ),
            presentation = presentation,
            view = shownView,
        ).also { builder = it }
    }

    /** The world rectangle the home view frames: the shown view's when first asked, or a default sheet when nothing is loaded. */
    private fun worldBounds(): BoundingBox {
        homeWorld?.takeIf { homeIsometric == isometric }?.let { return it }
        if (homeWorld != null) { zoom = 1.0; panX = 0.0; panY = 0.0 } // a zoom and pan in the other projection mean nothing here
        val b = sceneBuilder() ?: return EMPTY_WORLD
        homeLabels = b
        homeIsometric = isometric
        return b.viewWorld().also { homeWorld = it }
    }

    /** The world-to-screen mapping: the scene's home view for this panel's size, then the canvas's zoom and pan. */
    fun view(): ViewTransform {
        val w = width.toDouble().coerceAtLeast(1.0)
        val h = height.toDouble().coerceAtLeast(1.0)
        val world = worldBounds()
        val home = sceneBuilder()?.let { it.homeView(w, h, world, homeLabels ?: it) } ?: ViewTransform.fit(world, w, h)
        return home.withZoomPan(zoom, home.panX + panX, home.panY + panY)
    }

    /** [view] as an [AffineTransform], for hit-testing and the editor's overlays. */
    fun worldTransform(): AffineTransform = transformOf(view())

    private fun transformOf(v: ViewTransform): AffineTransform {
        val s = v.scale
        return AffineTransform(s, 0.0, 0.0, s, v.margin + v.panX - v.originX * s, v.margin + v.panY - v.originY * s)
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val view = view()
        val tx = transformOf(view)
        // The grid is a spatial reference for authoring; draw it even with no loaded replay or layout so an
        // empty editor canvas still shows the coordinate frame. It lies under the scene.
        // The grid is the plan's coordinate frame; the isometric view has no use for it.
        if (showGrid && !isometric) drawGrid(g2, tx)
        sceneBuilder()?.let { b ->
            val w = width.toDouble()
            val h = height.toDouble()
            val viewport = Viewport(w, h)
            // A replay drops the labels of elements drawn too small to be read by; the editor keeps every label.
            val scene = if (staticPreview) b.buildStatic(viewport) else b.build(currentTime, viewport, view.scale)
            // The scene draws on its own copy of the graphics, so nothing it sets carries into the editor's overlays.
            val sceneGraphics = g2.create() as Graphics2D
            sceneGraphics.stroke = BasicStroke(1f)
            try {
                SceneRenderer.render(scene, Java2dSurface(sceneGraphics, w, h) { loadImage(it) }, view, background = null)
            } finally {
                sceneGraphics.dispose()
            }
        }
        // The editor's handles and selection go over the scene, so a bar or plot cannot hide them.
        drawEditHandles(g2, tx)
    }

    /**
     * The name and kind of the placed element under the pointer, shown as a tooltip, or null when the pointer
     * is over no element.
     */
    override fun getToolTipText(event: MouseEvent): String? {
        val layout = replay?.layout ?: return null
        val view = view()
        val drawnX = view.toWorldX(event.x.toDouble())
        val drawnY = view.toWorldY(event.y.toDouble())
        // In the isometric view a pixel up the screen is two floor units, so the reach is doubled to match across.
        val radius = HOVER_RADIUS_PX / view.scale * if (isometric) 2.0 else 1.0
        val points = sceneBuilder()?.floorPointsAt(drawnX, drawnY) ?: listOf(drawnX to drawnY)
        val (kind, name) = points.firstNotNullOfOrNull { (wx, wy) -> layout.pickElement(wx, wy, radius) } ?: return null
        return "$name (${kindName(kind)})"
    }

    private fun kindName(kind: ElementKind): String =
        kind.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }

    /**
     * Loads (and caches) an image for a scene's image reference. Absolute paths are used as-is; relative
     * paths resolve against the replay's asset directory (the layout file's directory), then the working
     * directory. Returns null if it can't be read, so a missing image costs a glyph, not a frame.
     */
    private fun loadImage(ref: String): java.awt.image.BufferedImage? = imageCache.getOrPut(ref) {
        runCatching {
            val direct = java.io.File(ref)
            val base = replay?.assetBase
            val file = when {
                direct.isAbsolute -> direct
                base != null -> java.nio.file.Path.of(base).resolve(ref).toFile()
                else -> direct
            }
            if (file.exists()) javax.imageio.ImageIO.read(file) else null
        }.getOrNull()
    }

    private fun installMouseControls() {
        val ml = object : java.awt.event.MouseAdapter() {
            private var lastX = 0; private var lastY = 0
            override fun mousePressed(e: MouseEvent) { lastX = e.x; lastY = e.y }
            override fun mouseDragged(e: MouseEvent) {
                if (!panEnabled) return // edit mode owns drags (e.g. moving layout elements)
                panX += (e.x - lastX); panY += (e.y - lastY); lastX = e.x; lastY = e.y; repaint()
            }
            override fun mouseWheelMoved(e: java.awt.event.MouseWheelEvent) {
                zoomAt(if (e.wheelRotation < 0) 1.1 else 1.0 / 1.1, e.x.toDouble(), e.y.toDouble())
            }
        }
        addMouseListener(ml); addMouseMotionListener(ml); addMouseWheelListener(ml)
    }

    /**
     * Multiplies the zoom by [factor], clamped, keeping the world point under (sx, sy) fixed on screen
     * (cursor-anchored zoom), then repaints.
     */
    private fun zoomAt(factor: Double, sx: Double, sy: Double) {
        val before = screenToWorld(sx, sy)
        zoom = (zoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val after = screenToWorld(sx, sy)
        val s = view().scale
        panX += s * (after.x - before.x)
        panY += s * (after.y - before.y)
        repaint()
    }

    /** Zoom in/out about the canvas centre (for toolbar buttons). */
    fun zoomIn() = zoomAt(1.25, width / 2.0, height / 2.0)
    fun zoomOut() = zoomAt(1.0 / 1.25, width / 2.0, height / 2.0)

    /** Reset zoom and pan to the home view. */
    fun resetView() { homeWorld = null; zoom = 1.0; panX = 0.0; panY = 0.0; repaint() }

    /** Current zoom factor (1.0 = the home view). */
    val zoomLevel: Double get() = zoom

    /**
     * World positions at which to draw small "grab handles" (layout editing) so every placed element —
     * even an empty queue that otherwise draws nothing — is visible and draggable. Empty = no handles.
     */
    var editHandles: List<Point2D> = emptyList()
        set(value) { field = value; repaint() }

    /** World points of the currently selected elements, each drawn as a ring (B-polish / P4 multi-select). */
    var selectionHandles: List<Point2D> = emptyList()
        set(value) { field = value; repaint() }

    /** The live rubber-band selection rectangle in **screen** coordinates, or null when not marqueeing (P4). */
    var marqueeScreen: Rectangle2D? = null
        set(value) { field = value; repaint() }

    /** The selected element's draggable name/value text grips, in **screen** coordinates (batch-4 polish). */
    var labelGrips: List<Point2D> = emptyList()
        set(value) { field = value; repaint() }

    /** In-progress functional-path preview in **screen** coordinates: the chosen start anchor, then each dropped
     *  waypoint, then (optionally) the cursor. Drawn live while the path tool is armed (H1); empty when idle. */
    var pathPreviewScreen: List<Point2D> = emptyList()
        set(value) { field = value; repaint() }

    /** Queue rotation grips (at each queue's tail); drag one to rotate that queue's orientation (P3). */
    var queueRotateGrips: List<Point2D> = emptyList()
        set(value) { field = value; repaint() }

    /** A world-space rectangle drawn as a highlight outline — the selected storage's footprint (G6). */
    var highlightRectWorld: Rectangle2D? = null
        set(value) { field = value; repaint() }

    /** A world-space rectangle outlining the selected background shape (rect/line/text/image). */
    var shapeHighlightWorld: Rectangle2D? = null
        set(value) { field = value; repaint() }

    /** Resize grip(s) for the selected background shape (far corner of a rect/image); drag to set size. */
    var shapeResizeGrips: List<Point2D> = emptyList()
        set(value) { field = value; repaint() }

    /** A world-space rectangle outlining the selected clock display. */
    var clockHighlightWorld: Rectangle2D? = null
        set(value) { field = value; repaint() }

    /** Resize grip(s) for the selected storage (far corner); drag to set width/height (item 2). */
    var storageResizeGrips: List<Point2D> = emptyList()
        set(value) { field = value; repaint() }

    private fun drawEditHandles(g2: Graphics2D, tx: AffineTransform) {
        for (w in editHandles) {
            val p = tx.transform(w, null)
            g2.color = Color(0x15, 0x6e, 0xc8)
            g2.draw(Rectangle2D.Double(p.x - 4, p.y - 4, 8.0, 8.0))
        }
        for (w in storageResizeGrips) { // a small filled square at the storage's far corner — drag to resize
            val p = tx.transform(w, null)
            g2.color = Color(0xff, 0x7f, 0x0e)
            g2.fill(Rectangle2D.Double(p.x - 4, p.y - 4, 8.0, 8.0))
        }
        for (w in shapeResizeGrips) { // a small filled square at a shape's far corner — drag to resize (image/rect)
            val p = tx.transform(w, null)
            g2.color = Color(0x15, 0x6e, 0xc8)
            g2.fill(Rectangle2D.Double(p.x - 4, p.y - 4, 8.0, 8.0))
        }
        for (w in queueRotateGrips) { // a small circle at the queue tail the user drags to rotate the queue
            val p = tx.transform(w, null)
            g2.color = Color(0x15, 0x6e, 0xc8)
            g2.draw(Ellipse2D.Double(p.x - 5, p.y - 5, 10.0, 10.0))
        }
        for (w in selectionHandles) { // highlight ring around each selected element
            val p = tx.transform(w, null)
            g2.color = Color(0xff, 0x7f, 0x0e)
            g2.draw(Ellipse2D.Double(p.x - 9, p.y - 9, 18.0, 18.0))
        }
        highlightRectWorld?.let { wr -> // selected storage footprint (G6): an outline around the whole box
            val a = tx.transform(Point2D.Double(wr.minX, wr.minY), null)
            val b = tx.transform(Point2D.Double(wr.maxX, wr.maxY), null)
            g2.color = Color(0xff, 0x7f, 0x0e)
            g2.draw(Rectangle2D.Double(minOf(a.x, b.x), minOf(a.y, b.y), kotlin.math.abs(b.x - a.x), kotlin.math.abs(b.y - a.y)))
        }
        shapeHighlightWorld?.let { wr -> // selected background shape: a dashed blue outline around its bounds
            val a = tx.transform(Point2D.Double(wr.minX, wr.minY), null)
            val b = tx.transform(Point2D.Double(wr.maxX, wr.maxY), null)
            g2.color = Color(0x15, 0x6e, 0xc8)
            g2.stroke = BasicStroke(1.5f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 1f, floatArrayOf(5f, 4f), 0f)
            g2.draw(Rectangle2D.Double(minOf(a.x, b.x), minOf(a.y, b.y), kotlin.math.abs(b.x - a.x), kotlin.math.abs(b.y - a.y)))
            g2.stroke = BasicStroke(1f)
        }
        clockHighlightWorld?.let { wr -> // selected clock: a dashed blue outline around its bounds
            val a = tx.transform(Point2D.Double(wr.minX, wr.minY), null)
            val b = tx.transform(Point2D.Double(wr.maxX, wr.maxY), null)
            g2.color = Color(0x15, 0x6e, 0xc8)
            g2.stroke = BasicStroke(1.5f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 1f, floatArrayOf(5f, 4f), 0f)
            g2.draw(Rectangle2D.Double(minOf(a.x, b.x), minOf(a.y, b.y), kotlin.math.abs(b.x - a.x), kotlin.math.abs(b.y - a.y)))
            g2.stroke = BasicStroke(1f)
        }
        marqueeScreen?.let { // rubber-band selection box (screen space)
            g2.color = Color(0xff, 0x7f, 0x0e)
            g2.draw(it)
        }
        for (p in labelGrips) { // handles to drag the selected element's name/value text (screen space); drawn a
            val box = Rectangle2D.Double(p.x - 4, p.y - 4, 8.0, 8.0) //  little larger with a dark outline so they
            g2.color = Color(0xff, 0x7f, 0x0e); g2.fill(box)          //  stand out and are easy to grab (G3)
            g2.color = Color(0x33, 0x33, 0x33); g2.stroke = BasicStroke(1.0f); g2.draw(box)
        }
        if (pathPreviewScreen.isNotEmpty()) { // in-progress functional path: start anchor → waypoints → cursor (H1)
            g2.color = Color(0xb0, 0xb0, 0xb0); g2.stroke = BasicStroke(1.5f)
            for (i in 0 until pathPreviewScreen.size - 1) {
                val a = pathPreviewScreen[i]; val b = pathPreviewScreen[i + 1]
                g2.drawLine(a.x.toInt(), a.y.toInt(), b.x.toInt(), b.y.toInt())
            }
            val start = pathPreviewScreen.first() // ring the chosen FROM anchor so the selection is obvious
            g2.color = Color(0xff, 0x7f, 0x0e); g2.stroke = BasicStroke(2.0f)
            g2.draw(Ellipse2D.Double(start.x - 8, start.y - 8, 16.0, 16.0))
            g2.stroke = BasicStroke(1f)
        }
    }

    /**
     * Whether built-in click-drag panning is active. The layout editor sets this false so a drag moves the
     * element under the cursor instead of panning the view (wheel-zoom stays available).
     */
    var panEnabled: Boolean = true

    /** Inverts [worldTransform] to map a screen point back to world (layout) coordinates. */
    fun screenToWorld(screenX: Double, screenY: Double): Point2D =
        runCatching { worldTransform().inverseTransform(Point2D.Double(screenX, screenY), null) }
            .getOrDefault(Point2D.Double(screenX, screenY))

    /**
     * The layout point under the screen point ([screenX], [screenY]): the world point there in plan view, and in the
     * isometric view the point of the floor drawn there.
     */
    fun floorAt(screenX: Double, screenY: Double): Pair<Double, Double> {
        val view = view()
        val x = view.toWorldX(screenX)
        val y = view.toWorldY(screenY)
        return sceneBuilder()?.floorPointAt(x, y) ?: (x to y)
    }

    /** Draws a light coordinate grid over the home view's world, with axis values along two edges. */
    private fun drawGrid(g2: Graphics2D, tx: AffineTransform) {
        val b = worldBounds()
        val step = niceStep(maxOf(b.width, b.height) / 10.0)
        if (step <= 0.0) return
        val lineColor = Color(0xE6, 0xE6, 0xE6)
        val labelColor = Color(0x99, 0x99, 0x99)
        var x = Math.floor(b.minX / step) * step
        while (x <= b.maxX) {
            val p0 = tx.transform(Point2D.Double(x, b.minY), null); val p1 = tx.transform(Point2D.Double(x, b.maxY), null)
            g2.color = lineColor; g2.draw(Line2D.Double(p0.x, p0.y, p1.x, p1.y))
            g2.color = labelColor; g2.drawString(trimGrid(x), p0.x.toFloat() + 2f, (height - 4).toFloat())
            x += step
        }
        var y = Math.floor(b.minY / step) * step
        while (y <= b.maxY) {
            val p0 = tx.transform(Point2D.Double(b.minX, y), null); val p1 = tx.transform(Point2D.Double(b.maxX, y), null)
            g2.color = lineColor; g2.draw(Line2D.Double(p0.x, p0.y, p1.x, p1.y))
            g2.color = labelColor; g2.drawString(trimGrid(y), 2f, p0.y.toFloat() - 2f)
            y += step
        }
    }

    /** A tidy 1/2/5 × 10ⁿ step at or below [raw], so gridlines land on round coordinate values. */
    private fun niceStep(raw: Double): Double {
        if (raw <= 0.0 || raw.isNaN()) return 0.0
        val mag = Math.pow(10.0, Math.floor(Math.log10(raw)))
        val norm = raw / mag
        return when { norm >= 5.0 -> 5.0; norm >= 2.0 -> 2.0; else -> 1.0 } * mag
    }

    private fun trimGrid(v: Double): String = if (v == Math.floor(v)) v.toInt().toString() else "%.1f".format(v)
    companion object {
        private const val MIN_ZOOM = 0.1
        private const val MAX_ZOOM = 20.0

        /** How near, in pixels, the pointer must be to an element for its tooltip. */
        private const val HOVER_RADIUS_PX = 10.0

        /** What an empty canvas frames: the default sheet of a new layout. */
        private val EMPTY_WORLD = BoundingBox(0.0, 0.0, 1000.0, 700.0)
    }
}
