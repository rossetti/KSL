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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import ksl.app.animation.io.load
import ksl.app.animation.layout.validate

// The workspace and documents tools: their registration, their handlers and the helpers only they use.

/**
 * Registers the workspace and documents tools: `save_document`, `load_document`, `list_documents`, `delete_document`,
 * `get_workspace`, `set_workspace`.
 */
internal fun McpToolAdder.registerWorkspaceTools(tools: KslMcpTools) {
    val documentKeySchema = ToolSchema(
        properties = buildJsonObject {
            putJsonObject("kind") { put("type", "string"); put("description", "run | experiment | optimization | fit | layout") }
            putJsonObject("name") { put("type", "string") }
        },
        required = listOf("kind", "name"),
    )
    add(
        name = "save_document",
        description = "Save an authored document under a name so it persists across sessions and can be " +
            "reloaded/restarted — a run/experiment/optimization/fit config, or an animation layout. 'kind' " +
            "is run | experiment | optimization | fit | layout; 'content' is the document text.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("kind") { put("type", "string"); put("description", "run | experiment | optimization | fit | layout") }
                putJsonObject("name") { put("type", "string") }
                putJsonObject("content") { put("type", "string"); put("description", "The document text (JSON/TOML).") }
            },
            required = listOf("kind", "name", "content"),
        ),
        outputSchema = ToolSchema(
            properties = buildJsonObject { putJsonObject("kind") { put("type", "string") }; putJsonObject("name") { put("type", "string") }; putJsonObject("path") { put("type", "string") } },
            required = listOf("name"),
        ),
    ) { request -> tools.saveDocument(request.arguments) }

    add(
        name = "load_document",
        description = "Load a previously saved document (by kind + name) back as text — ready to submit to " +
            "run_config / experiment_config / run_optimization_config, or to render/validate for a layout.",
        inputSchema = documentKeySchema,
        outputSchema = ToolSchema(
            properties = buildJsonObject { putJsonObject("kind") { put("type", "string") }; putJsonObject("name") { put("type", "string") }; putJsonObject("content") { put("type", "string") } },
            required = listOf("content"),
        ),
    ) { request -> tools.loadDocument(request.arguments) }

    add(
        name = "list_documents",
        description = "List the saved documents (configs + layouts), optionally filtered by 'kind'.",
        inputSchema = ToolSchema(
            properties = buildJsonObject { putJsonObject("kind") { put("type", "string"); put("description", "Optional filter: run | experiment | optimization | fit | layout.") } },
            required = emptyList(),
        ),
        outputSchema = ToolSchema(
            properties = buildJsonObject { putJsonObject("documents") { put("type", "array"); put("description", "{kind, name, bytes, path}.") } },
            required = listOf("documents"),
        ),
    ) { request -> tools.listDocuments(request.arguments) }

    add(
        name = "delete_document",
        description = "Delete a saved document by kind + name.",
        inputSchema = documentKeySchema,
        outputSchema = ToolSchema(
            properties = buildJsonObject { putJsonObject("deleted") { put("type", "boolean") } },
            required = listOf("deleted"),
        ),
    ) { request -> tools.deleteDocument(request.arguments) }

    add(
        name = "get_workspace",
        description = "Report this server's KSL workspace and the directory where it writes its " +
            "reports and generated data. The server starts in the workspace saved in ~/.ksl/settings.toml, " +
            "which the other KSL apps share; the server's artifacts go under <workspace>/KSLServer/. isDefault " +
            "is true when the server is in the default workspace. Returns structuredContent {workspace, appDir, " +
            "isDefault}.",
        inputSchema = ToolSchema(properties = buildJsonObject {}, required = emptyList()),
        outputSchema = McpResultSchemas.workspace,
    ) { _ -> tools.getWorkspace() }

    add(
        name = "set_workspace",
        description = "Set this server's KSL working directory and save it to ~/.ksl/settings.toml, the " +
            "setting the other KSL apps start in (a running app keeps its own until it restarts). The " +
            "directory must already exist (this does not create it). " +
            "Within a few seconds the server offers the bundles in the new workspace's bundles/ and " +
            "<appDir>/bundles/ folders instead of the old workspace's; new runs write their output, " +
            "reports and cached results under appDir, and list_results lists the new workspace's results " +
            "(a server configured with fixed bundle, output or cache folders keeps those). A run already " +
            "cached is answered from where it was first run; pass useCache=false to run it again here. " +
            "Earlier results stay in the old workspace, found by resultId until the server restarts. Returns " +
            "structuredContent {workspace, appDir, previous}. Tell the user the new location.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("path") {
                    put("type", "string")
                    put("description", "Absolute path to an existing directory to use as the workspace.")
                }
            },
            required = listOf("path"),
        ),
        outputSchema = McpResultSchemas.workspace,
    ) { request -> tools.setWorkspace(request.arguments) }
}

/** `save_document` — save a config or layout document under a name so it survives across sessions
 *  and can be reloaded/restarted (the server analogue of the desktop apps' configs/ folder). */
fun KslMcpTools.saveDocument(arguments: JsonObject?): CallToolResult {
    val kind = arguments.string("kind")?.lowercase() ?: return toolError("missing required argument 'kind' (one of $documentKinds)")
    if (kind !in documentKinds) return toolError("unknown kind '$kind'; expected one of $documentKinds")
    val name = arguments.string("name") ?: return toolError("missing required argument 'name'")
    val content = arguments.string("content") ?: return toolError("missing required argument 'content' (the document text — a run/experiment/optimization/fit config or an animation layout)")
    val path = documentStore.save(kind, name, content)
    return result(
        "Saved $kind document '$name' at $path. Reload it with load_document(kind=\"$kind\", name=\"$name\").",
        buildJsonObject { put("kind", kind); put("name", name); put("path", path.toString()) },
    )
}

