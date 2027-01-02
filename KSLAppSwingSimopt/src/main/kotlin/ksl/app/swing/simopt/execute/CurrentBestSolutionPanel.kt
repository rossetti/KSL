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


package ksl.app.swing.simopt.execute

import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import ksl.app.session.RunResult
import ksl.app.swing.common.editor.CatalogLabels
import ksl.app.swing.simopt.SimoptAppController
import ksl.simopt.solvers.SolverAlgorithm
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.RowSorter
import javax.swing.SortOrder
import javax.swing.ToolTipManager
import javax.swing.border.TitledBorder
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.DefaultTableModel
import javax.swing.table.TableRowSorter

/**
 * The execute step's solution panel.
 *
 * During a run, and after a run that ended without a result, it shows the best decision-variable assignment so
 * far, from [SimoptAppController.latestIteration]. Once a run completes it shows the recommended solution from
 * [SimoptAppController.lastResult]: its inputs, its estimated objective and, when the solver gives one, its
 * confidence interval. When the recommendation differs from the best point observed during the search (ISC's
 * clean-up winner, a confirmed restart), the best observed point follows it. When an edit drops the completed
 * run's result, the panel shows no solution rather than that run's search best.
 *
 * Each assignment is a sortable [JTable], so the panel scales to problems with many decision variables.
 */
