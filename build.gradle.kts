
import java.security.MessageDigest
import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins {
    `java-library`
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    id("org.jetbrains.dokka") version "2.2.0"
}

group = "io.github.rossetti"
version = "R1.9"

repositories {
    mavenCentral()
}

// The root project is a coordinator for this multi-project build: it has no
// sources of its own and depends on no module. It previously declared
// api(project(":KSLCore")) + api(project(":KSLExamples")) as a vestigial
// aggregator — that made the root depend on KSLExamples even though nothing
// consumes the root project, so it has been removed. KSLExamples is now a
// true sink (no module, and not the root, depends on it).

kotlin {
    jvmToolchain(21)
}

// Keep generated simulation output out of the source tree during tests. KSL's
// default output root is the relative path "kslOutput", created in the process
// working directory — which for a Gradle test is the module dir, so a test run
// otherwise scatters a kslOutput/ of per-model folders into every module. Point the
// ksl.outputDir hook (see KSL.kt) at each module's build/ so it is gitignored and
// removed by `clean`. This affects ONLY this repo's Test tasks; an IDE run or a
// student's KSLProjectTemplate leaves the property unset and still gets kslOutput/
// at the project root.
allprojects {
    tasks.withType<Test>().configureEach {
        systemProperty("ksl.outputDir", layout.buildDirectory.dir("kslOutput").get().asFile.path)
        // Keep test JVMs out of the Dock and out of the developer's way. Any test that touches AWT or
        // Swing otherwise registers its JVM as a regular macOS application: a Java tile appears in the
        // Dock and the process activates, taking focus from whatever the developer is actually working
        // in. A full run forks one JVM per module, so that happens twenty-odd times.
        //
        // apple.awt.UIElement makes the process an accessory instead -- no Dock tile, no activation --
        // the same flag KSLServerTray uses to be a menu-bar agent. Ignored off macOS.
        //
        // This is deliberately NOT java.awt.headless. Plots render headless (the headlessTest tasks below
        // run those tests that way), but a test that shows something on screen carries @DisabledIfHeadless,
        // and forcing headless here would make it skip instead of run. An accessory process still has a
        // full display connection, so such tests keep running -- just invisibly.
        systemProperty("apple.awt.UIElement", "true")
        // kotlin-logging 8 prints a startup message on standard output unless this is false.
        systemProperty("kotlin-logging.logStartupMessage", "false")
        // Check the guide path's space invariants continuously, in every test that builds one.
        //
        // Set here rather than forwarded, because the check is worth most exactly where it is least
        // likely to be asked for. Thirteen of the twenty-seven test classes covering the passive
        // guide path switched it on by hand and none of the thirty-four covering the active one did,
        // which is not a judgement anybody made -- it is what happens when an opt-in has to be
        // remembered once per test class, forever. Setting it here covers the tests that do not
        // exist yet, and the modules that do not have guide-path tests today.
        //
        // Costs nothing where no guide path is built, and measured at no difference over the 311
        // tests that build one. Still overridable, for a run measuring something time-sensitive:
        //   ./gradlew test -Dksl.guidedpath.checkInvariants=false
        systemProperty(
            "ksl.guidedpath.checkInvariants",
            System.getProperty("ksl.guidedpath.checkInvariants") ?: "true"
        )
    }
    // Every JavaExec task (the examples, the animation and screenshot tasks, an IDE's run of a main function
    // delegated to Gradle) gets the same setting, so kotlin-logging 8 prints no startup message there either.
    tasks.withType<JavaExec>().configureEach {
        systemProperty("kotlin-logging.logStartupMessage", "false")
    }
}

// Plot rendering and saving need no display: lets-plot's raster export goes through its AWT platform module, and
// KSLCore brings no display frontend. Whether a JVM is headless is fixed for its life, and the ordinary test tasks
// above keep a display connection, so each of these modules has a `headlessTest` task that runs its plot and
// report tests in a JVM started headless. `check` runs it.
val headlessTestClasses: Map<String, List<String>> = mapOf(
    ":KSLCore" to listOf(
        "ksl.utilities.io.plotting.PlotSaveFormatsTest",
        "ksl.utilities.io.report.ReportingFrameworkTest",
        "ksl.utilities.io.report.extensions.PDFModelerReportExtensionsTest",
        "ksl.utilities.io.report.extensions.PMFModelerReportExtensionsTest",
    ),
    ":KSLApp" to listOf(
        "ksl.app.KSLAppSessionExperimentHeadlessDemoTest",
        "ksl.app.KSLAppSessionScenarioHeadlessDemoTest",
        "ksl.app.dist.reporting.FitResultDataCanonicalRenderTest",
        "ksl.app.dist.reporting.FitResultDataReportTest",
        "ksl.app.dist.session.DistributionModelingSessionIntegrationTest",
        "ksl.app.optimization.results.OptimizationResultsWriterTest",
        "ksl.app.results.comparison.ComparisonReportRendererTest",
        "ksl.app.single.results.TraceReportMaterializerTest",
        "ksl.app.single.results.WelchReportMaterializerTest",
    ),
    ":KSLServerRest" to listOf(
        "ksl.server.rest.HeadlessReportRenderingTest",
    ),
)
headlessTestClasses.forEach { (path, classes) ->
    project(path) {
        // A filter pattern that matches nothing is silent while the others match, so a renamed or moved class
        // would lose its headless run without a failure. Each listed class must still have its source file.
        val missing = classes.filterNot { file("src/test/kotlin/${it.replace('.', '/')}.kt").isFile }
        require(missing.isEmpty()) { "$path: headlessTest lists classes with no source file: $missing" }
        plugins.withId("org.jetbrains.kotlin.jvm") {
            val headlessTest = tasks.register<Test>("headlessTest") {
                description = "Runs the plot and report tests in a JVM started headless (no display)."
                group = "verification"
                val sourceSets = project.extensions.getByType<SourceSetContainer>()
                testClassesDirs = sourceSets["test"].output.classesDirs
                classpath = sourceSets["test"].runtimeClasspath
                useJUnitPlatform()
                systemProperty("java.awt.headless", "true")
                filter { classes.forEach { includeTestsMatching(it) } }
            }
            tasks.named("check") { dependsOn(headlessTest) }
        }
    }
}

// Repo-wide source-hygiene check (formerly the JUnit test ksl.conventions.BacktickNameAsciiTest):
// no Kotlin function declared with a backtick identifier may contain a non-ASCII character.
// Backtick function names become part of the generated .class file name; a non-ASCII char there
// (em-dash, smart quote, etc.) cannot be encoded under common platform encodings and breaks the
// build. Implemented as a verification task (rather than a unit test) because it is build hygiene,
// not module behavior — it scans every module's sources and runs as part of `check`/`build`.
val checkBacktickNames by tasks.registering {
    group = "verification"
    description = "Fail if any backtick-quoted Kotlin function name contains a non-ASCII character."
    val repoRoot = rootDir
    doLast {
        val funKeyword = Regex("""\bfun\b""")
        val backtickName = Regex("`([^`]+)`")
        val violations = mutableListOf<String>()
        repoRoot.walkTopDown()
            .onEnter { it.name != "build" && it.name != ".git" }
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                file.useLines { lines ->
                    lines.forEachIndexed { idx, raw ->
                        val line = raw.trimStart()
                        // Skip comment lines so backticked prose in KDoc is ignored.
                        if (line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")) return@forEachIndexed
                        if (!funKeyword.containsMatchIn(line)) return@forEachIndexed
                        for (m in backtickName.findAll(raw)) {
                            val name = m.groupValues[1]
                            if (name.any { it.code > 0x7F }) {
                                violations += "${file.relativeTo(repoRoot).path}:${idx + 1}: `$name`"
                            }
                        }
                    }
                }
            }
        if (violations.isNotEmpty()) {
            throw GradleException(buildString {
                appendLine("Found backtick function name(s) with non-ASCII characters.")
                appendLine("Replace the non-ASCII character(s) with an ASCII equivalent (e.g. em-dash -> '-'):")
                violations.forEach { appendLine("  $it") }
            })
        }
    }
}

tasks.named("check") { dependsOn(checkBacktickNames) }

/**
 * An exclusion that matches nothing is dead text that reads like a decision. When a library update stops bringing
 * a module in, its exclusion stays behind, and a misspelled artifact name excludes nothing while looking correct.
 * For every module that declares exclusions (on a dependency, or on its runtime class path), this resolves that
 * module's declared runtime dependencies again with no exclusions and fails when an exclusion matches no resolved
 * module: a group exclusion must match some module of that group, and a module exclusion that module.
 */
subprojects {
    val p = this
    tasks.register("verifyOwnExclusions") {
        group = "verification"
        description = "Assert each of this module's dependency exclusions matches a module in its unexcluded runtime graph."
        doLast {
            val runtime = p.configurations.findByName("runtimeClasspath") ?: return@doLast
            val declared = listOf("api", "implementation", "runtimeOnly").mapNotNull { p.configurations.findByName(it) }
            val rules = mutableListOf<Pair<String, ExcludeRule>>()
            declared.forEach { c ->
                c.dependencies.withType(ModuleDependency::class.java).forEach { d ->
                    d.excludeRules.forEach { rules += "${c.name}(${d.group}:${d.name})" to it }
                }
            }
            runtime.hierarchy.forEach { c -> c.excludeRules.forEach { rules += "configuration ${c.name}" to it } }
            if (rules.isEmpty()) return@doLast
            val unexcluded = declared.flatMap { c ->
                c.dependencies.mapNotNull { d ->
                    when (d) {
                        is ProjectDependency -> p.dependencies.project(mapOf("path" to d.path))
                        is ExternalModuleDependency ->
                            p.dependencies.create("${d.group}:${d.name}" + (d.version?.let { ":$it" } ?: ""))
                        else -> null
                    }
                }
            }
            val detached = p.configurations.detachedConfiguration(*unexcluded.toTypedArray())
            detached.attributes {
                runtime.attributes.keySet().forEach { key ->
                    @Suppress("UNCHECKED_CAST")
                    val k = key as Attribute<Any>
                    attribute(k, runtime.attributes.getAttribute(k)!!)
                }
            }
            val resolved = detached.incoming.resolutionResult.allComponents
                .mapNotNull { it.moduleVersion }.map { it.group to it.name }.toSet()
            val problems = rules.filter { (_, rule) ->
                resolved.none { (g, n) -> (rule.group == null || rule.group == g) && (rule.module == null || rule.module == n) }
            }.map { (where, rule) -> "$where excludes ${rule.group ?: "*"}:${rule.module ?: "*"}, which nothing brings in" }
            if (problems.isNotEmpty()) throw GradleException(
                "${p.path}: exclusions that match nothing in the unexcluded runtime graph (remove them, or correct " +
                    "the name):\n" + problems.joinToString("\n") { "  $it" }
            )
            logger.lifecycle("${p.path}: ${rules.size} exclusions, each matching a module it keeps out")
        }
    }
}

val verifyExclusions by tasks.registering {
    group = "verification"
    description = "Assert every dependency exclusion in the build still matches a module in the unexcluded runtime graph."
    dependsOn(subprojects.map { "${it.path}:verifyOwnExclusions" })
}
tasks.named("check") { dependsOn(verifyExclusions) }

