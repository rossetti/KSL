package ksl.server.suite

import ksl.book.search.BookSearch
import ksl.book.search.BookStore
import ksl.code.search.CodeSearch
import ksl.code.search.CodeStore
import ksl.server.mcp.KslMcpTools
import ksl.server.mcp.McpToolBehaviour
import ksl.service.capability.run.BundleRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every tool the suite serves tells a host what it does to the world (MCP tool annotations), and the table
 * that states it names no tool that does not exist. A tool without annotations would get the protocol's
 * defaults, which assume it may destroy things and reach outside the server.
 */
class ToolBehaviourTest {

    @Test
    fun everyServedToolStatesItsBehaviour() {
        val registry = BundleRegistry.empty()
        val kslTools = KslMcpTools(registry)
        try {
            val server = KslSuiteMcpServer.buildAggregatedServer(
                listOf(
                    SimMcpCapability(kslTools, registry),
                    BookMcpCapability(BookStore.instance, BookSearch(BookStore.instance)),
                    CodeMcpCapability(CodeStore.instance, CodeSearch(CodeStore.instance)),
                )
            )
            val served = server.tools.mapValues { it.value.tool.annotations }
            assertEquals(McpToolBehaviour.names, served.keys, "the table and the served tools must name the same tools")
            for ((name, a) in served) {
                checkNotNull(a) { "$name has no annotations" }
                assertEquals(false, a.openWorldHint, "$name acts only on this server's own things")
                if (a.readOnlyHint == true) assertEquals(false, a.destructiveHint, "$name only reads, so it destroys nothing")
            }
            // A few that matter most to a host deciding what to run unasked.
            assertEquals(true, served["get_result"]!!.readOnlyHint)
            assertEquals(true, served["delete_document"]!!.destructiveHint)
            assertEquals(true, served["set_workspace"]!!.destructiveHint)
            assertEquals(false, served["run_config"]!!.destructiveHint)
            // Writing a file under a name an earlier call may have used replaces it.
            assertEquals(true, served["render_animation_frames"]!!.destructiveHint)
            assertEquals(false, served["generate_variates"]!!.readOnlyHint)
            assertTrue(served.values.count { it!!.readOnlyHint == true } > served.size / 2, "most tools only read")
        } finally {
            kslTools.close()
        }
    }
}
