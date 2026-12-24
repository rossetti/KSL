package ksl.app.bundle

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import ksl.app.config.BundleManifest
import ksl.app.config.BundleManifestToml
import ksl.app.config.ModelManifestEntry
import ksl.modeling.variable.RandomVariable
import ksl.simulation.Model
import ksl.simulation.ModelInputKind
import ksl.utilities.random.rvariable.ExponentialRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A bundle's embedded descriptor is read whether a release before or after this one wrote it. */
class LoadedBundleDescriptorTest {

    @TempDir
    lateinit var tmp: Path

    private val json = Json { allowSpecialFloatingPointValues = true; encodeDefaults = true }

    private fun manifest() = BundleManifest(
        bundleId = "test.bundle.descriptors",
        displayName = "Descriptor Bundle",
        description = "A bundle with a hand-written descriptor.",
        version = "1.0.0",
        kslApiVersion = "1.2",
        models = listOf(
            ModelManifestEntry(
                modelId = "fixture-model",
                builderClass = FixtureTestBuilder::class.java.name,
                displayName = "Model",
                description = "Minimal model.",
                supportedApps = setOf(KSLAppKind.SINGLE),
            ),
        ),
    )

    /** A descriptor as JSON, from a model with one random variable. */
    private fun descriptorJson(): JsonObject {
        val model = Model("fixture-model", autoCSVReports = false)
        RandomVariable(model, ExponentialRV(2.0, 1), "Service")
        return json.parseToJsonElement(model.modelDescriptor().toJson()).jsonObject
    }

    private fun bundleWith(descriptor: JsonObject): Path {
        val target = tmp.resolve("descriptors.jar")
        JarOutputStream(Files.newOutputStream(target), Manifest()).use { jar ->
            val entryName = FixtureTestBuilder::class.java.name.replace('.', '/') + ".class"
            jar.putNextEntry(JarEntry(entryName))
            FixtureTestBuilder::class.java.classLoader.getResourceAsStream(entryName)!!.use { it.copyTo(jar) }
            jar.closeEntry()
            jar.putNextEntry(JarEntry(BundleLayout.BUNDLE_TOML))
            jar.write(BundleManifestToml.encode(manifest()).toByteArray(Charsets.UTF_8))
            jar.closeEntry()
            jar.putNextEntry(JarEntry(BundleLayout.descriptorPath("fixture-model")))
            jar.write(descriptor.toString().toByteArray(Charsets.UTF_8))
            jar.closeEntry()
        }
        return target
    }

    @Test
    @DisplayName("A descriptor from a later release, with a new field and an input of a new kind, is read without them")
    fun laterDescriptorReads() {
        val base = descriptorJson()
        val inputs = base.getValue("inputs").jsonArray
        val future = JsonObject(inputs.first().jsonObject + ("kind" to JsonPrimitive("SOME_LATER_KIND")) +
                ("key" to JsonPrimitive("Service.later")))
        val later = JsonObject(base + ("inputs" to JsonArray(inputs + future)) +
                ("addedLater" to JsonPrimitive("a field this release does not know")))
        BundleLoader.loadJar(bundleWith(later)).first().use { lb ->
            val d = lb.descriptorFor("fixture-model")
            val keys = d.inputs!!.map { it.key }
            assertEquals(inputs.map { it.jsonObject.getValue("key").toString().trim('"') }, keys)
            assertEquals(ModelInputKind.DOUBLE_PARAMETER, d.inputs!!.single { it.key == "Service.mean" }.kind)
        }
    }

    @Test
    @DisplayName("A descriptor that is present but cannot be read is reported as unreadable, not as missing")
    fun unreadableDescriptorIsNotMissing() {
        val broken = JsonObject(descriptorJson() + ("modelName" to JsonArray(listOf())))
        BundleLoader.loadJar(bundleWith(broken)).first().use { lb ->
            assertEquals(emptyList(), lb.missingDescriptors())
            val e = assertFailsWith<IncompleteBundleException> { lb.descriptorFor("fixture-model") }
            assertTrue(e.message!!.contains("cannot be read"), e.message)
            assertFalse(e.message!!.contains("has no embedded descriptor"), e.message)
        }
    }

    @Test
    @DisplayName("A descriptor from an earlier release, without the inputs listing, reads with it null")
    fun earlierDescriptorReads() {
        val earlier = JsonObject(descriptorJson() - "inputs" - "conditionalResponses")
        BundleLoader.loadJar(bundleWith(earlier)).first().use { lb ->
            val d = lb.descriptorFor("fixture-model")
            assertNull(d.inputs)
            assertNull(d.conditionalResponses)
        }
    }
}
