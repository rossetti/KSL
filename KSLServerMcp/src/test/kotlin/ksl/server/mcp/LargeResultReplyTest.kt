package ksl.server.mcp

import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.datetime.Clock
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import ksl.service.capability.run.BundleRegistry
import ksl.service.store.ArtifactStore
import ksl.service.store.ResultKind
import ksl.service.store.ResultStore
import ksl.service.store.StoredResult
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A large batch's reply stays small enough to deliver. A batch of ten scenarios with hundreds of responses
 * and thousands of replications produced a 68 MB reply, which the connection did not survive: the reply
 * carried every replication's value, and every statistic of every scenario inline. A reply now carries the
 * statistics only, and when even those are too many it carries the batch's outline with links, leaving the
 * detail to the drill-down tools.
 */
class LargeResultReplyTest {

    private lateinit var registry: BundleRegistry
    private lateinit var tools: KslMcpTools
    private lateinit var store: ResultStore

    @BeforeTest
    fun setUp() {
        registry = TestBundles.registry()
        val root = Files.createTempDirectory("mcp-large-result")
        store = ResultStore(root)
        tools = KslMcpTools(registry, store, ArtifactStore(root))
    }

    @AfterTest
    fun tearDown() {
        tools.close()
        registry.close()
    }

    /** Ten scenarios of [responses] responses and [reps] replications, with a database among its artifacts. */
    private fun storeBatch(id: String, responses: Int, reps: Int) {
        store.put(
            StoredResult(
                resultId = id, kind = ResultKind.RUN, createdAt = Clock.System.now(),
                request = buildJsonObject { put("model", "Big") },
                payload = buildJsonObject {
                    put("type", "batch")
                    putJsonObject("summary") { put("modelIdentifier", "Big") }
                    putJsonArray("items") {
                        repeat(10) { s ->
                            add(buildJsonObject {
                                put("itemName", "Scenario$s")
                                putJsonArray("responses") {
                                    repeat(responses) { r ->
                                        add(buildJsonObject {
                                            put("name", "Response$r"); put("count", reps.toDouble()); put("average", r + 0.5)
                                            put("stdDev", 1.0); put("stdErr", 0.1); put("halfWidth", 0.2); put("confLevel", 0.95)
                                            put("min", 0.0); put("max", 9.0)
                                        })
                                    }
                                }
                                putJsonObject("replicationObservations") {
                                    repeat(responses) { r -> putJsonArray("Response$r") { repeat(reps) { add(it * 0.001) } } }
                                }
                                put("numReplications", reps)
                            })
                        }
                    }
                    putJsonArray("artifacts") {
                        add(buildJsonObject {
                            put("name", "Big.db"); put("mediaType", "application/vnd.sqlite3"); put("path", "/tmp/Big.db")
                            put("url", "http://127.0.0.1:3001/results/$id/artifacts/Big.db")
                        })
                    }
                },
            )
        )
    }

    private fun replyBytes(r: io.modelcontextprotocol.kotlin.sdk.types.CallToolResult): Int =
        r.content.filterIsInstance<TextContent>().sumOf { it.text.length } + (r.structuredContent?.toString()?.length ?: 0)

    @Test
    fun aLargeBatchRepliesWithItsOutlineAndLinks() {
        storeBatch("big", responses = 338, reps = 200)
        val reply = tools.getResult(buildJsonObject { put("resultId", "big") })
        assertTrue(replyBytes(reply) < KslMcpTools.MAX_INLINE_RESULT_CHARS * 2, "the reply is ${replyBytes(reply)} characters")
        assertFalse("replicationObservations" in reply.structuredContent.toString())
        val structured = reply.structuredContent!!
        assertEquals(true, structured["truncated"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(10, structured["items"]!!.jsonArray.size, "every scenario is still named")
        val link = reply.content.filterIsInstance<ResourceLink>().single()
        assertEquals("http://127.0.0.1:3001/results/big/artifacts/Big.db", link.uri)
        // The detail is a call away, one scenario at a time.
        val point = tools.getDesignPoint(buildJsonObject { put("resultId", "big"); put("index", 3) })
        assertEquals(338, point.structuredContent!!["responses"]!!.jsonArray.size)
        assertFalse("replicationObservations" in point.structuredContent.toString())
    }

    @Test
    fun aSmallBatchStillRepliesInFullWithoutTheReplicationValues() {
        storeBatch("small", responses = 5, reps = 200)
        val reply = tools.getResult(buildJsonObject { put("resultId", "small") })
        val structured = reply.structuredContent!!
        assertEquals(null, structured["truncated"])
        assertEquals(5, structured["items"]!!.jsonArray[0].jsonObject["responses"]!!.jsonArray.size)
        assertFalse("replicationObservations" in structured.toString())
    }
}
