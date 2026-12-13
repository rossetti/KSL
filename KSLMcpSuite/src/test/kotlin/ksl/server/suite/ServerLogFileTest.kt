package ksl.server.suite

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import io.github.oshai.kotlinlogging.KotlinLogging
import org.slf4j.LoggerFactory
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The suite's log reaches a file, so a failure on a server whose console nobody keeps can be diagnosed. */
class ServerLogFileTest {

    @Test
    fun theServersLogReachesItsFile() {
        val dir = Files.createTempDirectory("suite-log")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val file = assertNotNull(ServerLogFile.attach(dir, "ksl-suite-mcp.log"))
        try {
            KotlinLogging.logger("ksl.server.suite.Probe").warn { "a line the file must keep" }
            assertTrue(Files.readString(file).contains("a line the file must keep"))
        } finally {
            detach(previous)
        }
    }

    @Test
    fun aConsoleThatIsAFileGetsWarningsOnly() {
        val dir = Files.createTempDirectory("suite-log-quiet")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        ServerLogFile.attach(dir, "ksl-suite-mcp.log", quietConsole = true)
        try {
            val consoles = root().iteratorForAppenders().asSequence()
                .filterIsInstance<ch.qos.logback.core.ConsoleAppender<ch.qos.logback.classic.spi.ILoggingEvent>>().toList()
            assertTrue(consoles.isNotEmpty(), "the test logging has a console")
            assertTrue(consoles.all { c -> c.copyOfAttachedFiltersList.any { it is ch.qos.logback.classic.filter.ThresholdFilter } })
        } finally {
            root().iteratorForAppenders().asSequence()
                .filterIsInstance<ch.qos.logback.core.ConsoleAppender<ch.qos.logback.classic.spi.ILoggingEvent>>()
                .forEach { it.clearAllFilters() }
            detach(previous)
        }
    }

    private fun root(): Logger =
        (LoggerFactory.getILoggerFactory() as LoggerContext).getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger

    private fun detach(previous: Thread.UncaughtExceptionHandler?) {
        run {
            val root = root()
            root.getAppender("FILE")?.let { it.stop(); root.detachAppender(it) }
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }
}
