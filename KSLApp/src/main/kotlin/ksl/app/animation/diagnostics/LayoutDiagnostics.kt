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
 *     along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package ksl.app.animation.diagnostics

import ksl.app.animation.layout.AnchorKind
import ksl.app.animation.layout.AnchorRef
import ksl.app.animation.layout.AnimationLayout
import ksl.animation.ElementKind
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.geom.ViewTransform
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.layout.LayoutView
import ksl.app.animation.layout.MemberKind
import ksl.app.animation.layout.MemberRef
import ksl.app.animation.layout.ViewCorner
import ksl.app.animation.layout.ViewProjection
import ksl.app.animation.layout.memberRefOf
import ksl.app.animation.layout.areaOf
import ksl.app.animation.layout.memberRefs
import ksl.app.animation.layout.pointsOf
import ksl.app.animation.layout.regionOf
import ksl.app.animation.replay.ReplayModel
import ksl.app.animation.replay.TraceFacts
import ksl.app.animation.scene.DrawCmd
import ksl.app.animation.scene.Extent
import ksl.app.animation.scene.IsoProjection
import ksl.app.animation.scene.ObjectKind
import ksl.app.animation.scene.PlacedObject
import ksl.app.animation.scene.SceneBuilder
import ksl.app.animation.scene.SceneOptions
import ksl.app.animation.scene.TextAnchor
import ksl.app.animation.style.RgbaColor
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** How much a finding matters: a [WARNING] misleads or hides something; [ADVICE] would read better changed. */
enum class FindingSeverity { WARNING, ADVICE }

/**
 * What the diagnostics check: the defects that make an animation hard to read, each one something a person
 * polishing a layout looks for. A defect the layout generator already avoids is still checked, since a layout
 * edited by hand can bring it back.
 *
 * @property id the check's name in reports and tool replies
 * @property title what the check looks for, in a phrase
 */
enum class LayoutCheck(val id: String, val title: String) {
    /** The first resource the work reaches is drawn to the right of the last. */
    FLOW_DIRECTION("flow-direction", "the process reads right to left"),

    /** A queue grows toward or across its own resource instead of away from it. */
    QUEUE_DIRECTION("queue-direction", "a queue grows toward its resource"),

    /**
     * A queue's head is inside a resource's block, so its first members are hidden; or, at the longest it gets, its
     * line runs under another resource's block.
     */
    QUEUE_UNDER_RESOURCE("queue-under-resource", "a queue is drawn under a resource"),

    /** A place where movers stand is inside a resource's block, so a mover hides what the resource holds. */
    MOVER_ON_RESOURCE("mover-on-resource", "movers park on a resource"),

    /** Two resources or storages are drawn over one another. */
    ELEMENTS_OVERLAP("elements-overlap", "elements drawn over one another"),

    /** A display or the clock covers a resource, queue, storage or place. */
    DISPLAY_OVER_ELEMENTS("display-over-elements", "a display covers part of the system"),

    /** Two labels are drawn over one another. */
    LABEL_OVERLAP("label-overlap", "labels drawn over one another"),

    /** A label is drawn over a resource's or a storage's block that is not its own element's. */
    LABEL_OVER_BLOCK("label-over-block", "a label drawn over a block"),

    /** Something has a colour a state already uses, so it disappears or reads as a state. */
    STATE_COLOR("state-color", "a colour that means a state"),

    /** The largest block is a speck beside the arrangement it sits in. */
    TOO_SMALL("too-small", "elements too small for the arrangement"),

    /** A queue gets longer than it is drawn, so some members are never shown. */
    QUEUE_TOO_SHORT("queue-too-short", "a queue drawn shorter than it gets"),

    /** A queue's drawn length is far beyond any length it reaches. */
    QUEUE_TOO_LONG("queue-too-long", "a queue drawn far longer than it gets"),

    /** Entities travel between two placed places with nothing drawn between them. */
    MISSING_ROUTE("missing-route", "a route travelled but not drawn"),

    /** Something an area holds lies outside the area's drawn boundary. */
    OUTSIDE_ITS_AREA("outside-its-area", "an area's member drawn outside it"),

    /** Something lies inside an area's region but is not in the area, so it vanishes when the area is collapsed. */
    INSIDE_ANOTHER_AREA("inside-another-area", "a thing inside an area it is not in"),

    /** In the isometric view, something stands behind a resource's raised block and cannot be seen. */
    HIDDEN_BEHIND("hidden-behind", "something hidden behind a block in the isometric view"),
}

/**
 * One defect found in a layout.
 *
 * @property check what was found
 * @property severity how much it matters
 * @property kind the kind of element concerned, in the words the layout tools use (queue, resource, storage,
 *   location, station, mover, transporter, entity type, response, clock, route), or "label" for a label drawn
 *   over another label or over a block, or "layout" for the arrangement as a whole
 * @property name the element's name; for a label, which label it is ("name of queue Q")
 * @property other the second element, for a defect between two (an overlap), else null
 * @property message what is wrong, in a sentence
 * @property time when it was first seen in the run, or null when it shows at rest
 * @property fix the change that removes it, or null when none can be worked out and a person has to decide
 */
data class LayoutFinding(
    val check: LayoutCheck,
    val severity: FindingSeverity,
    val kind: String,
    val name: String,
    val other: String?,
    val message: String,
    val time: Double?,
    val fix: LayoutFix?,
) {
    /** Identifies the defect across checks of different versions of a layout. */
    val key: String get() = "${check.id}|$kind|$name|${other ?: ""}"
}

/**
 * A layout after Tidy: the [layout], the findings whose fixes were made ([applied]), and what is left
 * ([remaining]): the findings with no fix, and those whose fix was not made because it would have left the
 * layout with a defect it did not have.
 */
data class TidyOutcome(val layout: AnimationLayout, val applied: List<LayoutFinding>, val remaining: List<LayoutFinding>)