class CurrentBestSolutionPanel(
    private val controller: SimoptAppController
) : JPanel(BorderLayout()) {

    private val recommendedModel = valueModel()
    private val bestObservedModel = valueModel()
    private val titledBorder = BorderFactory.createTitledBorder(LIVE_TITLE)
    private val tagLabel = note("")
    private val objectiveLabel = JLabel()
    private val intervalLabel = JLabel()
    private val bestObservedHeading = JLabel("Best observed, which differs").apply {
        font = font.deriveFont(Font.BOLD)
    }
    private val bestObservedObjectiveLabel = JLabel()
    private val recommendedScroll = scrolled(table(recommendedModel))
    private val bestObservedScroll = scrolled(table(bestObservedModel))
    private val emptyPlaceholder = JLabel("<html><i>No solution yet. Start the optimization.</i></html>").apply {
        foreground = GRAY
        font = font.deriveFont(Font.PLAIN, 12f)
        border = BorderFactory.createEmptyBorder(8, 8, 8, 8)
    }

    /** The iteration the shown result's run ended on, so its search best is not shown once the result is dropped. */
    private var resultIteration: Any? = null

    init {
        border = BorderFactory.createCompoundBorder(titledBorder, BorderFactory.createEmptyBorder(2, 6, 6, 6))
        controller.latestIteration.onEach { refresh() }.launchIn(controller.edtScope)
        controller.lastResult.onEach { refresh() }.launchIn(controller.edtScope)
        refresh()
    }

    /** The panel's title: the recommended solution after a run, the current best during one. */
    val title: String get() = titledBorder.title

    private fun refresh() {
        removeAll()
        val result = controller.lastResult.value
        val latest = controller.latestIteration.value
        if (result != null) {
            resultIteration = latest
            showRecommendation(result)
        } else {
            titledBorder.title = LIVE_TITLE
            val ofDroppedResult = latest != null && latest === resultIteration
            val inputs = if (ofDroppedResult) emptyMap() else latest?.bestInputs.orEmpty()
            if (inputs.isEmpty()) {
                add(emptyPlaceholder, BorderLayout.CENTER)
            } else {
                fill(recommendedModel, inputs)
                add(recommendedScroll, BorderLayout.CENTER)
            }
        }
        revalidate()
        repaint()
    }

    private fun showRecommendation(result: RunResult.OptimizationCompleted) {
        titledBorder.title = RECOMMENDED_TITLE
        val recommended = result.recommendedSolution
        val interval = result.recommendedSolutionInterval
        fill(recommendedModel, recommended.inputMap)
        tagLabel.text = if (result.algorithm == SolverAlgorithm.ISC && interval != null) "ISC clean-up winner" else ""
        objectiveLabel.text = "Estimated objective: ${format(recommended.estimatedObjFncValue)}"
        intervalLabel.text = interval?.let { "Confidence interval: ${format(it.lowerLimit)} to ${format(it.upperLimit)}" }
            .orEmpty()
        val stack = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            if (tagLabel.text.isNotEmpty()) addLeft(tagLabel)
            addLeft(recommendedScroll)
            addLeft(objectiveLabel)
            if (intervalLabel.text.isNotEmpty()) addLeft(intervalLabel)
            if (result.recommendationDiffers) {
                val best = result.bestSolution.bestSolutionSoFar
                fill(bestObservedModel, best.inputMap)
                bestObservedObjectiveLabel.text = "Estimated objective: ${format(best.estimatedObjFncValue)}"
                add(Box.createVerticalStrut(8))
                addLeft(bestObservedHeading)
                addLeft(bestObservedScroll)
                addLeft(bestObservedObjectiveLabel)
            }
        }
        add(stack, BorderLayout.CENTER)
    }

    private fun JPanel.addLeft(component: JComponent) {
        component.alignmentX = Component.LEFT_ALIGNMENT
        add(component)
    }

    private fun fill(model: DefaultTableModel, inputs: Map<String, Double>) {
        model.rowCount = 0
        for ((name, value) in inputs.entries.sortedBy { it.key }) model.addRow(arrayOf<Any?>(name, value))
    }

    private fun valueModel() = object : DefaultTableModel(arrayOf("Decision variable", "Value"), 0) {
        override fun isCellEditable(row: Int, column: Int) = false
        override fun getColumnClass(columnIndex: Int): Class<*> =
            if (columnIndex == 1) java.lang.Double::class.java else String::class.java
    }

    private fun table(model: DefaultTableModel) = JTable(model).apply {
        autoCreateRowSorter = true
        fillsViewportHeight = true
        rowHeight = 22
        showVerticalLines = true
        showHorizontalLines = true
        gridColor = Color(0xEC, 0xEC, 0xEC)
        font = font.deriveFont(Font.PLAIN, 12f)
        // Sorted by name, so the order does not depend on the map's.
        (rowSorter as? TableRowSorter<*>)?.sortKeys = listOf(RowSorter.SortKey(0, SortOrder.ASCENDING))
        columnModel.getColumn(0).preferredWidth = 220
        columnModel.getColumn(1).preferredWidth = 120
        // A nominated decision variable shows its catalog display name, with its unit as a tooltip.
        columnModel.getColumn(0).cellRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                t: JTable, value: Any?, sel: Boolean, focus: Boolean, row: Int, col: Int
            ): Component {
                super.getTableCellRendererComponent(t, value, sel, focus, row, col)
                val key = value as? String
                val input = key?.let { k ->
                    controller.currentModelDescriptor.value?.catalog?.nominatedInputs?.firstOrNull { it.key == k }
                }
                if (!input?.displayName.isNullOrBlank()) text = "$key   (${input!!.displayName})"
                toolTipText = CatalogLabels.tooltip(input)
                return this
            }
        }
        ToolTipManager.sharedInstance().registerComponent(this)
    }

    private fun scrolled(table: JTable) = JScrollPane(table).apply {
        preferredSize = Dimension(360, 120)
        border = BorderFactory.createEmptyBorder()
    }

    private fun note(text: String) = JLabel(text).apply {
        foreground = GRAY
        font = font.deriveFont(Font.ITALIC, 11f)
    }

    private fun format(value: Double): String = "%.4g".format(value)

    private companion object {
        const val LIVE_TITLE = "Current Best Solution"
        const val RECOMMENDED_TITLE = "Recommended Solution"
        val GRAY = Color(0x77, 0x77, 0x77)
    }
}
