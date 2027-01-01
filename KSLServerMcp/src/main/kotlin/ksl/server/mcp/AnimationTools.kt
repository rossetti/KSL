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
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import ksl.animation.AnimationTraceHeader
import ksl.animation.animationInventory
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.io.load
import ksl.app.animation.layout.AnimationLayout
import ksl.app.animation.layout.LayoutDocument
import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.layout.proposedAreas
import ksl.app.animation.layout.validate
import ksl.app.animation.layout.validateAgainst
import ksl.app.animation.replay.AutoLayoutSource
import ksl.app.animation.replay.autoLayout
import ksl.app.animation.replay.buildAutoLayout
import ksl.app.animation.web.SelfContainedHtmlExporter
import ksl.app.document.Decoded
import ksl.service.store.ResultStore

// The animation tools: their registration, their handlers and the helpers only they use.

/**
 * Registers the animation tools: `auto_layout`, `validate_animation_layout`, `render_animation_layout`,
 * `get_animation_playbook`, `list_animation_layouts`, `open_animation_layout`, `save_animation_layout`,
 * `edit_animation_layout`, `check_animation_layout`, `tidy_animation_layout`, `save_layout_version`,
 * `restore_layout_version`, `get_trace_facts`, `render_animation_frames`, `render_animation_html`, `export_layout`.
 */
