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


package ksl.app.swing.simopt.algorithm

import javax.swing.JCheckBox
import javax.swing.JComboBox

/**
 * A drop-down list of named choices that reports a change when the user picks one.
 *
 * @param T the value each choice stands for
 * @param choices each choice's name and value, in the order listed
 * @param onChanged called after the user picks a choice, not when [select] sets one
 */
internal class ChoiceBox<T>(
    private val choices: List<Pair<String, T>>,
    onChanged: () -> Unit
) : JComboBox<String>(choices.map { it.first }.toTypedArray()) {

    private var selecting = false

    init {
        addActionListener { if (!selecting) onChanged() }
    }

    /** The value of the chosen entry. */
    val value: T get() = choices[selectedIndex].second

    /** The name of the choice for [value] ([offers] says whether there is one). */
    fun nameOf(value: T): String {
        val choice = choices.firstOrNull { it.second == value }
        requireNotNull(choice) { "No choice stands for $value; the choices are ${choices.map { it.first }}." }
        return choice.first
    }

    /** True when [value] is one of the choices. */
    fun offers(value: T): Boolean = choices.any { it.second == value }

    /**
     * Chooses the entry for [value] without reporting a change ([offers] says whether there is one).
     *
     * @param value one of the choices' values
     */
    fun select(value: T) {
        val index = choices.indexOfFirst { it.second == value }
        require(index >= 0) { "No choice stands for $value; the choices are ${choices.map { it.first }}." }
        selecting = true
        try {
            selectedIndex = index
        } finally {
            selecting = false
        }
    }
}

/** A check box labeled [text] that calls [onChanged] when the user ticks or clears it. */
internal fun committedCheckBox(text: String, onChanged: () -> Unit): JCheckBox =
    JCheckBox(text).apply {
        isOpaque = false
        addActionListener { onChanged() }
    }
