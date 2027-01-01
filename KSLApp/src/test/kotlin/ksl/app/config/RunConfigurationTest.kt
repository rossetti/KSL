package ksl.app.config

import ksl.controls.experiments.ExecutionMode
import ksl.examples.book.appendixD.GIGcQueue
import ksl.simulation.Model
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Round-trip tests for [RunConfiguration].  Document-orchestration behavior is covered by
 * `ScenarioOrchestratorTest` and `SingleRunOrchestratorTest`; this file
 * focuses on the data type and its codecs.
 *
 * Notes on the reshape:
 *  - `RunConfiguration` no longer carries `modelReference` or
 *    `experimentRunParameters` at the document level.  Every scenario
 *    is self-contained.
 *  - The `buildModel(provider)` method is gone — the orchestrator
 *    builds each scenario's model independently from
 *    `spec.modelReference`.
 *  - Override semantics for run parameters now mirror controls /
 *    RV-overrides: partial, per-key, applied on top of the model's
 *    intrinsic defaults at submit time.
 */
class RunConfigurationTest {

    private fun mm1Scenario(scenarioName: String = "MM1_default"): ScenarioSpec {
        // Build a reference model just to capture its defaults verbatim.
        // Folding those defaults into runOverrides exercises every nullable
        // override field through the codecs.
        val ref = Model("MM1", autoCSVReports = false)
        GIGcQueue(ref, numServers = 1, name = "MM1Queue")
        ref.numberOfReplications = 10
        ref.lengthOfReplication = 500.0
        return ScenarioSpec(
            name = scenarioName,
            modelReference = ModelReference.ByProviderId("MM1"),
            runOverrides = ref.extractRunParameters().toOverrides()
        )
    }

    private fun mm1Config(): RunConfiguration =
        RunConfiguration(scenarios = listOf(mm1Scenario()))

    @Test
    fun `RunConfiguration round-trips through JSON`() {
        val config  = mm1Config()
        val decoded = RunConfigurationJson.decode(RunConfigurationJson.encode(config))
        assertEquals(config, decoded)
    }

    @Test
    fun `RunConfiguration round-trips through TOML`() {
        val config  = mm1Config()
        val decoded = RunConfigurationToml.decode(RunConfigurationToml.encode(config))
        assertEquals(config, decoded)
    }

    @Test
    fun `a stream advance beyond the Int range round-trips through both codecs`() {
        val config = RunConfiguration(
            scenarios = listOf(
                mm1Scenario().copy(
                    runOverrides = ExperimentRunOverrides(numberOfStreamAdvancesPriorToRunning = 3_000_000_000L)
                )
            )
        )
        assertEquals(config, RunConfigurationJson.decode(RunConfigurationJson.encode(config)))
        assertEquals(config, RunConfigurationToml.decode(RunConfigurationToml.encode(config)))
    }

    @Test
    fun `RunConfiguration with multiple scenarios round-trips through JSON`() {
        val config = RunConfiguration(
            scenarios = listOf(
                mm1Scenario("LowLoad"),
                mm1Scenario("HighLoad").copy(
                    rvOverrides = listOf(
                        RVParameterOverride("MM1:ServiceTime", "mean", 0.7)
                    )
                )
            )
        )
        val decoded = RunConfigurationJson.decode(RunConfigurationJson.encode(config))
        assertEquals(config, decoded)
    }

    @Test
    fun `RunConfiguration with bundleRefs round-trips through TOML`() {
        val config = RunConfiguration(
            bundleRefs = listOf(
                BundleRef(paths = listOf("./bundles/mm1.jar"), bundleId = "edu.example.mm1"),
                BundleRef(paths = emptyList(), bundleId = "edu.example.lk-inventory")
            )
        )
        val decoded = RunConfigurationToml.decode(RunConfigurationToml.encode(config))
        assertEquals(config, decoded)
    }

