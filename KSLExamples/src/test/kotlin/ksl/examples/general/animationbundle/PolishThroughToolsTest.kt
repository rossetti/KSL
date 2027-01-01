package ksl.examples.general.animationbundle

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import ksl.app.animation.layout.AnimationLayout
import ksl.app.animation.io.AnimationWorkspace
import ksl.examples.general.appsupport.ManifestBundleFixtures
import ksl.server.mcp.KslMcpTools
import ksl.server.mcp.autoLayout
import ksl.server.mcp.checkAnimationLayout
import ksl.server.mcp.describeModel
import ksl.server.mcp.editAnimationLayout
import ksl.server.mcp.getTraceFacts
import ksl.server.mcp.listAnimationLayouts
import ksl.server.mcp.openAnimationLayout
import ksl.server.mcp.renderAnimationFrames
import ksl.server.mcp.runModel
import ksl.server.mcp.saveAnimationLayout
import ksl.server.mcp.saveLayoutVersion
import ksl.server.mcp.tidyAnimationLayout
import ksl.service.capability.run.BundleRegistry
import ksl.service.store.ArtifactStore
import ksl.service.store.DocumentStore
import ksl.service.store.ResultStore
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The drive-through pharmacy's animation, polished through the server's tools alone, as an agent would: a
 * traced run, the layout auto-layout proposes from it made the model's working layout, the run's facts read,
 * the layout edited, a frame drawn at the busiest moment, and the result kept as a version. The result is then
 * compared with the layout committed for the example, which was written by hand.
 *
 * Everything the committed layout holds is reached except two things no edit operation expresses: showing a
 * response two ways at once (the committed layout shows the cars in the system as a bar and as a plot), and a
 * display's own caption. The comparison checks every other part and that these are the only differences.
 */
class PolishThroughToolsTest {

    private val root = Files.createTempDirectory("polish")
    private val workspace: Path = root.resolve("workspace")
    private val bundles = Files.createDirectories(root.resolve("bundles"))
    private val registry: BundleRegistry
    private val tools: KslMcpTools

    init {
        ManifestBundleFixtures.assembleManifestBundle(bundles, "anim", BUNDLE, Example01DriveThroughPharmacyBuilder::class.java)
        registry = BundleRegistry.fromDirectories(listOf(bundles))
        val settings = ksl.app.settings.UserSettingsStore(
            settingsDir = Files.createDirectories(root.resolve("settings")),
            userHome = Files.createDirectories(root.resolve("home")),
            defaultWorkspaceProvider = { Files.createDirectories(workspace) },
        )
        tools = KslMcpTools(
            registry, ResultStore(root.resolve("results")), ArtifactStore(root.resolve("results")),
            DocumentStore(root.resolve("documents")), workspace = ksl.service.config.WorkspaceService(settings = settings),
        )
    }

    @AfterTest
    fun tearDown() {
        tools.close()
        registry.close()
    }

    private fun ok(r: CallToolResult): JsonObject {
        assertNotEquals(true, r.isError, r.content.toString())
        return r.structuredContent!!
    }

    private fun args(vararg pairs: Pair<String, Any>) = buildJsonObject {
        for ((k, v) in pairs) when (v) {
            is String -> put(k, v)
            is Number -> put(k, v)
            is Boolean -> put(k, v)
            is JsonArray -> put(k, v)
            else -> error("unexpected $v")
        }
    }

    private val committed: AnimationLayout = AnimationLayout.read(
        listOf(Path.of("..", "docs"), Path.of("docs")).first { Files.isDirectory(it) }
            .resolve("animations/layouts/edu.uark.ksl.animation-examples/Example01DriveThroughPharmacy.lay.toml")
    )

