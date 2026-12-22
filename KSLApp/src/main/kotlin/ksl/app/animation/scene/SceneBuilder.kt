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

package ksl.app.animation.scene

import ksl.app.animation.layout.AnimationLayout
import ksl.app.animation.layout.BackgroundElement
import ksl.app.animation.layout.BackgroundKind
import ksl.app.animation.layout.GridGeometry
import ksl.animation.ElementKind
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.LayoutShape
import ksl.animation.MoverMode
import ksl.app.animation.layout.MovableResourceLayoutElement
import ksl.app.animation.layout.HistogramDisplayElement
import ksl.app.animation.layout.PlotDisplayElement
import ksl.app.animation.layout.QueueLayoutElement
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.layout.SpatialSpaceDescriptor
import ksl.app.animation.layout.StorageStyle
import ksl.app.animation.geom.BoundingBox
import ksl.app.animation.layout.ElementAppearance
import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.layout.LayoutView
import ksl.app.animation.layout.MemberKind
import ksl.app.animation.layout.MemberRef
import ksl.app.animation.layout.memberKindOf
import ksl.app.animation.layout.ViewProjection
import ksl.app.animation.layout.WorldRect
import ksl.app.animation.layout.areaChain
import ksl.app.animation.layout.areaOf
import ksl.app.animation.layout.layerOf
import ksl.app.animation.layout.regionOf
import ksl.app.animation.layout.pointsOf
import ksl.app.animation.layout.turnedCorners
import ksl.app.animation.geom.ViewTransform
import ksl.app.animation.style.RgbaColor
import ksl.app.animation.style.VisualStyle
import ksl.app.animation.replay.ReplayModel
import ksl.app.animation.replay.StorageMember
import ksl.app.animation.replay.WorldPoint
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Turns the replay state at an instant into a [Scene] — the single answer to "what does this animation
 * look like right now".
 *
 * This is where the drawing *decisions* live: which elements appear, in what order they stack, how a
 * queue's members are laid out along its growth angle, that an entity in service is drawn inside its
 * resource rather than in free space, that co-located agents are fanned onto a small ring so none is
 * hidden. Those rules were previously spread through a Swing canvas and partly duplicated in a headless
 * image renderer; keeping them here means every surface agrees, and a test can assert them without a
 * display.
 *
 * Layer order is back-to-front and mirrors the desktop canvas's paint order, so the two can be compared
 * one layer at a time.
 *
 * The modeler's own layers group what is drawn: the things no layer lists are drawn first, then each layer in the
 * order the layout lists them, and within each the order above. A view hides layers, collapses areas and frames a
 * part of the world; a collapsed area is drawn as one block with its title and the number of entities inside it,
 * and nothing inside its region is drawn.
 *
 * @param model the indexed replay to query
 * @param options which layers to include
 * @param style visual resolution; defaults to the model's own layout
 * @param presentation the layout's layers, areas and views
 * @param view what is shown: which layers are hidden, which areas collapsed, what is framed
 */
