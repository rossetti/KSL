plugins {
    kotlin("jvm") version "2.4.21"
    application
}

group = "io.github.rossetti"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

dependencies {
    implementation(project(":KSLCore"))
    implementation(project(":KSLApp"))
    // KSLAppSwingCommon supplies the shared widgets the Scenario app
    // reuses verbatim: ConfigurationEditorState + the per-scenario
    // editor panels, ConsoleLogPanel + drawer, workspace status bar,
    // notifications, validation banner, etc.
    implementation(project(":KSLAppSwingCommon"))
    // Test fixtures (example models + dogfood bundles) live in KSLTestModels.
    // TEST-ONLY: the released app ships no baked-in bundles (it discovers them
    // from ~/.ksl/bundles/); the tests load the bundles off the test classpath.
    // Keeping it out of `implementation` keeps the fixtures out of the distribution.
    testImplementation(project(":KSLTestModels"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.11.0")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
}

application {
    mainClass.set("ksl.app.swing.scenario.MainKt")
    // kotlin-logging 8 prints a startup message on standard output unless this is false; the suite's
    // launcher passes these arguments on (the root build's verifyStartupMessageOff checks it).
    applicationDefaultJvmArgs = listOf("-Dkotlin-logging.logStartupMessage=false")
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}
