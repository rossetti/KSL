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

package ksl.app.swing.results

import ksl.app.comparison.ExperimentRow
import ksl.app.comparison.KSLDatabaseComparisonSource
import ksl.app.session.AppWorkspacePaths
import ksl.app.settings.UserSettingsStore
import ksl.app.results.EmbeddedDbFiles
import ksl.utilities.io.dbutil.DerbyDb
import ksl.utilities.io.dbutil.KSLDatabase
import ksl.utilities.io.dbutil.PostgresDb
import ksl.utilities.io.dbutil.SQLiteDb
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 *  Connection parameters for a server-based Postgres KSL database.  The
 *  [password] is used only for the duration of the connect call; the
 *  controller does not retain it.
 */
data class PostgresConnectionSpec(
    val server: String,
    val port: Int,
    val databaseName: String,
    val user: String,
    val password: String
)

/**
 *  Headless application state for the Results app.
 *
 *  Owns the currently-open [KSLDatabase], the derived
 *  [KSLDatabaseComparisonSource] (the seam every analysis tab reads
 *  experiment/response metadata through), and the output directory
 *  where generated reports are written.  No Swing types appear here;
 *  the frame and panels observe state changes via [addListener].
 *
 *  A database is opened by [openDatabase], which recognizes a SQLite
 *  file, an H2 file (`.mv.db`) or an embedded Derby database (a
 *  directory holding `service.properties`) by its content, opens it
 *  through the appropriate KSL opener (an H2 file read-only), and
 *  wraps it in a [KSLDatabase].  Opening always uses the non-clearing
 *  [KSLDatabase] constructor — the database is treated as read-only
 *  result data and is never mutated by this app.
 */
class ResultsAppController(val appName: String) : AutoCloseable {

    var database: KSLDatabase? = null
        private set

    var databaseFile: File? = null
        private set

    var comparisonSource: KSLDatabaseComparisonSource? = null
        private set

    /** Kind of the open database — "SQLite", "H2", "Derby", or "Postgres".
     *  Tracked explicitly rather than inferred from [databaseFile],
     *  which is `null` for a server connection. */
    var databaseKind: String = ""
        private set

    /** Human-readable name of the open database — the file name for an
     *  embedded database, or `"<db>@<server>"` for a Postgres
     *  connection.  Used for headers, the window title, and the report
     *  output folder. */
    var databaseDisplayName: String = ""
        private set

    /** User-wide settings (working directory, recent lists), backed by
     *  `~/.ksl/settings.toml`.  Remembers the chosen working directory
     *  across sessions, defaulting to `~/Documents/KSLWork`.  Shared by
     *  the File-menu *Set Working Directory…* action and the workspace
     *  status bar. */
    val settingsStore: UserSettingsStore = UserSettingsStore()

    /** This app's home folder under the active workspace —
     *  `<KSLWork>/<appName>/`.  Recomputed from the (remembered)
     *  working directory each access so it always reflects the current
     *  workspace. */
    val appWorkspace: Path
        get() = AppWorkspacePaths.appWorkspaceDir(settingsStore.activeWorkspace(), APP_FOLDER)

    /** Creates this app's workspace folder (and its `KSLWork` parent) if
     *  missing, returning it.  Called at startup so file choosers open
     *  inside the workspace rather than falling back to the home
     *  directory when `KSLWork` has not been created yet. */
    fun ensureAppWorkspace(): Path {
        val dir = appWorkspace
        runCatching { Files.createDirectories(dir) }
        return dir
    }

    /** Directory where generated reports are written for the open
     *  database — `<KSLWork>/<appName>/output/<dbName>/reports/`.
     *  Computed on demand (never cached) so it tracks both the open
     *  database and the remembered working directory.  Created lazily by
     *  whatever writes into it. */
    val outputDir: Path
        get() = AppWorkspacePaths.reportsDir(appWorkspace, databaseDisplayName.ifBlank { "untitled" })

    val isDatabaseOpen: Boolean get() = database != null

    private val listeners = mutableListOf<() -> Unit>()

    /** Register a callback fired whenever the open database changes. */
    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    private fun notifyChanged() {
        for (l in listeners) l()
    }

    /**
     *  Open the supplied SQLite file, H2 file or Derby directory as a
     *  [KSLDatabase], rebuild the comparison source, point the output
     *  directory beside it, and notify listeners.  The previously open
     *  database, if any, is closed once the new one is open.
     *
     *  Throws on failure (not a KSL database, unreadable file, an H2 file
     *  in use by another program, etc.) — the previous open database, if
     *  any, is left intact and the caller surfaces the error. The one
     *  exception is reopening the Derby directory that is open: it is closed
     *  first, since closing it afterward would shut the new handle down too.
     */
    fun openDatabase(file: File) {
        val kind = EmbeddedDbFiles.kindOf(file.toPath())
        // Closing a Derby database shuts its engine down for every handle on that directory, so reopening the
        // open Derby directory closes the previous handle first rather than after.
        if (kind == EmbeddedDbFiles.Kind.DERBY && databaseFile?.canonicalFile == file.canonicalFile) close()
        val opened = openEmbeddedKslDatabase(file, kind)
        val kindName = when (kind) {
            EmbeddedDbFiles.Kind.H2 -> "H2"
            EmbeddedDbFiles.Kind.DERBY -> "Derby"
            else -> "SQLite"
        }
        install(opened, file, kindName, file.name)
    }