/**
 * Checks an animation layout against the run it draws, and tidies it.
 *
 * The checks look at the scene as the animation draws it: the placed objects, the labels and the displays,
 * at rest and at several moments of the run: evenly spread, and when the longest queues peak. Some need the
 * run to say anything (how long a queue gets, which way the work flows); without a run they find nothing.
 * Overlaps are judged on screen, in a view of [VIEW_WIDTH] by [VIEW_HEIGHT] pixels framed as a viewer frames
 * the layout, since text keeps its size in pixels while the world scales.
 *
 * Tidy makes the fixes one at a time and keeps a fix only when its defect is gone afterwards and nothing that
 * passed before fails, so it never makes a layout worse by the checks' own measure.
 */
object LayoutDiagnostics {

    /** The size, in pixels, of the view overlaps are judged in. */
    const val VIEW_WIDTH: Double = 1200.0
    const val VIEW_HEIGHT: Double = 800.0

    /** How many moments of the run are looked at, evenly spread, besides the queue peaks. */
    private const val SPREAD_FRAMES = 8
    private const val PEAK_FRAMES = 4

    /** The smallest overlap, in pixels each way, that counts: less is a touch, not a collision. */
    private const val OVERLAP_PX = 2.0

    /** How much of a label's box a block must cover for the label to be drawn over the block. */
    private const val LABEL_ON_BLOCK_SHARE = 0.25

    /** How close two colours are before one reads as the other (the weighted RGB distance). */
    private const val COLOR_CLOSE = 90.0

    /** A queue drawn longer than this many times its peak, plus [LONG_QUEUE_SLACK], is drawn too long. */
    private const val LONG_QUEUE_FACTOR = 2
    private const val LONG_QUEUE_SLACK = 2

    /** The widest block should be at least this share of the arrangement's width; narrower, it reads as a dot. */
    private const val SMALLEST_SHARE = 1.0 / 25.0

    /** A queue's direction is wrong when it grows less than this much away from its resource (a cosine). */
    private const val AWAY_COSINE = 0.5

    /** Colours that mean nothing about state, tried in turn when something needs a new one. */
    private val SPARE_COLORS = listOf("#1f77b4", "#9467bd", "#8c564b", "#e377c2", "#17becf", "#3969ac", "#7f3c8d", "#bcbd22")

    private val BLOCKED = RgbaColor.parse("#d62728")
    private val HALTED = RgbaColor.parse("#7f7f7f")
    private val CHARGING = RgbaColor.parse("#ff7f0e")

    /**
     * The defects in [source]'s layout, judged against its run; none when it has no layout. With [view], the name of
     * one of the layout's views, the layout is judged as that view shows it: framed as it frames, over its part of
     * the run, without the elements, labels and read-outs its hidden layers and collapsed areas leave out of the
     * picture.
     *
     * The layout is judged in the view's projection, or in [projection] when that is given, plan when neither says.
     * Judged isometric, it is also checked for things hidden behind a resource's raised block, which only that view
     * draws.
     *
     * @throws IllegalArgumentException when the layout has no view named [view]
     */
    fun check(source: AnimationSource, view: String? = null, projection: ViewProjection? = null): List<LayoutFinding> {
        val layout = source.layout ?: return emptyList()
        val shown = view?.let { requireNotNull(source.presentation.view(it)) { "the layout has no view named '$it'" } }
        val judged = projection ?: shown?.projection ?: ViewProjection.PLAN
        return Checker(layout, ReplayModel.build(source), TraceFacts.of(source.events.asSequence()), source.presentation, shown, judged)
            .findings()
    }

    /** [source]'s layout with the fixes made that leave it better; see [TidyOutcome]. */
    fun tidy(source: AnimationSource): TidyOutcome {
        val start = source.layout ?: return TidyOutcome(ksl.app.animation.layout.AnimationLayout(), emptyList(), emptyList())
        val facts = TraceFacts.of(source.events.asSequence())
        fun findingsOf(layout: AnimationLayout): List<LayoutFinding> =
            Checker(
                layout, ReplayModel.build(AnimationSource(layout, source.header, source.events, source.assetBase, source.presentation)),
                facts, source.presentation
            ).findings()

        var layout = start
        var findings = findingsOf(layout)
        val applied = ArrayList<LayoutFinding>()
        // Each fix is worked out as the layout now stands. One that is not made is tried again after another is,
        // since that may be what was in its way; it stops when none of the fixes left can be made. Every made fix
        // removes a finding and adds none, so this ends.
        val declined = HashSet<String>()
        while (true) {
            val finding = findings.firstOrNull { it.fix != null && it.key !in declined } ?: break
            val candidate = finding.fix!!.applyTo(layout)
            val after = findingsOf(candidate)
            val before = findings.map { it.key }.toSet()
            if (after.none { it.key == finding.key } && after.all { it.key in before }) {
                layout = candidate
                findings = after
                applied.add(finding)
                declined.clear()
            } else declined.add(finding.key)
        }
        return TidyOutcome(layout, applied, findings)
    }

