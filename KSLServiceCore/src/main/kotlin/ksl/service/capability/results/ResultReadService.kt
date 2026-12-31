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

package ksl.service.capability.results

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import ksl.app.config.ReportFormat
import ksl.service.capability.dbanalysis.DEFAULT_VIEW_ROW_LIMIT
import ksl.service.capability.dbanalysis.DbExportFormat
import ksl.service.capability.dbanalysis.DbQueryResult
import ksl.service.capability.dbanalysis.DbReportResult
import ksl.service.capability.dbanalysis.DbStatusDto
import ksl.service.capability.dbanalysis.ExperimentInfoDto
import ksl.service.capability.dbanalysis.NO_DATABASE_MESSAGE
import ksl.service.capability.dbanalysis.ResultDatabaseService
import ksl.service.capability.run.dto.RunResultDto
import ksl.service.capability.run.holdsServableResult
import ksl.service.store.ArtifactStore
import ksl.service.store.ResultKind
import ksl.service.store.ResultStore
import ksl.service.store.StoredResult
import ksl.utilities.io.report.extensions.MCBDirection
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * What a read of a stored result found: the value, or which part was missing. Each case carries the message both
 * servers give for it.
 */
sealed interface ResultRead<out T> {

    /** The value read. */
    data class Found<T>(val value: T) : ResultRead<T>

    /** A case in which nothing was read, with the message that says why. */
    sealed interface Missing : ResultRead<Nothing> {
        val message: String
    }

    /** No result with this id is stored. */
    data class UnknownResult(val resultId: String) : Missing {
        override val message: String get() = "no retained result '$resultId'"
    }

    /** The result holds no response of this name. */
    data class NoSuchResponse(val resultId: String, val name: String) : Missing {
        override val message: String get() = "no response '$name' in result '$resultId'"
    }

    /** The result is not a batch, so it has no design points. */
    data class NotABatch(val resultId: String) : Missing {
        override val message: String get() = "result '$resultId' is not a batch"
    }

    /** The batch has no design point at this index; [size] is how many it has. */
    data class OutOfRange(val index: Int, val size: Int) : Missing {
        override val message: String get() = "design-point index $index out of range (0..${size - 1})"
    }
}

/** One stored result as the listing shows it: its kind, whether it succeeded, and its artifact names. */
data class ResultListing(val resultId: String, val kind: ResultKind, val succeeded: Boolean, val artifacts: List<String>)

/** The outcome of opening a database the server did not produce. */
sealed interface ExternalOpen {

    /** Opened: [resultId] names it to every database read; [database] is the database's own path. */
    data class Opened(val resultId: String, val database: Path, val experiments: List<ExperimentInfoDto>) : ExternalOpen

    /** Not opened, with the reason. */
    data class NotOpened(val reason: String) : ExternalOpen
}

/**
 * Reads stored results and their databases for both servers: stored payloads and the responses and design points
 * in them, the listing of stored results, and every database query and report, keyed by result id.
 *
 * A result's database is the one under its output folder, or, for an id [openExternal] returned, that database.
 * A database summary or comparison of a stored batch with no database answers from the batch itself. A database
 * read of an id that is neither stored nor opened reads as [ResultDatabaseService]'s no-database case;
 * [isKnown] tells the two apart, and each server words the two cases for its own clients.
 *
 * Opened external databases are kept in memory for the life of the service.
 */