// The animation layout belongs to the applications: the suite's own layout type is in KSLApp
// (ksl.app.animation.layout). KSLCore still carries its older copy of the layout, its builder DSL, the starter
// scaffold and the distance-model placement, for one release. This fails the build if any source outside KSLCore
// uses that copy again, by import or by fully qualified name. Capture validation (`validateAgainst` on a capture
// spec) is KSLCore's and stays, so that name is not checked.
val checkLayoutNotFromKslCore by tasks.registering {
    group = "verification"
    description = "Fail if a source outside KSLCore uses KSLCore's copy of the animation layout or its DSL."
    val repoRoot = rootDir
    doLast {
        val names = listOf(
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
        ).joinToString("|")
        val use = Regex("""(?<![\w.])ksl\.animation\.($names)\b""")
        // A wildcard import brings every one of those names in unqualified.
        val wildcard = Regex("""^import\s+ksl\.animation\.\*""")
        // A file in KSLCore's package sees them unqualified too. The browser build's own tests live in that
        // package and compile against the browser reader, not KSLCore, so they are left out.
        val inPackage = Regex("""^package\s+ksl\.animation\s*$""")
        // The sources of this build's projects and of the browser build; not book material, templates built
        // against a released KSLCore, or other trees that sit under the root without being part of the build.
        val roots = subprojects.filter { it.name != "KSLCore" }.map { it.projectDir.resolve("src") } +
            repoRoot.resolve("KSLAnimationCore/src")
        val browser = repoRoot.resolve("KSLAnimationCore")
        val violations = mutableListOf<String>()
        roots.filter { it.isDirectory }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .forEach { file ->
                file.useLines { lines ->
                    lines.forEachIndexed { idx, raw ->
                        val line = raw.trimStart()
                        if (line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")) return@forEachIndexed
                        val where = "${file.relativeTo(repoRoot).path}:${idx + 1}"
                        use.find(raw)?.let { violations += "$where: ${it.value}" }
                        if (wildcard.containsMatchIn(line)) violations += "$where: $line"
                        if (inPackage.containsMatchIn(line) && !file.startsWith(browser)) violations += "$where: $line"
                    }
                }
            }
        if (violations.isNotEmpty()) {
            throw GradleException(buildString {
                appendLine("Found uses of KSLCore's copy of the animation layout outside KSLCore.")
                appendLine("Use the suite's layout type in ksl.app.animation.layout instead:")
                violations.forEach { appendLine("  $it") }
            })
        }
    }
}

tasks.named("check") { dependsOn(checkLayoutNotFromKslCore) }

// ---- planning-reference guard: begin (the lines up to the end marker are not scanned) ----
// KSL is public; the planning it is built from is not. A label such as a plan phase, a work-item number, a design
// section or a private document's name points a reader of the code or the API documentation at something they cannot
// open, and says where the code came from rather than what it does. This guard fails the build when such a label is
// written into a source file, and when a KDoc block attaches to nothing (Dokka drops it). It reads only the files git
// tracks, so untracked trees under the checkout are not read. Lines it should excuse are listed, with the reason, in
// gradle/planning-reference-allowlist.txt, matched by path, rule and line text together.

/** The region of a character in a Kotlin source: code, KDoc, block comment, line comment or string. */
enum class SourceRegion { CODE, KDOC, BLOCK, LINE, STRING }

/** Splits a Kotlin source into regions, one per character; block comments nest, and raw strings are recognized. */
fun kotlinRegions(text: String): Array<SourceRegion> {
    val n = text.length
    val r = Array(n) { SourceRegion.CODE }
    fun mark(from: Int, to: Int, region: SourceRegion) { for (k in from until minOf(to, n)) r[k] = region }
    var i = 0
    while (i < n) {
        val c = text[i]
        when {
            text.startsWith("/**", i) && !text.startsWith("/**/", i) -> {
                val j = text.indexOf("*/", i + 3).let { if (it < 0) n else it + 2 }
                mark(i, j, SourceRegion.KDOC); i = j
            }
            text.startsWith("/*", i) -> {
                var depth = 1; var j = i + 2
                while (j < n && depth > 0) {
                    when {
                        text.startsWith("/*", j) -> { depth++; j += 2 }
                        text.startsWith("*/", j) -> { depth--; j += 2 }
                        else -> j++
                    }
                }
                mark(i, j, SourceRegion.BLOCK); i = j
            }
            text.startsWith("//", i) -> {
                val j = text.indexOf('\n', i).let { if (it < 0) n else it }
                mark(i, j, SourceRegion.LINE); i = j
            }
            text.startsWith("\"\"\"", i) -> {
                var j = text.indexOf("\"\"\"", i + 3).let { if (it < 0) n else it + 3 }
                while (j < n && text[j] == '"') j++
                mark(i, j, SourceRegion.STRING); i = j
            }
            c == '"' -> {
                var j = i + 1
                while (j < n && text[j] != '"' && text[j] != '\n') {
                    if (text[j] == '\\') j += 2
                    else if (text.startsWith("\${", j)) {
                        var d = 1; j += 2
                        while (j < n && d > 0) { if (text[j] == '{') d++ else if (text[j] == '}') d--; j++ }
                    } else j++
                }
                j = minOf(j + 1, n)
                mark(i, j, SourceRegion.STRING); i = j
            }
            c == '\'' && i + 2 < n && Regex("""'(\\.|[^'\\])'""").matchAt(text, i) != null -> {
                val m = Regex("""'(\\.|[^'\\])'""").matchAt(text, i)!!
                mark(i, i + m.value.length, SourceRegion.STRING); i += m.value.length
            }
            else -> i++
        }
    }
    return r
}

/** One rule of the guard: a pattern, the Kotlin regions it is checked in, and whether it applies to other files. */
class PlanningRule(
    val name: String,
    pattern: String,
    val kotlinRegions: Set<SourceRegion>,
    val inOtherFiles: (String) -> Boolean
) { val regex = Regex(pattern) }

val prose = setOf(SourceRegion.KDOC, SourceRegion.BLOCK, SourceRegion.LINE, SourceRegion.STRING)
val comments = setOf(SourceRegion.KDOC, SourceRegion.BLOCK, SourceRegion.LINE)
val everywhere = SourceRegion.values().toSet()

/** The guard's rules, each a pattern that names a planning label and almost nothing else. */
val planningRules = listOf(
    PlanningRule("plan phase",
        """(?<![\w])[Pp]hases?[ -](?:\d|[A-Z](?:(?![\w.+-])|\.(?!\d)|\d|\.\d|\+|-[A-Z]))""", prose) { true },
    PlanningRule("work-item number", """\b\d{1,2}[A-Z]\.\d+|\b[AEO]\d{1,2}\.\d{1,2}\b""", prose) { true },
    PlanningRule("decision or gate", """\b(?:decision|plan) D\d+|\b[Gg]ate [A-Z]\d*\b|\bOQ ?\d+\b""", prose) { true },
    PlanningRule("review finding", """\b[HF]-\d+\b""", comments) { true },
    PlanningRule("section sign", """§""", prose) { false },
    PlanningRule("issue number", """\(#\d+|\b(?:gap|issue) #\d+""", comments) { true },
    PlanningRule("private document",
        """[\w-]+-(?:plan|design|walkthrough|architecture)\.md\b|\bworkflow-[\w-]+\.md\b|\b(?!README\.md)[A-Z][A-Z0-9_]+\.md\b|\bgap-closure\b""",
        everywhere) { true },
    PlanningRule("plan history", """\bPath A\b""", prose) { it.endsWith(".yml") },
)

/** A match: the file, its line number and text, and the rule. */
data class PlanningMatch(val path: String, val line: Int, val rule: String, val text: String) {
    override fun toString() = "$path:$line: [$rule] ${text.trim()}"
}

/** Finds the rule matches in one file's text, skipping the lines between the guard's own markers. */
fun planningMatches(path: String, text: String): List<PlanningMatch> {
    val isKotlin = path.endsWith(".kt") || path.endsWith(".kts")
    val regions = if (isKotlin) kotlinRegions(text) else null
    val lineStarts = mutableListOf(0).apply { text.forEachIndexed { k, ch -> if (ch == '\n') add(k + 1) } }
    val lines = text.split('\n')
    val skipped = BooleanArray(lines.size)
    var inside = false
    lines.forEachIndexed { k, l ->
        // a marker is a whole comment line, so code and samples that mention the markers do not end the skip
        val marker = l.trim()
        if (marker.startsWith("// ---- planning-reference guard: begin")) inside = true
        skipped[k] = inside
        if (marker.startsWith("// ---- planning-reference guard: end")) inside = false
    }
    val found = linkedSetOf<PlanningMatch>()
    for (rule in planningRules) {
        if (!isKotlin && !rule.inOtherFiles(path)) continue
        if (rule.name == "plan history" && !(path.endsWith(".kts") || path.endsWith(".yml"))) continue
        for (m in rule.regex.findAll(text)) {
            if (regions != null && regions[m.range.first] !in rule.kotlinRegions) continue
            val ln = lineStarts.binarySearch(m.range.first).let { if (it >= 0) it else -it - 2 }
            if (skipped[ln]) continue
            found += PlanningMatch(path, ln + 1, rule.name, lines[ln])
        }
    }
    return found.toList()
}

/** KDoc blocks that attach to nothing: a block followed at once by another, unless it is a file overview. */
fun orphanedKDoc(path: String, text: String): List<PlanningMatch> {
    if (!(path.endsWith(".kt") || path.endsWith(".kts"))) return emptyList()
    val regions = kotlinRegions(text)
    val lines = text.split('\n')
    fun lineOf(pos: Int) = text.substring(0, pos).count { it == '\n' }
    val result = mutableListOf<PlanningMatch>()
    var i = 0
    while (i < text.length) {
        if (regions[i] == SourceRegion.KDOC && text.startsWith("/**", i)) {
            var j = i
            while (j < text.length && regions[j] == SourceRegion.KDOC) j++
            var k = j
            while (k < text.length && text[k].isWhitespace()) k++
            if (k < text.length && text.startsWith("/**", k) && regions[k] == SourceRegion.KDOC) {
                val before = text.substring(0, i).trimEnd().substringAfterLast('\n').trim()
                val overview = before.startsWith("package ") || before.startsWith("import ")
                if (!overview) result += PlanningMatch(path, lineOf(i) + 1, "orphaned KDoc", lines[lineOf(i)])
            }
            i = j
        } else i++
    }
    return result
}

/** One allow-list entry: a path, a rule and a line's text, with the reason it stays. */
data class AllowEntry(val path: String, val rule: String, val text: String, val reason: String)

fun readAllowList(file: File): List<AllowEntry> =
    if (!file.isFile) emptyList() else file.readLines()
        .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
        .map { l ->
            val parts = l.split(" | ")
            require(parts.size == 4) { "${file.name}: expected 'path | rule | line text | reason', found: $l" }
            AllowEntry(parts[0].trim(), parts[1].trim(), parts[2].trim(), parts[3].trim())
        }

fun PlanningMatch.allowedBy(entries: List<AllowEntry>) =
    entries.any { it.path == path && it.rule == rule && it.text == text.trim() }

/** The files the guard reads: those git tracks, or, without git, the build's own trees minus build output. */
fun planningGuardFiles(root: File, projectDirs: List<File>): List<String> {
    fun wanted(p: String) = p.endsWith(".kt") || p.endsWith(".kts") || p.endsWith("package.md") ||
        (p.startsWith(".github/workflows/") && p.endsWith(".yml")) ||
        (Regex("""(^|/)src/[^/]+/resources/""").containsMatchIn(p) && (p.endsWith(".json") || p.endsWith(".md")))
    val tracked = if (root.resolve(".git").exists()) runCatching {
        val process = ProcessBuilder("git", "ls-files", "-z").directory(root).redirectErrorStream(false).start()
        val out = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ls-files failed" }
        out.split('\u0000').filter { it.isNotEmpty() }
    }.getOrNull() else null
    val all = tracked ?: (projectDirs + listOf(root.resolve("KSLAnimationCore"), root.resolve("KSLProjectTemplate")))
        .distinct().filter { it.isDirectory }
        .flatMap { dir ->
            dir.walkTopDown().onEnter { it.name != "build" && it.name != ".git" && it.name != ".gradle" }
                .filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath }.toList()
        }.distinct()
    return all.filter(::wanted).filter { root.resolve(it).isFile }
}