internal fun McpToolAdder.registerAnimationTools(tools: KslMcpTools) {
    add(
        name = "auto_layout",
        description = "Generate the richest available animation layout for a bundled model — the same 'Auto " +
            "Layout' the desktop animation app produces. With a run's captured trace (pass its resultId; the " +
            "run must have tracing on) it mines real positions, observed extent, flow-order placement, mover " +
            "homes, conveyor anchors and storages, and stamps the model's faithful obstacle/grid geometry and " +
            "located anchors; without a trace it returns the static model scaffold. 'source' is AUTO (default: " +
            "trace when available, else scaffold) or MODEL (force the scaffold). 'format' is json (default) or " +
            "toml. The layout comes with an area for each part of the model that holds what it draws, nested as " +
            "the parts are, for a viewer to outline or collapse. The text is the editable layout document; check " +
            "edits with validate_animation_layout and " +
            "preview with render_animation_layout, then render_animation_html to make it playable.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("bundleId") { put("type", "string") }
                putJsonObject("modelId") { put("type", "string") }
                putJsonObject("resultId") { put("type", "string"); put("description", "A traced run to mine (AUTO). Omit for the scaffold.") }
                putJsonObject("source") { put("type", "string"); put("description", "AUTO (default) or MODEL (force the scaffold).") }
                putJsonObject("format") { put("type", "string"); put("description", "json (default) or toml") }
            },
            required = listOf("bundleId", "modelId"),
        ),
        outputSchema = McpResultSchemas.document,
    ) { request -> tools.autoLayout(request.arguments) }

    add(
        name = "validate_animation_layout",
        description = "Validate a (possibly edited) animation layout against a model's structure: reports " +
            "unmatched queue / resource / movable-resource / response / selector bindings, each with a " +
            "nearest-name 'did you mean' hint, so a binding that would silently animate nothing is caught " +
            "at author time. Station and objectClass names are NOT checked here — they bind to a produced " +
            "trace, not static structure. It also checks the layout's layers, areas and views: names used twice, " +
            "a member the layout lacks or listed twice, an area held by one that is missing or that it holds, a " +
            "view naming a layer or area there is not, and an empty frame or part of the run. 'layout' is a JSON " +
            "or TOML AnimationLayout.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("bundleId") { put("type", "string") }
                putJsonObject("modelId") { put("type", "string") }
                putJsonObject("layout") { put("type", "string"); put("description", "A JSON or TOML AnimationLayout.") }
            },
            required = listOf("bundleId", "modelId", "layout"),
        ),
        outputSchema = McpResultSchemas.animationLayoutValidation,
    ) { request -> tools.validateAnimationLayout(request.arguments) }

    add(
        name = "render_animation_layout",
        description = "Render a proposed or edited animation layout to a static PNG preview so you can see " +
            "the placement — the propose (auto_layout) → render → look → revise " +
            "loop. Returns the image inline plus a downloadable artifact (get_artifact). Draws every placed " +
            "element at rest, as the animation app's Layout tab and the browser player draw it before a run, " +
            "with the layout's title and legend; images are not loaded, so an image is drawn as its shape or " +
            "colour. It is a static preview, not the live animation. " +
            "'layout' is a JSON or TOML AnimationLayout. The image is 1200 pixels wide with its height fitted " +
            "to the layout unless 'width' and 'height' are given. A layout styles a guide path and routes a " +
            "conveyor but does not carry the model's geometry: pass the bundleId and modelId it was made for " +
            "and the model's guide paths (with their transporters at their home bases) and conveyor cells " +
            "are drawn as a run draws them.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("layout") { put("type", "string"); put("description", "A JSON or TOML AnimationLayout.") }
                putJsonObject("bundleId") {
                    put("type", "string"); put("description", "Optional: the model's bundle, to draw its guide paths and conveyors.")
                }
                putJsonObject("modelId") {
                    put("type", "string"); put("description", "Optional: the model, to draw its guide paths and conveyors.")
                }
                putJsonObject("width") {
                    put("type", "integer"); put("description", "Optional: the image width in pixels (200 to 4000; default 1200).")
                }
                putJsonObject("height") {
                    put("type", "integer"); put("description", "Optional: the image height in pixels (200 to 4000; default fitted to the layout).")
                }
            },
            required = listOf("layout"),
        ),
        outputSchema = McpResultSchemas.artifacts,
    ) { request -> tools.renderAnimationLayout(request.arguments) }

    // ----- a model's working layouts: the file the animation app opens, edited turn by turn -----

    fun modelName(desc: String) = buildJsonObject { put("type", "string"); put("description", desc) }
    val modelAndLayout = buildJsonObject {
        put("model", modelName("The model's own name, the modelName describe_model reports (often not its id in the bundle), as the animation app names its folder: <workspace>/KSLAnimation/<model>/layouts."))
        put("name", modelName("The layout's name, without .lay.toml: one file name, not starting with '.'."))
    }

    add(
        name = "get_animation_playbook",
        description = "The guide to polishing a model's animation layout: the loop to follow with the modeler, " +
            "the defects to fix and in what order, what each fix needs from the run, and which tools do each " +
            "step. Read it before proposing a layout.",
        inputSchema = ToolSchema(properties = buildJsonObject {}, required = emptyList()),
        outputSchema = McpResultSchemas.animationPlaybook,
    ) { tools.getAnimationPlaybook() }

    add(
        name = "list_animation_layouts",
        description = "List a model's working layouts — the files the desktop animation app opens — each with " +
            "its saved versions, most recent first.",
        inputSchema = ToolSchema(
            properties = buildJsonObject { put("model", modelAndLayout["model"]!!) },
            required = listOf("model"),
        ),
        outputSchema = McpResultSchemas.animationLayouts,
    ) { request -> tools.listAnimationLayouts(request.arguments) }

    add(
        name = "open_animation_layout",
        description = "Read a model's working layout as TOML, with the path of its file. Each turn of polishing " +
            "starts from this, because the modeler may have edited it by hand in the app since.",
        inputSchema = ToolSchema(properties = modelAndLayout, required = listOf("model", "name")),
        outputSchema = McpResultSchemas.animationLayoutText,
    ) { request -> tools.openAnimationLayout(request.arguments) }

    add(
        name = "save_animation_layout",
        description = "Make a layout (JSON or TOML, e.g. from auto_layout) a model's working layout: the file " +
            "the desktop animation app opens, and reloads when it is open. Replaces a layout of that name; " +
            "save a version first (save_layout_version) to keep the old one.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                modelAndLayout.forEach { (k, v) -> put(k, v) }
                putJsonObject("layout") { put("type", "string"); put("description", "A JSON or TOML AnimationLayout.") }
            },
            required = listOf("model", "name", "layout"),
        ),
        outputSchema = McpResultSchemas.animationLayoutSaved,
    ) { request -> tools.saveAnimationLayout(request.arguments) }

    add(
        name = "edit_animation_layout",
        description = "Change a layout one named edit at a time, all or none: a list where one edit names " +
            "something the layout lacks changes nothing. Give 'model' and 'name' to edit a working layout in " +
            "place (the app reloads it), or 'layout' text to get the edited text back. The reply lists what each " +
            "edit changed, which is the account to give the modeler. Each operation is an object with 'op':\n" +
            "- move {kind, name, x, y}; add {kind, name, x, y}; remove {kind, name}\n" +
            "- label {kind, name, text, dx, dy, visible, valueDx, valueDy, valueVisible}: retitle, nudge or hide\n" +
            "- queue {name, growthDegrees, spacing, maxShown}; resource {name, size, showValue}\n" +
            "- storage {name, style (progress_belt, packed_region, line, pile, count), width, height, " +
            "growthDegrees, spacing, maxShown, capacity, byType, label}\n" +
            "- display {name, display (value, bar, plot, summary, histogram), x, y, discrete}\n" +
            "- entityStyle {type, shape (circle, square, triangle, diamond, image), color, size, image}\n" +
            "- stateColor {state, color}; processColor {process, color}; canvas {width, height}; title {title}\n" +
            "- bar {name, maxValue, color, width, height}; plot {name, color, window, width, height}: a response " +
            "already shown that way\n" +
            "- caption {text, x, y, fontSize, color}: text drawn on the layout; clock {x, y, label, format, fontSize}\n" +
            "- mover {name, color}; transporter {name, color}; route {from, to}: a straight route between two " +
            "placed locations or stations\n" +
            "kind is queue, resource, station, location, response, counter or movable_resource; move and " +
            "remove also take storage. A field left out keeps its value. Colours are #rrggbb.\n" +
            "Layers, areas and views, for a viewer to hide, collapse and frame parts of a large layout. A member is " +
            "{kind, name} with kind queue, resource, station, location, storage, conveyor, mover, guide_path, " +
            "transporter, entity_type, route, space, background, clock, bar, plot, value, summary or histogram (a " +
            "background shape or clock is named by its place in its list, from 0); a rectangle is {minX, minY, " +
            "maxX, maxY}:\n" +
            "- layer {name, members, visible}: members join it and leave any other layer; layers draw in order\n" +
            "- area {name, members, parent, boundary, title, outlined}: likewise for areas; an area held by another " +
            "names it as parent; a collapsed area is drawn as a block with its title and entity count\n" +
            "- view {name, frame, area, hiddenLayers, collapsedAreas, start, end, projection, corner}: what a " +
            "viewer shows; it frames its frame, else its area; the first view is the home view. projection is " +
            "plan (from above, the default) or isometric (from above one corner, things standing up); corner is " +
            "south-east (the default), north-east, north-west or south-west, for an isometric view only\n" +
            "- takeOut {members}; removeLayer {name}; removeArea {name}; removeView {name}\n" +
            "- appearance {kind, name, height, rotation, asset, idleAsset, busyAsset, failedAsset, inactiveAsset}: " +
            "how tall a member is (world units), the way it faces (degrees from the x axis toward y, clockwise on " +
            "screen; the whole element turns about its position with its parts, a mover faces it until it first " +
            "moves) and the 3D model that stands for it (the per-state models are for a resource). Height: " +
            "resource, station, storage, mover, transporter, entity_type. Rotation: resource, station, storage, " +
            "mover, and a background image. Asset: resource, station, mover, transporter, entity_type. Null clears " +
            "a value\n" +
            "- worldScale {metres}: the length of one layout unit in metres; null removes it\n" +
            "Removing an element takes it out of its layer and area, and drops its appearance.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                modelAndLayout.forEach { (k, v) -> put(k, v) }
                putJsonObject("layout") { put("type", "string"); put("description", "Instead of model and name: a JSON or TOML AnimationLayout.") }
                putJsonObject("operations") {
                    put("type", "array")
                    putJsonObject("items") { put("type", "object") }
                    put("description", "The edits, applied in order.")
                }
            },
            required = listOf("operations"),
        ),
        outputSchema = McpResultSchemas.animationLayoutEdit,
    ) { request -> tools.editAnimationLayout(request.arguments) }

    val diagnosticRun = buildJsonObject {
        put("type", "string")
        put("description", "A run captured with tracing enabled (run_model with tracing=true), to judge the layout " +
            "during the run: without one only what shows at rest is checked.")
    }
    add(
        name = "check_animation_layout",
        description = "The defects in an animation layout, judged at rest and at moments across a run: elements, " +
            "displays or labels drawn over one another, a label drawn over a resource's or storage's block, a " +
            "process that reads right to left, a queue that grows into " +
            "its resource, starts under it, or is drawn shorter or far longer than it gets, a colour that means a " +
            "state, a route travelled but not drawn, elements too small for the arrangement. Each finding has a " +
            "message for the modeler and, where one can be worked out, its fix as edit_animation_layout operations, " +
            "so any one fix can be made on its own. It also finds an area's member drawn outside the area's " +
            "boundary, and a thing inside an area that the area does not hold. Give 'model' and 'name' (a working " +
            "layout) or 'layout' text.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                modelAndLayout.forEach { (k, v) -> put(k, v) }
                putJsonObject("layout") { put("type", "string"); put("description", "Instead of model and name: a JSON or TOML AnimationLayout.") }
                put("resultId", diagnosticRun)
                putJsonObject("view") {
                    put("type", "string")
                    put("description", "Optional: the name of one of the layout's views, to judge the layout as that view " +
                        "shows it (its frame, its part of the run, without what it hides or collapses). Without it the " +
                        "whole layout is judged.")
                }
                putJsonObject("projection") {
                    put("type", "string"); put("enum", buildJsonArray { add("plan"); add("isometric") })
                    put("description", "Optional: \"isometric\" to judge the layout as the isometric view draws it, which also " +
                        "finds things hidden behind a resource's raised block; default as the view says, plan without one.")
                }
            },
            required = emptyList(),
        ),
        outputSchema = McpResultSchemas.animationLayoutCheck,
    ) { request -> tools.checkAnimationLayout(request.arguments) }

    add(
        name = "tidy_animation_layout",
        description = "Make the fixes check_animation_layout works out for a model's working layout, one at a time, " +
            "keeping each only when its defect is gone and nothing that passed before fails, then save it (the app " +
            "reloads it). The reply lists what was changed, the account to give the modeler, and what is left for a " +
            "person to decide. Save a version first (save_layout_version) so the tidy can be undone.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                modelAndLayout.forEach { (k, v) -> put(k, v) }
                put("resultId", diagnosticRun)
            },
            required = listOf("model", "name"),
        ),
        outputSchema = McpResultSchemas.animationLayoutTidy,
    ) { request -> tools.tidyAnimationLayout(request.arguments) }

    add(
        name = "save_layout_version",
        description = "Keep a named copy (a version) of a model's working layout, so it can be restored later " +
            "(\"I liked the previous one\"). Save one before each round of changes. Replaces a version of that name.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                modelAndLayout.forEach { (k, v) -> put(k, v) }
                putJsonObject("version") { put("type", "string"); put("description", "The version's name: any name of one file, not starting with '.'.") }
            },
            required = listOf("model", "name", "version"),
        ),
        outputSchema = McpResultSchemas.animationLayoutVersion,
    ) { request -> tools.saveLayoutVersion(request.arguments) }

    add(
        name = "restore_layout_version",
        description = "Make a saved version a model's working layout again, replacing the working layout (the " +
            "app reloads it). Save the current one as a version first to keep it.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                modelAndLayout.forEach { (k, v) -> put(k, v) }
                putJsonObject("version") { put("type", "string") }
            },
            required = listOf("model", "name", "version"),
        ),
        outputSchema = McpResultSchemas.animationLayoutVersion,
    ) { request -> tools.restoreLayoutVersion(request.arguments) }

    add(
        name = "get_trace_facts",
        description = "What a traced run's trace says about the run, for laying out or polishing its " +
            "animation: each resource's capacity, flow rank and queue; each queue's longest length and when " +
            "it first reached it; network stations in flow order; routes between locations; the most each " +
            "storage held; the types that move and the states agents report; and the run's span, when " +
            "something first and last happens, and its longest stretch with nothing happening. Read these " +
            "rather than guess: a machine's width follows its capacity, a queue's length its peak, and the " +
            "moments worth drawing (render_animation_frames) are when queues peak, not evenly spread times. " +
            "The run must have been captured with tracing enabled.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("resultId") { put("type", "string"); put("description", "A run captured with tracing enabled.") }
            },
            required = listOf("resultId"),
        ),
        outputSchema = McpResultSchemas.traceFacts,
    ) { request -> tools.getTraceFacts(request.arguments) }

    add(
        name = "render_animation_frames",
        description = "Draw a traced run at chosen moments, as the animation shows them: the way to see a " +
            "layout in motion (queues filling, movers travelling, displays changing) and check it without a " +
            "viewer. Give 'times' (simulated times within the run) or 'count' (default 6, at most 24, spread " +
            "evenly from start to end). Pass 'model' and 'layoutName' to draw with a working layout, or " +
            "'layout' (JSON or TOML) to draw with that; otherwise one is " +
            "proposed from the trace. The frames are saved as the run's artifacts (frames/frame-NN.png); the " +
            "first three come back inline as images and every frame as a link. Images are 1200 pixels wide " +
            "with the height fitted to the layout unless 'width' and 'height' are given. The run must have " +
            "been captured with tracing enabled.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("resultId") { put("type", "string"); put("description", "A run captured with tracing enabled.") }
                putJsonObject("times") {
                    put("type", "array"); putJsonObject("items") { put("type", "number") }
                    put("description", "Optional: the simulated times to draw (at most 24).")
                }
                putJsonObject("count") {
                    put("type", "integer"); put("description", "Optional: how many evenly spread frames when no times are given (default 6).")
                }
                putJsonObject("layout") { put("type", "string"); put("description", "Optional: a JSON or TOML AnimationLayout.") }
                putJsonObject("model") { put("type", "string"); put("description", "Optional, with layoutName: draw with this model's working layout; the model's own name, as describe_model reports it.") }
                putJsonObject("layoutName") { put("type", "string"); put("description", "Optional, with model: the working layout's name.") }
                putJsonObject("width") { put("type", "integer"); put("description", "Optional: image width in pixels (200 to 4000).") }
                putJsonObject("height") { put("type", "integer"); put("description", "Optional: image height in pixels (200 to 4000).") }
                putJsonObject("view") {
                    put("type", "string")
                    put("description", "Optional: the name of one of the layout's views to draw as it shows the layout: " +
                        "its frame, without its hidden layers, its collapsed areas as blocks. Default: the home view, " +
                        "the first listed, or the whole layout when it has no views.")
                }
                putJsonObject("projection") {
                    put("type", "string"); put("enum", buildJsonArray { add("plan"); add("isometric") })
                    put("description", "Optional: \"isometric\" to draw the frames from above one corner, with resources " +
                        "as raised blocks and moving things standing up, or \"plan\" for straight above. Default: as the " +
                        "view says, plan for a layout with no views.")
                }
            },
            required = listOf("resultId"),
        ),
        outputSchema = McpResultSchemas.frames,
    ) { request -> tools.renderAnimationFrames(request.arguments) }

    add(
        name = "render_animation_html",
        description = "Turn a captured run into ONE self-contained web page — the animation, its layout and " +
            "the player all inside a single HTML file that plays in any browser with no server and no KSL " +
            "install, so it can be mailed, posted to a course site or kept as a record. This is the payoff " +
            "step after auto_layout → validate_animation_layout → render_animation_layout: once a layout " +
            "looks right, this makes it playable. 'resultId' is a run captured with tracing enabled (it must " +
            "have produced a .atf). 'layout' is the JSON or TOML AnimationLayout to view it through — usually " +
            "the one you just polished; omit it and a layout is scaffolded from the trace. Returns a " +
            "downloadable artifact (get_artifact, name=animation.html).",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("resultId") { put("type", "string"); put("description", "A run captured with tracing enabled.") }
                putJsonObject("layout") { put("type", "string"); put("description", "A JSON or TOML AnimationLayout; omit to scaffold one from the trace.") }
                putJsonObject("title") { put("type", "string"); put("description", "Page title; defaults to the resultId.") }
                putJsonObject("autoPlay") { put("type", "string"); put("description", "\"false\" to open paused; defaults to playing.") }
                putJsonObject("view") { put("type", "string"); put("description", "Optional: the name of the layout's view the page opens on; defaults to its home view, the first listed.") }
                putJsonObject("projection") {
                    put("type", "string"); put("enum", buildJsonArray { add("plan"); add("isometric") })
                    put("description", "Optional: \"isometric\" or \"plan\", how the page draws the view; default as the view says, plan for a layout with no views.")
                }
            },
            required = listOf("resultId"),
        ),
        outputSchema = McpResultSchemas.artifacts,
    ) { request -> tools.renderAnimationHtml(request.arguments) }

    add(
        name = "export_layout",
        description = "Write an animation layout as a .lay.toml (or .lay.json) file the desktop animation app " +
            "can open directly. Unlike save_document (server document store, bare name), this writes a proper " +
            "extension-typed layout file into 'dir' — point it at the app's " +
            "<workspace>/KSLAnimation/<ModelName>/layouts/ folder to have it auto-listed. 'format' is toml " +
            "(default, the app's convention) or json.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                putJsonObject("layout") { put("type", "string"); put("description", "A JSON or TOML AnimationLayout.") }
                putJsonObject("name") { put("type", "string"); put("description", "Base file name; the .lay.toml/.lay.json suffix is added.") }
                putJsonObject("dir") { put("type", "string"); put("description", "Target directory (e.g. the app's .../KSLAnimation/<ModelName>/layouts).") }
                putJsonObject("format") { put("type", "string"); put("description", "toml (default) or json") }
            },
            required = listOf("layout", "name", "dir"),
        ),
        outputSchema = ToolSchema(
            properties = buildJsonObject { putJsonObject("path") { put("type", "string") }; putJsonObject("format") { put("type", "string") } },
            required = listOf("path"),
        ),
    ) { request -> tools.exportLayout(request.arguments) }
}

