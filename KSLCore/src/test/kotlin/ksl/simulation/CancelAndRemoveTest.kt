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

package ksl.simulation

import ksl.calendar.CalendarIfc
import ksl.calendar.LinkedListEventCalendar
import ksl.calendar.PriorityQueueEventCalendar
import ksl.calendar.SkewHeapEventCalendar
import ksl.calendar.TreeSetEventCalendar
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 *  `KSLEvent.cancelAndRemove()`: the event never executes, and a calendar that can remove it does, so it
 *  no longer counts in the calendar's size.
 */
class CancelAndRemoveTest {

    /** At 1, schedules 50 events far ahead and cancels and removes 49 of them; records what runs. */
    private class Canceller(parent: ModelElement, private val calendar: CalendarIfc) : ModelElement(parent, "Canceller") {
        val ran = mutableListOf<String>()
        var sizeBefore = -1
        var sizeAfter = -1
        val removed = mutableListOf<Boolean>()

        override fun initialize() {
            ran.clear()
            removed.clear()
            schedule(EventActionIfc<Nothing> {
                val events = (1..50).map { i -> schedule(EventActionIfc<String> { e -> ran.add(e.message!!) }, 100.0 + i, "e$i") }
                sizeBefore = calendar.size()
                for (e in events.dropLast(1)) removed.add(e.cancelAndRemove())
                sizeAfter = calendar.size()
            }, 1.0)
        }
    }

    private fun run(calendar: CalendarIfc): Canceller {
        val m = Model("CancelAndRemove${System.nanoTime()}", autoCSVReports = false, eventCalendar = calendar)
        val c = Canceller(m, calendar)
        m.numberOfReplications = 1
        m.lengthOfReplication = 500.0
        m.simulate()
        return c
    }

    @Test
    fun theRemovingCalendarsShrinkAndNoRemovedEventRuns() {
        for (calendar in listOf(PriorityQueueEventCalendar(), TreeSetEventCalendar(), LinkedListEventCalendar())) {
            val c = run(calendar)
            val label = calendar::class.simpleName
            assertEquals(49, c.sizeBefore - c.sizeAfter, "$label removed")
            assertTrue(c.removed.all { it }, "$label reported a removal")
            assertEquals(listOf("e50"), c.ran, label)
        }
    }

    @Test
    fun theSkewHeapKeepsTheEventsButNoneRuns() {
        val c = run(SkewHeapEventCalendar())
        assertEquals(0, c.sizeBefore - c.sizeAfter)
        assertTrue(c.removed.none { it })
        assertEquals(listOf("e50"), c.ran)
    }

    /** Misuse of a removed or unscheduled event, recorded as the exceptions it raises. */
    private class Misuse(parent: ModelElement) : ModelElement(parent, "Misuse") {
        val outcomes = mutableListOf<String>()

        override fun initialize() {
            outcomes.clear()
            schedule(EventActionIfc<Nothing> {
                val e = schedule(EventActionIfc<Nothing> { outcomes.add("ran") }, 5.0)
                assertTrue(e.cancelAndRemove())
                assertFalse(e.isScheduled)
                outcomes.add(runCatching { e.cancelAndRemove() }.exceptionOrNull()?.javaClass?.simpleName ?: "none")
                outcomes.add(runCatching { e.cancel = false }.exceptionOrNull()?.javaClass?.simpleName ?: "none")
            }, 1.0)
        }
    }

    @Test
    fun aRemovedEventCannotBeRemovedOrRestoredAgain() {
        val m = Model("Misuse${System.nanoTime()}", autoCSVReports = false)
        val mi = Misuse(m)
        m.numberOfReplications = 1
        m.lengthOfReplication = 20.0
        m.simulate()
        assertEquals(listOf("IllegalArgumentException", "IllegalArgumentException"), mi.outcomes)
    }

    @Test
    fun anExecutedEventCannotBeCancelledAndRemoved() {
        val m = Model("Executed${System.nanoTime()}", autoCSVReports = false)
        lateinit var first: KSLEvent<Nothing>
        val outcomes = mutableListOf<String>()
        object : ModelElement(m, "Late") {
            override fun initialize() {
                first = schedule(EventActionIfc<Nothing> { }, 1.0)
                schedule(EventActionIfc<Nothing> {
                    outcomes.add(runCatching { first.cancelAndRemove() }.exceptionOrNull()?.javaClass?.simpleName ?: "none")
                }, 2.0)
            }
        }
        m.numberOfReplications = 1
        m.lengthOfReplication = 5.0
        m.simulate()
        assertEquals(listOf("IllegalArgumentException"), outcomes)
        assertThrows<IllegalArgumentException> { first.cancelAndRemove() }
    }

    /** A condition becomes true at 1, where an event due at the same time is cancelled and removed. */
    private class ConditionBesideARemoval(parent: ModelElement) : ModelElement(parent, "Condition") {
        private var flag = false
        var firedAt = Double.NaN

        private val conditional = object : ConditionalAction() {
            override fun testCondition() = flag && firedAt.isNaN()
            override fun action() {
                firedAt = time
            }
        }

        override fun registerConditionalActions() {
            executive.register(conditional)
        }

        override fun initialize() {
            flag = false
            firedAt = Double.NaN
            schedule(EventActionIfc<Nothing> {
                flag = true
                schedule(EventActionIfc<Nothing> { }, 0.0).cancelAndRemove()
            }, 1.0)
            schedule(EventActionIfc<Nothing> { }, 5.0)
        }
    }

    @Test
    fun aRemovedEventDueAtTheSameTimeDoesNotDelayACondition() {
        for (calendar in listOf(PriorityQueueEventCalendar(), SkewHeapEventCalendar())) {
            val m = Model("Condition${System.nanoTime()}", autoCSVReports = false, eventCalendar = calendar)
            val c = ConditionBesideARemoval(m)
            m.numberOfReplications = 1
            m.lengthOfReplication = 10.0
            m.simulate()
            assertEquals(1.0, c.firedAt, calendar::class.simpleName)
        }
    }
}