    @Test
    fun `empty RunConfiguration round-trips through both codecs`() {
        val config = RunConfiguration()
        val jsonDecoded = RunConfigurationJson.decode(RunConfigurationJson.encode(config))
        val tomlDecoded = RunConfigurationToml.decode(RunConfigurationToml.encode(config))
        assertEquals(config, jsonDecoded)
        assertEquals(config, tomlDecoded)
    }

    @Test
    @DisplayName("a repeated scenario name reads, and the validator reports it at its path")
    fun repeatedScenarioNameReachesTheValidator() {
        val config = RunConfiguration(scenarios = listOf(mm1Scenario("same"), mm1Scenario("same")))
        for (text in listOf(RunConfigurationJson.encode(config), RunConfigurationToml.encode(config))) {
            val decoded = RunConfigurationDocuments.decodeAndValidate(text, provider = null)
            val errors = decoded.validation.errors
            assertTrue(decoded is ksl.app.document.Decoded.Invalid, "a repeated name was accepted")
            assertTrue(
                errors.any { it.code == "SCENARIO_NAME_DUPLICATE" && it.path == "scenarios[1].name" },
                "the repeated name was not reported at scenarios[1].name: $errors"
            )
        }
    }

    @Test
    @DisplayName("a repeated bundle id reads, and the validator reports it at its path")
    fun repeatedBundleIdReachesTheValidator() {
        val config = RunConfiguration(
            scenarios = listOf(mm1Scenario("one")),
            bundleRefs = listOf(BundleRef(bundleId = "b"), BundleRef(bundleId = "b"))
        )
        val decoded = RunConfigurationDocuments.decodeAndValidate(RunConfigurationJson.encode(config), provider = null)
        assertTrue(
            decoded.validation.errors.any {
                it.code == "BUNDLE_REF_BUNDLE_ID_DUPLICATE" && it.path == "bundleRefs[1].bundleId"
            },
            "the repeated bundle id was not reported at bundleRefs[1].bundleId: ${decoded.validation.errors}"
        )
    }

    // ── OutputConfig field on RunConfiguration ───────────────────────────────

    @Test
    fun `RunConfiguration carries default OutputConfig when not specified`() {
        val config = RunConfiguration()
        assertEquals(OutputConfig(), config.outputConfig)
    }

    @Test
    fun `RunConfiguration with default OutputConfig round-trips through both codecs`() {
        val config = mm1Config()
        val jsonDecoded = RunConfigurationJson.decode(RunConfigurationJson.encode(config))
        val tomlDecoded = RunConfigurationToml.decode(RunConfigurationToml.encode(config))
        assertEquals(config, jsonDecoded)
        assertEquals(config, tomlDecoded)
        assertEquals(OutputConfig(), jsonDecoded.outputConfig)
        assertEquals(OutputConfig(), tomlDecoded.outputConfig)
    }

    @Test
    fun `RunConfiguration with non-default OutputConfig round-trips through JSON`() {
        val config = mm1Config().copy(
            outputConfig = OutputConfig(
                enableKSLDatabase = true,
                enableReplicationCSV = true,
                enableExperimentCSV = true,
                reports = setOf(ReportFormat.HTML, ReportFormat.MARKDOWN)
            )
        )
        val decoded = RunConfigurationJson.decode(RunConfigurationJson.encode(config))
        assertEquals(config, decoded)
    }

    @Test
    fun `RunConfiguration with non-default OutputConfig round-trips through TOML`() {
        val config = mm1Config().copy(
            outputConfig = OutputConfig(
                enableKSLDatabase = true,
                enableReplicationCSV = true,
                enableExperimentCSV = true,
                reports = setOf(ReportFormat.HTML, ReportFormat.MARKDOWN)
            )
        )
        val decoded = RunConfigurationToml.decode(RunConfigurationToml.encode(config))
        assertEquals(config, decoded)
    }

    @Test
    fun `RunConfiguration with empty reports set round-trips through both codecs`() {
        val config = mm1Config().copy(outputConfig = OutputConfig(reports = emptySet()))
        val jsonDecoded = RunConfigurationJson.decode(RunConfigurationJson.encode(config))
        val tomlDecoded = RunConfigurationToml.decode(RunConfigurationToml.encode(config))
        assertEquals(config, jsonDecoded)
        assertEquals(config, tomlDecoded)
        kotlin.test.assertTrue(jsonDecoded.outputConfig.reports.isEmpty())
        kotlin.test.assertTrue(tomlDecoded.outputConfig.reports.isEmpty())
    }

