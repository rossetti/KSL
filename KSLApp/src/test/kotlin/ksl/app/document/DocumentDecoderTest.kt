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


package ksl.app.document

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import ksl.app.animation.layout.LayoutDocuments
import ksl.app.config.ModelReference
import ksl.app.config.RunConfiguration
import ksl.app.config.RunConfigurationDocuments
import ksl.app.config.RunConfigurationJson
import ksl.app.config.RunConfigurationToml
import ksl.app.config.ScenarioSpec
import ksl.app.validation.FieldError
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What a reader's failure becomes: one error with a code and the path of the part it concerns, the same for every
 * document. The run configuration stands in for the others, which share the decoder.
 */
class DocumentDecoderTest {

    private val config = RunConfiguration(
        scenarios = listOf(
            ScenarioSpec(name = "first", modelReference = ModelReference.ByProviderId("MM1")),
            ScenarioSpec(name = "second", modelReference = ModelReference.ByProviderId("MM1")),
        )
    )

    private val jsonText = RunConfigurationJson.encode(config)
    private val tomlText = RunConfigurationToml.encode(config)

    /** [jsonText] with the second scenario's object changed by [change]. */
    private fun withSecondScenario(change: (JsonObject) -> JsonObject): String {
        val root = Json.parseToJsonElement(jsonText).jsonObject
        val scenarios = root.getValue("scenarios").jsonArray.toMutableList()
        scenarios[1] = change(scenarios[1].jsonObject)
        val edited = JsonObject(root + ("scenarios" to kotlinx.serialization.json.JsonArray(scenarios)))
        return edited.toString()
    }

    private fun JsonObject.with(key: String, value: JsonElement) = JsonObject(this + (key to value))

    private fun onlyError(decoded: Decoded<*>): FieldError {
        assertIs<Decoded.Invalid>(decoded, "the text was read")
        assertEquals(1, decoded.validation.errors.size, "errors were ${decoded.validation.errors}")
        return decoded.validation.errors.single()
    }

    @Test
    @DisplayName("a sound document reads in both formats")
    fun soundDocumentReadsInBothFormats() {
        assertEquals(config, RunConfigurationDocuments.decode(jsonText).valueOrNull())
        assertEquals(config, RunConfigurationDocuments.decode(tomlText).valueOrNull())
    }

    @Test
    @DisplayName("a JSON unknown key is reported at the object that holds it")
    fun jsonUnknownKey() {
        val error = onlyError(RunConfigurationDocuments.decode(withSecondScenario { it.with("nmae", JsonPrimitive("x")) }))
        assertEquals(DocumentDecoder.UNKNOWN_KEY, error.code)
        assertEquals("scenarios[1]", error.path)
        assertTrue("nmae" in error.message, error.message)
    }

    @Test
    @DisplayName("a JSON missing field is reported at the field, under the object that lacks it")
    fun jsonMissingField() {
        val error = onlyError(RunConfigurationDocuments.decode(withSecondScenario { JsonObject(it - "name") }))
        assertEquals(DocumentDecoder.MISSING_FIELD, error.code)
        assertEquals("scenarios[1].name", error.path)
        assertTrue("name" in error.message, error.message)
        assertTrue("$." !in error.message, "the message repeats the reader's path: ${error.message}")
    }

    @Test
    @DisplayName("a JSON value of the wrong type is reported at the field")
    fun jsonWrongType() {
        val error = onlyError(RunConfigurationDocuments.decode(withSecondScenario { it.with("name", buildJsonObject { }) }))
        assertEquals(DocumentDecoder.WRONG_TYPE, error.code)
        assertEquals("scenarios[1].name", error.path)
    }

    @Test
    @DisplayName("a JSON number where text belongs is of the wrong type")
    fun jsonNumberForText() {
        val error = onlyError(RunConfigurationDocuments.decode(withSecondScenario { it.with("name", JsonPrimitive(3)) }))
        assertEquals(DocumentDecoder.WRONG_TYPE, error.code, error.message)
        assertEquals("scenarios[1].name", error.path)
    }

    @Test
    @DisplayName("JSON whose syntax is broken is unreadable")
    fun jsonBrokenSyntax() {
        for (text in listOf("{ this is not json", "{\"outputConfig\" {}}", "{\"scenarios\": [,]}")) {
            val read = RunConfigurationDocuments.decode(text)
            assertIs<Decoded.Invalid>(read, "$text was read")
            val error = read.validation.errors.single()
            assertEquals(DocumentDecoder.UNREADABLE, error.code, "$text: ${error.message}")
        }
    }

