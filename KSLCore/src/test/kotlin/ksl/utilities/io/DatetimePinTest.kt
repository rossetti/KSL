package ksl.utilities.io

import org.jetbrains.kotlinx.dataframe.api.toDataFrame
import org.jetbrains.kotlinx.dataframe.api.toList
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow

/**
 *  Kotlin DataFrame 1.0 names the class `kotlinx.datetime.Instant` when it converts objects to a frame, so the
 *  kotlinx-datetime that resolves must be the 0.6.x-compat artifact that still holds it. With any other, every
 *  `toDataFrame()` call fails with `NoClassDefFoundError`.
 */
class DatetimePinTest {

    private data class Row(val name: String, val value: Double)

    @Test
    @DisplayName("The class DataFrame 1.0 needs from kotlinx-datetime is on the class path")
    fun compatClassResolves() {
        assertDoesNotThrow { Class.forName("kotlinx.datetime.Instant") }
    }

    @Test
    @DisplayName("A list of data-class objects converts to a frame")
    fun dataClassesConvert() {
        val df = listOf(Row("a", 1.0), Row("b", 2.0)).toDataFrame()
        assertEquals(listOf("name", "value"), df.columnNames())
        assertEquals(listOf(1.0, 2.0), df["value"].toList())
    }
}