    // ── Welch warm-up fields on OutputConfig ─────────────────────────────────

    private fun welchConfig(): RunConfiguration = mm1Config().copy(
        outputConfig = OutputConfig(
            enableWelchAnalysis = true,
            welchResponses = listOf(
                WelchResponseSpec("MM1Queue:SystemTime", 1.0),
                WelchResponseSpec("MM1Queue:NumInSystem", 10.0)
            )
        )
    )

    @Test
    @DisplayName("OutputConfig with Welch fields round-trips through JSON")
    fun welchOutputConfigRoundTripsThroughJson() {
        val config = welchConfig()
        val decoded = RunConfigurationJson.decode(RunConfigurationJson.encode(config))
        assertEquals(config, decoded)
    }

    @Test
    @DisplayName("OutputConfig with Welch fields round-trips through TOML")
    fun welchOutputConfigRoundTripsThroughToml() {
        val config = welchConfig()
        val decoded = RunConfigurationToml.decode(RunConfigurationToml.encode(config))
        assertEquals(config, decoded)
    }

    @Test
    @DisplayName("Legacy TOML lacking Welch keys decodes with documented defaults")
    fun legacyTomlWithoutWelchKeysDecodesWithDefaults() {
        // A pre-Welch document: OutputConfig section carries only the
        // original fields.  The decoder must supply every welch* default
        // so old configs keep working unchanged.
        val legacy = """
            executionMode = "SEQUENTIAL"
            scenarios = []
            bundleRefs = []

            [outputConfig]
            enableKSLDatabase = false
            enableReplicationCSV = false
            enableExperimentCSV = false
            reports = ["HTML"]

            [tracingConfig]
            flushEveryNEvents = 1000
        """.trimIndent()
        val cfg = RunConfigurationToml.decode(legacy).outputConfig
        assertEquals(false, cfg.enableWelchAnalysis)
        assertTrue(cfg.welchResponses.isEmpty())
        // Trace fields were added later than Welch — same legacy guarantee.
        assertEquals(false, cfg.enableResponseTrace)
        assertTrue(cfg.traceResponses.isEmpty())
    }

    // ── Response-trace fields on OutputConfig ────────────────────────────────

    private fun traceConfig(): RunConfiguration = mm1Config().copy(
        outputConfig = OutputConfig(
            enableResponseTrace = true,
            traceResponses = listOf(
                TraceResponseSpec("MM1Queue:SystemTime", maxReplications = 1),
                TraceResponseSpec("MM1Queue:NumInSystem", maxReplications = 3)
            )
        )
    )

    @Test
    @DisplayName("OutputConfig with trace fields round-trips through JSON")
    fun traceOutputConfigRoundTripsThroughJson() {
        val config = traceConfig()
        val decoded = RunConfigurationJson.decode(RunConfigurationJson.encode(config))
        assertEquals(config, decoded)
    }

    @Test
    @DisplayName("OutputConfig with trace fields round-trips through TOML")
    fun traceOutputConfigRoundTripsThroughToml() {
        val config = traceConfig()
        val decoded = RunConfigurationToml.decode(RunConfigurationToml.encode(config))
        assertEquals(config, decoded)
    }

    // ── ExecutionMode field on RunConfiguration ──────────────────────────────

    @Test
    fun `RunConfiguration defaults to SEQUENTIAL execution mode`() {
        val config = RunConfiguration()
        assertEquals(ExecutionMode.SEQUENTIAL, config.executionMode)
    }

