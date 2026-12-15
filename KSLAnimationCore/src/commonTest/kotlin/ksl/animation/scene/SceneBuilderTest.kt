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

import ksl.animation.AnimationEvent
import ksl.app.animation.layout.AnimationLayout
import ksl.animation.AnimationTraceHeader
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.style.RgbaColor
import ksl.app.animation.scene.Extent
import ksl.app.animation.layout.ValueDisplayElement
import ksl.app.animation.layout.SegmentRoute
import ksl.app.animation.layout.ConveyorLayoutElement
import ksl.app.animation.layout.NetworkStationLayoutElement
import ksl.app.animation.layout.MovableResourceLayoutElement
import ksl.app.animation.layout.LocationLayoutElement
import ksl.app.animation.layout.LayoutShape
import ksl.app.animation.layout.ObjectClassDefinition
import ksl.app.animation.layout.BarDisplayElement
import ksl.app.animation.layout.HistogramDisplayElement
import ksl.app.animation.layout.PlotDisplayElement
import ksl.app.animation.layout.StorageLayoutElement
import ksl.app.animation.layout.StorageStyle
import ksl.app.animation.layout.SummaryDisplayElement
import ksl.app.animation.layout.QueueLayoutElement
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.layout.SpatialSpaceDescriptor
import ksl.app.animation.geom.BoundingBox
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.replay.ReplayModel
import ksl.app.animation.replay.autoLayout
import ksl.app.animation.scene.SceneBuilder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Pins the drawing decisions a scene encodes.
 *
 * These are golden tests over the emitted [DrawCmd] structures, not over rendered pixels or serialized
 * text. Structures are the right thing to compare for two reasons: an image comparison needs a display
 * and reports "something moved" rather than what changed, and a text comparison is not portable — the
 * platforms format an integral `Double` differently, which is why the trace-format tests are split by
 * platform. Asserting on the commands says exactly which decision changed.
 *
 * The scene is what every surface consumes, so a decision pinned here is pinned for the desktop canvas,
 * a browser canvas, and any offscreen renderer at once.
 */
class SceneBuilderTest {

    // ── fixtures ────────────────────────────────────────────────────────────────────────────────────

    private fun events(vararg lines: String): List<AnimationEvent> =
        lines.map { AnimationEvent.decodeFromLine(it) }

