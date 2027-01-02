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


package ksl.app.swing.simopt.steps

import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import ksl.app.config.optimization.SolverRegistry
import ksl.app.config.optimization.SolverSpec
import ksl.app.notification.NotificationSink
import ksl.app.swing.simopt.SimoptAppController
import ksl.app.swing.simopt.algorithm.AlgorithmCards
import ksl.app.swing.simopt.algorithm.RandomRestartEditor
import ksl.app.swing.simopt.algorithm.SolverSpecEditor
import ksl.app.swing.simopt.runsetup.DisclosurePanel
import ksl.app.validation.ValidationFeedbackBus
import ksl.simopt.solvers.SolverAlgorithm
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListCellRenderer
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextField

/**
 *  *Algorithm* step.
 *
 *  Layout (top to bottom inside a `JScrollPane`):
 *
 *  1. **Algorithm picker**: the algorithms of [SolverRegistry], by display name.
 *  2. **Common parameters**: the settings every algorithm shares (max iterations, stream number, solver name).
 *  3. **Algorithm settings**: the chosen algorithm's card, a [SolverSpecEditor] made by [AlgorithmCards]. A card
 *     shows its common settings first and the rest in an Advanced section.
 *  4. **Random restart**: the restart wrapper, open to every algorithm.
 *
 *  The cards edit the controller's one draft per algorithm, so switching algorithms keeps each draft. Their
 *  fields show the document validator's errors.
 */