    /** One check of one layout against one run. */
    private class Checker(
        val layout: AnimationLayout, val replay: ReplayModel, val facts: TraceFacts,
        val presentation: LayoutPresentation = LayoutPresentation(),
        val shown: LayoutView? = null,
        val projection: ViewProjection = ViewProjection.PLAN,
    ) {
        // Without a view, the whole layout: every layer, every area expanded.
        // The plan checks measure the layout as plan view frames it, whatever the view's projection.
        val builder = SceneBuilder(
            replay, SceneOptions(showLegend = false, projection = ViewProjection.PLAN), presentation = presentation, view = shown ?: LayoutView("")
        )
        val view: ViewTransform = builder.homeView(VIEW_WIDTH, VIEW_HEIGHT)
        val out = ArrayList<LayoutFinding>()

        /** The isometric view from the corner the shown view is seen from. */
        val iso = IsoProjection(shown?.seenFrom ?: ViewCorner.SOUTH_EAST)

        /** The moments looked at: at rest (null), then the run's. */
        val times: List<Double?> = buildList {
            add(null)
            if (facts.lastActivity != null) {
                val span = builder.viewTimeRange()
                val run = ArrayList<Double>()
                for (i in 0 until SPREAD_FRAMES) run.add(span.start + (span.endInclusive - span.start) * i / (SPREAD_FRAMES - 1))
                facts.queues.take(PEAK_FRAMES).forEach { if (it.peakTime in span) run.add(it.peakTime) }
                addAll(run.distinct().sorted())
            }
        }

        val frames: List<Pair<Double?, List<PlacedObject>>> =
            times.map { t -> t to builder.placedObjects(t ?: replay.timeRange.start, static = t == null) }

        /** Each placed resource's block at its widest: one cell per unit at the most units it had. */
        val resourceBlocks: Map<String, Box> = run {
            val cells = HashMap<String, List<PlacedObject>>()
            for ((_, objects) in frames) {
                objects.filter { it.kind == ObjectKind.RESOURCE_UNIT }.groupBy { it.parent!!.removePrefix("resource/") }
                    .forEach { (name, units) -> if (units.size > (cells[name]?.size ?: 0)) cells[name] = units }
            }
            cells.mapValues { (_, units) -> units.map { it.worldBox() }.reduce(Box::union) }
        }

        val storageBlocks: Map<String, Box> =
            frames.first().second.filter { it.kind == ObjectKind.STORAGE }
                .associate { it.id.removePrefix("storage/") to it.worldBox() }

        val queueOfResource: Map<String, String> =
            facts.resources.mapNotNull { r -> r.queue?.let { r.name to it } }.toMap()

        fun findings(): List<LayoutFinding> {
            flowDirection()
            queueDirection()
            queueUnderResource()
            moverOnResource()
            elementsOverlap()
            displayOverElements()
            labelOverlap()
            labelOverBlock()
            stateColors()
            tooSmall()
            queueLengths()
            missingRoutes()
            areaMembers()
            if (projection == ViewProjection.ISOMETRIC) hiddenBehind()
            return out.distinctBy { it.key }
        }

        // ── the isometric view ──────────────────────────────────────────────────────────────────────────

        /**
         * A thing standing, or lying on the floor, behind a nearer resource's raised block, so that the block covers
         * nearly all of it in the isometric view. What a resource holds stands on its block and is not judged; nor
         * are a resource's own units, which stand side by side.
         */
        fun hiddenBehind() {
            for ((t, objects) in frames) {
                val blocks = objects.filter { it.kind == ObjectKind.RESOURCE_UNIT }.map { it to blockOutline(it, iso) }
                if (blocks.isEmpty()) continue
                for (o in objects) {
                    if (o.kind !in JUDGED_BEHIND) continue
                    val (kind, name) = ownerWords(o)
                    val depth = iso.depth(o.x, o.y)
                    val (u, v) = iso.project(o.x, o.y, o.z)
                    val half = o.width / 2
                    val standing = o.kind != ObjectKind.STATION && o.kind != ObjectKind.LOCATION
                    // The glyph as drawn: standing on its point, or lying flat about it.
                    val top = if (standing) v - o.width else v - half
                    val samples = (0 until SAMPLES).flatMap { i -> (0 until SAMPLES).map { j ->
                        (u - half + o.width * (i + 0.5) / SAMPLES) to (top + o.width * (j + 0.5) / SAMPLES)
                    } }
                    for ((unit, outline) in blocks) {
                        if (iso.depth(unit.x, unit.y) <= depth + 1e-9) continue
                        val covered = samples.count { (x, y) -> inside(outline, x, y) }
                        if (covered < HIDDEN_SHARE * samples.size) continue
                        val resource = unit.parent!!.removePrefix("resource/")
                        add(
                            LayoutCheck.HIDDEN_BEHIND, FindingSeverity.WARNING, kind, name,
                            "In the isometric view, $kind '$name' is hidden behind resource $resource's block, which " +
                                "stands nearer the viewer; move one of them, or lower the block's height.",
                            other = resource, time = t
                        )
                        break
                    }
                }
            }
        }

        /** The words for what [o] shows: its queue, storage, station, location, mover or transporter, or its entity type. */
        fun ownerWords(o: PlacedObject): Pair<String, String> {
            val key = o.parent ?: o.id
            val kind = key.substringBefore('/')
            val name = key.substringAfter('/').substringBefore('/')
            return when (kind) {
                "queue", "storage", "station", "location", "transporter" -> kind to name
                "mover" -> "mover" to name
                else -> "entity type" to (o.objectClass ?: key)
            }
        }

        // ── areas ───────────────────────────────────────────────────────────────────────────────────────

        /**
         * A member of an area drawn outside the area's boundary, and a thing that lies wholly inside an area's region
         * without being in it (or in an area it holds), which would vanish with the area's contents when collapsed.
         */
        fun areaMembers() {
            if (presentation.areas.isEmpty()) return
            for (area in presentation.areas) {
                val boundary = area.boundary ?: continue
                for (m in area.members) {
                    if (layout.pointsOf(m, presentation).any { !boundary.contains(it.x, it.y) }) {
                        add(LayoutCheck.OUTSIDE_ITS_AREA, FindingSeverity.WARNING, kindWord(m.kind), m.name,
                            "${kindWord(m.kind)} '${m.name}' is in area '${area.name}' but drawn outside its boundary.")
                    }
                }
            }
            val things = layout.memberRefs()
            for (area in presentation.areas) {
                val region = presentation.regionOf(area.name, layout) ?: continue
                val within = HashSet<String>()
                fun collect(name: String) { if (within.add(name)) presentation.subAreas(name).forEach { collect(it.name) } }
                collect(area.name)
                for (m in things) {
                    val home = presentation.areaOf(m)?.name
                    // What the area or an area inside it holds is where it belongs. What an area around it holds
                    // is not: it vanishes with this area's contents all the same.
                    if (home != null && home in within) continue
                    val points = layout.pointsOf(m, presentation)
                    if (points.isNotEmpty() && points.all { region.contains(it.x, it.y) }) {
                        add(LayoutCheck.INSIDE_ANOTHER_AREA, FindingSeverity.ADVICE, kindWord(m.kind), m.name,
                            "${kindWord(m.kind)} '${m.name}' lies inside area '${area.name}' but is not in it, so it " +
                                "vanishes when the area is collapsed; add it to the area or move it out.", other = area.name)
                    }
                }
            }
        }

        fun kindWord(kind: MemberKind): String = when (kind) {
            MemberKind.QUEUE -> "queue"
            MemberKind.RESOURCE -> "resource"
            MemberKind.STATION -> "station"
            MemberKind.LOCATION -> "location"
            MemberKind.STORAGE -> "storage"
            MemberKind.CONVEYOR -> "conveyor"
            MemberKind.MOVABLE_RESOURCE -> "mover"
            MemberKind.GUIDED_PATH -> "guide path"
            MemberKind.GUIDED_TRANSPORTER -> "transporter"
            MemberKind.OBJECT_CLASS -> "entity type"
            MemberKind.PATH -> "route"
            MemberKind.SPACE -> "space"
            MemberKind.BACKGROUND -> "background"
            MemberKind.CLOCK -> "clock"
            MemberKind.BAR, MemberKind.PLOT, MemberKind.VALUE, MemberKind.SUMMARY, MemberKind.HISTOGRAM -> "response"
        }

        fun add(
            check: LayoutCheck, severity: FindingSeverity, kind: String, name: String, message: String,
            fix: LayoutFix? = null, other: String? = null, time: Double? = null
        ) {
            out.add(LayoutFinding(check, severity, kind, name, other, message, time, fix))
        }

        // ── the process's direction ─────────────────────────────────────────────────────────────────────

        fun flowDirection() {
            val ranked = facts.resources.mapNotNull { r ->
                val rank = r.flowRank ?: return@mapNotNull null
                val p = layout.resources.firstOrNull { it.resourceName == r.name }?.position ?: return@mapNotNull null
                Triple(r.name, rank, p)
            }
            val first = ranked.minByOrNull { it.second } ?: return
            val last = ranked.maxByOrNull { it.second } ?: return
            if (first.second == last.second) return
            if (first.third.x > last.third.x) {
                add(
                    LayoutCheck.FLOW_DIRECTION, FindingSeverity.WARNING, "resource", first.first,
                    "The work reaches ${first.first} first and ${last.first} last, but ${first.first} is drawn to the " +
                        "right of ${last.first}, so the process reads right to left.",
                    other = last.first
                )
            }
        }

        // ── queues and their resources ──────────────────────────────────────────────────────────────────

        fun queueDirection() {
            for ((resource, queue) in queueOfResource) {
                val q = layout.queues.firstOrNull { it.queueName == queue } ?: continue
                val block = resourceBlocks[resource] ?: continue
                val dx = q.position.x - block.cx
                val dy = q.position.y - block.cy
                val d = hypot(dx, dy)
                if (d < 1e-9 || block.contains(q.position.x, q.position.y)) continue // under the resource: checked below
                val g = q.growthDegrees.toRadians()
                val cosine = (cos(g) * dx + sin(g) * dy) / d
                if (cosine >= AWAY_COSINE) continue
                val away = roundTo45(Math.toDegrees(atan2(dy, dx)))
                add(
                    LayoutCheck.QUEUE_DIRECTION, FindingSeverity.WARNING, "queue", queue,
                    "Queue $queue grows toward or across its resource $resource instead of away from it, so its line " +
                        "runs into the resource or reads against the flow.",
                    LayoutFix.Queue(queue, away, q.spacing, q.maxShown), other = resource
                )
            }
        }

        fun queueUnderResource() {
            for (q in layout.queues) {
                for ((resource, block) in resourceBlocks) {
                    if (!block.contains(q.position.x, q.position.y)) continue
                    val g = q.growthDegrees.toRadians()
                    val margin = q.spacing / 2
                    val s = exitDistance(q.position.x, q.position.y, cos(g), sin(g), block.grown(margin))
                    add(
                        LayoutCheck.QUEUE_UNDER_RESOURCE, FindingSeverity.WARNING, "queue", q.queueName,
                        "Queue ${q.queueName} starts inside resource $resource's block, so its first members are " +
                            "drawn under the resource.",
                        LayoutFix.moveBy(layout, ElementKind.QUEUE, q.queueName, cos(g) * s, sin(g) * s),
                        other = resource
                    )
                }
                if (resourceBlocks.values.any { it.contains(q.position.x, q.position.y) }) continue // its head: above
                // The members it draws at the longest it gets must stay clear of every block on their line, not
                // just the first; how long it gets needs the run.
                if (facts.lastActivity == null) continue
                val peak = facts.queues.firstOrNull { it.name == q.queueName }?.peak ?: continue
                val drawn = minOf(peak, q.maxShown)
                val g = q.growthDegrees.toRadians()
                for ((resource, block) in resourceBlocks) {
                    // Across its own machine is the queue growing the wrong way, which queue-direction reports.
                    if (queueOfResource[resource] == q.queueName) continue
                    val first = (1 until drawn).firstOrNull { i ->
                        block.contains(q.position.x + cos(g) * q.spacing * i, q.position.y + sin(g) * q.spacing * i)
                    } ?: continue
                    add(
                        LayoutCheck.QUEUE_UNDER_RESOURCE, FindingSeverity.WARNING, "queue", q.queueName,
                        "Queue ${q.queueName} gets $drawn long, and from its member ${first + 1} on its line runs " +
                            "under resource $resource's block, so those members are drawn under the resource; turn " +
                            "the queue, close its spacing or move one of them.",
                        other = resource
                    )
                }
            }
        }

        // ── movers ──────────────────────────────────────────────────────────────────────────────────────

        fun moverOnResource() {
            if (layout.movableResources.isEmpty()) return
            val moverHalf = layout.movableResources.maxOf { it.size } / 2
            val spots = ArrayList<Pair<String, LayoutPoint>>()
            layout.locations.forEach { loc -> loc.position?.let { spots.add("location ${loc.locationName}" to it) } }
            frames.first().second.filter { it.kind == ObjectKind.MOVER }
                .forEach { spots.add("mover ${it.id.removePrefix("mover/")} at rest" to LayoutPoint(it.x, it.y)) }
            for ((resource, block) in resourceBlocks) {
                val spot = spots.firstOrNull { block.contains(it.second.x, it.second.y) } ?: continue
                val p = spot.second
                var ux = block.cx - p.x
                var uy = block.cy - p.y
                val len = hypot(ux, uy)
                if (len < 1e-9) { ux = 0.0; uy = -1.0 } else { ux /= len; uy /= len }
                val s = exitDistance(p.x, p.y, -ux, -uy, block.grown(moverHalf + MOVER_GAP))
                val moves = listOfNotNull(
                    LayoutFix.moveBy(layout, ElementKind.RESOURCE, resource, ux * s, uy * s),
                    queueOfResource[resource]?.let { LayoutFix.moveBy(layout, ElementKind.QUEUE, it, ux * s, uy * s) }
                )
                add(
                    LayoutCheck.MOVER_ON_RESOURCE, FindingSeverity.WARNING, "resource", resource,
                    "The ${spot.first} is inside resource $resource's block, so a mover standing there hides the " +
                        "resource and what it holds.",
                    if (moves.size == 1) moves.single() else LayoutFix.Together(moves)
                )
            }
        }

        // ── overlaps ────────────────────────────────────────────────────────────────────────────────────

        fun elementsOverlap() {
            val blocks = resourceBlocks.map { ("resource" to it.key) to it.value } + storageBlocks.map { ("storage" to it.key) to it.value }
            for (i in blocks.indices) for (j in i + 1 until blocks.size) {
                val (a, boxA) = blocks[i]
                val (b, boxB) = blocks[j]
                if (!screen(boxA).overlaps(screen(boxB), OVERLAP_PX)) continue
                add(
                    LayoutCheck.ELEMENTS_OVERLAP, FindingSeverity.WARNING, a.first, a.second,
                    "${a.first.cap()} ${a.second} and ${b.first} ${b.second} are drawn over one another.",
                    other = "${b.first} ${b.second}"
                )
            }
        }

        /** What a display must not cover: blocks, queue lines and places, as screen boxes, with what each is. */
        val systemBoxes: List<Pair<String, Box>> by lazy {
            buildList {
                resourceBlocks.forEach { (n, b) -> add("resource $n" to screen(b)) }
                storageBlocks.forEach { (n, b) -> add("storage $n" to screen(b)) }
                for (q in layout.queues) {
                    val g = q.growthDegrees.toRadians()
                    val run = q.spacing * q.maxShown.coerceAtLeast(1)
                    val a = view.toScreen(q.position.x, q.position.y)
                    val b = view.toScreen(q.position.x + run * cos(g), q.position.y + run * sin(g))
                    add("queue ${q.queueName}" to Box(min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y)).grown(LINE_HALF_PX))
                }
                frames.first().second.filter { it.kind == ObjectKind.STATION || it.kind == ObjectKind.LOCATION }.forEach {
                    val p = view.toScreen(it.x, it.y)
                    add("${it.kind.name.lowercase()} ${it.id.substringAfter('/')}" to Box(p.x, p.y, p.x, p.y).grown(MARKER_HALF_PX))
                }
            }
        }

