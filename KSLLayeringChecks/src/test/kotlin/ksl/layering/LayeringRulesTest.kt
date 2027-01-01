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

package ksl.layering

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The layering rules of the build, checked against the code. Each test reads the module graph Gradle reports and
 * the sources of the modules the rule covers, checks first that it found them, and then fails with one line per
 * offence and what to do about it.
 */
class LayeringRulesTest {

    @Test
    @DisplayName("No desktop app depends on another")
    fun desktopAppsDependOnNoOtherApp() {
        val apps = graph.directories.keys.filter { LayeringRules.isDesktop(it) }
        assertTrue(apps.size >= 9, "expected the nine desktop modules in the module graph, found $apps")
        report(
            LayeringRules.desktopAppDependencies(graph),
            "No desktop app depends on another",
            "A desktop app may depend on KSLAppSwingCommon, never on another app. Move what both need into " +
                "KSLAppSwingCommon or KSLApp.",
        )
    }

    @Test
    @DisplayName("Server transports name application data only")
    fun transportsNameApplicationDataOnly() {
        LayeringRules.TRANSPORTS.forEach { requireSources(it) }
        report(
            rule2.violations.map { it.toString() },
            "Server transports name application data only",
            "Route the work through a capability service in KSLServiceCore. If a decision accepts the departure, " +
                "add it to layering-departures.txt; a data type that is not a data class, enum, sealed type or " +
                "annotation goes in data-vocabulary.txt.",
        )
    }

    @Test
    @DisplayName("No server transport decodes a document")
    fun transportsDecodeNoDocument() {
        LayeringRules.TRANSPORTS.forEach { requireSources(it) }
        report(
            LayeringRules.transportsDecodeNoDocument(index),
            "No server transport decodes a document",
            "Pass the document's text to its capability service, which decodes and validates it through the " +
                "document's KSLApp decoder and answers Invalid with the validation result when it does not read.",
        )
    }

    @Test
    @DisplayName("No server transport reaches the settings but through the workspace service")
    fun transportsReachNoSettings() {
        LayeringRules.TRANSPORTS.forEach { requireSources(it) }
        report(
            LayeringRules.transportsReachNoSettings(index),
            "No server transport reaches the settings but through the workspace service",
            "Ask the server's WorkspaceService (KSLServiceCore) for the workspace, its folders or a safe name.",
        )
    }

    @Test
    @DisplayName("Only the application layer ends submitted work")
    fun lifecyclesLiveInTheApplication() {
        requireSources(LayeringRules.APPLICATION)
        report(
            LayeringRules.lifecyclesLiveInTheApplication(index),
            "Only the application layer ends submitted work",
            "Build the work's handle on the shared session lifecycle in KSLApp instead of pairing an event flow " +
                "with a result of your own. If a decision accepts the departure, add the file to " +
                "LayeringRules.LIFECYCLE_EXCEPTIONS with its reason.",
        )
        report(
            LayeringRules.staleLifecycleExceptions(index),
            "Every listed lifecycle exception still owns an event flow and a result",
            "Remove the entry from LayeringRules.LIFECYCLE_EXCEPTIONS.",
        )
    }

    @Test
    @DisplayName("Desktop apps drive sessions, not orchestrators")
    fun desktopAppsUseNoOrchestrator() {
        graph.directories.keys.filter { LayeringRules.isDesktop(it) }.forEach { requireSources(it) }
        report(
            rule3.violations.map { it.toString() },
            "Desktop apps drive sessions, not orchestrators",
            "Submit through a KSLApp session (KSLAppSession with a RunSpec, or the task's own session) instead.",
        )
    }

    @Test
    @DisplayName("Nothing below the capability layer names it")
    fun libraryAndApplicationNameNoService() {
        requireSources("KSLCore")
        requireSources(LayeringRules.APPLICATION)
        report(
            LayeringRules.belowTheCapabilityLayer(index, graph),
            "Nothing below the capability layer names it",
            "KSLCore names only itself, and KSLApp only KSLCore and itself. Move the type down, or the code up.",
        )
    }

