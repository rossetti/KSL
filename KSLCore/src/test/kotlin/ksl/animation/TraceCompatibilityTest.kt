package ksl.animation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 *  The trace format grows by defaulted fields and new event types. A reader must therefore ignore a
 *  field it does not know and skip an event type it does not know, or every addition breaks every
 *  older reader; and a trace written before the additions must still decode.
 */
class TraceCompatibilityTest {

    @Test
    fun anUnknownFieldIsIgnoredAndAnUnknownEventTypeIsSkipped() {
        val trace = Files.createTempFile("compat", ".atf")
        try {
            Files.writeString(
                trace,
                AnimationTraceHeader(baseTimeUnit = "MINUTE").encodeToLine() + "\n" +
                    """{"event":"ReplicationStarted","simTime":0.0,"replicationNumber":1,"aFieldFromTheFuture":42}""" + "\n" +
                    """{"event":"AnEventFromTheFuture","simTime":1.0,"whatever":"x"}""" + "\n" +
                    """{"event":"ReplicationEnded","simTime":2.0,"replicationNumber":1}""" + "\n"
            )
            val (_, events) = TraceFileReader.readAll(trace)
            assertEquals(2, events.size)
            val reader = TraceFileReader(Files.newBufferedReader(trace))
            reader.use {
                it.readHeader()
                it.events().toList()
                assertEquals(1, it.numSkippedUnknownEvents)
            }
        } finally {
            Files.deleteIfExists(trace)
        }
    }

    @Test
    fun aMalformedLineStillFails() {
        val trace = Files.createTempFile("malformed", ".atf")
        try {
            Files.writeString(trace, AnimationTraceHeader().encodeToLine() + "\n" + "{not json\n")
            assertThrows(Exception::class.java) { TraceFileReader.readAll(trace) }
        } finally {
            Files.deleteIfExists(trace)
        }
    }

    @Test
    fun aGuidedPathTraceWrittenByR17StillDecodes() {
        val resource: Path = Paths.get(javaClass.getResource("/animation/r17-simpleagv.atf.gz")!!.toURI())
        val (header, events) = TraceFileReader.readAll(resource)
        assertEquals(1, header.formatVersion)
        val def = events.filterIsInstance<AnimationEvent.GuidedPathDefined>().single()
        // Fields added after R1.7 take their defaults.
        assertTrue(def.transporters.isEmpty())
        assertTrue(def.spaceName == null)
        assertTrue(events.filterIsInstance<AnimationEvent.GuidedTransporterMoved>().isNotEmpty())
    }

    @Test
    fun linesWrittenByR19DecodeWithTheNewFieldsDefaulted() {
        val moveStarted = AnimationEvent.decodeFromLine(
            """{"event":"MoveStarted","simTime":1.0,"entityId":7,"fromX":0.0,"fromY":0.0,"toX":3.0,"toY":4.0,""" +
                """"velocity":1.0,"duration":5.0,"arrivalTime":6.0,"fromZ":0.0,"toZ":0.0,""" +
                """"fromLocationName":"A","toLocationName":"B"}"""
        ) as AnimationEvent.MoveStarted
        assertTrue(moveStarted.waypoints.isEmpty())
        assertEquals(null, moveStarted.spatialModelName)
        assertEquals(null, moveStarted.fromGeo)
        assertEquals(null, moveStarted.toGeo)

        val moveCompleted = AnimationEvent.decodeFromLine(
            """{"event":"MoveCompleted","simTime":6.0,"entityId":7,"toX":3.0,"toY":4.0,"toZ":0.0}"""
        ) as AnimationEvent.MoveCompleted
        assertEquals(AnimationEvent.MoveCompleted(6.0, 7L, 3.0, 4.0), moveCompleted)

        val moved = AnimationEvent.decodeFromLine(
            """{"event":"SpatialElementMoved","simTime":1.0,"name":"Cart","fromX":0.0,"fromY":0.0,"fromZ":0.0,""" +
                """"toX":3.0,"toY":4.0,"toZ":0.0,"velocity":1.0,"duration":5.0,"arrivalTime":6.0,""" +
                """"fromLocationName":"A","toLocationName":"B","mode":"EMPTY","carriedEntityId":null,"carriedEntityType":null}"""
        ) as AnimationEvent.SpatialElementMoved
        assertTrue(moved.waypoints.isEmpty())
        assertEquals(null, moved.spatialModelName)

        val moveEnded = AnimationEvent.decodeFromLine(
            """{"event":"SpatialElementMoveCompleted","simTime":6.0,"name":"Cart","toX":3.0,"toY":4.0,"toZ":0.0}"""
        ) as AnimationEvent.SpatialElementMoveCompleted
        assertEquals(AnimationEvent.SpatialElementMoveCompleted(6.0, "Cart", 3.0, 4.0), moveEnded)

        val space = AnimationEvent.decodeFromLine(
            """{"event":"SpaceDefined","simTime":0.0,"name":"grid","kind":"Grid","cols":8,"rows":6,"cellSize":1.0,""" +
                """"xMin":0.0,"xMax":0.0,"yMin":0.0,"yMax":0.0,"torus":false}"""
        ) as AnimationEvent.SpaceDefined
        assertEquals("", space.units)
    }

