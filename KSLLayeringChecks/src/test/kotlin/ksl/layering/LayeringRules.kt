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

/**
 * The build's modules and the project dependencies of their main code, as Gradle reports them.
 *
 * [directories] maps each module to its folder relative to the repository root; [dependencies] maps each module to
 * the modules on its main compile or runtime class path by a declared dependency, inherited ones included.
 */
class ModuleGraph(val directories: Map<String, String>, val dependencies: Map<String, Set<String>>) {

    /** The modules [module]'s main code depends on directly. */
    fun dependenciesOf(module: String): Set<String> = dependencies[module].orEmpty()

    companion object {
        /** Reads the lines the module's `writeModuleGraph` task writes. */
        fun parse(lines: List<String>): ModuleGraph {
            val dirs = linkedMapOf<String, String>()
            val deps = mutableMapOf<String, MutableSet<String>>()
            for (line in lines.map { it.trim() }.filter { it.isNotEmpty() }) {
                val parts = line.split(' ')
                when (parts[0]) {
                    "module" -> dirs[parts[1]] = parts[2]
                    "dependency" -> deps.getOrPut(parts[1]) { mutableSetOf() } += parts[3]
                    else -> error("unreadable module graph line: $line")
                }
            }
            return ModuleGraph(dirs, deps)
        }
    }
}

/**
 * One entry of a list the checks read: the rule it belongs to (or 0 for the data vocabulary), where it applies (a
 * module, or a module and a file name as `Module/File.kt`, or `*` for every module), the name it allows, the
 * departure's title in words, and why.
 */
class ListEntry(val rule: Int, val where: String, val name: String, val title: String, val reason: String) {

    /** True when this entry allows [reference]. */
    fun allows(reference: Reference): Boolean {
        val placeMatches = where == "*" || where == reference.module ||
            where == "${reference.module}/${reference.file.fileName}"
        return placeMatches && reference.names(name)
    }

    override fun toString(): String = "$where  $name  ($title)"

    companion object {
        /**
         * Reads a list: one entry per line, its fields separated by `|`, as rule, where, name, title, reason.
         * Blank lines and lines starting with `#` are skipped.
         */
        fun parse(text: String): List<ListEntry> = text.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { line ->
                val f = line.split('|').map { it.trim() }
                require(f.size == 5 && f.all { it.isNotEmpty() }) { "a list entry needs five fields: $line" }
                ListEntry(f[0].toInt(), f[1], f[2], f[3], f[4])
            }
    }
}

/** A rule's outcome: the references that break it, and the list entries that decided a reference passes. */
class RuleResult(val violations: List<Reference>, val usedEntries: Set<ListEntry>)

/** The layering rules, as functions of the source index, the module graph and the lists. */
object LayeringRules {

    /** The server transports. */
    val TRANSPORTS = listOf("KSLServerMcp", "KSLServerRest", "KSLMcpSuite")

    /** The application layer's module. */
    const val APPLICATION = "KSLApp"

    /** The names no transport may use, whatever a list says: the session, the run specification, the orchestrators. */
    val NEVER_IN_A_TRANSPORT = listOf("ksl.app.KSLAppSession", "ksl.app.RunSpec", "ksl.app.orchestrator")

    /** The orchestrator package, which desktop apps reach only through a session. */
    const val ORCHESTRATORS = "ksl.app.orchestrator"

    /** What builds an optimization's solver below the session. */
    const val SOLVER_FACTORY = "ksl.app.config.optimization.OptimizationSolverFactory"

    /** True for a desktop application module, KSLAppSwingCommon included. */
    fun isDesktop(module: String): Boolean = module.startsWith("KSLAppSwing")

    /**
     * No desktop app depends on another: the main dependencies of each desktop app, other than those on
     * KSLAppSwingCommon, name no desktop module. Returns one line per offending dependency.
     */
    fun desktopAppDependencies(graph: ModuleGraph): List<String> =
        graph.directories.keys.filter { isDesktop(it) }.flatMap { app ->
            graph.dependenciesOf(app).filter { isDesktop(it) && it != "KSLAppSwingCommon" }.map { "$app depends on $it" }
        }

