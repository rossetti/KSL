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
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The reader and the rules on small source fixtures, so a check cannot pass by misreading the code. */
class SourceIndexTest {

    private val app = SourceFile(
        "KSLApp", "KSLApp/src/main/kotlin/ksl/app/Things.kt",
        """
        package ksl.app.things

        @Serializable data class Config(val n: Int)
        enum class Kind { A, B }
        sealed interface Event
        fun interface Listener { fun heard() }
        object Runner {
            class Report(val ok: Boolean)
        }
        fun List<Int>.total(): Int = sum()
        private fun hidden() = 1
        internal val limit = 3
        class Builder
        """.trimIndent(),
    )

    private fun transport(text: String) =
        SourceFile("KSLServerMcp", "KSLServerMcp/src/main/kotlin/ksl/server/mcp/Tool.kt", text.trimIndent())

    @Test
    @DisplayName("Declarations are read with their kinds, and private ones are left out")
    fun declarationKindsAreRead() {
        val index = SourceIndex(listOf(app))
        val kinds = index.declarations.mapValues { it.value.single().kind }
        assertEquals(
            mapOf(
                "ksl.app.things.Config" to DeclarationKind.DATA_CLASS,
                "ksl.app.things.Kind" to DeclarationKind.ENUM_CLASS,
                "ksl.app.things.Event" to DeclarationKind.SEALED_INTERFACE,
                "ksl.app.things.Listener" to DeclarationKind.FUN_INTERFACE,
                "ksl.app.things.Runner" to DeclarationKind.OBJECT,
                "ksl.app.things.total" to DeclarationKind.FUNCTION,
                "ksl.app.things.limit" to DeclarationKind.PROPERTY,
                "ksl.app.things.Builder" to DeclarationKind.CLASS,
            ),
            kinds,
        )
    }

    @Test
    @DisplayName("Names in comments, KDoc and strings are not references")
    fun commentsAndStringsAreNotReferences() {
        val tool = transport(
            """
            package ksl.server.mcp

            // ksl.app.things.Builder in a line comment
            /** ksl.app.things.Runner in KDoc, /* nested ksl.app.things.Kind */ still KDoc */
            val message = "ksl.app.things.Builder in a string"
            val raw = ${"\"\"\""}ksl.app.things.Runner in a raw string${"\"\"\""}
            val c = '"'
            val real = ksl.app.things.Config(1)
            """,
        )
        val refs = SourceIndex(listOf(app, tool)).references.filter { it.module == "KSLServerMcp" }
        assertEquals(listOf("ksl.app.things.Config"), refs.map { it.written })
        assertEquals(8, refs.single().line)
    }