class AlgorithmStepPanel(
    private val controller: SimoptAppController,
    @Suppress("UNUSED_PARAMETER") notifier: NotificationSink = NotificationSink.NOOP
) : JPanel(BorderLayout()) {

    // ── Picker ─────────────────────────────────────────────────────────────
    //
    // The combo model carries a leading `null` sentinel so the picker
    // opens to "Choose algorithm" on a fresh document rather than
    // auto-selecting the first real algorithm.  Without this, Swing's
    // default-selection behaviour displays the first entry but does
    // **not** fire the [java.awt.event.ActionListener], leaving
    // `controller.algorithmKind` null even though the UI looked
    // populated, which would silently lock every step downstream of
    // ALGORITHM.

    private val algorithmCombo: JComboBox<SolverAlgorithm?> = JComboBox<SolverAlgorithm?>(
        DefaultComboBoxModel<SolverAlgorithm?>(
            arrayOf<SolverAlgorithm?>(null) + SolverRegistry.algorithms.toTypedArray()
        )
    ).apply {
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?, value: Any?, index: Int,
                isSelected: Boolean, cellHasFocus: Boolean
            ): Component {
                val text = if (value == null) "Choose algorithm" else (value as SolverAlgorithm).displayName
                return super.getListCellRendererComponent(list, text, index, isSelected, cellHasFocus)
            }
        }
    }

    // ── Common parameters ─────────────────────────────────────────────────

    private val maxIterationsField = JTextField(10)
    private val streamNumField = JTextField(10)
    private val solverNameField = JTextField(16).apply {
        toolTipText = "Optional.  When blank, the report and summary.toml use the " +
            "algorithm name (e.g. \"Stochastic Hill Climbing\")."
    }

    // ── Algorithm cards ───────────────────────────────────────────────────

    /** The document's validation result, for the cards' field markers. */
    private val errors = ValidationFeedbackBus(controller.documentValidation.value)
    private val cards = CardLayout()
    private val cardHost = JPanel(cards)
    private val editors = mutableMapOf<SolverAlgorithm, SolverSpecEditor<*>>()

    // ── Random restart ────────────────────────────────────────────────────

    private val randomRestartEditor = RandomRestartEditor(
        initial = controller.randomRestart.value,
        onChanged = { spec -> controller.setRandomRestart(spec) }
    )

    // ── Disclosure wrappers ──────────────────────────────────────────────
    //
    // The algorithm's settings and the random-restart wrapper each sit
    // inside a `DisclosurePanel` so their headers are always visible.
    // The algorithm's settings start expanded (the primary editing
    // surface) and random restart collapsed (an optional wrapper).
    // Summary lines on each header keep the current state visible when
    // collapsed.

    private val algorithmDisclosure = DisclosurePanel(
        title = "Algorithm settings",
        body = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(4, 4, 4, 4)
            add(cardHost, BorderLayout.CENTER)
        },
        initiallyExpanded = true
    )
    private val randomRestartDisclosure = DisclosurePanel(
        title = "Random restart",
        body = buildRandomRestartBody(),
        initiallyExpanded = false
    )

    private var suppressEvents = false

    init {
        border = BorderFactory.createEmptyBorder(8, 8, 8, 8)

        val stack = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(buildPickerSection())
            add(Box.createVerticalStrut(8))
            add(buildCommonSection())
            add(Box.createVerticalStrut(8))
            add(algorithmDisclosure)
            add(Box.createVerticalStrut(8))
            add(randomRestartDisclosure)
            add(Box.createVerticalGlue())
        }
        add(JScrollPane(
            stack,
            JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
            JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        ), BorderLayout.CENTER)

        cardHost.add(JPanel().apply { isOpaque = false }, NO_ALGORITHM)

        wirePicker()
        wireCommonFields()
        wireCollectors()
        refreshAll()
    }

    /** The card shown for [algorithm], made on first use. Exposed for tests. */
    internal fun cardFor(algorithm: SolverAlgorithm): SolverSpecEditor<*> = editors.getOrPut(algorithm) {
        AlgorithmCards.make(algorithm, errors, controller.edtScope).also { card ->
            card.loadSpec(controller.draftFor(algorithm))
            card.onChange { spec -> controller.setDraft(spec) }
            cardHost.add(card, algorithm.name)
        }
    }

    // ── Section builders ──────────────────────────────────────────────────

    private fun buildPickerSection(): JPanel = JPanel(GridBagLayout()).apply {
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createTitledBorder("Algorithm"),
            BorderFactory.createEmptyBorder(2, 6, 6, 6)
        )
        add(JLabel("Algorithm:"), gbc(0, 0, anchor = GridBagConstraints.WEST))
        add(algorithmCombo, gbc(1, 0, weightx = 1.0, fill = GridBagConstraints.HORIZONTAL))
    }

    private fun buildCommonSection(): JPanel = JPanel(GridBagLayout()).apply {
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createTitledBorder("Common parameters"),
            BorderFactory.createEmptyBorder(2, 6, 6, 6)
        )
        add(JLabel("Max iterations:"), gbc(0, 0, anchor = GridBagConstraints.WEST))
        add(maxIterationsField, gbc(1, 0, weightx = 1.0, fill = GridBagConstraints.HORIZONTAL))

        add(JLabel("Stream number:"), gbc(0, 1, anchor = GridBagConstraints.WEST))
        add(streamNumField, gbc(1, 1, weightx = 1.0, fill = GridBagConstraints.HORIZONTAL))
        add(note("(0 = next available)"), gbc(2, 1, anchor = GridBagConstraints.WEST, insets = Insets(2, 8, 2, 4)))

        add(JLabel("Solver name:"), gbc(0, 2, anchor = GridBagConstraints.WEST))
        add(solverNameField, gbc(1, 2, weightx = 1.0, fill = GridBagConstraints.HORIZONTAL))
        add(note("(optional)"), gbc(2, 2, anchor = GridBagConstraints.WEST, insets = Insets(2, 8, 2, 4)))
    }

    /** Body panel for the random-restart [DisclosurePanel], with its explainer inline. */
    private fun buildRandomRestartBody(): JPanel = JPanel(BorderLayout()).apply {
        border = BorderFactory.createEmptyBorder(4, 4, 4, 4)
        // The width style is what makes the HTML label wrap: an unconstrained HTML
        // JLabel computes its preferred size as one unbroken line and gets clipped.
        val help = JLabel(
            "<html><body style='width: 380px'><i>When enabled, the solver factory wraps " +
                "the chosen algorithm in a RandomRestartSolver that runs the algorithm up " +
                "to N times from randomly-drawn starting points.  Concurrent restarts " +
                "&gt; 1 runs several restarts at once, for any algorithm, but not " +
                "together with parallel evaluation (see the field's tooltip).</i></body></html>"
        ).apply {
            foreground = Color(0x55, 0x55, 0x55)
            border = BorderFactory.createEmptyBorder(0, 0, 6, 0)
        }
        add(help, BorderLayout.NORTH)
        add(randomRestartEditor, BorderLayout.CENTER)
    }

    // ── Wiring ───────────────────────────────────────────────────────────

    private fun wirePicker() {
        algorithmCombo.addActionListener {
            if (suppressEvents) return@addActionListener
            controller.setAlgorithmKind(algorithmCombo.selectedItem as? SolverAlgorithm)
        }
    }

    private fun wireCommonFields() {
        commitOn(maxIterationsField) {
            maxIterationsField.text.trim().toIntOrNull()?.takeIf { it > 0 }?.let { controller.setCommonMaxIterations(it) }
        }
        commitOn(streamNumField) {
            streamNumField.text.trim().toIntOrNull()?.takeIf { it >= 0 }?.let { controller.setCommonStreamNum(it) }
        }
        commitOn(solverNameField) { controller.setCommonSolverName(solverNameField.text) }
    }

    private fun commitOn(field: JTextField, commit: () -> Unit) {
        val run = {
            if (!suppressEvents) {
                commit()
                refreshCommonFields()
            }
        }
        field.addActionListener { run() }
        field.addFocusListener(object : FocusAdapter() {
            override fun focusLost(e: FocusEvent) = run()
        })
    }

    private fun wireCollectors() {
        controller.algorithmKind.onEach { refreshPicker(); refreshCard() }.launchIn(controller.edtScope)
        controller.solverSpec.onEach { refreshCard(); refreshCommonFields() }.launchIn(controller.edtScope)
        controller.documentValidation.onEach { errors.publish(it) }.launchIn(controller.edtScope)
        controller.randomRestart.onEach { spec ->
            if (randomRestartEditor.value != spec) randomRestartEditor.setValue(spec)
            refreshSummaries()
        }.launchIn(controller.edtScope)
    }

    // ── Refresh ──────────────────────────────────────────────────────────

    private fun refreshAll() {
        refreshPicker()
        refreshCommonFields()
        refreshCard()
    }

    private fun refreshPicker() {
        suppressEvents = true
        try {
            // `null` is in the combo model as the leading sentinel, so a null algorithm selects "Choose algorithm".
            algorithmCombo.selectedItem = controller.algorithmKind.value
        } finally {
            suppressEvents = false
        }
    }

    private fun refreshCommonFields() {
        suppressEvents = true
        try {
            if (!maxIterationsField.hasFocus()) maxIterationsField.text = controller.commonMaxIterations.value.toString()
            if (!streamNumField.hasFocus()) streamNumField.text = controller.commonStreamNum.value.toString()
            if (!solverNameField.hasFocus()) solverNameField.text = controller.commonSolverName.value.orEmpty()
        } finally {
            suppressEvents = false
        }
    }

    /** Shows the chosen algorithm's card, loaded with its draft when the draft changed outside the card. */
    private fun refreshCard() {
        val algorithm = controller.algorithmKind.value
        if (algorithm == null) {
            cards.show(cardHost, NO_ALGORITHM)
        } else {
            val card = cardFor(algorithm)
            val draft: SolverSpec = controller.draftFor(algorithm)
            if (card.spec() != draft) card.loadSpec(draft)
            cards.show(cardHost, algorithm.name)
        }
        refreshSummaries()
    }

    /** The one-line summaries on the two [DisclosurePanel]s, read when they are collapsed. */
    private fun refreshSummaries() {
        val algorithm = controller.algorithmKind.value
        algorithmDisclosure.setSummary(
            if (algorithm == null) "pick an algorithm above" else "${algorithm.displayName}: ${cardFor(algorithm).summary()}"
        )
        val restart = controller.randomRestart.value
        randomRestartDisclosure.setSummary(if (restart == null) "off" else "on, at most ${restart.maxNumRestarts} restarts")
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private fun note(text: String) = JLabel(text).apply {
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

    private companion object {
        const val NO_ALGORITHM = "none"
    }
}
