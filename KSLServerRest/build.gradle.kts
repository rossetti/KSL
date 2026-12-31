plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    application
}

group = "io.github.rossetti"
// Server-stack version (single source: root gradle.properties).
version = (findProperty("kslServerVersion") as String?) ?: "1.0.0"

repositories {
    mavenCentral()
}

// Headless server. KSLCore brings no lets-plot display frontend (the Batik one, whose static initializer probes
// for a display and throws without one), so report rendering, HTML and SVG and the PNG, JPEG and TIF export through
// lets-plot's AWT platform module, works with no display. HeadlessReportRenderingTest asserts the frontend stays off
// the class path. Showing a plot in a window is the one thing that needs a display, and a server never does it.

dependencies {
    // The REST/SSE transport over the headless service core. Ktor is isolated
    // here; it never reaches KSLServiceCore or KSLCore.
    implementation(project(":KSLServiceCore"))
    implementation("io.ktor:ktor-server-core:3.6.0")
    implementation("io.ktor:ktor-server-cio:3.6.0")
    implementation("io.ktor:ktor-server-sse:3.6.0")
    implementation("io.ktor:ktor-server-content-negotiation:3.6.0")
    implementation("io.ktor:ktor-serialization-kotlinx-json:3.6.0")
    implementation("io.github.oshai:kotlin-logging-jvm:8.0.7")
    runtimeOnly("ch.qos.logback:logback-classic:1.6.5")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testImplementation("io.ktor:ktor-server-test-host:3.6.0")
    testImplementation("io.ktor:ktor-client-content-negotiation:3.6.0")
    // MM1 manifest-bundle fixture (KSLTestModels' ManifestBundleFixtures) for
    // bundles loaded via BundleRegistry.fromDirectories(...) in tests.
    testImplementation(project(":KSLTestModels"))
}

application {
    mainClass.set("ksl.server.rest.MainKt")
    // Pin the Logback config explicitly. KSLCore also ships a `logback.xml` on the
    // runtime classpath, so a same-named resource here would make the auto-selected
    // config non-deterministic; the unique `logback-ksl-rest.xml` + this arg make
    // the REST config win regardless of classpath order. Applies to the `run` task
    // and the generated start scripts (the deployed launcher).
    // kotlin-logging 8 prints a startup message on standard output unless this is false.
    applicationDefaultJvmArgs = listOf("-Dlogback.configurationFile=logback-ksl-rest.xml", "-Dkotlin-logging.logStartupMessage=false")
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
    // The server runs headless; so do its tests, whichever renders a plot first.
    systemProperty("java.awt.headless", "true")
}

// Stamp the version into the jar manifest, matching KSLServiceCore so all
// server artifacts carry the same Implementation-Version.
tasks.jar {
    manifest {
        attributes(
            "Implementation-Title" to project.name,
            "Implementation-Version" to project.version,
        )
    }
}