    @Test
    @DisplayName("Comments of the lower layers name no type declared only above them")
    fun lowerCommentsNameNoHigherType() {
        val swing = SourceFile(
            "KSLAppSwingCommon", "KSLAppSwingCommon/src/main/kotlin/ksl/app/swing/Panel.kt",
            "package ksl.app.swing\n\nclass ParameterPanel\nclass RunConfiguration\nclass StringOnlyPanel\n" +
                "object Notifications\nfun HelperFunction() = 1\n",
        )
        val core = SourceFile(
            "KSLCore", "KSLCore/src/main/kotlin/ksl/core/Thing.kt",
            """
            package ksl.core

            /** Shown by the ParameterPanel, see also ksl.app.things.Builder and ksl.core.Thing. */
            class Thing
            // A RunConfiguration is also declared here, so naming it is fine; HelperFunction is no type.
            // Sample code may build a DriveThroughPharmacy from ksl.examples.DriveThroughPharmacy.
            // Shown through `Notifications.show` by KSLAppSwingCommon; KSLExamples teaches.
            class RunConfiguration
            val text = "StringOnlyPanel in a string"
            """.trimIndent(),
        )
        val example = SourceFile(
            "KSLExamples", "KSLExamples/src/main/kotlin/ksl/examples/Pharmacy.kt",
            "package ksl.examples\n\nclass DriveThroughPharmacy\n",
        )
        val application = SourceFile(
            "KSLApp", "KSLApp/src/main/kotlin/ksl/app/Editor.kt",
            "package ksl.app\n\n// Hosts a ParameterPanel; a RunConfiguration and KSLCore are below.\nclass Editor\n",
        )
        val offences = LayeringRules.commentsNameNoHigherType(
            SourceIndex(listOf(app, swing, core, example, application)),
        )
        assertEquals(
            listOf(
                "KSLCore  KSLCore/src/main/kotlin/ksl/core/Thing.kt:3  ksl.app.things.Builder (declared in KSLApp)",
                "KSLCore  KSLCore/src/main/kotlin/ksl/core/Thing.kt:3  ParameterPanel (declared in KSLAppSwingCommon)",
                "KSLCore  KSLCore/src/main/kotlin/ksl/core/Thing.kt:7  Notifications (declared in KSLAppSwingCommon)",
                "KSLCore  KSLCore/src/main/kotlin/ksl/core/Thing.kt:7  KSLAppSwingCommon (declared in the module graph)",
                "KSLApp  KSLApp/src/main/kotlin/ksl/app/Editor.kt:3  ParameterPanel (declared in KSLAppSwingCommon)",
            ),
            offences,
        )
    }

    @Test
    @DisplayName("A reference resolves to its declaring module, and a module's own declaration wins")
    fun referencesResolveToTheirModule() {
        val core = SourceFile("KSLCore", "KSLCore/src/main/kotlin/ksl/app/things/Copy.kt", "package ksl.app.things\nclass Builder")
        val tool = transport(
            """
            package ksl.server.mcp

            import ksl.app.things.Builder
            import ksl.app.things.Runner as R

            val r = ksl.app.things.Runner.Report(true)
            """,
        )
        val index = SourceIndex(listOf(app, core, tool))
        val refs = index.references.filter { it.module == "KSLServerMcp" }.associateBy { it.written }
        assertEquals("KSLApp", refs.getValue("ksl.app.things.Builder").declaration?.module)
        assertEquals("ksl.app.things.Runner", refs.getValue("ksl.app.things.Runner").declaration?.name)
        val nested = refs.getValue("ksl.app.things.Runner.Report")
        assertEquals("ksl.app.things.Runner", nested.declaration?.name)
        assertTrue(nested.names("ksl.app.things.Runner.Report"))
        assertEquals("KSLCore", index.resolve("ksl.app.things.Builder", "KSLCore")?.module)
    }

    @Test
    @DisplayName("A wildcard import reaches every module that declares in its package")
    fun wildcardImportReachesThePackage() {
        val tool = transport("package ksl.server.mcp\n\nimport ksl.app.things.*\n")
        val ref = SourceIndex(listOf(app, tool)).references.single { it.module == "KSLServerMcp" }
        assertTrue(ref.wildcard)
        assertNull(ref.declaration)
        assertEquals(setOf("KSLApp"), ref.targetModules)
    }

