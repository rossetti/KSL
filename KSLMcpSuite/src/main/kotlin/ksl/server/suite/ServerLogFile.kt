/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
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


package ksl.server.suite

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.filter.ThresholdFilter
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.ConsoleAppender
import ch.qos.logback.core.rolling.FixedWindowRollingPolicy
import ch.qos.logback.core.rolling.RollingFileAppender
import ch.qos.logback.core.rolling.SizeBasedTriggeringPolicy
import ch.qos.logback.core.util.FileSize
import io.github.oshai.kotlinlogging.KotlinLogging
import org.slf4j.LoggerFactory
import java.nio.file.Path

/**
 * The suite's log file. A suite's standard error is not kept when it is started some other way than by the
 * Server Manager, and is kept only in part when it is, so without a file of its own a failure can leave no
 * trace. [attach] adds a size-capped file beside that output, and records any exception that ends a thread,
 * which would otherwise vanish with it.
 */
object ServerLogFile {

    private val logger = KotlinLogging.logger {}

    /** The largest a log file grows before it is rolled, and how many rolled files are kept. */
    private const val MAX_FILE_SIZE = "10MB"
    private const val KEPT_FILES = 3

    /**
     * Attaches the log file [fileName] in [dir] to the root logger and returns its path, or null when logging
     * is not backed by logback (a test or an embedding that configured its own).
     */
    fun attach(dir: Path, fileName: String, quietConsole: Boolean = false): Path? {
        val context = LoggerFactory.getILoggerFactory() as? LoggerContext ?: return null
        val file = dir.resolve(fileName)
        val appender = RollingFileAppender<ILoggingEvent>().apply {
            this.context = context
            name = "FILE"
            this.file = file.toString()
        }
        val rolling = FixedWindowRollingPolicy().apply {
            this.context = context
            setParent(appender)
            fileNamePattern = dir.resolve("$fileName.%i").toString()
            minIndex = 1
            maxIndex = KEPT_FILES
            start()
        }
        val trigger = SizeBasedTriggeringPolicy<ILoggingEvent>().apply {
            this.context = context
            maxFileSize = FileSize.valueOf(MAX_FILE_SIZE)
            start()
        }
        val encoder = PatternLayoutEncoder().apply {
            this.context = context
            pattern = "%d{yyyy-MM-dd HH:mm:ss.SSS} [%thread] %-5level %logger{36} - %msg%n"
            start()
        }
        appender.rollingPolicy = rolling
        appender.triggeringPolicy = trigger
        appender.encoder = encoder
        appender.start()
        val root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        if (quietConsole) {
            // The console is itself a file (the Server Manager keeps it): warnings and errors only, so it does
            // not grow without bound beside a log that already has everything.
            root.iteratorForAppenders().asSequence().filterIsInstance<ConsoleAppender<ILoggingEvent>>().forEach { console ->
                console.addFilter(ThresholdFilter().apply { setLevel("WARN"); start() })
            }
        }
        root.addAppender(appender)

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { logger.error(error) { "Uncaught exception on thread '${thread.name}'" } }
            previous?.uncaughtException(thread, error)
        }
        return file
    }
}