        fun displayOverElements() {
            val at = replay.timeRange.start
            // Only what the view shows: a read-out or clock in a hidden layer or a collapsed area is not drawn.
            val parts = builder.displays(at, true).filter { builder.shows(MemberRef(it.kind, it.responseName)) }
                .map { ("response" to it.responseName) to it.commands } +
                builder.clockCommands(at, true).mapIndexed { i, c -> i to c }.filter { (i, _) -> builder.shows(MemberRef(MemberKind.CLOCK, i.toString())) }
                    .map { (i, c) -> ("clock" to "clock${if (i > 0) " ${i + 1}" else ""}") to listOf(c) }
            for ((element, commands) in parts) {
                val boxes = commands.mapNotNull { screenBox(it) }
                // One finding per element covered, so a change that covers one more is seen as a new defect.
                for (covered in systemBoxes.filter { (_, b) -> boxes.any { it.overlaps(b, OVERLAP_PX) } }) {
                    add(
                        LayoutCheck.DISPLAY_OVER_ELEMENTS, FindingSeverity.WARNING, element.first, element.second,
                        "The ${if (element.first == "clock") "clock" else "display of ${element.second}"} covers " +
                            "${covered.first}.",
                        other = covered.first
                    )
                }
            }
        }

        fun labelOverlap() {
            for ((t, _) in frames) {
                val labels = builder.labels(t ?: replay.timeRange.start, t == null)
                    .filter { builder.shows(layout.memberRefOf(it.kind, it.name)) }
                    .map { it to textBox(it.text) }
                for (i in labels.indices) for (j in i + 1 until labels.size) {
                    val (a, boxA) = labels[i]
                    val (b, boxB) = labels[j]
                    if (a.kind == b.kind && a.name == b.name) continue
                    if (!boxA.overlaps(boxB, OVERLAP_PX)) continue
                    // Ordered so the same pair is one finding whichever is drawn first.
                    val (first, second) = listOf(a, b).sortedBy { "${it.kind}|${it.name}|${it.isValue}" }
                    val fix = listOf(first, second).sortedBy { HIDE_ORDER.indexOf(it.kind).let { k -> if (k < 0) Int.MAX_VALUE else k } }
                        .firstOrNull { !it.isValue && it.kind in HIDE_ORDER }
                        ?.let { LayoutFix.HideName(it.kind, it.name) }
                    // The labels themselves are what collide, so they name the finding: two different collisions
                    // between the same two elements are two findings.
                    val firstLabel = "${part(first)} of ${first.kind.word()} ${first.name}"
                    val secondLabel = "${part(second)} of ${second.kind.word()} ${second.name}"
                    add(
                        LayoutCheck.LABEL_OVERLAP, FindingSeverity.WARNING, "label", firstLabel,
                        "The $firstLabel and the $secondLabel are drawn over one another" +
                            (if (t == null) " at rest." else " at time ${t.short()}."),
                        fix, other = secondLabel, time = t
                    )
                }
            }
        }