/** `auto_layout` — the richest available `AnimationLayout` for a bundled model, mirroring the desktop
 *  app's "Auto Layout": with a run's captured trace (resultId, tracing on) it mines real positions,
 *  observed extent, flow-order placement, mover homes, conveyor anchors and storages and stamps the model's
 *  faithful geometry + located anchors; otherwise the static model scaffold. 'source' is AUTO (default) or
 *  MODEL (force the scaffold). The text is the editable layout document. */
fun KslMcpTools.autoLayout(arguments: JsonObject?): CallToolResult {
    val bundleId = arguments.string("bundleId") ?: return toolError("missing required argument 'bundleId'")
    val modelId = arguments.string("modelId") ?: return toolError("missing required argument 'modelId'")
    val source = when (arguments.string("source")?.uppercase()) {
        null, "AUTO" -> AutoLayoutSource.AUTO
        "MODEL" -> AutoLayoutSource.MODEL
        else -> return toolError("'source' must be AUTO or MODEL")
    }
    val model = try {
        registry.modelProvider().provideModel(bundleId, modelId)
    } catch (e: Exception) {
        return toolError("failed to build model '$modelId' in bundle '$bundleId': ${e.message}")
    }
    // AUTO + a resultId ⇒ mine that run's captured trace; MODEL ignores it.
    val resultId = arguments.string("resultId")
    val trace = if (source == AutoLayoutSource.AUTO && resultId != null) {
        val atf = traceFileOf(resultId)
            ?: return toolError("no animation trace (.atf or .atf.gz) for result '$resultId'; re-run with tracing on " +
                "(run_model tracing=true), or omit resultId to get the model scaffold.")
        try {
            AnimationSource.load(null, atf)
        } catch (e: Exception) {
            return toolError("could not read the animation trace: ${e.message}")
        }
    } else {
        null
    }
    val layout = try {
        model.buildAutoLayout(trace, source)
    } catch (e: Exception) {
        return toolError("could not build the auto-layout for '$modelId': ${e.message}")
    }
    val toml = arguments.string("format")?.equals("toml", ignoreCase = true) == true
    // With the areas the model's structure suggests: one for each part that holds drawn things.
    val proposed = LayoutPresentation(areas = model.proposedAreas(layout))
    val encoded = LayoutDocument(layout, proposed).encode(toml)
    val structured = buildJsonObject {
        put("documentType", "AnimationLayout")
        put("source", if (trace != null) "trace" else "scaffold")
        if (toml) {
            put("format", "toml")
        } else {
            (runCatching { json.parseToJsonElement(encoded) }.getOrNull() as? JsonObject)?.let { put("document", it) }
        }
    }
    return result(encoded, structured)
}

