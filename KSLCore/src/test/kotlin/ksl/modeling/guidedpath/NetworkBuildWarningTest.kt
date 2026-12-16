/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2026  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.modeling.guidedpath

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The network's build warnings give a count and the first five names, once per topology; the full
 * lists are at DEBUG. Each test names its networks uniquely, since the once-per-topology memory lasts
 * the JVM.
 */
class NetworkBuildWarningTest {

    private fun capture(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(GuidedPathNetwork::class.java) as Logger
        val level = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
            logger.level = level
        }
        return appender.list.toList()
    }

    /** A chain of [n] two-way links, I0 to In. */
    private fun chain(name: String, n: Int): GuidedPathNetwork {
        val b = GuidedPathNetwork.builder(name)
        for (i in 0 until n) {
            b.link("L$i", "I$i", "I${i + 1}", length = 10.0, zoneLength = 10.0, type = LinkType.BIDIRECTIONAL)
        }
        return b.build()
    }

    @Test
    fun manyTwoWayLinksGiveOneShortWarningAndTheFullListAtDebug() {
        val events = capture { chain("Chain99", 99) }
        val warnings = events.filter { it.level == Level.WARN }.map { it.formattedMessage }
        assertEquals(1, warnings.size, warnings.toString())
        val warning = warnings.single()
        assertTrue(warning.length < 400, warning)
        assertTrue("99 bidirectional" in warning && "L0, L1, L2, L3, L4" in warning && "L5" !in warning, warning)
        val full = events.filter { it.level == Level.DEBUG }.map { it.formattedMessage }
            .single { "bidirectional links:" in it }
        assertTrue((0 until 99).all { "L$it" in full })
    }

    @Test
    fun theSameTopologyBuiltAgainDoesNotWarnAgain() {
        capture { chain("Again", 3) }
        val second = capture { chain("Again", 3) }
        assertTrue(second.none { it.level == Level.WARN }, second.map { it.formattedMessage }.toString())
        assertTrue(second.any { it.level == Level.DEBUG && "3 bidirectional" in it.formattedMessage })
    }

    @Test
    fun unreachablePairsAreListedInFullAtDebug() {
        // a one-way chain of 12 intersections: no way back, so 66 ordered pairs have no path
        val events = capture {
            val b = GuidedPathNetwork.builder("OneWay12")
            for (i in 0 until 11) b.link("L$i", "I$i", "I${i + 1}", length = 10.0, zoneLength = 10.0)
            b.build()
        }
        val warning = events.single { it.level == Level.WARN }.formattedMessage
        assertTrue("66 ordered intersection pair(s)" in warning && "and 61 more" in warning, warning)
        val full = events.single { it.level == Level.DEBUG && "pairs with no path" in it.formattedMessage }
        assertEquals(66, full.formattedMessage.substringAfter(": ").split(", ").size)
    }
}