    /**
     * Server transports name application data only. A transport's reference to a KSLApp declaration passes when
     * the declaration carries data by its kind, when the data vocabulary lists it, or when a departure of rule 2
     * lists it. The session, the run specification and the orchestrators fail whatever the lists say, and so
     * does a wildcard import of a package that holds one of them; a wildcard import of another KSLApp package, or a
     * name that resolves to no declaration, fails unless a departure lists it. A star import of a class's members
     * is judged by that class.
     *
     * The rule judges names, not calls: a member or companion function of a data type is reached without naming
     * anything new, so work done that way is left to review.
     */
    fun transportsNameData(index: SourceIndex, vocabulary: List<ListEntry>, departures: List<ListEntry>): RuleResult {
        val listed = departures.filter { it.rule == 2 }
        val used = mutableSetOf<ListEntry>()
        val violations = index.references
            .filter { it.module in TRANSPORTS && APPLICATION in it.targetModules }
            .filter { ref ->
                val never = NEVER_IN_A_TRANSPORT.any { ref.names(it) || (ref.wildcard && it.startsWith("${ref.written}.")) }
                if (never) return@filter true
                if (ref.declaration?.kind?.carriesData == true) return@filter false
                val entry = vocabulary.firstOrNull { it.allows(ref) }
                    ?: listed.firstOrNull { it.allows(ref) } ?: return@filter true
                used += entry
                false
            }
        return RuleResult(violations, used)
    }

    /**
     * Desktop apps drive sessions, not orchestrators: no desktop source names the orchestrator package, or builds a
     * solver with [SOLVER_FACTORY], unlisted.
     */
    fun desktopAppsUseNoOrchestrator(index: SourceIndex, departures: List<ListEntry>): RuleResult {
        val listed = departures.filter { it.rule == 3 }
        val used = mutableSetOf<ListEntry>()
        val violations = index.references
            .filter { isDesktop(it.module) && (it.names(ORCHESTRATORS) || it.names(SOLVER_FACTORY)) }
            .filter { ref ->
                val entry = listed.firstOrNull { it.allows(ref) } ?: return@filter true
                used += entry
                false
            }
        return RuleResult(violations, used)
    }

    /**
     * Nothing below the capability layer names it: KSLCore names only KSLCore, and KSLApp only KSLCore and itself,
     * by declaration or by a `ksl.service` name; and neither depends on any module but those. Returns one line per
     * offence.
     */
    fun belowTheCapabilityLayer(index: SourceIndex, graph: ModuleGraph): List<String> {
        val allowed = mapOf("KSLCore" to setOf("KSLCore"), APPLICATION to setOf("KSLCore", APPLICATION))
        val byName = index.references.filter { ref ->
            val may = allowed[ref.module] ?: return@filter false
            ref.written.startsWith("ksl.service.") || (ref.declaration != null && ref.declaration.module !in may)
        }.map { it.toString() }
        val byGraph = allowed.flatMap { (module, may) ->
            graph.dependenciesOf(module).filter { it !in may }.map { "$module depends on $it" }
        }
        return byName + byGraph
    }