    @Test
    @DisplayName("No module declares in a package of KSLCore or KSLApp")
    fun noModuleDeclaresInALowerLayersPackage() {
        requireSources("KSLCore")
        requireSources(LayeringRules.APPLICATION)
        report(
            LayeringRules.sharedLowerPackages(index),
            "No module declares in a package of KSLCore or KSLApp",
            "A file in a lower layer's package sees its names without importing them, out of the checks' sight. " +
                "Give the file a package of its own module.",
        )
    }

    @Test
    @DisplayName("Library and application comments name no higher type")
    fun libraryAndApplicationCommentsNameNoHigherType() {
        requireSources("KSLCore")
        requireSources(LayeringRules.APPLICATION)
        report(
            LayeringRules.commentsNameNoHigherType(index),
            "Library and application comments name no higher type",
            "A reader of KSLCore or KSLApp cannot open a class of the desktop apps, the service layer or the " +
                "servers. Describe it by its role instead (the scenario app, the server's model provider).",
        )
    }

    @Test
    @DisplayName("Every listed departure and vocabulary entry is still in the code")
    fun everyListedDepartureIsStillThere() {
        val stale = LayeringRules.staleDepartures(departures, rule2, rule3).map { "departure: $it" } +
            LayeringRules.unusedVocabulary(vocabulary, rule2).map { "vocabulary: $it" }
        report(
            stale,
            "Every listed departure and vocabulary entry is still in the code",
            "Nothing names these any more: remove them from layering-departures.txt or data-vocabulary.txt.",
        )
    }

    @Test
    @DisplayName("The animation layout comes from the application layer")
    fun noSourceUsesTheLibraryLayout() {
        val browser = "KSLAnimationCore"
        val files = graph.directories
            .filterKeys { it != "KSLCore" && it != SELF }
            .flatMap { (module, dir) -> SourceIndex.sourcesUnder(root, module, "$dir/src", setOf("kt")) } +
            SourceIndex.sourcesUnder(root, browser, "$browser/src", setOf("kt"))
        assertTrue(files.any { it.module == browser }, "found no sources of the browser build under $browser/src")
        assertTrue(files.size > 1000, "expected the sources of every module, found ${files.size} files")
        // The browser build's own tests live in package ksl.animation and compile against its reader, not KSLCore.
        report(
            LayeringRules.libraryLayoutUses(files) { it.module == browser },
            "The animation layout comes from the application layer",
            "KSLCore's copy of the animation layout, its DSL and its scaffold are kept for older code only. Use " +
                "the suite's layout type in ksl.app.animation.layout instead.",
        )
    }

    private fun requireSources(module: String) {
        assertTrue(module in graph.directories, "the module graph does not list $module")
        assertTrue(index.filesOf(module).isNotEmpty(), "found no main sources of $module")
    }

    private fun report(offences: List<String>, rule: String, remedy: String) {
        if (offences.isEmpty()) return
        fail(buildString {
            appendLine("$rule: ${offences.size} offence${if (offences.size == 1) "" else "s"}")
            offences.forEach { appendLine("  $it") }
            append(remedy)
        })
    }

    companion object {
        private const val SELF = "KSLLayeringChecks"

        private val root: File by lazy { File(property("ksl.layering.root")) }

        private val graph: ModuleGraph by lazy {
            ModuleGraph.parse(File(property("ksl.layering.graph")).readLines()).also {
                check(it.directories.size >= 20) { "the module graph lists only ${it.directories.keys}" }
            }
        }

        private val index: SourceIndex by lazy {
            SourceIndex.readMainSources(root, graph.directories.filterKeys { it != SELF })
        }

        private val departures: List<ListEntry> by lazy { ListEntry.parse(resource("layering-departures.txt")) }
        private val vocabulary: List<ListEntry> by lazy { ListEntry.parse(resource("data-vocabulary.txt")) }
        private val rule2: RuleResult by lazy { LayeringRules.transportsNameData(index, vocabulary, departures) }
        private val rule3: RuleResult by lazy { LayeringRules.desktopAppsUseNoOrchestrator(index, departures) }

        private fun property(name: String): String =
            System.getProperty(name) ?: error("system property $name is not set; run the tests through Gradle")

        private fun resource(name: String): String =
            LayeringRulesTest::class.java.getResource("/$name")?.readText() ?: error("missing test resource $name")
    }
}
