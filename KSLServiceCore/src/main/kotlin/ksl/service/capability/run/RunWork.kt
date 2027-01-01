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

package ksl.service.capability.run

import ksl.app.config.RunConfiguration
import ksl.app.config.experiment.ExperimentConfiguration
import ksl.app.config.optimization.OptimizationRunConfiguration
import ksl.service.store.CachedResult

/**
 * One request for simulation work, as either server receives it. [RunApplicationService] computes each kind's
 * result key and stored kind, so a transport describes the work and never builds a key.
 */
sealed interface RunWork {

    /** A run document: a single run, a replication set or a scenario batch. A single run may top up a shorter one. */
    data class Run(val config: RunConfiguration) : RunWork

    /** An optimization document. */
    data class Optimization(val config: OptimizationRunConfiguration) : RunWork

    /** A designed-experiment document. Its `outputConfig.enableKSLDatabase` keeps the experiment's database. */
    data class ExperimentDocument(val config: ExperimentConfiguration) : RunWork

    /**
     * The flattened two-level factorial: a model, its factors and the replications per design point.
     *
     * @param enableKSLDatabase keeps each design point's results in a database beside the result
     */
    data class Experiment(
        val modelId: String,
        val factors: List<ExperimentFactorSpec>,
        val numRepsPerDesignPoint: Int?,
        val enableKSLDatabase: Boolean = false,
    ) : RunWork
}

/** The outcome of [RunApplicationService.run], the blocking form of a submission. */
sealed interface RunCompletion {

    /** A stored result, freshly computed or served from the cache. */
    data class Ready(val cached: CachedResult) : RunCompletion

    /** The job manager is at its concurrency [limit]; nothing ran. */
    data class AtCapacity(val limit: Int) : RunCompletion

    /** The work could not be submitted, with a diagnostic [message] and the [cause] when one was thrown. */
    data class Failed(val message: String, val cause: Throwable? = null) : RunCompletion

    /** The document given as text did not read or did not validate; nothing ran. */
    data class Invalid(val validation: ksl.app.validation.ValidationResult) : RunCompletion
}
