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

import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.request.path
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import ksl.app.dist.catalog.FittingCatalog
import ksl.app.dist.config.DataSourceReference
import ksl.app.dist.config.DistributionKind
import ksl.app.dist.config.FitConfiguration
import ksl.app.dist.config.FitConfigurationJson
import ksl.app.dist.config.FitSpec
import ksl.app.dist.result.FitResultData
import ksl.app.dist.session.FitResult
import ksl.service.capability.fit.FitDocuments
import ksl.service.preview.DocumentPreview
import ksl.service.store.ResultKind
import ksl.service.store.ResultStore

// The fitting operations of the REST service, with the helpers only they use.

/** Canonical FitConfiguration + its dataset/estimator counts. */
fun KslRestService.previewFitDocument(documentText: String): JsonObject = DocumentPreview.fit(documentText).orThrow()

/** The flat fit path: builds a FitConfiguration from data, runs it cached, returns the full result. */
suspend fun KslRestService.fit(data: DoubleArray, name: String, kind: DistributionKind): FitResultData {
    val config = FitConfiguration(
        dataSource = DataSourceReference.Inline(mapOf(name to data)),
        kind = kind,
        estimatorIds = FittingCatalog.defaultEstimatorIds(kind),
        scoringModelIds = if (kind == DistributionKind.CONTINUOUS) FittingCatalog.defaultScoringModelIds() else emptySet(),
    )
    return json.decodeFromJsonElement(FitResultData.serializer(), runFit(config).stored.payload)
}

/** A ready-to-edit FitConfiguration scaffold (JSON) for a kind. */
fun KslRestService.fitTemplateDocument(kind: DistributionKind): String =
    FitConfigurationJson.encode(FitDocuments.template(kind))

/** Validates a FitConfiguration document; throws [InvalidDocumentException] if it does not read. */
fun KslRestService.validateFitDocument(documentText: String): ValidationReport =
    FitDocuments.validateDocument(documentText).orThrow().toReport()

/**
 * Document-centric fit: decodes, validates, and runs a complete
 * [FitConfiguration] document (any data source). The result is cached and
 * retained for projection; a compact [FitCard] is returned. Throws
 * [InvalidDocumentException] when the document does not read or does not validate (→ 400).
 */
suspend fun KslRestService.submitFitDocument(documentText: String): FitCard {
    val config = FitDocuments.check(documentText).orThrow()
    val cached = runFit(config)
    val payload = cached.stored.payload.jsonObject
    return FitCard(
        resultId = cached.stored.resultId,
        cached = cached.fromCache,
        datasetName = payload["datasetName"]?.jsonPrimitive?.contentOrNull,
        recommended = payload["recommendedFamilyId"]?.jsonPrimitive?.contentOrNull,
        fitCount = payload["fits"]?.jsonArray?.size ?: 0,
    )
}

/** Runs a single fit through the ResultStore (cache-on-miss), keyed by the document. */
private suspend fun KslRestService.runFit(config: FitConfiguration) =
    resultStore.cachedRun(
        key = FitDocuments.key(config),
        kind = ResultKind.FIT,
        request = json.parseToJsonElement(FitConfigurationJson.encode(config)),
        useCache = true,
    ) {
        when (val result = fitService.submit(FitSpec.Single(config)).result.await()) {
            is FitResult.Completed -> json.encodeToJsonElement(FitResultData.serializer(), result.report)
            is FitResult.Failed -> throw IllegalStateException(result.error.message)
            is FitResult.Cancelled -> throw IllegalStateException("fit cancelled: ${result.reason}")
            is FitResult.BatchCompleted -> throw IllegalStateException("unexpected batch result")
        }
    }

// ----- multi-objective decision studies -----