    private fun sceneOf(
        layout: AnimationLayout?,
        events: List<AnimationEvent>,
        t: Double,
        options: SceneOptions = SceneOptions()
    ): Scene {
        val model = ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), events))
        return SceneBuilder(model, options).build(t)
    }

    /**
     * A one-nurse clinic: a queue growing downward, a single-capacity resource beside it, and — as every
     * real authored layout has — a background spanning the canvas and a clock. The background matters to
     * more than realism: it is part of what makes the layout's content fill its declared canvas, which is
     * what tells the framing rule to honor the author's whitespace instead of zooming to the elements.
     */
    private val clinicLayout = AnimationLayout(
        width = 640.0,
        height = 380.0,
        objectClasses = listOf(
            ObjectClassDefinition("Patient", LayoutShape.CIRCLE, "#1f77b4", 10.0),
            ObjectClassDefinition("VipPatient", LayoutShape.TRIANGLE, "#d62728", 12.0),
        ),
        background = listOf(
            ksl.app.animation.layout.BackgroundElement(
                kind = ksl.app.animation.layout.BackgroundKind.RECT,
                points = listOf(LayoutPoint(10.0, 10.0), LayoutPoint(630.0, 370.0)),
                color = "#cccccc"
            )
        ),
        queues = listOf(QueueLayoutElement("Nurse:Q", LayoutPoint(300.0, 200.0), growthDegrees = 90.0, spacing = 12.0, maxShown = 10)),
        resources = listOf(ResourceLayoutElement("Nurse", LayoutPoint(420.0, 200.0), size = 20.0)),
        clocks = listOf(ksl.app.animation.layout.ClockDisplayElement(LayoutPoint(20.0, 30.0))),
    )

    /**
     * Entity 1 is in service, 2 and 3 wait in the queue, and 4 walks across the canvas — so every way an
     * entity can be represented is exercised at once, which is what makes the no-double-draw assertion
     * meaningful.
     */
    private val clinicEvents = events(
        """{"event":"EntityCreated","simTime":1.0,"entityId":1,"entityType":"Patient"}""",
        """{"event":"EntityCreated","simTime":1.0,"entityId":2,"entityType":"Patient"}""",
        """{"event":"EntityCreated","simTime":1.0,"entityId":3,"entityType":"VipPatient"}""",
        """{"event":"EntityCreated","simTime":1.0,"entityId":4,"entityType":"Patient"}""",
        """{"event":"SeizeQueued","simTime":1.0,"entityId":1,"resourceName":"Nurse","queueName":"Nurse:Q","amountRequested":1}""",
        """{"event":"SeizeAllocated","simTime":1.0,"entityId":1,"resourceName":"Nurse","amountAllocated":1}""",
        """{"event":"ResourceStateChanged","simTime":1.0,"resourceName":"Nurse","state":"Busy","busyUnits":1,"capacity":1}""",
        """{"event":"SeizeQueued","simTime":2.0,"entityId":2,"resourceName":"Nurse","queueName":"Nurse:Q","amountRequested":1}""",
        """{"event":"SeizeQueued","simTime":3.0,"entityId":3,"resourceName":"Nurse","queueName":"Nurse:Q","amountRequested":1}""",
        """{"event":"MoveStarted","simTime":1.0,"entityId":4,"fromX":100.0,"fromY":100.0,"toX":200.0,"toY":100.0,"velocity":10.0,"duration":10.0,"arrivalTime":11.0,"fromZ":0.0,"toZ":0.0,"fromLocationName":null,"toLocationName":null}""",
    )

    // ── layer structure ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun layersAreOrderedBackToFront() {
        val scene = sceneOf(clinicLayout, clinicEvents, 4.0)
        val names = scene.layers.map { it.name }
        // Backdrop before content, content before annotation, legend last.
        assertTrue(names.indexOf("queues") < names.indexOf("entities"), "queues must be behind entities")
        assertTrue(names.indexOf("resources") < names.indexOf("labels"), "resources must be behind labels")
        assertTrue(names.last() == "legend", "the legend is drawn last, on top; got $names")
    }

    @Test
    fun legendIsDrawnInScreenSpaceSoZoomDoesNotAffectIt() {
        val scene = sceneOf(clinicLayout, clinicEvents, 4.0)
        val legend = assertNotNull(scene.layer("legend"))
        assertEquals(DrawSpace.SCREEN, legend.space)
        // One swatch + one text per declared object class.
        assertEquals(2, legend.commands.count { it is DrawCmd.Glyph })
        assertEquals(2, legend.commands.count { it is DrawCmd.Text })
    }

    @Test
    fun contentLayersAreDrawnInWorldSpace() {
        val scene = sceneOf(clinicLayout, clinicEvents, 4.0)
        for (name in listOf("queues", "resources", "entities")) {
            assertEquals(DrawSpace.WORLD, scene.layer(name)?.space, "$name must be world space")
        }
    }

    // ── queues ──────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun queueMembersGrowFromTheHeadAlongTheGrowthAngle() {
        val scene = sceneOf(clinicLayout, clinicEvents, 4.0)
        val glyphs = scene.commandsOf("queues").filterIsInstance<DrawCmd.Glyph>()
        assertEquals(2, glyphs.size, "entities 2 and 3 are waiting")
        // growthDegrees = 90 means straight down: x constant, y stepping by the spacing.
        assertEquals(300.0, glyphs[0].cx, 1e-9)
        assertEquals(200.0, glyphs[0].cy, 1e-9)
        assertEquals(300.0, glyphs[1].cx, 1e-9)
        assertEquals(212.0, glyphs[1].cy, 1e-9)
    }

    @Test
    fun queueMembersAreStyledByTheirOwnEntityType() {
        val scene = sceneOf(clinicLayout, clinicEvents, 4.0)
        val glyphs = scene.commandsOf("queues").filterIsInstance<DrawCmd.Glyph>()
        // Entity 2 is a Patient (circle), entity 3 a VipPatient (triangle) — arrival order is preserved.
        assertEquals(LayoutShape.CIRCLE, glyphs[0].shape)
        assertEquals(LayoutShape.TRIANGLE, glyphs[1].shape)
        assertEquals("#1f77b4", glyphs[0].fill.toHex())
        assertEquals("#d62728", glyphs[1].fill.toHex())
    }

    @Test
    fun anEmptyQueueStillDrawsItsExtentSoItStaysVisibleWhileAuthoring() {
        val scene = sceneOf(clinicLayout, emptyList(), 0.0)
        val lines = scene.commandsOf("queues").filterIsInstance<DrawCmd.Polyline>()
        assertEquals(2, lines.size, "the extent line and the head bar")
        assertTrue(scene.commandsOf("queues").none { it is DrawCmd.Glyph }, "no members to draw")
    }

    @Test
    fun theQueueHeadBarIsPerpendicularToTheGrowthDirection() {
        val scene = sceneOf(clinicLayout, emptyList(), 0.0)
        val lines = scene.commandsOf("queues").filterIsInstance<DrawCmd.Polyline>()
        val bar = lines[1].points
        // Growth is downward, so the bar runs horizontally through the head.
        assertEquals(bar[0].second, bar[1].second, 1e-9, "the bar is horizontal for a downward queue")
        assertTrue(abs(bar[1].first - bar[0].first) > 1.0, "and it has width")
    }

    // ── resources, and no double-drawing ────────────────────────────────────────────────────────────

    @Test
    fun aBusyResourceUsesItsBusyColorAndShowsItsOccupant() {
        val scene = sceneOf(clinicLayout, clinicEvents, 4.0)
        val cmds = scene.commandsOf("resources")
        val cell = assertNotNull(cmds.filterIsInstance<DrawCmd.Rect>().firstOrNull())
        assertEquals("#d62728", assertNotNull(cell.fill).toHex(), "default busy colour")
        // The entity in service is drawn inside the cell.
        val occupant = assertNotNull(cmds.filterIsInstance<DrawCmd.Glyph>().firstOrNull())
        assertEquals(420.0, occupant.cx, 1e-9)
        assertEquals(200.0, occupant.cy, 1e-9)
    }

    @Test
    fun anIdleResourceUsesItsIdleColor() {
        val scene = sceneOf(clinicLayout, emptyList(), 0.0)
        val cell = assertNotNull(scene.commandsOf("resources").filterIsInstance<DrawCmd.Rect>().firstOrNull())
        assertEquals("#2ca02c", assertNotNull(cell.fill).toHex(), "default idle colour")
    }

    @Test
    fun anEntityIsNeverDrawnTwice() {
        val scene = sceneOf(clinicLayout, clinicEvents, 4.0)
        // Entity 1 is in service (drawn in its resource cell), 2 and 3 are queue members, and only 4 is in
        // free space. Four entities exist, so exactly four glyphs must be emitted across those layers.
        assertEquals(1, scene.commandsOf("entities").count { it is DrawCmd.Glyph }, "only the walker is free")
        val glyphs = scene.commandsOf("entities").count { it is DrawCmd.Glyph } +
            scene.commandsOf("queues").count { it is DrawCmd.Glyph } +
            scene.commandsOf("resources").count { it is DrawCmd.Glyph }
        assertEquals(4, glyphs, "each entity appears exactly once")
    }

    @Test
    fun aMultiCapacityResourceDrawsOneCellPerUnit() {
        val layout = AnimationLayout(
            width = 400.0, height = 300.0,
            resources = listOf(ResourceLayoutElement("Crew", LayoutPoint(200.0, 150.0), size = 10.0))
        )
        val scene = sceneOf(
            layout,
            events("""{"event":"ResourceStateChanged","simTime":1.0,"resourceName":"Crew","state":"Busy","busyUnits":2,"capacity":3}"""),
            2.0
        )
        val cells = scene.commandsOf("resources").filterIsInstance<DrawCmd.Rect>()
        assertEquals(3, cells.size, "one cell per unit of capacity")
        // Two busy units, then one idle.
        assertEquals("#d62728", assertNotNull(cells[0].fill).toHex())
        assertEquals("#d62728", assertNotNull(cells[1].fill).toHex())
        assertEquals("#2ca02c", assertNotNull(cells[2].fill).toHex())
    }

    // ── moving entities ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun aMovingEntityIsDrawnAtItsInterpolatedPosition() {
        val layout = AnimationLayout(width = 100.0, height = 100.0)
        val scene = sceneOf(
            layout,
            events(
                """{"event":"EntityCreated","simTime":0.0,"entityId":5,"entityType":"Walker"}""",
                """{"event":"MoveStarted","simTime":0.0,"entityId":5,"fromX":0.0,"fromY":0.0,"toX":40.0,"toY":20.0,"velocity":1.0,"duration":4.0,"arrivalTime":4.0,"fromZ":0.0,"toZ":0.0,"fromLocationName":null,"toLocationName":null}""",
            ),
            2.0 // halfway
        )
        val glyph = assertNotNull(scene.commandsOf("entities").filterIsInstance<DrawCmd.Glyph>().firstOrNull())
        assertEquals(20.0, glyph.cx, 1e-9)
        assertEquals(10.0, glyph.cy, 1e-9)
    }

    // ── agents ──────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun coLocatedAgentsAreFannedApartSoNoneIsHidden() {
        val layout = AnimationLayout(
            width = 100.0, height = 100.0,
            spaces = listOf(SpatialSpaceDescriptor.Continuous("sky", 0.0, 100.0, 0.0, 100.0)),
            objectClasses = listOf(ObjectClassDefinition("Boid", LayoutShape.CIRCLE, "#1f77b4", 2.0)),
        )
        val scene = sceneOf(
            layout,
            events(
                """{"event":"AgentRegistered","simTime":0.0,"agentName":"b1","agentType":"Boid"}""",
                """{"event":"AgentRegistered","simTime":0.0,"agentName":"b2","agentType":"Boid"}""",
                """{"event":"AgentPositionChanged","simTime":0.0,"agentName":"b1","projectionName":"sky","x":50.0,"y":50.0,"z":0.0}""",
                """{"event":"AgentPositionChanged","simTime":0.0,"agentName":"b2","projectionName":"sky","x":50.0,"y":50.0,"z":0.0}""",
            ),
            0.0
        )
        val glyphs = scene.commandsOf("agents").filterIsInstance<DrawCmd.Glyph>()
        assertEquals(2, glyphs.size)
        val separation = abs(glyphs[0].cx - glyphs[1].cx) + abs(glyphs[0].cy - glyphs[1].cy)
        assertTrue(separation > 1e-6, "two agents at the same point must not be drawn on top of each other")
    }

    @Test
    fun agentsInNeighbouringGridCellsAreDrawnAtTheirCellCentres() {
        // Cells 1 and 2 have centres 1.5 and 2.5, which round to the same whole unit; the glyphs are 0.62 across,
        // so they do not overlap and neither should be moved.
        val layout = AnimationLayout(
            width = 10.0, height = 10.0,
            spaces = listOf(SpatialSpaceDescriptor.Grid("grid", cols = 10, rows = 10, cellSize = 1.0)),
            objectClasses = listOf(ObjectClassDefinition("Person", LayoutShape.CIRCLE, "#1f77b4", 0.62)),
        )
        val scene = sceneOf(
            layout,
            events(
                """{"event":"AgentRegistered","simTime":0.0,"agentName":"p1","agentType":"Person"}""",
                """{"event":"AgentRegistered","simTime":0.0,"agentName":"p2","agentType":"Person"}""",
                """{"event":"AgentPositionChanged","simTime":0.0,"agentName":"p1","projectionName":"grid","x":1.0,"y":3.0,"z":0.0}""",
                """{"event":"AgentPositionChanged","simTime":0.0,"agentName":"p2","projectionName":"grid","x":2.0,"y":3.0,"z":0.0}""",
            ),
            0.0
        )
        val centres = scene.commandsOf("agents").filterIsInstance<DrawCmd.Glyph>().map { it.cx to it.cy }.toSet()
        assertEquals(setOf(1.5 to 3.5, 2.5 to 3.5), centres, "each agent stays at the centre of its own cell")
    }

    @Test
    fun overlappingAgentsAreFannedAcrossAGroupingCellBoundary() {
        // Glyphs two units across are filed in cells two units wide; these two sit either side of x = 2.
        val layout = AnimationLayout(
            width = 100.0, height = 100.0,
            spaces = listOf(SpatialSpaceDescriptor.Continuous("floor", 0.0, 100.0, 0.0, 100.0)),
            objectClasses = listOf(ObjectClassDefinition("AGV", LayoutShape.CIRCLE, "#1f77b4", 2.0)),
        )
        val scene = sceneOf(
            layout,
            events(
                """{"event":"AgentRegistered","simTime":0.0,"agentName":"a1","agentType":"AGV"}""",
                """{"event":"AgentRegistered","simTime":0.0,"agentName":"a2","agentType":"AGV"}""",
                """{"event":"AgentPositionChanged","simTime":0.0,"agentName":"a1","projectionName":"floor","x":1.999,"y":30.0,"z":0.0}""",
                """{"event":"AgentPositionChanged","simTime":0.0,"agentName":"a2","projectionName":"floor","x":2.001,"y":30.0,"z":0.0}""",
            ),
            0.0
        )
        val glyphs = scene.commandsOf("agents").filterIsInstance<DrawCmd.Glyph>()
        val separation = kotlin.math.hypot(glyphs[0].cx - glyphs[1].cx, glyphs[0].cy - glyphs[1].cy)
        assertTrue(separation > 1.0, "agents in neighbouring cells that overlap are still spread apart, got $separation")
    }

    @Test
    fun nearlyCoincidentAgentsAreFannedWhereverTheySit() {
        // A hundredth of a unit apart, astride a half unit: the glyphs, two units across, hide each other.
        val layout = AnimationLayout(
            width = 100.0, height = 100.0,
            spaces = listOf(SpatialSpaceDescriptor.Continuous("floor", 0.0, 100.0, 0.0, 100.0)),
            objectClasses = listOf(ObjectClassDefinition("AGV", LayoutShape.CIRCLE, "#1f77b4", 2.0)),
        )
        val scene = sceneOf(
            layout,
            events(
                """{"event":"AgentRegistered","simTime":0.0,"agentName":"a1","agentType":"AGV"}""",
                """{"event":"AgentRegistered","simTime":0.0,"agentName":"a2","agentType":"AGV"}""",
                """{"event":"AgentPositionChanged","simTime":0.0,"agentName":"a1","projectionName":"floor","x":20.495,"y":30.0,"z":0.0}""",
                """{"event":"AgentPositionChanged","simTime":0.0,"agentName":"a2","projectionName":"floor","x":20.505,"y":30.0,"z":0.0}""",
            ),
            0.0
        )
        val glyphs = scene.commandsOf("agents").filterIsInstance<DrawCmd.Glyph>()
        assertEquals(2, glyphs.size)
        val separation = kotlin.math.hypot(glyphs[0].cx - glyphs[1].cx, glyphs[0].cy - glyphs[1].cy)
        assertTrue(separation > 1.0, "agents whose glyphs overlap are spread apart, got a separation of $separation")
    }

    @Test
    fun anAgentStateColorOverridesItsTypeColor() {
        val layout = AnimationLayout(
            width = 100.0, height = 100.0,
            objectClasses = listOf(ObjectClassDefinition("Person", LayoutShape.CIRCLE, "#1f77b4", 2.0)),
            agentStateColors = mapOf("Infected" to "#d62728"),
        )
        val scene = sceneOf(
            layout,
            events(
                """{"event":"AgentRegistered","simTime":0.0,"agentName":"p1","agentType":"Person"}""",
                """{"event":"AgentPositionChanged","simTime":0.0,"agentName":"p1","projectionName":"town","x":10.0,"y":10.0,"z":0.0}""",
                """{"event":"AgentStateEntered","simTime":1.0,"agentName":"p1","stateName":"Infected"}""",
            ),
            2.0
        )
        val glyph = assertNotNull(scene.commandsOf("agents").filterIsInstance<DrawCmd.Glyph>().firstOrNull())
        assertEquals("#d62728", glyph.fill.toHex(), "the state colour wins while the agent is in that state")
    }

    // ── world framing (the finding from the spike) ───────────────────────────────────────────────────

    @Test
    fun aSmallSpatialSpaceInsideALargeDefaultCanvasIsFramedOnItsContent() {
        // A 100-unit space declared inside the default 1000x700 canvas. Unioning the two would frame the
        // canvas and leave the content in a few percent of the view, which is what the spike hit.
        val layout = AnimationLayout(
            spaces = listOf(SpatialSpaceDescriptor.Continuous("sky", 0.0, 100.0, 0.0, 100.0))
        )
        val model = ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), emptyList()))
        val bounds = SceneBuilder(model).worldBounds()
        assertTrue(bounds.width < 200.0, "must frame the 100-unit space, not the 1000-unit canvas; got $bounds")
        assertTrue(bounds.height < 200.0, "same for height; got $bounds")
    }

    @Test
    fun anAuthoredLayoutKeepsItsDeclaredCanvasAndItsWhitespace() {
        val model = ReplayModel.build(AnimationSource(clinicLayout, AnimationTraceHeader(), clinicEvents))
        val bounds = SceneBuilder(model).worldBounds()
        assertEquals(0.0, bounds.minX, 1e-9)
        assertEquals(0.0, bounds.minY, 1e-9)
        assertEquals(640.0, bounds.maxX, 1e-9, "the author's canvas width is preserved")
        assertEquals(380.0, bounds.maxY, 1e-9, "the author's canvas height is preserved")
    }

    /**
     * The other side of the framing rule, and the reason it is a rule rather than "always use the canvas".
     * An authored layout whose elements huddle in one small corner of a big canvas is framed on the
     * elements, because a static view has no zoom control to recover a corner-sized drawing.
     */
    @Test
    fun aLayoutWhoseContentBarelyOccupiesItsCanvasIsFramedOnTheContent() {
        val sparse = AnimationLayout(
            width = 2000.0,
            height = 2000.0,
            resources = listOf(ResourceLayoutElement("Lonely", LayoutPoint(50.0, 50.0), size = 10.0)),
        )
        val model = ReplayModel.build(AnimationSource(sparse, AnimationTraceHeader(), emptyList()))
        val bounds = SceneBuilder(model).worldBounds()
        assertTrue(bounds.width < 500.0, "must zoom to the lone element, not the 2000-unit canvas; got $bounds")
    }

    @Test
    fun theWorldIncludesTheWholeGlyphOfAnElementAtItsEdge() {
        // A cart parked on the sheet's right edge: framing its centre alone would cut the glyph in half.
        val layout = AnimationLayout(
            width = 100.0, height = 40.0,
            resources = listOf(ResourceLayoutElement("Bench", LayoutPoint(20.0, 20.0), size = 6.0)),
            movableResources = listOf(MovableResourceLayoutElement("Cart", position = LayoutPoint(100.0, 20.0), size = 8.0)),
        )
        val model = ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), emptyList()))
        val bounds = SceneBuilder(model).worldBounds()
        assertTrue(bounds.maxX >= 104.0, "the cart's glyph reaches x = 104; got $bounds")
    }

    @Test
    fun theWorldIncludesMoversFannedApartAtTheEdge() {
        // Two carts parked at the sheet's corner are fanned onto a ring; the one pushed outward must stay in view.
        val layout = AnimationLayout(
            width = 300.0, height = 200.0,
            resources = listOf(ResourceLayoutElement("Press", LayoutPoint(250.0, 150.0), size = 10.0)),
            movableResources = listOf(
                MovableResourceLayoutElement("Cart1", position = LayoutPoint(0.0, 0.0), size = 18.0),
                MovableResourceLayoutElement("Cart2", position = LayoutPoint(0.0, 0.0), size = 18.0),
            ),
        )
        val model = ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), emptyList()))
        val builder = SceneBuilder(model)
        val bounds = builder.worldBounds()
        for (glyph in builder.buildStatic().commandsOf("movers").filterIsInstance<DrawCmd.Glyph>()) {
            assertTrue(glyph.cx - 9.0 >= bounds.minX - 1e-9 && glyph.cy - 9.0 >= bounds.minY - 1e-9,
                "a fanned cart at (${glyph.cx}, ${glyph.cy}) must lie inside the world $bounds")
        }
    }

    @Test
    fun aLoneMarkerDoesNotCollapseTheWorldToAPoint() {
        // A station is a marker of fixed pixel size, with no extent in the world. Framing it as content would
        // leave a world of zero size, which no view can fit.
        val layout = AnimationLayout(
            width = 1000.0, height = 700.0,
            stations = listOf(NetworkStationLayoutElement("Dock", LayoutPoint(300.0, 200.0))),
        )
        val model = ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), emptyList()))
        val bounds = SceneBuilder(model).worldBounds()
        assertEquals(BoundingBox(0.0, 0.0, 1000.0, 700.0), bounds, "with no content of any size, the sheet is the world")
    }

    @Test
    fun movementOutsideTheDeclaredCanvasStillGetsFramed() {
        val layout = AnimationLayout(width = 100.0, height = 100.0)
        val model = ReplayModel.build(
            AnimationSource(
                layout, AnimationTraceHeader(),
                events(
                    """{"event":"EntityCreated","simTime":0.0,"entityId":1,"entityType":"Rover"}""",
                    """{"event":"MoveStarted","simTime":0.0,"entityId":1,"fromX":0.0,"fromY":0.0,"toX":180.0,"toY":40.0,"velocity":1.0,"duration":4.0,"arrivalTime":4.0,"fromZ":0.0,"toZ":0.0,"fromLocationName":null,"toLocationName":null}""",
                )
            )
        )
        val bounds = SceneBuilder(model).worldBounds()
        assertTrue(bounds.maxX >= 180.0, "movement beyond the canvas must still be framed; got $bounds")
    }

    @Test
    fun aTraceWithNoLayoutIsScaffoldedIntoSomethingDrawable() {
        // No layout at all: the declared default glyph of 10 world units would be a tenth of a 100-unit
        // space. The size must instead come from the world extent.
        val traceEvents = events(
            """{"event":"SpaceDefined","simTime":0.0,"name":"sky","kind":"Continuous","cols":0,"rows":0,"cellSize":1.0,"xMin":0.0,"xMax":100.0,"yMin":0.0,"yMax":100.0,"torus":false}""",
            """{"event":"AgentRegistered","simTime":0.0,"agentName":"b1","agentType":"Boid"}""",
            """{"event":"AgentPositionChanged","simTime":0.0,"agentName":"b1","projectionName":"sky","x":50.0,"y":50.0,"z":0.0}""",
        )
        val model = ReplayModel.build(AnimationSource(null, AnimationTraceHeader(), traceEvents))
        // What a bare trace gets is a scaffolded layout, exactly as the desktop viewer produces one --
        // which is what makes the agents drawable at a sensible size rather than at a process-view default
        // that would make each one a tenth of a 100-unit space.
        val events = model.let { m -> m }
        val scaffolded = ksl.app.animation.replay.ReplayModel.build(
            AnimationSource(
                model.autoLayout(traceEvents, "spatial"), AnimationTraceHeader(), traceEvents
            )
        )
        val scene = SceneBuilder(scaffolded).build(0.0)
        val glyph = assertNotNull(scene.commandsOf("agents").filterIsInstance<DrawCmd.Glyph>().firstOrNull())
        val size = assertNotNull(glyph.size as? Extent.World).value
        assertTrue(size < 5.0, "a scaffolded glyph must not dominate a 100-unit space; got $size")
        assertTrue(size > 0.0, "but it must still be visible; got $size")
        assertTrue(scaffolded.layout!!.objectClasses.isNotEmpty(), "the scaffold declares the observed types")
    }

    // ── static skeleton ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun theStaticSkeletonShowsEveryElementAtRestWithNoReplayState() {
        val model = ReplayModel.build(AnimationSource(clinicLayout, AnimationTraceHeader(), clinicEvents))
        val scene = SceneBuilder(model).buildStatic()
        // Placement is there...
        assertTrue(scene.commandsOf("queues").any { it is DrawCmd.Polyline }, "the queue's extent is drawn")
        assertTrue(scene.commandsOf("resources").any { it is DrawCmd.Rect }, "the resource is drawn")
        // ...but nothing that depends on the run.
        assertTrue(scene.commandsOf("queues").none { it is DrawCmd.Glyph }, "no queue members at rest")
        assertTrue(scene.commandsOf("entities").isEmpty(), "no entities at rest")
        val cell = assertNotNull(scene.commandsOf("resources").filterIsInstance<DrawCmd.Rect>().firstOrNull())
        assertEquals("#2ca02c", assertNotNull(cell.fill).toHex(), "a resource at rest reads as idle")
    }

    // ── options ─────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun turningOffTheLegendDropsTheWholeLayer() {
        val scene = sceneOf(clinicLayout, clinicEvents, 4.0, SceneOptions(showLegend = false))
        assertEquals(null, scene.layer("legend"))
    }

    @Test
    fun emptyLayersAreNotCarriedInTheScene() {
        val scene = sceneOf(clinicLayout, clinicEvents, 4.0)
        assertTrue(scene.layers.none { it.isEmpty }, "a scene should carry no empty layers")
        assertEquals(scene.layers, scene.nonEmptyLayers())
    }

    @Test
    fun sceneBoundsAndTimeAreReported() {
        val scene = sceneOf(clinicLayout, clinicEvents, 4.0)
        assertEquals(4.0, scene.simTime)
        assertEquals(BoundingBox(0.0, 0.0, 640.0, 380.0), scene.worldBounds)
        assertTrue(scene.commandCount > 0)
    }
}

