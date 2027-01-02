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

import ksl.app.config.optimization.ConfirmationSpec
import ksl.app.config.optimization.RandomRestartSpec
import ksl.app.swing.simopt.runsetup.DisclosurePanel
import ksl.simopt.solvers.concurrent.ConcurrentRunOptions
import java.awt.Color
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.JCheckBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Reusable sub-panel that edits an optional [RandomRestartSpec].
 *
 * Layout: an enable-checkbox, the `Max restarts:` and `Concurrent restarts:` fields, and an Advanced section,
 * collapsed at first, with the substream block size and the confirmation of the best restarts. The fields are
 * enabled only when the checkbox is ticked. When the checkbox is off, the panel's [value] is `null` (no random
 * restart); when on, [value] is the specification the fields describe, or `null` when a field doesn't parse.
 * A blank screening field leaves screening off.
 */
class RandomRestartEditor(
    initial: RandomRestartSpec? = null,
    private val onChanged: (RandomRestartSpec?) -> Unit = {}
) : JPanel(GridBagLayout()) {

    private val enableCheckbox = JCheckBox("Enable random restart")
    private val maxRestartsField = JTextField("5", 6)
    private val maxRestartsLabel = JLabel("Max restarts:")
    private val concurrentField = JTextField("1", 6)
    private val concurrentLabel = JLabel("Concurrent restarts:")

    private val blockSizeField = JTextField(ConcurrentRunOptions.DEFAULT_SUBSTREAM_BLOCK_SIZE.toString(), 10)
    private val confirmCheckbox = JCheckBox("Confirm the best restarts")
    private val topKField = JTextField(ConfirmationSpec().topK.toString(), 6)
    private val perCandidateField = JTextField(ConfirmationSpec().replicationsPerCandidate.toString(), 6)
    private val ciLevelField = JTextField(ConfirmationSpec().recommendationCILevel.toString(), 6)
    private val screenKField = JTextField("", 6)
    private val screeningRepsField = JTextField("", 6)
    private val confirmationFields = listOf(topKField, perCandidateField, ciLevelField, screenKField, screeningRepsField)
    private val advancedLabels = mutableListOf<JLabel>()
    private val advancedPanel = JPanel(GridBagLayout()).apply { isOpaque = false }

    @Volatile private var suppress = false

    init {
        add(enableCheckbox, gbc(0, 0, width = 2, anchor = GridBagConstraints.WEST))

        add(maxRestartsLabel, gbc(0, 1, anchor = GridBagConstraints.WEST,
            insets = Insets(2, 24, 2, 4)))
        add(maxRestartsField, gbc(1, 1, weightx = 1.0, fill = GridBagConstraints.HORIZONTAL))

        add(concurrentLabel, gbc(0, 2, anchor = GridBagConstraints.WEST,
            insets = Insets(2, 24, 2, 4)))
        add(concurrentField, gbc(1, 2, weightx = 1.0, fill = GridBagConstraints.HORIZONTAL))
        val concurrentTip = "<html>Number of restarts allowed to run at the same time, each on its own<br>" +
                "worker with private evaluation resources.  1 = sequential (the classic<br>" +
                "behavior).  Results are reproducible and do not depend on the worker<br>" +
                "count.  Every algorithm can restart concurrently, but not together<br>" +
                "with parallel evaluation (Run Setup > Evaluation).  Live progress<br>" +
                "arrives in bursts: restarts are reported in<br>" +
                "order as each completes.</html>"
        concurrentLabel.toolTipText = concurrentTip
        concurrentField.toolTipText = concurrentTip

        layOutAdvanced()
        add(
            DisclosurePanel("Advanced", advancedPanel, initiallyExpanded = false),
            gbc(0, 3, width = 2, weightx = 1.0, anchor = GridBagConstraints.WEST,
                fill = GridBagConstraints.HORIZONTAL, insets = Insets(4, 20, 2, 4))
        )

        setValue(initial)

        enableCheckbox.addActionListener {
            applyEnablement()
            if (!suppress) onChanged(value)
        }
        confirmCheckbox.addActionListener {
            applyEnablement()
            if (!suppress) onChanged(value)
        }
        // A field being retyped does not read; reporting that as "no restart" would turn restarts off and on.
        val documentListener = object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = typed()
            override fun removeUpdate(e: DocumentEvent?) = typed()
            override fun changedUpdate(e: DocumentEvent?) = typed()
        }
        maxRestartsField.document.addDocumentListener(documentListener)
        concurrentField.document.addDocumentListener(documentListener)
        blockSizeField.document.addDocumentListener(documentListener)
        confirmationFields.forEach { it.document.addDocumentListener(documentListener) }

        applyEnablement()
    }

    /** Parse the current panel into a `RandomRestartSpec?`.  Returns
     *  `null` when the checkbox is off or any enabled field doesn't parse
     *  to a value in range. */
    val value: RandomRestartSpec?
        get() {
            if (!enableCheckbox.isSelected) return null
            val n = maxRestartsField.text.trim().toIntOrNull() ?: return null
            val c = concurrentField.text.trim().toIntOrNull() ?: return null
            val blockSize = blockSizeField.text.trim().toIntOrNull() ?: return null
            val confirmation = if (!confirmCheckbox.isSelected) null else {
                val screenK = if (screenKField.text.isBlank()) null else screenKField.intOrNull() ?: return null
                val screeningReps =
                    if (screeningRepsField.text.isBlank()) null else screeningRepsField.intOrNull() ?: return null
                ConfirmationSpec(
                    topK = topKField.intOrNull() ?: return null,
                    replicationsPerCandidate = perCandidateField.intOrNull() ?: return null,
                    recommendationCILevel = ciLevelField.text.trim().toDoubleOrNull() ?: return null,
                    screenK = screenK,
                    screeningReplications = screeningReps
                )
            }
            return try {
                RandomRestartSpec(
                    maxNumRestarts = n, concurrentRestarts = c,
                    substreamBlockSize = blockSize, confirmation = confirmation
                )
            } catch (_: IllegalArgumentException) { null }
        }

    /** Replace the editor's contents.  Passing `null` unticks the
     *  checkbox and returns the Advanced fields to their defaults;
     *  passing a non-null spec ticks it and loads every field, with the
     *  confirmation fields at their defaults when it has no confirmation. */
    fun setValue(spec: RandomRestartSpec?) {
        suppress = true
        try {
            if (spec == null) {
                enableCheckbox.isSelected = false
                blockSizeField.text = ConcurrentRunOptions.DEFAULT_SUBSTREAM_BLOCK_SIZE.toString()
                showConfirmation(null)
            } else {
                enableCheckbox.isSelected = true
                maxRestartsField.text = spec.maxNumRestarts.toString()
                concurrentField.text = spec.concurrentRestarts.toString()
                blockSizeField.text = spec.substreamBlockSize.toString()
                showConfirmation(spec.confirmation)
            }
            applyEnablement()
        } finally { suppress = false }
    }

    /** Shows [confirmation] in its fields, or unticks it and shows the defaults when it is null. */
    private fun showConfirmation(confirmation: ConfirmationSpec?) {
        confirmCheckbox.isSelected = confirmation != null
        val shown = confirmation ?: ConfirmationSpec()
        topKField.text = shown.topK.toString()
        perCandidateField.text = shown.replicationsPerCandidate.toString()
        ciLevelField.text = shown.recommendationCILevel.toString()
        screenKField.text = shown.screenK?.toString().orEmpty()
        screeningRepsField.text = shown.screeningReplications?.toString().orEmpty()
    }

    private fun typed() {
        if (suppress) return
        value?.let(onChanged)
    }

    /** Validation message when the checkbox is on but a field is
     *  invalid; `null` otherwise (including when the panel is off,
     *  which is a valid "no restart" state). */
    fun validationMessage(): String? {
        if (!enableCheckbox.isSelected) return null
        val n = maxRestartsField.text.trim().toIntOrNull()
            ?: return "Max restarts must be an integer"
        if (n <= 0) return "Max restarts must be > 0"
        val c = concurrentField.text.trim().toIntOrNull()
            ?: return "Concurrent restarts must be an integer"
        if (c < 1) return "Concurrent restarts must be >= 1"
        val blockSize = blockSizeField.intOrNull() ?: return "Substream block size must be an integer"
        if (blockSize < 1) return "Substream block size must be >= 1"
        if (confirmCheckbox.isSelected) {
            topKField.intOrNull() ?: return "Top candidates must be an integer"
            perCandidateField.intOrNull() ?: return "Replications per candidate must be an integer"
            ciLevelField.text.trim().toDoubleOrNull() ?: return "Confidence level must be a number"
            if (screenKField.text.isNotBlank() && screenKField.intOrNull() == null) return "Screen to must be an integer"
            if (screeningRepsField.text.isNotBlank() && screeningRepsField.intOrNull() == null) {
                return "Screening replications must be an integer"
            }
        }
        return null
    }

    private fun applyEnablement() {
        val on = enableCheckbox.isSelected
        maxRestartsLabel.isEnabled = on
        maxRestartsField.isEnabled = on
        concurrentLabel.isEnabled = on
        concurrentField.isEnabled = on
        blockSizeField.isEnabled = on
        confirmCheckbox.isEnabled = on
        confirmationFields.forEach { it.isEnabled = on && confirmCheckbox.isSelected }
        advancedLabels.forEach { it.isEnabled = on }
    }

    private fun layOutAdvanced() {
        fun row(index: Int, label: String, field: JTextField, note: String? = null, indent: Int = 4) {
            val jLabel = JLabel(label).also { advancedLabels += it }
            advancedPanel.add(jLabel, gbc(0, index, anchor = GridBagConstraints.WEST, insets = Insets(2, indent, 2, 4)))
            // A narrow panel must not squeeze the field below its own width.
            field.minimumSize = field.preferredSize
            advancedPanel.add(field, gbc(1, index, anchor = GridBagConstraints.WEST))
            if (note != null) {
                val noteLabel = JLabel(note).apply {
                    foreground = Color(0x77, 0x77, 0x77)
                    font = font.deriveFont(Font.PLAIN, 11f)
                }
                advancedPanel.add(noteLabel, gbc(2, index, weightx = 1.0, anchor = GridBagConstraints.WEST))
            }
        }
        val header = JLabel("These apply when restarts run concurrently.").apply {
            foreground = Color(0x77, 0x77, 0x77)
            font = font.deriveFont(Font.PLAIN, 11f)
        }
        advancedPanel.add(header, gbc(0, 0, width = 3, anchor = GridBagConstraints.WEST))
        row(1, "Substream block size:", blockSizeField)
        confirmCheckbox.isOpaque = false
        advancedPanel.add(confirmCheckbox, gbc(0, 2, width = 3, anchor = GridBagConstraints.WEST))
        row(3, "Top candidates:", topKField, indent = 24)
        row(4, "Replications per candidate:", perCandidateField, indent = 24)
        row(5, "Confidence level:", ciLevelField, indent = 24)
        row(6, "Screen to:", screenKField, "(blank = none)", indent = 24)
        row(7, "Screening replications:", screeningRepsField, "(blank = none)", indent = 24)
    }

    private fun JTextField.intOrNull(): Int? = text.trim().toIntOrNull()

    private fun gbc(
        col: Int,
        row: Int,
        weightx: Double = 0.0,
        width: Int = 1,
        anchor: Int = GridBagConstraints.CENTER,
        fill: Int = GridBagConstraints.NONE,
        insets: Insets = Insets(2, 4, 2, 4)
    ): GridBagConstraints = GridBagConstraints().apply {
        this.gridx = col
        this.gridy = row
        this.gridwidth = width
        this.weightx = weightx
        this.anchor = anchor
        this.fill = fill
        this.insets = insets
    }
}
