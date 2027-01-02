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

package ksl.server.rest

import kotlinx.serialization.json.JsonObject
import ksl.app.config.optimization.OptimizationInputSpec
import ksl.service.capability.run.RunWork
import ksl.service.job.JobManager
import ksl.service.preview.DocumentPreview
import ksl.simopt.solvers.SolverAlgorithm

// The optimization operations of the REST service, with the helpers only they use.

/** Validates an OptimizationRunConfiguration document; throws [InvalidDocumentException] if it does not read. */
fun KslRestService.validateOptimizationDocument(documentText: String): ValidationReport =
    runApp.validateOptimizationDocument(documentText).orThrow().toReport()

/** Document-centric submit for a complete optimization document, as [submitRunDocument] describes. */
fun KslRestService.submitOptimizationDocument(documentText: String): RunSubmission =
    accepted(runApp.submitOptimizationDocument(documentText, useCache = true))

/**
 * Registers an optimization run in the same run JobManager; returns its job
 * id. Progress and result are then available via the `/runs/{id}/...`
 * endpoints (an optimization is just another job on the run spine).
 */
fun KslRestService.submitOptimization(
    modelId: String,
    objectiveResponse: String,
    inputs: List<OptimizationInputSpec>,
    maxIterations: Int,
    replicationsPerEvaluation: Int,
    maximize: Boolean,
    algorithm: SolverAlgorithm = SolverAlgorithm.STOCHASTIC_HILL_CLIMBING,
): RunSubmission {
    val config = runService.optimizationRunConfig(
        modelId, objectiveResponse, inputs, maxIterations, replicationsPerEvaluation, maximize, algorithm,
    )
    return accept(RunWork.Optimization(config))
}

/** Canonical OptimizationRunConfiguration + its iteration/replication budget. */
fun KslRestService.previewOptimizationDocument(documentText: String): JsonObject = DocumentPreview.optimization(documentText).orThrow()
