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

package ksl.service.capability

import ksl.app.config.ModelReference
import ksl.app.config.experiment.ControlBinding
import ksl.app.config.experiment.DesignSpec
import ksl.app.config.experiment.ExperimentConfiguration
import ksl.app.config.experiment.FactorSpec
import ksl.app.config.experiment.ReplicationSpec
import ksl.app.dist.config.DataSourceReference
import ksl.app.dist.config.DistributionKind
import ksl.app.dist.config.FitConfiguration
import ksl.service.capability.fit.FitDocuments
import ksl.service.capability.run.ExperimentDocuments
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The fit and experiment result keys hash each document's encoded JSON, so a change to that encoding changes every
 * stored result's key and empties the cache. These keys of two fixed documents are pinned: they must not move when
 * the codecs move or are rewritten.
 */
class ResultKeyStabilityTest {

    private val fit = FitConfiguration(
        dataSource = DataSourceReference.Inline(mapOf("dataset" to doubleArrayOf(145.0, 170.0, 210.0, 160.0, 235.0))),
        kind = DistributionKind.CONTINUOUS,
        estimatorIds = setOf("exponential", "gamma"),
        scoringModelIds = setOf("KS"),
    )

    private val experiment = ExperimentConfiguration(
        modelReference = ModelReference.ByProviderId("MM1"),
        factors = listOf(
            FactorSpec(name = "a", levels = listOf(1.0, 2.0), binding = ControlBinding.Control("a")),
            FactorSpec(name = "b", levels = listOf(3.0, 4.0), binding = ControlBinding.Control("b")),
        ),
        designSpec = DesignSpec.TwoLevelFactorial(),
        replications = ReplicationSpec.Uniform(10),
    )

    @Test
    @DisplayName("A fixed fit document keeps its result key")
    fun fitKeyIsStable() {
        assertEquals(PINNED_FIT, FitDocuments.key(fit))
    }

    @Test
    @DisplayName("A fixed experiment document keeps its result key, with and without a version salt")
    fun experimentKeyIsStable() {
        assertEquals(PINNED_EXPERIMENT, ExperimentDocuments.key(experiment))
        assertEquals(PINNED_EXPERIMENT_SALTED, ExperimentDocuments.key(experiment, versionSalt = "v1"))
    }

    private companion object {
        const val PINNED_FIT = "4b50ae41d6966dfbd3432a7ffe2b99709d504188955b095769e1024a3ab49301"
        const val PINNED_EXPERIMENT = "d51539a66a0a28fac79b73a824f5191241a9cf29066d57c0d1e954836e19e43d"
        const val PINNED_EXPERIMENT_SALTED = "9a2a5c840c6f9e3fa436b2fcf2893dd5b3922bb179209d902f2420b6244ae322"
    }
}