        fun labelOverBlock() {
            // A resource's or storage's own name and count are drawn on its block by design; any other label
            // there covers what the block shows and is itself hard to read against it.
            val blocks = resourceBlocks.map { Triple("resource", it.key, screen(it.value)) } +
                storageBlocks.map { Triple("storage", it.key, screen(it.value)) }
            for ((t, _) in frames) {
                val labels = builder.labels(t ?: replay.timeRange.start, t == null)
                    .filter { builder.shows(layout.memberRefOf(it.kind, it.name)) }
                    // A mover's name goes where the mover goes: passing over a machine is movement, so a mover is
                    // judged only where it rests.
                    .filter { t == null || it.kind != ElementKind.MOVABLE_RESOURCE }
                for (label in labels) {
                    val box = textBox(label.text)
                    for ((kind, name, block) in blocks) {
                        if (kind == "resource" && label.kind == ElementKind.RESOURCE && label.name == name) continue
                        // Two machines drawn over one another are one defect, which elements-overlap reports.
                        if (label.kind == ElementKind.RESOURCE &&
                            resourceBlocks[label.name]?.let { screen(it).overlaps(block, OVERLAP_PX) } == true) continue
                        // A label's box is measured from its text, so a graze of a few pixels is not one on the block.
                        if (box.coveredBy(block) < LABEL_ON_BLOCK_SHARE) continue
                        val which = "${part(label)} of ${label.kind.word()} ${label.name}"
                        val fix = if (!label.isValue && label.kind in HIDE_ORDER) LayoutFix.HideName(label.kind, label.name) else null
                        add(
                            LayoutCheck.LABEL_OVER_BLOCK, FindingSeverity.WARNING, "label", which,
                            "The $which is drawn over $kind $name's block" +
                                (if (t == null) " at rest." else " at time ${t.short()}."),
                            fix, other = "$kind $name", time = t
                        )
                    }
                }
            }
        }