/** `validate_animation_layout` — validate a (possibly LLM-edited) `AnimationLayout` against a
 *  model's structure. Reports unmatched queue / resource / movable-resource / response / selector
 *  bindings, each with a nearest-name "did you mean" hint. Station and objectClass names are NOT
 *  checked here — those bind to a produced trace, not static structure. */
fun KslMcpTools.validateAnimationLayout(arguments: JsonObject?): CallToolResult {
    val bundleId = arguments.string("bundleId") ?: return toolError("missing required argument 'bundleId'")
    val modelId = arguments.string("modelId") ?: return toolError("missing required argument 'modelId'")
    val layoutText = arguments.string("layout")
        ?: return toolError("missing required argument 'layout' (a JSON or TOML AnimationLayout)")
    val model = try {
        registry.modelProvider().provideModel(bundleId, modelId)
    } catch (e: Exception) {
        return toolError("failed to build model '$modelId' in bundle '$bundleId': ${e.message}")
    }
    val document = parseDocument(layoutText) { return it }
    val layout = document.layout
    val report = layout.validateAgainst(model)
    val presentationIssues = document.presentation.validate(layout)
    val valid = report.isValid && presentationIssues.isEmpty()
    val structured = buildJsonObject {
        put("isValid", valid)
        putJsonArray("issues") {
            report.issues.forEach { issue ->
                add(buildJsonObject {
                    put("kind", issue.kind.name); put("name", issue.name); put("message", issue.message)
                })
            }
        }
        putJsonArray("presentationIssues") {
            presentationIssues.forEach { issue ->
                add(buildJsonObject { put("problem", issue.problem.name); put("message", issue.message) })
            }
        }
    }
    val summary = buildString {
        if (valid) append("Animation layout is valid — every checked binding matches a model element.")
        if (!report.isValid) {
            append("Animation layout has ${report.issues.size} unmatched binding(s):\n")
            append(report.issues.joinToString("\n") { "  - [${it.kind}] ${it.message}" })
        }
        if (presentationIssues.isNotEmpty()) {
            if (!report.isValid) append("\n")
            append("Its layers, areas, views, appearances or world scale have ${presentationIssues.size} issue(s):\n")
            append(presentationIssues.joinToString("\n") { "  - ${it.message}" })
        }
    }
    return result(summary, structured)
}

/** `render_animation_layout` — render a (proposed or edited) AnimationLayout to a static PNG preview,
 *  returned inline as an image (so the model can see it) plus a downloadable artifact — the
 *  propose → render → look → revise loop. */
fun KslMcpTools.renderAnimationLayout(arguments: JsonObject?): CallToolResult {
    val layoutText = arguments.string("layout")
        ?: return toolError("missing required argument 'layout' (a JSON or TOML AnimationLayout)")
    val document = parseDocument(layoutText) { return it }
    val layout = document.layout
    // A guide path's geometry and a conveyor's cells are the model's, not the layout's; with a model named,
    // draw them as a run would.
    val bundleId = arguments.string("bundleId")
    val modelId = arguments.string("modelId")
    val widthPx = arguments.double("width")?.roundToInt()
    val heightPx = arguments.double("height")?.roundToInt()
    val modelEvents = if (bundleId != null && modelId != null) {
        val model = try {
            registry.modelProvider().provideModel(bundleId, modelId)
        } catch (e: Exception) {
            return toolError("failed to build model '$modelId' in bundle '$bundleId': ${e.message}")
        }
        val inventory = model.animationInventory()
        ksl.app.animation.replay.conveyorDefinedEvents(inventory.conveyorInfos) +
            ksl.app.animation.replay.guidedPathPreviewEvents(inventory.guidedPaths)
    } else emptyList()
    // A standalone render (no run) — key the artifact by the layout's content hash (and the model drawn with it).
    val resultId = "layout-" + ResultStore.sha256(
        layoutText + "|" + (bundleId ?: "") + "|" + (modelId ?: "") + "|" + (widthPx ?: "") + "|" + (heightPx ?: "")
    ).take(16)
    artifactStore.beginRun(resultId) // drawn now, so into the current workspace
    val pngPath = artifactStore.dirFor(resultId).resolve("layout.png")
    try {
        ksl.service.capability.render.AnimationLayoutRenderer.renderToPng(layout, pngPath, modelEvents, widthPx, heightPx, document.presentation)
    } catch (e: Exception) {
        return toolError("could not render the layout: ${e.message}")
    }
    val bytes = java.nio.file.Files.readAllBytes(pngPath)
    val base64 = java.util.Base64.getEncoder().encodeToString(bytes)
    val refs = artifactStore.list(resultId)
    val structured = buildJsonObject {
        put("resultId", resultId)
        putJsonArray("artifacts") {
            refs.forEach { add(artifactJson(it)) }
        }
    }
    // Inline the image so a vision model can see the layout; the artifact, and its link when the server has
    // an address, let the user open it.
    return CallToolResult(
        content = listOf(
            ImageContent(data = base64, mimeType = "image/png"),
            TextContent(
                "Rendered the layout to layout.png (${bytes.size} bytes). Fetch it with " +
                    "get_artifact(resultId=\"$resultId\", name=\"layout.png\").",
            ),
        ) + linkTo(refs, "layout.png"),
        structuredContent = sanitizeNonFinite(structured).jsonObject,
    )
}

