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

import java.nio.file.Path
import kotlinx.serialization.json.JsonObject
import ksl.app.config.ReportFormat
import ksl.service.capability.dbanalysis.DEFAULT_VIEW_ROW_LIMIT
import ksl.service.capability.dbanalysis.DbExportFormat
import ksl.service.capability.dbanalysis.DbQueryResult
import ksl.service.capability.dbanalysis.DbReportResult
import ksl.service.capability.dbanalysis.DbStatusDto
import ksl.service.capability.dbanalysis.ExperimentInfoDto
import ksl.service.capability.dbanalysis.NO_DATABASE_MESSAGE
import ksl.service.capability.results.ResultRead
import ksl.service.capability.run.dto.ArtifactRef
import ksl.utilities.io.report.extensions.MCBDirection

// The results and databases operations of the REST service, with the helpers only they use.

/** The artifacts (rendered reports, plot images, exports) retained for a result. */
fun KslRestService.artifacts(resultId: String): List<ArtifactRef> = artifactStore.list(resultId)

/** Resolves one artifact file by name within a result, or null if absent / escaping the dir. */
fun KslRestService.artifactFile(resultId: String, name: String): Path? = artifactStore.resolve(resultId, name)

// ----- stored results and their databases, read through the shared read service -----

/** Whether the result has an analyzable database (always succeeds). */
fun KslRestService.dbStatus(resultId: String): DbStatusDto = results.dbStatus(resultId)

/** The experiments in the result's database, or null when there is none. */
fun KslRestService.dbExperiments(resultId: String): List<ExperimentInfoDto>? = results.dbExperiments(resultId)

/** Across-replication summary statistics for one experiment as JSON; a batch with no database answers from itself. */
fun KslRestService.dbSummary(resultId: String, experimentName: String): DbQueryResult = results.dbSummary(resultId, experimentName)

/** Multiple-comparison analysis of a response as JSON; a batch with no database answers from its values. */
fun KslRestService.dbCompare(
    resultId: String,
    responseName: String,
    experimentNames: List<String>?,
    delta: Double,
    level: Double,
): DbQueryResult = results.dbCompare(resultId, responseName, experimentNames, delta, level)

/** Renders a comparison (MCB) report, for [direction], into the result's artifact dir. */
fun KslRestService.dbCompareReport(
    resultId: String,
    responseName: String,
    experimentNames: List<String>?,
    delta: Double,
    level: Double,
    formats: Set<ReportFormat>,
    direction: MCBDirection = MCBDirection.BOTH,
): DbReportResult = results.dbCompareReport(resultId, responseName, experimentNames, delta, level, formats, direction)

/** Exports the result's database into its artifact dir. */
fun KslRestService.dbExport(resultId: String, format: DbExportFormat): DbReportResult = results.dbExport(resultId, format)

/** The statistical-view names available for the result's database, or null when there is none. */
fun KslRestService.dbViewNames(resultId: String): List<String>? = results.dbViewNames(resultId)

/** A named statistical view as a JSON envelope. */
fun KslRestService.dbView(resultId: String, viewName: String, experiment: String?, limit: Int?): DbQueryResult =
    results.dbView(resultId, viewName, experiment, limit ?: DEFAULT_VIEW_ROW_LIMIT)

/** Renders a single-experiment summary report into the result's artifact dir. */
fun KslRestService.dbSummaryReport(
    resultId: String,
    experimentName: String,
    level: Double,
    showPlots: Boolean,
    formats: Set<ReportFormat>,
): DbReportResult = results.dbSummaryReport(resultId, experimentName, level, showPlots, formats)

/** Why a database read found no database: the result has none, or no such result is known. */
fun KslRestService.noDatabaseMessage(resultId: String): String =
    if (results.isKnown(resultId)) {
        NO_DATABASE_MESSAGE
    } else {
        "No result '$resultId' is known to this server, so there is no database to analyze. Check the " +
            "resultId: a submission returns it as 'resultId'. Re-running with the database enabled will not " +
            "help if the id is wrong."
    }

/** A retained result's payload, optionally narrowed to [fields] (the REST `?fields=` projection). */
fun KslRestService.storedResult(resultId: String, fields: Set<String> = emptySet()): ResultRead<JsonObject> =
    results.payload(resultId, fields)

/** The response names in a retained result. */
fun KslRestService.storedResponseNames(resultId: String): ResultRead<List<String>> = results.responseNames(resultId)

/** One response's statistics from a retained result. */
fun KslRestService.storedResponse(resultId: String, name: String): ResultRead<JsonObject> = results.response(resultId, name)

/** One design-point/scenario result from a retained batch. */
fun KslRestService.storedDesignPoint(resultId: String, index: Int): ResultRead<JsonObject> = results.designPoint(resultId, index)