class SceneBuilder(
    private val model: ReplayModel,
    private val options: SceneOptions = SceneOptions(),
    private val style: VisualStyle = VisualStyle(model.layout),
    private val presentation: LayoutPresentation = LayoutPresentation(),
    val view: LayoutView = presentation.initialView(),
) {

    private val layout: AnimationLayout? = model.layout
    private val vehicleParts = VehicleSceneParts(model, style, presentation)
    private val plan = PlanProjector(options)
    /** The isometric projection from the corner the view is seen from. */
    private val isoProjection = IsoProjection(view.seenFrom)
    private val iso = IsometricProjector(plan, isoProjection)

    /** How this builder draws the world: the projection [options] asks for, else its view's. */
    val projection: ViewProjection get() = options.projection ?: view.projection

    private val isometric: Boolean get() = projection == ViewProjection.ISOMETRIC

    /**
     * The floor point under the drawn point ([x], [y]): the point itself in plan, and in the isometric view the point
     * of the floor projected there, so a viewer can tell what is under its pointer.
     */
    fun floorPointAt(x: Double, y: Double): Pair<Double, Double> = if (isometric) isoProjection.floorPoint(x, y) else x to y

    /**
     * The floor points that could be under the drawn point ([x], [y]), highest first: the point itself in plan; in
     * the isometric view, the floor point under each height from the tallest thing's down to the floor, since what
     * is drawn there may be the top of a block or the floor behind it.
     */
    fun floorPointsAt(x: Double, y: Double): List<Pair<Double, Double>> {
        if (!isometric) return listOf(x to y)
        return (PICK_HEIGHTS downTo 0).map { i -> isoProjection.floorPoint(x, y + tallest * i / PICK_HEIGHTS * IsoProjection.Z) }
    }

    /**
     * How high the tallest thing reaches in the isometric view, for framing it: a block with what stands on it, or an
     * upright glyph. A glyph is drawn its size high on screen, which is its size over [IsoProjection.Z] in height.
     */
    private val tallest: Double by lazy {
        val glyph = largestMovingGlyph() / IsoProjection.Z
        val units = layout?.resources?.maxOfOrNull { lookOf(MemberKind.RESOURCE, it.resourceName)?.height ?: it.size } ?: 0.0
        if (units > 0.0) units + glyph else glyph
    }

    /** [box] of the floor as drawn: itself in plan, and projected with what stands on it in the isometric view. */
    private fun drawn(box: BoundingBox): BoundingBox = if (isometric) isoProjection.bounds(box, tallest) else box

    /**
     * The world rectangle a view should frame.
     *
     * The naive rule — union the layout's declared canvas with the extent of actual movement — fails badly
     * for spatial models: a continuous space a hundred units across, unioned with the default canvas of a
     * thousand by seven hundred, fits the canvas and leaves the agents in a corner a few percent of the
     * viewport wide. A trace with no layout at all is the worst case, since the canvas is then pure
     * default. So when the content occupies only a small share of the declared canvas, the content wins;
     * otherwise the declared canvas wins, which preserves whatever whitespace the author arranged.
     *
     * Content with no area (a lone station marker, or markers in one row) cannot be framed on its own, since
     * no view fits a world of zero size; the declared canvas frames it instead.
     */
    fun worldBounds(): BoundingBox = bounds

    /** The replay and its layout are fixed for a builder, so the world is worked out once. */
    private val bounds: BoundingBox by lazy { computeWorldBounds() }

    private fun computeWorldBounds(): BoundingBox {
        val all = contentBounds()
        val content = all?.takeIf { it.width > 0.0 && it.height > 0.0 }
        val declared = layout?.let { BoundingBox(0.0, 0.0, it.width, it.height) }
        if (declared == null) return content?.grown(contentMargin(content)) ?: all?.let { centredOn(it) } ?: DEFAULT_WORLD
        val c = content ?: return all?.let { declared.union(it) } ?: declared
        val fillsCanvas = c.width >= CANVAS_SHARE * declared.width && c.height >= CANVAS_SHARE * declared.height
        return if (fillsCanvas) declared.union(c) else c.grown(contentMargin(c))
    }

    /**
     * The view that frames this scene in a panel of [widthPx] by [heightPx] pixels before any zoom or pan:
     * [world] (by default [worldBounds]) fitted and centred, with the legend's column reserved on the right when the legend is
     * shown, so the legend never covers the drawing. The column is capped at [MAX_LEGEND_SHARE] of the
     * width, so a long state name cannot squeeze the drawing away. Every viewer frames a scene this way.
     *
     * The element labels are kept inside the view too. A label is drawn in pixels from its element, so the
     * world's bounds do not hold it: a queue whose head is the rightmost thing in the layout has its name
     * running off the edge. So the world is fitted, each label's reach past the view is measured at that
     * scale, the world is grown by it, and the fit repeated; the labels keep their size as the scale
     * shrinks, so a few rounds settle it. The growth is capped at twice the world's own size on each side, so a
     * label too long for the panel narrows the drawing without shrinking it away.
     *
     * The labels are [labelsOf]'s, this scene's by default. A viewer that keeps its framing while the layout is
     * edited passes the builder it first framed, with that builder's world, so a label renamed or moved by an
     * edit does not move the picture.
     */
    fun homeView(
        widthPx: Double,
        heightPx: Double,
        world: BoundingBox = viewWorld(),
        labelsOf: SceneBuilder = this
    ): ViewTransform {
        val legend = if (options.showLegend) legendFootprint()?.widthPx ?: 0.0 else 0.0
        val reserved = legend.coerceAtMost(widthPx * MAX_LEGEND_SHARE)
        val w = (widthPx - reserved).coerceAtLeast(1.0)
        val labels = labelsOf.elementLabels.filter { it.x in world.minX..world.maxX && it.y in world.minY..world.maxY }
        var box = world
        var view = ViewTransform.fit(box, w, heightPx)
        repeat(LABEL_FIT_ROUNDS) {
            var left = 0.0
            var right = 0.0
            var top = 0.0
            var bottom = 0.0
            for (label in labels) {
                val x = view.toScreenX(label.x) + label.screenOffsetX
                val y = view.toScreenY(label.y) + label.screenOffsetY
                left = maxOf(left, -x)
                right = maxOf(right, x + label.text.length * LABEL_CHAR_WIDTH - w)
                top = maxOf(top, LABEL_ASCENT - y)
                bottom = maxOf(bottom, y + LABEL_DESCENT - heightPx)
            }
            if (left <= 0.0 && right <= 0.0 && top <= 0.0 && bottom <= 0.0) return view
            // A few pixels beyond the overrun, since the next fit's smaller scale draws the anchors inward but not
            // the labels' own pixel lengths.
            fun grow(px: Double) = if (px > 0.0) (px + LABEL_FIT_SLACK) / view.scale else 0.0
            box = BoundingBox(
                maxOf(box.minX - grow(left), world.minX - LABEL_GROWTH_CAP * world.width),
                maxOf(box.minY - grow(top), world.minY - LABEL_GROWTH_CAP * world.height),
                minOf(box.maxX + grow(right), world.maxX + LABEL_GROWTH_CAP * world.width),
                minOf(box.maxY + grow(bottom), world.maxY + LABEL_GROWTH_CAP * world.height)
            )
            view = ViewTransform.fit(box, w, heightPx)
        }
        return view
    }

    /** The element labels as drawn at rest: their text and anchors are what the framing has to make room for. */
    private val elementLabels: List<DrawCmd.Text> by lazy {
        if (!isometric) labelCommands(STATIC_TIME, static = true).filterIsInstance<DrawCmd.Text>()
        else labels(STATIC_TIME, static = true).mapNotNull { label ->
            isoLabel(WorldItem.Flat(label.text, memberKindOf(label.kind)?.let { MemberRef(it, label.name) })) as? DrawCmd.Text
        }
    }

    /** A small margin so glyphs at the very edge of the content are not clipped. */
    private fun contentMargin(b: BoundingBox): Double =
        (sqrt(b.width * b.width + b.height * b.height) * 0.02).coerceAtLeast(1e-9)

    /** The default world, centred on [content], for a trace with no layout whose content has no area. */
    private fun centredOn(content: BoundingBox): BoundingBox {
        val cx = (content.minX + content.maxX) / 2.0
        val cy = (content.minY + content.maxY) / 2.0
        return BoundingBox(
            cx - DEFAULT_WORLD.width / 2.0, cy - DEFAULT_WORLD.height / 2.0,
            cx + DEFAULT_WORLD.width / 2.0, cy + DEFAULT_WORLD.height / 2.0
        )
    }

    /**
     * Everything actually drawn: motion extents, space backdrops, and placed layout elements. An element drawn
     * as a glyph of a world size counts with its whole glyph, so one at the edge of the world is not cut in
     * half; a moving glyph is allowed the largest size a moving object is drawn at.
     */
    private fun contentBounds(): BoundingBox? {
        var box: BoundingBox? = model.coordinateBounds()?.let { it.grown(largestMovingGlyph() / 2.0) }
        for (space in model.effectiveSpaces) box = BoundingBox.union(box, spaceBounds(space))
        layout?.let { l ->
            val pts = ArrayList<Pair<Double, Double>>()
            fun add(p: LayoutPoint?) { if (p != null) pts.add(p.x to p.y) }
            l.queues.forEach { q ->
                add(q.position)
                val rad = q.growthDegrees.toRadians()
                val run = q.spacing * q.maxShown.coerceAtLeast(1)
                pts.add((q.position.x + run * cos(rad)) to (q.position.y + run * sin(rad)))
            }
            fun addGlyph(p: LayoutPoint?, size: Double) {
                if (p == null) return
                pts.add((p.x - size / 2.0) to (p.y - size / 2.0))
                pts.add((p.x + size / 2.0) to (p.y + size / 2.0))
            }
            l.resources.forEach { addGlyph(it.position, it.size) }
            l.stations.forEach { add(it.position) }
            l.locations.forEach { add(it.position) }
            // Movers at rest at one spot are fanned onto a ring (see moverCommands), so count each where it is drawn.
            val atRest = l.movableResources.mapNotNull { mr -> moverAtRest(mr)?.let { mr to WorldPoint(it.x, it.y, 0.0) } }
            for (group in coLocatedGroups(atRest, { it.second }, { it.first.size })) {
                group.forEachIndexed { j, (mr, p) ->
                    val (ox, oy) = fanRingOffset(j, group.size, mr.size * MOVER_FAN_SHARE)
                    addGlyph(LayoutPoint(p.x + ox, p.y + oy), mr.size)
                }
            }
            l.storages.forEach {
                turnedCorners(it.position.x, it.position.y, it.position.x + it.width, it.position.y + it.height,
                    lookOf(MemberKind.STORAGE, it.suspensionName)?.rotation).forEach { c -> add(c) }
            }
            l.bars.forEach { pts.add(it.position.x to it.position.y); pts.add((it.position.x + it.width) to (it.position.y + it.height)) }
            l.plots.forEach { pts.add(it.position.x to it.position.y); pts.add((it.position.x + it.width) to (it.position.y + it.height)) }
            l.histograms.forEach { pts.add(it.position.x to it.position.y); pts.add((it.position.x + it.width) to (it.position.y + it.height)) }
            l.summaries.forEach { add(it.position) }
            l.conveyors.forEach { c -> conveyorRoutes(c).forEach { route -> route.forEach { add(it) } } }
            l.clocks.forEach { add(it.position) }
            l.values.forEach { add(it.position) }
            l.background.indices.forEach { i -> l.pointsOf(MemberRef(MemberKind.BACKGROUND, i.toString()), presentation).forEach { add(it) } }
            l.paths.forEach { p -> l.pathPolyline(p).forEach { add(it) } }
            box = BoundingBox.union(box, BoundingBox.of(pts.asSequence()))
        }
        return box
    }

    /**
     * The largest glyph anything that moves is drawn at: each entity and agent type at its drawn size (the
     * default for a type with no object class), and each movable resource.
     */
    private fun largestMovingGlyph(): Double {
        val types = model.entityTypeNames + model.agentNames.map { model.agentTypeOf(it) ?: it }
        val objects = types.maxOfOrNull { style.objectSize(it) } ?: 0.0
        val movers = layout?.movableResources?.maxOfOrNull { it.size } ?: 0.0
        return maxOf(objects, movers)
    }

    private fun spaceBounds(space: SpatialSpaceDescriptor): BoundingBox? = when (space) {
        is SpatialSpaceDescriptor.Continuous -> BoundingBox(space.xMin, space.yMin, space.xMax, space.yMax)
        is SpatialSpaceDescriptor.Grid -> BoundingBox(
            space.originX, space.originY,
            space.originX + space.cols * space.cellSize,
            space.originY + space.rows * space.cellSize
        )
        is SpatialSpaceDescriptor.Network -> BoundingBox.of(space.nodes.asSequence().map { it.position.x to it.position.y })
    }

    /**
     * A grid obstacle overlay's blocked cells, filled behind everything that moves.
     *
     * The wall in an evacuation model is not decoration — it is the constraint the whole run is about, and
     * without it a crowd funnelling towards nothing is unreadable. The cells come from the model's own
     * geometry, extracted into the layout, so this draws what the model actually blocks.
     *
     * Resolving a cell to the world takes three tries, in the order that respects what the author declared: a
     * grid space the overlay names owns the mapping; failing that an explicit cell size on the overlay itself;
     * failing that a continuous space's own bounds divided into the overlay's columns. Matching by name is
     * loose on purpose — the projection a model exports is often named differently from the space it is drawn
     * on ("grid" against "floor") — so a sole space, or the only grid, will do.
     */
    private fun obstacleCommands(): List<DrawCmd> {
        val l = layout ?: return emptyList()
        val cmds = ArrayList<DrawCmd>()
        for (spec in l.spaceGeometry) {
            if (spec.blockedCells.isEmpty()) continue
            val grid = cellFrame(spec) ?: continue
            for (blocked in spec.blockedCells) {
                cmds.add(
                    DrawCmd.Rect(
                        grid.originX + blocked.col * grid.cell, grid.originY + blocked.row * grid.cell,
                        Extent.world(grid.cell), Extent.world(grid.cell), fill = OBSTACLE
                    )
                )
            }
        }
        return cmds
    }

    /**
     * Ground that is passable but costly, shaded in proportion to what it costs.
     *
     * A grid can say more than "wall" or "floor": a cell carries a traversal cost, and a route weighs that
     * cost against distance. Undrawn, an agent taking the long way round looks like a bug — the reason is
     * real and is in the model, just invisible. Shading it is what turns "why did it go that way" into
     * something a reader can see.
     *
     * Only cells above the default cost of 1.0 are drawn, so ordinary floor stays clean, and the shade is
     * relative to the costliest cell present rather than absolute: what matters is which ground an agent is
     * avoiding, not the arithmetic.
     */
    private fun terrainCommands(): List<DrawCmd> {
        val l = layout ?: return emptyList()
        val cmds = ArrayList<DrawCmd>()
        for (spec in l.spaceGeometry) {
            val costly = spec.cellCosts.filter { it.cost > 1.0 }
            if (costly.isEmpty()) continue
            val grid = cellFrame(spec) ?: continue
            val dearest = costly.maxOf { it.cost }
            for (c in costly) {
                // Across the range present, so a floor with one slow patch still shows it.
                val share = if (dearest > 1.0) (c.cost - 1.0) / (dearest - 1.0) else 1.0
                val alpha = (TERRAIN_MIN_ALPHA + share * (TERRAIN_MAX_ALPHA - TERRAIN_MIN_ALPHA)).toInt()
                cmds.add(
                    DrawCmd.Rect(
                        grid.originX + c.col * grid.cell, grid.originY + c.row * grid.cell,
                        Extent.world(grid.cell), Extent.world(grid.cell),
                        fill = TERRAIN.copy(a = alpha)
                    )
                )
            }
        }
        return cmds
    }

    private class CellFrame(val originX: Double, val originY: Double, val cell: Double)

    /**
     * Where a grid overlay's cell (0,0) sits and how big a cell is.
     *
     * Three tries, in the order that respects what the author declared: a grid space the overlay names owns
     * the mapping; failing that an explicit cell size on the overlay itself; failing that a continuous
     * space's bounds divided into the overlay's columns. Matching by name is loose on purpose — the
     * projection a model exports is often named differently from the space it is drawn on ("grid" against
     * "floor") — so a sole space, or the only grid, will do.
     */
    private fun cellFrame(spec: GridGeometry): CellFrame? {
        val space = model.effectiveSpaces.firstOrNull { it.name == spec.spaceName }
            ?: model.effectiveSpaces.singleOrNull()
            ?: model.effectiveSpaces.firstOrNull { it is SpatialSpaceDescriptor.Grid }
        return when {
            space is SpatialSpaceDescriptor.Grid -> CellFrame(space.originX, space.originY, space.cellSize)
            spec.cellSize != null -> CellFrame(spec.originX ?: 0.0, spec.originY ?: 0.0, spec.cellSize!!)
            space is SpatialSpaceDescriptor.Continuous ->
                CellFrame(space.xMin, space.yMin, (space.xMax - space.xMin) / spec.cols.coerceAtLeast(1))
            else -> CellFrame(spec.originX ?: 0.0, spec.originY ?: 0.0, spec.cellSize ?: 1.0)
        }
    }

    /** The static skeleton only — every element at rest, with no replay state. */
    fun buildStatic(viewport: Viewport? = null, scale: Double? = null): Scene =
        build(STATIC_TIME, static = true, viewport = viewport, scale = scale)

    /**
     * The frame at simulated time [t]. [viewport] is only needed for edge-anchored screen chrome (the
     * legend); without it the legend falls back to the top-left corner. [scale], the view's pixels per world
     * unit, lets a label go when its element is drawn too small to read it by; without it every label is drawn.
     */
    fun build(t: Double, viewport: Viewport? = null, scale: Double? = null): Scene =
        build(t, static = false, viewport = viewport, scale = scale)

    private fun build(t: Double, static: Boolean, viewport: Viewport? = null, scale: Double? = null): Scene {
        if (isometric) return buildIsometric(t, static, viewport, scale)
        val layers = ArrayList<Layer>()
        val parts = worldParts(t, static, scale)
        val shown = Shown(parts)
        for (group in shown.groups) {
            for ((name, items) in parts) {
                val kept = items.filter { shown.draws(it, group) }
                if (kept.isNotEmpty()) {
                    val cmds = plan.project(kept)
                    if (cmds.isNotEmpty()) layers.add(Layer(if (group == null) name else "$name@${group.name}", DrawSpace.WORLD, cmds))
                }
            }
        }
        shown.collapsedCommands(static).takeIf { it.isNotEmpty() }?.let { layers.add(Layer("collapsedAreas", DrawSpace.WORLD, it)) }
        if (options.showLegend) legendCommands(viewport).takeIf { it.isNotEmpty() }?.let { layers.add(Layer("legend", DrawSpace.SCREEN, it)) }
        if (options.showTitle) titleCommands().takeIf { it.isNotEmpty() }?.let { layers.add(Layer("title", DrawSpace.SCREEN, it)) }
        return Scene(layers, worldBounds(), t)
    }

    /**
     * The frame at [t] in the isometric view. First the floor, each layer of what the view shows in turn (the parts
     * of the world projected flat, with the notes and displays written on it, the shadows and what lies on the
     * floor); then everything that stands up, of every layer, back to front, since what is nearer hides what is
     * behind it whatever layer it is in; then the captions, the element labels and the clock, upright at their
     * projected places, so a block in front cannot hide them.
     */
    private fun buildIsometric(t: Double, static: Boolean, viewport: Viewport?, scale: Double?): Scene {
        val layers = ArrayList<Layer>()
        val parts = worldParts(t, static, scale)
        val shown = Shown(parts)
        iso.begin(parts.flatMap { (_, items) -> items.mapNotNull { (it as? WorldItem.Placed)?.obj } })
        val over = ArrayList<Layer>()
        val pieces = ArrayList<IsometricProjector.Piece>()
        val captions = ArrayList<Layer>()
        for (group in shown.groups) {
            fun named(name: String) = if (group == null) name else "$name@${group.name}"
            val written = ArrayList<DrawCmd>()
            for ((name, items) in parts) {
                val kept = items.filter { shown.draws(it, group) }
                if (kept.isEmpty()) continue
                when (name) {
                    "clock" -> over.add(Layer(named(name), DrawSpace.WORLD, kept.filterIsInstance<WorldItem.Flat>().map { iso.flat(it.cmd) }))
                    "labels" -> over.add(Layer(named(name), DrawSpace.WORLD, kept.filterIsInstance<WorldItem.Flat>().map { isoLabel(it) }))
                    else -> {
                        val floor = ArrayList<DrawCmd>()
                        for (item in kept) when (item) {
                            is WorldItem.Flat -> when {
                                item.cmd is DrawCmd.Text && item.follows != null -> written.add(iso.flat(item.cmd))
                                // Notes and displays are written on the floor, so they keep the spacing they have in plan.
                                name == "background" || name == "displays" -> floor.add(iso.flat(item.cmd, textOnFloor = true))
                                else -> floor.add(iso.flat(item.cmd))
                            }
                            is WorldItem.Placed -> {}
                        }
                        val placed = iso.place(kept.mapNotNull { (it as? WorldItem.Placed)?.obj })
                        floor.addAll(placed.floor)
                        pieces.addAll(placed.pieces)
                        written.addAll(placed.captions)
                        if (floor.isNotEmpty()) layers.add(Layer(named(name), DrawSpace.WORLD, floor))
                    }
                }
            }
            if (written.isNotEmpty()) captions.add(Layer(named("captions"), DrawSpace.WORLD, written))
        }
        if (pieces.isNotEmpty()) layers.add(Layer("objects", DrawSpace.WORLD, iso.sorted(pieces)))
        layers.addAll(captions)
        layers.addAll(over)
        shown.collapsedCommands(static).takeIf { it.isNotEmpty() }?.let { cmds -> layers.add(Layer("collapsedAreas", DrawSpace.WORLD, cmds.map { iso.flat(it) })) }
        if (options.showLegend) legendCommands(viewport).takeIf { it.isNotEmpty() }?.let { layers.add(Layer("legend", DrawSpace.SCREEN, it)) }
        if (options.showTitle) titleCommands().takeIf { it.isNotEmpty() }?.let { layers.add(Layer("title", DrawSpace.SCREEN, it)) }
        return Scene(layers, drawn(worldBounds()), t)
    }

    /**
     * An element's label in the isometric view: at its projected anchor, raised to the top of a resource's block or
     * of a mover's glyph, so it sits over what it names rather than on the floor under it.
     */
    private fun isoLabel(item: WorldItem.Flat): DrawCmd {
        val text = item.cmd as? DrawCmd.Text ?: return iso.flat(item.cmd)
        val owner = item.owner
        val lift = when (owner?.kind) {
            MemberKind.RESOURCE -> layout?.resources?.firstOrNull { it.resourceName == owner.name }?.let { lookOf(MemberKind.RESOURCE, it.resourceName)?.height ?: it.size } ?: 0.0
            MemberKind.MOVABLE_RESOURCE -> layout?.movableResources?.firstOrNull { it.name == owner.name }?.size?.let { it / IsoProjection.Z } ?: 0.0
            else -> 0.0
        }
        return iso.flat(text, lift)
    }

    /**
     * The world's parts at time [t], each named and in drawing order, every item tagged with the layout thing it
     * belongs to. [scale], when known, drops the labels of elements drawn too small to read them by.
     */
    private fun worldParts(t: Double, static: Boolean, scale: Double?): List<Pair<String, List<WorldItem>>> = buildList {
        fun flat(name: String, cmds: List<DrawCmd>, owner: MemberRef? = null) = add(name to cmds.map { WorldItem.Flat(it, owner) })
        fun owned(name: String, parts: List<Pair<MemberRef?, List<DrawCmd>>>) =
            add(name to parts.flatMap { (owner, cmds) -> cmds.map { WorldItem.Flat(it, owner) } })
        owned("spaces", model.effectiveSpaces.map { MemberRef(MemberKind.SPACE, it.name) to spaceCommands(it) })
        flat("terrain", terrainCommands())
        flat("obstacles", obstacleCommands())
        if (options.showFlowField && !static) flat("flowField", flowFieldCommands())
        if (options.showPlannedPaths && !static) flat("plannedPaths", plannedPathCommands(t))
        owned("background", layout?.background.orEmpty().mapIndexed { i, b ->
            MemberRef(MemberKind.BACKGROUND, i.toString()) to listOfNotNull(backgroundCommand(b, turnOf(MemberKind.BACKGROUND, i.toString())))
        })
        flat("areas", areaOutlineCommands())
        owned("paths", layout?.paths.orEmpty().map { MemberRef(MemberKind.PATH, it.name) to listOfNotNull(pathCommand(it)) })
        owned("guidePaths", vehicleParts.guidePathParts(t, static).map { (name, cmds) -> MemberRef(MemberKind.GUIDED_PATH, name) to cmds })
        val objects = objectLayers(t, static).toMap()
        fun objectPart(name: String) = objects[name]?.let { add(name to it) }
        objectPart("conveyors")
        objectPart("stations")
        objectPart("locations")
        objectPart("queues")
        objectPart("storages")
        objectPart("resources")
        owned("displays", displays(t, static).map { MemberRef(it.kind, it.responseName) to it.commands })
        objectPart("entities")
        objectPart("stationContents")
        objectPart("agents")
        if (options.showVectors && !static) flat("vectors", vectorCommands(t))
        if (options.showAssignments && !static) flat("assignments", vehicleParts.assignmentCommands(t))
        objectPart("movers")
        objectPart("transporters")
        if (options.showMarkerPulses && !static) flat("pulses", pulseCommands(t))
        add("labels" to labels(t, static).filter { scale == null || legible(it, scale) }.map { label ->
            val ref = memberKindOf(label.kind)?.let { MemberRef(it, label.name) }
            WorldItem.Flat(label.text, ref, follows = if (label.kind == ElementKind.MOVABLE_RESOURCE) "mover/${label.name}" else null)
        })
        owned("clock", clockCommands(t, static).mapIndexed { i, c -> MemberRef(MemberKind.CLOCK, i.toString()) to listOf(c) })
    }

    /** The world rectangle this builder's view frames: its frame, its area's region, or else the whole world. */
    fun viewWorld(): BoundingBox = drawn(viewFloor())

    /** The rectangle of the floor this builder's view frames, in plan. */
    private fun viewFloor(): BoundingBox {
        view.frame?.let { return BoundingBox(it.minX, it.minY, it.maxX, it.maxY) }
        val l = layout ?: return worldBounds()
        val r = view.area?.let { presentation.regionOf(it, l) } ?: return worldBounds()
        return BoundingBox(r.minX, r.minY, r.maxX, r.maxY)
    }

    /** The part of the run this builder's view shows: its time window within the run, or the whole run. */
    fun viewTimeRange(): ClosedRange<Double> {
        val run = model.timeRange
        val w = view.timeWindow ?: return run
        val start = w.start.coerceIn(run.start, run.endInclusive)
        return start..w.end.coerceIn(start, run.endInclusive)
    }

    /** Whether [label]'s element is drawn large enough at [scale] for its label to be read by. */
    private fun legible(label: ElementLabelText, scale: Double): Boolean {
        val size = elementWorldSize(label.kind, label.name) ?: return true
        return size * scale >= MIN_LABELLED_PX
    }

    /** How large an element is drawn in world units, or null for one drawn at a fixed size on screen. */
    private fun elementWorldSize(kind: ElementKind, name: String): Double? {
        val l = layout ?: return null
        return when (kind) {
            ElementKind.RESOURCE -> l.resources.firstOrNull { it.resourceName == name }?.size
            ElementKind.QUEUE -> l.queues.firstOrNull { it.queueName == name }?.let { it.spacing * it.maxShown.coerceAtLeast(1) }
            ElementKind.MOVABLE_RESOURCE -> l.movableResources.firstOrNull { it.name == name }?.size
            else -> null
        }
    }


    /** The layout things placed objects belong to, by the start of their ids: `queue/<name>`, `mover/<name>`, ... */
    private val ownerByKey: Map<String, MemberRef> by lazy {
        val l = layout ?: return@lazy emptyMap()
        buildMap {
            l.queues.forEach { put("queue/${it.queueName}", MemberRef(MemberKind.QUEUE, it.queueName)) }
            l.resources.forEach { put("resource/${it.resourceName}", MemberRef(MemberKind.RESOURCE, it.resourceName)) }
            l.stations.forEach { put("station/${it.stationName}", MemberRef(MemberKind.STATION, it.stationName)) }
            l.locations.forEach { put("location/${it.locationName}", MemberRef(MemberKind.LOCATION, it.locationName)) }
            l.storages.forEach { put("storage/${it.suspensionName}", MemberRef(MemberKind.STORAGE, it.suspensionName)) }
            l.conveyors.forEach { put("conveyor/${it.conveyorName}", MemberRef(MemberKind.CONVEYOR, it.conveyorName)) }
            l.movableResources.forEach { put("mover/${it.name}", MemberRef(MemberKind.MOVABLE_RESOURCE, it.name)) }
            l.guidedTransporters.forEach { put("transporter/${it.name}", MemberRef(MemberKind.GUIDED_TRANSPORTER, it.name)) }
        }
    }

    /** The object classes some layer lists: an entity of one of these goes with its class, not with what holds it. */
    private val layeredClasses: Set<String> by lazy {
        presentation.layers.flatMap { it.members }.filter { it.kind == MemberKind.OBJECT_CLASS }.map { it.name }.toSet()
    }

    /** The layout thing [o] belongs to: its object class when a layer lists it, else what holds it, else none. */
    private fun ownerOf(o: PlacedObject): MemberRef? {
        o.objectClass?.takeIf { it in layeredClasses }?.let { return MemberRef(MemberKind.OBJECT_CLASS, it) }
        return holderOf(o)
    }

    /** The layout thing that holds [o] (its queue, resource, mover, ...), whatever layer its class is in; or none. */
    private fun holderOf(o: PlacedObject): MemberRef? {
        if (ownerByKey.isEmpty()) return null
        for (start in listOfNotNull(o.parent, o.id)) {
            var key = start
            while (true) {
                ownerByKey[key]?.let { return it }
                val cut = key.lastIndexOf('/')
                if (cut <= 0) break
                key = key.substring(0, cut)
            }
        }
        return null
    }

    /**
     * What a frame shows of [parts] under this builder's view: the groups to draw (null for the things no layer
     * lists, then each visible layer), what each draws, and the blocks of the collapsed areas.
     */
    private inner class Shown(private val parts: List<Pair<String, List<WorldItem>>>) {
        private val hiddenLayers = view.hiddenLayers.toSet()
        val groups: List<ksl.app.animation.layout.LayoutLayer?> = listOf(null) + presentation.layers.filter { it.name !in hiddenLayers }

        /** Each collapsed area with no collapsed area around it, with its region. */
        private val collapsed: List<Pair<String, WorldRect>> = run {
            val names = view.collapsedAreas.toSet()
            val l = layout
            if (names.isEmpty() || l == null) emptyList()
            else names.filter { n -> presentation.areaChain(n).drop(1).none { it.name in names } }
                .mapNotNull { n -> presentation.regionOf(n, l)?.let { n to it } }
        }

        /** The collapsed area a layout thing is in, the outermost one, or null. */
        private fun collapsedAreaOf(ref: MemberRef?): String? {
            if (ref == null || collapsed.isEmpty()) return null
            val chain = presentation.areaOf(ref)?.let { presentation.areaChain(it.name) } ?: return null
            return chain.lastOrNull { a -> collapsed.any { it.first == a.name } }?.name
        }

        private fun regionHolding(x: Double, y: Double): String? = collapsed.firstOrNull { it.second.contains(x, y) }?.first

        /** Each placed object's owner, by its id, so what follows it (a body, a label) goes where it goes. */
        private val ownerOfId: Map<String, MemberRef?> by lazy {
            buildMap { for ((_, items) in parts) for (item in items) if (item is WorldItem.Placed) put(item.obj.id, ownerOf(item.obj)) }
        }

        private val ownerOfItem = HashMap<WorldItem, MemberRef?>()
        private fun owner(item: WorldItem): MemberRef? = ownerOfItem.getOrPut(item) {
            when (item) {
                is WorldItem.Flat -> item.owner ?: item.follows?.let { ownerOfId[it] }
                is WorldItem.Placed -> ownerOf(item.obj)
            }
        }

        /** The placed objects hidden by a collapsed area, by the area they are counted in. */
        private val hiddenIn = HashMap<String, MutableList<PlacedObject>>()
        private val hiddenIds = HashSet<String>()

        init {
            if (collapsed.isNotEmpty()) {
                for ((_, items) in parts) for (item in items) {
                    if (item !is WorldItem.Placed) continue
                    val o = item.obj
                    // What holds it decides first, so an entity whose class is in a layer stays with its queue.
                    val area = collapsedAreaOf(holderOf(o)) ?: collapsedAreaOf(owner(item)) ?: regionHolding(o.x, o.y) ?: continue
                    hiddenIn.getOrPut(area) { ArrayList() }.add(o)
                    hiddenIds.add(o.id)
                }
            }
        }

        /** Whether [ref] is shown: not in a hidden layer and not in a collapsed area. */
        fun shows(ref: MemberRef?): Boolean {
            if (ref == null) return true
            val layer = presentation.layerOf(ref)
            if (layer != null && layer.name in hiddenLayers) return false
            return collapsedAreaOf(ref) == null
        }

        /** Whether [item] is drawn in [group]. */
        fun draws(item: WorldItem, group: ksl.app.animation.layout.LayoutLayer?): Boolean {
            val ref = owner(item)
            val itsGroup = ref?.let { presentation.layerOf(it) }
            if (itsGroup?.name != group?.name) return false
            if (collapsed.isEmpty()) return true
            if (collapsedAreaOf(ref) != null) return false
            return when (item) {
                is WorldItem.Placed -> item.obj.id !in hiddenIds
                is WorldItem.Flat -> item.follows == null || item.follows !in hiddenIds
            }
        }

        /** Each collapsed area as a block over its region, with its title and, during the run, how many entities it holds. */
        fun collapsedCommands(static: Boolean): List<DrawCmd> = collapsed.flatMap { (name, r) ->
            val area = presentation.area(name)
            val title = area?.title ?: name
            val inside = hiddenIn[name].orEmpty()
            val count = inside.filter { it.kind in COUNTED }.distinctBy { it.id }.sumOf { if (it.kind == ObjectKind.LOAD) it.count else 1 }
            buildList {
                add(DrawCmd.Rect(r.minX, r.minY, Extent.world(r.width), Extent.world(r.height), fill = AREA_FILL, stroke = AREA_EDGE, strokeWidth = 1.5))
                add(DrawCmd.Text(r.minX, r.minY, title, RgbaColor.DARK_GRAY, bold = true, screenOffsetX = 6.0, screenOffsetY = 16.0))
                if (!static) {
                    add(DrawCmd.Text((r.minX + r.maxX) / 2, (r.minY + r.maxY) / 2, if (count == 1) "1 entity" else "$count entities",
                        RgbaColor.DARK_GRAY, anchor = TextAnchor.MIDDLE))
                }
            }
        }
    }

    /** The outline and title of each expanded area that asks to be outlined and is not inside a collapsed one. */
    private fun areaOutlineCommands(): List<DrawCmd> {
        val l = layout ?: return emptyList()
        val collapsedNames = view.collapsedAreas.toSet()
        return presentation.areas.filter { a -> a.outlined && presentation.areaChain(a.name).none { it.name in collapsedNames } }
            .flatMap { a ->
                val r = presentation.regionOf(a.name, l) ?: return@flatMap emptyList()
                listOf(
                    DrawCmd.Rect(r.minX, r.minY, Extent.world(r.width), Extent.world(r.height), stroke = AREA_EDGE, strokeWidth = 1.0),
                    DrawCmd.Text(r.minX, r.minY, a.title ?: a.name, AREA_EDGE, screenOffsetX = 4.0, screenOffsetY = -4.0),
                )
            }
    }

    /**
     * The things in the world at time [t], in the order they are drawn: conveyor cells, stations, locations,
     * queue members, storages and their members, resource units and their occupants, entities in free space,
     * network entities (when station contents are shown), agents, movers with what they carry, and transporters
     * with their loads. The plan view draws exactly these; another view can draw them its own way. [static]
     * gives the skeleton at rest, with no replay state. What this builder's view hides (a hidden layer, a
     * collapsed area's contents) is left out.
     */
    fun placedObjects(t: Double, static: Boolean = false): List<PlacedObject> {
        val parts = objectLayers(t, static)
        val shown = Shown(parts)
        return parts.flatMap { (_, items) ->
            items.filter { item -> shown.groups.any { shown.draws(item, it) } }.mapNotNull { (it as? WorldItem.Placed)?.obj }
        }
    }

    /** The world layers made of placed objects, each with its flat floor geometry, in drawing order. */
    private fun objectLayers(t: Double, static: Boolean): List<Pair<String, List<WorldItem>>> = buildList {
        add("conveyors" to conveyorItems(t, static))
        add("stations" to stationItems())
        add("locations" to locationItems())
        add("queues" to queueItems(t, static))
        add("storages" to storageItems(t, static))
        add("resources" to resourceItems(t, static))
        if (!static) {
            add("entities" to entityItems(t))
            if (options.showStationContents) add("stationContents" to stationContentItems(t))
            add("agents" to agentItems(t))
        }
        add("movers" to moverItems(t, static))
        add("transporters" to vehicleParts.transporterItems(t, static))
    }

    // ── spatial context ─────────────────────────────────────────────────────────────────────────────

    private fun spaceCommands(space: SpatialSpaceDescriptor): List<DrawCmd> {
        val cmds = ArrayList<DrawCmd>()
        run {
            when (space) {
                is SpatialSpaceDescriptor.Continuous -> cmds.add(
                    // A faint fill plus a slightly stronger border, so a room or airspace reads as a region
                    // rather than a hairline outline.
                    DrawCmd.Rect(
                        x = space.xMin, y = space.yMin,
                        width = Extent.world(space.xMax - space.xMin),
                        height = Extent.world(space.yMax - space.yMin),
                        fill = SPACE_FILL, stroke = SPACE_BORDER, strokeWidth = 1.5
                    )
                )
                is SpatialSpaceDescriptor.Grid -> {
                    val right = space.originX + space.cols * space.cellSize
                    val bottom = space.originY + space.rows * space.cellSize
                    for (c in 0..space.cols) {
                        val x = space.originX + c * space.cellSize
                        cmds.add(DrawCmd.Polyline(listOf(x to space.originY, x to bottom), GRID_LINE))
                    }
                    for (r in 0..space.rows) {
                        val y = space.originY + r * space.cellSize
                        cmds.add(DrawCmd.Polyline(listOf(space.originX to y, right to y), GRID_LINE))
                    }
                }
                is SpatialSpaceDescriptor.Network -> {
                    val byId = space.nodes.associateBy { it.id }
                    for (e in space.edges) {
                        val from = byId[e.from]?.position ?: continue
                        val to = byId[e.to]?.position ?: continue
                        cmds.add(DrawCmd.Polyline(listOf(from.x to from.y, to.x to to.y), NETWORK_LINE))
                    }
                    // Faint node anchors with no id labels: agents emitted at these slots draw their state
                    // colors on top, and for a hand-authored network the dots and edges still convey the graph.
                    for (node in space.nodes) {
                        cmds.add(DrawCmd.Circle(node.position.x, node.position.y, MARKER_RADIUS, fill = NETWORK_LINE))
                    }
                }
            }
        }
        return cmds
    }

    /** [b] as drawn; an image is turned [turn] radians about its middle. */
    private fun backgroundCommand(b: BackgroundElement, turn: Double?): DrawCmd? {
        val color = RgbaColor.parse(b.color)
        return when (b.kind) {
            BackgroundKind.LINE, BackgroundKind.POLYLINE ->
                if (b.points.size < 2) null
                else DrawCmd.Polyline(b.points.map { it.x to it.y }, color, b.strokeWidth)
            BackgroundKind.RECT ->
                if (b.points.size < 2) null else {
                    val a = b.points[0]
                    val c = b.points[1]
                    DrawCmd.Rect(
                        x = minOf(a.x, c.x), y = minOf(a.y, c.y),
                        width = Extent.world(abs(c.x - a.x)), height = Extent.world(abs(c.y - a.y)),
                        stroke = color, strokeWidth = b.strokeWidth
                    )
                }
            BackgroundKind.TEXT ->
                if (b.points.isEmpty() || b.text == null) null
                else DrawCmd.Text(
                    b.points[0].x, b.points[0].y, b.text!!, color,
                    size = Extent.world(b.fontSize, minPx = 4.0), family = b.fontFamily
                )
            BackgroundKind.IMAGE ->
                if (b.points.size < 2 || b.imageRef == null) null else {
                    val a = b.points[0]
                    val c = b.points[1]
                    DrawCmd.Image(
                        x = minOf(a.x, c.x), y = minOf(a.y, c.y),
                        width = Extent.world(abs(c.x - a.x)), height = Extent.world(abs(c.y - a.y)),
                        ref = b.imageRef!!, rotation = turn ?: 0.0
                    )
                }
        }
    }

    /**
     * Authored paths. A functional path's endpoints bracket its waypoints, so an endpoints-only path is
     * visible at rest rather than only while something is moving along it.
     */
    private fun pathCommand(path: ksl.app.animation.layout.PathDefinition): DrawCmd? {
        val l = layout ?: return null
        val poly = l.pathPolyline(path)
        return if (poly.size < 2) null else DrawCmd.Polyline(poly.map { it.x to it.y }, PATH_LINE)
    }

    // ── conveyors ───────────────────────────────────────────────────────────────────────────────────

    /** Belt cells along the routed geometry: occupied cells filled, empty cells outlined. */
    private fun conveyorItems(t: Double, static: Boolean): List<WorldItem> {
        val items = ArrayList<WorldItem>()
        for (name in model.conveyorNames) {
            val route = layout?.conveyors?.firstOrNull { it.conveyorName == name }
            val full = route?.let { RgbaColor.parse(it.color) } ?: BELT_FULL
            val occupied = if (static) emptySet() else model.conveyorOccupiedCellsAt(name, t)
            val maxCell = model.conveyorMaxCellOf(name)
            val side = (route?.width ?: DEFAULT_BELT_WIDTH) * 0.5
            for (cell in 0..maxCell) {
                val p = model.conveyorCellPosition(name, cell) ?: continue
                val taken = cell in occupied
                items.add(
                    WorldItem.Placed(
                        PlacedObject(
                            "conveyor/$name/$cell", ObjectKind.CONVEYOR_CELL, p.x, p.y, heading = model.conveyorCellHeading(name, cell),
                            width = side, height = 0.0,
                            color = if (taken) full else BELT_EMPTY,
                            state = if (static) null else if (taken) ObjectState.OCCUPIED else ObjectState.EMPTY,
                            parent = "conveyor/$name"
                        )
                    )
                )
            }
            if (route?.showDirection == true && maxCell >= 2) {
                val step = (maxCell / 4).coerceAtLeast(1)
                var cell = step
                while (cell < maxCell) {
                    val a = model.conveyorCellPosition(name, cell)
                    val b = model.conveyorCellPosition(name, cell + 1)
                    if (a != null && b != null) {
                        items.add(WorldItem.Flat(DrawCmd.ArrowHead(a.x, a.y, b.x - a.x, b.y - a.y, full), MemberRef(MemberKind.CONVEYOR, name)))
                    }
                    cell += step
                }
            }
        }
        // A conveyor the layout routes but the trace never defined (a layout drawn without its model) has no
        // cells to draw; its route is drawn as a belt instead, so the layout still shows where it runs.
        for (c in layout?.conveyors.orEmpty()) {
            if (c.conveyorName in model.conveyorNames) continue
            val color = RgbaColor.parse(c.color)
            for (route in conveyorRoutes(c)) {
                items.add(
                    WorldItem.Flat(
                        DrawCmd.Polyline(route.map { it.x to it.y }, color, worldWidth = Extent.world(c.width, minPx = 2.0)),
                        MemberRef(MemberKind.CONVEYOR, c.conveyorName)
                    )
                )
                if (c.showDirection) {
                    for (i in 0 until route.size - 1) {
                        val p = route[i]; val q = route[i + 1]
                        items.add(
                            WorldItem.Flat(
                                DrawCmd.ArrowHead((p.x + q.x) / 2.0, (p.y + q.y) / 2.0, q.x - p.x, q.y - p.y, color),
                                MemberRef(MemberKind.CONVEYOR, c.conveyorName)
                            )
                        )
                    }
                }
            }
        }
        return items
    }

    // ── placement markers ───────────────────────────────────────────────────────────────────────────

    /** Each segment of [c] as a polyline from its entry, through its waypoints, to its exit, where both are placed. */
    private fun conveyorRoutes(c: ksl.app.animation.layout.ConveyorLayoutElement): List<List<LayoutPoint>> {
        val l = layout ?: return emptyList()
        return c.segments.mapNotNull { seg ->
            val from = l.anchorPosition(ksl.app.animation.layout.AnchorRef.location(seg.entryLocation))
            val to = l.anchorPosition(ksl.app.animation.layout.AnchorRef.location(seg.exitLocation))
            if (from == null || to == null) null else listOf(from) + seg.waypoints + listOf(to)
        }
    }

    /** The point halfway along [route], measured along its legs. */
    private fun midpointOf(route: List<LayoutPoint>): LayoutPoint {
        val legs = route.zipWithNext { a, b -> hypot(b.x - a.x, b.y - a.y) }
        var remaining = legs.sum() / 2.0
        for ((i, leg) in legs.withIndex()) {
            if (remaining <= leg && leg > 0.0) {
                val a = route[i]; val b = route[i + 1]; val f = remaining / leg
                return LayoutPoint(a.x + f * (b.x - a.x), a.y + f * (b.y - a.y))
            }
            remaining -= leg
        }
        return route.first()
    }

    /** A network station: a filled dot, with the height, turn and asset its appearance states. */
    private fun stationItems(): List<WorldItem> =
        layout?.stations?.map {
            val look = lookOf(MemberKind.STATION, it.stationName)
            WorldItem.Placed(
                PlacedObject(
                    "station/${it.stationName}", ObjectKind.STATION, it.position.x, it.position.y, heading = turnOf(look),
                    width = 0.0, height = look?.height ?: 0.0, color = MARKER, asset = look?.asset
                )
            )
        } ?: emptyList()

    /** A spatial location: an open square, deliberately distinct from a station's filled dot. */
    private fun locationItems(): List<WorldItem> =
        layout?.locations?.mapNotNull { loc ->
            val p = loc.position ?: return@mapNotNull null // unplaced -> nothing to draw
            WorldItem.Placed(PlacedObject("location/${loc.locationName}", ObjectKind.LOCATION, p.x, p.y, width = 0.0, color = MARKER))
        } ?: emptyList()

    // ── queues ──────────────────────────────────────────────────────────────────────────────────────

    /**
     * A queue as a persistent "line with a head bar", plus its identified members growing from the head.
     * Drawing the extent even when the queue is empty keeps it visible and selectable while authoring.
     */
    private fun queueItems(t: Double, static: Boolean): List<WorldItem> {
        val l = layout ?: return emptyList()
        val items = ArrayList<WorldItem>()
        for (q in l.queues) {
            val rad = q.growthDegrees.toRadians()
            val dx = cos(rad)
            val dy = sin(rad)
            if (options.showQueueExtents) {
                val run = q.spacing * q.maxShown.coerceAtLeast(1)
                items.add(
                    WorldItem.Flat(
                        DrawCmd.Polyline(
                            listOf(q.position.x to q.position.y, (q.position.x + run * dx) to (q.position.y + run * dy)),
                            QUEUE_LINE
                        ),
                        MemberRef(MemberKind.QUEUE, q.queueName)
                    )
                )
                // The head bar sits perpendicular to the growth direction, marking the front of the line.
                val px = -dy
                val py = dx
                val half = QUEUE_HEAD_BAR / 2
                items.add(
                    WorldItem.Flat(
                        DrawCmd.Polyline(
                            listOf(
                                (q.position.x - px * half) to (q.position.y - py * half),
                                (q.position.x + px * half) to (q.position.y + py * half)
                            ),
                            QUEUE_HEAD, width = 1.5
                        ),
                        MemberRef(MemberKind.QUEUE, q.queueName)
                    )
                )
            }
            if (static) continue
            // A load aboard a vehicle is drawn on the vehicle, not in the hold queue that also records it.
            val members = model.queueMembersAt(q.queueName, t).filter { model.vehicles.vehicleCarryingAt(it, t) == null }
            val length = if (members.isNotEmpty()) members.size
                else if (model.vehicles.isVehicleHoldQueue(q.queueName)) 0 else model.queueLengthAt(q.queueName, t)
            // Those waiting face the head of the line, against the way it grows.
            val facing = atan2(-dy, -dx)
            for (i in 0 until minOf(length, q.maxShown)) {
                val cx = q.position.x + i * q.spacing * dx
                val cy = q.position.y + i * q.spacing * dy
                val id = members.getOrNull(i)
                val key = id?.let { model.entityTypeOf(it) ?: model.networkEntityTypeOf(it) }
                // A member is never wider than its slot, or a queue laid out at a small world scale draws its
                // members as one overlapping blob.
                val dot = minOf(QUEUE_DOT_SIZE, q.spacing * 0.9)
                val parent = "queue/${q.queueName}"
                items.add(
                    WorldItem.Placed(
                        if (key != null) {
                            placed(entityId(id), ObjectKind.QUEUE_MEMBER, key, cx, cy, dot, parent = parent).copy(heading = facing)
                        } else {
                            // Length known but membership not identified: an anonymous dot still shows the queue filling.
                            PlacedObject("$parent/$i", ObjectKind.QUEUE_MEMBER, cx, cy, heading = facing, width = dot, color = QUEUE_HEAD, parent = parent)
                        }
                    )
                )
            }
        }
        return items
    }

    // ── resources ───────────────────────────────────────────────────────────────────────────────────

    /**
     * A resource as one cell per unit of capacity, colored by state, with the entity occupying each busy
     * unit drawn inside it. A single-capacity resource is one cell, which is the common case.
     */
    private fun resourceItems(t: Double, static: Boolean): List<WorldItem> {
        val l = layout ?: return emptyList()
        val items = ArrayList<WorldItem>()
        for (res in l.resources) {
            val snap = if (static) null else model.resourceStateAt(res.resourceName, t)
            val capacity = (snap?.capacity ?: 1).coerceAtLeast(1)
            val busy = snap?.busyUnits ?: 0
            val state = snap?.state
            val units = if (static) emptyList() else model.resourceUnitsAt(res.resourceName, t)
            val failed = state?.contains("Fail", ignoreCase = true) == true
            val inactive = state?.contains("Inactive", ignoreCase = true) == true
            fun unitState(unitBusy: Boolean): ObjectState? = when {
                snap == null -> null
                failed -> ObjectState.FAILED
                inactive -> ObjectState.INACTIVE
                unitBusy -> ObjectState.BUSY
                else -> ObjectState.IDLE
            }
            val look = lookOf(MemberKind.RESOURCE, res.resourceName)
            val turn = turnOf(look)
            // The unit's height, turn and the asset for its state, as the appearance states them.
            fun PlacedObject.looked(): PlacedObject = if (look == null) this else copy(
                heading = turn, height = look.height ?: height,
                asset = when (this.state) {
                    ObjectState.IDLE -> look.idleAsset
                    ObjectState.BUSY -> look.busyAsset
                    ObjectState.FAILED -> look.failedAsset
                    ObjectState.INACTIVE -> look.inactiveAsset
                    else -> null
                } ?: look.asset,
            )

            if (capacity <= 1) {
                val id = "resource/${res.resourceName}/0"
                items.add(
                    WorldItem.Placed(
                        PlacedObject(
                            id, ObjectKind.RESOURCE_UNIT, res.position.x, res.position.y, width = res.size,
                            color = style.resourceColor(res, state), imageRef = style.resourceImageRef(res, state),
                            state = unitState(busy > 0), parent = "resource/${res.resourceName}"
                        ).looked()
                    )
                )
                units.firstOrNull()?.let { items.add(WorldItem.Placed(unitOccupant(it, res.position.x, res.position.y, res.size, id, t))) }
            } else {
                // Units laid out in a row centred on the element's position, along its turn.
                val x0 = -capacity * res.size / 2
                for (i in 0 until capacity) {
                    val unitBusy = !failed && !inactive && i < busy
                    val image = when {
                        failed -> res.failedImage
                        inactive -> res.inactiveImage
                        unitBusy -> res.busyImage
                        else -> res.idleImage
                    }
                    val color = when {
                        failed -> RgbaColor.parse(res.failedColor)
                        inactive -> RgbaColor.parse(res.inactiveColor)
                        unitBusy -> RgbaColor.parse(res.busyColor)
                        else -> RgbaColor.parse(res.idleColor)
                    }
                    val (ox, oy) = turned(x0 + i * res.size + res.size / 2, 0.0, turn)
                    val cx = res.position.x + ox
                    val cy = res.position.y + oy
                    val id = "resource/${res.resourceName}/$i"
                    items.add(
                        WorldItem.Placed(
                            PlacedObject(
                                id, ObjectKind.RESOURCE_UNIT, cx, cy, width = res.size, color = color,
                                imageRef = image, state = unitState(unitBusy), parent = "resource/${res.resourceName}"
                            ).looked()
                        )
                    )
                    units.getOrNull(i)?.let { items.add(WorldItem.Placed(unitOccupant(it, cx, cy, res.size, id, t))) }
                }
            }
        }
        return items
    }

    /** The entity in a busy unit, drawn as its typed glyph inside the cell. */
    private fun unitOccupant(id: Long, cx: Double, cy: Double, cell: Double, unit: String, t: Double): PlacedObject {
        val key = model.entityTypeOf(id) ?: model.networkEntityTypeOf(id) ?: DEFAULT_TYPE
        // In service it keeps the way it came in.
        return placed(entityId(id), ObjectKind.OCCUPANT, key, cx, cy, cell * 0.6, parent = unit).copy(heading = model.entityHeadingAt(id, t))
    }

    // ── entities ────────────────────────────────────────────────────────────────────────────────────

    /**
     * Entities in free space, at their interpolated positions.
     *
     * An entity already represented somewhere else is skipped so it is never drawn twice: in service it
     * appears inside its resource's unit cell, waiting it appears as one of its queue's members, and in a
     * placed storage it appears in that storage.
     */
    private fun entityItems(t: Double): List<WorldItem> {
        val items = ArrayList<WorldItem>()
        for (e in model.entitiesAt(t)) {
            // Blocked at a conveyor entry: drawn at the entry and marked, so the blockage is visible.
            val blockedLoc = model.entityBlockedLocationAt(e.id, t)
            if (blockedLoc != null) {
                val pos = layout?.stations?.firstOrNull { it.stationName == blockedLoc }?.position
                    ?: layout?.locations?.firstOrNull { it.locationName == blockedLoc }?.position
                if (pos != null) {
                    val size = style.objectSize(e.typeName)
                    items.add(
                        WorldItem.Placed(
                            placed(entityId(e.id), ObjectKind.ENTITY, e.typeName, pos.x, pos.y, size, processColorOf(e.id, t))
                                .copy(
                                    heading = model.entityHeadingAt(e.id, t), state = ObjectState.BLOCKED,
                                    marks = listOf(StateMark(ObjectState.BLOCKED, RgbaColor.RED))
                                )
                        )
                    )
                    continue
                }
            }
            if (model.entityServiceResourceAt(e.id, t) != null) continue
            if (model.entityQueueAt(e.id, t) != null) continue
            if (model.vehicles.vehicleCarryingAt(e.id, t) != null) continue // drawn on its vehicle
            val storageKey = model.entityStorageAt(e.id, t)
            if (storageKey != null && layout?.storages?.any { it.suspensionName == storageKey } == true) continue
            val p = model.entityPositionAt(e.id, t) ?: continue
            if (p.x.isNaN() || p.y.isNaN()) continue
            items.add(
                WorldItem.Placed(
                    placed(entityId(e.id), ObjectKind.ENTITY, e.typeName, p.x, p.y, style.objectSize(e.typeName), processColorOf(e.id, t))
                        .copy(heading = model.entityHeadingAt(e.id, t), moving = model.entityMovingAt(e.id, t))
                )
            )
        }
        return items
    }

    /** Tint by the entity's current process when the layout declares one, else by its type. */
    private fun processColorOf(id: Long, t: Double): RgbaColor? = style.processColor(model.entityProcessAt(id, t))

    /**
     * Station-network QObjects at their current station, or sliding along the connector while in transit.
     * Several at one station would coincide exactly, so they are stacked apart.
     */
    private fun stationContentItems(t: Double): List<WorldItem> {
        val l = layout ?: return emptyList()
        if (l.stations.isEmpty()) return emptyList()
        val items = ArrayList<WorldItem>()
        val perStation = HashMap<String, Int>()
        for (id in model.networkEntitiesAt(t)) {
            val key = model.networkEntityTypeOf(id) ?: DEFAULT_TYPE
            val stationName = model.entityStationAt(id, t)
            val pos: WorldPoint = if (stationName != null) {
                val sp = l.stations.firstOrNull { it.stationName == stationName }?.position ?: continue
                val k = perStation.getOrElse(stationName) { 0 }
                perStation[stationName] = k + 1
                // Stacked down the page from the station, or along its turn.
                val (ox, oy) = turned(0.0, k * style.objectSize(key) * 0.9, turnOf(MemberKind.STATION, stationName))
                WorldPoint(sp.x + ox, sp.y + oy)
            } else {
                model.networkEntityTransitAt(id, t) ?: continue
            }
            items.add(
                WorldItem.Placed(
                    placed(entityId(id), ObjectKind.NETWORK_ENTITY, key, pos.x, pos.y, style.objectSize(key),
                        parent = stationName?.let { "station/$it" })
                        .copy(heading = model.networkEntityHeadingAt(id, t), moving = stationName == null)
                )
            )
        }
        return items
    }

    // ── agents ──────────────────────────────────────────────────────────────────────────────────────

    /**
     * Agents at their sampled positions, colored by statechart state when the layout maps one.
     *
     * Two corrections are applied. A grid projection reports the cell corner, so agents are nudged by half
     * a cell to sit in the middle of their cell. And agents that coincide are fanned onto a small ring, so
     * a crowd at one spot reads as a crowd instead of a single glyph.
     */
    private fun agentItems(t: Double): List<WorldItem> {
        val items = ArrayList<WorldItem>()
        val gridOffset = gridDrawOffset()
        val continuous = gridOffset == 0.0 // a heading only makes sense for a continuous mover
        val drawn = ArrayList<DrawnAgent>()
        for (name in model.agentNames) {
            if (!model.agentPresentAt(name, t)) continue
            val p = model.agentPositionAt(name, t) ?: continue
            if (p.x.isNaN() || p.y.isNaN()) continue
            val key = model.agentTypeOf(name) ?: name
            val color = style.agentStateColor(model.agentStateAt(name, t)) ?: style.objectColor(key)
            val wrapped = model.torusBounds?.wrap(WorldPoint(p.x, p.y, p.z)) ?: p
            val heading = if (continuous) model.agentHeadingAt(name, t) else null
            val moving = continuous && model.agentMovingAt(name, t)
            drawn.add(DrawnAgent(name, key, color, WorldPoint(wrapped.x + gridOffset, wrapped.y + gridOffset, wrapped.z), heading, moving))
        }
        for (group in coLocatedGroups(drawn, { it.pos }, { style.objectSize(it.key) })) {
            group.forEachIndexed { j, a ->
                val size = style.objectSize(a.key)
                val (ox, oy) = fanRingOffset(j, group.size, size * 0.6)
                val look = lookOf(MemberKind.OBJECT_CLASS, a.key)
                items.add(
                    WorldItem.Placed(
                        PlacedObject(
                            "agent/${a.name}", ObjectKind.AGENT, a.pos.x + ox, a.pos.y + oy, a.pos.z, heading = a.heading, moving = a.moving,
                            width = size, height = look?.height ?: size, shape = style.objectShape(a.key), color = a.color,
                            imageRef = style.objectImageRef(a.key), asset = look?.asset
                        )
                    )
                )
            }
        }
        return items
    }

    private class DrawnAgent(
        val name: String,
        val key: String,
        val color: RgbaColor,
        val pos: WorldPoint,
        val heading: Double?,
        val moving: Boolean,
    )

    /**
     * Half a cell, used to center agents on grid cells because a grid projection reports the corner.
     * Zero unless the space is purely a single grid, so continuous and process-view layouts are unaffected.
     */
    private fun gridDrawOffset(): Double {
        val spaces = model.effectiveSpaces
        val grids = spaces.filterIsInstance<SpatialSpaceDescriptor.Grid>()
        val continuous = spaces.filterIsInstance<SpatialSpaceDescriptor.Continuous>()
        return if (grids.size == 1 && continuous.isEmpty()) grids[0].cellSize / 2.0 else 0.0
    }

    // ── movable resources ───────────────────────────────────────────────────────────────────────────

    /**
     * Movable/transport resources at their interpolated position while moving, else anchored to their home
     * base, else at their parked position. While transporting, the mover is ringed and the carried entity
     * is drawn on it, so "carrying" reads even when no busy color or image is configured.
     */
    private fun moverItems(t: Double, static: Boolean): List<WorldItem> {
        val l = layout ?: return emptyList()
        val items = ArrayList<WorldItem>()
        val drawn = ArrayList<Triple<MovableResourceLayoutElement, WorldPoint, Boolean>>()
        for (mr in l.movableResources) {
            val moving = if (static) null else model.spatialElementPositionAt(mr.name, t)
            val p = moving ?: moverAtRest(mr)?.let { WorldPoint(it.x, it.y, 0.0) } ?: continue
            if (p.x.isNaN() || p.y.isNaN()) continue
            val transporting = !static && model.moverStateAt(mr.name, t)?.mode == MoverMode.TRANSPORTING
            drawn.add(Triple(mr, p, transporting))
        }
        for (group in coLocatedGroups(drawn, { it.second }, { it.first.size })) {
            group.forEachIndexed { j, (mr, pos, transporting) ->
                val (ox, oy) = fanRingOffset(j, group.size, mr.size * MOVER_FAN_SHARE)
                val cx = pos.x + ox
                val cy = pos.y + oy
                val id = "mover/${mr.name}"
                val look = lookOf(MemberKind.MOVABLE_RESOURCE, mr.name)
                // The way it went last; until it first moves, the way its appearance turns it.
                val heading = (if (static) null else model.spatialElementHeadingAt(mr.name, t)) ?: turnOf(look)
                val color = RgbaColor.parse((if (transporting) mr.busyColor else null) ?: mr.color)
                val image = (if (transporting) mr.busyImage else mr.idleImage) ?: mr.imageRef
                val marks = ArrayList<StateMark>()
                if (transporting) marks.add(StateMark(ObjectState.CARRYING, mr.busyColor?.let { RgbaColor.parse(it) } ?: MOVER_BUSY_RING))
                val fleet = if (static) null else vehicleParts.fleetStateMark(mr.name, t)
                fleet?.let { marks.add(it) }
                items.add(
                    WorldItem.Placed(
                        PlacedObject(
                            id, ObjectKind.MOVER, cx, cy, heading = heading, moving = !static && model.spatialElementMovingAt(mr.name, t),
                            width = mr.size, height = look?.height ?: mr.size, shape = mr.shape, color = color, imageRef = image,
                            asset = look?.asset,
                            state = when {
                                static -> null
                                fleet != null -> fleet.state
                                transporting -> ObjectState.CARRYING
                                else -> ObjectState.IDLE
                            },
                            marks = marks
                        )
                    )
                )
                val aboard = if (static) emptyList() else model.vehicles.loadsAboardAt(mr.name, t)
                if (transporting && aboard.isEmpty()) {
                    val ms = model.moverStateAt(mr.name, t)
                    val key = ms?.carriedEntityId?.let { model.entityTypeOf(it) } ?: ms?.carriedEntityType ?: DEFAULT_TYPE
                    val carriedId = ms?.carriedEntityId?.let { entityId(it) } ?: "$id/carried"
                    items.add(WorldItem.Placed(placed(carriedId, ObjectKind.OCCUPANT, key, cx, cy, mr.size * 0.55, parent = id).copy(heading = heading)))
                }
                // A fleet vehicle's loads are known from boarding, whatever its mover mode says.
                if (aboard.isNotEmpty()) items.add(WorldItem.Placed(vehicleParts.loadOn(aboard, WorldPoint(cx, cy), mr.size, id).copy(heading = heading)))
            }
        }
        return items
    }

    /** A mover's at-rest position: its home base's placed position, else its parked position. */
    private fun moverAtRest(mr: MovableResourceLayoutElement): LayoutPoint? =
        mr.homeBase?.let { hb ->
            layout?.locations?.firstOrNull { it.locationName == hb }?.position
                ?: layout?.stations?.firstOrNull { it.stationName == hb }?.position
        } ?: mr.position

    // ── overlays carried by the trace ───────────────────────────────────────────────────────────────

    private fun plannedPathCommands(t: Double): List<DrawCmd> {
        if (model.agentsWithPaths.isEmpty()) return emptyList()
        val cmds = ArrayList<DrawCmd>()
        for (name in model.agentsWithPaths) {
            val pts = model.plannedPathAt(name, t) ?: continue
            if (pts.size >= 2) cmds.add(DrawCmd.Polyline(pts.map { it.x to it.y }, PLANNED_PATH, width = 2.0))
        }
        return cmds
    }

    /** A pulse expands and fades over its window, giving a brief ping where something happened. */
    private fun pulseCommands(t: Double): List<DrawCmd> {
        if (!model.hasMarkerPulses) return emptyList()
        val cmds = ArrayList<DrawCmd>()
        for (p in model.markerPulsesActiveAt(t)) {
            val base = p.colorHex?.let { RgbaColor.parse(it) } ?: PULSE_DEFAULT
            val color = base.withAlpha(((1.0 - p.progress) * 220).toInt())
            cmds.add(
                DrawCmd.Ring(p.x, p.y, Extent.px(PULSE_MIN_RADIUS + p.progress * PULSE_GROWTH), color, strokeWidth = 2.5)
            )
            if (p.label != null && p.progress < 0.6) {
                cmds.add(DrawCmd.Text(p.x, p.y, p.label!!, color))
            }
        }
        return cmds
    }

    // ── read-outs and text ──────────────────────────────────────────────────────────────────────────


    /**
     * Whether this builder's view shows the layout thing [ref]: not in a hidden layer and not inside a collapsed
     * area. A thing named by no member (null) is shown.
     */
    internal fun shows(ref: MemberRef?): Boolean = memberFilter.shows(ref)

    private val memberFilter by lazy { Shown(emptyList()) }

    /** The response displays at time [t], each with the response it shows, in the order they are drawn. */
    internal fun displays(t: Double, static: Boolean): List<ResponseDisplayCommands> {
        val l = layout ?: return emptyList()
        val parts = ArrayList<ResponseDisplayCommands>()
        for (bar in l.bars) {
            val cmds = ArrayList<DrawCmd>()
            val value = if (static) 0.0 else model.responseValueAt(bar.responseName, t) ?: 0.0
            val barScale = scaleOf(bar)
            val w = Extent.world(bar.width)
            val h = Extent.world(bar.height)
            cmds.add(DrawCmd.Rect(bar.position.x, bar.position.y, w, h, fill = RgbaColor.WHITE, stroke = RgbaColor.DARK_GRAY))
            val fraction = if (barScale > 0.0) (value / barScale).coerceIn(0.0, 1.0) else 0.0
            if (fraction > 0.0) {
                cmds.add(
                    DrawCmd.Rect(
                        bar.position.x, bar.position.y,
                        Extent.world(bar.width * fraction), h,
                        fill = RgbaColor.parse(bar.color)
                    )
                )
            }
            // The caption carries the value, not just the name. A bar alone says "about two thirds of the
            // way along" and leaves the reader to guess the scale; the desktop canvas has always spelled the
            // number out, and a bar that reads differently in the two viewers is the kind of drift this
            // renderer exists to avoid.
            // At rest there is no value to show, and a 0.0 would read as one the run produced.
            val caption = bar.label ?: bar.responseName
            cmds.add(
                DrawCmd.Text(
                    bar.position.x, bar.position.y,
                    if (static) caption else "$caption: ${formatFixed(value, 1)}",
                    RgbaColor.DARK_GRAY, size = captionSize(bar.height, BAR_CAPTION_SHARE),
                    screenOffsetY = CHART_LABEL_OFFSET
                )
            )
            parts.add(ResponseDisplayCommands(bar.responseName, MemberKind.BAR, cmds))
        }
        for (plot in l.plots) {
            parts.add(ResponseDisplayCommands(plot.responseName, MemberKind.PLOT, plotCommands(plot, t, static)))
        }
        for (h in l.histograms) {
            parts.add(ResponseDisplayCommands(h.responseName, MemberKind.HISTOGRAM, histogramCommands(h, t, static)))
        }
        for (sum in l.summaries) {
            val cmds = ArrayList<DrawCmd>()
            val stats = if (static) null else model.responseStatsAt(sum.responseName, t)
            val d = sum.decimals.coerceIn(0, 6)
            val summarySize = textOnlySize()
            cmds.add(
                DrawCmd.Text(sum.position.x, sum.position.y, sum.label ?: sum.responseName,
                    RgbaColor.BLACK, size = summarySize)
            )
            val body = if (stats == null) "—" else
                "n=${formatFixed(stats.count, 0)}  mean=${formatFixed(stats.average, d)}  " +
                    "min=${formatFixed(stats.min, d)}  max=${formatFixed(stats.max, d)}"
            // One line below the first, measured in the same units the text is sized in. A fixed pixel
            // offset was right while the text was a fixed size and wrong the moment it scaled: the two lines
            // would have collided as the view zoomed in and drifted apart as it zoomed out.
            val lineHeight = (summarySize as? Extent.World)?.value?.times(LINE_SPACING) ?: 0.0
            cmds.add(
                DrawCmd.Text(sum.position.x, sum.position.y + lineHeight, body,
                    RgbaColor.BLACK, size = summarySize)
            )
            parts.add(ResponseDisplayCommands(sum.responseName, MemberKind.SUMMARY, cmds))
        }
        for (v in l.values) {
            val value = if (static) null else model.responseValueAt(v.responseName, t)
            val shown = value?.let { formatFixed(it, v.decimals.coerceIn(0, 6)) } ?: "—"
            parts.add(
                ResponseDisplayCommands(
                    v.responseName,
                    MemberKind.VALUE,
                    listOf(DrawCmd.Text(v.position.x, v.position.y, "${v.label ?: v.responseName}: $shown",
                        RgbaColor.BLACK, size = textOnlySize()))
                )
            )
        }
        return parts
    }

    /**
     * A response plotted against time inside its framed box.
     *
     * The x-axis spans the plot's own window ending at the current time when it declares one, else the
     * samples' whole span — so a windowed plot scrolls while an unwindowed one accumulates. The y-axis
     * auto-scales to what has been observed, because a response's range is rarely known in advance.
     */
    /**
     * The value a bar's fill is measured against: the authored maximum, or — when none was authored — the
     * largest value the run produced.
     *
     * A bar's scale is the one number about it that cannot be chosen without seeing the data, and the
     * consequences of getting it wrong are silent: a bar scaled far above what a response reaches barely
     * moves, and one scaled below it sits pinned full and looks broken. The element's default of 100 is a
     * number picked against no particular response, so a bar dropped on a canvas is wrong more often than
     * not. A non-positive maximum therefore means "fit this run" rather than the "never fills" it used to,
     * which was not a state anyone wanted.
     */
    private fun scaleOf(bar: ksl.app.animation.layout.BarDisplayElement): Double =
        if (bar.maxValue > 0.0) bar.maxValue else model.responseMax(bar.responseName) ?: 0.0

    /**
     * How large a chart's caption is drawn, in **world** units taken from the chart's own height.
     *
     * Scaled with the drawing rather than fixed in pixels, so a panel holds together at any zoom: fixed text
     * beside world-sized elements grows relative to them as a window shrinks and shrinks as it grows, which
     * is what made a caption legible in one window and dominant in the next.
     *
     * Derived from the element rather than from the canvas because a caption belongs to the thing it labels.
     * Taking a share of the chart's own height keeps it proportionate to that chart whatever the model's
     * units are — and since an author sizes a chart to its layout, the apparent size comes out much the same
     * across models measured in tens of units and in hundreds.
     */
    private fun captionSize(heightWorld: Double, share: Double): Extent =
        Extent.world((heightWorld * share).coerceAtLeast(1e-6), minPx = 8.0)

    /**
     * How large a display element that is only text — a value read-out, a statistics summary — is drawn.
     *
     * A bar or a plot sizes its caption from its own height, which is the honest basis because the caption
     * belongs to that box. These elements have no box: they *are* their text, and the layout gives them a
     * position and nothing else. So the size comes from the world the view is framed on, at a share chosen to
     * land where a bar's caption lands on the same layout — which is what keeps a panel of mixed elements
     * looking like one panel. The world, not the declared sheet: a layout that leaves the sheet at its default
     * and draws a small model in it is framed on the model, and its text must fit that.
     */
    private fun textOnlySize(): Extent =
        Extent.world((worldBounds().height * TEXT_ONLY_SHARE).coerceAtLeast(1e-6), minPx = 8.0)

    private fun plotCommands(plot: PlotDisplayElement, t: Double, static: Boolean): List<DrawCmd> {
        val cmds = ArrayList<DrawCmd>()
        val w = Extent.world(plot.width)
        val h = Extent.world(plot.height)
        cmds.add(DrawCmd.Rect(plot.position.x, plot.position.y, w, h, fill = RgbaColor.WHITE, stroke = RgbaColor.DARK_GRAY))
        cmds.add(
            DrawCmd.Text(plot.position.x, plot.position.y, plot.label ?: plot.responseName,
                RgbaColor.DARK_GRAY, size = captionSize(plot.height, BOX_CAPTION_SHARE),
                screenOffsetY = CHART_LABEL_OFFSET)
        )
        if (static) return cmds
        val samples = model.responseSamplesUpTo(plot.responseName, t)
        if (samples.isEmpty()) return cmds

        val tMax = t
        val tMin = plot.windowDuration?.let { t - it } ?: samples.first().first
        val tSpan = (tMax - tMin).takeIf { it > 0.0 } ?: 1.0
        val vMax = samples.maxOf { it.second }.takeIf { it > 0.0 } ?: 1.0
        val visible = samples.filter { it.first >= tMin }
        if (visible.size < 2) return cmds

        val points = visible.map { (time, value) ->
            val fx = ((time - tMin) / tSpan).coerceIn(0.0, 1.0)
            val fy = (value / vMax).coerceIn(0.0, 1.0)
            (plot.position.x + fx * plot.width) to (plot.position.y + plot.height - fy * plot.height)
        }
        cmds.add(DrawCmd.Polyline(points, RgbaColor.parse(plot.color), width = 1.5))
        return cmds
    }

    /**
     * A histogram of a response's observed values, binned here rather than carried in the trace.
     *
     * Binning in the viewer is deliberate: the trace records every observation, so a viewer can re-bin at
     * will, and shipping pre-binned snapshots would have frozen a choice the reader should own. `discrete`
     * tallies by integer value instead, for a response that counts things.
     */
    private fun histogramCommands(h: HistogramDisplayElement, t: Double, static: Boolean): List<DrawCmd> {
        val cmds = ArrayList<DrawCmd>()
        cmds.add(
            DrawCmd.Rect(h.position.x, h.position.y, Extent.world(h.width), Extent.world(h.height),
                fill = RgbaColor.WHITE, stroke = RgbaColor.DARK_GRAY)
        )
        cmds.add(
            DrawCmd.Text(h.position.x, h.position.y, h.label ?: h.responseName,
                RgbaColor.DARK_GRAY, size = captionSize(h.height, BOX_CAPTION_SHARE),
                screenOffsetY = CHART_LABEL_OFFSET)
        )
        if (static) return cmds
        val values = model.responseSamplesUpTo(h.responseName, t).map { it.second }
        if (values.isEmpty()) return cmds

        val counts: List<Int> = if (h.discrete) {
            val tally = HashMap<Int, Int>()
            for (v in values) tally[round(v).toInt()] = (tally[round(v).toInt()] ?: 0) + 1
            tally.keys.sorted().map { tally.getValue(it) }
        } else {
            val lo = values.min()
            val hi = values.max()
            val bins = h.bins.coerceAtLeast(1)
            val span = (hi - lo).takeIf { it > 0.0 } ?: 1.0
            val c = IntArray(bins)
            for (v in values) c[(((v - lo) / span) * bins).toInt().coerceIn(0, bins - 1)]++
            c.toList()
        }
        val maxCount = (counts.maxOrNull() ?: 1).coerceAtLeast(1)
        val barWidth = h.width / counts.size
        val color = RgbaColor.parse(h.color)
        counts.forEachIndexed { i, count ->
            val barHeight = h.height * count / maxCount
            cmds.add(
                DrawCmd.Rect(
                    h.position.x + i * barWidth, h.position.y + h.height - barHeight,
                    Extent.world((barWidth * 0.9).coerceAtLeast(0.0)), Extent.world(barHeight),
                    fill = color
                )
            )
        }
        return cmds
    }

    /**
     * A flow field as a gradient heatmap: green where an agent is close to its goal, red where it is far,
     * translucent so the agents read on top.
     *
     * The teaching value is seeing the gradient the agents are descending — which is why this is drawn at
     * all rather than left as an internal detail. It is a one-time snapshot the model opted into emitting,
     * so an ordinary trace simply has none.
     *
     * A field over a voxel space is drawn as one cell per column and row, at its least distance over the
     * layers, so the layers do not stack on one footprint.
     */
    private fun flowFieldCommands(): List<DrawCmd> {
        val cmds = ArrayList<DrawCmd>()
        for (field in model.flowFieldOverlays) {
            if (field.cells.isEmpty() || field.maxDistance <= 0.0) continue
            val cells = if (field.layers <= 0) field.cells
            else field.cells.groupBy { it.col to it.row }.values.map { column -> column.minBy { it.distance } }
            for (cell in cells) {
                val f = (cell.distance / field.maxDistance).coerceIn(0.0, 1.0)
                cmds.add(
                    DrawCmd.Rect(
                        x = field.originX + cell.col * field.cellSize,
                        y = field.originY + cell.row * field.cellSize,
                        width = Extent.world(field.cellSize),
                        height = Extent.world(field.cellSize),
                        fill = gradientColor(f)
                    )
                )
            }
        }
        return cmds
    }

    /** Green (at the goal) through to red (farthest), at the overlay's fixed translucency. */
    private fun gradientColor(f: Double): RgbaColor = RgbaColor(
        (0x2c + f * (0xd6 - 0x2c)).toInt().coerceIn(0, 255),
        (0xa0 + f * (0x27 - 0xa0)).toInt().coerceIn(0, 255),
        (0x2c + f * (0x28 - 0x2c)).toInt().coerceIn(0, 255),
        FIELD_ALPHA
    )

    /**
     * Per-agent velocity (blue) and net steering force (orange) arrows, anchored at each agent's glyph.
     *
     * Length is proportional to magnitude but clamped, because an unclamped arrow on a fast agent covers
     * the model. Sampled at the capture's own rate, so this is only ever as dense as the run chose.
     */
    private fun vectorCommands(t: Double): List<DrawCmd> {
        if (model.agentsWithVectors.isEmpty()) return emptyList()
        val gridOffset = gridDrawOffset()
        val cmds = ArrayList<DrawCmd>()
        for (name in model.agentsWithVectors) {
            if (!model.agentPresentAt(name, t)) continue
            val sample = model.agentVectorAt(name, t) ?: continue
            val p = model.agentPositionAt(name, t) ?: continue
            val wrapped = model.torusBounds?.wrap(WorldPoint(p.x, p.y, p.z)) ?: p
            val cx = wrapped.x + gridOffset
            val cy = wrapped.y + gridOffset
            if (sample.vx.isFinite() && sample.vy.isFinite()) arrow(cmds, cx, cy, sample.vx, sample.vy, VELOCITY)
            if (sample.fx.isFinite() && sample.fy.isFinite()) arrow(cmds, cx, cy, sample.fx, sample.fy, FORCE)
        }
        return cmds
    }

    /** A shaft plus a head, the head in pixels so it stays legible at any zoom. */
    /**
     * The longest an overlay arrow may be drawn, as a share of the world rather than as an absolute length.
     *
     * A fixed clamp cannot work across models: eight world units is a reasonable arrow in a hundred-unit
     * flock and a third of the way across a twenty-five-metre room. In the crowd model, where forty jammed
     * pedestrians all push hard at once, that produced forty arrows longer than the crowd itself and the
     * model disappeared underneath them.
     */
    private val maxArrowWorld: Double by lazy {
        val world = worldBounds()
        (maxOf(world.width, world.height) * ARROW_SHARE_OF_WORLD).coerceAtLeast(1e-6)
    }

    private fun arrow(into: ArrayList<DrawCmd>, x: Double, y: Double, dx: Double, dy: Double, color: RgbaColor) {
        val mag = hypot(dx, dy)
        if (mag < 1e-9) return
        val len = mag.coerceAtMost(maxArrowWorld)
        val ex = x + dx / mag * len
        val ey = y + dy / mag * len
        into.add(DrawCmd.Polyline(listOf(x to y, ex to ey), color, width = 2.0))
        into.add(DrawCmd.ArrowHead(ex, ey, dx, dy, color, length = Extent.px(6.0), width = 2.0))
    }

    /**
     * A storage: the entities currently inside a named delay, arranged by the element's style.
     *
     * The footprint and label are drawn even when it is empty, so the element stays visible and selectable
     * while a layout is being authored rather than collapsing to a bare count. Past `maxShown` — or for the
     * COUNT style — it degrades to a count and a capacity gauge, because a hundred glyphs in a small box
     * conveys less than the number does.
     */
    private fun storageItems(t: Double, static: Boolean): List<WorldItem> {
        val l = layout ?: return emptyList()
        val items = ArrayList<WorldItem>()
        for (st in l.storages) {
            val members = if (static) emptyList() else model.storageMembersAt(st.suspensionName, t)
            val id = "storage/${st.suspensionName}"
            val gauge = members.isNotEmpty() && (st.style == StorageStyle.COUNT || members.size > st.maxShown)
            // Degraded view: a proportional gauge instead of a crowd of glyphs.
            val level = if (!gauge) null
                else if (st.capacity > 0) (members.size.toDouble() / st.capacity).coerceIn(0.0, 1.0) else 1.0
            val look = lookOf(MemberKind.STORAGE, st.suspensionName)
            val turn = turnOf(look)
            val midX = st.position.x + st.width / 2
            val midY = st.position.y + st.height / 2
            // A point of the unturned storage where it is once the storage is turned about its middle.
            fun at(x: Double, y: Double): Pair<Double, Double> =
                turned(x - midX, y - midY, turn).let { (ox, oy) -> (midX + ox) to (midY + oy) }
            items.add(
                WorldItem.Placed(
                    PlacedObject(
                        id, ObjectKind.STORAGE, midX, midY, heading = turn,
                        width = st.width, depth = st.height, height = look?.height ?: 0.0, color = STORAGE_FILL,
                        caption = "${st.label ?: st.suspensionName} (${members.size})", level = level, count = members.size
                    )
                )
            )
            if (members.isEmpty() || gauge) continue

            val rad = st.growthDegrees.toRadians()
            val dx = cos(rad)
            val dy = sin(rad)
            fun member(m: StorageMember, ux: Double, uy: Double) {
                val (x, y) = at(ux, uy)
                val key = model.entityTypeOf(m.entityId) ?: DEFAULT_TYPE
                items.add(
                    WorldItem.Placed(
                        if (st.byType) placed(entityId(m.entityId), ObjectKind.STORAGE_MEMBER, key, x, y, STORAGE_GLYPH, parent = id)
                            .copy(heading = model.entityHeadingAt(m.entityId, t))
                        else PlacedObject(
                            entityId(m.entityId), ObjectKind.STORAGE_MEMBER, x, y, heading = model.entityHeadingAt(m.entityId, t),
                            width = STORAGE_GLYPH, color = QUEUE_HEAD, parent = id
                        )
                    )
                )
            }
            when (st.style) {
                // Each member drifts from entry to exit as its delay elapses, so progress is visible.
                StorageStyle.PROGRESS_BELT -> {
                    items.add(
                        WorldItem.Flat(
                            DrawCmd.Polyline(
                                listOf(at(st.position.x, st.position.y),
                                    at(st.position.x + st.width * dx, st.position.y + st.width * dy)),
                                BELT_EMPTY
                            ),
                            MemberRef(MemberKind.STORAGE, st.suspensionName)
                        )
                    )
                    for (m in members) {
                        val span = m.arrivalTime - m.startTime
                        val progress = if (span > 0.0) ((t - m.startTime) / span).coerceIn(0.0, 1.0) else 0.0
                        member(m, st.position.x + progress * st.width * dx, st.position.y + progress * st.width * dy)
                    }
                }
                StorageStyle.LINE ->
                    members.forEachIndexed { i, m ->
                        member(m, st.position.x + i * st.spacing * dx, st.position.y + i * st.spacing * dy)
                    }
                // Jittered by a hash of the entity id, so a pile looks like a pile and does not shimmer
                // between frames the way a random offset would.
                StorageStyle.PILE -> {
                    // Scattered about the middle of the region, not about its corner. A storage's position is
                    // its top-left, so scattering about the position put half of every pile outside its own box.
                    val cx = st.position.x + st.width / 2
                    val cy = st.position.y + st.height / 2
                    val radius = minOf(st.width, st.height) * 0.5
                    for (m in members) {
                        val h = (m.entityId * 1103515245L + 12345L) and 0x7fffffffL
                        val angle = (h % 360).toDouble() * PI / 180.0
                        val rr = ((h / 360) % 100).toDouble() / 100.0 * radius
                        member(m, cx + rr * cos(angle), cy + rr * sin(angle))
                    }
                }
                else -> { // PACKED_REGION
                    val cell = (STORAGE_GLYPH + st.spacing * 0.4).coerceAtLeast(STORAGE_GLYPH + 1.0)
                    val cols = (st.width / cell).toInt().coerceAtLeast(1)
                    members.forEachIndexed { i, m ->
                        member(m, st.position.x + (i % cols + 0.5) * cell, st.position.y + (i / cols + 0.5) * cell)
                    }
                }
            }
        }
        return items
    }

    /** Per-element name and value labels, honoring the layout's overrides. */
    private fun labelCommands(t: Double, static: Boolean): List<DrawCmd> = labels(t, static).map { it.text }

    /**
     * The element labels at time [t], each with the element it names and whether it is the element's name or its
     * value, in the order they are drawn. [static] gives them at rest, with no replay state.
     */
    internal fun labels(t: Double, static: Boolean): List<ElementLabelText> {
        val l = layout ?: return emptyList()
        val out = ArrayList<ElementLabelText>()
        fun label(kind: ElementKind, name: String, anchor: LayoutPoint, defaultText: String?, value: String?) {
            val override = l.labels.firstOrNull { it.kind == kind && it.name == name }
            if (override?.visible != false) {
                (override?.text ?: defaultText)?.takeIf { it.isNotBlank() }?.let {
                    out.add(ElementLabelText(kind, name, false, labelText(anchor, override?.dx ?: 0.0, override?.dy ?: DEFAULT_LABEL_DY, it)))
                }
            }
            if (override?.valueVisible != false) {
                value?.takeIf { it.isNotBlank() }?.let {
                    out.add(ElementLabelText(kind, name, true, labelText(anchor, override?.valueDx ?: 0.0, override?.valueDy ?: DEFAULT_VALUE_DY, it)))
                }
            }
        }
        l.stations.forEach { label(ElementKind.STATION, it.stationName, it.position, it.label ?: it.stationName, null) }
        l.locations.forEach { loc ->
            loc.position?.let { label(ElementKind.LOCATION, loc.locationName, it, loc.label ?: loc.locationName, null) }
        }
        l.queues.forEach { q ->
            val length = if (static) 0 else {
                val members = model.queueMembersAt(q.queueName, t)
                if (members.isNotEmpty()) members.size else model.queueLengthAt(q.queueName, t)
            }
            label(ElementKind.QUEUE, q.queueName, q.position, q.queueName, "($length)")
        }
        l.resources.forEach { res ->
            val snap = if (static) null else model.resourceStateAt(res.resourceName, t)
            val value = if (res.showValue) "${snap?.busyUnits ?: 0}/${(snap?.capacity ?: 1).coerceAtLeast(1)}" else null
            label(ElementKind.RESOURCE, res.resourceName, res.position, res.resourceName, value)
        }
        l.movableResources.forEach { mr ->
            val p = (if (static) null else model.spatialElementPositionAt(mr.name, t))
                ?.let { LayoutPoint(it.x, it.y) } ?: moverAtRest(mr) ?: return@forEach
            label(ElementKind.MOVABLE_RESOURCE, mr.name, p, mr.label ?: mr.name, null)
        }
        // A conveyor's own label, at the middle of its first route.
        l.conveyors.forEach { c ->
            val text = c.label?.takeIf { it.isNotBlank() } ?: return@forEach
            val route = conveyorRoutes(c).firstOrNull() ?: return@forEach
            out.add(ElementLabelText(ElementKind.CONVEYOR, c.conveyorName, false, labelText(midpointOf(route), CONVEYOR_LABEL_DX, CONVEYOR_LABEL_DY, text)))
        }
        return out
    }

    /**
     * A label anchored at a world position but offset by screen pixels, so it keeps a constant gap from
     * its glyph at any zoom. The offset cannot be folded into the world coordinate, so it is carried as a
     * screen-space nudge that the surface applies — expressed here by placing the text at the world point
     * and letting the pixel offset ride on the extent-free coordinates.
     */
    private fun labelText(anchor: LayoutPoint, dx: Double, dy: Double, text: String): DrawCmd.Text =
        DrawCmd.Text(anchor.x, anchor.y, text, RgbaColor.DARK_GRAY, screenOffsetX = dx, screenOffsetY = dy)

    internal fun clockCommands(t: Double, static: Boolean): List<DrawCmd> {
        val l = layout ?: return emptyList()
        val shown = if (static) 0.0 else t
        return l.clocks.map { clock ->
            DrawCmd.Text(
                clock.position.x, clock.position.y,
                "${clock.label ?: "Time"}: ${formatFixed(shown, 1)}",
                RgbaColor.BLACK,
                size = Extent.world(clock.fontSize, minPx = 4.0)
            )
        }
    }

    /**
     * The legend: a swatch and a name per declared object class and agent state, in a boxed panel.
     *
     * It sits in the top-right when the viewport is known, which is where the desktop viewer puts it and
     * which keeps it clear of the clock and the value read-outs authors tend to place top-left. Without a
     * viewport it falls back to the top-left, since the right edge is then unknown.
     *
     * The panel width is estimated from the character count rather than measured, because a scene has no
     * font metrics — it does not know which surface will draw it. Slightly generous is the safe direction:
     * the text sits inside the box either way.
     */
    /**
     * The screen-space room the legend needs, or null when there is nothing to legend.
     *
     * Published so a viewer can *reserve* this column before fitting the world into its panel. Without
     * that, the legend — which is drawn last, in screen space, in the corner — lands on top of whatever
     * the layout happens to put on its right edge, and a scaffolded layout puts the servers exactly
     * there. Reserving costs a little drawing area and guarantees nothing is hidden.
     */
    fun legendFootprint(): Viewport? {
        val classes = style.objectClassNames()
        val states = style.agentStateColorEntries()
        if (classes.isEmpty() && states.isEmpty()) return null
        val labels = classes + states.map { it.first }
        val widest = labels.maxOf { it.length }
        val textWidth = (widest * LEGEND_CHAR_WIDTH).coerceAtLeast(40.0)
        return Viewport(
            widthPx = LEGEND_PAD * 2 + LEGEND_SWATCH + 6 + textWidth + LEGEND_MARGIN * 2,
            heightPx = LEGEND_PAD * 2 + labels.size * LEGEND_ROW + LEGEND_MARGIN * 2
        )
    }

    /** The layout's title, in the top-left corner of the view. */
    private fun titleCommands(): List<DrawCmd> {
        val title = layout?.title?.takeIf { it.isNotBlank() } ?: return emptyList()
        return listOf(DrawCmd.Text(TITLE_X, TITLE_Y, title, RgbaColor.DARK_GRAY, size = Extent.px(13.0), bold = true))
    }

    private fun legendCommands(viewport: Viewport?): List<DrawCmd> {
        val classes = style.objectClassNames()
        val states = style.agentStateColorEntries()
        if (classes.isEmpty() && states.isEmpty()) return emptyList()

        val labels = classes + states.map { it.first }
        val widest = labels.maxOf { it.length }
        val textWidth = (widest * LEGEND_CHAR_WIDTH).coerceAtLeast(40.0)
        val boxWidth = LEGEND_PAD * 2 + LEGEND_SWATCH + 6 + textWidth
        val boxHeight = LEGEND_PAD * 2 + labels.size * LEGEND_ROW
        val boxLeft = viewport?.let { (it.widthPx - boxWidth - LEGEND_MARGIN).coerceAtLeast(0.0) } ?: LEGEND_MARGIN

        val cmds = ArrayList<DrawCmd>()
        cmds.add(
            DrawCmd.Rect(
                boxLeft, LEGEND_TOP, Extent.px(boxWidth), Extent.px(boxHeight),
                fill = LEGEND_FILL, stroke = RgbaColor.GRAY
            )
        )
        val swatchCenter = boxLeft + LEGEND_PAD + LEGEND_SWATCH / 2
        val textLeft = boxLeft + LEGEND_PAD + LEGEND_SWATCH + 6
        var y = LEGEND_TOP + LEGEND_PAD + LEGEND_ROW / 2
        for (name in classes) {
            cmds.add(
                DrawCmd.Glyph(
                    swatchCenter, y, Extent.px(LEGEND_SWATCH),
                    style.objectShape(name), style.objectColor(name), style.objectImageRef(name)
                )
            )
            cmds.add(DrawCmd.Text(textLeft, y + 4, name, RgbaColor.BLACK))
            y += LEGEND_ROW
        }
        for ((state, color) in states) {
            cmds.add(
                DrawCmd.Rect(
                    swatchCenter - LEGEND_SWATCH / 2, y - LEGEND_SWATCH / 2,
                    Extent.px(LEGEND_SWATCH), Extent.px(LEGEND_SWATCH), fill = color
                )
            )
            cmds.add(DrawCmd.Text(textLeft, y + 4, state, RgbaColor.BLACK))
            y += LEGEND_ROW
        }
        return cmds
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────

    /**
     * An object drawn as its type's glyph, in its type's colour unless [colorOverride] is given, with the height and
     * asset the appearance of its type states.
     */
    private fun placed(
        id: String, kind: ObjectKind, typeName: String, cx: Double, cy: Double, size: Double,
        colorOverride: RgbaColor? = null, parent: String? = null
    ): PlacedObject {
        val look = lookOf(MemberKind.OBJECT_CLASS, typeName)
        return PlacedObject(
            id, kind, cx, cy, width = size, height = look?.height ?: size, shape = style.objectShape(typeName),
            color = colorOverride ?: style.objectColor(typeName), imageRef = style.objectImageRef(typeName),
            asset = look?.asset, parent = parent, objectClass = typeName
        )
    }

    private fun entityId(id: Long): String = "entity/$id"

    /** The appearance the layout states for the element of [kind] named [name], or null. */
    private fun lookOf(kind: MemberKind, name: String): ElementAppearance? = presentation.appearanceOf(MemberRef(kind, name))

    /** The turn [look] states, in radians, or null when it states none. */
    private fun turnOf(look: ElementAppearance?): Double? = look?.rotation?.takeIf { it.isFinite() }?.toRadians()

    /** The turn the appearance of the element of [kind] named [name] states, in radians, or null. */
    private fun turnOf(kind: MemberKind, name: String): Double? = turnOf(lookOf(kind, name))

    /** The offset ([dx], [dy]) turned [turn] radians, clockwise on screen; unturned when [turn] is null. */
    private fun turned(dx: Double, dy: Double, turn: Double?): Pair<Double, Double> {
        if (turn == null) return dx to dy
        val c = cos(turn)
        val s = sin(turn)
        return (dx * c - dy * s) to (dx * s + dy * c)
    }

    private fun Double.toRadians(): Double = this * PI / 180.0

    /**
     * Groups glyphs that would hide one another, so each group can be fanned onto a ring.
     *
     * A glyph joins the first group whose first member it overlaps by more than half: its centre lies within
     * the larger of the two glyphs' radii. The test is a distance in proportion to the glyphs' drawn size, so
     * it means the same in a model drawn in metres as in one drawn in pixels, and agents in neighbouring grid
     * cells, whose glyphs are smaller than a cell, stay where they are. Comparing with a group's first member
     * only, rather than with any member, keeps a dense crowd from chaining into one large group.
     */
    private fun <T> coLocatedGroups(items: List<T>, position: (T) -> WorldPoint, size: (T) -> Double): List<List<T>> {
        if (items.size < 2) return items.map { listOf(it) }
        // Groups are filed by the grid cell of their first member, with cells as large as the largest glyph, so
        // a glyph need only be compared with groups in its own cell and the eight around it.
        val cell = items.maxOf { size(it) }.takeIf { it > 0.0 } ?: return items.map { listOf(it) }
        val groups = ArrayList<MutableList<T>>()
        val byCell = HashMap<Pair<Long, Long>, MutableList<Int>>()
        for (item in items) {
            val p = position(item)
            val cx = floor(p.x / cell).toLong()
            val cy = floor(p.y / cell).toLong()
            var home = -1
            for (dx in -1L..1L) for (dy in -1L..1L) {
                for (g in byCell[(cx + dx) to (cy + dy)] ?: continue) {
                    if (home != -1 && g > home) continue
                    val first = groups[g][0]
                    val q = position(first)
                    if (hypot(p.x - q.x, p.y - q.y) < maxOf(size(item), size(first)) / 2.0) home = g
                }
            }
            if (home != -1) {
                groups[home].add(item)
            } else {
                byCell.getOrPut(cx to cy) { ArrayList() }.add(groups.size)
                groups.add(mutableListOf(item))
            }
        }
        return groups
    }

    /** Positions the [index]-th of [count] co-located items on a small ring so none is hidden behind another. */
    private fun fanRingOffset(index: Int, count: Int, radius: Double): Pair<Double, Double> {
        if (count <= 1) return 0.0 to 0.0
        val angle = 2.0 * PI * index / count
        return radius * cos(angle) to radius * sin(angle)
    }

    /** Fixed-point formatting without platform number formatting, so the JVM and the browser agree. */
    private fun formatFixed(value: Double, decimals: Int): String {
        if (value.isNaN()) return "NaN"
        if (value.isInfinite()) return if (value > 0) "Inf" else "-Inf"
        var factor = 1.0
        repeat(decimals) { factor *= 10.0 }
        val scaled = round(value * factor)
        val negative = scaled < 0
        val digits = abs(scaled).toLong().toString().padStart(decimals + 1, '0')
        val whole = digits.dropLast(decimals).ifEmpty { "0" }
        val frac = if (decimals > 0) "." + digits.takeLast(decimals) else ""
        return (if (negative) "-" else "") + whole + frac
    }

    companion object {
        /** How many heights above the floor the isometric view tries when it looks for what is under a point. */
        private const val PICK_HEIGHTS = 8

        /** The largest share of a panel's width given to the legend's column. */
        const val MAX_LEGEND_SHARE = 0.28

        private const val DEFAULT_TYPE = "QObject"

        /** How far co-located movers are fanned from their spot, as a share of their glyph size. */
        private const val MOVER_FAN_SHARE = 0.7
        private const val STATIC_TIME = 0.0

        /** The least size on screen, in pixels, at which an element keeps its label. */
        private const val MIN_LABELLED_PX = 8.0

        /** What a collapsed area counts as an entity inside it. */
        private val COUNTED = setOf(
            ObjectKind.ENTITY, ObjectKind.NETWORK_ENTITY, ObjectKind.QUEUE_MEMBER, ObjectKind.STORAGE_MEMBER,
            ObjectKind.OCCUPANT, ObjectKind.LOAD, ObjectKind.AGENT,
        )
        private val AREA_FILL = RgbaColor(236, 239, 244)
        private val AREA_EDGE = RgbaColor(120, 130, 145)
        private const val DEFAULT_BELT_WIDTH = 8.0
        private const val QUEUE_DOT_SIZE = 8.0
        private const val STORAGE_GLYPH = 10.0

        /** One line of text, in pixels — a second line must sit a fixed gap below the first at any zoom. */

        /** Arrow length is proportional to magnitude but clamped, or a fast agent's arrow covers the model. */
        /** An arrow at full stretch spans this share of the world's larger side. */
        private const val ARROW_SHARE_OF_WORLD = 0.06

        /** The heatmap's fixed translucency, so agents stay readable on top of it. */
        private const val FIELD_ALPHA = 0x44

        /** Blocked cells: dark and semi-opaque, so the grid beneath still reads and agents draw on top. */
        private val OBSTACLE = RgbaColor(0x44, 0x44, 0x44, 0x99)

        /**
         * How far a chart's caption sits above its box, in **screen pixels**.
         *
         * Pixels because the caption is drawn at a fixed size: an offset in world units holds it a constant
         * distance in the model's own scale, which is a few pixels on a layout measured in hundreds of units
         * and forty on one measured in tens. A bar's label used to be offset by three world units and floated
         * clear of its bar on every agent model, landing on whatever was above it. The desktop canvas offsets
         * by two pixels from the drawn rectangle, and this is the same thing said in the scene's vocabulary.
         * The plot and histogram captions were always offset this way; the bar was the one that was not.
         */
        private const val CHART_LABEL_OFFSET = -3.0

        /** A conveyor's label sits this many pixels right of and above the middle of its route. */
        private const val CONVEYOR_LABEL_DX = 4.0
        private const val CONVEYOR_LABEL_DY = -4.0

        /** The title's baseline, in pixels from the top-left corner. */
        private const val TITLE_X = 10.0
        private const val TITLE_Y = 18.0

        /** A bar is a thin strip, so its caption is a large share of its height. */
        private const val BAR_CAPTION_SHARE = 0.5

        /** A plot or histogram is a tall box; the same share would give it a headline. */
        private const val BOX_CAPTION_SHARE = 0.12

        /**
         * A text-only element's size, as a share of the declared canvas height. Chosen to match where a
         * bar's caption lands: an author sizes a bar to its layout, so half of a typical bar's height is
         * about this much of the canvas.
         */
        private const val TEXT_ONLY_SHARE = 0.021

        /** Baseline-to-baseline spacing, as a multiple of the text size. */
        private const val LINE_SPACING = 1.25

        /** Costly ground: amber, so it is not mistaken for a wall or for the flow field's green-to-red. */
        private val TERRAIN = RgbaColor(0xd9, 0x8c, 0x1f)
        private const val TERRAIN_MIN_ALPHA = 36.0
        private const val TERRAIN_MAX_ALPHA = 130.0
        private const val QUEUE_HEAD_BAR = 12.0
        private const val DEFAULT_LABEL_DY = -12.0

        /** An element label's glyph width, ascent and descent in pixels, for keeping labels inside the view. */
        private const val LABEL_CHAR_WIDTH = 7.0
        private const val LABEL_ASCENT = 11.0
        private const val LABEL_DESCENT = 3.0

        /** Rounds of fitting the world around the labels; each shrinks the scale less than the one before. */
        private const val LABEL_FIT_ROUNDS = 6

        /** The most the world grows for its labels on any side, as a multiple of its own size. */
        private const val LABEL_GROWTH_CAP = 2.0

        /** Pixels added to each measured overrun, so the rounds settle sooner. */
        private const val LABEL_FIT_SLACK = 4.0
        private const val DEFAULT_VALUE_DY = 14.0
        private const val PULSE_MIN_RADIUS = 6.0
        private const val PULSE_GROWTH = 22.0
        private const val LEGEND_MARGIN = 8.0
        private const val LEGEND_TOP = 8.0
        private const val LEGEND_ROW = 18.0
        private const val LEGEND_SWATCH = 12.0
        private const val LEGEND_PAD = 6.0

        /** Approximate advance width per character at the default label size, for sizing the panel. */
        private const val LEGEND_CHAR_WIDTH = 7.0

        /** Content occupying less than this share of the declared canvas is framed on its own. */
        private const val CANVAS_SHARE = 0.2

        private val DEFAULT_WORLD = BoundingBox(0.0, 0.0, 1000.0, 700.0)

        private val MARKER_RADIUS = Extent.px(4.0)
        private val LOCATION_SIDE = Extent.px(10.0)

        private val MARKER = RgbaColor(0x55, 0x55, 0x55)
        private val QUEUE_LINE = RgbaColor(0x88, 0x88, 0x88)
        private val QUEUE_HEAD = RgbaColor(0x33, 0x66, 0xcc)
        private val PATH_LINE = RgbaColor(0xb0, 0xb0, 0xb0)
        private val GRID_LINE = RgbaColor(0xee, 0xee, 0xee)
        private val NETWORK_LINE = RgbaColor(0xcc, 0xcc, 0xcc)
        private val SPACE_FILL = RgbaColor(0x42, 0x85, 0xf4, 0x14)
        private val SPACE_BORDER = RgbaColor(0xaa, 0xaa, 0xaa)
        private val BELT_EMPTY = RgbaColor(0xdd, 0xdd, 0xdd)
        private val BELT_FULL = RgbaColor(0x88, 0x88, 0x88)
        private val MOVER_BUSY_RING = RgbaColor(0xd6, 0x27, 0x28)
        private val PLANNED_PATH = RgbaColor(0x15, 0x6e, 0xc8, 0x99)
        private val PULSE_DEFAULT = RgbaColor(0xff, 0x7f, 0x0e)
        private val STORAGE_FILL = RgbaColor(0x42, 0x85, 0xf4, 0x12)
        private val STORAGE_BORDER = RgbaColor(0xbb, 0xbb, 0xbb)
        private val VELOCITY = RgbaColor(0x15, 0x6e, 0xc8)
        private val FORCE = RgbaColor(0xff, 0x7f, 0x0e)
        private val LEGEND_FILL = RgbaColor(255, 255, 255, 220)
    }
}
