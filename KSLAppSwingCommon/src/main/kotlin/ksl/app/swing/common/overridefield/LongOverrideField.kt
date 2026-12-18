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

package ksl.app.swing.common.overridefield

import java.awt.BorderLayout
import java.awt.Toolkit
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import javax.swing.JPanel
import javax.swing.JTextField

/**
 * Override widget for a `Long?`-valued scenario field, for whole numbers that may pass the `Int`
 * range (such as the number of sub-streams to advance before a run). It behaves exactly as
 * [IntegerOverrideField]: `null` means "inherit the model default"; the field parses on blur and
 * on Enter; blank text commits `null`; a valid whole number commits that number; anything else
 * reverts to the previous committed value and invokes [onParseError].
 *
 * @param modelDefault the model's default value, surfaced through tooltips ("Default: 0").
 *   `null` renders the tooltips as "Default value unavailable".
 * @param onValueChange invoked when the committed value changes.
 * @param onParseError invoked when the user's text fails to parse on commit; the field reverts to
 *   the previous value before firing.  Default: `Toolkit.getDefaultToolkit().beep`.
 * @param accepts whether a parsed value is allowed; a value it refuses is treated as
 *   text that does not parse.  Default: every value.
 */
class LongOverrideField(
    var modelDefault: Long?,
    private val onValueChange: (Long?) -> Unit = {},
    private val onParseError: () -> Unit = { Toolkit.getDefaultToolkit().beep() },
    private val accepts: (Long) -> Boolean = { true }
) : JPanel(BorderLayout()) {

    private val textField = JTextField()
    private val clearBtn = OverrideFieldSupport.clearButton(onClear = { value = null })

    private var myValue: Long? = null

    /** Current committed override (`null` = inherit default). */
    var value: Long?
        get() = myValue
        set(next) {
            if (next == myValue) {
                refreshDisplay()
                return
            }
            myValue = next
            refreshDisplay()
            onValueChange(next)
        }

    init {
        isOpaque = false
        add(textField, BorderLayout.CENTER)
        add(clearBtn, BorderLayout.EAST)
        textField.addFocusListener(object : FocusAdapter() {
            override fun focusLost(e: FocusEvent) { commitFromText() }
        })
        textField.addActionListener { commitFromText() }
        refreshDisplay()
    }

    /**
     * Reapplies the display: the committed value, or an empty field when the default is
     * inherited, and the tooltips naming the default.  Public so callers who change
     * [modelDefault] outside the constructor can refresh the display.
     */
    fun refreshDisplay() {
        clearBtn.isVisible = myValue != null
        clearBtn.toolTipText = OverrideFieldSupport.resetButtonTooltip(modelDefault)
        textField.toolTipText = OverrideFieldSupport.defaultValueTooltip(modelDefault)
        textField.text = myValue?.toString() ?: ""
    }

    /** Test-only accessor for the inner text field. */
    internal val internalTextField: JTextField get() = textField

    private fun commitFromText() {
        val raw = textField.text
        if (raw.isBlank()) {
            value = null
            return
        }
        val parsed = raw.trim().toLongOrNull()
        if (parsed == null || !accepts(parsed)) {
            onParseError()
            refreshDisplay()
            return
        }
        value = parsed
    }
}