    /**
     * The comments and KDoc of KSLCore and KSLApp name no type declared only in a module above them. Someone reading
     * such a comment sees that module and the ones below it, so a higher layer is described by its role (the
     * desktop scenario app, the server's model provider), not by a class they cannot open. Reads, in the comments,
     * each qualified `ksl` name, each compound capitalized word (such as `RunConfiguration`), each capitalized name
     * written in backticks or brackets (such as `Notifications`), and each module name. A qualified name offends
     * when it resolves to a higher module, a word or quoted name when only higher modules declare a type of that
     * simple name, and a module name when the module is higher. The example and test-model modules sit outside the layers: sample code in KDoc may build a
     * model the book teaches, and no code depends on those modules. Returns one line per offence, the first in each
     * file to each name.
     */
    fun commentsNameNoHigherType(index: SourceIndex): List<String> {
        val allowed = mapOf("KSLCore" to setOf("KSLCore"), APPLICATION to setOf("KSLCore", APPLICATION))
        val typeModules = mutableMapOf<String, MutableSet<String>>()
        for ((name, decls) in index.declarations) {
            for (d in decls) {
                if (d.kind == DeclarationKind.FUNCTION || d.kind == DeclarationKind.PROPERTY) continue
                if (d.module in OUTSIDE_THE_LAYERS) continue
                typeModules.getOrPut(name.substringAfterLast('.')) { mutableSetOf() } += d.module
            }
        }
        val modules = index.files.map { it.module }.toSet() - OUTSIDE_THE_LAYERS
        val offences = mutableListOf<String>()
        for ((module, may) in allowed) {
            for (file in index.filesOf(module)) {
                val comments = SourceIndex.commentsOnly(file.text)
                fun lineAt(offset: Int) = comments.substring(0, offset).count { it == '\n' } + 1
                val seen = mutableSetOf<String>()
                fun offend(name: String, offset: Int, where: Set<String>) {
                    if (seen.add(name)) {
                        offences += "$module  ${file.path}:${lineAt(offset)}  $name (declared in ${where.sorted().joinToString()})"
                    }
                }
                for (m in qualifiedInComment.findAll(comments)) {
                    val d = index.resolve(m.value, module) ?: continue
                    if (d.module !in may && d.module !in OUTSIDE_THE_LAYERS) offend(m.value, m.range.first, setOf(d.module))
                }
                for (m in compoundWord.findAll(comments) + quotedName.findAll(comments)) {
                    val where = typeModules[m.value] ?: continue
                    if (where.none { it in may }) offend(m.value, m.range.first, where)
                }
                for (m in moduleName.findAll(comments)) {
                    if (m.value in modules && m.value !in may) offend(m.value, m.range.first, setOf("the module graph"))
                }
            }
        }
        return offences
    }

    /** The modules that teach and test with models rather than forming a layer: examples and test fixtures. */
    val OUTSIDE_THE_LAYERS = setOf("KSLExamples", "KSLTestModels")

    private val qualifiedInComment = Regex("""(?<![\w.])ksl(?:\.[a-z]\w*)+(?:\.[A-Z]\w*)+""")
    private val quotedName = Regex("""(?<=[`\[])[A-Z]\w*(?=[`\].<(])""")
    private val moduleName = Regex("""(?<![\w.])KSL[A-Z]\w*(?!\w)""")
    private val compoundWord = Regex("""(?<![\w.])[A-Z][A-Za-z0-9]*[a-z][A-Z][A-Za-z0-9]*(?!\w)""")

    /** The entries of [departures] that no rule used: departures the code no longer has. */
    fun staleDepartures(departures: List<ListEntry>, vararg results: RuleResult): List<ListEntry> {
        val used = results.flatMap { it.usedEntries }.toSet()
        return departures.filter { it !in used }
    }

    /**
     * No module declares in a package of KSLCore or KSLApp. A file in such a package would see that layer's names
     * without importing them, so the rules that read references could not see its reach. Returns one line per
     * offence.
     */
    fun sharedLowerPackages(index: SourceIndex): List<String> =
        listOf("KSLCore", APPLICATION).flatMap { lower ->
            index.packageModules.filter { (pkg, modules) -> pkg.isNotEmpty() && lower in modules }
                .flatMap { (pkg, modules) ->
                    (modules - lower).sorted().map { "$it declares in package $pkg, which $lower declares in" }
                }
        }

    /**
     * The vocabulary entries that decided no reference of [transportRule]: an entry for a name no transport uses,
     * or for one that passes by its kind, so the vocabulary keeps only what it is needed for.
     */
    fun unusedVocabulary(vocabulary: List<ListEntry>, transportRule: RuleResult): List<ListEntry> =
        vocabulary.filter { it !in transportRule.usedEntries }