    @Test
    fun `RunConfiguration with default ExecutionMode round-trips through both codecs`() {
        val config = mm1Config()
        val jsonDecoded = RunConfigurationJson.decode(RunConfigurationJson.encode(config))
        val tomlDecoded = RunConfigurationToml.decode(RunConfigurationToml.encode(config))
        assertEquals(config, jsonDecoded)
        assertEquals(config, tomlDecoded)
        assertEquals(ExecutionMode.SEQUENTIAL, jsonDecoded.executionMode)
        assertEquals(ExecutionMode.SEQUENTIAL, tomlDecoded.executionMode)
    }

    @Test
    fun `RunConfiguration with CONCURRENT execution mode round-trips through JSON`() {
        val config = mm1Config().copy(executionMode = ExecutionMode.CONCURRENT)
        val decoded = RunConfigurationJson.decode(RunConfigurationJson.encode(config))
        assertEquals(config, decoded)
        assertEquals(ExecutionMode.CONCURRENT, decoded.executionMode)
    }

    @Test
    fun `RunConfiguration with CONCURRENT execution mode round-trips through TOML`() {
        val config = mm1Config().copy(executionMode = ExecutionMode.CONCURRENT)
        val decoded = RunConfigurationToml.decode(RunConfigurationToml.encode(config))
        assertEquals(config, decoded)
        assertEquals(ExecutionMode.CONCURRENT, decoded.executionMode)
    }

    // ── Self-documenting comments ──────────────────────────────────────

    @Test
    fun `encoded TOML carries the document header banner`() {
        val text = RunConfigurationToml.encode(mm1Config())
        // Banner anchor lines — narrow enough that a typo or accidental
        // deletion fails the test, broad enough that re-wording the
        // body text doesn't.
        assertTrue(text.contains("KSL Run Configuration"), "missing banner title")
        assertTrue(text.contains("Document layout"), "missing layout section")
        assertTrue(text.contains("Editing guidelines"), "missing editing-guidelines section")
        // First non-comment content must be the first section.  With
        // the reorder, that's [outputConfig].
        val firstSection = text.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("[") && !it.startsWith("[[") }
        assertEquals("[outputConfig]", firstSection,
            "Encoded order should start with [outputConfig]; got: $firstSection")
    }

    @Test
    fun `encoded TOML attaches a per-field comment to a sampling of fields`() {
        val text = RunConfigurationToml.encode(mm1Config())
        // The annotation text for analysisName mentions the sanitised
        // subdirectory layout — a stable phrase we can grep on.
        assertTrue(
            text.contains("<workspace>/output/<analysisName>/"),
            "OutputConfig.analysisName comment did not appear in encoded text"
        )
        // The databasePolicy comment lists both allowed values.  Enum
        // names are quoted with single quotes in the comment text
        // because tomlkt's TomlCommentWriter would escape double
        // quotes to \" — single quotes pass through unaltered.
        assertTrue(
            text.contains("'OVERWRITE'") && text.contains("'NEW'"),
            "DatabasePolicy comment did not appear in encoded text"
        )
        // ScenarioSpec.name comment references uniqueness.
        assertTrue(
            text.contains("unique within this document"),
            "ScenarioSpec.name uniqueness comment did not appear"
        )
    }

    @Test
    fun `legacy TOML lacking the new comments still decodes`() {
        // Hand-rolled TOML in the pre-comment shape — only field
        // values, no banner, no per-field comments.  Decoder must
        // accept it unchanged (kotlinx-serialization TOML ignores
        // comments at decode time; this guards against any
        // hypothetical regression there).
        val legacy = """
            executionMode = "SEQUENTIAL"
            scenarios = []
            bundleRefs = []

            [outputConfig]
            enableKSLDatabase = true
            enableReplicationCSV = false
            enableExperimentCSV = false
            reports = ["HTML"]

            [tracingConfig]
            flushEveryNEvents = 1000
        """.trimIndent()
        val decoded = RunConfigurationToml.decode(legacy)
        assertEquals(ExecutionMode.SEQUENTIAL, decoded.executionMode)
        assertTrue(decoded.outputConfig.enableKSLDatabase)
        assertEquals("Untitled", decoded.outputConfig.analysisName)
        assertTrue(decoded.scenarios.isEmpty())
    }
}
