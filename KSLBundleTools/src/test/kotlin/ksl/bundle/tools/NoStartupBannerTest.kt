package ksl.bundle.tools

import ksl.bundle.tools.support.StubModelBuilder
import ksl.bundle.tools.support.TestBundleBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/**
 *  kslpkg writes its output on standard output, so kotlin-logging's startup message must not appear there. The
 *  check runs kslpkg in a JVM of its own: the test tasks set the property that turns the message off, and the
 *  message prints once per JVM, so a check inside the test JVM could not fail.
 */
class NoStartupBannerTest {

    private fun buildersJar(dir: Path): Path =
        TestBundleBuilder.buildWithoutServicesFile(dir, "builders", listOf(StubModelBuilder::class.java))

    /** Runs kslpkg's main class on [args] in a new JVM with [jvmArgs] and no startup-message setting; returns its standard output. */
    private fun runKslpkg(jvmArgs: List<String>, vararg args: String): String {
        val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString()
        val command = listOf(java) + jvmArgs +
            listOf("-cp", System.getProperty("java.class.path"), "ksl.bundle.tools.MainKt") + args
        val builder = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().remove("KOTLIN_LOGGING_STARTUP_MESSAGE")
        val process = builder.start()
        val out = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(2, TimeUnit.MINUTES), "kslpkg finished")
        assertEquals(0, process.exitValue(), "kslpkg succeeded:\n$out")
        return out
    }

    @Test
    @DisplayName("kslpkg prints no kotlin-logging startup message, and the message appears when asked for")
    fun noStartupMessage(@TempDir dir: Path) {
        // assemble builds each model to write its descriptor, and the models make loggers
        val builders = buildersJar(dir).toString()
        val quiet = runKslpkg(emptyList(), "assemble", builders, "--id", "edu.test.stub", "-o", dir.resolve("quiet.jar").toString())
        assertFalse(MESSAGE in quiet, "no startup message:\n$quiet")
        // asked for, it prints: so the run makes a logger, and kslpkg's own setting is what keeps it quiet
        val loud = runKslpkg(
            listOf("-Dkotlin-logging.logStartupMessage=true"),
            "assemble", builders, "--id", "edu.test.stub", "-o", dir.resolve("loud.jar").toString()
        )
        assertTrue(MESSAGE in loud, "the startup message when asked for:\n$loud")
    }

    private companion object {
        const val MESSAGE = "kotlin-logging: initializing"
    }
}