    @Test
    @DisplayName("a JSON subtype that does not exist names the subtypes that do")
    fun jsonUnknownType() {
        val error = onlyError(
            RunConfigurationDocuments.decode(
                withSecondScenario {
                    it.with("modelReference", buildJsonObject { put("type", JsonPrimitive("byNothing")) })
                }
            )
        )
        assertEquals(DocumentDecoder.UNKNOWN_TYPE, error.code)
        assertEquals("scenarios[1].modelReference.type", error.path)
        assertTrue("byNothing" in error.message && "byProviderId" in error.message, error.message)
    }

    @Test
    @DisplayName("a JSON value a constructor refuses is an invalid document")
    fun jsonConstructorRefusal() {
        val error = onlyError(RunConfigurationDocuments.decode(withSecondScenario { it.with("name", JsonPrimitive("")) }))
        assertEquals(DocumentDecoder.INVALID_DOCUMENT, error.code)
    }

    @Test
    @DisplayName("JSON cut short is unreadable, and the JSON reader's message is the one reported")
    fun jsonCutShort() {
        val error = onlyError(RunConfigurationDocuments.decode(jsonText.take(jsonText.length / 2)))
        assertEquals(DocumentDecoder.UNREADABLE, error.code)
        assertTrue("TOML" !in error.message, "the fallback's failure was reported: ${error.message}")
    }

    @Test
    @DisplayName("a TOML unknown key is reported with the key it names")
    fun tomlUnknownKey() {
        val error = onlyError(RunConfigurationDocuments.decode("nmae = \"x\"\n$tomlText"))
        assertEquals(DocumentDecoder.UNKNOWN_KEY, error.code)
        assertTrue("nmae" in error.message, error.message)
    }

    @Test
    @DisplayName("a TOML subtype that does not exist names the subtypes that do")
    fun tomlUnknownType() {
        val text = tomlText.replaceFirst("type = \"byProviderId\"", "type = \"byNothing\"")
        assertTrue(text != tomlText, "the fixture's TOML has no model reference type line")
        val error = onlyError(RunConfigurationDocuments.decode(text))
        assertEquals(DocumentDecoder.UNKNOWN_TYPE, error.code)
        assertTrue("byNothing" in error.message && "byProviderId" in error.message, error.message)
        // The model reference sits in a list of scenarios, so no one path can be named.
        assertEquals("", error.path)
    }

    @Test
    @DisplayName("TOML that does not parse is unreadable")
    fun tomlThatDoesNotParse() {
        val error = onlyError(RunConfigurationDocuments.decode("[[scenarios]]\nname = "))
        assertEquals(DocumentDecoder.UNREADABLE, error.code)
    }

    @Test
    @DisplayName("a validator's errors come after a successful read")
    fun validatorRunsAfterTheRead() {
        val repeated = config.copy(scenarios = config.scenarios.map { it.copy(name = "same") })
        val decoded = RunConfigurationDocuments.decodeAndValidate(RunConfigurationJson.encode(repeated), provider = null)
        assertIs<Decoded.Invalid>(decoded)
        assertTrue(decoded.validation.errors.any { it.code == "SCENARIO_NAME_DUPLICATE" }, "${decoded.validation.errors}")
    }

    @Test
    @DisplayName("a layout file that cannot be opened is unreadable")
    fun layoutFileThatCannotBeOpened(@TempDir dir: Path) {
        val error = onlyError(LayoutDocuments.read(dir.resolve("absent.json")))
        assertEquals(DocumentDecoder.UNREADABLE, error.code)
        assertTrue("absent.json" in error.message, error.message)
    }

    @Test
    @DisplayName("a configuration file is read as TOML, and one in JSON or one that cannot be opened does not read")
    fun configurationFileIsReadAsToml(@TempDir dir: Path) {
        val config = RunConfiguration(scenarios = listOf(ScenarioSpec("s", ModelReference.ByProviderId("m"))))
        val toml = dir.resolve("run.toml").also { java.nio.file.Files.writeString(it, RunConfigurationToml.encode(config)) }
        assertEquals(config, RunConfigurationDocuments.readToml(toml).valueOrNull())
        val json = dir.resolve("run.json").also { java.nio.file.Files.writeString(it, RunConfigurationJson.encode(config)) }
        assertIs<Decoded.Invalid>(RunConfigurationDocuments.readToml(json), "a JSON file does not read as TOML")
        val error = onlyError(RunConfigurationDocuments.readToml(dir.resolve("absent.toml")))
        assertEquals(DocumentDecoder.UNREADABLE, error.code)
        assertTrue("configuration file" in error.message && "absent.toml" in error.message, error.message)
        assertTrue("no such file" in error.message, error.message)
    }
}
