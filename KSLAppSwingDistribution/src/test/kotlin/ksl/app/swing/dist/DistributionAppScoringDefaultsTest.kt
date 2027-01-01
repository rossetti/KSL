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

package ksl.app.swing.dist

import kotlin.test.assertIs
import ksl.app.dist.config.AnalysisDatasetEntry
import ksl.app.dist.config.AnalysisDocument
import ksl.app.dist.config.AnalysisDocumentToml
import ksl.app.dist.config.DataSourceReference
import ksl.app.dist.config.DistributionKind
import ksl.app.dist.config.EvaluationMethod
import ksl.app.dist.config.FitConfiguration
import ksl.app.dist.config.NamedFitConfiguration
import ksl.app.dist.config.RankingMethod
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.DisplayName

class DistributionAppScoringDefaultsTest {

    @Test
    @DisplayName("a dataset ranks by Competition unless told otherwise, and a scoring reset returns it there")
    fun scoringResetReturnsToCompetition() {
        assertEquals(RankingMethod.COMPETITION, DatasetFitSettings().rankingMethod)
        val controller = DistributionAppController("DistScoringTest")
        try {
            val doc = AnalysisDocument(
                analysisName = "ranking",
                datasets = listOf(
                    AnalysisDatasetEntry(
                        NamedFitConfiguration(
                            "pasted",
                            FitConfiguration(
                                dataSource = DataSourceReference.Inline(mapOf("pasted" to doubleArrayOf(1.0, 2.0, 3.0, 4.0)))
                            )
                        )
                    )
                )
            )
            val path = Files.createTempDirectory("dist-ranking").resolve("in.toml")
            Files.writeString(path, AnalysisDocumentToml.encode(doc))
            val opened = assertIs<DocumentOpenResult.Opened>(controller.openDocument(path))
            assertTrue(opened.failures.isEmpty(), "open should not fail: ${opened.failures}")
            assertEquals(RankingMethod.COMPETITION, controller.settings.value.getValue("pasted").rankingMethod)

            controller.setScoringForAllOfKind(
                DistributionKind.CONTINUOUS,
                controller.settings.value.getValue("pasted").scoringModelIds,
                RankingMethod.ORDINAL,
                EvaluationMethod.RANKING
            )
            assertEquals(RankingMethod.ORDINAL, controller.settings.value.getValue("pasted").rankingMethod)
            controller.resetScoringForAll()
            assertEquals(RankingMethod.COMPETITION, controller.settings.value.getValue("pasted").rankingMethod)
            assertEquals(EvaluationMethod.SCORING, controller.settings.value.getValue("pasted").evaluationMethod)
        } finally {
            controller.dispose()
        }
    }
}
