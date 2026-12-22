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

package ksl.utilities.io.dbutil

import org.jetbrains.kotlinx.dataframe.AnyFrame
import org.jetbrains.kotlinx.dataframe.api.getColumn
import org.jetbrains.kotlinx.dataframe.api.toList
import org.junit.jupiter.api.Assertions.assertEquals
import kotlin.test.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.sql.Types
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.time.ZoneOffset
import java.util.TimeZone
import kotlin.reflect.KClass

/**
 *  A frame read from a database declares its date and time columns as `java.time` types holding the values
 *  stored: a date, time or timestamp column as a local date, time or date-time with its wall-clock value
 *  whatever the JVM's default zone (outside that zone's daylight-saving gaps), and a column with a time zone
 *  as an offset value holding the same instant, at UTC when the driver gives a `java.sql` value.
 */
class DatabaseTimeColumnsTest {

    private val zones = listOf("America/Chicago", "Asia/Tokyo")

    /** Runs [block] with the JVM's default time zone set to [zoneId], restoring the zone afterward. */
    private fun <T> inZone(zoneId: String, block: () -> T): T {
        val saved = TimeZone.getDefault()
        // H2 caches the default zone when it first needs it, so it is told each time the zone changes
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
            org.h2.util.DateTimeUtils.resetCalendar()
            return block()
        } finally {
            TimeZone.setDefault(saved)
            org.h2.util.DateTimeUtils.resetCalendar()
        }
    }

    private fun readH2Table(): AnyFrame {
        val dir = Files.createTempDirectory("ksl_time_columns")
        try {
            val db = H2Db.createDatabase("times", dir)
            assertTrue(db.executeCommand(
                "CREATE TABLE T (ID INTEGER, CTS TIMESTAMP, CDT DATE, CTM TIME, " +
                        "CTSZ TIMESTAMP WITH TIME ZONE, CTMZ TIME(3) WITH TIME ZONE)"
            ))
            assertTrue(db.executeCommand(
                "INSERT INTO T VALUES (1, TIMESTAMP '2026-10-14 12:34:56.789', DATE '2026-10-14', TIME '12:34:56', " +
                        "TIMESTAMP WITH TIME ZONE '2026-10-14 12:34:56.789-05:00', TIME WITH TIME ZONE '12:34:56.789-05:00')"
            ))
            assertTrue(db.executeCommand("INSERT INTO T VALUES (2, NULL, NULL, NULL, NULL, NULL)"))
            val rs = assertNotNull(db.fetchOpenResultSet("SELECT * FROM T ORDER BY ID"))
            val frame = rs.use { DatabaseIfc.toDataFrame(it) }
            db.close()
            return frame
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun assertColumn(frame: AnyFrame, name: String, type: KClass<*>, first: Any) {
        val column = frame.getColumn(name)
        assertEquals(type, column.type().classifier, "$name is declared ${column.type()}")
        assertTrue(column.type().isMarkedNullable, "$name is nullable")
        val values = column.toList()
        assertEquals(first, values[0], "$name holds the stored value")
        assertNull(values[1], "$name keeps a NULL as null")
    }

    @Test
    @DisplayName("H2's date, time and timestamp columns read as local java.time values under any default zone")
    fun h2ColumnsAreLocalValues() {
        for (zone in zones) {
            val frame = inZone(zone) { readH2Table() }
            assertColumn(frame, "CDT", LocalDate::class, LocalDate.of(2026, 10, 14))
            assertColumn(frame, "CTM", LocalTime::class, LocalTime.of(12, 34, 56))
            assertColumn(frame, "CTS", LocalDateTime::class, LocalDateTime.of(2026, 10, 14, 12, 34, 56, 789_000_000))
        }
    }

    @Test
    @DisplayName("H2's columns with a time zone read as offset values holding the stored instant under any default zone")
    fun h2ZonedColumnsHoldTheInstant() {
        for (zone in zones) {
            val frame = inZone(zone) { readH2Table() }
            val timestamp = frame.getColumn("CTSZ")
            assertEquals(OffsetDateTime::class, timestamp.type().classifier, "under $zone")
            assertEquals(instant, (timestamp[0] as OffsetDateTime).toInstant(), "under $zone")
            assertNull(timestamp[1])
            val time = frame.getColumn("CTMZ")
            assertEquals(OffsetTime::class, time.type().classifier, "under $zone")
            assertEquals(
                OffsetTime.ofInstant(instant, ZoneOffset.UTC),
                (time[0] as OffsetTime).withOffsetSameInstant(ZoneOffset.UTC),
                "under $zone"
            )
            assertNull(time[1])
        }
    }

    @Test
    @DisplayName("A SQLite date stored as text keeps its strings in an untyped column")
    fun sqliteTextDatesKeepTheirStrings() {
        val dir = Files.createTempDirectory("ksl_time_columns_sqlite")
        try {
            val db = SQLiteDb.createDatabase("times", dir)
            assertTrue(db.executeCommand("CREATE TABLE T (ID INTEGER, CDT DATE)"))
            assertTrue(db.executeCommand("INSERT INTO T VALUES (1, '2026-10-14')"))
            val rs = assertNotNull(db.fetchOpenResultSet("SELECT * FROM T"))
            val frame = rs.use { DatabaseIfc.toDataFrame(it) }
            val column = frame.getColumn("CDT")
            assertEquals(Any::class, column.type().classifier)
            assertEquals(listOf("2026-10-14"), column.toList())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private val template = ColumnMetaData(
        catalogName = "", className = "", label = "C", name = "C", typeName = "", type = Types.OTHER,
        tableName = "T", schemaName = "", isAutoIncrement = false, isCaseSensitive = false, isCurrency = false,
        isDefiniteWritable = false, isReadOnly = false, isSearchable = false, isReadable = true, isSigned = false,
        isWritable = false, nullable = 1
    )

    private fun column(type: Int, typeName: String, values: List<Any?>) =
        DatabaseIfc.makeDataFrameColumn(template.copy(type = type, typeName = typeName), values)

    private val instant: Instant = Instant.parse("2026-10-14T17:34:56.789Z")

    @Test
    @DisplayName("A timestamp column with a time zone reads as an offset date-time at UTC holding the same instant")
    fun zonedTimestampColumns() {
        for (zone in zones) {
            inZone(zone) {
                val expected = OffsetDateTime.ofInstant(instant, ZoneOffset.UTC)
                val fromTimestamp = java.sql.Timestamp.from(instant)
                // PostgreSQL reports timestamptz under the plain TIMESTAMP code
                for (c in listOf(
                    column(Types.TIMESTAMP, "timestamptz", listOf(fromTimestamp, null)),
                    column(Types.TIMESTAMP_WITH_TIMEZONE, "TIMESTAMP WITH TIME ZONE", listOf(fromTimestamp, null)),
                    column(Types.TIMESTAMP_WITH_TIMEZONE, "TIMESTAMP WITH TIME ZONE", listOf(expected, null))
                )) {
                    assertEquals(OffsetDateTime::class, c.type().classifier, "under $zone")
                    assertEquals(expected, c[0], "under $zone")
                    assertNull(c[1])
                }
            }
        }
    }

    @Test
    @DisplayName("A time column with a time zone reads as an offset time at UTC holding the same instant")
    fun zonedTimeColumns() {
        for (zone in zones) {
            inZone(zone) {
                val expected = OffsetTime.ofInstant(instant, ZoneOffset.UTC)
                val fromTime = java.sql.Time(instant.toEpochMilli())
                for (c in listOf(
                    column(Types.TIME, "timetz", listOf(fromTime, null)),
                    column(Types.TIME_WITH_TIMEZONE, "TIME WITH TIME ZONE", listOf(fromTime, null)),
                    column(Types.TIME_WITH_TIMEZONE, "TIME WITH TIME ZONE", listOf(expected, null))
                )) {
                    assertEquals(OffsetTime::class, c.type().classifier, "under $zone")
                    assertEquals(expected, c[0], "under $zone")
                    assertNull(c[1])
                }
            }
        }
    }

    @Test
    @DisplayName("A time with milliseconds keeps them")
    fun timeKeepsItsMilliseconds() {
        val time = java.sql.Time.valueOf(LocalTime.of(9, 15, 30))
        time.time += 250
        val c = column(Types.TIME, "TIME", listOf(time))
        assertEquals(LocalTime::class, c.type().classifier)
        assertEquals(LocalTime.of(9, 15, 30, 250_000_000), c[0])
    }
}