// The guard fails the build on a planning reference or an orphaned KDoc block; set this to false to have it only report.
val planningGuardFails = true

val checkNoPlanningReferences by tasks.registering {
    group = "verification"
    description = "Fail if a tracked source names private planning, or a KDoc block attaches to nothing."
    val repoRoot = rootDir
    val dirs = allprojects.map { it.projectDir }
    doLast {
        val allow = readAllowList(repoRoot.resolve("gradle/planning-reference-allowlist.txt"))
        val files = planningGuardFiles(repoRoot, dirs)
        val violations = files.flatMap { p ->
            val text = repoRoot.resolve(p).readText()
            planningMatches(p, text) + orphanedKDoc(p, text)
        }.filterNot { it.allowedBy(allow) }
        val message = buildString {
            appendLine("${violations.size} planning reference(s) or orphaned KDoc block(s) in ${files.size} files:")
            violations.forEach { appendLine("  $it") }
            appendLine("Say what the code does instead, or delete the label; an excusable line goes in")
            append("gradle/planning-reference-allowlist.txt with its reason.")
        }
        if (violations.isEmpty()) logger.lifecycle("No planning references in ${files.size} files.")
        else if (planningGuardFails) throw GradleException(message)
        else logger.lifecycle(message)
    }
}

val checkPlanningReferenceGuard by tasks.registering {
    group = "verification"
    description = "Self-test of checkNoPlanningReferences: each rule catches its labels and leaves ordinary text alone."
    doLast {
        fun hits(path: String, text: String) = planningMatches(path, text).map { it.rule } + orphanedKDoc(path, text).map { it.rule }
        val caught = mapOf(
            "// see Phase 6" to "plan phase", "/** Phase O7a work */" to "plan phase", "// post-Phase-5" to "plan phase",
            "// Phase C+" to "plan phase", "// Phase E.5.7" to "plan phase", "val s = \"(Phase 9)\"" to "plan phase",
            "/** **Phase D.** The context */" to "plan phase",
            "// (8K.1)" to "work-item number", "// E7.11 step" to "work-item number",
            "// decision D7" to "decision or gate", "// as Gate A requires" to "decision or gate",
            "// OQ 5" to "decision or gate", "// the H-12 shape" to "review finding",
            "// (§4.2.5)" to "section sign", "// Storages (#15)" to "issue number", "// gap #6" to "issue number",
            "// see porting-plan.md" to "private document", "// workflow-scenario.md" to "private document",
            "// the gap-closure work" to "private document", "// read NOTES.md" to "private document",
        )
        val failures = mutableListOf<String>()
        caught.forEach { (text, rule) -> if (rule !in hits("A.kt", text)) failures += "missed [$rule]: $text" }
        if ("plan history" !in hits("build.gradle.kts", "// Retired at Path A")) failures += "missed [plan history] in a build script"
        if ("plan history" !in hits(".github/workflows/build.yml", "# Path A")) failures += "missed [plan history] in CI"
        if ("orphaned KDoc" !in hits("A.kt", "package a\n\nclass A {\n    /** lost */\n    /** kept */\n    fun f() {}\n}"))
            failures += "missed an orphaned KDoc block"
        val clean = listOf(
            "// since R1.9", "// see README.md", "val phase = Phase.A", "val x = phase2(); fun phases(n: Int) = n",
            "// the run's first phase", "/** Phase space */", "// gates", "// D7",
            "package a\n\n/** File overview. */\n\n/** The class. */\nclass A",
            "import a.B\n\n/** File overview. */\n\n/** The class. */\nclass A",
        )
        clean.forEach { text -> val h = hits("A.kt", text); if (h.isNotEmpty()) failures += "flagged $h: $text" }
        if (hits("A.md", "§3 of the guide").isNotEmpty()) failures += "flagged a section sign outside Kotlin"
        val m = planningMatches("A.kt", "// Phase 1 of the commit").single()
        if (!m.allowedBy(listOf(AllowEntry("A.kt", "plan phase", "// Phase 1 of the commit", "algorithm phase"))))
            failures += "an allow-list entry did not excuse its line"
        if (m.allowedBy(listOf(AllowEntry("A.kt", "plan phase", "// Phase 2 of the commit", "algorithm phase"))))
            failures += "an allow-list entry excused another line of its file"
        val guarded = "// ---- planning-reference guard: begin\n// Phase 6\n// ---- planning-reference guard: end\n// Phase 7"
        if (planningMatches("b.kts", guarded).map { it.line } != listOf(4)) failures += "the guard's own lines were not skipped"
        val mentioned = "// ---- planning-reference guard: begin\nval e = \"// ---- planning-reference guard: end\"\n// Phase 6\n" +
            "// ---- planning-reference guard: end"
        if (planningMatches("b.kts", mentioned).isNotEmpty()) failures += "a line mentioning the end marker ended the skip"
        if (failures.isNotEmpty()) throw GradleException("The planning-reference guard is wrong:\n" + failures.joinToString("\n") { "  $it" })
        logger.lifecycle("The planning-reference guard catches every sample and leaves the ordinary text alone.")
    }
}

tasks.named("check") { dependsOn(checkPlanningReferenceGuard, checkNoPlanningReferences) }
// ---- planning-reference guard: end ----

// ---- KSLWork payload assembly — the KSL distribution mechanism ---------------------
// Stages the "shared lib/ + thin per-app JAR + launcher" KSLWork layout under build/kslwork,
// which packageKSLWork zips into ksl-suite.zip. This is how the apps, the servers and kslpkg
// are distributed: one payload that runs on the student's system Java 21 — no bundled JRE and
// no native installers (the per-app jpackage/org.beryx.runtime build was removed once this
// replaced it). All 8 desktop apps are thin jars over ONE shared lib/; kslpkg and the
// standalone servers are self-contained fat jars. To cut a release: docs/releasing-suite.md.
val kslWorkDir = layout.buildDirectory.dir("kslwork")

// Desktop apps: module -> Apps/<target> name. Each app's mainClass is read from its own
// `application {}` block at assembly time, so it is never duplicated here.
val kslAppTargets: List<Pair<Project, String>> = linkedMapOf(
    "KSLAppSwingSingle" to "Single",
    "KSLAppSwingScenario" to "Scenario",
    "KSLAppSwingExperiment" to "Experiment",
    "KSLAppSwingSimopt" to "Simopt",
    "KSLAppSwingDistribution" to "Distribution",
    "KSLAppSwingResults" to "Results",
    "KSLAppSwingBundle" to "Bundle",
    "KSLAppSwingAnimation" to "Animation",
).map { (module, target) -> evaluationDependsOn(":$module") to target }

// Native launcher containers plus the raster sizes used by desktop shells and Swing.
// These are committed derivatives of distribution/icons/source/*.svg so assembling the
// cross-platform suite never depends on iconutil, Pillow, or an SVG renderer.
val kslAppIconSizes = listOf(16, 24, 32, 48, 64, 128, 256, 512, 1024)
fun kslAppIconFiles(target: String): List<File> {
    val dir = file("distribution/icons/export/$target")
    return listOf(dir.resolve("$target.icns"), dir.resolve("$target.ico")) +
        kslAppIconSizes.map { size -> dir.resolve("$target-$size.png") }
}

// Every icon family that must ship a complete SVG + PNG + ICO + ICNS set: the 8 desktop
// apps plus the one shared "server" icon used by the setup-GUI server entry points. Same
// export contract, so validation and file lookup cover them uniformly.
val kslIconTargets: List<String> = kslAppTargets.map { it.second } + "server"

val validateKSLAppIcons = tasks.register("validateKSLAppIcons") {
    group = "verification"
    description = "Validate every desktop app's and the shared server's SVG, PNG, ICO, and ICNS icon assets."
    val sourceFiles = kslIconTargets.map { target ->
        file("distribution/icons/source/${target.lowercase()}.svg")
    }
    val exportFiles = kslIconTargets.flatMap { target -> kslAppIconFiles(target) }
    inputs.files(sourceFiles + exportFiles)
    doLast {
        fun littleEndian16(bytes: ByteArray, offset: Int): Int =
            (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

        fun bigEndian32(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xff) shl 24) or
                ((bytes[offset + 1].toInt() and 0xff) shl 16) or
                ((bytes[offset + 2].toInt() and 0xff) shl 8) or
                (bytes[offset + 3].toInt() and 0xff)

        val expectedIcoSizes = setOf(16, 24, 32, 48, 64, 128, 256)
        val expectedIcnsChunks = setOf("icp4", "icp5", "icp6", "ic07", "ic08", "ic09", "ic10")
        kslIconTargets.forEach { target ->
            val source = file("distribution/icons/source/${target.lowercase()}.svg")
            require(source.isFile) { "missing canonical desktop icon: ${source.path}" }
            val svg = source.readText()
            require("<svg" in svg && "viewBox=\"0 0 260 260\"" in svg) {
                "invalid canonical desktop icon: ${source.path}"
            }

            kslAppIconSizes.forEach { size ->
                val png = file("distribution/icons/export/$target/$target-$size.png")
                require(png.isFile) { "missing desktop icon PNG: ${png.path}" }
                val image = requireNotNull(javax.imageio.ImageIO.read(png)) {
                    "unreadable desktop icon PNG: ${png.path}"
                }
                require(image.width == size && image.height == size && image.colorModel.hasAlpha()) {
                    "desktop icon PNG must be ${size}x$size RGBA: ${png.path}"
                }
            }

            val ico = file("distribution/icons/export/$target/$target.ico")
            require(ico.isFile) { "missing Windows desktop icon: ${ico.path}" }
            val icoBytes = ico.readBytes()
            require(icoBytes.size >= 6 && littleEndian16(icoBytes, 0) == 0 && littleEndian16(icoBytes, 2) == 1) {
                "invalid Windows icon header: ${ico.path}"
            }
            val icoCount = littleEndian16(icoBytes, 4)
            require(icoBytes.size >= 6 + icoCount * 16) { "truncated Windows icon: ${ico.path}" }
            val icoSizes = (0 until icoCount).map { index ->
                val width = icoBytes[6 + index * 16].toInt() and 0xff
                if (width == 0) 256 else width
            }.toSet()
            require(icoSizes == expectedIcoSizes) {
                "Windows icon sizes for $target were $icoSizes; expected $expectedIcoSizes"
            }

            val icns = file("distribution/icons/export/$target/$target.icns")
            require(icns.isFile) { "missing macOS desktop icon: ${icns.path}" }
            val icnsBytes = icns.readBytes()
            require(icnsBytes.size >= 8 && String(icnsBytes, 0, 4, Charsets.US_ASCII) == "icns") {
                "invalid macOS icon header: ${icns.path}"
            }
            require(bigEndian32(icnsBytes, 4) == icnsBytes.size) { "invalid macOS icon length: ${icns.path}" }
            val chunks = mutableSetOf<String>()
            var offset = 8
            while (offset < icnsBytes.size) {
                require(offset + 8 <= icnsBytes.size) { "truncated macOS icon chunk: ${icns.path}" }
                val type = String(icnsBytes, offset, 4, Charsets.US_ASCII)
                val length = bigEndian32(icnsBytes, offset + 4)
                require(length >= 8 && offset + length <= icnsBytes.size) {
                    "invalid macOS icon chunk $type: ${icns.path}"
                }
                chunks += type
                offset += length
            }
            require(chunks.containsAll(expectedIcnsChunks)) {
                "macOS icon chunks for $target were $chunks; expected $expectedIcnsChunks"
            }
        }
        logger.lifecycle("validateKSLAppIcons: ${kslIconTargets.size} complete icon families (${kslAppTargets.size} apps + shared server)")
    }
}

