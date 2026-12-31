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
import ksl.app.config.RunConfigurationJson
import ksl.service.store.ResultStore

/**
 * The rules for incremental replications: a single-scenario [RunConfiguration] whose replication count grew over a
 * stored shorter run of the same *identity* (the document minus its replication count) runs only the missing
 * `M − N` replications, resetting the streams and advancing `N` substreams so they reproduce replications `N+1`
 * to `M`, and [IncrementalCombine] combines the two exactly: the result equals a monolithic M-replication run
 * (shown by `IncrementalEquivalenceTest`). [RunApplicationService] plans and runs the top-up.
 *
 * Gated to the cases where that equivalence holds: a single scenario with an
 * explicit replication count, default sub-stream advancement, no antithetic
 * variates, and no pre-run stream advance in the original request.
 */
object IncrementalRunCache {

    /** The replication count an incremental decision keys on, or null if not explicit. */
    fun replications(config: RunConfiguration): Int? =
        config.scenarios.singleOrNull()?.runOverrides?.numberOfReplications

    /** Whether [config] is shaped so an incremental top-up is sound (see class KDoc). */
    fun eligible(config: RunConfiguration): Boolean {
        val overrides = config.scenarios.singleOrNull()?.runOverrides ?: return false
        if (overrides.numberOfReplications == null) return false
        if (overrides.antitheticOption == true) return false
        if (overrides.advanceNextSubStreamOption == false) return false
        if ((overrides.numberOfStreamAdvancesPriorToRunning ?: 0L) != 0L) return false
        return true
    }

    /** The run-identity key: the document with replication count (and any pre-advance) normalized out. */
    fun runIdentity(config: RunConfiguration, versionSalt: String = ""): String {
        val scenario = config.scenarios.single()
        val normalized = scenario.runOverrides!!.copy(
            numberOfReplications = null,
            numberOfStreamAdvancesPriorToRunning = null,
        )
        val doc = config.copy(scenarios = listOf(scenario.copy(runOverrides = normalized)))
        return ResultStore.sha256("$versionSalt|run-identity:" + RunConfigurationJson.encode(doc))
    }

    /** The document that runs only reps `cachedReps+1..M`, reproducing them via a stream advance. */
    fun topUpConfig(config: RunConfiguration, cachedReps: Int): RunConfiguration {
        val scenario = config.scenarios.single()
        val overrides = scenario.runOverrides!!
        val topUp = overrides.copy(
            numberOfReplications = overrides.numberOfReplications!! - cachedReps,
            resetStartStreamOption = true,
            advanceNextSubStreamOption = true,
            numberOfStreamAdvancesPriorToRunning = cachedReps.toLong(),
        )
        return config.copy(scenarios = listOf(scenario.copy(runOverrides = topUp)))
    }
}
