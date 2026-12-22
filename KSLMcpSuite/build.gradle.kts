// KSLMcpSuite — the aggregated MCP server and composition root. One long-running HTTP server that
// exposes the simulation, textbook, and source-code tool surfaces on a single MCP endpoint, so a
// client configures ONE server and gets every enabled tool. It owns the McpToolCapability contract
// and the book/code MCP adapters; the simulation tools come from KSLServerMcp, and the search
// backends from the mcp-free KSLBookSearch / KSLCodeSearch libraries. Heavy state is built once and
// shared across SSE sessions.
plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    application
    id("com.gradleup.shadow") version "9.6.1"
}

group = "io.github.rossetti"
// The suite reports the whole-distribution version (kslSuiteVersion), stamped into the shadowJar
// manifest below so /version, /health, and the console show the real release, not "dev".
version = (findProperty("kslSuiteVersion") as String?) ?: "1.0.0"

repositories { mavenCentral() }

kotlin { jvmToolchain(21) }

// Headless server. KSLCore brings no lets-plot display frontend (the Batik one, whose static initializer probes
// for a display and throws without one), so report rendering, HTML and SVG and the PNG, JPEG and TIF export through
// lets-plot's AWT platform module, works with no display. This module's HeadlessClassPathTest asserts the frontend
// stays off the class path. Showing a plot in a window is the one thing that needs a display, and a server never
// does it.

dependencies {
    implementation(project(":KSLServiceCore"))     // ServerConfig, stores, BundleRegistry, HealthEndpoints, ServerAuth, BuildInfo
    implementation(project(":KSLServerMcp"))        // KslMcpServer.registerKslTools, KslMcpTools
    implementation(project(":KSLAgentConfig"))      // AgentConfigurator for the client-setup CLI
    implementation(project(":KSLBookSearch"))       // BookStore, BookSearch (mcp-free search library)
    implementation(project(":KSLCodeSearch"))       // CodeStore, CodeSearch (mcp-free search library)
    implementation("io.modelcontextprotocol:kotlin-sdk:0.16.0")
    implementation("io.ktor:ktor-server-cio:3.6.0")
    implementation("io.ktor:ktor-server-core:3.6.0")
    implementation("io.github.oshai:kotlin-logging-jvm:8.0.7")
    implementation("ch.qos.logback:logback-classic:1.6.5") // ServerLogFile attaches the log file in code

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass.set("ksl.server.suite.MainKt")
    // The UIElement flag is a BACKSTOP for the launcher path only; the real fix is
    // configureMacDesktop() in Main.kt, which also covers `java -jar` and IDE runs. Kept here in
    // case a static initializer ever touches AWT before main(). Matches KSLServerTray.
    applicationDefaultJvmArgs = listOf(
        "-Dlogback.configurationFile=logback-ksl-suite-mcp.xml",
        // A server that runs out of memory exits, rather than keeping a process whose listener has died.
        "-XX:+ExitOnOutOfMemoryError",
        "-Dapple.awt.UIElement=true",
        "-Dkotlin-logging.logStartupMessage=false", // kotlin-logging 8 prints a startup message otherwise
    )
}

tasks.test { useJUnitPlatform() }

// The distribution ships the THIN jar (over the shared lib/ + server-lib/), so stamp its manifest too —
// SuiteBuildInfo reads Implementation-Version from THIS jar to report the release version (kslSuiteVersion),
// not KSLServiceCore's engine version. The shadowJar below keeps its own stamp for a standalone/dev run.
tasks.jar {
    manifest { attributes["Implementation-Version"] = project.version.toString() }
}

// A self-contained runnable server jar (the aggregator holds all three surfaces + KSLCore, so it is
// NOT a thin jar). mergeServiceFiles keeps ktor + the MCP SDK's ServiceLoader registrations working.
tasks.shadowJar {
    archiveBaseName.set("ksl-suite-mcp")
    archiveClassifier.set("")
    archiveVersion.set("")
    mergeServiceFiles()
    manifest {
        attributes["Main-Class"] = "ksl.server.suite.MainKt"
        // BuildInfo.version reads this from the package's implementationVersion at runtime.
        attributes["Implementation-Version"] = project.version.toString()
    }
}