    @Test
    fun theShippedPharmacyIsPolishedThroughTheToolsAlone() = runBlocking {
        val resultId = ok(tools.runModel(args("bundleId" to BUNDLE, "modelId" to MODEL, "tracing" to true)))["resultId"]!!
            .jsonPrimitive.content

        // The layout tools name a model as the animation app does, by its own name, which describe_model reports;
        // here it differs from the model's id in its bundle, so the file must land where the app looks.
        val modelName = ok(tools.describeModel(args("bundleId" to BUNDLE, "modelId" to MODEL)))["modelName"]!!.jsonPrimitive.content
        assertNotEquals(MODEL, modelName)

        // The proposed layout becomes the model's working layout: the file the animation app opens.
        val proposed = tools.autoLayout(args("bundleId" to BUNDLE, "modelId" to MODEL, "resultId" to resultId, "format" to "toml"))
        ok(proposed)
        val proposedText = (proposed.content.first() as io.modelcontextprotocol.kotlin.sdk.types.TextContent).text
        ok(tools.saveAnimationLayout(args("model" to modelName, "name" to LAYOUT, "layout" to proposedText)))
        assertTrue(ok(tools.listAnimationLayouts(args("model" to modelName)))["layouts"]!!.jsonArray.isNotEmpty())
        assertTrue(Files.isRegularFile(AnimationWorkspace.layoutsDir(workspace, modelName).resolve("$LAYOUT.lay.toml")))

        // The facts: the run's busiest moment, and that the pharmacists are two, which the label says.
        val facts = ok(tools.getTraceFacts(args("resultId" to resultId)))
        val peakTime = facts["queues"]!!.jsonArray.single().jsonObject["peakTime"]!!.jsonPrimitive.content.toDouble()
        assertEquals(2, facts["resources"]!!.jsonArray.single().jsonObject["capacity"]!!.jsonPrimitive.content.toInt())

        val edits = Json.parseToJsonElement(
            """[
            {"op": "title", "title": "Drive-through pharmacy — one queue, one server"},
            {"op": "canvas", "width": 900, "height": 470},
            {"op": "entityStyle", "type": "Customer", "size": 21.8},
            {"op": "move", "kind": "queue", "name": "Pharmacists:Q", "x": 542, "y": 200},
            {"op": "queue", "name": "Pharmacists:Q", "spacing": 32.2, "maxShown": 4},
            {"op": "move", "kind": "resource", "name": "Pharmacists", "x": 620, "y": 200},
            {"op": "resource", "name": "Pharmacists", "size": 52},
            {"op": "label", "kind": "resource", "name": "Pharmacists", "text": "Pharmacists (2)", "dy": -40},
            {"op": "label", "kind": "queue", "name": "Pharmacists:Q", "visible": false, "valueDx": -6, "valueDy": 32.24},
            {"op": "caption", "x": 36, "y": 96, "fontSize": 15,
             "text": "Cars arrive, wait in one line, and are served by whichever pharmacist is free."},
            {"op": "caption", "x": 36, "y": 120, "fontSize": 15,
             "text": "A dot is a car; a red cell is a pharmacist serving one; green is free."},
            {"op": "caption", "x": 36, "y": 268, "fontSize": 13, "color": "#999999",
             "text": "Nothing moves here — position carries no meaning, only occupancy."},
            {"op": "display", "name": "DriveThrough:NumInSystem", "display": "bar", "x": 36, "y": 330},
            {"op": "bar", "name": "DriveThrough:NumInSystem", "maxValue": 4, "width": 330, "height": 24},
            {"op": "clock", "x": 36, "y": 52, "fontSize": 22}
            ]"""
        ).jsonArray
        val edited = ok(tools.editAnimationLayout(args("model" to modelName, "name" to LAYOUT, "operations" to edits)))
        assertEquals(edits.size, edited["changes"]!!.jsonArray.size, "one line of account per edit")

        // The frame an agent would show the modeler: the busiest moment, drawn with the working layout.
        val frame = ok(tools.renderAnimationFrames(
            args("resultId" to resultId, "model" to modelName, "layoutName" to LAYOUT, "times" to JsonArray(listOf(Json.parseToJsonElement("$peakTime"))))
        ))
        assertEquals(false, frame["layoutProposed"]!!.jsonPrimitive.content.toBoolean())

        ok(tools.saveLayoutVersion(args("model" to modelName, "name" to LAYOUT, "version" to "polished")))
        val polished = AnimationLayout.fromToml(ok(tools.openAnimationLayout(args("model" to modelName, "name" to LAYOUT)))["layout"]!!.jsonPrimitive.content)

        assertEquals(committed.title, polished.title)
        assertEquals(committed.width to committed.height, polished.width to polished.height)
        assertEquals(committed.objectClasses, polished.objectClasses)
        assertEquals(committed.queues, polished.queues)
        assertEquals(committed.resources, polished.resources)
        assertEquals(committed.labels.sortedBy { it.name }, polished.labels.sortedBy { it.name })
        assertEquals(committed.background, polished.background)
        assertEquals(committed.clocks, polished.clocks)
        assertEquals(committed.bars.map { it.copy(label = null) }, polished.bars)
        // The two things no operation expresses, and nothing else.
        assertEquals(
            committed.copy(plots = emptyList(), bars = committed.bars.map { it.copy(label = null) }),
            polished.copy(labels = committed.labels)
        )
    }