    @Test
    fun linesWrittenByR110DecodeWithTheTraceAdditionsDefaulted() {
        val moveCompleted = AnimationEvent.decodeFromLine(
            """{"event":"MoveCompleted","simTime":6.0,"entityId":7,"toX":3.0,"toY":4.0,"toZ":0.0,"spatialModelName":null,"toGeo":null}"""
        ) as AnimationEvent.MoveCompleted
        assertEquals(null, moveCompleted.toLocationName)
        val moveEnded = AnimationEvent.decodeFromLine(
            """{"event":"SpatialElementMoveCompleted","simTime":6.0,"name":"Cart","toX":3.0,"toY":4.0,"toZ":0.0,"spatialModelName":null,"toGeo":null}"""
        ) as AnimationEvent.SpatialElementMoveCompleted
        assertEquals(null, moveEnded.toLocationName)
        val network = AnimationEvent.decodeFromLine(
            """{"event":"NetworkDefined","simTime":0.0,"name":"graph","nodes":[],"edges":[],"positionsProposed":true}"""
        ) as AnimationEvent.NetworkDefined
        assertEquals(false, network.directed)
        val space = AnimationEvent.decodeFromLine(
            """{"event":"SpaceDefined","simTime":0.0,"name":"grid","kind":"Grid","cols":8,"rows":6,"cellSize":1.0,""" +
                """"xMin":0.0,"xMax":0.0,"yMin":0.0,"yMax":0.0,"torus":false,"units":"CELLS"}"""
        ) as AnimationEvent.SpaceDefined
        assertEquals(Triple(0.0, 0.0, 0), Triple(space.zMin, space.zMax, space.layers))
        val field = AnimationEvent.decodeFromLine(
            """{"event":"FlowFieldDefined","simTime":0.0,"spaceName":"grid","cols":2,"rows":2,"cellSize":1.0,""" +
                """"originX":0.0,"originY":0.0,"cells":[{"col":0,"row":0,"distance":2.0}],"maxDistance":2.0}"""
        ) as AnimationEvent.FlowFieldDefined
        assertEquals(0, field.layers)
        assertEquals(0.0, field.originZ)
        assertEquals(0, field.cells.single().layer)
        val path = AnimationEvent.decodeFromLine(
            """{"event":"PlannedPath","simTime":1.0,"agentName":"D","points":[{"x":0.0,"y":0.0},{"x":5.0,"y":5.0}]}"""
        ) as AnimationEvent.PlannedPath
        assertEquals(listOf(0.0, 0.0), path.points.map { it.z })
        val vector = AnimationEvent.decodeFromLine(
            """{"event":"AgentVectorSampled","simTime":2.0,"agentName":"D","projectionName":"air","vx":1.0,"vy":2.0,"fx":3.0,"fy":4.0}"""
        ) as AnimationEvent.AgentVectorSampled
        assertTrue(vector.vz.isNaN() && vector.fz.isNaN())
        // the guide-path fixture written before the additions decodes too
        val resource: Path = Paths.get(javaClass.getResource("/animation/r17-simpleagv.atf.gz")!!.toURI())
        val (_, events) = TraceFileReader.readAll(resource)
        assertTrue(events.filterIsInstance<AnimationEvent.MoveCompleted>().all { it.toLocationName == null })
    }

    @Test
    fun theNewFieldsRoundTrip() {
        val events = listOf(
            AnimationEvent.MoveStarted(
                1.0, 7L, 0.0, 0.0, 30.0, 40.0, 10.0, 7.0, 8.0,
                fromLocationName = "A", toLocationName = "C",
                waypoints = listOf(MoveWaypoint(30.0, 0.0, 0.0, "B", 30.0)),
                spatialModelName = "L", fromGeo = GeoPoint(36.0, -94.0), toGeo = GeoPoint(34.7, -92.3)
            ),
            AnimationEvent.MoveCompleted(8.0, 7L, 30.0, 40.0, 0.0, "L", GeoPoint(34.7, -92.3)),
            AnimationEvent.SpatialModelDefined(
                0.0, "Shop", "RectangularGrid", SpaceUnits.WORLD, yDown = true, rows = 5, cols = 10,
                cellWidth = 10.0, cellHeight = 10.0, originX = 10.0, originY = 20.0, width = 100.0, height = 50.0
            ),
            AnimationEvent.SpatialModelDefined(0.0, "Plane", "Plane", SpaceUnits.WORLD),
            AnimationEvent.MoveCompleted(8.0, 7L, 30.0, 40.0, toLocationName = "C"),
            AnimationEvent.SpatialElementMoveCompleted(8.0, "Cart", 30.0, 40.0, toLocationName = "C"),
            AnimationEvent.NetworkDefined(0.0, "graph", emptyList(), emptyList(), directed = true),
            AnimationEvent.SpaceDefined(0.0, "air", "Continuous", xMax = 300.0, yMax = 300.0, zMin = 0.0, zMax = 100.0),
            AnimationEvent.SpaceDefined(0.0, "voxels", "Grid", cols = 30, rows = 30, layers = 10),
            AnimationEvent.FlowFieldDefined(
                0.0, "air", 2, 2, 10.0, 0.0, 0.0, listOf(FlowCell(0, 0, 2.0, layer = 3)), 2.0, layers = 10, originZ = 5.0
            ),
            AnimationEvent.PlannedPath(1.0, "D", listOf(PathPoint(0.0, 0.0, 5.0), PathPoint(1.0, 1.0, 85.0))),
            AnimationEvent.AgentVectorSampled(2.0, "D", "air", 1.0, 2.0, 3.0, 4.0, vz = 5.0, fz = 6.0),
            AnimationEvent.MarkerPulsed(3.0, 1.0, 2.0, z = 40.0)
        )
        for (event in events) assertEquals(event, AnimationEvent.decodeFromLine(AnimationEvent.encodeToLine(event)))
    }
}