/**
 * Pins the layers deferred out of the first renderer: the statistics displays, the storages, and the two
 * agent overlays a model has to opt into emitting.
 *
 * These are separated from the main suite because they exercise different inputs — a response's sample
 * history, a named delay's membership, and overlay events that an ordinary trace simply does not carry.
 */
class SceneBuilderDisplayTest {

    private fun events(vararg lines: String): List<AnimationEvent> = lines.map { AnimationEvent.decodeFromLine(it) }

    private fun sceneOf(layout: AnimationLayout?, events: List<AnimationEvent>, t: Double): Scene =
        SceneBuilder(ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), events))).build(t)

    private val responseEvents = events(
        """{"event":"ResponseObserved","simTime":1.0,"responseName":"WaitTime","value":2.0,"count":1.0,"average":2.0,"min":2.0,"max":2.0}""",
        """{"event":"ResponseObserved","simTime":2.0,"responseName":"WaitTime","value":6.0,"count":2.0,"average":4.0,"min":2.0,"max":6.0}""",
        """{"event":"ResponseObserved","simTime":3.0,"responseName":"WaitTime","value":4.0,"count":3.0,"average":4.0,"min":2.0,"max":6.0}""",
    )

    @Test
    fun aBarAtRestShowsItsNameButNoValue() {
        val layout = AnimationLayout(
            width = 400.0, height = 300.0,
            bars = listOf(BarDisplayElement("WaitTime", LayoutPoint(50.0, 50.0), label = "Cars in the system"))
        )
        val builder = SceneBuilder(ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), responseEvents)))
        val atRest = builder.buildStatic().commandsOf("displays").filterIsInstance<DrawCmd.Text>().map { it.text }
        assertEquals(listOf("Cars in the system"), atRest, "a static image has no value to show")
        val running = builder.build(3.0).commandsOf("displays").filterIsInstance<DrawCmd.Text>().map { it.text }
        assertEquals(listOf("Cars in the system: 4.0"), running, "during a run the caption carries the value")
    }

    @Test
    fun theTitleIsDrawnOnlyWhenAsked() {
        val layout = AnimationLayout(title = "Drive-through pharmacy", width = 400.0, height = 300.0)
        val model = ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), emptyList()))
        assertEquals(null, SceneBuilder(model).buildStatic().layer("title"), "viewers name the animation themselves")
        val title = SceneBuilder(model, SceneOptions(showTitle = true)).buildStatic().layer("title")
        assertEquals(DrawSpace.SCREEN, title?.space)
        assertEquals(listOf("Drive-through pharmacy"), title?.commands?.filterIsInstance<DrawCmd.Text>()?.map { it.text })
    }

    @Test
    fun aConveyorTheTraceNeverDefinedIsDrawnAlongItsRoute() {
        // A layout drawn without its model: the belt has no cells, so its route stands in for it, labelled.
        val layout = AnimationLayout(
            width = 400.0, height = 300.0,
            locations = listOf(
                LocationLayoutElement("In", LayoutPoint(50.0, 100.0), "In"),
                LocationLayoutElement("Out", LayoutPoint(350.0, 100.0), "Out"),
            ),
            conveyors = listOf(
                ConveyorLayoutElement(
                    "Belt", segments = listOf(SegmentRoute("In", "Out", listOf(LayoutPoint(200.0, 150.0)))),
                    label = "Main belt"
                )
            ),
        )
        val scene = SceneBuilder(ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), emptyList()))).buildStatic()
        val belt = scene.commandsOf("conveyors").filterIsInstance<DrawCmd.Polyline>().single()
        assertEquals(listOf(50.0 to 100.0, 200.0 to 150.0, 350.0 to 100.0), belt.points)
        assertTrue(scene.commandsOf("labels").filterIsInstance<DrawCmd.Text>().any { it.text == "Main belt" })
    }

    @Test
    fun aBeltDrawnAlongItsRouteIsAsWideAsTheLayoutSays() {
        // In a layout measured in metres a belt one metre wide is one metre wide on screen, at any zoom.
        val layout = AnimationLayout(
            width = 30.0, height = 20.0,
            locations = listOf(
                LocationLayoutElement("In", LayoutPoint(2.0, 10.0), "In"),
                LocationLayoutElement("Out", LayoutPoint(28.0, 10.0), "Out"),
            ),
            conveyors = listOf(ConveyorLayoutElement("Belt", segments = listOf(SegmentRoute("In", "Out")), width = 1.0)),
        )
        val scene = SceneBuilder(ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), emptyList()))).buildStatic()
        val belt = scene.commandsOf("conveyors").filterIsInstance<DrawCmd.Polyline>().single()
        assertEquals(Extent.world(1.0, minPx = 2.0), belt.worldWidth)
    }

    @Test
    fun aStraightBeltsLabelSitsAtItsMiddle() {
        val layout = AnimationLayout(
            width = 400.0, height = 300.0,
            locations = listOf(
                LocationLayoutElement("In", LayoutPoint(50.0, 100.0), "In"),
                LocationLayoutElement("Out", LayoutPoint(350.0, 100.0), "Out"),
            ),
            conveyors = listOf(ConveyorLayoutElement("Belt", segments = listOf(SegmentRoute("In", "Out")), label = "Main belt")),
        )
        val scene = SceneBuilder(ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), emptyList()))).buildStatic()
        val label = scene.commandsOf("labels").filterIsInstance<DrawCmd.Text>().single { it.text == "Main belt" }
        assertEquals(200.0 to 100.0, label.x to label.y, "not on top of the exit's own name")
    }

    @Test
    fun aResourceImageFallsBackToItsIdleColour() {
        // A viewer that cannot load the image (the server loads none) still draws the resource's box.
        val layout = AnimationLayout(
            width = 400.0, height = 300.0,
            resources = listOf(ResourceLayoutElement("Server", LayoutPoint(100.0, 100.0), idleColor = "#123456", idleImage = "server.png")),
        )
        val scene = SceneBuilder(ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), emptyList()))).buildStatic()
        val image = scene.commandsOf("resources").filterIsInstance<DrawCmd.Image>().single()
        assertEquals(RgbaColor.parse("#123456"), image.fallbackFill)
    }

    @Test
    fun aValueReadOutIsSizedToTheWorldItIsDrawnIn() {
        // A layout that leaves the sheet at its default and places a small model in it is framed on the model;
        // its read-out is sized to that, not to a sheet nobody sees.
        val layout = AnimationLayout(
            resources = listOf(ResourceLayoutElement("Cell", LayoutPoint(15.0, 10.0), size = 2.0)),
            values = listOf(ValueDisplayElement("WaitTime", LayoutPoint(2.0, 2.0))),
            spaces = listOf(ksl.app.animation.layout.SpatialSpaceDescriptor.Continuous("floor", 0.0, 30.0, 0.0, 20.0)),
        )
        val builder = SceneBuilder(ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), emptyList())))
        val text = builder.buildStatic().commandsOf("displays").filterIsInstance<DrawCmd.Text>().single()
        val size = (text.size as Extent.World).value
        assertTrue(size < builder.worldBounds().height / 20, "a read-out of $size in a world ${builder.worldBounds().height} tall")
    }

    @Test
    fun aPlotDrawsItsFrameAndItsSeries() {
        val layout = AnimationLayout(
            width = 400.0, height = 300.0,
            plots = listOf(PlotDisplayElement("WaitTime", LayoutPoint(50.0, 50.0), width = 200.0, height = 100.0))
        )
        val cmds = sceneOf(layout, responseEvents, 3.0).commandsOf("displays")
        assertTrue(cmds.any { it is DrawCmd.Rect }, "the plot's frame")
        val series = assertNotNull(cmds.filterIsInstance<DrawCmd.Polyline>().firstOrNull(), "the series")
        assertEquals(3, series.points.size, "one point per observation in range")
        // y is inverted: the largest value sits nearest the top of the box.
        val highest = series.points.minByOrNull { it.second }!!
        // With no declared window the x-axis spans the samples' own range, t = 1..3 -- not 0..3. So the
        // peak at t = 2 sits at the midpoint of a 200-wide box starting at x = 50.
        assertEquals(150.0, highest.first, 1e-6, "the peak is the t=2 sample")
    }

    @Test
    fun aWindowedPlotShowsOnlyItsWindow() {
        val layout = AnimationLayout(
            width = 400.0, height = 300.0,
            plots = listOf(
                PlotDisplayElement("WaitTime", LayoutPoint(0.0, 0.0), width = 100.0, height = 50.0, windowDuration = 1.5)
            )
        )
        val series = sceneOf(layout, responseEvents, 3.0).commandsOf("displays")
            .filterIsInstance<DrawCmd.Polyline>().firstOrNull()
        // Window [1.5, 3.0] excludes the t=1 sample.
        assertEquals(2, assertNotNull(series).points.size)
    }

    /**
     * A location's marker must be centred on the location, not hung off it.
     *
     * The marker is a fixed pixel size anchored to a world point, so its caller cannot centre it — half of a
     * pixel extent is not a world distance. Getting this wrong offsets every location by half a marker, which
     * is small enough to survive a glance and wrong everywhere movers resolve through a location.
     */
    @Test
    fun aLocationMarkerIsCentredOnItsLocation() {
        val layout = AnimationLayout(
            width = 400.0, height = 300.0,
            locations = listOf(LocationLayoutElement("Dock", LayoutPoint(120.0, 90.0)))
        )
        val rect = assertNotNull(
            sceneOf(layout, emptyList(), 0.0).commandsOf("locations").filterIsInstance<DrawCmd.Rect>().singleOrNull()
        )
        assertEquals(120.0, rect.x, "anchored at the location itself")
        assertEquals(90.0, rect.y)
        assertTrue(rect.centered, "and centred on it, the way the desktop canvas draws it")
    }

    /**
     * The caption must carry the value, not only the response name. A filled bar on its own communicates a
     * fraction of an undeclared maximum, which is not a reading; the desktop canvas has always printed the
     * number beside it, and the two viewers must not disagree about what a bar says.
     */
    @Test
    fun aBarCaptionCarriesItsCurrentValue() {
        val layout = AnimationLayout(
            width = 400.0, height = 300.0,
            bars = listOf(BarDisplayElement("WaitTime", LayoutPoint(10.0, 10.0), width = 100.0, maxValue = 10.0))
        )
        val text = sceneOf(layout, responseEvents, 3.0).commandsOf("displays")
            .filterIsInstance<DrawCmd.Text>().joinToString(" ") { it.text }
        assertTrue("WaitTime" in text, "the response is named; got '$text'")
        assertTrue("4.0" in text, "and its value at t=3 is shown; got '$text'")
    }

    /**
     * A bar with no authored maximum fits the run instead of never filling.
     *
     * The element's default maximum is 100 — a number chosen against no particular response — so a bar
     * dropped on a canvas is usually either barely moving or pinned full, and nothing says which. Scaling to
     * the largest value the run reached makes the common case right, and the previous meaning of a
     * non-positive maximum was "never fills", which nobody wanted.
     */
    @Test
    fun aBarWithNoAuthoredMaximumFitsTheRun() {
        fun fillWidth(maxValue: Double): Double {
            val layout = AnimationLayout(
                width = 400.0, height = 300.0,
                bars = listOf(BarDisplayElement("WaitTime", LayoutPoint(10.0, 10.0), width = 100.0, maxValue = maxValue))
            )
            // The frame rect is drawn first; the fill follows it.
            val rects = sceneOf(layout, responseEvents, 3.0).commandsOf("displays").filterIsInstance<DrawCmd.Rect>()
            return rects.drop(1).firstOrNull()?.width?.let { (it as Extent.World).value } ?: 0.0
        }
        // WaitTime peaks at 6 and reads 4 at t = 3, so fitting the run fills two thirds of the bar.
        assertEquals(100.0 * 4.0 / 6.0, fillWidth(0.0), 1e-9, "no authored maximum must fit the run")
        assertEquals(100.0 * 4.0 / 8.0, fillWidth(8.0), 1e-9, "an authored maximum is still honoured")
    }

    /**
     * A chart's caption sits a few **pixels** above its box, not a few world units.
     *
     * The distinction is invisible on a layout measured in hundreds of units and glaring on one measured in
     * tens: three world units is three pixels on the first and forty on the second. The bar's caption was
     * offset in world units and floated clear of its bar on every agent model, landing on whatever was
     * above it — the state key, in the warehouse.
     */
    @Test
    fun aChartsCaptionIsOffsetInPixelsNotWorldUnits() {
        val layout = AnimationLayout(
            width = 400.0, height = 300.0,
            bars = listOf(
                BarDisplayElement("WaitTime", LayoutPoint(10.0, 40.0), width = 100.0, height = 20.0, maxValue = 8.0)
            )
        )
        val caption = sceneOf(layout, responseEvents, 3.0).commandsOf("displays")
            .filterIsInstance<DrawCmd.Text>().first()
        assertEquals(40.0, caption.y, "anchored at the bar itself, wherever that is in the world")
        assertTrue(caption.screenOffsetY < 0.0, "and lifted above it by a screen offset")
        assertTrue(caption.screenOffsetY > -12.0, "of a few pixels, not a line of text")

        // The offset is in pixels but the SIZE is in world units, and the two are not in tension: a caption
        // sits a fixed few pixels off its box while scaling with everything around it. Fixed-size text beside
        // world-sized elements grows relative to them as a window shrinks, which is what made a panel legible
        // at one size and crowded at another.
        val size = assertNotNull(caption.size as? Extent.World, "a caption scales with the drawing")
        assertEquals(20.0 * 0.5, size.value, 1e-9, "a share of the bar's own height, so it fits the bar")
    }

    /**
     * A value read-out and a statistics summary scale too, though neither has a box to take a size from.
     *
     * They *are* their text — the layout gives them a position and nothing else — so the size comes from the
     * declared canvas. Left fixed while everything beside them scaled, they would have been the one thing in
     * a panel that changed size relative to the rest as a window moved.
     */
    @Test
    fun textOnlyDisplaysScaleWithTheDrawingToo() {
        val layout = AnimationLayout(
            width = 400.0, height = 300.0,
            values = listOf(ksl.app.animation.layout.ValueDisplayElement("WaitTime", LayoutPoint(10.0, 10.0))),
            summaries = listOf(SummaryDisplayElement("WaitTime", LayoutPoint(10.0, 100.0), decimals = 1))
        )
        val texts = sceneOf(layout, responseEvents, 3.0).commandsOf("displays").filterIsInstance<DrawCmd.Text>()
        for (text in texts) {
            assertNotNull(text.size as? Extent.World, "'${text.text}' must scale with the drawing")
        }

        // The summary's two lines are spaced in the same units the text is sized in. A fixed pixel gap was
        // right while the text was a fixed size and wrong the moment it scaled: the lines would collide when
        // zoomed in and drift apart when zoomed out.
        val summaryLines = texts.filter { it.x == 10.0 && it.y >= 100.0 }.sortedBy { it.y }
        assertEquals(2, summaryLines.size, "a summary is a heading and a body")
        assertEquals(0.0, summaryLines[0].screenOffsetY, "neither line leans on a pixel offset")
        assertEquals(0.0, summaryLines[1].screenOffsetY)
        assertTrue(summaryLines[1].y > summaryLines[0].y, "the body sits below the heading, in world units")
    }

    @Test
    fun aHistogramBinsTheObservedValues() {
        val layout = AnimationLayout(
            width = 400.0, height = 300.0,
            histograms = listOf(
                HistogramDisplayElement("WaitTime", LayoutPoint(10.0, 10.0), width = 100.0, height = 60.0, bins = 4)
            )
        )
        val rects = sceneOf(layout, responseEvents, 3.0).commandsOf("displays").filterIsInstance<DrawCmd.Rect>()
        // One frame plus one bar per non-empty bin.
        assertTrue(rects.size > 1, "bars must be drawn, got ${rects.size} rect(s)")
        assertTrue(rects.drop(1).all { it.fill != null }, "bars are filled")
    }

    @Test
    fun aSummaryReportsTheWithinReplicationStatistics() {
        val layout = AnimationLayout(
            width = 400.0, height = 300.0,
            summaries = listOf(SummaryDisplayElement("WaitTime", LayoutPoint(10.0, 10.0), decimals = 1))
        )
        val texts = sceneOf(layout, responseEvents, 3.0).commandsOf("displays").filterIsInstance<DrawCmd.Text>()
        assertTrue(texts.any { "WaitTime" in it.text }, "the label")
        val body = assertNotNull(texts.firstOrNull { "mean" in it.text }, "the statistics line")
        assertTrue("n=3" in body.text, "count; got '${body.text}'")
        assertTrue("mean=4.0" in body.text, "mean; got '${body.text}'")
        // One line below the label, spaced in the units the text is sized in. That was a pixel offset while
        // the text was a fixed size; now that it scales, a pixel gap would close as the view zoomed in.
        val heading = assertNotNull(texts.firstOrNull { "mean" !in it.text }, "the label line")
        assertTrue(body.y > heading.y, "the body sits below the label")
        assertEquals(0.0, body.screenOffsetY, "and does so in world units, not a fixed pixel gap")
    }

    @Test
    fun aStorageShowsItsMembersDriftingAlongTheBelt() {
        val layout = AnimationLayout(
            width = 400.0, height = 300.0,
            storages = listOf(
                StorageLayoutElement("Triage", LayoutPoint(100.0, 100.0), style = StorageStyle.PROGRESS_BELT, width = 100.0)
            )
        )
        val cmds = sceneOf(
            layout,
            events(
                """{"event":"EntityCreated","simTime":0.0,"entityId":1,"entityType":"Patient"}""",
                """{"event":"DelayStarted","simTime":0.0,"entityId":1,"duration":10.0,"arrivalTime":10.0,"suspensionName":"Triage"}""",
            ),
            5.0 // halfway through the delay
        ).commandsOf("storages")

        assertTrue(cmds.any { it is DrawCmd.Rect }, "the storage footprint is always drawn")
        val glyph = assertNotNull(cmds.filterIsInstance<DrawCmd.Glyph>().firstOrNull(), "the member")
        assertEquals(150.0, glyph.cx, 1e-6, "halfway along a 100-wide belt from x=100")
    }

    @Test
    fun anEmptyStorageStillDrawsItsFootprint() {
        val layout = AnimationLayout(
            width = 400.0, height = 300.0,
            storages = listOf(StorageLayoutElement("Triage", LayoutPoint(10.0, 10.0)))
        )
        val cmds = sceneOf(layout, emptyList(), 0.0).commandsOf("storages")
        assertTrue(cmds.any { it is DrawCmd.Rect }, "visible and selectable while authoring")
        assertTrue(cmds.none { it is DrawCmd.Glyph }, "but no members")
        assertTrue(cmds.filterIsInstance<DrawCmd.Text>().any { "(0)" in it.text }, "labelled with its count")
    }

    @Test
    fun aFlowFieldShadesFromGoalToFarthest() {
        val scene = sceneOf(
            AnimationLayout(width = 100.0, height = 100.0),
            events(
                """{"event":"FlowFieldDefined","simTime":0.0,"spaceName":"grid","cols":2,"rows":1,"cellSize":10.0,"originX":0.0,"originY":0.0,"cells":[{"col":0,"row":0,"distance":0.0},{"col":1,"row":0,"distance":10.0}],"maxDistance":10.0}"""
            ),
            0.0
        )
        val cells = scene.commandsOf("flowField").filterIsInstance<DrawCmd.Rect>()
        assertEquals(2, cells.size)
        val atGoal = assertNotNull(cells[0].fill)
        val farthest = assertNotNull(cells[1].fill)
        assertTrue(atGoal.g > atGoal.r, "at the goal reads green; got $atGoal")
        assertTrue(farthest.r > farthest.g, "farthest reads red; got $farthest")
        assertTrue(atGoal.a < 255, "translucent, so agents show through")
    }

    @Test
    fun agentVectorsDrawVelocityAndForceArrows() {
        val scene = sceneOf(
            AnimationLayout(width = 100.0, height = 100.0),
            events(
                """{"event":"AgentRegistered","simTime":0.0,"agentName":"b1","agentType":"Boid"}""",
                """{"event":"AgentPositionChanged","simTime":0.0,"agentName":"b1","projectionName":"sky","x":50.0,"y":50.0,"z":0.0}""",
                """{"event":"AgentVectorSampled","simTime":0.0,"agentName":"b1","projectionName":"sky","vx":3.0,"vy":0.0,"fx":0.0,"fy":2.0}""",
            ),
            0.0
        )
        val cmds = scene.commandsOf("vectors")
        assertEquals(2, cmds.filterIsInstance<DrawCmd.Polyline>().size, "one shaft per vector")
        assertEquals(2, cmds.filterIsInstance<DrawCmd.ArrowHead>().size, "each with a head")
        // Velocity points along +x from the agent; force along +y.
        val shafts = cmds.filterIsInstance<DrawCmd.Polyline>()
        assertTrue(shafts.any { it.points[1].first > it.points[0].first }, "a horizontal arrow")
        assertTrue(shafts.any { it.points[1].second > it.points[0].second }, "and a vertical one")
    }

    @Test
    fun anArrowIsClampedSoAFastAgentDoesNotCoverTheModel() {
        val scene = sceneOf(
            AnimationLayout(width = 100.0, height = 100.0),
            events(
                """{"event":"AgentRegistered","simTime":0.0,"agentName":"b1","agentType":"Boid"}""",
                """{"event":"AgentPositionChanged","simTime":0.0,"agentName":"b1","projectionName":"sky","x":10.0,"y":10.0,"z":0.0}""",
                """{"event":"AgentVectorSampled","simTime":0.0,"agentName":"b1","projectionName":"sky","vx":500.0,"vy":0.0,"fx":NaN,"fy":NaN}""",
            ),
            0.0
        )
        val shaft = assertNotNull(scene.commandsOf("vectors").filterIsInstance<DrawCmd.Polyline>().firstOrNull())
        val length = shaft.points[1].first - shaft.points[0].first
        assertTrue(length <= 8.0 + 1e-9, "clamped to 8 world units; got $length")
        // A NaN component means it was not captured, so no second arrow.
        assertEquals(1, scene.commandsOf("vectors").filterIsInstance<DrawCmd.Polyline>().size)
    }

    @Test
    fun overlaysAreAbsentFromAnOrdinaryTrace() {
        // The overlays are opt-in at capture time, so a normal run pays nothing and shows nothing.
        val scene = sceneOf(AnimationLayout(width = 100.0, height = 100.0), responseEvents, 3.0)
        assertEquals(null, scene.layer("flowField"))
        assertEquals(null, scene.layer("vectors"))
    }
}