tasks.named("check") { dependsOn(validateKSLAppIcons) }

// kslpkg is a deliberately-trimmed, self-contained fat jar (it excludes the DB drivers and
// lets-plot the shared lib/ carries), so it ships standalone under Tools/, NOT over lib/.
val kslBundleTools = evaluationDependsOn(":KSLBundleTools")

// The consolidated MCP suite: ONE Servers/suite/ dir holds THREE artifacts — the thin suite
// server jar (ksl-suite-mcp, over the shared lib/ + a shared server-lib/), the thin "KSL Server" tray
// agent (ksl-server, same lib/), and the self-contained stdio<->HTTP bridge (ksl-bridge, fat). The tray
// execs the ksl-suite launcher as a managed child; stdio clients (Claude Desktop / Codex) spawn
// ksl-bridge, which SetupCli auto-detects beside the suite jar. The suite is the ONLY packaged server:
// there are no standalone mcp/code/book servers, and the REST server is repo-only (a future cloud seed),
// not shipped. This trio gets its own staging block in assembleKSLWork below.
val kslSuite = evaluationDependsOn(":KSLMcpSuite")
val kslServerTray = evaluationDependsOn(":KSLServerTray")
val kslBridge = evaluationDependsOn(":KSLBridge")

// Curated example bundles shipped with the suite, so a fresh install can run a real model
// immediately instead of opening an empty model picker. They are slim MANIFEST bundles
// (the book, animation and vehicle examples) — the models' dependencies are already in the
// shared lib/, so each is a few hundred KB and together about 1% of the payload. They ship as
// SOFTWARE -- updates refresh them, uninstall removes them, and
// a user's own copy of the same bundleId shadows them because the apps discover this directory
// LAST (see WorkspaceLayout.builtinBundlesDir) -- but they land in a VISIBLE examples/ folder
// rather than inside .support, alongside the polished layouts for the animation models.
//
// Visible because they are content, not plumbing: a student told "open the animation examples"
// has to be able to find them. .support keeps what a student never needs to see -- the shared
// lib/, the app jars, the servers. The folder is named examples/ rather than bundles/ so it does
// not read as a second copy of the workspace's own bundles/ folder, which is the student's.
//
// The launchers point the apps at both with -Dksl.builtinBundles and -Dksl.builtinLayouts.
val kslExamples = evaluationDependsOn(":KSLExamples")
val exampleBundles: List<Pair<String, String>> = listOf(
    "bookExamplesBundleJar" to "book-examples.jar",
    "animationExamplesBundleJar" to "animation-examples.jar",
    "vehicleExamplesBundleJar" to "vehicle-examples.jar",
)

// Launchers generated from templates. "DOLLAR" stands in for a literal shell '$' so the Kotlin
// string needs no per-character escaping; it is substituted back at the end. The app launcher
// runs a thin `-cp lib/*:App.jar Main`; the CLI launcher runs a self-contained `-jar tool.jar`.
val macLauncherTemplate = """
    #!/bin/bash
    # KSL @NAME@ desktop app — suite launcher (runs on your system Java 21).
    set -e
    DIR="DOLLAR(cd "DOLLAR(dirname "DOLLAR0")" && pwd)"
    # The suite's support root (<KSL_HOME>/.support once installed): the shared lib/ and the app
    # jars. NOT the user's KSLWork workspace -- the app resolves that itself from
    # ~/.ksl/settings.toml. The shipped examples sit beside it, in a visible <KSL_HOME>/examples.
    KSL_SUPPORT="DOLLAR(cd "DOLLARDIR/../.." && pwd)"
    KSL_EXAMPLES="DOLLAR(cd "DOLLARKSL_SUPPORT/.." && pwd)/examples"
    JAVA=java
    [ -n "DOLLARJAVA_HOME" ] && [ -x "DOLLARJAVA_HOME/bin/java" ] && JAVA="DOLLARJAVA_HOME/bin/java"
    VER="DOLLAR("DOLLARJAVA" -version 2>&1 | head -1 | sed -E 's/.*version "([0-9]+).*/\1/')"
    if [ -z "DOLLARVER" ] || ! [ "DOLLARVER" -ge 21 ] 2>/dev/null; then
      echo "@NAME@ needs Java 21 — the same JDK you use in IntelliJ."
      echo "Found: DOLLAR("DOLLARJAVA" -version 2>&1 | head -1)"
      exit 1
    fi
    # macOS: name AND icon the Dock tile at JVM startup, so the app shows its own icon from
    # the first frame -- during the model picker and the Documents-access prompt -- instead
    # of the generic Java icon until Swing sets it later. -Xdock:* is macOS-only (it aborts
    # the JVM on Linux with "Unrecognized option"), hence the uname guard -- written as `if`,
    # since a bare `[ ] && x=y` returns 1 off macOS and `set -e` would kill the launcher.
    # The two -Xdock flags must be two separate words, so two vars (not one string).
    DOCKNAME=""; DOCKICON=""
    if [ "DOLLAR(uname)" = "Darwin" ]; then
      DOCKNAME="-Xdock:name=KSL @NAME@"
      DOCKICON="-Xdock:icon=DOLLARDIR/@NAME@.icns"
    fi
    exec "DOLLARJAVA" DOLLAR{DOCKNAME:+"DOLLARDOCKNAME"} DOLLAR{DOCKICON:+"DOLLARDOCKICON"} "-Dksl.builtinBundles=DOLLARKSL_EXAMPLES/bundles" "-Dksl.builtinLayouts=DOLLARKSL_EXAMPLES/layouts"@JVMARGS@ -cp "DOLLARKSL_SUPPORT/lib/*:DOLLARDIR/@NAME@.jar" @MAIN@ "DOLLAR@"
""".trimIndent()

val cliLauncherTemplate = """
    #!/bin/bash
    # @NAME@ — KSLWork CLI launcher (runs on your system Java 21).
    set -e
    DIR="DOLLAR(cd "DOLLAR(dirname "DOLLAR0")" && pwd)"
    JAVA=java
    [ -n "DOLLARJAVA_HOME" ] && [ -x "DOLLARJAVA_HOME/bin/java" ] && JAVA="DOLLARJAVA_HOME/bin/java"
    VER="DOLLAR("DOLLARJAVA" -version 2>&1 | head -1 | sed -E 's/.*version "([0-9]+).*/\1/')"
    if [ -z "DOLLARVER" ] || ! [ "DOLLARVER" -ge 21 ] 2>/dev/null; then
      echo "@NAME@ needs Java 21 — the same JDK you use in IntelliJ."
      echo "Found: DOLLAR("DOLLARJAVA" -version 2>&1 | head -1)"
      exit 1
    fi
    exec "DOLLARJAVA"@JVMARGS@ -jar "DOLLARDIR/@NAME@.jar" "DOLLAR@"
""".trimIndent()

val serverLauncherTemplate = """
    #!/bin/bash
    # @NAME@ — KSL server launcher (runs on your system Java 21).
    set -e
    DIR="DOLLAR(cd "DOLLAR(dirname "DOLLAR0")" && pwd)"
    # The suite's support root (<KSL_HOME>/.support once installed): the shared lib/ and the
    # server jars. The shipped examples sit beside it in a visible <KSL_HOME>/examples.
    KSL_SUPPORT="DOLLAR(cd "DOLLARDIR/../.." && pwd)"
    # Same expression as the app launcher, and it must stay so: a server launcher sits at
    # .support/Servers/<name>/, an app at .support/Apps/<Name>/, so both are two levels under the
    # support root. This line was missing while the exec below already read DOLLARKSL_EXAMPLES, so
    # every server resolved -Dksl.builtinBundles=/bundles and found no shipped bundles at all.
    KSL_EXAMPLES="DOLLAR(cd "DOLLARKSL_SUPPORT/.." && pwd)/examples"
    # Pin cwd to our own dir: an agent may spawn us with an arbitrary/stale working directory.
    cd "DOLLARDIR"
    JAVA=java
    [ -n "DOLLARJAVA_HOME" ] && [ -x "DOLLARJAVA_HOME/bin/java" ] && JAVA="DOLLARJAVA_HOME/bin/java"
    VER="DOLLAR("DOLLARJAVA" -version 2>&1 | head -1 | sed -E 's/.*version "([0-9]+).*/\1/')"
    if [ -z "DOLLARVER" ] || ! [ "DOLLARVER" -ge 21 ] 2>/dev/null; then
      echo "@NAME@ needs Java 21 — the same JDK you use in IntelliJ."
      echo "Found: DOLLAR("DOLLARJAVA" -version 2>&1 | head -1)"
      exit 1
    fi
    exec "DOLLARJAVA"@JVMARGS@ "-Dksl.builtinBundles=DOLLARKSL_EXAMPLES/bundles" "-Dksl.builtinLayouts=DOLLARKSL_EXAMPLES/layouts"@SELFD@ -cp "@SERVERLIB@DOLLARKSL_SUPPORT/lib/*:DOLLARDIR/@JAR@.jar" @MAIN@ "DOLLAR@"
""".trimIndent()

fun macLauncher(name: String, mainClass: String, jvmArgs: String): String =
    macLauncherTemplate.replace("@NAME@", name).replace("@MAIN@", mainClass)
        .replace("@JVMARGS@", jvmArgs).replace("DOLLAR", "\$") + "\n"

fun cliLauncher(name: String, jvmArgs: String): String =
    cliLauncherTemplate.replace("@NAME@", name).replace("@JVMARGS@", jvmArgs).replace("DOLLAR", "\$") + "\n"

// selfD: an extra -D naming this wrapper's own path, for the MCP stdio launcher only (see the
// call site). Substituted BEFORE the DOLLAR pass so it can use DOLLARDIR like the template does.
// serverLib: the jar names in server-lib/, which the launcher names one by one rather than as
// server-lib/*. An update unzips over the old install, and a jar a release stopped shipping stays
// behind; with a wildcard both versions load, and 0.4.0's server died at startup on the Ktor 3.2.3
// jars an update had left beside 3.6.0. Relative paths, because the launcher has cd'd to its own dir
// (and Windows caps a batch line at 8191 characters, which 68 absolute paths would approach).
fun serverLibClasspath(serverLib: List<String>, sep: String, slash: String): String =
    serverLib.joinToString("") { "server-lib$slash$it$sep" }

fun serverLauncher(name: String, jar: String, mainClass: String, jvmArgs: String, serverLib: List<String>, selfD: String = ""): String =
    serverLauncherTemplate.replace("@NAME@", name).replace("@JAR@", jar)
        .replace("@MAIN@", mainClass).replace("@JVMARGS@", jvmArgs).replace("@SELFD@", selfD)
        .replace("@SERVERLIB@", serverLibClasspath(serverLib, ":", "/"))
        .replace("DOLLAR", "\$") + "\n"

fun jarOf(task: org.gradle.api.tasks.TaskProvider<*>): java.io.File =
    (task.get() as org.gradle.api.tasks.bundling.Jar).archiveFile.get().asFile

// Each app/server's `application {}` may set applicationDefaultJvmArgs (e.g. the servers'
// -Dlogback.configurationFile that routes logging to stderr — essential for a clean MCP stdio
// channel). Propagate them into the launcher; leading-space keeps the exec line clean when empty.
fun jvmArgsOf(project: Project): String {
    val args = project.extensions.getByType(org.gradle.api.plugins.JavaApplication::class.java)
        .applicationDefaultJvmArgs.joinToString(" ")
    return if (args.isEmpty()) "" else " $args"
}

/**
 * kotlin-logging 8 prints a startup message on standard output unless the system property
 * kotlin-logging.logStartupMessage is false. KSLCore does not set it (a library should not change a JVM-wide
 * setting), so every program the suite ships sets it through its launcher's JVM arguments. This fails the
 * build when a launcher target's arguments do not carry it, so a new app cannot forget it.
 */