/**
 * The 'projection' argument: plan or isometric, or null when it is not given. [fail] is called with the message
 * for a value that is neither.
 */
private inline fun projectionArgument(arguments: JsonObject?, fail: (String) -> Nothing): ksl.app.animation.layout.ViewProjection? {
    val text = arguments.string("projection") ?: return null
    return when (text.trim().lowercase()) {
        "plan" -> ksl.app.animation.layout.ViewProjection.PLAN
        "isometric" -> ksl.app.animation.layout.ViewProjection.ISOMETRIC
        else -> fail("'projection' must be \"plan\" or \"isometric\", not \"$text\"")
    }
}

/** `render_animation_html` — turn a captured run into ONE self-contained web page: the animation, its
 *  layout and the player all inside a single file that opens with no server and no KSL install.
 *
 *  This is the fourth step of the animation loop the other three tools already form. `auto_layout`
 *  proposes a layout, `validate_animation_layout` checks it against the model, `render_animation_layout`
 *  shows a still of it — and this turns the polished result into something playable that can be handed
 *  to someone else. Takes the `resultId` of a run captured with tracing on, and the layout to view it
 *  through (usually the one just polished); with no layout, one is scaffolded from the trace. */
fun KslMcpTools.renderAnimationHtml(arguments: JsonObject?): CallToolResult {
    val resultId = arguments.string("resultId")
        ?: return toolError("missing required argument 'resultId' (a run captured with tracing enabled)")
    val projection = projectionArgument(arguments) { return toolError(it) }
    // A view the page is to open on must be one the layout has, or the page would silently open on another.
    arguments.string("view")?.let { view ->
        val views = arguments.string("layout")?.let { parseDocument(it) { failure -> return failure }.presentation.views }.orEmpty()
        if (views.none { it.name == view }) {
            return toolError("the layout has no view named '$view'" +
                if (views.isEmpty()) "; it has no views" else "; its views are ${views.map { it.name }}")
        }
    }
    val exporter = SelfContainedHtmlExporter.bundled()
        ?: return toolError(SelfContainedHtmlExporter.MISSING_PLAYER_MESSAGE)

    val traceFile = traceFileOf(resultId)
        ?: return toolError(
            "run '$resultId' has no animation trace. Re-run it with tracing enabled so it produces a .atf."
        )

    // An explicit layout wins; otherwise the exporter scaffolds from the trace.
    val layoutFile = arguments.string("layout")?.let { text ->
        val document = parseDocument(text) { return it }
        java.nio.file.Files.createTempFile("ksl-mcp-layout-", ".lay.json").also { document.write(it) }
    }

    val out = artifactStore.dirFor(resultId).resolve("animation.html")
    val report = try {
        exporter.export(
            trace = traceFile,
            layout = layoutFile,
            out = out,
            title = arguments.string("title") ?: resultId,
            autoPlay = arguments.string("autoPlay")?.toBoolean() ?: true,
            view = arguments.string("view"),
            projection = projection,
        )
    } catch (e: Exception) {
        return toolError("could not export the animation: ${e.message}")
    } finally {
        layoutFile?.let { runCatching { java.nio.file.Files.deleteIfExists(it) } }
    }

    val structured = buildJsonObject {
        put("resultId", resultId)
        put("selfContained", true)
        put("totalBytes", report.totalBytes)
        putJsonArray("artifacts") {
            artifactStore.list(resultId).forEach {
                add(artifactJson(it))
            }
        }
    }
    val page = result(
        "Exported a self-contained animation page: ${report.summary()}. It needs no server and no KSL " +
            "install. Fetch it with get_artifact(resultId=\"$resultId\", name=\"animation.html\").",
        structured
    )
    return page.copy(content = page.content + linkTo(artifactStore.list(resultId), "animation.html"))
}

/** A link to the artifact [name] among [refs], or none when the server has no address to link to. */
private fun linkTo(refs: List<ksl.service.capability.run.dto.ArtifactRef>, name: String): List<ResourceLink> =
    listOfNotNull(refs.firstOrNull { it.name == name }?.let { ref ->
        ref.url?.let { ResourceLink(name = ref.name, uri = it, mimeType = ref.mediaType) }
    })

/**
 * `render_animation_frames` — a traced run drawn at chosen moments, as the animation shows them: the way
 * to see a layout in motion without a viewer. The times are given, or spread evenly over the run. The
 * frames are saved as the run's artifacts; the first few come back inline, for the caller to look at, and
 * every one as a link.
 */
fun KslMcpTools.renderAnimationFrames(arguments: JsonObject?): CallToolResult {
    val resultId = arguments.string("resultId")
        ?: return toolError("missing required argument 'resultId' (a run captured with tracing enabled)")
    val traceFile = traceFileOf(resultId)
        ?: return toolError("run '$resultId' has no animation trace. Re-run it with tracing enabled so it produces a .atf.")
    val traced = try {
        AnimationSource.load(null, traceFile)
    } catch (e: Exception) {
        return toolError("could not read the run's animation trace: ${e.message}")
    }
    // A model's working layout, or one given as text; otherwise one is proposed from the trace, as the
    // exported page does.
    val working = arguments.string("model")?.let { model ->
        val name = arguments.string("layoutName") ?: return toolError("give 'layoutName' with 'model'")
        try {
            layoutBench.readDocument(model, name)
        } catch (e: Exception) {
            return toolError("could not open the layout: ${e.message}")
        }
    }
    val document = working ?: arguments.string("layout")?.let { text ->
        parseDocument(text) { return it }
    } ?: runCatching {
        LayoutDocument(ksl.app.animation.replay.ReplayModel.build(traced).autoLayout(traced.events, traced.header.description))
    }.getOrNull()
    val source = AnimationSource(document?.layout, traced.header, traced.events, presentation = document?.presentation ?: LayoutPresentation())
    val viewName = arguments.string("view")
    val projection = projectionArgument(arguments) { return toolError(it) }
    if (viewName != null && source.presentation.view(viewName) == null) {
        val views = source.presentation.views.map { it.name }
        return toolError("the layout has no view named '$viewName'" + if (views.isEmpty()) "; it has no views" else "; its views are $views")
    }
    // The part of the run the view shows: frames are spread over it, and a time outside it is refused.
    val span = ksl.app.animation.scene.SceneBuilder(
        ksl.app.animation.replay.ReplayModel.build(source), presentation = source.presentation,
        view = viewName?.let { source.presentation.view(it) } ?: source.presentation.initialView(),
    ).viewTimeRange()

    val asked = (arguments?.get("times") as? JsonArray)?.map { it.jsonPrimitive.doubleOrNull }
    if (asked != null && (asked.isEmpty() || asked.any { it == null || !it.isFinite() })) {
        return toolError("'times' must be a non-empty list of numbers")
    }
    val times = asked?.filterNotNull()?.take(KslMcpTools.MAX_FRAMES)
        ?: evenlySpread(span, (arguments.int("count") ?: KslMcpTools.DEFAULT_FRAMES).coerceIn(1, KslMcpTools.MAX_FRAMES))
    val outside = times.filter { it < span.start || it > span.endInclusive }
    if (outside.isNotEmpty()) {
        return toolError("time(s) $outside fall outside the part of the run shown, ${span.start} to ${span.endInclusive}")
    }

    val images = try {
        ksl.service.capability.render.AnimationLayoutRenderer.renderFrames(
            source, times, arguments.double("width")?.roundToInt(), arguments.double("height")?.roundToInt(), viewName, projection
        )
    } catch (e: Exception) {
        return toolError("could not render the frames: ${e.message}")
    }
    // Each call replaces the previous frames, so the folder holds one set, all from the same request. Calls
    // for the same run take turns, or one could clear the folder while another is writing into it.
    val (names, refs) = try {
        synchronized(frameLocks.computeIfAbsent(resultId) { Any() }) {
            saveFrames(resultId, images) to artifactStore.list(resultId).associateBy { it.name }
        }
    } catch (e: java.io.IOException) {
        return toolError("could not save the frames: ${e.message}")
    }

    val structured = buildJsonObject {
        put("resultId", resultId)
        putJsonObject("timeRange") { put("start", span.start); put("end", span.endInclusive) }
        put("width", images.first().width)
        put("height", images.first().height)
        put("layoutProposed", working == null && arguments.string("layout") == null)
        putJsonArray("frames") {
            names.forEachIndexed { i, name ->
                add(buildJsonObject {
                    put("index", i)
                    put("time", times[i])
                    put("name", name)
                    refs[name]?.url?.let { put("url", it) }
                })
            }
        }
    }
    val summary = buildString {
        append("Rendered ${names.size} frame(s) of run '$resultId', which spans ${span.start} to ${span.endInclusive}")
        append(if (working == null && arguments.string("layout") == null) ", with a layout proposed from the trace" else "")
        appendLine(".")
        names.forEachIndexed { i, name -> appendLine("  $i. t = ${times[i]}: $name") }
        if (names.size > KslMcpTools.MAX_INLINE_FRAMES) {
            append("The first ${KslMcpTools.MAX_INLINE_FRAMES} are shown here; fetch any frame with get_artifact(resultId, name).")
        }
    }.trimEnd()
    val inline = images.take(KslMcpTools.MAX_INLINE_FRAMES).map { img ->
        val bytes = java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "png", it) }.toByteArray()
        ImageContent(data = java.util.Base64.getEncoder().encodeToString(bytes), mimeType = "image/png")
    }
    val links = names.flatMap { linkTo(refs.values.toList(), it) }
    val base = result(summary, structured)
    return base.copy(content = base.content + inline + links)
}

