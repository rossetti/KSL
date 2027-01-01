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
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package ksl.server.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// The getting started tools: their registration, their handlers and the helpers only they use.

/** Registers the getting started tools: `get_started`. */
internal fun McpToolAdder.registerGettingStartedTools(tools: KslMcpTools) {
    // get_started heads the tool list on purpose — the "start here" entry point a model can
    // call when the user is vague, so orientation is reachable by push, not only by prompt.
    add(
        name = "get_started",
        description = "Start here. What this KSL server can do and how to ask — routes you to the " +
            "right workflow (run / experiment / optimize / fit / generate). Call this when the user " +
            "is unsure what to do, says 'help', or asks what's possible.",
        inputSchema = ToolSchema(properties = buildJsonObject {}, required = emptyList()),
        outputSchema = McpResultSchemas.bundles,
    ) { _ -> tools.getStarted() }
}

/** `get_started` — the turn-one orientation tool: what the server can do, how to ask, and the
 *  live catalog. The text is single-sourced from [KslMcpPrompts.getStartedGuidance] (which the
 *  get_started prompt also uses) so guidance stays consistent; structuredContent carries the
 *  catalog so a client can machine-read it too. */
fun KslMcpTools.getStarted(): CallToolResult {
    val bundles = availableBundles()
    val structured = buildJsonObject {
        put("bundles", json.parseToJsonElement(json.encodeToString(bundles)))
    }
    return result(KslMcpPrompts.getStartedGuidance(bundles), structured)
}