    /**
     *  Connect to a server-based Postgres KSL database described by
     *  [spec], rebuild the comparison source, and notify listeners.
     *
     *  Delegates to [KSLDatabase.connectKSLDatabase], which verifies the
     *  `ksl_db` schema is present (throwing
     *  `ksl.utilities.io.dbutil.KSLDatabaseNotConfigured` otherwise) and
     *  points the connection at it.  Connects read-only — the
     *  `clearDataOption` is `false`, so data is never mutated.
     *
     *  Throws on failure (unreachable host, bad credentials, not a KSL
     *  database); the previous open database, if any, is left intact and
     *  the caller surfaces the error.
     */
    fun connectPostgres(spec: PostgresConnectionSpec) {
        val props = PostgresDb.createProperties(
            dbServerName = spec.server,
            dbName = spec.databaseName,
            user = spec.user,
            pWord = spec.password,
            portNumber = spec.port
        )
        val opened = KSLDatabase.connectKSLDatabase(clearDataOption = false, dBProperties = props)
        install(opened, null, "Postgres", "${spec.databaseName}@${spec.server}")
    }

    /**
     *  Makes [opened] the open database once its comparison source is built, then closes the database it replaces.
     *  When building the source fails, [opened] is closed and the previous database stays open and in use.
     */
    private fun install(opened: KSLDatabase, file: File?, kindName: String, displayName: String) {
        val source = try {
            KSLDatabaseComparisonSource(opened)
        } catch (e: Exception) {
            runCatching { opened.close() }
            throw e
        }
        val previous = database
        database = opened
        databaseFile = file
        databaseKind = kindName
        databaseDisplayName = displayName
        comparisonSource = source
        if (previous != null && previous !== opened) runCatching { previous.close() }
        notifyChanged()
    }

    /**
     *  Releases the open database, if any, returning the controller to the
     *  no-database-open state.  Closing the [KSLDatabase] closes its JDBC
     *  connection and, for an embedded Derby database, shuts the engine down
     *  so the database directory is no longer held.  Idempotent and never
     *  throws.
     *
     *  The frame calls this from dispose(): a window disposed without exiting
     *  the JVM (tests, or a future multi-window mode) must not leak the
     *  connection or file lock — on Windows a lingering handle also blocks
     *  deleting the database's files.
     */
    override fun close() {
        val db = database ?: return
        runCatching { db.close() }
        database = null
        databaseFile = null
        comparisonSource = null
        databaseKind = ""
        databaseDisplayName = ""
    }

    /** Experiments available for analysis, in database order.  Empty
     *  when no database is open. */
    fun experiments(): List<ExperimentRow> =
        comparisonSource?.availableExperiments() ?: emptyList()

    /** Names of responses recorded as time series for [expName] —
     *  used by the navigator's time-series flag and by the Time Series
     *  tab's response picker. */
    fun timeSeriesResponseNames(expName: String): Set<String> =
        database?.timeSeriesResponseDataFor(expName)?.map { it.stat_name }?.toSet() ?: emptySet()

    /** Distinct in-simulation `HistogramResponse` names (the `HISTOGRAM`
     *  table's `response_name`) recorded for [expName], sorted.  Drives the
     *  navigator's HISTOGRAM rows and the Histograms & Frequencies tab. */
    fun histogramResponseNames(expName: String): List<String> =
        database?.histogramDataFor(expName)?.map { it.response_name }?.distinct()?.sorted() ?: emptyList()

    /** Distinct in-simulation `IntegerFrequencyResponse` names (the
     *  `FREQUENCY` table's `name`) recorded for [expName], sorted. */
    fun frequencyResponseNames(expName: String): List<String> =
        database?.frequencyDataFor(expName)?.map { it.name }?.distinct()?.sorted() ?: emptyList()

    /** A short one-line description of the open database for headers. */
    fun databaseSummary(): String {
        if (database == null) return "No database open"
        val exps = experiments()
        val responseCount = exps.sumOf { it.responses.size }
        return "$databaseDisplayName · $databaseKind · ${exps.size} experiment${if (exps.size == 1) "" else "s"}" +
            " · $responseCount response${if (responseCount == 1) "" else "s"}"
    }

    private fun openEmbeddedKslDatabase(file: File, kind: EmbeddedDbFiles.Kind): KSLDatabase {
        @Suppress("DEPRECATION") // Derby keeps working while it is deprecated
        val database = when (kind) {
            EmbeddedDbFiles.Kind.H2 -> return KSLDatabase.openH2KSLDatabaseReadOnly(file.toPath().toAbsolutePath())
            EmbeddedDbFiles.Kind.NONE -> throw IllegalArgumentException(
                "${file.name} is not a SQLite or H2 database file or a Derby database directory"
            )
            EmbeddedDbFiles.Kind.DERBY -> DerbyDb.openDatabase(file.toPath()).apply {
                // KSL stores its tables in the KSL_DB schema. DerbyDb.openDatabase
                // defaults the schema to "APP", which would make the KSLDatabase
                // table-existence check look in the wrong schema and wrongly report
                // the database as "not a KSLDatabase".  This mirrors what
                // KSLDatabase.createEmbeddedDerbyKSLDatabase does on creation.
                defaultSchemaName = DERBY_KSL_SCHEMA
            }
            EmbeddedDbFiles.Kind.SQLITE -> SQLiteDb.openDatabase(file.toPath())
        }
        // Non-clearing constructor: result data is never mutated here. A file without the KSL tables is closed again.
        return try {
            KSLDatabase(database)
        } catch (e: Exception) {
            database.close()
            throw e
        }
    }

    private companion object {
        /** Schema that KSL uses for its tables in embedded Derby.  Derby
         *  folds unquoted identifiers to upper-case; must match
         *  `KSLDatabase`'s internal `SCHEMA_NAME`. */
        const val DERBY_KSL_SCHEMA = "KSL_DB"

        /** This app's stable working-folder name — used for artifacts (no divergence with any future discovery). */
        const val APP_FOLDER: String = "KSLResults"
    }
}