/**
 * `get_trace_facts` — what a traced run's trace says about the run, for laying it out: capacities, flow
 * order, how long each queue got and when, routes, storage crowds, what moves, and where the run is quiet.
 * Read in one streaming pass, so a long trace costs time, not memory.
 */
fun KslMcpTools.getTraceFacts(arguments: JsonObject?): CallToolResult {
    val resultId = arguments.string("resultId")
        ?: return toolError("missing required argument 'resultId' (a run captured with tracing enabled)")
    val traceFile = traceFileOf(resultId)
        ?: return toolError("run '$resultId' has no animation trace. Re-run it with tracing enabled so it produces a .atf.")
    val facts = try {
        val input = java.nio.file.Files.newInputStream(traceFile).let {
            if (traceFile.fileName.toString().endsWith(".gz", ignoreCase = true)) java.util.zip.GZIPInputStream(it) else it
        }
        ksl.animation.TraceFileReader(input.bufferedReader()).use { reader ->
            reader.readHeader()
            ksl.app.animation.replay.TraceFacts.of(reader.events())
        }
    } catch (e: Exception) {
        return toolError("could not read the run's animation trace: ${e.message}")
    }

    val structured = buildJsonObject {
        put("resultId", resultId)
        putJsonObject("run") {
            put("start", facts.start)
            put("end", facts.end)
            put("replications", facts.replications)
            facts.firstActivity?.let { put("firstActivity", it) }
            facts.lastActivity?.let { put("lastActivity", it) }
            facts.longestQuiet?.let { q -> putJsonObject("longestQuiet") { put("from", q.from); put("to", q.to) } }
        }
        putJsonArray("queues") {
            facts.queues.forEach { q ->
                add(buildJsonObject { put("name", q.name); put("peak", q.peak); put("peakTime", q.peakTime) })
            }
        }
        putJsonArray("resources") {
            facts.resources.forEach { r ->
                add(buildJsonObject {
                    put("name", r.name)
                    r.capacity?.let { put("capacity", it) }
                    r.flowRank?.let { put("flowRank", it) }
                    r.queue?.let { put("queue", it) }
                })
            }
        }
        putJsonArray("stations") {
            facts.stations.forEach { (name, rank) -> add(buildJsonObject { put("name", name); put("flowRank", rank) }) }
        }
        putJsonArray("routes") {
            facts.routes.forEach { (from, to) -> add(buildJsonObject { put("from", from); put("to", to) }) }
        }
        putJsonArray("storages") {
            facts.storages.forEach { (name, peak) -> add(buildJsonObject { put("name", name); put("peak", peak) }) }
        }
        putJsonArray("objectTypes") { facts.objectTypes.forEach { add(it) } }
        putJsonArray("agentStates") { facts.agentStates.forEach { add(it) } }
    }
    val text = buildString {
        append("Run '$resultId' spans ${facts.start} to ${facts.end}")
        if (facts.replications > 1) append(" over ${facts.replications} replications")
        appendLine(".")
        facts.longestQuiet?.let { appendLine("Longest stretch with nothing happening: ${it.from} to ${it.to}.") }
        facts.queues.take(5).forEach { appendLine("Queue ${it.name}: at most ${it.peak}, first at t = ${it.peakTime}.") }
        if (facts.queues.size > 5) appendLine("… and ${facts.queues.size - 5} more queues in structuredContent.")
        facts.resources.forEach { r ->
            appendLine("Resource ${r.name}: capacity ${r.capacity ?: "unknown"}" +
                (r.flowRank?.let { ", flow rank $it" } ?: "") + (r.queue?.let { ", queue $it" } ?: "") + ".")
        }
    }.trimEnd()
    return result(text, structured)
}

/** `get_animation_playbook` — the guide to polishing an animation layout, for an agent that cannot read prompts. */
fun KslMcpTools.getAnimationPlaybook(): CallToolResult =
    result(KslMcpPrompts.animationPlaybook, buildJsonObject { put("playbook", KslMcpPrompts.animationPlaybook) })

// ── a model's working layouts and their versions ──────────────────────────────────────────────

/** The model and layout name every working-layout tool takes, or the error to return. */
private fun modelAndName(arguments: JsonObject?): Pair<String, String>? {
    val model = arguments.string("model")?.takeIf { it.isNotBlank() } ?: return null
    val name = arguments.string("name")?.takeIf { it.isNotBlank() } ?: return null
    return model to name
}

/** The layout in [text], read by the layout workbench, or the tool's error when it does not read. */
private inline fun KslMcpTools.parseDocument(text: String, onInvalid: (CallToolResult) -> Nothing): LayoutDocument =
    when (val read = layoutBench.decodeLayout(text)) {
        is Decoded.Invalid -> onInvalid(invalidDocument("layout", read.validation))
        is Decoded.Document -> read.value
    }

