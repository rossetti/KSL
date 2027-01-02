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
import ksl.app.validation.ValidationFeedbackBus
import ksl.simopt.solvers.SolverAlgorithm
import javax.swing.JCheckBox

/**
 * The ISC card: the replications per evaluation, whether to skip the global phase and the global budget, with the
 * indifference zones and the two replication caps under Advanced. A blank global budget sets no budget rule, a blank
 * deltaC takes the problem's indifference zone, and a blank deltaL takes deltaC. The global budget, in replications,
 * is enabled and read only while the global phase runs.
 */
class IscEditor(errors: ValidationFeedbackBus, scope: CoroutineScope) :
    SolverSpecEditor<SolverSpec.Isc>(SolverAlgorithm.ISC, SolverSpec.Isc::class, errors, scope) {

    private val replicationsField = committedField()
    private val skipGlobalBox: JCheckBox = committedCheckBox("Skip the global phase") {
        globalBudgetField.isEnabled = !skipGlobalBox.isSelected
        fieldsChanged()
    }
    private val globalBudgetField = committedField()
    private val deltaCField = committedField()
    private val deltaLField = committedField()
    private val localCapField = committedField()
    private val cleanUpCapField = committedField()

    init {
        layOut(
            stacked(
                form(Triple("Replications/eval:", marked(replicationsField, "replicationsPerEvaluation"), null)),
                form(Triple("", skipGlobalBox, null)),
                form(Triple("Global budget:", marked(globalBudgetField, "globalBudget"), "(replications; blank = none)"))
            ),
            form(
                Triple("deltaC:", marked(deltaCField, "deltaC"), "(blank = the problem's indifference zone)"),
                Triple("deltaL:", marked(deltaLField, "deltaL"), "(blank = deltaC)"),
                Triple("Local phase cap:", marked(localCapField, "maxLocalPhaseReplications"), "(replications)"),
                Triple("Clean-up cap per system:", marked(cleanUpCapField, "maxCleanUpReplicationsPerSystem"), "(replications)")
            )
        )
    }

    override fun showSpec(spec: SolverSpec.Isc) {
        show(replicationsField, spec.replicationsPerEvaluation.toString())
        skipGlobalBox.isSelected = spec.skipGlobalPhase
        globalBudgetField.isEnabled = !spec.skipGlobalPhase
        show(globalBudgetField, spec.globalBudget?.toString().orEmpty())
        show(deltaCField, spec.deltaC?.toString().orEmpty())
        show(deltaLField, spec.deltaL?.toString().orEmpty())
        show(localCapField, spec.maxLocalPhaseReplications.toString())
        show(cleanUpCapField, spec.maxCleanUpReplicationsPerSystem.toString())
    }

    override fun readSpec(base: SolverSpec.Isc): SolverSpec.Isc? {
        val budget = when {
            skipGlobalBox.isSelected -> base.globalBudget
            globalBudgetField.text.isBlank() -> null
            else -> globalBudgetField.intValue() ?: return null
        }
        val deltaC = if (deltaCField.text.isBlank()) null else deltaCField.doubleValue() ?: return null
        val deltaL = if (deltaLField.text.isBlank()) null else deltaLField.doubleValue() ?: return null
        return base.copy(
            replicationsPerEvaluation = replicationsField.intValue() ?: return null,
            skipGlobalPhase = skipGlobalBox.isSelected,
            globalBudget = budget,
            deltaC = deltaC,
            deltaL = deltaL,
            maxLocalPhaseReplications = localCapField.intValue() ?: return null,
            maxCleanUpReplicationsPerSystem = cleanUpCapField.intValue() ?: return null
        )
    }

    override fun summary(): String {
        val spec = spec()
        return when {
            spec.skipGlobalPhase -> "global phase skipped"
            spec.globalBudget != null -> "global budget ${spec.globalBudget}"
            else -> "global phase without a budget"
        }
    }
}
