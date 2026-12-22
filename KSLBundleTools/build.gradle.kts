plugins {
    kotlin("jvm") version "2.4.21"
    application
    id("com.gradleup.shadow") version "9.6.1"
}

group = "io.github.rossetti"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

dependencies {
    // kslpkg only loads bundle JARs, instantiates the declared model, and
    // serialises its ModelDescriptor.  KSLCore's runtime tree pulls in DB
    // drivers, lets-plot, etc. that the CLI never exercises;
    // excluding them shrinks the fat JAR from ~154 MB to a fraction of that.
    // Exclusions are kept explicit (rather than using shadow's minimize{},
    // which can break reflection paths used by @KSLControl scanning and by
    // kotlinx-serialization's reflective serializer lookup). The root build's
    // verifyExclusions fails when one of them no longer matches anything.
    implementation(project(":KSLCore")) {
        // Database drivers and pooling: kslpkg never opens a database connection
        exclude(group = "org.xerial")
        exclude(group = "org.postgresql")
        exclude(group = "org.apache.derby")
        exclude(group = "com.h2database")
        exclude(group = "com.zaxxer")

        // Plotting: no graphical output from kslpkg
        exclude(group = "org.jetbrains.lets-plot")
    }
    // ksl.app.* (bundle loading + ModelDescriptor) was extracted from KSLCore into
    // KSLApp. KSLApp api-depends on KSLCore, so the SAME exclusions must be repeated
    // here or the slim fat JAR would regain DB drivers / lets-plot / etc. via this path.
    implementation(project(":KSLApp")) {
        exclude(group = "org.xerial")
        exclude(group = "org.postgresql")
        exclude(group = "org.apache.derby")
        exclude(group = "com.h2database")
        exclude(group = "com.zaxxer")
        exclude(group = "org.jetbrains.lets-plot")
    }
    implementation("io.github.oshai:kotlin-logging-jvm:8.0.7")
    runtimeOnly("ch.qos.logback:logback-classic:1.6.5")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
}

application {
    mainClass.set("ksl.bundle.tools.MainKt")
    // kotlin-logging 8 prints a startup message on standard output unless this is false; the suite's
    // launcher passes these arguments on (the root build's verifyStartupMessageOff checks it).
    applicationDefaultJvmArgs = listOf("-Dkotlin-logging.logStartupMessage=false")
    applicationName = "kslpkg"   // launcher script name -> bin/kslpkg
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}