    @Test
    @DisplayName("The transport rule passes data, the vocabulary and listed departures, and fails the rest")
    fun transportRuleSortsReferences() {
        val tool = transport(
            """
            package ksl.server.mcp

            import ksl.app.things.Config
            import ksl.app.things.Runner
            import ksl.app.things.Builder
            import ksl.app.things.total
            """,
        )
        val session = SourceFile("KSLApp", "KSLApp/src/main/kotlin/ksl/app/RunSpec.kt", "package ksl.app\nsealed class RunSpec")
        val spec = transport("package ksl.server.mcp\n\nimport ksl.app.RunSpec\n")
            .let { SourceFile(it.module, "KSLServerMcp/src/main/kotlin/ksl/server/mcp/Spec.kt", it.text) }
        val index = SourceIndex(listOf(app, session, tool, spec))
        val vocabulary = ListEntry.parse("0 | * | ksl.app.things.Runner | Catalog | test")
        val departures = ListEntry.parse(
            """
            2 | KSLServerMcp | ksl.app.things.total | Some departure | test
            2 | KSLServerMcp | ksl.app.things.Gone | A resolved departure | test
            2 | KSLServerMcp | ksl.app.RunSpec | Never allowed | test
            """.trimIndent(),
        )
        val result = LayeringRules.transportsNameData(index, vocabulary, departures)
        assertEquals(
            setOf("ksl.app.things.Builder", "ksl.app.RunSpec"),
            result.violations.map { it.written }.toSet(),
            "Config is data, Runner is in the vocabulary, total is listed; Builder is not, and RunSpec never passes",
        )
        assertEquals(
            listOf("ksl.app.things.Gone", "ksl.app.RunSpec"),
            LayeringRules.staleDepartures(departures, result).map { it.name },
        )
    }

    @Test
    @DisplayName("The orchestrator rule honors a departure listed for one file only")
    fun orchestratorRuleHonorsAFileEntry() {
        val orch = SourceFile("KSLApp", "KSLApp/src/main/kotlin/ksl/app/orchestrator/O.kt", "package ksl.app.orchestrator\nclass Orchestrator")
        fun desktop(file: String) =
            SourceFile("KSLAppSwingSimopt", "KSLAppSwingSimopt/src/main/kotlin/ksl/app/swing/$file", "import ksl.app.orchestrator.Orchestrator\n")
        val index = SourceIndex(listOf(orch, desktop("Controller.kt"), desktop("Panel.kt")))
        val departures = ListEntry.parse("3 | KSLAppSwingSimopt/Controller.kt | ksl.app.orchestrator | Below the session | test")
        val result = LayeringRules.desktopAppsUseNoOrchestrator(index, departures)
        assertEquals(listOf("Panel.kt"), result.violations.map { it.file.fileName })
        assertEquals(departures.toSet(), result.usedEntries)
    }

    @Test
    @DisplayName("The orchestrator rule finds a desktop app that builds a solver")
    fun orchestratorRuleFindsTheSolverFactory() {
        val factory = SourceFile(
            "KSLApp", "KSLApp/src/main/kotlin/ksl/app/config/optimization/F.kt",
            "package ksl.app.config.optimization\nclass OptimizationSolverFactory\nclass SolverSpec",
        )
        fun desktop(file: String, name: String) =
            SourceFile("KSLAppSwingSimopt", "KSLAppSwingSimopt/src/main/kotlin/ksl/app/swing/$file", "import ksl.app.config.optimization.$name\n")
        val index = SourceIndex(listOf(factory, desktop("Controller.kt", "OptimizationSolverFactory"), desktop("Panel.kt", "SolverSpec")))
        val result = LayeringRules.desktopAppsUseNoOrchestrator(index, emptyList())
        assertEquals(listOf("Controller.kt"), result.violations.map { it.file.fileName })
    }

    @Test
    @DisplayName("The graph rules find a desktop app on another and the application layer on a server module")
    fun graphRulesFindForbiddenEdges() {
        val graph = ModuleGraph.parse(
            """
            module KSLCore KSLCore
            module KSLApp KSLApp
            module KSLAppSwingCommon KSLAppSwingCommon
            module KSLAppSwingSingle KSLAppSwingSingle
            module KSLAppSwingScenario KSLAppSwingScenario
            dependency KSLAppSwingScenario implementation KSLAppSwingCommon
            dependency KSLAppSwingScenario implementation KSLAppSwingSingle
            dependency KSLApp api KSLCore
            dependency KSLApp implementation KSLServiceCore
            """.trimIndent().lines(),
        )
        assertEquals(listOf("KSLAppSwingScenario depends on KSLAppSwingSingle"), LayeringRules.desktopAppDependencies(graph))
        assertEquals(listOf("KSLApp depends on KSLServiceCore"), LayeringRules.belowTheCapabilityLayer(SourceIndex(emptyList()), graph))
    }