val verifyStartupMessageOff by tasks.registering {
    group = "verification"
    description = "Assert every suite launcher passes -Dkotlin-logging.logStartupMessage=false."
    val flag = "-Dkotlin-logging.logStartupMessage=false"
    val launcherArgs: Map<String, String> =
        (kslAppTargets.map { it.first } + listOf(kslBundleTools, kslSuite, kslServerTray, kslBridge))
            .associate { it.name to jvmArgsOf(it) }
    doLast {
        val missing = launcherArgs.filterValues { !it.split(" ").contains(flag) }.keys
        if (missing.isNotEmpty()) throw GradleException(
            "These launcher targets do not pass $flag in applicationDefaultJvmArgs, so their programs print " +
                "kotlin-logging's startup message: ${missing.sorted().joinToString(", ")}"
        )
        logger.lifecycle("every launcher target turns off the kotlin-logging startup message")
    }
}
tasks.named("check") { dependsOn(verifyStartupMessageOff) }

// Windows .cmd launchers (written CRLF). Batch uses %VAR% / %* / ';' and no '$', so these
// templates need no escaping. GUI apps use javaw + start (no lingering console); the KSL-runtime
// servers and CLIs use java. The full Java-21 check stays in the installer preflight.
//
// The console server keeps `java.exe` deliberately: run from a terminal, its output belongs in that
// terminal. What that did not consider is the double-click, which install.ps1 makes likely by printing
// the .support\Servers\<name>\ path -- a student checking whether the server works gets a bare
// console that looks like an error, closes it, and kills the server they were testing. The banner in
// winServerTemplate answers that without changing the interpreter, which would break the case the
// template is right about.
// Each also pins its own dir (cd /d "%~dp0") so a client spawning the launcher with an arbitrary
// or stale cwd can't break it, and trusts %JAVA_HOME% only when its java(w).exe exists (else PATH java).
val winAppTemplate = """
    @echo off
    setlocal
    cd /d "%~dp0"
    set "JAVAW=javaw"
    if defined JAVA_HOME if exist "%JAVA_HOME%\bin\javaw.exe" set "JAVAW=%JAVA_HOME%\bin\javaw.exe"
    "%JAVAW%" -version >nul 2>&1
    if errorlevel 1 (
      echo @NAME@ needs Java 21 - the same JDK you use in IntelliJ.
      pause
      exit /b 1
    )
    start "" "%JAVAW%"@JVMARGS@ "-Dksl.builtinBundles=%~dp0..\..\..\examples\bundles" "-Dksl.builtinLayouts=%~dp0..\..\..\examples\layouts" -cp "%~dp0..\..\lib\*;%~dp0@NAME@.jar" @MAIN@ %*
""".trimIndent()

val winServerTemplate = """
    @echo off
    setlocal
    cd /d "%~dp0"
    set "JAVA=java"
    if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA=%JAVA_HOME%\bin\java.exe"
    "%JAVA%" -version >nul 2>&1
    if errorlevel 1 (
      echo @NAME@ needs Java 21 - the same JDK you use in IntelliJ.
      exit /b 1
    )
    echo ============================================================
    echo  This window IS @NAME@. It is running, not reporting an error.
    echo  Closing this window STOPS the server.
    echo  To run it without a window, use the KSL Server tray app.
    echo ============================================================
    "%JAVA%"@JVMARGS@ "-Dksl.builtinBundles=%~dp0..\..\..\examples\bundles" "-Dksl.builtinLayouts=%~dp0..\..\..\examples\layouts"@SELFD@ -cp "@SERVERLIB@%~dp0..\..\lib\*;%~dp0@JAR@.jar" @MAIN@ %*
""".trimIndent()

val winCliTemplate = """
    @echo off
    setlocal
    cd /d "%~dp0"
    set "JAVA=java"
    if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA=%JAVA_HOME%\bin\java.exe"
    "%JAVA%" -version >nul 2>&1
    if errorlevel 1 (
      echo @NAME@ needs Java 21 - the same JDK you use in IntelliJ.
      exit /b 1
    )
    "%JAVA%"@JVMARGS@ -jar "%~dp0@NAME@.jar" %*
""".trimIndent()

fun winAppLauncher(name: String, mainClass: String, jvmArgs: String) =
    (winAppTemplate.replace("@NAME@", name).replace("@MAIN@", mainClass)
        .replace("@JVMARGS@", jvmArgs)).replace("\n", "\r\n") + "\r\n"

fun winServerLauncher(name: String, jar: String, mainClass: String, jvmArgs: String, serverLib: List<String>, selfD: String = "") =
    (winServerTemplate.replace("@NAME@", name).replace("@JAR@", jar).replace("@MAIN@", mainClass)
        .replace("@JVMARGS@", jvmArgs).replace("@SELFD@", selfD)
        .replace("@SERVERLIB@", serverLibClasspath(serverLib, ";", "\\"))).replace("\n", "\r\n") + "\r\n"

fun winCliLauncher(name: String, jvmArgs: String) =
    (winCliTemplate.replace("@NAME@", name).replace("@JVMARGS@", jvmArgs)).replace("\n", "\r\n") + "\r\n"

// Windowless Windows GUI launcher for a GUI-entry server (manifest `entry: "gui"`): javaw + start
// (no console), invoked with NO args so the main opens the setup/agent window. @EXEC@ is the
// java-invocation tail — a shared-lib classpath + main class — and @DFLAGS@ carries any extra -D
// properties. Windows needs this separate from a console `java` launcher, whose double-click would
// leave a console window. Used by the suite's ksl-server (menu-bar) GUI launcher below.
val winServerGuiTemplate = """
    @echo off
    setlocal
    cd /d "%~dp0"
    set "JAVAW=javaw"
    if defined JAVA_HOME if exist "%JAVA_HOME%\bin\javaw.exe" set "JAVAW=%JAVA_HOME%\bin\javaw.exe"
    "%JAVAW%" -version >nul 2>&1
    if errorlevel 1 (
      echo @NAME@ needs Java 21 - the same JDK you use in IntelliJ.
      pause
      exit /b 1
    )
    start "" "%JAVAW%"@JVMARGS@@DFLAGS@ @EXEC@
""".trimIndent()

fun winServerGuiLauncher(name: String, exec: String, jvmArgs: String, dFlags: String = "") =
    (winServerGuiTemplate.replace("@NAME@", name).replace("@EXEC@", exec)
        .replace("@JVMARGS@", jvmArgs).replace("@DFLAGS@", dFlags)).replace("\n", "\r\n") + "\r\n"

/*
 * Fails the build if any generated launcher reads a shell variable it never sets.
 *
 * This exists because of a specific escape. When the shipped bundles moved from .support/bundles to a
 * visible examples/, the app launcher template gained a KSL_EXAMPLES assignment and the SERVER template did
 * not -- while both templates' exec lines already read it. Every server therefore ran with
 * -Dksl.builtinBundles=/bundles, looked in the filesystem root, and reported no shipped bundles. Nothing
 * failed: shell expands an unset variable to the empty string, the launcher started, and only a user
 * wondering where the examples went would ever notice. The server template's own comment even described
 * the examples folder correctly -- the intent was recorded and the code was not.
 *
 * Checks the ASSEMBLED launchers rather than the templates, because the launchers are what ship and the
 * templates are three substitutions away from them.
 */
val checkLauncherVariables by tasks.registering {
    group = "verification"
    description = "Assert no generated launcher reads a KSL_* shell variable it never assigns."
    // Reads the staged payload, so it must follow assembly. Wired into packageKSLWork below rather than
    // into `check`: the payload is ~150 MB to stage and no ordinary check should pay for that, but no zip
    // should ever be built without it.
    dependsOn("assembleKSLWork")
    val root = kslWorkDir
    doLast {
        val dir = root.get().asFile
        require(dir.isDirectory) { "no assembled payload at $dir — run assembleKSLWork first" }
        val referenced = Regex("""\$\{?(KSL_[A-Z_]+)""")
        val problems = mutableListOf<String>()
        dir.walkTopDown()
            // The unix launchers: no extension, executable, and a shell shebang. The .cmd twins use
            // literal relative paths and have no variables of this kind to get wrong.
            .filter { it.isFile && it.extension.isEmpty() && it.canExecute() }
            .forEach { script ->
                val text = script.readText()
                if (!text.startsWith("#!")) return@forEach
                val used = referenced.findAll(text).map { it.groupValues[1] }.toSet()
                for (name in used.sorted()) {
                    // An assignment is `NAME=` at the start of a line, allowing leading whitespace.
                    if (!Regex("""(?m)^\s*$name=""").containsMatchIn(text)) {
                        problems += "${script.relativeTo(dir)}: reads \$$name but never assigns it"
                    }
                }
            }
        if (problems.isNotEmpty()) {
            throw GradleException(
                "Generated launcher(s) read a shell variable that is never set. Shell expands it to the " +
                    "empty string, so the launcher runs and silently resolves the wrong path:\n" +
                    problems.joinToString("\n") { "  $it" }
            )
        }
        logger.lifecycle("launcher variables are all assigned where they are used")
    }
}