/** `load_document` — the saved content for (kind, name), ready to submit / re-render. */
fun KslMcpTools.loadDocument(arguments: JsonObject?): CallToolResult {
    val kind = arguments.string("kind") ?: return toolError("missing required argument 'kind'")
    val name = arguments.string("name") ?: return toolError("missing required argument 'name'")
    val content = documentStore.load(kind, name) ?: return toolError("no $kind document named '$name' (list them with list_documents)")
    return result(content, buildJsonObject { put("kind", kind); put("name", name); put("content", content) })
}

/** `list_documents` — the saved documents, optionally filtered by kind. */
fun KslMcpTools.listDocuments(arguments: JsonObject?): CallToolResult {
    val docs = documentStore.list(arguments.string("kind"))
    val structured = buildJsonObject {
        putJsonArray("documents") {
            docs.forEach { add(buildJsonObject { put("kind", it.kind); put("name", it.name); put("bytes", it.bytes); put("path", it.path) }) }
        }
    }
    val summary = if (docs.isEmpty()) "No saved documents." else
        "${docs.size} saved document(s):\n" + docs.joinToString("\n") { "  - [${it.kind}] ${it.name}" }
    return result(summary, structured)
}

/** `delete_document` — remove a saved document. */
fun KslMcpTools.deleteDocument(arguments: JsonObject?): CallToolResult {
    val kind = arguments.string("kind") ?: return toolError("missing required argument 'kind'")
    val name = arguments.string("name") ?: return toolError("missing required argument 'name'")
    val removed = documentStore.delete(kind, name)
    return result(
        if (removed) "Deleted $kind document '$name'." else "No $kind document named '$name' to delete.",
        buildJsonObject { put("deleted", removed) },
    )
}

/**
 * `get_workspace`: reports the server's workspace, the server's folder in it (where reports and generated data are
 * written), whether it is the default, and the user's recent workspaces and configurations from
 * `~/.ksl/settings.toml`.
 */
fun KslMcpTools.getWorkspace(): CallToolResult {
    val description = workspace.describe()
    val workspace = description.workspace
    val appDir = description.serverFolder
    val isDefault = description.isDefault
    // Shared with the Swing apps via ~/.ksl/settings.toml (most-recent first).
    val recentWorkspaces = description.recentWorkspaces
    val recentConfigurations = description.recentConfigurations
    val structured = buildJsonObject {
        put("workspace", workspace.toString())
        put("appDir", appDir.toString())
        put("isDefault", isDefault)
        putJsonArray("recentWorkspaces") { recentWorkspaces.forEach { add(it) } }
        putJsonArray("recentConfigurations") { recentConfigurations.forEach { add(it) } }
    }
    val summary = buildString {
        append("Active KSL workspace: $workspace")
        if (isDefault) append(" (the default; no workspace has been chosen)")
        appendLine()
        append("The MCP server writes reports and generated data under: $appDir")
        if (recentWorkspaces.isNotEmpty()) {
            appendLine()
            append("Recent workspaces: ${recentWorkspaces.joinToString(", ")}")
        }
        if (recentConfigurations.isNotEmpty()) {
            appendLine()
            append("Recent configurations: ${recentConfigurations.joinToString(", ")}")
        }
    }
    return result(summary, structured)
}

/**
 * `set_workspace`: moves the server to the workspace at `path` and saves it to `~/.ksl/settings.toml`, where the
 * desktop apps find it when they next start. The directory must already exist; this does not create it (as in
 * the desktop apps).
 */
fun KslMcpTools.setWorkspace(arguments: JsonObject?): CallToolResult {
    val pathStr = arguments.string("path") ?: return toolError("missing required argument 'path'")
    val path = try {
        java.nio.file.Path.of(pathStr)
    } catch (e: Exception) {
        return toolError("invalid path '$pathStr': ${e.message}")
    }
    // The server moves with it: its bundle folders, run output, cached results and saved documents follow this.
    val moved = when (val move = workspace.moveTo(path)) {
        is ksl.service.config.WorkspaceMove.Missing ->
            return toolError("path does not exist: '$pathStr'; create the directory first, then set it")
        is ksl.service.config.WorkspaceMove.NotAFolder -> return toolError("path is not a directory: '$pathStr'")
        is ksl.service.config.WorkspaceMove.Moved -> move
    }
    val previous = moved.previous.toString()
    val workspace = moved.current
    val appDir = this.workspace.serverFolderOf(workspace)
    val structured = buildJsonObject {
        put("workspace", workspace.toString())
        put("appDir", appDir.toString())
        put("previous", previous)
    }
    val summary = buildString {
        appendLine("Workspace set to: $workspace")
        appendLine("Bundles now come from ${workspace.resolve("bundles")} and ${appDir.resolve("bundles")}, picked up within a few seconds.")
        appendLine("New runs write their output, reports and cached results under: $appDir")
        appendLine("A run already cached is answered from where it was first run; useCache=false runs it again here.")
        append("(Previous workspace: $previous. Its results stay there, found by resultId until the server restarts.)")
        if (!moved.saved) {
            appendLine()
            append("The choice could not be saved to ~/.ksl/settings.toml, so only this server moved; the other KSL apps keep their workspace.")
        }
    }
    return result(summary, structured)
}
