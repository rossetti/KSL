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

import kotlinx.coroutines.CoroutineScope
import ksl.app.config.optimization.SolverSpec
import ksl.app.swing.common.validation.FieldErrorMarker
import ksl.app.swing.simopt.runsetup.DisclosurePanel
import ksl.app.validation.ValidationFeedbackBus
import ksl.simopt.solvers.SolverAlgorithm
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextField
import kotlin.reflect.KClass

/**
 * The algorithm step's card for one algorithm: it edits that algorithm's own settings in a specification of the
 * card's class. The settings every algorithm shares (the iteration limit, the stream, the name, the starting point and the
 * restarts) are edited by the step around it, and a card keeps them as loaded.
 *
 * A card shows its common settings first and puts the rest in an Advanced section, collapsed at first. Its fields
 * show the validator's field errors, by the path the validator reports (`solver.` and the field's name).
 *
 * Use: [load] a specification, listen with [onChange], and read [spec].
 *
 * @param S the specification class the card edits
 * @property algorithm the algorithm the card edits
 * @param specClass the specification class the card edits
 * @param errors where the document's validation result is published
 * @param scope the scope that keeps the field markers listening
 */
abstract class SolverSpecEditor<S : SolverSpec>(
    val algorithm: SolverAlgorithm,
    private val specClass: KClass<S>,
    private val errors: ValidationFeedbackBus,
    private val scope: CoroutineScope
) : JPanel(BorderLayout()) {

    private var current: S? = null
    private var loading = false
    private var listener: (S) -> Unit = {}

    private val unreadableNote = JLabel("A field does not read as a value; changes wait until it does.").apply {
        foreground = Color(0xB0, 0x30, 0x30)
        font = font.deriveFont(Font.PLAIN, 11f)
        isVisible = false
    }

    /** True while a field's text does not read as a value, so the card's later changes are not applied. */
    val hasUnreadableField: Boolean get() = unreadableNote.isVisible

    /** True once a specification has been loaded. */
    val isLoaded: Boolean get() = current != null

    /** Calls [listener] with the edited specification each time the user commits a change that reads. */
    fun onChange(listener: (S) -> Unit) {
        this.listener = listener
    }

    /** Shows [spec] in the card's fields. */
    fun load(spec: S) {
        current = spec
        loading = true
        try {
            showSpec(spec)
            unreadableNote.isVisible = false
        } finally {
            loading = false
        }
    }

    /**
     * Shows [spec], which must be of the card's class ([accepts] says whether it is).
     *
     * @param spec a specification of the card's algorithm
     */
    fun loadSpec(spec: SolverSpec) {
        require(accepts(spec)) {
            "The ${algorithm.displayName} card edits ${specClass.simpleName}, not ${spec::class.simpleName}."
        }
        load(specClass.javaObjectType.cast(spec))
    }

    /** True when [spec] is of the class this card edits. */
    fun accepts(spec: SolverSpec): Boolean = specClass.isInstance(spec)

    /** The specification as edited. Call [load] first; [isLoaded] says whether it has been. */
    fun spec(): S = checkNotNull(current) { "The ${algorithm.displayName} card has no specification; load one first." }

    /** One line describing the edited specification, for the step's summary; it reads [spec], not the fields. */
    abstract fun summary(): String

    /** Fills the card's fields from [spec]. */
    protected abstract fun showSpec(spec: S)

    /** [base] with the card's fields applied, or null while a field does not read as a value. */
    protected abstract fun readSpec(base: S): S?

    /** Reads the fields and, when they read and differ from the loaded specification, reports the change. */
    protected fun fieldsChanged() {
        if (loading) return
        val base = current ?: return
        val next = readSpec(base)
        unreadableNote.isVisible = next == null
        if (next == null) return
        if (next != base) {
            current = next
            listener(next)
        }
    }

    /**
     * Lays the card out: [shown] first, then [advanced], if any, in a collapsed Advanced section.
     *
     * @param shown the common settings
     * @param advanced the rest, or null when the algorithm has none
     */
    protected fun layOut(shown: JComponent, advanced: JComponent?) {
        val stack = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            shown.alignmentX = LEFT_ALIGNMENT
            add(shown)
            unreadableNote.alignmentX = LEFT_ALIGNMENT
            add(unreadableNote)
            if (advanced != null) {
                add(Box.createVerticalStrut(6))
                val body = JPanel(BorderLayout()).apply {
                    border = BorderFactory.createEmptyBorder(4, 4, 4, 4)
                    add(advanced, BorderLayout.CENTER)
                }
                add(DisclosurePanel("Advanced", body, initiallyExpanded = false).apply { alignmentX = LEFT_ALIGNMENT })
            }
        }
        add(stack, BorderLayout.NORTH)
    }

    /** A text field that reports a change when the user presses Enter or leaves it. */
    protected fun committedField(columns: Int = 10): JTextField = JTextField(columns).apply {
        addActionListener { fieldsChanged() }
        addFocusListener(object : FocusAdapter() {
            override fun focusLost(e: FocusEvent) {
                fieldsChanged()
            }
        })
    }

    /** [component] wrapped to show the validator's errors for the field named [field] of the specification. */
    protected fun marked(component: JComponent, field: String): JComponent =
        FieldErrorMarker.attach(component, "solver.$field", errors, scope)

    /** Sets [field]'s text unless the user is typing in it. */
    protected fun show(field: JTextField, text: String) {
        if (!field.hasFocus()) field.text = text
    }

    /**
     * A grid of labeled rows.
     *
     * @param rows each row's label, its component, and an optional note shown after it
     */
    protected fun form(vararg rows: Triple<String, JComponent, String?>): JPanel = JPanel(GridBagLayout()).apply {
        isOpaque = false
        rows.forEachIndexed { row, (label, component, note) ->
            add(JLabel(label), gbc(0, row, anchor = GridBagConstraints.WEST))
            add(component, gbc(1, row, weightx = 1.0, fill = GridBagConstraints.HORIZONTAL))
            if (note != null) add(noteLabel(note), gbc(2, row, anchor = GridBagConstraints.WEST, insets = Insets(2, 8, 2, 4)))
        }
    }

    /** [component] in a titled box, spanning the card's width. */
    protected fun titled(title: String, component: JComponent): JPanel = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createTitledBorder(title),
            BorderFactory.createEmptyBorder(2, 6, 2, 6)
        )
        add(component, BorderLayout.CENTER)
    }

    /** Components stacked top to bottom. */
    protected fun stacked(vararg parts: JComponent): JPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        parts.forEachIndexed { i, part ->
            if (i > 0) add(Box.createVerticalStrut(6))
            part.alignmentX = LEFT_ALIGNMENT
            add(part)
        }
    }

    /** A short gray note. */
    protected fun noteLabel(text: String): JLabel = JLabel(text).apply {
        foreground = Color(0x77, 0x77, 0x77)
        font = font.deriveFont(Font.PLAIN, 11f)
    }

    private fun gbc(
        col: Int,
        row: Int,
        weightx: Double = 0.0,
        anchor: Int = GridBagConstraints.CENTER,
        fill: Int = GridBagConstraints.NONE,
        insets: Insets = Insets(2, 4, 2, 4)
    ): GridBagConstraints = GridBagConstraints().apply {
        gridx = col
        gridy = row
        this.weightx = weightx
        this.anchor = anchor
        this.fill = fill
        this.insets = insets
    }
}

/** Reads a whole number, or null when the text is not one. */
internal fun JTextField.intValue(): Int? = text.trim().toIntOrNull()

/** Reads a number, or null when the text is not one. */
internal fun JTextField.doubleValue(): Double? = text.trim().toDoubleOrNull()
