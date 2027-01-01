package ksl.server.mcp

import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import ksl.animation.AnimationEvent
import ksl.animation.TraceFileReader
import ksl.service.capability.run.BundleRegistry
import ksl.service.store.ArtifactStore
import ksl.service.store.ResultStore
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The animation tools on a traced run. `render_animation_frames` draws it at chosen moments, spread evenly by
 * default or at given times, saved as the run's artifacts with the first few returned inline; a frame shows the
 * queue as it was then. `get_trace_facts` reports what the trace says, such as when the queue was longest.
 */
class McpAnimationFramesTest {

    private lateinit var registry: BundleRegistry
    private lateinit var tools: KslMcpTools
    private lateinit var resultId: String

    @BeforeTest
    fun setUp() = runBlocking {
        registry = TestBundles.registry()
        val root = Files.createTempDirectory("mcp-frames")
        tools = KslMcpTools(registry, ResultStore(root), ArtifactStore(root, "http://127.0.0.1:3001"))
        resultId = tools.runModel(buildJsonObject {
            put("bundleId", "ksl.examples.mm1"); put("modelId", "MM1")
            put("numberOfReplications", 1); put("lengthOfReplication", 200.0); put("tracing", true)
        }).structuredContent!!["resultId"]!!.jsonPrimitive.content
    }

    @AfterTest
    fun tearDown() {
        tools.close()
        registry.close()
    }

    private fun framePaths(): List<Path> =
        tools.getArtifacts(buildJsonObject { put("resultId", resultId) }).structuredContent!!["artifacts"]!!.jsonArray
            .map { it.jsonObject }.filter { it["name"]!!.jsonPrimitive.content.startsWith("frames/") }
            .map { Path.of(it["path"]!!.jsonPrimitive.content) }

    @Test
    fun framesAreSpreadEvenlyOverTheRun() {
        val reply = tools.renderAnimationFrames(buildJsonObject { put("resultId", resultId); put("count", 4) })
        assertEquals(false, reply.isError ?: false, reply.content.toString())
        val sc = reply.structuredContent!!
        val frames = sc["frames"]!!.jsonArray.map { it.jsonObject }
        assertEquals(4, frames.size)
        val times = frames.map { it["time"]!!.jsonPrimitive.content.toDouble() }
        val range = sc["timeRange"]!!.jsonObject
        assertEquals(range["start"]!!.jsonPrimitive.content.toDouble(), times.first())
        assertEquals(range["end"]!!.jsonPrimitive.content.toDouble(), times.last())
        assertEquals(times.sorted(), times)
        assertEquals(KslMcpTools.MAX_INLINE_FRAMES, reply.content.filterIsInstance<ImageContent>().size)
        assertEquals(4, framePaths().size)
        val links = reply.content.filterIsInstance<ResourceLink>()
        assertEquals(frames.map { it["url"]!!.jsonPrimitive.content }, links.map { it.uri }, "every frame as a link")
    }

    /** The moment the queue was longest, read from the run's own trace. */
    private fun busiestTime(): Double {
        val atf = framelessArtifacts().first { it.toString().endsWith(".atf") }
        return TraceFileReader.readAll(atf).second
            .filterIsInstance<AnimationEvent.QueueLengthChanged>()
            .maxBy { it.length }.simTime
    }

    private fun framelessArtifacts(): List<Path> =
        tools.getArtifacts(buildJsonObject { put("resultId", resultId) }).structuredContent!!["artifacts"]!!.jsonArray
            .map { Path.of(it.jsonObject["path"]!!.jsonPrimitive.content) }

    @Test
    fun aFrameShowsTheQueueAsItWasThen() {
        val busy = busiestTime()
        tools.renderAnimationFrames(buildJsonObject {
            put("resultId", resultId); putJsonArray("times") { add(0.0); add(busy) }
        })
        val (empty, full) = framePaths().sorted().map { ImageIO.read(it.toFile()) }
        var differ = 0
        for (y in 0 until empty.height) for (x in 0 until empty.width) {
            if (empty.getRGB(x, y) != full.getRGB(x, y)) differ++
        }
        assertTrue(differ > 50, "the queue at t=$busy differs from the empty one at the start ($differ pixels differ)")
    }