/** `list_animation_layouts` — a model's working layouts, each with its saved versions. */
fun KslMcpTools.listAnimationLayouts(arguments: JsonObject?): CallToolResult {
    val model = arguments.string("model")?.takeIf { it.isNotBlank() } ?: return toolError("missing required argument 'model'")
    val names = layoutBench.layouts(model)
    val structured = buildJsonObject {
        put("model", model)
        put("folder", layoutBench.layoutsDir(model).toString())
        putJsonArray("layouts") {
            names.forEach { name ->
                add(buildJsonObject {
                    put("name", name)
                    put("path", layoutBench.fileOf(model, name).toString())
                    putJsonArray("versions") {
                        layoutBench.versions(model, name).forEach { v ->
                            add(buildJsonObject {
                                put("name", v.name)
                                put("savedAt", java.time.Instant.ofEpochMilli(v.savedAt).toString())
                            })
                        }
                    }
                })
            }
        }
    }
    val text = if (names.isEmpty()) "Model '$model' has no layouts in ${layoutBench.layoutsDir(model)}."
        else "Model '$model' has ${names.size} layout(s): ${names.joinToString()}."
    return result(text, structured)
}

/** `open_animation_layout` — a model's working layout, as TOML text, with its file. */
fun KslMcpTools.openAnimationLayout(arguments: JsonObject?): CallToolResult {
    val (model, name) = modelAndName(arguments) ?: return toolError("missing required arguments 'model' and 'name'")
    val document = try {
        layoutBench.readDocument(model, name)
    } catch (e: Exception) {
        return toolError("could not open the layout: ${e.message}")
    }
    val toml = document.toToml()
    return result(toml, buildJsonObject {
        put("model", model); put("name", name); put("path", layoutBench.fileOf(model, name).toString()); put("layout", toml)
    })
}

/** `save_animation_layout` — make a layout a model's working layout, the file the animation app opens. */
fun KslMcpTools.saveAnimationLayout(arguments: JsonObject?): CallToolResult {
    val (model, name) = modelAndName(arguments) ?: return toolError("missing required arguments 'model' and 'name'")
    val text = arguments.string("layout") ?: return toolError("missing required argument 'layout' (a JSON or TOML AnimationLayout)")
    val document = parseDocument(text) { return it }
    val replaced = layoutBench.fileOf(model, name) != null
    val file = try {
        // Text without layers, areas or views keeps the ones the working layout has.
        if (document.presentation.isEmpty) layoutBench.write(model, name, document.layout)
        else layoutBench.writeDocument(model, name, document)
    } catch (e: Exception) {
        return toolError("could not save the layout: ${e.message}")
    }
    return result(
        (if (replaced) "Replaced" else "Saved") + " model '$model''s layout '$name' at $file. The animation app " +
            "opens it from there, and reloads it if it is open.",
        buildJsonObject { put("model", model); put("name", name); put("path", file.toString()); put("replaced", replaced) }
    )
}

/**
 * `edit_animation_layout` — apply a list of edit operations, all or none. Edits a model's working layout in
 * place when given `model` and `name`; edits and returns a layout given as text otherwise.
 */
fun KslMcpTools.editAnimationLayout(arguments: JsonObject?): CallToolResult {
    val operations = arguments?.get("operations") as? JsonArray
        ?: return toolError("missing required argument 'operations' (a list of edit operations, each with an 'op')")
    val target = modelAndName(arguments)
    val given = arguments.string("layout")
    if ((target == null) == (given == null)) {
        return toolError("give either 'model' and 'name' (a working layout) or 'layout' (layout text), not both")
    }
    val document = if (target != null) {
        try {
            layoutBench.readDocument(target.first, target.second)
        } catch (e: Exception) {
            return toolError("could not read the layout: ${e.message}")
        }
    } else {
        parseDocument(given!!) { return it }
    }
    val outcome = try {
        ksl.service.capability.layout.LayoutEdits.apply(document, operations)
    } catch (e: ksl.service.capability.layout.LayoutEditException) {
        return toolError("nothing was changed: ${e.message}")
    }
    val edited = outcome.document
    val file = target?.let { (model, name) ->
        try {
            layoutBench.writeDocument(model, name, edited)
        } catch (e: Exception) {
            return toolError("could not save the edited layout: ${e.message}")
        }
    }
    val structured = buildJsonObject {
        putJsonArray("changes") { outcome.changes.forEach { add(it) } }
        if (file != null) put("path", file.toString()) else put("layout", edited.toToml())
    }
    val text = buildString {
        appendLine("Applied ${outcome.changes.size} edit(s)" + (file?.let { " to $it" } ?: "") + ":")
        outcome.changes.forEach { appendLine("- $it") }
        if (file == null) append(edited.toToml())
    }.trimEnd()
    return result(text, structured)
}

/**
 * The animation trace a run captured, plain (`.atf`) or gzipped (`.atf.gz`), in any letter case as the
 * trace writer accepts, or null when it has none.
 */
private fun KslMcpTools.traceFileOf(resultId: String): java.nio.file.Path? =
    artifactStore.list(resultId)
        .firstOrNull { it.name.endsWith(".atf", ignoreCase = true) || it.name.endsWith(".atf.gz", ignoreCase = true) }
        ?.let { java.nio.file.Path.of(it.path) }

/**
 * The layout and run a check or a tidy reads: the working layout named by `model` and `name`, or layout text,
 * and the trace of the run `resultId` names, when one is given. Without a run only what shows at rest can be
 * judged.
 */
private fun KslMcpTools.diagnosticSource(arguments: JsonObject?, document: LayoutDocument): Pair<AnimationSource?, String?> {
    val layout = document.layout
    val resultId = arguments.string("resultId")
        ?: return AnimationSource(layout, AnimationTraceHeader(), emptyList(), presentation = document.presentation) to null
    val traceFile = traceFileOf(resultId)
        ?: return null to "run '$resultId' has no animation trace. Re-run it with tracing enabled so it produces a .atf."
    return try {
        val traced = AnimationSource.load(null, traceFile)
        AnimationSource(layout, traced.header, traced.events, presentation = document.presentation) to null
    } catch (e: Exception) {
        null to "could not read the run's animation trace: ${e.message}"
    }
}

/** The findings as a reply's list, at most [KslMcpTools.MAX_FINDINGS] of them. */
private fun findingsJson(findings: List<ksl.app.animation.diagnostics.LayoutFinding>) = buildJsonArray {
    findings.take(KslMcpTools.MAX_FINDINGS).forEach { add(ksl.service.capability.layout.LayoutFindings.toJson(it)) }
}

private fun findingLines(findings: List<ksl.app.animation.diagnostics.LayoutFinding>): String = buildString {
    findings.take(KslMcpTools.MAX_FINDINGS).forEach { f ->
        append("- [${f.severity.name.lowercase()}] ${f.check.id}: ${f.message}")
        f.fix?.let { append(" Fix: ${it.description}.") }
        appendLine()
    }
    if (findings.size > KslMcpTools.MAX_FINDINGS) appendLine("(${findings.size - KslMcpTools.MAX_FINDINGS} more not listed; fix these and check again)")
}.trimEnd()

/**
 * `check_animation_layout` — the defects in a layout, judged against a run: overlaps, a process drawn backwards,
 * queues drawn too short or under their resource, colours that mean a state, routes not drawn. Each finding
 * comes with its fix, as edit operations, where one can be worked out.
 */