    /** The names of KSLCore's older copy of the animation layout, its builder DSL and its scaffold. */
    val LIBRARY_LAYOUT_NAMES = listOf(
        // the layout document
        "AnimationLayout", "LayoutPoint", "LayoutShape", "StorageStyle", "BackgroundKind", "ObjectClassDefinition",
        "QueueLayoutElement", "StorageLayoutElement", "ResourceLayoutElement", "GuidedPathLayoutElement",
        "GuidedTransporterLayoutElement", "MovableResourceLayoutElement", "SegmentRoute", "ConveyorLayoutElement",
        "ElementLabel", "NetworkStationLayoutElement", "StationLayoutElement", "LocationLayoutElement",
        "BackgroundElement", "AnchorKind", "AnchorRef", "PathDefinition", "BarDisplayElement", "PlotDisplayElement",
        "ClockDisplayElement", "ValueDisplayElement", "SummaryDisplayElement", "HistogramDisplayElement",
        "NetworkNode", "NetworkEdge", "SpatialSpaceDescriptor",
        // the builder DSL
        "animation", "AnimationBuilder", "AnimationDsl", "MovableResourceBuilder", "StorageBuilder",
        "ObjectClassBuilder", "QueueBuilder", "ResourceBuilder", "BarBuilder", "PlotBuilder", "HistogramBuilder",
        "NetworkSpaceBuilder",
        // the scaffold and the distance-model placement
        "scaffoldLayout", "withScaffoldOverlapsNudged", "proposeCoordinates",
    )

    /** The documents a caller writes, which only a capability service decodes. */
    val DOCUMENT_TYPES = listOf(
        "RunConfiguration", "OptimizationRunConfiguration", "ExperimentConfiguration", "FitConfiguration",
        "AnalysisDocument", "ModaDocument", "AnimationLayout", "LayoutDocument", "BundleAuthoringRequest",
    )

    private val documentType = """(?:[\w.]+\.)?(?:${DOCUMENT_TYPES.joinToString("|")})"""

    private val documentDecodes = listOf(
        // a document's decoder object, or the server's older one
        Regex("""\b\w*Documents\.(?:decode\w*|read)\s*\("""),
        // a configuration codec's decode
        Regex("""\b[A-Z]\w*(?:Json|Toml)\.decode\s*\("""),
        // the MODA and layout readers
        Regex("""\b(?:ModaDocumentFormats|LayoutDocument)\.(?:fromJson|fromToml|parse|read)\s*\("""),
        // a serializer call with a document type
        Regex("""\bdecodeFrom\w*\s*\(\s*$documentType\.serializer\(\)"""),
        Regex("""\bdecodeFrom\w*\s*<\s*$documentType\s*>"""),
    )

    /**
     * No transport main source decodes a document: it calls no document decoder and no codec `decode`, no MODA or
     * layout reader (`fromJson`, `fromToml`, `parse`, `read`), and no `decodeFrom` with a document type. It passes
     * the text to its capability service, which decodes it. Returns one line per offence.
     */
    fun transportsDecodeNoDocument(index: SourceIndex): List<String> =
        TRANSPORTS.flatMap { index.filesOf(it) }.flatMap { file ->
            val code = SourceIndex.codeOnly(file.text)
            fun at(offset: Int) = code.substring(0, offset).count { it == '\n' } + 1
            documentDecodes.flatMap { p ->
                p.findAll(code).map { "${file.module}  ${file.path}:${at(it.range.first)}  ${it.value.trim()}" }
            }
        }

    /** What a server reaches only through its workspace service: the user's settings and the app-layer helpers. */
    val WORKSPACE_NAMES = listOf("UserSettingsStore", "AppWorkspacePaths", "sanitizeAnalysisName")