        // ── colours ─────────────────────────────────────────────────────────────────────────────────────

        fun stateColors() {
            val resourceStates = layout.resources.flatMap {
                listOf("busy" to it.busyColor, "idle" to it.idleColor)
            }.distinctBy { it.second.lowercase() }.map { it.first to RgbaColor.parse(it.second) }
            val busy = layout.resources.map { "busy" to RgbaColor.parse(it.busyColor) }.distinctBy { it.second }
            // The rings a vehicle's state is drawn with: a guided transporter is ringed when blocked or halted (or
            // takes the colour the layout gives those states); a fleet vehicle moving freely is a mover, ringed
            // when charging or out of service.
            val fleet = replay.vehicles.fleetVehicleNames
            val fleetStates = listOf("charging" to CHARGING, "out of service" to HALTED)

            val identities = ArrayList<Triple<String, String, RgbaColor>>()
            layout.movableResources.forEach { identities.add(Triple("mover", it.name, RgbaColor.parse(it.color))) }
            layout.guidedTransporters.forEach { identities.add(Triple("transporter", it.name, RgbaColor.parse(it.color))) }
            val drawnTypes = facts.objectTypes
            layout.objectClasses.filter { it.typeName in drawnTypes }
                .forEach { identities.add(Triple("entity type", it.typeName, RgbaColor.parse(it.color))) }

            fun transporterStates(name: String): List<Pair<String, RgbaColor>> {
                val s = layout.guidedTransporters.firstOrNull { it.name == name }
                return listOf(
                    "blocked" to (s?.blockedColor?.let { RgbaColor.parse(it) } ?: BLOCKED),
                    "halted" to (s?.haltedColor?.let { RgbaColor.parse(it) } ?: HALTED)
                )
            }

            for ((kind, name, color) in identities) {
                // What it is drawn on or beside: an entity on a busy unit; a mover beside idle and busy ones; a
                // transporter among the rings that mark a vehicle's state, and the resources beside its path.
                val against = when (kind) {
                    "entity type" -> busy
                    "mover" -> resourceStates + if (name in fleet) fleetStates else emptyList()
                    else -> transporterStates(name) + resourceStates
                }
                val clash = against.firstOrNull { close(color, it.second) } ?: continue
                val taken = identities.filter { it.second != name }.map { it.third } + against.map { it.second }
                val spare = SPARE_COLORS.firstOrNull { c -> taken.none { close(RgbaColor.parse(c), it) } }
                val fix = spare?.let {
                    when (kind) {
                        "mover" -> LayoutFix.MoverColor(name, it)
                        "transporter" -> LayoutFix.TransporterColor(name, it)
                        else -> LayoutFix.EntityColor(name, it)
                    }
                }
                add(
                    LayoutCheck.STATE_COLOR, FindingSeverity.WARNING, kind, name,
                    "${kind.cap()} $name is drawn in ${color.toHex()}, the colour that means ${clash.first}, so it " +
                        (if (kind == "entity type") "disappears on a busy resource." else "reads as that state or disappears against it."),
                    fix, other = clash.first
                )
            }
        }

        // ── sizes and lengths ───────────────────────────────────────────────────────────────────────────

        fun tooSmall() {
            val blocks = resourceBlocks.values + storageBlocks.values
            if (blocks.isEmpty()) return
            val extent = (blocks + layout.queues.map { q ->
                val g = q.growthDegrees.toRadians()
                val run = q.spacing * q.maxShown.coerceAtLeast(1)
                Box(min(q.position.x, q.position.x + run * cos(g)), q.position.y, max(q.position.x, q.position.x + run * cos(g)), q.position.y)
            } + frames.first().second.filter { it.kind == ObjectKind.STATION || it.kind == ObjectKind.LOCATION }
                .map { Box(it.x, it.y, it.x, it.y) }).reduce(Box::union)
            val widest = blocks.maxOf { it.width }
            if (blocks.size + layout.queues.size < 2 || widest >= extent.width * SMALLEST_SHARE) return
            add(
                LayoutCheck.TOO_SMALL, FindingSeverity.ADVICE, "layout", layout.title ?: "layout",
                "The widest block is ${widest.short()} across in an arrangement ${extent.width.short()} wide, so " +
                    "elements read as specks; about a fifth of the width reads as a machine."
            )
        }

