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

package ksl.service.capability.dbanalysis

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import ksl.service.capability.run.dto.ResponseStatDto
import ksl.service.capability.run.dto.RunResultDto
import ksl.app.results.EmbeddedDbFiles
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Stateless, by-result database analysis: given a run's server-owned output
 * directory, locate the KSL database it produced (when the run opted in via
 * `enableKSLDatabase`) and answer queries, opening read-only and closing per
 * call (no handle lifecycle, no leaked connections). Every query also takes the
 * path of a database itself (a SQLite or H2 file, or a Derby directory) in place
 * of a directory to search.
 *
 * A thin orchestrator over [DatabaseAnalysisService] — it adds only database
 * discovery and graceful absence; the experiment/response metadata and the
 * JSON projections come from that service unchanged. A run that produced no
 * database degrades to [DbQueryResult.NoDatabase] / `present = false`, never an
 * error.
 */
class ResultDatabaseService(
    private val analysis: DatabaseAnalysisService = DatabaseAnalysisService(),
) {

    /** The KSL database file under [outputDir] (recursive), or null if none: the first, by path, of the `.db`
     *  files that are SQLite or H2 databases by their content (`<name>.mv.db` for H2). An H2 trace file
     *  (`<name>.trace.db`) and other files that only carry the suffix are skipped. */
    fun locate(outputDir: Path): Path? {
        if (!Files.isDirectory(outputDir)) return null
        return Files.walk(outputDir).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".db") }
                .sorted()
                .filter { EmbeddedDbFiles.kindOf(it) in FILE_KINDS }
                .findFirst()
                .orElse(null)
        }
    }

    /** The database [location] names: [location] itself when it is a database (a SQLite or H2 file, or a Derby
     *  directory), otherwise the one [locate] finds under it; null when there is none. */
    fun databaseAt(location: Path): Path? =
        if (EmbeddedDbFiles.kindOf(location) != EmbeddedDbFiles.Kind.NONE) location else locate(location)

    /** Whether [location] has an analyzable database, with a guidance message
     *  when it does not, including when the database cannot be opened. Always succeeds. */
    fun status(location: Path): DbStatusDto {
        val db = databaseAt(location) ?: return DbStatusDto(false, 0, NO_DATABASE_MESSAGE)
        return try {
            withDatabase(db) { handle ->
                val count = analysis.listExperiments(handle).size
                DbStatusDto(true, count, "Database available ($count experiment(s)).")
            }
        } catch (e: Exception) {
            DbStatusDto(false, 0, "The database at $db could not be opened: ${e.message}")
        }
    }

    /** The experiments in the result's database, or null when there is none. */
    fun experiments(location: Path): List<ExperimentInfoDto>? {
        val db = databaseAt(location) ?: return null
        return withDatabase(db) { analysis.listExperiments(it) }
    }

    /**
     * Across-replication summary statistics for [experimentName] as JSON. With no database, the statistics of the
     * item of that name in [retainedBatch] (a stored batch's own across-replication statistics); with neither,
     * [DbQueryResult.NoDatabase].
     */
    fun summary(
        location: Path,
        experimentName: String,
        retainedBatch: () -> RunResultDto.BatchCompleted? = { null },
    ): DbQueryResult {
        val db = databaseAt(location)
        if (db != null) return withDatabase(db) { DbQueryResult.Json(analysis.acrossReplicationSummaryJson(it, experimentName)) }
        val item = retainedBatch()?.items?.firstOrNull { it.itemName == experimentName } ?: return DbQueryResult.NoDatabase
        return DbQueryResult.Json(summaryJson.encodeToString(ListSerializer(ResponseStatDto.serializer()), item.responses))
    }

    /** The named statistical views available, or null when the result has no database. */
    fun viewNames(location: Path): List<String>? {
        databaseAt(location) ?: return null
        return analysis.viewNames()
    }

    /** A named statistical view as JSON (row-capped envelope), or a graceful result. */
    fun viewJson(
        location: Path,
        viewName: String,
        experiment: String? = null,
        limit: Int = DEFAULT_VIEW_ROW_LIMIT,
    ): DbQueryResult {
        val db = databaseAt(location) ?: return DbQueryResult.NoDatabase
        return withDatabase(db) { analysis.viewJson(it, viewName, experiment, limit) }
    }

    /**
     * Multiple-comparison analysis of [responseName] as JSON, or a graceful [DbQueryResult.NoDatabase] /
     * [DbQueryResult.Invalid] when not analyzable. With no database, the same analysis runs on the per-replication
     * values of [retainedBatch] (a stored batch read with its observations).
     */
    fun compare(
        location: Path,
        responseName: String,
        experimentNames: List<String>? = null,
        delta: Double = 0.0,
        level: Double = 0.95,
        retainedBatch: () -> RunResultDto.BatchCompleted? = { null },
    ): DbQueryResult {
        val db = databaseAt(location)
        if (db != null) return withDatabase(db) { analysis.comparisonJson(it, responseName, experimentNames, delta, level) }
        // No database: run the same analyzer against the retained per-replication observations
        // (a headless batch rehydrated into a source), or degrade gracefully when there are none.
        // The source is built only here: rehydrating a large batch's values is costly, and with a
        // database it is never needed.
        return retainedBatch()?.let { RunResultComparisonSource.fromBatch(it) }
            ?.let { analysis.comparisonJson(it, responseName, experimentNames, delta, level) }
            ?: DbQueryResult.NoDatabase
    }

    /** Renders a comparison (MCB) report into [reportsDir], or a graceful result
     *  when there is no database / the request is not analyzable. */
    fun renderComparisonReport(
        location: Path,
        reportsDir: Path,
        responseName: String,
        experimentNames: List<String>? = null,
        delta: Double = 0.0,
        level: Double = 0.95,
        formats: Set<ksl.app.config.ReportFormat> = setOf(ksl.app.config.ReportFormat.HTML),
        direction: ksl.utilities.io.report.extensions.MCBDirection =
            ksl.utilities.io.report.extensions.MCBDirection.BOTH,
    ): DbReportResult {
        val db = databaseAt(location) ?: return DbReportResult.NoDatabase
        return withDatabase(db) {
            analysis.renderComparisonReport(
                it, responseName, experimentNames, delta, level, formats, reportsDir, direction,
            )
        }
    }

    /** Renders a single-experiment summary report into [reportsDir], or
     *  [DbReportResult.NoDatabase] when the result has no database. */
    fun renderExperimentSummaryReport(
        location: Path,
        reportsDir: Path,
        experimentName: String,
        level: Double = 0.95,
        showPlots: Boolean = true,
        formats: Set<ksl.app.config.ReportFormat> = setOf(ksl.app.config.ReportFormat.HTML),
    ): DbReportResult {
        val db = databaseAt(location) ?: return DbReportResult.NoDatabase
        return withDatabase(db) {
            DbReportResult.Ok(analysis.renderExperimentSummaryReport(it, experimentName, level, showPlots, formats, reportsDir))
        }
    }

    /** Renders a designed-experiment regression / factor-effects report into
     *  [reportsDir]. Returns [DbReportResult.NoDatabase] when the result has no database
     *  (the experiment must have been run with a database enabled), or
     *  [DbReportResult.Invalid] when the requested regressors/response are not analyzable. */
    fun renderExperimentRegressionReport(
        location: Path,
        reportsDir: Path,
        responseName: String,
        effects: List<String>,
        interactions: List<List<String>> = emptyList(),
        coded: Boolean = true,
        intercept: Boolean = true,
        level: Double = 0.95,
        formats: Set<ksl.app.config.ReportFormat> = setOf(ksl.app.config.ReportFormat.HTML),
    ): DbReportResult {
        val db = databaseAt(location) ?: return DbReportResult.NoDatabase
        return withDatabase(db) {
            try {
                DbReportResult.Ok(
                    analysis.renderExperimentRegressionReport(
                        it, responseName, effects, interactions, coded, intercept, level, formats, reportsDir,
                    )
                )
            } catch (e: IllegalArgumentException) {
                DbReportResult.Invalid(e.message ?: "the experiment could not be regressed as specified")
            }
        }
    }

    /** Exports the result's database into [reportsDir], or [DbReportResult.NoDatabase]. */
    fun exportDatabase(location: Path, reportsDir: Path, format: DbExportFormat): DbReportResult {
        val db = databaseAt(location) ?: return DbReportResult.NoDatabase
        return withDatabase(db) { DbReportResult.Ok(analysis.exportDatabase(it, format, reportsDir)) }
    }

    private companion object {
        val summaryJson = Json { encodeDefaults = true; allowSpecialFloatingPointValues = true }
        val FILE_KINDS = setOf(EmbeddedDbFiles.Kind.SQLITE, EmbeddedDbFiles.Kind.H2)
    }

    // Closing a Derby database shuts its engine down for every connection to that directory, so calls on one
    // Derby directory run one at a time.
    private val derbyLocks = ConcurrentHashMap<Path, Any>()

    private fun <T> withDatabase(db: Path, block: (DbHandle) -> T): T {
        if (EmbeddedDbFiles.kindOf(db) != EmbeddedDbFiles.Kind.DERBY) return openAndRun(db, block)
        val lock = derbyLocks.computeIfAbsent(db.toAbsolutePath().normalize()) { Any() }
        return synchronized(lock) { openAndRun(db, block) }
    }

    private fun <T> openAndRun(db: Path, block: (DbHandle) -> T): T {
        val handle = analysis.open(db)
        try {
            return block(handle)
        } finally {
            analysis.close(handle)
        }
    }
}
