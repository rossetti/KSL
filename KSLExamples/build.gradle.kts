/*
 * The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2022  Manuel D. Rossetti, rossetti@uark.edu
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


plugins {
    kotlin("jvm") version "2.4.21"
}

group = "io.github.rossetti"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

// Isolated classpath for running the kslpkg bundle assembler from a task, without
// putting KSLBundleTools on KSLExamples' compile/test classpath (KSLExamples stays a sink).
val kslpkgClasspath by configurations.creating

dependencies {
    implementation(project(":KSLCore"))
    // KSLApp hosts ksl.app.* (bundling/run/session), extracted from KSLCore.
    implementation(project(":KSLApp"))

    // KSLExamples carries a small self-test suite that verifies its own
    // content (e.g. BookExamplesBundle ServiceLoader discovery + model
    // build/run). Nothing depends on KSLExamples, so it remains a sink.
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testImplementation(kotlin("test"))
    // The server's tools, for polishing a shipped example's animation through them alone, as an agent would.
    testImplementation(project(":KSLServerMcp"))
    testImplementation(project(":KSLServiceCore"))
    testImplementation(project(":KSLTestModels"))
    testImplementation("io.modelcontextprotocol:kotlin-sdk:0.16.0")

    add("kslpkgClasspath", project(":KSLBundleTools"))
}

kotlin {
    jvmToolchain(21)
}

// The guide tests (the doc packages, and the guide example-table tests) read docs/guides, which is not
// otherwise an input of any test task: a change to a guide alone left the task up to date, so the tests that
// say its snippets and tables still match the code never ran. Declaring the folder an input makes them run.
tasks.withType<Test>().configureEach {
    inputs.dir(rootProject.file("docs/guides"))
        .withPropertyName("guides")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(rootProject.file("docs/animations/layouts"))
        .withPropertyName("shippedLayouts")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

tasks.test {
    useJUnitPlatform()
    // The opt-in example sweeps (ksl.examples.release.*) gate themselves on this property, and
    // Gradle does not pass -D from its own JVM to the test JVM. Without this forwarding the
    // invocation those tests document -- ./gradlew :KSLExamples:test -Dksl.runExamples=true --
    // silently skips them and Gradle reports "no tests found", which reads like an absent gate
    // rather than an un-cast one.
    System.getProperty("ksl.runExamples")?.let { systemProperty("ksl.runExamples", it) }
    // the pinned-results test writes its pins, instead of checking them, under this property
    System.getProperty("ksl.updatePins")?.let { systemProperty("ksl.updatePins", it) }
    // with -Dksl.checkInvariants=true every model in the tests checks its resources' accounting after each event
    System.getProperty("ksl.checkInvariants")?.let { systemProperty("ksl.checkInvariants", it) }
}

// Produces the slim, distributable "KSL Book Examples" bundle JAR — a manifest
// bundle meant to be dropped into the workspace bundles folder (or loaded via
// Bundles -> Load JAR...).  It is assembled by `kslpkg assemble` from a plain
// builders JAR holding only the two class packages that make up the bundle's
// closure:
//   - the curated book models + builders (package ksl.examples.general.bookbundle), and
//   - the reused two-echelon inventory closure (package ksl.examples.general.models.inventory).
// It deliberately does NOT bundle KSLCore: a bundle JAR is loaded under the host
// app's classloader, which already provides KSLCore.
//
//     ./gradlew :KSLExamples:bookExamplesBundleJar
//     -> KSLExamples/build/libs/book-examples.jar

// Step 1: the plain builders JAR (the input to kslpkg assemble).
tasks.register<Jar>("bookBuildersJar") {
    description = "Plain builders JAR for the book-examples bundle (input to kslpkg assemble)."
    archiveBaseName.set("book-builders")
    archiveVersion.set("")
    dependsOn(tasks.named("classes"))
    from(sourceSets["main"].output) {
        include("ksl/examples/general/bookbundle/**")
        include("ksl/examples/general/models/inventory/**")
    }
}

// Step 2: assemble the builders JAR into a manifest bundle (embeds each model's
// descriptor.json by building it once during assembly), via the kslpkg CLI.
tasks.register<JavaExec>("bookExamplesBundleJar") {
    group = "ksl bundle"
    description = "Assemble the slim KSL Book Examples manifest bundle JAR (kslpkg assemble)."
    dependsOn("bookBuildersJar")
    classpath = kslpkgClasspath
    mainClass.set("ksl.bundle.tools.MainKt")
    args(
        "assemble", layout.buildDirectory.file("libs/book-builders.jar").get().asFile.path,
        "--id", "edu.uark.ksl.book-examples",
        "--name", "KSL Book Examples",
        "--version", "1.0.0",
        // BuildTwoEchelonModel is the shared closure that TwoEchelonInventory delegates to;
        // it is embedded for runtime but must not surface as a 17th (uncurated) model.
        "--exclude", "BuildTwoEchelonModel",
        "--description", "Curated, decision-relevant simulation models from the KSL book " +
            "(chapters 4 through 8), each with an authored catalog of headline inputs and outputs, " +
            "ready to run in the KSL apps.",
        "-o", layout.buildDirectory.file("libs/book-examples.jar").get().asFile.path,
        "--force",
    )
}

// ── Vehicle Examples bundle (the guided-path, AGV and free-path fleet models) ─
// Mirrors the animation pair: a plain builders JAR assembled by `kslpkg assemble` into a manifest
// bundle. Dropped into the user's KSLWork/bundles folder, it makes every bundled vehicle example
// pickable in the apps' Open Model… picker.
//
//     ./gradlew :KSLExamples:vehicleExamplesBundleJar
//     -> KSLExamples/build/libs/vehicle-examples.jar   (drop into KSLWork/bundles)
//
// The models are NOT copied into the bundle package: the includes below reach them where they live,
// so the file a reader runs, the file the transport tutorial quotes, and the file this bundle ships
// are one file. The book bundle keeps its own copies instead, which is two of everything.
tasks.register<Jar>("vehicleBuildersJar") {
    description = "Plain builders JAR for the vehicle-examples bundle (input to kslpkg assemble)."
    archiveBaseName.set("vehicle-builders")
    archiveVersion.set("")
    dependsOn(tasks.named("classes"))
    from(sourceSets["main"].output) {
        include("ksl/examples/general/vehiclebundle/**")          // the builders
        include("ksl/examples/general/guidedpath/**")             // simple AGV shop, disturbances, crossing
        include("ksl/examples/general/agv/**")                    // hospital, warehouse, both paradigms, rules
        include("ksl/examples/general/fleet/**")                  // the free-path yard
        // Named for the CLASS, not the file: an include matching a file name packages nothing.
        include("ksl/examples/book/chapter8/TestAndRepairShopWithGuidedTransporters*")
    }
}

tasks.register<JavaExec>("vehicleExamplesBundleJar") {
    group = "ksl bundle"
    description = "Assemble the KSL Vehicle Examples manifest bundle JAR (kslpkg assemble)."
    dependsOn("vehicleBuildersJar")
    classpath = kslpkgClasspath
    mainClass.set("ksl.bundle.tools.MainKt")
    args(
        "assemble", layout.buildDirectory.file("libs/vehicle-builders.jar").get().asFile.path,
        "--id", "edu.uark.ksl.vehicle-examples",
        "--name", "KSL Vehicle Examples",
        "--version", "1.0.0",
        "--description", "Curated, decision-relevant vehicle models: transporters on a guided path " +
            "where they contend for the space they travel through, an active fleet whose dispatcher " +
            "decides, and the same fleet over a free path where nothing blocks. Each carries an " +
            "authored catalog of headline inputs and outputs. The guided-path subsystem is " +
            "experimental.",
        "-o", layout.buildDirectory.file("libs/vehicle-examples.jar").get().asFile.path,
        "--force",
    )
}

// ── Animation Examples bundle (the worked animation gallery models) ───────────
// Mirrors bookExamplesBundleJar: a plain builders JAR (the ModelBuilderIfc
// wrappers + the example models' class closure) assembled by `kslpkg assemble`
// into a manifest bundle.  Dropped into the user's KSLWork/bundles folder, it
// makes every animation example pickable in the apps' Open Model… picker.
//
//     ./gradlew :KSLExamples:animationExamplesBundleJar
//     -> KSLExamples/build/libs/animation-examples.jar   (drop into KSLWork/bundles)
tasks.register<Jar>("animationBuildersJar") {
    description = "Plain builders JAR for the animation-examples bundle (input to kslpkg assemble)."
    archiveBaseName.set("animation-builders")
    archiveVersion.set("")
    dependsOn(tasks.named("classes"))
    from(sourceSets["main"].output) {
        // One include per model class the builders reach. A builder whose model is missing here ships as a
        // bundle entry that cannot be built, and nothing at compile time says so -- the jar is assembled from
        // paths, not from the call graph. AnimationBundleClosureTest is what catches it.
        include("ksl/examples/general/animationbundle/**")          // the builders, the example objects, the inline
                                                                    // AnnotatedClinic model, and the animation copies
                                                                    // under animationbundle/models
        include("ksl/examples/general/agent/**")                    // agent models (epidemic, crowd, flocking, AGV, drone)
        include("ksl/examples/book/chapter6/DriveThroughPharmacy*")             // Example 01
        // Named for the CLASS, not the file that declares it: Ch7Example2.kt compiles to
        // TandemQueueWithBlocking.class. An include matching the file name packages nothing.
        include("ksl/examples/book/chapter7/TandemQueueWithBlocking*")           // Example 17
        include("ksl/examples/book/chapter8/TandemQueueWithConveyors*")         // Example 08
        include("ksl/examples/book/chapter8/TandemQueueWithUnconstrainedMovement*") // Example 09
        include("ksl/examples/book/chapter8/TestAndRepairShopWithMovableResources*") // Example 13
        include("ksl/examples/book/chapter8/TestAndRepairShopWithConveyor*")    // Example 18
    }
}

// The bundle jar is assembled from path patterns, so a model class that no pattern matches is packaged
// missing and nothing says so until a user opens it. AnimationBundleClosureTest loads every builder out of
// this jar to prove otherwise, which means the jar has to exist when tests run.
tasks.named<Test>("test") {
    // VehicleBundleClosureTest loads every vehicle builder out of this jar, for the same reason:
    // the include list is matched against paths, so a model class nobody added to it ships missing.
    dependsOn("vehicleBuildersJar")
    val vehicleJar = tasks.named<Jar>("vehicleBuildersJar").flatMap { it.archiveFile }
    inputs.file(vehicleJar)
    doFirst { systemProperty("vehicleBundleJar", vehicleJar.get().asFile.absolutePath) }

    dependsOn("animationBuildersJar")
    val jar = tasks.named<Jar>("animationBuildersJar").flatMap { it.archiveFile }
    inputs.file(jar)
    doFirst { systemProperty("animationBundleJar", jar.get().asFile.absolutePath) }

    // ShippedLayoutTest reads the ASSEMBLED bundle's manifest to learn which models ship, then asserts a
    // layout exists for each. That jar is produced by kslpkg, not by a Jar task, so nothing about compiling
    // or testing creates it: without this the test passes only on a machine where some earlier command
    // happened to leave one in build/libs, and fails on a fresh clone or after `clean`. It did exactly that.
    //
    // A dependency rather than an assumeTrue skip, deliberately. The test exists to catch a bundle whose
    // models and shipped layouts have drifted apart, which is a mistake made while editing the bundle — the
    // moment it is most likely to be right is the moment it would silently skip.
    dependsOn("animationExamplesBundleJar")
    inputs.file(layout.buildDirectory.file("libs/animation-examples.jar"))
    // VehicleShippedLayoutTest reads the assembled vehicle bundle's manifest, for the same reason.
    dependsOn("vehicleExamplesBundleJar")
    inputs.file(layout.buildDirectory.file("libs/vehicle-examples.jar"))
}

// Write a starting layout for every vehicle model that has none, keyed <bundleId>/<modelId> beside the
// animation layouts. Existing files are never overwritten: a scaffold is where polishing starts, and the
// polished ones are the committed files. The vehicle bundle's manifest says which models need one.
// Usage: ./gradlew :KSLExamples:scaffoldVehicleLayouts
tasks.register<JavaExec>("scaffoldVehicleLayouts") {
    group = "documentation"
    description = "Write auto-layouts for vehicle models that have no shipped layout (never overwrites)."
    dependsOn("vehicleExamplesBundleJar", "classes")
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("ksl.examples.general.animationbundle.showcase.VehicleLayoutScaffolderKt")
    workingDir = rootDir
    jvmArgs("-Djava.awt.headless=true")
    systemProperty("bundleJar", layout.buildDirectory.file("libs/vehicle-examples.jar").get().asFile.path)
    systemProperty("out", rootDir.resolve("docs/animations/layouts").path)
}

// Convert the polish scripts' output into the .lay.toml layouts that ship with the suite, keyed
// <bundleId>/<modelId> so the animation app can find the one for the model a student has open.
// The bundle manifest is the authority for which models need one, so a model added without a layout
// fails here rather than shipping without.
// Usage: ./gradlew :KSLExamples:publishAnimationLayouts
tasks.register<JavaExec>("publishAnimationLayouts") {
    group = "documentation"
    description = "Publish the polished animation layouts as .lay.toml, keyed by bundle and model id."
    dependsOn("animationExamplesBundleJar", "classes")
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("ksl.examples.general.animationbundle.showcase.LayoutPublisherKt")
    workingDir = rootDir
    systemProperty("bundleJar", layout.buildDirectory.file("libs/animation-examples.jar").get().asFile.path)
    systemProperty("polished", rootDir.resolve("build/showcase/polished").path)
    systemProperty("out", rootDir.resolve("docs/animations/layouts").path)
}

// The same for the vehicle examples bundle, whose layouts come from docs/animations/polish-<model>.py too.
// Usage: ./gradlew :KSLExamples:publishVehicleLayouts
tasks.register<JavaExec>("publishVehicleLayouts") {
    group = "documentation"
    description = "Publish the polished vehicle layouts as .lay.toml, keyed by bundle and model id."
    dependsOn("vehicleExamplesBundleJar", "classes")
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("ksl.examples.general.animationbundle.showcase.LayoutPublisherKt")
    workingDir = rootDir
    systemProperty("bundleJar", layout.buildDirectory.file("libs/vehicle-examples.jar").get().asFile.path)
    systemProperty("polished", rootDir.resolve("build/showcase/polished").path)
    systemProperty("out", rootDir.resolve("docs/animations/layouts").path)
}

// Build the downloadable animation pack: one playable page per bundled model, plus an index. Ships as
// its own release asset, not inside the suite, so the install stays lean and the animations are opt-in.
// Needs the browser player, which lives in the standalone KSLAnimationCore build:
//   ./gradlew -p KSLAnimationCore jsBrowserProductionWebpack
// Traces are captured automatically for any model that has none.
// Usage: ./gradlew :KSLExamples:buildAnimationsPack
tasks.register<JavaExec>("buildAnimationsPack") {
    group = "distribution"
    description = "Build the self-contained animation pages for the ksl-animations release asset."
    // Not publishAnimationLayouts: that regenerates the layouts from the polish scripts' output, which is
    // not in the repository. The pack uses the committed .lay.toml files, so a fresh clone can build it.
    dependsOn("animationExamplesBundleJar", "classes")
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("ksl.examples.general.animationbundle.showcase.AnimationsPackageKt")
    workingDir = rootDir
    jvmArgs("-Xmx2g")
    systemProperty("bundleJar", layout.buildDirectory.file("libs/animation-examples.jar").get().asFile.path)
    systemProperty("traces", rootDir.resolve("build/showcase").path)
    systemProperty("layouts", rootDir.resolve("docs/animations/layouts").path)
    systemProperty("out", rootDir.resolve("build/ksl-animations").path)
}

// Generate the published gallery -- the rossetti/KSL-Animations Pages site. Writes only the generated half
// of that repository (traces, layouts as JSON, per-animation pages, animations.json, the player); the
// landing page, gallery, stylesheet and catalog.toml belong to whoever writes them and are left alone.
// Needs the browser player:  ./gradlew -p KSLAnimationCore jsBrowserProductionWebpack
// Usage: ./gradlew :KSLExamples:buildAnimationSite -Pout=../KSL-Animations
tasks.register<JavaExec>("buildAnimationSite") {
    group = "documentation"
    description = "Generate the KSL-Animations GitHub Pages site into an existing checkout."
    dependsOn("animationExamplesBundleJar", "classes")
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("ksl.examples.general.animationbundle.showcase.AnimationSiteKt")
    workingDir = rootDir
    jvmArgs("-Xmx2g", "-Djava.awt.headless=true")
    systemProperty("bundleJar", layout.buildDirectory.file("libs/animation-examples.jar").get().asFile.path)
    systemProperty("traces", rootDir.resolve("build/showcase").path)
    systemProperty("layouts", rootDir.resolve("docs/animations/layouts").path)
    systemProperty(
        "player",
        rootDir.resolve("KSLAnimationCore/build/kotlin-webpack/js/productionExecutable/ksl-animation.js").path
    )
    // No default: the task writes into a checkout of another repository, so it must be told which one.
    doFirst {
        val out = project.findProperty("out")?.toString()
            ?: throw GradleException("-Pout=<path to the KSL-Animations checkout> is required")
        systemProperty("out", rootDir.resolve(out).normalize().path)
        systemProperty("catalog", rootDir.resolve(out).resolve("catalog.toml").normalize().path)
    }
}

tasks.register<JavaExec>("animationExamplesBundleJar") {
    group = "ksl bundle"
    description = "Assemble the KSL Animation Examples manifest bundle JAR (kslpkg assemble)."
    dependsOn("animationBuildersJar")
    classpath = kslpkgClasspath
    mainClass.set("ksl.bundle.tools.MainKt")
    args(
        "assemble", layout.buildDirectory.file("libs/animation-builders.jar").get().asFile.path,
        "--id", "edu.uark.ksl.animation-examples",
        "--name", "KSL Animation Examples",
        "--version", "1.0.0",
        "--description", "The worked KSL animation examples (process view, stations, conveyors, " +
            "movable/transport resources, and agent-based grid/continuous/network models), each ready " +
            "to capture and replay in the KSL animation app.",
        "-o", layout.buildDirectory.file("libs/animation-examples.jar").get().asFile.path,
        "--force",
    )
}

// Showcase tooling: capture a trace plus the auto-layout generated from it, as the starting point for
// polishing an animation for the README and the animation guide. It lives here because this is the module
// that has both the example models and KSLApp's auto-layout generator; the desktop app deliberately does
// not depend on the examples.
//
// The trace and the layout are separate files bound by element name, so the trace is captured once and the
// layout is then edited freely -- no recompile, no re-run. That is what makes polishing affordable.
// Re-running never overwrites a layout once polishing has begun.
//
// Usage: ./gradlew :KSLExamples:showcaseCapture -PmodelName=Example13MovableResources -Pout=build/showcase
//        ./gradlew :KSLExamples:showcaseCapture -PmodelName=shipped   # every model with a shipped layout
tasks.register<JavaExec>("showcaseCapture") {
    group = "documentation"
    description = "Capture a showcase trace + its auto-layout starting point."
    dependsOn("classes")
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("ksl.examples.general.animationbundle.showcase.ShowcaseCaptureKt")
    jvmArgs("-Xmx4g", "-Djava.awt.headless=true")
    workingDir = rootDir
    // NOTE: not -Pmodel. Gradle's Project already has a `model`, so hasProperty("model") is always true
    // and the value that arrives is the Project itself -- the same trap as -Playout (see renderFrames).
    listOf("modelName", "out").forEach { p ->
        if (project.hasProperty(p)) systemProperty(p, project.property(p)!!)
    }
}

// Runs the guided-path throughput benchmark (docs/guides/ksl-guidedpath.md, performance section).
// It measures wall-clock time, so it is a task rather than a test: its answer depends on the
// machine and has no business failing a build on somebody else's.
tasks.register<JavaExec>("guidedPathBenchmark") {
    group = "verification"
    description = "Run the guided path throughput benchmark and print the reference figures."
    mainClass.set("ksl.examples.general.guidedpath.GuidedPathThroughputBenchmarkKt")
    classpath = sourceSets["main"].runtimeClasspath
}

// The same benchmark for the active paradigm, which also re-runs the passive one and prints the
// two side by side. A task rather than a test, for the same reason.
tasks.register<JavaExec>("agvBenchmark") {
    group = "verification"
    description = "Run the AGV throughput benchmark, active against passive, on one layout."
    mainClass.set("ksl.examples.general.agv.AgvThroughputBenchmarkKt")
    classpath = sourceSets["main"].runtimeClasspath
}

// Runs the simple AGV example of the guided-path guide, twice: as the source text designs it, and
// with the idle carts left where they stop so the failure mode is visible side by side.
tasks.register<JavaExec>("simpleAgvExample") {
    group = "application"
    description = "Run the simple AGV guided-path example."
    mainClass.set("ksl.examples.general.guidedpath.SimpleAGVExampleKt")
    classpath = sourceSets["main"].runtimeClasspath
}

// The examples of the waits tutorial (docs/guides/ksl-waits-tutorial.md), one task per case.
listOf(
    "impatientCallers" to "ImpatientCallersKt",
    "walkInClinicTwoWays" to "WalkInHealthClinicViaTimedSeizeKt",
    "firstFreeOfTwo" to "FirstFreeOfTwoKt",
    "shuttleStop" to "ShuttleStopKt",
    "kittingWithExpediting" to "KittingWithExpeditingKt",
    "hospitalBeds" to "HospitalBedsKt",
    "twoColourBin" to "TwoColourBinKt",
    "timedAuction" to "TimedAuctionKt",
).forEach { (taskName, mainName) ->
    tasks.register<JavaExec>(taskName) {
        group = "examples"
        description = "Runs the waits tutorial's $taskName example."
        mainClass.set("ksl.examples.general.processview.waits.$mainName")
        classpath = sourceSets["main"].runtimeClasspath
    }
}

// The examples of the resources tutorial (docs/guides/ksl-resources-tutorial.md), one task per case.
listOf(
    "clinicBreaks" to "ClinicBreaksKt",
    "machineBreakdowns" to "MachineBreakdownsKt",
    "rushOrders" to "RushOrdersKt",
    "rerouting" to "ReroutingKt",
    "behaviorState" to "BehaviorStateKt",
    "emergencyDoctors" to "EmergencyDoctorsKt",
    "shiftsAndBreakdowns" to "ShiftsAndBreakdownsKt",
).forEach { (taskName, mainName) ->
    tasks.register<JavaExec>(taskName) {
        group = "examples"
        description = "Runs the resources tutorial's $taskName example."
        mainClass.set("ksl.examples.general.processview.resources.$mainName")
        classpath = sourceSets["main"].runtimeClasspath
    }
}

// The examples of the queueing guide (docs/guides/ksl-queueing.md), one task per example.
listOf(
    "queueingCalculator" to "QueueingCalculatorExampleKt",
    "loadScreen" to "LoadScreenExampleKt",
    "verifyMMc" to "VerifyMMcExampleKt",
    "ggcApproximationDemo" to "GGcApproximationDemoKt",
).forEach { (taskName, mainName) ->
    tasks.register<JavaExec>(taskName) {
        group = "examples"
        description = "Runs the queueing guide's $taskName example."
        mainClass.set("ksl.examples.general.utilities.queueing.$mainName")
        classpath = sourceSets["main"].runtimeClasspath
    }
}

tasks.register<JavaExec>("freePathFleetExample") {
    group = "examples"
    description = "Runs the free-path fleet example"
    mainClass.set("ksl.examples.general.fleet.FreePathFleetExampleKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("twoLaneWarehouseExample") {
    group = "examples"
    description = "Run the two-lane warehouse grid study: fleet sizing, and what the second lane bought."
    mainClass.set("ksl.examples.general.agv.TwoLaneWarehouseExampleKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("twoParadigmsExample") {
    group = "examples"
    description = "Run the same shop both ways: a passive pool and an active dispatcher."
    mainClass.set("ksl.examples.general.agv.TwoParadigmsExampleKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("dispatchingRuleComparison") {
    group = "examples"
    description = "Run six dispatching rules on common random numbers."
    mainClass.set("ksl.examples.general.agv.DispatchingRuleComparisonKt")
    classpath = sourceSets["main"].runtimeClasspath
}

// Both ways of taking guide-path space without being a vehicle, on one layout: spills as
// processes, a maintenance window as scheduled events, against the same shop undisturbed.
tasks.register<JavaExec>("guidePathDisturbancesExample") {
    group = "examples"
    description = "Run the guide-path disturbance study: spills and a maintenance window."
    mainClass.set("ksl.examples.general.guidedpath.GuidePathDisturbancesExampleKt")
    classpath = sourceSets["main"].runtimeClasspath
}

// One condition -- the space asked for is already promised -- and three reasonable answers to it,
// as three hand-checkable timelines. The example the try verbs exist for.
tasks.register<JavaExec>("zoneClosurePolicyExample") {
    group = "examples"
    description = "Three answers to an overlapping guide-path closure, as timelines."
    mainClass.set("ksl.examples.general.guidedpath.ZoneClosurePolicyExampleKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("crossingArbiterExample") {
    group = "examples"
    description = "One pedestrian crossing, four admission disciplines, and two broken models."
    mainClass.set("ksl.examples.general.guidedpath.CrossingArbiterExampleKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("retaskingExample") {
    group = "examples"
    description = "Run the re-tasking in flight example."
    mainClass.set("ksl.examples.general.agv.RetaskingInFlightExampleKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("multiFloorHospitalExample") {
    group = "examples"
    description = "Run the two-floor hospital study: lifts as one-zone links."
    mainClass.set("ksl.examples.general.agv.MultiFloorHospitalExampleKt")
    classpath = sourceSets["main"].runtimeClasspath
}