        fun queueLengths() {
            if (facts.lastActivity == null) return
            for (q in layout.queues) {
                val peak = facts.queues.firstOrNull { it.name == q.queueName }?.peak ?: continue
                if (replay.vehicles.isVehicleHoldQueue(q.queueName)) continue // loads aboard are drawn on the vehicle
                if (peak > q.maxShown) {
                    add(
                        LayoutCheck.QUEUE_TOO_SHORT, FindingSeverity.WARNING, "queue", q.queueName,
                        "Queue ${q.queueName} holds up to $peak but shows only ${q.maxShown}, so the rest are never drawn.",
                        LayoutFix.Queue(q.queueName, q.growthDegrees, q.spacing, peak),
                        time = facts.queues.first { it.name == q.queueName }.peakTime
                    )
                } else if (q.maxShown > LONG_QUEUE_FACTOR * peak + LONG_QUEUE_SLACK) {
                    add(
                        LayoutCheck.QUEUE_TOO_LONG, FindingSeverity.ADVICE, "queue", q.queueName,
                        "Queue ${q.queueName} is drawn for ${q.maxShown} but never holds more than $peak, so its line " +
                            "advertises a length that never occurs.",
                        LayoutFix.Queue(q.queueName, q.growthDegrees, q.spacing, peak.coerceAtLeast(1))
                    )
                }
            }
        }

        // ── routes ──────────────────────────────────────────────────────────────────────────────────────

        fun missingRoutes() {
            for ((a, b) in facts.routes) {
                val from = anchorOf(a) ?: continue
                val to = anchorOf(b) ?: continue
                if (from.second == to.second) continue
                if (layout.paths.any { p -> connects(p, a, b, from.second, to.second) }) continue
                add(
                    LayoutCheck.MISSING_ROUTE, FindingSeverity.ADVICE, "route", "$a->$b",
                    "Entities travel between $a and $b, but nothing is drawn between them.",
                    LayoutFix.Route(from.first, to.first)
                )
            }
        }

        fun anchorOf(name: String): Pair<AnchorRef, LayoutPoint>? =
            layout.locations.firstOrNull { it.locationName == name }?.position?.let { AnchorRef(AnchorKind.LOCATION, name) to it }
                ?: layout.stations.firstOrNull { it.stationName == name }?.let { AnchorRef(AnchorKind.NETWORK_STATION, name) to it.position }

        fun connects(p: ksl.app.animation.layout.PathDefinition, a: String, b: String, pa: LayoutPoint, pb: LayoutPoint): Boolean {
            val ends = setOfNotNull(p.from?.name, p.to?.name)
            if (ends == setOf(a, b)) return true
            if (p.points.size < 2) return false
            val tol = 1.0
            fun near(x: LayoutPoint, y: LayoutPoint) = hypot(x.x - y.x, x.y - y.y) <= tol
            val first = p.points.first()
            val last = p.points.last()
            return (near(first, pa) && near(last, pb)) || (near(first, pb) && near(last, pa))
        }

        // ── geometry on screen ──────────────────────────────────────────────────────────────────────────

        fun screen(b: Box): Box {
            val a = view.toScreen(b.x0, b.y0)
            val c = view.toScreen(b.x1, b.y1)
            return Box(min(a.x, c.x), min(a.y, c.y), max(a.x, c.x), max(a.y, c.y))
        }

        fun px(e: Extent): Double = when (e) {
            is Extent.Px -> e.value
            is Extent.World -> max(e.value * view.scale, e.minPx)
        }

        fun textBox(t: DrawCmd.Text): Box {
            val size = px(t.size)
            val x = view.toScreenX(t.x) + t.screenOffsetX
            val y = view.toScreenY(t.y) + t.screenOffsetY
            val w = t.text.length * size * CHAR_WIDTH_SHARE
            val x0 = when (t.anchor) {
                TextAnchor.START -> x
                TextAnchor.MIDDLE -> x - w / 2
                TextAnchor.END -> x - w
            }
            return Box(x0, y - size * ASCENT_SHARE, x0 + w, y + size * DESCENT_SHARE)
        }

        fun screenBox(c: DrawCmd): Box? = when (c) {
            is DrawCmd.Text -> textBox(c)
            is DrawCmd.Rect -> {
                val w = px(c.width)
                val h = px(c.height)
                val x = view.toScreenX(c.x)
                val y = view.toScreenY(c.y)
                val (mx, my) = if (c.centered) x to y else (x + w / 2) to (y + h / 2)
                // A turned rectangle covers the box around its turned corners.
                val hw = (abs(w * cos(c.rotation)) + abs(h * sin(c.rotation))) / 2
                val hh = (abs(w * sin(c.rotation)) + abs(h * cos(c.rotation))) / 2
                Box(mx - hw, my - hh, mx + hw, my + hh)
            }
            else -> null
        }
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────────────

    /** An axis-aligned box from ([x0], [y0]) to ([x1], [y1]). */
    private data class Box(val x0: Double, val y0: Double, val x1: Double, val y1: Double) {
        val width: Double get() = x1 - x0
        val cx: Double get() = (x0 + x1) / 2
        val cy: Double get() = (y0 + y1) / 2
        fun contains(x: Double, y: Double): Boolean = x > x0 && x < x1 && y > y0 && y < y1
        fun grown(by: Double): Box = Box(x0 - by, y0 - by, x1 + by, y1 + by)
        fun union(o: Box): Box = Box(min(x0, o.x0), min(y0, o.y0), max(x1, o.x1), max(y1, o.y1))
        /** The share of this box's area that [o] covers, from 0 to 1. */
        fun coveredBy(o: Box): Double {
            val w = min(x1, o.x1) - max(x0, o.x0)
            val h = min(y1, o.y1) - max(y0, o.y0)
            val area = (x1 - x0) * (y1 - y0)
            return if (w <= 0.0 || h <= 0.0 || area <= 0.0) 0.0 else w * h / area
        }
        fun overlaps(o: Box, by: Double): Boolean =
            min(x1, o.x1) - max(x0, o.x0) > by && min(y1, o.y1) - max(y0, o.y0) > by
    }