class ResultReadService(
    private val resultStore: ResultStore,
    private val artifactStore: ArtifactStore,
    private val resultDb: ResultDatabaseService = ResultDatabaseService(),
    private val json: Json = Json { ignoreUnknownKeys = true; allowSpecialFloatingPointValues = true },
) {

    /** Opened external databases: result id to the database's own path. */
    private val myExternalDatabases = ConcurrentHashMap<String, Path>()

    // ----- stored payloads -----

    /** The stored result, or null when none is stored under [resultId]. */
    fun stored(resultId: String): StoredResult? = resultStore.get(resultId)

    /** Every stored result, as the listing shows it. */
    fun results(): List<ResultListing> = resultStore.allIds().mapNotNull { id ->
        resultStore.get(id)?.let { stored ->
            ResultListing(id, stored.kind, stored.holdsServableResult(), artifactStore.list(id).map { it.name })
        }
    }

    /** The stored payload, narrowed to the top-level [fields] when any are named. */
    fun payload(resultId: String, fields: Set<String> = emptySet()): ResultRead<JsonObject> {
        val payload = payloadOf(resultId) ?: return ResultRead.UnknownResult(resultId)
        if (fields.isEmpty()) return ResultRead.Found(payload)
        return ResultRead.Found(buildJsonObject { payload.forEach { (k, v) -> if (k in fields) put(k, v) } })
    }

    /** The names of the responses in the result: a single run's, or a batch's first item's. */
    fun responseNames(resultId: String): ResultRead<List<String>> {
        val payload = payloadOf(resultId) ?: return ResultRead.UnknownResult(resultId)
        return ResultRead.Found(responsesOf(payload).mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull })
    }

    /** One response's statistics, from a single run or a batch's first item. */
    fun response(resultId: String, name: String): ResultRead<JsonObject> {
        val payload = payloadOf(resultId) ?: return ResultRead.UnknownResult(resultId)
        val match = responsesOf(payload).firstOrNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull == name }
            ?: return ResultRead.NoSuchResponse(resultId, name)
        return ResultRead.Found(match.jsonObject)
    }

    /** One design point (a batch item) by its index. */
    fun designPoint(resultId: String, index: Int): ResultRead<JsonObject> {
        val payload = payloadOf(resultId) ?: return ResultRead.UnknownResult(resultId)
        val items = payload["items"]?.jsonArray ?: return ResultRead.NotABatch(resultId)
        if (index !in items.indices) return ResultRead.OutOfRange(index, items.size)
        return ResultRead.Found(items[index].jsonObject)
    }

    private fun payloadOf(resultId: String): JsonObject? = resultStore.get(resultId)?.payload as? JsonObject

    /** The response array of a completed run, or of the first item of a batch. */
    private fun responsesOf(payload: JsonObject): List<JsonElement> =
        when (payload["type"]?.jsonPrimitive?.contentOrNull) {
            "completed" -> payload["responses"]?.jsonArray?.toList() ?: emptyList()
            "batch" -> payload["items"]?.jsonArray?.firstOrNull()?.jsonObject?.get("responses")?.jsonArray?.toList()
                ?: emptyList()
            else -> emptyList()
        }

    // ----- which database -----

    /** True when [resultId] is a stored result or an opened external database. */
    fun isKnown(resultId: String): Boolean = myExternalDatabases.containsKey(resultId) || resultStore.get(resultId) != null

    /**
     * Opens a KSL database the server did not produce: a SQLite or H2 file, a Derby directory, or a directory
     * holding a SQLite or H2 file, named by [pathText]. Opening checks the schema. The returned id, made from the
     * database's path, names it to every database read. Messages quote [pathText] as it was given.
     */
    fun openExternal(pathText: String): ExternalOpen {
        val path = pathText
        val absolute = try {
            Path.of(pathText).toAbsolutePath().normalize()
        } catch (e: Exception) {
            return ExternalOpen.NotOpened("invalid path '$pathText': ${e.message}")
        }
        if (!Files.exists(absolute)) return ExternalOpen.NotOpened("no database found at '$path'")
        val database = resultDb.databaseAt(absolute)?.toAbsolutePath()?.normalize()
            ?: return ExternalOpen.NotOpened(
                "no KSL database found at '$path'; pass a SQLite or H2 database file, a Derby database " +
                    "directory, or a directory holding a SQLite or H2 file",
            )
        val experiments = try {
            resultDb.experiments(database)
        } catch (e: IllegalStateException) {
            // an H2 file another program holds open, or a file the engine cannot open as it stands
            return ExternalOpen.NotOpened("'$path' could not be opened: ${e.message}")
        } catch (e: Exception) {
            return ExternalOpen.NotOpened("'$path' is not a readable KSL database: ${e.message}")
        } ?: return ExternalOpen.NotOpened("no KSL database found at '$path'")
        val resultId = "external-" + ResultStore.sha256(database.toString()).take(16)
        myExternalDatabases[resultId] = database
        return ExternalOpen.Opened(resultId, database, experiments)
    }

    private fun location(resultId: String): Path = myExternalDatabases[resultId] ?: artifactStore.outputDirFor(resultId)

    /** The stored result decoded as a batch, with its per-replication values when [withObservations]. */
    private fun retainedBatch(resultId: String, withObservations: Boolean): RunResultDto.BatchCompleted? {
        if (myExternalDatabases.containsKey(resultId)) return null
        val payload = (if (withObservations) resultStore.payloadWithObservations(resultId) else resultStore.get(resultId)?.payload)
            ?: return null
        return runCatching { json.decodeFromJsonElement(RunResultDto.serializer(), payload) }.getOrNull()
            as? RunResultDto.BatchCompleted
    }

    // ----- database reads -----

    /** Whether the result has an analyzable database, with guidance when it does not. */
    fun dbStatus(resultId: String): DbStatusDto = resultDb.status(location(resultId))

    /** The experiments in the result's database, or null when it has none. */
    fun dbExperiments(resultId: String): List<ExperimentInfoDto>? = resultDb.experiments(location(resultId))

    /** Across-replication statistics for [experimentName]; a stored batch with no database answers from itself. */
    fun dbSummary(resultId: String, experimentName: String): DbQueryResult =
        resultDb.summary(location(resultId), experimentName) { retainedBatch(resultId, withObservations = false) }

    /** Multiple-comparison analysis of [responseName]; a stored batch with no database answers from its values. */
    fun dbCompare(
        resultId: String,
        responseName: String,
        experimentNames: List<String>? = null,
        delta: Double = 0.0,
        level: Double = 0.95,
    ): DbQueryResult =
        resultDb.compare(location(resultId), responseName, experimentNames, delta, level) {
            retainedBatch(resultId, withObservations = true)
        }

    /** The statistical views available, or null when the result has no database. */
    fun dbViewNames(resultId: String): List<String>? = resultDb.viewNames(location(resultId))

    /** A named statistical view as a JSON envelope. */
    fun dbView(resultId: String, viewName: String, experiment: String? = null, limit: Int = DEFAULT_VIEW_ROW_LIMIT): DbQueryResult =
        resultDb.viewJson(location(resultId), viewName, experiment, limit)

    /** Renders a comparison (MCB) report, for [direction], into the result's artifacts. */
    fun dbCompareReport(
        resultId: String,
        responseName: String,
        experimentNames: List<String>? = null,
        delta: Double = 0.0,
        level: Double = 0.95,
        formats: Set<ReportFormat> = setOf(ReportFormat.HTML),
        direction: MCBDirection = MCBDirection.BOTH,
    ): DbReportResult =
        resultDb.renderComparisonReport(
            location(resultId), artifactStore.dirFor(resultId),
            responseName, experimentNames, delta, level, formats, direction,
        )

    /** Renders a single-experiment summary report into the result's artifacts. */
    fun dbSummaryReport(
        resultId: String,
        experimentName: String,
        level: Double = 0.95,
        showPlots: Boolean = true,
        formats: Set<ReportFormat> = setOf(ReportFormat.HTML),
    ): DbReportResult =
        resultDb.renderExperimentSummaryReport(
            location(resultId), artifactStore.dirFor(resultId), experimentName, level, showPlots, formats,
        )

    /** Renders a designed experiment's factor-effects regression report into the result's artifacts. */
    fun dbRegressionReport(
        resultId: String,
        responseName: String,
        effects: List<String>,
        interactions: List<List<String>> = emptyList(),
        coded: Boolean = true,
        level: Double = 0.95,
    ): DbReportResult =
        resultDb.renderExperimentRegressionReport(
            location(resultId), artifactStore.dirFor(resultId),
            responseName, effects, interactions, coded, intercept = true, level,
        )

    /** Exports the result's database into its artifacts. */
    fun dbExport(resultId: String, format: DbExportFormat): DbReportResult =
        resultDb.exportDatabase(location(resultId), artifactStore.dirFor(resultId), format)

    companion object {
        /**
         * The comparison direction named by [text], or null when it names none. Accepts MAX, LARGER and
         * LARGER_IS_BETTER; MIN, SMALLER and SMALLER_IS_BETTER; and BOTH, in any case. No text is BOTH.
         */
        fun directionOf(text: String?): MCBDirection? = when (text?.uppercase()) {
            null, "BOTH" -> MCBDirection.BOTH
            "MAX", "LARGER", "LARGER_IS_BETTER" -> MCBDirection.MAX
            "MIN", "SMALLER", "SMALLER_IS_BETTER" -> MCBDirection.MIN
            else -> null
        }
    }
}