/** Pins the framing rule that a wide, short world should not be pinned to the top of a tall panel. */
class ViewTransformCentringTest {

    @Test
    fun aWorldShorterThanItsViewportIsCentredVertically() {
        val world = ksl.app.animation.geom.BoundingBox(0.0, 0.0, 200.0, 20.0) // wide and short
        val view = ksl.app.animation.geom.ViewTransform.fit(world, viewWidth = 240.0, viewHeight = 240.0)
        val drawnHeight = world.height * view.scale
        val topGap = view.toScreenY(world.minY)
        val bottomGap = 240.0 - view.toScreenY(world.maxY)
        assertTrue(drawnHeight < 240.0, "the world is shorter than the viewport, or the test proves nothing")
        assertTrue(
            kotlin.math.abs(topGap - bottomGap) < 1.0,
            "leftover room must be split evenly; top=$topGap bottom=$bottomGap"
        )
    }

    @Test
    fun aWorldMatchingItsViewportIsUnaffected() {
        val world = ksl.app.animation.geom.BoundingBox(0.0, 0.0, 100.0, 100.0)
        val view = ksl.app.animation.geom.ViewTransform.fit(world, viewWidth = 200.0, viewHeight = 200.0)
        // Square world in a square viewport: nothing left over, so the corner sits at the margin.
        assertEquals(ksl.app.animation.geom.ViewTransform.DEFAULT_MARGIN, view.toScreenX(0.0), 1e-9)
        assertEquals(ksl.app.animation.geom.ViewTransform.DEFAULT_MARGIN, view.toScreenY(0.0), 1e-9)
    }