    /** What the isometric view draws standing up or on the floor, and could hide behind a block. */
    private val JUDGED_BEHIND = setOf(
        ObjectKind.QUEUE_MEMBER, ObjectKind.STORAGE_MEMBER, ObjectKind.ENTITY, ObjectKind.NETWORK_ENTITY,
        ObjectKind.AGENT, ObjectKind.MOVER, ObjectKind.TRANSPORTER, ObjectKind.STATION, ObjectKind.LOCATION,
    )

    /** How many points each way a glyph is sampled at, and the share of them a block must cover to hide it. */
    private const val SAMPLES = 5
    private const val HIDDEN_SHARE = 0.8

    /** A resource unit's block, as the isometric view draws it: the outline of its footprint and its top, projected. */
    private fun blockOutline(o: PlacedObject, iso: IsoProjection): List<Pair<Double, Double>> {
        val h = o.height.takeIf { it > 0.0 && it.isFinite() } ?: o.width
        val turn = o.heading ?: 0.0
        val c = cos(turn)
        val s = sin(turn)
        val half = o.width / 2
        val corners = listOf(-half to -half, half to -half, half to half, -half to half).map { (dx, dy) ->
            (o.x + dx * c - dy * s) to (o.y + dx * s + dy * c)
        }
        return hull(corners.flatMap { (x, y) -> listOf(iso.project(x, y, 0.0), iso.project(x, y, h)) })
    }

    /** The convex hull of [points], counter-clockwise (the monotone chain). */
    private fun hull(points: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        val p = points.distinct().sortedWith(compareBy({ it.first }, { it.second }))
        if (p.size < 3) return p
        fun cross(o: Pair<Double, Double>, a: Pair<Double, Double>, b: Pair<Double, Double>) =
            (a.first - o.first) * (b.second - o.second) - (a.second - o.second) * (b.first - o.first)
        val lower = ArrayList<Pair<Double, Double>>()
        for (q in p) { while (lower.size >= 2 && cross(lower[lower.size - 2], lower.last(), q) <= 0) lower.removeAt(lower.size - 1); lower.add(q) }
        val upper = ArrayList<Pair<Double, Double>>()
        for (q in p.asReversed()) { while (upper.size >= 2 && cross(upper[upper.size - 2], upper.last(), q) <= 0) upper.removeAt(upper.size - 1); upper.add(q) }
        return lower.dropLast(1) + upper.dropLast(1)
    }

    /** Whether ([x], [y]) lies inside the convex [outline], counter-clockwise. */
    private fun inside(outline: List<Pair<Double, Double>>, x: Double, y: Double): Boolean {
        if (outline.size < 3) return false
        for (i in outline.indices) {
            val a = outline[i]
            val b = outline[(i + 1) % outline.size]
            if ((b.first - a.first) * (y - a.second) - (b.second - a.second) * (x - a.first) < 0) return false
        }
        return true
    }

    /** The box round what the object covers on the floor; a storage or resource unit its appearance turns, turned. */
    private fun PlacedObject.worldBox(): Box {
        val turn = heading?.takeIf { kind == ObjectKind.STORAGE || kind == ObjectKind.RESOURCE_UNIT }
            ?: return Box(x - width / 2, y - depth / 2, x + width / 2, y + depth / 2)
        val hx = abs(width / 2 * cos(turn)) + abs(depth / 2 * sin(turn))
        val hy = abs(width / 2 * sin(turn)) + abs(depth / 2 * cos(turn))
        return Box(x - hx, y - hy, x + hx, y + hy)
    }

    /** How far a point inside [box] travels along the unit direction ([dx], [dy]) to leave it. */
    private fun exitDistance(x: Double, y: Double, dx: Double, dy: Double, box: Box): Double {
        var s = Double.MAX_VALUE
        if (abs(dx) > 1e-12) s = min(s, if (dx > 0) (box.x1 - x) / dx else (box.x0 - x) / dx)
        if (abs(dy) > 1e-12) s = min(s, if (dy > 0) (box.y1 - y) / dy else (box.y0 - y) / dy)
        return if (s == Double.MAX_VALUE) 0.0 else s.coerceAtLeast(0.0)
    }

    /** Whether one colour reads as the other: the weighted ("redmean") RGB distance is under [COLOR_CLOSE]. */
    private fun close(a: RgbaColor, b: RgbaColor): Boolean {
        val rm = (a.r + b.r) / 2.0
        val dr = (a.r - b.r).toDouble()
        val dg = (a.g - b.g).toDouble()
        val db = (a.b - b.b).toDouble()
        return sqrt((2 + rm / 256) * dr * dr + 4 * dg * dg + (2 + (255 - rm) / 256) * db * db) < COLOR_CLOSE
    }

    private fun roundTo45(degrees: Double): Double = ((Math.round(degrees / 45.0) * 45.0) % 360.0 + 360.0) % 360.0

    private fun Double.toRadians(): Double = Math.toRadians(this)

    private fun String.cap(): String = replaceFirstChar { it.uppercase() }

    private fun part(l: ksl.app.animation.scene.ElementLabelText): String = if (l.isValue) "value" else "name"

    /** The labels whose names can go without losing anything, most redundant first. */
    private val HIDE_ORDER = listOf(ElementKind.LOCATION, ElementKind.QUEUE, ElementKind.MOVABLE_RESOURCE, ElementKind.STATION)

    private const val CHAR_WIDTH_SHARE = 0.6
    private const val ASCENT_SHARE = 0.8
    private const val DESCENT_SHARE = 0.25
    private const val MOVER_GAP = 2.0
    private const val LINE_HALF_PX = 2.0
    private const val MARKER_HALF_PX = 4.0
}
