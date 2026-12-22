plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
}

group = "io.github.rossetti"
// Phase 9 server-stack version (single source: root gradle.properties).
version = (findProperty("kslServerVersion") as String?) ?: "1.0.0"

repositories {
    mavenCentral()
}

// Headless server. KSLCore brings no lets-plot display frontend (the Batik one, whose static initializer probes
// for a display and throws without one), so report rendering, HTML and SVG and the PNG, JPEG and TIF export through
// lets-plot's AWT platform module, works with no display. KSLMcpSuite's HeadlessClassPathTest, whose class path
// includes this module's, asserts the frontend stays off the class path. Showing a plot in a window is the one thing
// that needs a display, and a server never does it.

dependencies {
    // The MCP transport over the headless service core. Ktor and the MCP SDK
    // are isolated here; they never reach KSLServiceCore or KSLCore.
    implementation(project(":KSLServiceCore"))
    implementation("io.modelcontextprotocol:kotlin-sdk:0.16.0")
    // Embedded HTTP engine for the Streamable HTTP (SSE) MCP transport.
    implementation("io.ktor:ktor-server-cio:3.6.0")
    implementation("io.github.oshai:kotlin-logging-jvm:8.0.7")
    runtimeOnly("ch.qos.logback:logback-classic:1.6.5")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    // Client engine for the HTTP transport integration test (the SSE client
    // plugin ships in ktor-client-core, pulled transitively by the MCP SDK).
    testImplementation("io.ktor:ktor-client-cio:3.6.0")
    // MM1 / LKInventory / SimOpt manifest-bundle fixtures (KSLTestModels'
    // ManifestBundleFixtures + named builders) for bundles loaded via
    // BundleRegistry.fromDirectories(...) in tests.
    testImplementation(project(":KSLTestModels"))
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}

// Stamp the version into the jar manifest (A7), matching KSLServiceCore so all
// server artifacts carry the same Implementation-Version.
tasks.jar {
    manifest {
        attributes(
            "Implementation-Title" to project.name,
            "Implementation-Version" to project.version,
        )
    }
}

// Inspection helper: copies the resolved runtime jars so their APIs can be
// confirmed with javap before coding against them.
tasks.register<Copy>("dumpDeps") {
    from(configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("deps"))
}

// KSLServerMcp is a LIBRARY (the suite's sim-capability): KslMcpServer.registerKslTools + KslMcpTools.
// Phase I removed its standalone scaffolding (Main / MainHttp / Launcher / KslMcpHttpServer / AgentSetup /
// SetupGui) and the application/shadow plugins; the suite (KSLMcpSuite) provides the transport + logback.

// The animation polishing playbook is served to agents (the polish_an_animation prompt and the
// get_animation_playbook tool). Its one source is the guide in docs/animations, copied in at build time.
tasks.processResources {
    from(rootProject.file("docs/animations/polishing-playbook.md")) { into("ksl/server/mcp") }
}
