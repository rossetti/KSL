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

package ksl.service.capability.fit

import ksl.app.dist.catalog.FittingCatalog
import ksl.app.dist.config.DataSourceReference
import ksl.app.dist.config.DistributionKind
import ksl.app.dist.config.FitConfiguration
import ksl.app.dist.config.FitConfigurationJson
import ksl.app.document.Decoded
import ksl.app.dist.config.FitConfigurationDocuments
import ksl.app.dist.validation.FitConfigurationValidator
import ksl.app.validation.ValidationResult
import ksl.service.store.ResultStore

/**
 * The fit capability's service-side document surface: reading a document given as text, the content key a fit
 * result is stored under, and a ready-to-edit scaffold. The document's codecs, decoder and validator are in KSLApp, beside the document
 * (`FitConfigurationJson`, `FitConfigurationDocuments`, [FitConfigurationValidator]); [decode], [check] and
 * [validateDocument] read a document given as text through them for the servers.
 */
object FitDocuments {

    /** The content key the result is cached under (the document is the request). */
    fun key(config: FitConfiguration): String = ResultStore.sha256("fit:" + FitConfigurationJson.encode(config))

    /** The fit document in [text], or why it does not read. */
    fun decode(text: String): Decoded<FitConfiguration> = FitConfigurationDocuments.decode(text)

    /** The fit document in [text] read and validated: [Decoded.Invalid] when it fails either. */
    fun check(text: String): Decoded<FitConfiguration> = FitConfigurationDocuments.decodeAndValidate(text)

    /**
     * The fit document in [text] validated: [Decoded.Invalid] when the text does not read, otherwise the whole
     * validation result, warnings included.
     */
    fun validateDocument(text: String): Decoded<ValidationResult> =
        decode(text).map { FitConfigurationValidator.validate(it) }

    /**
     * A ready-to-edit fit scaffold for [kind]: an inline data source the author
     * fills with observations, plus the catalog-default estimators (and scoring
     * models, for the continuous path). Edit the `dataset` values and submit.
     */
    fun template(kind: DistributionKind = DistributionKind.CONTINUOUS): FitConfiguration =
        FitConfiguration(
            dataSource = DataSourceReference.Inline(mapOf("dataset" to DoubleArray(0))),
            kind = kind,
            estimatorIds = FittingCatalog.defaultEstimatorIds(kind),
            scoringModelIds = if (kind == DistributionKind.CONTINUOUS) FittingCatalog.defaultScoringModelIds() else emptySet(),
        )
}
