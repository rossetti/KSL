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
}