    @Test
    @DisplayName("The layout rule finds the library layout by name, wildcard and package")
    fun layoutRuleFindsTheLibraryLayout() {
        val file = SourceFile(
            "KSLApp", "KSLApp/src/main/kotlin/x/Use.kt",
            "package ksl.animation\n\nimport ksl.animation.*\n// ksl.animation.AnimationLayout in a comment\nval a = ksl.animation.AnimationLayout()\nval v = ksl.animation.validateAgainst(x)\n",
        )
        assertEquals(
            listOf("KSLApp/src/main/kotlin/x/Use.kt:5: ksl.animation.AnimationLayout",
                "KSLApp/src/main/kotlin/x/Use.kt:3: import ksl.animation.*",
                "KSLApp/src/main/kotlin/x/Use.kt:1: package ksl.animation"),
            LayeringRules.libraryLayoutUses(listOf(file)) { false },
        )
        assertEquals(2, LayeringRules.libraryLayoutUses(listOf(file)) { true }.size)
    }

    @Test
    @DisplayName("A star import of a class's members is judged by that class, and never admits the session or run spec")
    fun memberStarImportsAreJudged() {
        val spec = SourceFile("KSLApp", "KSLApp/src/main/kotlin/ksl/app/RunSpec.kt", "package ksl.app\nsealed class RunSpec\nclass KSLAppSession")
        fun tool(name: String, import: String) =
            SourceFile("KSLServerMcp", "KSLServerMcp/src/main/kotlin/ksl/server/mcp/$name.kt", "package ksl.server.mcp\n\nimport $import\n")
        val index = SourceIndex(
            listOf(
                app, spec, tool("A", "ksl.app.RunSpec.*"), tool("B", "ksl.app.things.Kind.*"),
                tool("C", "ksl.app.things.Runner.*"), tool("D", "ksl.app.*"),
            ),
        )
        val departures = ListEntry.parse("2 | KSLServerMcp/D.kt | ksl.app | Too wide | test")
        val result = LayeringRules.transportsNameData(index, emptyList(), departures)
        assertEquals(
            setOf("A.kt", "C.kt", "D.kt"),
            result.violations.map { it.file.fileName }.toSet(),
            "RunSpec's members are never allowed, Kind's entries are data, Runner's members need an entry, and a " +
                "listed ksl.app wildcard still brings in the session",
        )
    }

    @Test
    @DisplayName("A name the reader cannot resolve still reaches its package's module")
    fun unresolvedNestedNameReachesItsPackage() {
        val tool = transport("package ksl.server.mcp\n\nval x = ksl.app.things.Missed.Inner()\n")
        val ref = SourceIndex(listOf(app, tool)).references.single { it.module == "KSLServerMcp" }
        assertNull(ref.declaration)
        assertEquals(setOf("KSLApp"), ref.targetModules)
        assertEquals(1, LayeringRules.transportsNameData(SourceIndex(listOf(app, tool)), emptyList(), emptyList()).violations.size)
    }

    @Test
    @DisplayName("A vocabulary entry for a name that passes by its kind is unused")
    fun vocabularyEntryForDataIsUnused() {
        val tool = transport("package ksl.server.mcp\n\nimport ksl.app.things.Config\nimport ksl.app.things.Runner\n")
        val index = SourceIndex(listOf(app, tool))
        val vocabulary = ListEntry.parse("0 | * | ksl.app.things.Config | Data | test\n0 | * | ksl.app.things.Runner | Catalog | test")
        val result = LayeringRules.transportsNameData(index, vocabulary, emptyList())
        assertEquals(listOf("ksl.app.things.Config"), LayeringRules.unusedVocabulary(vocabulary, result).map { it.name })
    }