    @Test
    fun aLayoutIsCheckedAndTidiedThroughTheToolsAlone() = runBlocking {
        val resultId = ok(tools.runModel(args("bundleId" to BUNDLE, "modelId" to MODEL, "tracing" to true)))["resultId"]!!
            .jsonPrimitive.content
        val modelName = ok(tools.describeModel(args("bundleId" to BUNDLE, "modelId" to MODEL)))["modelName"]!!.jsonPrimitive.content

        // The committed layout passes, judged across the run.
        ok(tools.saveAnimationLayout(args("model" to modelName, "name" to LAYOUT, "layout" to committed.toToml())))
        val clean = ok(tools.checkAnimationLayout(args("model" to modelName, "name" to LAYOUT, "resultId" to resultId)))
        assertEquals(0, clean["count"]!!.jsonPrimitive.content.toInt(), clean.toString())
        assertEquals(true, clean["withRun"]!!.jsonPrimitive.content.toBoolean())

        // Two defects: the queue drawn shorter than it gets, and its name shown over the pharmacists' name.
        val untidy = Json.parseToJsonElement(
            """[{"op": "queue", "name": "Pharmacists:Q", "maxShown": 1},
                {"op": "label", "kind": "queue", "name": "Pharmacists:Q", "visible": true, "dx": 60, "dy": -40}]"""
        ).jsonArray
        ok(tools.editAnimationLayout(args("model" to modelName, "name" to LAYOUT, "operations" to untidy)))
        val found = ok(tools.checkAnimationLayout(args("model" to modelName, "name" to LAYOUT, "resultId" to resultId)))
        val checks = found["findings"]!!.jsonArray.map { it.jsonObject["check"]!!.jsonPrimitive.content }.toSet()
        assertEquals(setOf("queue-too-short", "label-overlap"), checks, found.toString())

        // One fix made by hand, through the edit tool, from the operations the finding carries.
        val short = found["findings"]!!.jsonArray.map { it.jsonObject }.first { it["check"]!!.jsonPrimitive.content == "queue-too-short" }
        val operations = short["fix"]!!.jsonObject["operations"]!!.jsonArray
        ok(tools.editAnimationLayout(args("model" to modelName, "name" to LAYOUT, "operations" to operations)))
        val after = ok(tools.checkAnimationLayout(args("model" to modelName, "name" to LAYOUT, "resultId" to resultId)))
        assertEquals(listOf("label-overlap"), after["findings"]!!.jsonArray.map { it.jsonObject["check"]!!.jsonPrimitive.content })

        // The rest by Tidy, which saves the working layout and leaves nothing.
        val tidied = ok(tools.tidyAnimationLayout(args("model" to modelName, "name" to LAYOUT, "resultId" to resultId)))
        assertEquals(1, tidied["changes"]!!.jsonArray.size, tidied.toString())
        assertTrue(tidied["remaining"]!!.jsonArray.isEmpty(), tidied.toString())
        val final = ok(tools.checkAnimationLayout(args("model" to modelName, "name" to LAYOUT, "resultId" to resultId)))
        assertEquals(0, final["count"]!!.jsonPrimitive.content.toInt(), final.toString())

        // Without a run, only what shows at rest is judged, and the reply says so.
        val atRest = tools.checkAnimationLayout(args("model" to modelName, "name" to LAYOUT))
        assertEquals(false, ok(atRest)["withRun"]!!.jsonPrimitive.content.toBoolean())
    }

    private companion object {
        const val BUNDLE = "test.animation"
        const val MODEL = "Example01DriveThroughPharmacy"
        const val LAYOUT = "pharmacy"
    }
}
