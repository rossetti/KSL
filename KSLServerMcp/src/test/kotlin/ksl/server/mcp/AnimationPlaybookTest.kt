package ksl.server.mcp

import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import ksl.service.capability.run.BundleRegistry
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The polishing playbook the server serves is the guide in docs/animations, is reached from get_started, and
 * names only tools the server has, so the guide and the server cannot drift apart.
 */
class AnimationPlaybookTest {

    private val guide: String = Files.readString(
        listOf(Path.of("..", "docs"), Path.of("docs")).first { Files.isDirectory(it) }.resolve("animations/polishing-playbook.md")
    )

    @Test
    fun theServedPlaybookIsTheGuide() {
        assertEquals(guide, KslMcpPrompts.animationPlaybook)
        KslMcpTools(BundleRegistry.empty()).use { tools ->
            assertEquals(guide, (tools.getAnimationPlaybook().content.single() as TextContent).text)
        }
        assertTrue(guide in KslMcpPrompts.polishGuidance("b", "m"))
    }

    @Test
    fun getStartedLeadsToIt() {
        val text = KslMcpPrompts.getStartedGuidance(emptyList())
        assertTrue("polish_an_animation" in text && "get_animation_playbook" in text)
    }

    @Test
    fun everyToolTheGuideNamesExists() {
        val mcp = guide.substringAfter("## Doing this over MCP").substringBefore("\n## ")
        val named = Regex("`([a-z]+(?:_[a-z]+)+)`").findAll(mcp).map { it.groupValues[1] }.toSet()
        assertTrue(named.size >= 10, "the MCP section names the tools of the loop: $named")
        assertEquals(emptySet(), named - McpToolBehaviour.names, "tools the guide names that the server lacks")
    }
}