    @Test
    @DisplayName("When one module declares a name twice, the kind that does not carry data decides")
    fun duplicateNamePrefersBehavior() {
        val both = SourceFile("KSLApp", "KSLApp/src/main/kotlin/ksl/app/Both.kt", "package ksl.app.both\ndata class Foo(val n: Int)\nfun Foo(): Foo = Foo(1)\n")
        assertEquals(DeclarationKind.FUNCTION, SourceIndex(listOf(both)).resolve("ksl.app.both.Foo", "KSLServerMcp")?.kind)
    }

    @Test
    @DisplayName("No module declares in a package of KSLCore or KSLApp")
    fun lowerLayerPackagesAreTheirOwn() {
        val tool = SourceFile("KSLServerMcp", "KSLServerMcp/src/main/kotlin/ksl/app/things/Sneak.kt", "package ksl.app.things\nval x = Builder()\n")
        assertEquals(
            listOf("KSLServerMcp declares in package ksl.app.things, which KSLApp declares in"),
            LayeringRules.sharedLowerPackages(SourceIndex(listOf(app, tool))),
        )
        assertTrue(LayeringRules.sharedLowerPackages(SourceIndex(listOf(app))).isEmpty())
    }

    @Test
    @DisplayName("The lifecycle rule fails an event flow paired with a result outside the application layer")
    fun lifecycleRuleFailsAPairOutsideTheApplication() {
        val both = "import kotlinx.coroutines.CompletableDeferred\nimport kotlinx.coroutines.flow.MutableSharedFlow\n"
        val owner = SourceFile("KSLServiceCore", "KSLServiceCore/src/main/kotlin/a/Owner.kt", "package a\n$both")
        val app = SourceFile("KSLApp", "KSLApp/src/main/kotlin/b/Life.kt", "package b\n$both")
        val flowOnly = SourceFile(
            "KSLServerMcp", "KSLServerMcp/src/main/kotlin/c/Flow.kt",
            "package c\nimport kotlinx.coroutines.flow.MutableSharedFlow\n// a CompletableDeferred in a comment\n",
        )
        val listed = SourceFile(
            "KSLServiceCore", LayeringRules.LIFECYCLE_EXCEPTIONS.keys.single(), "package d\n$both",
        )
        val index = SourceIndex(listOf(owner, app, flowOnly, listed))
        assertEquals(
            listOf("KSLServiceCore  KSLServiceCore/src/main/kotlin/a/Owner.kt"),
            LayeringRules.lifecyclesLiveInTheApplication(index),
        )
        assertEquals(emptyList(), LayeringRules.staleLifecycleExceptions(index))
        assertEquals(
            LayeringRules.LIFECYCLE_EXCEPTIONS.keys.toList(),
            LayeringRules.staleLifecycleExceptions(SourceIndex(listOf(owner))),
        )
    }

    @Test
    @DisplayName("The settings rule fails a transport that names the settings store, and not one that only mentions it")
    fun settingsRuleFailsATransportNamingTheStore() {
        val named = SourceFile(
            "KSLServerMcp", "KSLServerMcp/src/main/kotlin/a/Tool.kt",
            "package a\nval s = ksl.app.settings.UserSettingsStore()\n",
        )
        val mentioned = SourceFile(
            "KSLServerRest", "KSLServerRest/src/main/kotlin/b/Route.kt",
            "package b\n// the UserSettingsStore is read by the service\nval t = \"sanitizeAnalysisName\"\n",
        )
        val service = SourceFile(
            "KSLServiceCore", "KSLServiceCore/src/main/kotlin/c/Service.kt",
            "package c\nval s = ksl.app.settings.UserSettingsStore()\n",
        )
        assertEquals(
            listOf("KSLServerMcp  KSLServerMcp/src/main/kotlin/a/Tool.kt:2  UserSettingsStore"),
            LayeringRules.transportsReachNoSettings(SourceIndex(listOf(named, mentioned, service))),
        )
    }
}