    @Test
    fun framesAreDrawnAtTheTimesAskedAndReplaceThePreviousSet() {
        tools.renderAnimationFrames(buildJsonObject { put("resultId", resultId); put("count", 5) })
        val reply = tools.renderAnimationFrames(buildJsonObject {
            put("resultId", resultId); putJsonArray("times") { add(10.0); add(50.0) }
        })
        val times = reply.structuredContent!!["frames"]!!.jsonArray.map { it.jsonObject["time"]!!.jsonPrimitive.content.toDouble() }
        assertEquals(listOf(10.0, 50.0), times)
        assertEquals(2, framePaths().size, "the folder holds the latest set only")
    }

    @Test
    fun theTraceFactsGiveTheQueuesPeakAndWhen() {
        val sc = tools.getTraceFacts(buildJsonObject { put("resultId", resultId) }).structuredContent!!
        val queue = sc["queues"]!!.jsonArray.single().jsonObject
        assertEquals("WaitingQ", queue["name"]!!.jsonPrimitive.content)
        assertEquals(4, queue["peak"]!!.jsonPrimitive.content.toInt())
        assertEquals(busiestTime(), queue["peakTime"]!!.jsonPrimitive.content.toDouble())
        val run = sc["run"]!!.jsonObject
        assertEquals(1, run["replications"]!!.jsonPrimitive.content.toInt())
        assertTrue(run["end"]!!.jsonPrimitive.content.toDouble() > 190.0)
    }

    @Test
    fun aTimeOutsideTheRunIsRefused() {
        val reply = tools.renderAnimationFrames(buildJsonObject {
            put("resultId", resultId); putJsonArray("times") { add(5000.0) }
        })
        assertEquals(true, reply.isError)
    }

    @Test
    fun aViewOfTheLayoutIsDrawnAndJudgedAsItShowsIt() {
        val proposed = tools.autoLayout(buildJsonObject {
            put("bundleId", "ksl.examples.mm1"); put("modelId", "MM1"); put("resultId", resultId); put("format", "toml")
        })
        assertEquals(false, proposed.isError ?: false, proposed.content.toString())
        val auto = (proposed.content.first() as io.modelcontextprotocol.kotlin.sdk.types.TextContent).text
        val document = ksl.app.animation.layout.LayoutDocument.parse(auto)
        val members = document.layout.queues.map { """{"kind":"queue","name":"${it.queueName}"}""" } +
            document.layout.resources.map { """{"kind":"resource","name":"${it.resourceName}"}""" }
        val edited = tools.editAnimationLayout(buildJsonObject {
            put("layout", auto)
            put("operations", kotlinx.serialization.json.Json.parseToJsonElement(
                """[{"op":"area","name":"Server","members":[${members.joinToString()}]},
                    {"op":"view","name":"Collapsed","collapsedAreas":["Server"]}]"""
            ))
        })
        assertEquals(false, edited.isError ?: false, edited.content.toString())
        val layout = edited.structuredContent!!["layout"]!!.jsonPrimitive.content
        val busy = busiestTime()

        fun frameAt(view: String?, with: String = layout): java.awt.image.BufferedImage {
            val reply = tools.renderAnimationFrames(buildJsonObject {
                put("resultId", resultId); put("layout", with); putJsonArray("times") { add(busy) }
                view?.let { put("view", it) }
            })
            assertEquals(false, reply.isError ?: false, reply.content.toString())
            return ImageIO.read(framePaths().single().toFile())
        }
        val whole = frameAt(null) // the home view is the first listed, Collapsed
        val collapsed = frameAt("Collapsed")
        fun differing(a: java.awt.image.BufferedImage, b: java.awt.image.BufferedImage): Int {
            var n = 0
            for (y in 0 until minOf(a.height, b.height)) for (x in 0 until minOf(a.width, b.width)) if (a.getRGB(x, y) != b.getRGB(x, y)) n++
            return n
        }
        assertEquals(0, differing(whole, collapsed), "without a view the frames show the home view")
        assertTrue(differing(frameAt(null, auto), collapsed) > 500, "the collapsed area is drawn as a block, not as the server and its queue")

        val unknown = tools.renderAnimationFrames(buildJsonObject { put("resultId", resultId); put("layout", layout); put("view", "Nope") })
        assertEquals(true, unknown.isError)
        assertTrue("Collapsed" in unknown.content.toString(), "the refusal names the views there are")

        val windowed = tools.editAnimationLayout(buildJsonObject {
            put("layout", layout)
            put("operations", kotlinx.serialization.json.Json.parseToJsonElement("""[{"op":"view","name":"Collapsed","start":20,"end":60}]"""))
        }).structuredContent!!["layout"]!!.jsonPrimitive.content
        val spread = tools.renderAnimationFrames(buildJsonObject { put("resultId", resultId); put("layout", windowed); put("count", 3) })
        assertEquals(false, spread.isError ?: false, spread.content.toString())
        val times = spread.structuredContent!!["frames"]!!.jsonArray.map { it.jsonObject["time"]!!.jsonPrimitive.content.toDouble() }
        assertEquals(listOf(20.0, 40.0, 60.0), times, "frames are spread over the view's part of the run")
        val late = tools.renderAnimationFrames(buildJsonObject {
            put("resultId", resultId); put("layout", windowed); putJsonArray("times") { add(100.0) }
        })
        assertEquals(true, late.isError, "a time outside the view's part of the run is refused")

        val page = tools.renderAnimationHtml(buildJsonObject { put("resultId", resultId); put("layout", layout); put("view", "Nope") })
        assertEquals(true, page.isError)
        assertTrue("no view named" in page.content.toString(), page.content.toString())

        val checked = tools.checkAnimationLayout(buildJsonObject { put("layout", layout); put("resultId", resultId); put("view", "Collapsed") })
        assertEquals(false, checked.isError ?: false, checked.content.toString())
        val badView = tools.checkAnimationLayout(buildJsonObject { put("layout", layout); put("view", "Nope") })
        assertEquals(true, badView.isError)
    }