val checkUpdaterCoverage by tasks.registering {
    group = "verification"
    description = "Assert `ksl update` accounts for every top-level directory the payload ships."
    // The sibling of checkLauncherVariables, and it exists for the same reason: install.sh and bin/ksl
    // are two implementations of "put the payload on disk", and only one of them gets updated when the
    // payload changes. When the shipped examples moved out of .support/ in 0.3.0 the installer learned
    // about examples/ and the updater did not, so `ksl update` refreshed neither the model bundles nor
    // the polished layouts -- and said "updated the whole suite" regardless. A silent no-op is the worst
    // failure mode there is, so it gets a build-time check rather than a comment.
    dependsOn("assembleKSLWork")
    val root = kslWorkDir
    val ps1 = layout.projectDirectory.file("distribution/bin/ksl.ps1")
    val sh = layout.projectDirectory.file("distribution/bin/ksl")
    inputs.file(ps1)
    inputs.file(sh)
    doLast {
        val dir = root.get().asFile
        require(dir.isDirectory) { "no assembled payload at $dir — run assembleKSLWork first" }
        val shipped = dir.listFiles()?.filter { it.isDirectory }?.map { it.name }?.sorted().orEmpty()
        require(shipped.isNotEmpty()) { "assembled payload at $dir has no directories — assembly is broken" }
        val shippedFiles = dir.listFiles()?.filter { it.isFile }?.map { it.name }?.sorted().orEmpty()

        val problems = mutableListOf<String>()
        // The bash updater extracts the whole zip and relocates, so it has no list to fall out of step
        // with. Assert that stays true: a reintroduced allow-list is the bug, not a style choice.
        val shText = sh.asFile.readText()
        if (!Regex("""unzip\s+-q\s+-o\s+"\${'$'}zip"\s+-d""").containsMatchIn(shText)) {
            problems += "distribution/bin/ksl: the whole-suite update no longer extracts the entire zip. " +
                "If it has gone back to naming directories, every future payload change must remember to " +
                "update that list."
        }
        // Extracting the whole zip is necessary but NOT sufficient, and assuming otherwise is what let
        // a broken `ksl update` pass this very check: the bash updater unzips into .support, so every
        // item belonging in the VISIBLE software root must additionally be moved out. install.sh does
        // those moves; the updater has to do the same ones or it reports success and refreshes nothing.
        // Verified by test 2026-08-14 -- skills/ and README.md were extracted and never relocated.
        val visibleRootItems = (shipped + shippedFiles).filter { it !in setOf("Apps", "Servers", "Tools", "lib") }
        for (name in visibleRootItems) {
            if (name in setOf("manifest.json", "VERSIONS.txt")) continue
            if (!Regex("""SUPPORT/${Regex.escape(name)}"""").containsMatchIn(shText)) {
                problems += "distribution/bin/ksl: the payload ships $name into the visible software root, " +
                    "but the whole-suite update never moves it out of .support, so `ksl update` will " +
                    "report success and leave the previous release's copy in place"
            }
        }
        // The PowerShell twin does need a list, because examples/ goes to a different root.
        val ps1Text = ps1.asFile.readText()
        // Deliberately not a bare `contains("name")`: the first version of this check was, and a
        // stray mention of "examples" in an unrelated line was enough to satisfy it while the
        // extraction had been removed. Look only at where extraction is actually decided --
        // the foreach list, an explicit ExtractItem call, or a zip-entry glob like "bin/*".
        val extractedNames = buildSet {
            Regex("""foreach\s*\(\s*\$\w+\s+in\s+@\(([^)]*)\)\s*\)""").findAll(ps1Text).forEach { m ->
                Regex("\"([^\"]+)\"").findAll(m.groupValues[1]).forEach { add(it.groupValues[1]) }
            }
            Regex("""ExtractItem\s+\$\w+\s+"([^"]+)"""").findAll(ps1Text).forEach { add(it.groupValues[1]) }
            Regex(""""([A-Za-z0-9_.-]+)/\*"""").findAll(ps1Text).forEach { add(it.groupValues[1]) }
        }
        for (name in shipped) {
            if (name !in extractedNames) {
                problems += "distribution/bin/ksl.ps1: the payload ships $name/ but the updater never " +
                    "mentions it, so `ksl update` will silently leave it stale"
            }
        }
        // Top-level FILES need the same check, and used to escape it. ExtractItem matches "<dir>/*"
        // only, so a root file (README.md) is invisible to the directory sweep above and would be
        // left at the previous release's copy forever -- the same silent-staleness failure the
        // examples/ miss produced in 0.3.0, in a shape the guard could not see.
        for (name in shippedFiles) {
            // manifest.json / VERSIONS.txt are written by the installer into .support, not shipped
            // to the software root, so they are not the updater's to refresh.
            if (name in setOf("manifest.json", "VERSIONS.txt")) continue
            if (!Regex("""ExtractRootFile\s+\$\w+\s+"${Regex.escape(name)}"""").containsMatchIn(ps1Text)) {
                problems += "distribution/bin/ksl.ps1: the payload ships the root file $name but the " +
                    "updater never extracts it, so `ksl update` will silently leave it stale"
            }
        }
        if (problems.isNotEmpty()) {
            throw GradleException(
                "`ksl update` does not cover the payload it ships. The payload's top-level directories " +
                    "are ${shipped.joinToString(", ")}:\n" + problems.joinToString("\n") { "  $it" }
            )
        }
        logger.lifecycle(
            "ksl update covers all ${shipped.size} shipped directories (${shipped.joinToString(", ")})" +
                if (shippedFiles.isNotEmpty()) " and ${shippedFiles.size} root file(s) (${shippedFiles.joinToString(", ")})" else "",
        )
    }
}

/**
 * The runtime libraries of an app or server, resolved by the root project itself.
 *
 * Under org.gradle.parallel a task may not resolve another project's configuration (Gradle refuses:
 * "attempted without an exclusive lock"). Each target gets a configuration here that depends on that
 * project, resolved like the project's own runtimeClasspath; the project's own jar is filtered out where
 * it is read, since the payload ships it separately under the launcher-contract name.
 */
fun kslRuntimeOf(target: Project): Configuration =
    configurations.maybeCreate("kslRuntime${target.name}").apply {
        isCanBeConsumed = false
        isCanBeResolved = true
        val source = configurations.getByName("runtimeClasspath").attributes
        attributes {
            source.keySet().forEach { key ->
                @Suppress("UNCHECKED_CAST")
                attribute(key as Attribute<Any>, source.getAttribute(key)!!)
            }
        }
        dependencies.add(project.dependencies.create(target))
    }

tasks.register("assembleKSLWork") {
    group = "distribution"
    description = "Assemble the KSLWork payload (shared lib/ + thin app JARs + kslpkg + launchers) under build/kslwork"
    dependsOn(validateKSLAppIcons)
    kslAppTargets.forEach { (app, _) ->
        dependsOn(app.tasks.named("jar"))
        inputs.files(kslRuntimeOf(app))
    }
    inputs.files(kslIconTargets.flatMap { target -> kslAppIconFiles(target) })
    dependsOn(kslBundleTools.tasks.named("shadowJar"))
    inputs.files(kslBundleTools.tasks.named("shadowJar"))
    // The suite trio: thin suite + tray jars (over lib/ + a shared server-lib/) and the fat bridge jar.
    listOf(kslSuite, kslServerTray).forEach { server ->
        dependsOn(server.tasks.named("jar"))
        inputs.files(kslRuntimeOf(server))
    }
    dependsOn(kslBridge.tasks.named("shadowJar"))
    inputs.files(kslBridge.tasks.named("shadowJar"))
    exampleBundles.forEach { (task, jar) ->
        dependsOn(kslExamples.tasks.named(task))
        inputs.file(kslExamples.layout.buildDirectory.file("libs/$jar"))
    }
    inputs.file("distribution/bin/ksl")
    inputs.file("distribution/bin/ksl.ps1")
    inputs.file("distribution/bin/ksl.cmd")
    outputs.dir(kslWorkDir)
    // Resolved artifacts as providers over the root's own configurations (see kslRuntimeOf), read in doLast.
    fun resolvedArtifactsOf(proj: Project) =
        kslRuntimeOf(proj).incoming.artifacts.resolvedArtifacts.map { arts ->
            arts.filterNot { (it.id.componentIdentifier as? ProjectComponentIdentifier)?.projectPath == proj.path }
        }
    val appArtifacts = kslAppTargets.map { (app, _) -> resolvedArtifactsOf(app) }
    val serverArtifacts = listOf(kslSuite, kslServerTray).map { resolvedArtifactsOf(it) }
    doLast {
        val root = kslWorkDir.get().asFile
        root.deleteRecursively()
        // module key -> version; a project dependency is keyed by its path, at one "version".
        fun moduleOf(art: org.gradle.api.artifacts.result.ResolvedArtifactResult): Pair<String, String> =
            when (val c = art.id.componentIdentifier) {
                is org.gradle.api.artifacts.component.ModuleComponentIdentifier -> "${c.group}:${c.module}" to c.version
                is ProjectComponentIdentifier -> "project${c.projectPath}" to "project"
                else -> c.displayName to "?"
            }
        val runtimeArts = appArtifacts.map { it.get() }

        // Version-conflict guard: the shared lib/ must carry ONE version per artifact. From a
        // single commit this holds; if two apps ever resolve the same module to different
        // versions, fail loudly rather than silently ship both jars onto the classpath.
        val byModule = linkedMapOf<String, MutableSet<String>>()
        runtimeArts.forEach { arts ->
            arts.forEach { art ->
                val (module, version) = moduleOf(art)
                byModule.getOrPut(module) { sortedSetOf() }.add(version)
            }
        }
        val conflicts = byModule.filterValues { it.size > 1 }
        if (conflicts.isNotEmpty()) throw GradleException(
            "assembleKSLWork: version conflict(s) in the shared lib union (ship one version per artifact):\n" +
                conflicts.entries.joinToString("\n") { "  ${it.key} -> ${it.value}" })

        // shared lib/ = the complete union of the apps' runtime jars, deduped by filename.
        val libDir = root.resolve("lib").apply { mkdirs() }
        runtimeArts.flatMap { arts -> arts.map { it.file } }.associateBy { it.name }.values
            .forEach { it.copyTo(libDir.resolve(it.name), overwrite = true) }

        // each app: thin module jar (renamed to the stable launcher-contract name) + launcher.
        kslAppTargets.forEach { (app, target) ->
            val appDir = root.resolve("Apps/$target").apply { mkdirs() }
            jarOf(app.tasks.named("jar")).copyTo(appDir.resolve("$target.jar"), overwrite = true)
            kslAppIconFiles(target).forEach { icon ->
                require(icon.isFile) { "missing desktop icon asset: ${icon.path}" }
                icon.copyTo(appDir.resolve(icon.name), overwrite = true)
            }
            val main = app.extensions.getByType(org.gradle.api.plugins.JavaApplication::class.java).mainClass.get()
            val appJvm = jvmArgsOf(app)
            appDir.resolve(target).apply { writeText(macLauncher(target, main, appJvm)); setExecutable(true) }
            appDir.resolve("$target.cmd").writeText(winAppLauncher(target, main, appJvm))
        }

        // kslpkg: the trimmed, self-contained shadow fat jar + a CLI launcher (system Java, no JRE).
        val toolsDir = root.resolve("Tools/kslpkg").apply { mkdirs() }
        jarOf(kslBundleTools.tasks.named("shadowJar")).copyTo(toolsDir.resolve("kslpkg.jar"), overwrite = true)
        val kslpkgJvm = jvmArgsOf(kslBundleTools)
        toolsDir.resolve("kslpkg").apply { writeText(cliLauncher("kslpkg", kslpkgJvm)); setExecutable(true) }
        toolsDir.resolve("kslpkg.cmd").writeText(winCliLauncher("kslpkg", kslpkgJvm))

        // KSL-runtime servers: thin server jar + a small server-lib/. server-lib/ holds the deps
        // the shared lib/ does NOT already carry at the SAME version — i.e. the server-only extras
        // (KSLServiceCore, Ktor, MCP SDK) PLUS the server's own version of any module that skews
        // from lib/ (e.g. caffeine 3.1.8 vs lib/'s 2.9.3). The launcher puts server-lib/ AHEAD of
        // lib/ on the classpath, so the server gets its versions while the apps (which never see
        // server-lib/) keep lib/'s — no build-wide version alignment needed.
        val libModuleVersion = byModule.mapValues { it.value.first() }  // module -> version (one per)

        // The consolidated suite: three artifacts in ONE Servers/suite/ dir. The thin suite and
        // tray jars share a server-lib/ (their extras not already in lib/); the bridge is a self-contained
        // fat jar stdio clients spawn. Launchers: ksl-suite (the HTTP server — exec'd as a child by the
        // tray, or run directly when hosted), ksl-server (the entry:"gui" menu-bar agent), and ksl-bridge
        // (the stdio<->HTTP pump). The tray launcher passes the two sibling launcher paths via -D so the
        // agent can start the suite child and manage its own Start-at-login without guessing paths.
        run {
            val suiteDir = root.resolve("Servers/suite").apply { mkdirs() }
            jarOf(kslSuite.tasks.named("jar")).copyTo(suiteDir.resolve("ksl-suite-mcp.jar"), overwrite = true)
            jarOf(kslServerTray.tasks.named("jar")).copyTo(suiteDir.resolve("ksl-server.jar"), overwrite = true)
            jarOf(kslBridge.tasks.named("shadowJar")).copyTo(suiteDir.resolve("ksl-bridge.jar"), overwrite = true)

            // Shared server-lib/: the union of the suite's and tray's runtime deps NOT already carried by
            // lib/ at the same version (KSLServiceCore, KSLServerMcp, the search libs with their baked
            // indexes, MCP SDK, Ktor, ...). server-lib/ goes AHEAD of lib/ on the classpath; dedup by filename.
            val suiteLibDir = suiteDir.resolve("server-lib").apply { mkdirs() }
            val suiteOverrides = sortedSetOf<String>()
            serverArtifacts.forEach { arts ->
                arts.get().forEach { art ->
                    val (module, version) = moduleOf(art)
                    val libVer = libModuleVersion[module]
                    if (libVer != version) {
                        art.file.copyTo(suiteLibDir.resolve(art.file.name), overwrite = true)
                        if (libVer != null) suiteOverrides += "${module.substringAfter(':')} $version (lib/ has $libVer)"
                    }
                }
            }

            val serverLib = suiteLibDir.listFiles { f -> f.name.endsWith(".jar") }?.map { it.name }?.sorted() ?: emptyList()
            val suiteJvm = jvmArgsOf(kslSuite)
            val trayJvm = jvmArgsOf(kslServerTray)
            val bridgeJvm = jvmArgsOf(kslBridge)

            // ksl-suite: the HTTP MCP server (thin over server-lib/ + lib/).
            suiteDir.resolve("ksl-suite").apply {
                writeText(serverLauncher("ksl-suite", "ksl-suite-mcp", "ksl.server.suite.MainKt", suiteJvm, serverLib)); setExecutable(true)
            }
            suiteDir.resolve("ksl-suite.cmd").writeText(winServerLauncher("ksl-suite", "ksl-suite-mcp", "ksl.server.suite.MainKt", suiteJvm, serverLib))

            // ksl-server: the menu-bar/tray agent (thin over server-lib/ + lib/). Both sibling launcher
            // paths go in via -D (DOLLARDIR / %~dp0 resolve to Servers/suite/ at run time).
            val trayUnixD = " \"-Dksl.suite.launcher=DOLLARDIR/ksl-suite\" \"-Dksl.server.launcher=DOLLARDIR/ksl-server\""
            val trayWinD = " \"-Dksl.suite.launcher=%~dp0ksl-suite.cmd\" \"-Dksl.server.launcher=%~dp0ksl-server.cmd\""
            suiteDir.resolve("ksl-server").apply {
                writeText(serverLauncher("ksl-server", "ksl-server", "ksl.server.tray.MainKt", trayJvm, serverLib, trayUnixD)); setExecutable(true)
            }
            suiteDir.resolve("ksl-server.cmd").writeText(winServerLauncher("ksl-server", "ksl-server", "ksl.server.tray.MainKt", trayJvm, serverLib, trayWinD))

            // ksl-bridge: the self-contained stdio<->HTTP bridge (fat jar; SetupCli auto-detects it here).
            suiteDir.resolve("ksl-bridge").apply { writeText(cliLauncher("ksl-bridge", bridgeJvm)); setExecutable(true) }
            suiteDir.resolve("ksl-bridge.cmd").writeText(winCliLauncher("ksl-bridge", bridgeJvm))

            // ksl-server is entry:"gui" (a menu-bar agent): stage the shared server icon + a windowless
            // Windows launcher (javaw, no console) that starts the tray with the sibling launcher -Ds.
            kslAppIconFiles("server").forEach { icon ->
                require(icon.isFile) { "missing server icon asset: ${icon.path}" }
                icon.copyTo(suiteDir.resolve(icon.name), overwrite = true)
            }
            val guiExec = "-cp \"" + serverLibClasspath(serverLib, ";", "\\") + "%~dp0..\\..\\lib\\*;%~dp0ksl-server.jar\" ksl.server.tray.MainKt"
            suiteDir.resolve("ksl-server-gui.cmd").writeText(winServerGuiLauncher("ksl-server", guiExec, trayJvm, trayWinD))

            logger.lifecycle(
                "assembleKSLWork: Servers/suite -> ksl-suite-mcp.jar + ksl-server.jar + ksl-bridge.jar (fat) + " +
                    "${suiteLibDir.listFiles()?.size ?: 0} server-lib jars + ksl-suite/ksl-server/ksl-bridge launchers",
            )
            if (suiteOverrides.isNotEmpty()) logger.lifecycle("assembleKSLWork:   suite server-lib/ overrides -> ${suiteOverrides.joinToString(", ")}")
        }


        // The shipped example bundles (see `exampleBundles` above). Without these a fresh
        // install opens an empty model picker and the student can do nothing until they
        // build a bundle from source — which would defeat a no-build distribution.
        val examplesDir = root.resolve("examples").apply { mkdirs() }
        val bundlesDir = examplesDir.resolve("bundles").apply { mkdirs() }
        exampleBundles.forEach { (_, jar) ->
            val src = kslExamples.layout.buildDirectory.file("libs/$jar").get().asFile
            require(src.isFile) { "expected example bundle ${src.path} (its task should have produced it)" }
            src.copyTo(bundlesDir.resolve(jar), overwrite = true)
            logger.lifecycle("assembleKSLWork: examples/bundles/$jar (${src.length() / 1024} KB)")
        }

        // The polished animation layouts, keyed <bundleId>/<modelId> so the animation app can offer the
        // one belonging to the model a student has open. Produced by :KSLExamples:publishAnimationLayouts;
        // absent in a source tree that has never run it, which is not fatal -- the apps simply have none
        // to offer -- but a release must have them, so say so loudly.
        val layoutSource = file("docs/animations/layouts")
        val layoutsDir = examplesDir.resolve("layouts").apply { mkdirs() }
        if (layoutSource.isDirectory) {
            layoutSource.copyRecursively(layoutsDir, overwrite = true)
            val count = layoutsDir.walkTopDown().count { it.isFile && it.name.endsWith(".lay.toml") }
            logger.lifecycle("assembleKSLWork: examples/layouts/ ($count layouts)")
        } else {
            logger.warn("assembleKSLWork: no docs/animations/layouts -- shipping without polished layouts")
        }

        // Agent skills for the MCP server (Claude-family clients): instructions plus a known-good
        // example config an assistant copies rather than authoring from scratch. Content, not
        // plumbing, so it lands in the VISIBLE software root beside examples/ -- same treatment,
        // same reason: a student told "the skill is in your KSL folder" must be able to find it.
        // Deliberately NOT a manifest.json item: like examples/, it is replaced wholesale on every
        // update, so there is nothing to install or uninstall independently.
        val skillsSource = file("distribution/skills")
        require(skillsSource.isDirectory) { "missing distribution/skills -- the payload would ship without agent skills" }
        val skillsDir = root.resolve("skills").apply { mkdirs() }
        skillsSource.copyRecursively(skillsDir, overwrite = true)
        logger.lifecycle("assembleKSLWork: skills/ (${skillsDir.walkTopDown().count { it.isFile }} files)")

        // The software root's own README -- what this folder is, what each part does, and the
        // software-here / work-there split. Kept as a shipped file rather than only as installer
        // output, so it is still there months later when the install messages are long gone.
        file("distribution/home/README.md").copyTo(root.resolve("README.md"), overwrite = true)
        logger.lifecycle("assembleKSLWork: README.md (software-root guide)")

        // the ksl helper (manage what's installed). Its sources live in distribution/bin/ —
        // the repo path mirrors where they land in the payload — and are copied in verbatim:
        // `ksl` (bash, macOS/Linux) + `ksl.ps1`/`ksl.cmd` (Windows).
        val binDir = root.resolve("bin").apply { mkdirs() }
        file("distribution/bin/ksl").copyTo(binDir.resolve("ksl"), overwrite = true).setExecutable(true)
        file("distribution/bin/ksl.ps1").copyTo(binDir.resolve("ksl.ps1"), overwrite = true)
        file("distribution/bin/ksl.cmd").copyTo(binDir.resolve("ksl.cmd"), overwrite = true)

        logger.lifecycle("assembleKSLWork: shared lib/ = ${libDir.listFiles()?.size ?: 0} jars; " +
            "${kslAppTargets.size} apps; kslpkg; suite; bin/ksl(+.ps1/.cmd)")
    }
}

// The release payload: zip build/kslwork into build/ksl-suite.zip. Launcher scripts (the
// extension-less files) must survive as executable, so the archive entries are marked 0755
// (harmless for the jars). Runs after assembleKSLWork and finalizes it, so one command emits both.
tasks.register<Zip>("packageKSLWork") {
    dependsOn(checkLauncherVariables)
    dependsOn(checkUpdaterCoverage)
    group = "distribution"
    description = "Zip the assembled KSLWork payload into build/ksl-suite.zip"
    dependsOn("assembleKSLWork")
    from(kslWorkDir)
    archiveFileName.set("ksl-suite.zip")
    destinationDirectory.set(layout.buildDirectory)
    filePermissions { unix("0755") }
    dirPermissions { unix("0755") }
}
tasks.named("assembleKSLWork") { finalizedBy("packageKSLWork") }

// The animation pack: a SECOND release asset, beside ksl-suite.zip. Deliberately not part of the suite
// payload -- most people installing the apps will never open these, and a download nobody asked for is
// the wrong place for 40 MB. Anyone who wants them takes them from the release page; the installer never
// looks at this file.
/*
 * The published gallery is generated by two tasks in two modules: KSLExamples writes the pages, traces and
 * layouts; KSLAppSwingAnimation renders the poster images, because that module owns the canvas and
 * KSLExamples must not depend on the desktop app.
 *
 * Composed here rather than by one module reaching for the other's task, so the two stay unaware of each
 * other and `buildAnimationSite -Pout=...` remains the single command that regenerates everything. A
 * second command that must be remembered is a second command that will be forgotten, and stale posters
 * would look exactly like current ones.
 */
project(":KSLExamples").tasks.named("buildAnimationSite") {
    // finalizedBy, not dependsOn: the posters are drawn FROM the traces, and it is the site generator that
    // captures any trace missing from build/showcase. Wired as a dependency the posters ran first, against
    // a directory nothing had filled yet -- which is exactly what happens after a `clean`, i.e. on the one
    // run that matters, a release.
    finalizedBy(":KSLAppSwingAnimation:renderAnimationPosters")
}

tasks.register<Zip>("packageAnimations") {
    group = "distribution"
    description = "Zip the self-contained animation pages into build/ksl-animations.zip"
    dependsOn(":KSLExamples:buildAnimationsPack")
    from(layout.buildDirectory.dir("ksl-animations"))
    archiveFileName.set("ksl-animations.zip")
    destinationDirectory.set(layout.buildDirectory)
}

// Stamp manifest.json's `suite` block for a release: compute the SHA-256 of the built
// ksl-suite.zip and write a ready-to-commit manifest to build/release/manifest.json with
// the version, the suite-v<version> asset URL, and that hash (the items catalog is
// preserved). The tracked manifest.json is NOT modified in place — the release runbook
// (docs/releasing-suite.md) copies the stamped file over it deliberately. Version comes from
// -PreleaseVersion, else the kslSuiteVersion property.
// The shipped code index hands students thousands of source links pinned to line ranges. Built from a
// moving branch, every one of them drifts as the branch moves, so a release must name the KSLCore release
// it indexes (a release branch such as R1_8_2). -PallowUnpinnedCodeIndex is for a dry run only.
tasks.register("checkCodeIndexPinned") {
    group = "verification"
    description = "Fail if the bundled code index cites develop or main rather than a KSLCore release."
    dependsOn(":KSLCodeSearch:generateCodeContent")
    doLast {
        val codeMeta = file("KSLCodeSearch/build/generated/code/code/meta.json")
        require(codeMeta.isFile) { "expected ${codeMeta.path} — :KSLCodeSearch:generateCodeContent should have produced it" }
        val indexedRef = Regex(""""kslVersion"\s*:\s*"([^"]*)"""").find(codeMeta.readText())?.groupValues?.get(1)
        if (indexedRef in setOf(null, "develop", "main") && project.findProperty("allowUnpinnedCodeIndex") == null) {
            throw GradleException(
                "the code index cites '$indexedRef', a branch that moves, so its source links would drift. " +
                    "Rebuild with -PkslVersion=<KSLCore release branch>, e.g. -PkslVersion=R1_8_2 " +
                    "(or pass -PallowUnpinnedCodeIndex for a dry run)."
            )
        }
        logger.lifecycle("checkCodeIndexPinned: the code index cites $indexedRef")
    }
}

tasks.register("stampSuiteManifest") {
    group = "distribution"
    description = "Stamp manifest.json's suite block (version + asset URL + sha256 of ksl-suite.zip)."
    dependsOn("packageKSLWork")
    dependsOn("checkCodeIndexPinned")
    doLast {
        val version = (project.findProperty("releaseVersion") as String?)?.takeIf { it.isNotBlank() }
            ?: (project.findProperty("kslSuiteVersion") as String?)
            ?: error("set kslSuiteVersion in gradle.properties or pass -PreleaseVersion=X.Y.Z")
        val zip = layout.buildDirectory.file("ksl-suite.zip").get().asFile
        require(zip.exists()) { "expected ${zip.path} — packageKSLWork should have produced it" }


        val md = MessageDigest.getInstance("SHA-256")
        zip.inputStream().buffered().use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) { val n = ins.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        val sha = md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val asset = "https://github.com/rossetti/KSL/releases/download/suite-v$version/ksl-suite.zip"
        val suiteLine = """  "suite": { "version": "$version", "asset": "$asset", "sha256": "$sha" },"""

        val manifestFile = file("manifest.json")
        val stamped = Regex("""(?m)^[ \t]*"suite":\s*\{.*\},[ \t]*$""")
            .replace(manifestFile.readText()) { suiteLine }
        check(stamped.contains(sha)) { "no \"suite\": { ... } line found to stamp in ${manifestFile.path}" }
        val out = layout.buildDirectory.file("release/manifest.json").get().asFile
        out.parentFile.mkdirs()
        out.writeText(stamped)

        logger.lifecycle("stampSuiteManifest: suite v$version  sha256=$sha")
        logger.lifecycle("  wrote ${out.path}  (review, then copy over manifest.json)")
        logger.lifecycle("  release: gh release create suite-v$version ${zip.path} --title \"KSL Suite $version\"")
    }
}

// The last check before the zip is uploaded: its SHA-256 must be the one stampSuiteManifest wrote into
// build/release/manifest.json. Anything that rebuilt the zip after stamping fails here, rather than in every
// student's install, which refuses a zip whose checksum is not the manifest's.
// Usage: ./gradlew checkSuiteStamp      (releasing-suite.md step 4, just before upload)
tasks.register("checkSuiteStamp") {
    group = "verification"
    description = "Fail if build/ksl-suite.zip is not the zip build/release/manifest.json was stamped with."
    mustRunAfter("packageKSLWork", "stampSuiteManifest", "checkUpdateOverOldInstall")
    val zip = layout.buildDirectory.file("ksl-suite.zip")
    val stamped = layout.buildDirectory.file("release/manifest.json")
    doLast {
        val zipFile = zip.get().asFile
        val manifest = stamped.get().asFile
        if (!manifest.isFile) throw GradleException("no ${manifest.path}: run stampSuiteManifest first")
        if (!zipFile.isFile) throw GradleException("no ${zipFile.path}: run stampSuiteManifest first")
        val expected = Regex(""""suite":\s*\{[^}]*"sha256":\s*"([0-9a-f]+)"""").find(manifest.readText())
            ?.groupValues?.get(1) ?: throw GradleException("no suite sha256 in ${manifest.path}")
        val md = MessageDigest.getInstance("SHA-256")
        zipFile.inputStream().buffered().use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) { val n = ins.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        val actual = md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        if (actual != expected) throw GradleException(
            "${zipFile.path} has sha256 $actual but the stamped manifest says $expected: the zip was rebuilt " +
                "after stamping. Run stampSuiteManifest again (with the same -PkslVersion) and check again."
        )
        logger.lifecycle("checkSuiteStamp: ${zipFile.name} matches the stamped manifest (sha256=$actual)")
    }
}

// ── Local install / uninstall (developer convenience) ────────────────────────────────
// NOT the shipped path: students install with the standalone install.sh / install.ps1 (no
// Gradle, no checkout). These wrap those installers so you can build+install from the IDE,
// defaulting the target to build/ksl-home so local testing has NO side effect on your real
// install -- both installers honor the KSL_HOME env var, which is the whole trick.
//
//   ./gradlew installKSLLocally                     -> build/ksl-home (safe, disposable)
//   ./gradlew installKSLLocally -Pdest=<abs-path>   -> a real install (e.g. ~/Applications/KSL)
//   ./gradlew uninstallKSLLocally [-Pdest=<abs-path>] [-PcleanStartMenu]
//
// Deliberately NOT wired into build/check/CI -- they run an external installer with a side effect.
val kslLocalDestProp: String? = findProperty("dest") as String?
val kslLocalDest: String = kslLocalDestProp
    ?: layout.buildDirectory.dir("ksl-home").get().asFile.path
val kslHostIsWindows: Boolean = System.getProperty("os.name").orEmpty().lowercase().contains("win")
// No -Pdest -> the disposable sandbox: also isolate the Windows Start Menu. A real -Pdest
// install keeps the normal Start Menu integration.
val kslLocalIsolated: Boolean = kslLocalDestProp == null
// Removing the real Start Menu shortcuts is opt-in; see uninstallKSLLocally.
val kslCleanStartMenu: Boolean = hasProperty("cleanStartMenu")
val kslLocalDestFile = file(kslLocalDest)
val kslBuildDirFile = layout.buildDirectory.get().asFile.canonicalFile

tasks.register<Exec>("installKSLLocally") {
    group = "distribution"
    description = "Build the suite and install it to -Pdest (default build/ksl-home). Dev convenience, not the shipped path."
    dependsOn("packageKSLWork")
    workingDir = projectDir                        // the installer reads manifest.json from beside itself
    environment("KSL_HOME", kslLocalDest)          // redirect the whole install to a throwaway dir
    // Default sandbox (no -Pdest): redirect every root that would otherwise touch real state, so a
    // local test install writes nothing outside $kslLocalDest. A real -Pdest install keeps the normal
    // workspace / Start Menu / agent-config integration.
    //   KSLWORK               both installers honor it -> bundles/ lands in the sandbox, not ~/Documents/KSLWork
    //   KSL_STARTMENU         ksl.ps1 honors it (ignored on macOS/Linux) -> Windows shortcuts under KSL_HOME
    //   KSL_AGENT_CONFIG_HOME read by the server JVMs at --setup/uninstall, NOT by the installer itself;
    //                         set here so it is reaped with the sandbox. Subsequent interactive commands
    //                         run in their own shell, so the doLast note tells the user to export it too.
    if (kslLocalIsolated) {
        environment("KSLWORK", "$kslLocalDest/work")
        environment("KSL_STARTMENU", "$kslLocalDest/StartMenu")
        environment("KSL_AGENT_CONFIG_HOME", "$kslLocalDest/agent-config")
    }
    if (kslHostIsWindows) {
        commandLine("powershell", "-ExecutionPolicy", "Bypass", "-File", "install.ps1", "-From", "build/ksl-suite.zip")
    } else {
        commandLine("./install.sh", "--from", "build/ksl-suite.zip")
    }
    doLast {
        logger.lifecycle("installKSLLocally: installed to $kslLocalDest  (try: $kslLocalDest/bin/ksl list)")
        // The install itself now writes nothing outside $kslLocalDest (KSL_HOME + KSLWORK, plus the
        // Start Menu on Windows). Agent config is the one thing the installer never touches but this
        // sandbox's LATER --setup / setup-GUI / `bin/ksl uninstall` do -- and they read the env of
        // whatever shell runs them, not this task's -- so tell the user how to keep those isolated too.
        if (kslLocalIsolated) logger.lifecycle(
            "  Isolated: KSL_HOME + KSLWORK" + (if (kslHostIsWindows) " + KSL_STARTMENU" else "") +
                " all under $kslLocalDest; the install touches nothing else.\n" +
                "  For this sandbox's later agent-config commands (its --setup, the setup GUI's\n" +
                "  \"Configure my coding agent\", or bin/ksl uninstall <server>), export the same redirect\n" +
                "  in your shell first, so they hit the sandbox and not your real Claude/Codex config:\n" +
                "        export KSL_AGENT_CONFIG_HOME=$kslLocalDest/agent-config\n" +
                "  (A Finder/Launchpad double-click can't inherit that, so it would edit the real config.)"
        )
    }
}

tasks.register<Delete>("uninstallKSLLocally") {
    group = "distribution"
    description = "Remove the -Pdest install (default build/ksl-home). Your KSLWork workspace is never touched."
    // -Pdest arrives raw from the command line and this task deletes it recursively, so a typo
    // (-Pdest=$HOME) must not take an unrelated tree with it. Proceed only when the target is the
    // disposable sandbox under build/, or actually looks like a KSL install.
    doFirst {
        if (kslLocalDestFile.exists()) {
            val underBuild = kslLocalDestFile.canonicalFile.toPath().startsWith(kslBuildDirFile.toPath())
            val looksLikeKsl = kslLocalDestFile.resolve(".support").isDirectory ||
                kslLocalDestFile.resolve("bin").isDirectory
            if (!underBuild && !looksLikeKsl) throw GradleException(
                "refusing to delete $kslLocalDest -- it is not under build/ and has no .support/ or " +
                    "bin/, so it does not look like a KSL install. Point -Pdest at the install root."
            )
        }
    }
    delete(kslLocalDest)
    // The real Start Menu is shared state: whichever install ran `ksl refresh` last owns the
    // shortcuts, so removing one install must not silently strip another's -- opt in with
    // -PcleanStartMenu. The default sandbox needs nothing here (KSL_STARTMENU put its shortcuts
    // under KSL_HOME, removed above), and shortcuts are recoverable via `ksl refresh`.
    if (kslHostIsWindows && !kslLocalIsolated && kslCleanStartMenu) {
        System.getenv("APPDATA")?.let { delete("$it/Microsoft/Windows/Start Menu/Programs/KSL") }
    }
    doLast { logger.lifecycle("uninstallKSLLocally: removed $kslLocalDest") }
}

// Install the packaged suite, update over it as an older install is updated, and require the KSL Server
// to start (see distribution/check-update-over-old-install.sh for why: 0.4.0 started on a fresh install
// and died on an updated one). macOS and Linux only: the script drives install.sh and bin/ksl.
// It checks the zip already built -- the one stampSuiteManifest hashed and step 4 uploads -- and never rebuilds
// it: a rebuild here (once without -PkslVersion, so with a code index citing develop) replaced the stamped zip
// with another, and the manifest's checksum no longer matched what was uploaded.
// Usage: ./gradlew checkUpdateOverOldInstall      (a release check: releasing-suite.md step 3, after step 2)
//        ./gradlew packageKSLWork checkUpdateOverOldInstall      (outside a release)
val kslOldReleaseJar: Configuration by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
dependencies { kslOldReleaseJar("io.ktor:ktor-http-jvm:3.2.3") }  // what 0.3.8 shipped in server-lib/

tasks.register<Exec>("checkUpdateOverOldInstall") {
    group = "verification"
    description = "Install the suite zip, update over it with leftover old jars, and require the server to start."
    mustRunAfter("packageKSLWork", "stampSuiteManifest")
    onlyIf("needs bash: install.sh and bin/ksl") { !kslHostIsWindows }
    workingDir = projectDir
    val oldJar = kslOldReleaseJar
    val zip = layout.buildDirectory.file("ksl-suite.zip")
    val scratch = layout.buildDirectory.dir("update-check")
    doFirst {
        if (!zip.get().asFile.isFile) throw GradleException(
            "no ${zip.get().asFile.path} to check: build it first (stampSuiteManifest in a release, " +
                "otherwise packageKSLWork checkUpdateOverOldInstall)"
        )
        commandLine(
            "distribution/check-update-over-old-install.sh",
            zip.get().asFile.path, scratch.get().asFile.path, oldJar.singleFile.path
        )
    }
}