    // ── labels inside the home view ─────────────────────────────────────────────────────────────────

    /**
     * Element labels are drawn in pixels from their element, so the world's own bounds do not hold them. A
     * queue growing leftward has its head, and so its label, at the right of everything: the home view must
     * leave room for the label to be read rather than cut off at the edge, at any panel size.
     */
    @Test
    fun theHomeViewKeepsEveryLabelInsideThePicture() {
        val layout = AnimationLayout(
            width = 400.0,
            height = 200.0,
            queues = listOf(
                QueueLayoutElement("WaitingForTheLongestNamedServer", LayoutPoint(400.0, 20.0), growthDegrees = 180.0, spacing = 20.0, maxShown = 15),
                QueueLayoutElement("Left", LayoutPoint(0.0, 190.0), growthDegrees = 0.0, spacing = 20.0, maxShown = 2),
            ),
        )
        val model = ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), emptyList()))
        val builder = SceneBuilder(model)
        for ((w, h) in listOf(1200.0 to 300.0, 600.0 to 600.0, 400.0 to 200.0)) {
            val view = builder.homeView(w, h)
            val labels = builder.buildStatic().commandsOf("labels").filterIsInstance<DrawCmd.Text>()
            assertTrue(labels.isNotEmpty())
            for (label in labels) {
                val left = view.toScreenX(label.x) + label.screenOffsetX
                val right = left + label.text.length * 7.0
                val baseline = view.toScreenY(label.y) + label.screenOffsetY
                assertTrue(left >= 0.0 && right <= w, "'${label.text}' spans $left..$right in a $w-wide view")
                assertTrue(baseline - 11.0 >= 0.0 && baseline + 3.0 <= h, "'${label.text}' sits at $baseline in a $h-high view")
            }
        }
    }
}