    @Test
    @org.junit.jupiter.api.DisplayName("a page asked for a view of a layout that does not read says the layout does not read")
    fun aViewOfAnUnreadableLayoutReportsTheLayout() {
        val page = tools.renderAnimationHtml(buildJsonObject {
            put("resultId", resultId); put("layout", "{\"queues\": [ }"); put("view", "Collapsed")
        })
        assertEquals(true, page.isError)
        assertFalse("no view named" in page.content.toString(), "the parse failure read as a missing view: ${page.content}")
        assertTrue("(code unreadable)" in page.content.toString(), "the reply does not say the layout is unreadable: ${page.content}")
    }

    @Test
    fun theFramesThePageAndTheCheckTakeAProjection() {
        val busy = busiestTime()
        fun frame(projection: String?): java.awt.image.BufferedImage {
            val reply = tools.renderAnimationFrames(buildJsonObject {
                put("resultId", resultId); putJsonArray("times") { add(busy) }
                projection?.let { put("projection", it) }
            })
            assertEquals(false, reply.isError ?: false, reply.content.toString())
            return ImageIO.read(framePaths().single().toFile())
        }
        val plan = frame(null)
        val asPlan = frame("plan")
        val corner = frame("isometric")
        fun differing(a: java.awt.image.BufferedImage, b: java.awt.image.BufferedImage): Int {
            var n = 0
            for (y in 0 until minOf(a.height, b.height)) for (x in 0 until minOf(a.width, b.width)) if (a.getRGB(x, y) != b.getRGB(x, y)) n++
            return n
        }
        assertEquals(0, differing(plan, asPlan), "plan is the default with no views")
        assertTrue(differing(plan, corner) > 500, "isometric draws the run from above a corner")

        for (call in listOf<(kotlinx.serialization.json.JsonObject) -> io.modelcontextprotocol.kotlin.sdk.types.CallToolResult>(
            { tools.renderAnimationFrames(it) }, { tools.renderAnimationHtml(it) }, { tools.checkAnimationLayout(it) },
        )) {
            val bad = call(buildJsonObject { put("resultId", resultId); put("projection", "oblique") })
            assertEquals(true, bad.isError)
            assertTrue("'projection' must be \"plan\" or \"isometric\"" in bad.content.toString(), bad.content.toString())
        }
    }
}
