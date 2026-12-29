// Build file for KSLLayeringChecks: the layering rules of the build, checked by tests.
//
// The module has test sources only. It reads the other modules' source text and the build graph, never their
// classes, so it depends on no module, cannot form a dependency cycle, and runs even when another module does not
// compile. Its tests run in `check` and `build`. Gradle reruns them only when a source, a build file or the module
// graph changes. It is NOT published.

plugins {
    kotlin("jvm") version "2.4.21"
}

group = "io.github.rossetti"
version = "1.0-SNAPSHOT"   // NOT published to Maven

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
}

kotlin {
    jvmToolchain(21)
}

// The module graph is read from Gradle's model, not from the build files' text, so every other module is
// evaluated first and its declared dependencies are complete.
val others = rootProject.subprojects.filter { it != project }.sortedBy { it.name }
others.forEach { evaluationDependsOn(it.path) }

/**
 * The class paths a module's main code is built and run with. Their dependencies include those inherited from
 * `api`, `implementation`, `compileOnly`, `compileOnlyApi` and `runtimeOnly`.
 */
val mainClasspaths = listOf("compileClasspath", "runtimeClasspath")

// One line per module ("module <name> <directory>") and per project dependency of its main code
// ("dependency <module> <class path> <target>"), computed while the build is configured. Modules are named by
// their project paths without the leading colon.
val graphLines: List<String> = others.flatMap { p ->
    val name = p.path.removePrefix(":")
    listOf("module $name ${p.projectDir.relativeTo(rootDir).invariantSeparatorsPath}") +
        mainClasspaths.mapNotNull { p.configurations.findByName(it) }.flatMap { c ->
            c.allDependencies.withType(ProjectDependency::class.java)
                .map { "dependency $name ${c.name} ${it.path.removePrefix(":")}" }
        }.distinct()
}

val writeModuleGraph by tasks.registering {
    group = "verification"
    description = "Write each module's directory and the project dependencies of its main code."
    val lines = graphLines
    val out = layout.buildDirectory.file("layering/module-graph.txt")
    inputs.property("graph", lines)
    outputs.file(out)
    doLast { out.get().asFile.apply { parentFile.mkdirs() }.writeText(lines.joinToString("\n", postfix = "\n")) }
}

tasks.test {
    useJUnitPlatform()
    dependsOn(writeModuleGraph)
    val root = rootDir
    systemProperty("ksl.layering.root", root.path)
    systemProperty("ksl.layering.graph", layout.buildDirectory.file("layering/module-graph.txt").get().asFile.path)
    // Everything the rules read: the module graph (which changes when a module is added), each module's sources
    // and build file, and the browser build's sources, which the animation layout rule also reads.
    inputs.file(writeModuleGraph.map { it.outputs.files.singleFile }).withPathSensitivity(PathSensitivity.RELATIVE)
    others.forEach { p ->
        inputs.files(p.fileTree("src") { include("**/*.kt", "**/*.java") })
            .withPropertyName("sources of ${p.name}").withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.files(p.buildFile).withPropertyName("build file of ${p.name}")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
    inputs.files(fileTree(root.resolve("KSLAnimationCore/src")) { include("**/*.kt") })
        .withPropertyName("browser build sources").withPathSensitivity(PathSensitivity.RELATIVE)
}
