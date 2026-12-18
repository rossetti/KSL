
package ksl.app.swing.common.overridefield

import org.junit.jupiter.api.Test
import javax.swing.SwingUtilities
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LongOverrideFieldTest {

    @Test
    fun `a value beyond the Int range is committed and shown`() {
        val seen = mutableListOf<Long?>()
        val field = onEdt { LongOverrideField(modelDefault = 0L, onValueChange = { seen.add(it) }) }
        onEdt {
            field.internalTextField.text = "3000000000"
            fireAction(field.internalTextField)
        }
        onEdt {
            assertEquals(3_000_000_000L, field.value)
            assertEquals("3000000000", field.internalTextField.text)
        }
        assertEquals(listOf<Long?>(3_000_000_000L), seen)
    }

    @Test
    fun `text that is not a whole number reverts and reports a parse error`() {
        var errors = 0
        val field = onEdt { LongOverrideField(modelDefault = 0L, onParseError = { errors++ }) }
        onEdt { field.value = 7L }
        onEdt {
            field.internalTextField.text = "seven"
            fireAction(field.internalTextField)
        }
        onEdt {
            assertEquals(7L, field.value)
            assertEquals("7", field.internalTextField.text)
        }
        assertEquals(1, errors)
    }

    @Test
    fun `blank text commits null and the tooltip shows the default`() {
        val field = onEdt { LongOverrideField(modelDefault = 12L) }
        onEdt { field.value = 5L }
        onEdt {
            field.internalTextField.text = "  "
            fireAction(field.internalTextField)
        }
        onEdt {
            assertNull(field.value)
            assertTrue(field.internalTextField.toolTipText.orEmpty().contains("12"))
        }
    }

    @Test
    fun `a value the field does not accept reverts and reports a parse error`() {
        var errors = 0
        val field = onEdt { LongOverrideField(modelDefault = 0L, onParseError = { errors++ }, accepts = { it < 2_251_799_813_685_248L }) }
        onEdt { field.value = 7L }
        onEdt {
            field.internalTextField.text = "2251799813685248"
            fireAction(field.internalTextField)
        }
        onEdt { assertEquals(7L, field.value) }
        assertEquals(1, errors)
    }

    private fun fireAction(textField: javax.swing.JTextField) {
        val ev = java.awt.event.ActionEvent(
            textField, java.awt.event.ActionEvent.ACTION_PERFORMED, textField.text
        )
        for (listener in textField.actionListeners) listener.actionPerformed(ev)
    }

    private fun <T> onEdt(block: () -> T): T {
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }
}