    private val workspaceName = Regex("""\b(?:${WORKSPACE_NAMES.joinToString("|")})\b""")

    /**
     * No transport main source names [WORKSPACE_NAMES]: a server reads and changes the workspace, its folders and
     * safe names only through the workspace service. Returns one line per offence.
     */
    fun transportsReachNoSettings(index: SourceIndex): List<String> =
        TRANSPORTS.flatMap { index.filesOf(it) }.flatMap { file ->
            val code = SourceIndex.codeOnly(file.text)
            fun at(offset: Int) = code.substring(0, offset).count { it == '\n' } + 1
            workspaceName.findAll(code).map { "${file.module}  ${file.path}:${at(it.range.first)}  ${it.value}" }
        }

    /**
     * The main sources outside the application layer that may own an event flow and a result together, each with
     * why. The service layer's run job relays a run's events, the terminal one included, and settles its own result
     * only after its finishing step; it claims no ending of its own.
     */
    val LIFECYCLE_EXCEPTIONS: Map<String, String> = mapOf(
        "KSLServiceCore/src/main/kotlin/ksl/service/capability/run/RunLifecycleJob.kt" to
            "relays the run's events and settles after its finishing step",
    )

    private val eventFlow = Regex("""\bMutableSharedFlow\b""")
    private val settledResult = Regex("""\bCompletableDeferred\b""")

    /**
     * Only the application layer ends submitted work: no main source outside [APPLICATION] names both a
     * `MutableSharedFlow` and a `CompletableDeferred`, which together make a lifecycle of its own, unless
     * [LIFECYCLE_EXCEPTIONS] lists it. Returns one line per offence.
     */
    fun lifecyclesLiveInTheApplication(index: SourceIndex): List<String> =
        index.files
            .filter { it.module != APPLICATION && it.path !in LIFECYCLE_EXCEPTIONS }
            .filter { file ->
                val code = SourceIndex.codeOnly(file.text)
                eventFlow.containsMatchIn(code) && settledResult.containsMatchIn(code)
            }
            .map { "${it.module}  ${it.path}" }

    /** The exceptions that no longer name a file owning both, so the list cannot go stale. */
    fun staleLifecycleExceptions(index: SourceIndex): List<String> =
        LIFECYCLE_EXCEPTIONS.keys.filter { path ->
            val file = index.files.firstOrNull { it.path == path }
            file == null || SourceIndex.codeOnly(file.text).let {
                !(eventFlow.containsMatchIn(it) && settledResult.containsMatchIn(it))
            }
        }

    private val libraryLayoutUse =
        Regex("""(?<![\w.])ksl\.animation\.(${LIBRARY_LAYOUT_NAMES.joinToString("|")})\b""")
    private val wildcardAnimationImport = Regex("""(?m)^[ \t]*import\s+ksl\.animation\.\*""")
    private val animationPackage = Regex("""(?m)^[ \t]*package\s+ksl\.animation[ \t]*$""")

    /**
     * The animation layout comes from the application layer: no file of [files] uses KSLCore's copy of the layout,
     * its DSL or its scaffold, by qualified name or import, imports all of `ksl.animation`, or (unless
     * [mayUsePackage] says the file may) declares package `ksl.animation`, which would see those names unqualified.
     * Capture validation (`validateAgainst` on a capture spec) is KSLCore's and is not checked. Returns one line
     * per offence.
     */
    fun libraryLayoutUses(files: List<SourceFile>, mayUsePackage: (SourceFile) -> Boolean): List<String> =
        files.flatMap { file ->
            val code = SourceIndex.codeOnly(file.text)
            fun at(offset: Int) = code.substring(0, offset).count { it == '\n' } + 1
            val patterns = listOf(libraryLayoutUse, wildcardAnimationImport) +
                if (mayUsePackage(file)) emptyList() else listOf(animationPackage)
            patterns.flatMap { p -> p.findAll(code).map { "${file.path}:${at(it.range.first)}: ${it.value.trim()}" } }
        }
}