fun KslMcpTools.checkAnimationLayout(arguments: JsonObject?): CallToolResult {
    val projection = projectionArgument(arguments) { return toolError(it) }
    val target = modelAndName(arguments)
    val given = arguments.string("layout")
    if ((target == null) == (given == null)) {
        return toolError("give either 'model' and 'name' (a working layout) or 'layout' (layout text), not both")
    }
    val document = if (target != null) {
        try {
            layoutBench.readDocument(target.first, target.second)
        } catch (e: Exception) {
            return toolError("could not read the layout: ${e.message}")
        }
    } else {
        parseDocument(given!!) { return it }
    }
    val (source, problem) = diagnosticSource(arguments, document)
    if (source == null) return toolError(problem!!)
    val findings = try {
        ksl.app.animation.diagnostics.LayoutDiagnostics.check(source, arguments.string("view"), projection)
    } catch (e: Exception) {
        return toolError("could not check the layout: ${e.message}")
    }
    val withRun = arguments.string("resultId") != null
    val structured = buildJsonObject {
        put("count", findings.size)
        put("withRun", withRun)
        put("findings", findingsJson(findings))
    }
    val text = buildString {
        append(if (findings.isEmpty()) "No defects found" else "${findings.size} defect(s) found")
        appendLine(if (withRun) " across the run." else " at rest (give 'resultId' to judge the layout during the run).")
        append(findingLines(findings))
    }.trimEnd()
    return result(text, structured)
}

/**
 * `tidy_animation_layout` — makes the fixes the checks work out, one at a time, keeping each only when its defect
 * is gone and nothing that passed before fails; saves the working layout and lists what it changed and what is
 * left for a person to decide.
 */
fun KslMcpTools.tidyAnimationLayout(arguments: JsonObject?): CallToolResult {
    val (model, name) = modelAndName(arguments) ?: return toolError("missing required arguments 'model' and 'name'")
    val document = try {
        layoutBench.readDocument(model, name)
    } catch (e: Exception) {
        return toolError("could not read the layout: ${e.message}")
    }
    val (source, problem) = diagnosticSource(arguments, document)
    if (source == null) return toolError(problem!!)
    val outcome = try {
        ksl.app.animation.diagnostics.LayoutDiagnostics.tidy(source)
    } catch (e: Exception) {
        return toolError("could not tidy the layout: ${e.message}")
    }
    val file = if (outcome.applied.isEmpty()) null else try {
        layoutBench.write(model, name, outcome.layout)
    } catch (e: Exception) {
        return toolError("could not save the tidied layout: ${e.message}")
    }
    val structured = buildJsonObject {
        putJsonArray("changes") { outcome.applied.forEach { f -> f.fix?.let { add(it.description) } } }
        put("remaining", findingsJson(outcome.remaining))
        file?.let { put("path", it.toString()) }
    }
    val text = buildString {
        if (outcome.applied.isEmpty()) appendLine("Nothing to tidy: no fix leaves the layout better.")
        else {
            appendLine("Made ${outcome.applied.size} fix(es) to $file:")
            outcome.applied.forEach { appendLine("- ${it.fix!!.description} (${it.check.id})") }
        }
        if (outcome.remaining.isNotEmpty()) {
            appendLine("Left for a person to decide (${outcome.remaining.size}):")
            append(findingLines(outcome.remaining))
        }
    }.trimEnd()
    return result(text, structured)
}

/** `save_layout_version` — keep a named copy of a model's working layout. */
fun KslMcpTools.saveLayoutVersion(arguments: JsonObject?): CallToolResult {
    val (model, name) = modelAndName(arguments) ?: return toolError("missing required arguments 'model' and 'name'")
    val version = arguments.string("version")?.takeIf { it.isNotBlank() } ?: return toolError("missing required argument 'version'")
    val saved = try {
        layoutBench.saveVersion(model, name, version)
    } catch (e: Exception) {
        return toolError("could not save the version: ${e.message}")
    }
    return result(
        "Saved version '${saved.name}' of model '$model''s layout '$name'. Restore it with " +
            "restore_layout_version(model=\"$model\", name=\"$name\", version=\"${saved.name}\").",
        buildJsonObject { put("model", model); put("name", name); put("version", saved.name) }
    )
}

/** `restore_layout_version` — make a saved version a model's working layout again. */
fun KslMcpTools.restoreLayoutVersion(arguments: JsonObject?): CallToolResult {
    val (model, name) = modelAndName(arguments) ?: return toolError("missing required arguments 'model' and 'name'")
    val version = arguments.string("version")?.takeIf { it.isNotBlank() } ?: return toolError("missing required argument 'version'")
    val file = try {
        layoutBench.restore(model, name, version)
    } catch (e: Exception) {
        return toolError("could not restore the version: ${e.message}")
    }
    return result(
        "Model '$model''s layout '$name' is version '$version' again, at $file.",
        buildJsonObject { put("model", model); put("name", name); put("version", version); put("path", file.toString()) }
    )
}

/** Replaces [resultId]'s frames with [images], returning their artifact names in order. */
private fun KslMcpTools.saveFrames(resultId: String, images: List<java.awt.image.BufferedImage>): List<String> {
    val dir = artifactStore.dirFor(resultId).resolve(KslMcpTools.FRAMES_FOLDER)
    if (java.nio.file.Files.isDirectory(dir)) {
        java.nio.file.Files.walk(dir).use { w ->
            w.sorted(Comparator.reverseOrder()).forEach { java.nio.file.Files.deleteIfExists(it) }
        }
    }
    java.nio.file.Files.createDirectories(dir)
    return images.mapIndexed { i, img ->
        val name = "frame-%02d.png".format(i)
        javax.imageio.ImageIO.write(img, "png", dir.resolve(name).toFile())
        "${KslMcpTools.FRAMES_FOLDER}/$name"
    }
}

/** [count] times spread evenly over [span], both ends included (its start alone when [count] is 1). */
private fun evenlySpread(span: ClosedRange<Double>, count: Int): List<Double> =
    if (count == 1) listOf(span.start)
    else List(count) { i -> span.start + (span.endInclusive - span.start) * i / (count - 1) }

/**
 * `export_layout` — write an animation layout as a `.lay.toml` (or `.lay.json`) file the desktop animation app
 * can open directly. Unlike save_document (which persists into the server's document store under a bare name),
 * this writes a proper extension-typed layout file into `dir` — point it at the app's
 * `<workspace>/KSLAnimation/<ModelName>/layouts/` folder to have it auto-listed.
 */
fun KslMcpTools.exportLayout(arguments: JsonObject?): CallToolResult {
    val layoutText = arguments.string("layout")
        ?: return toolError("missing required argument 'layout' (a JSON or TOML AnimationLayout)")
    val name = arguments.string("name") ?: return toolError("missing required argument 'name'")
    val dirArg = arguments.string("dir")
        ?: return toolError(
            "missing required argument 'dir' (the target folder, e.g. the animation app's " +
                "<workspace>/KSLAnimation/<ModelName>/layouts)",
        )
    val format = when (arguments.string("format")?.lowercase()) {
        null, "toml" -> "toml"
        "json" -> "json"
        else -> return toolError("'format' must be toml or json")
    }
    val document = parseDocument(layoutText) { return it }
    val base = name.removeSuffix(".lay.toml").removeSuffix(".lay.json").removeSuffix(".toml").removeSuffix(".json")
    val target = try {
        val dir = java.nio.file.Path.of(dirArg)
        java.nio.file.Files.createDirectories(dir)
        val p = dir.resolve("$base.lay.$format")
        java.nio.file.Files.writeString(p, document.encode(toml = format == "toml"))
        p
    } catch (e: Exception) {
        return toolError("could not write the layout file to '$dirArg': ${e.message}")
    }
    return result(
        "Exported the layout to $target. Open it in the desktop animation app (Open layout → *.lay.$format); " +
            "placed in a model's <workspace>/KSLAnimation/<ModelName>/layouts/ folder it is auto-listed.",
        buildJsonObject { put("path", target.toString()); put("format", format) },
    )
}
