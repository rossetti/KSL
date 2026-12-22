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

package ksl.utilities.io.dbutil

import kotlin.time.Clock
import ksl.controls.ControlIfc
import ksl.controls.Controls
import ksl.modeling.variable.*
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.IdentityIfc
import ksl.utilities.io.KSL
import ksl.utilities.random.rvariable.parameters.RVArrayParameterData
import ksl.utilities.random.rvariable.parameters.RVParameterData
import ksl.utilities.random.rvariable.parameters.RVParameterSetter
import ksl.utilities.statistic.*
import ksl.utilities.toPrimitives
import org.jetbrains.kotlinx.dataframe.AnyFrame
import java.nio.file.Path
import java.util.*
import org.jetbrains.kotlinx.dataframe.DataFrame
import org.jetbrains.kotlinx.dataframe.api.*
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException

class KSLDatabase @JvmOverloads constructor(private val db: Database, clearDataOption: Boolean = false) :
    DatabaseIOIfc by db {

    /** This constructs a SQLite database on disk and configures it to hold KSL simulation data.
     * The database will be empty.
     *
     * @param dbName the name of the database
     * @param dbDirectory the directory containing the database. By default, KSL.dbDir.
     * @param clearDataOption indicates if the data should be cleared. The default is true.
     * @return an empty embedded SQLite database configured to hold KSL simulation results
     */
    @JvmOverloads
    constructor(dbName: String, dbDirectory: Path = dbDir, clearDataOption: Boolean = true) : this(
        createSQLiteKSLDatabase(dbName, dbDirectory), clearDataOption
    )

    /**
     *  If true the underlying database was configured as a KSLDatabase
     */
    val configured: Boolean

    init {
        configured = checkTableNames()
        if (!configured) {
            DatabaseIfc.logger.error { "The database ${db.label} does not have the required tables for a KSLDatabase" }
            throw KSLDatabaseNotConfigured()
        }
        DatabaseIfc.logger.debug { "KSLDatabase ${db.label} at initialization: Clear data option = $clearDataOption" }
        if (clearDataOption) {
            DatabaseIfc.logger.debug { "Started clearing all data for KSLDatabase ${db.label} at initialization." }
            clearAllData()
            DatabaseIfc.logger.debug { "Completed clearing all data for KSLDatabase ${db.label} at initialization." }
        }
    }

    /**
     *  The URL of the database that holds the results.
     */
    val dbURL: String?
        get() = db.dbURL

    /**
     *  True once the database has been closed; a closed database refuses new connections.
     */
    val isClosed: Boolean
        get() = db.isClosed

    /**
     *  True when the database lives in memory; see `createInMemoryKSLDatabase`.
     */
    val isInMemory: Boolean
        get() = db.isInMemory

    /**
     *  Whether the database is read-only now; see `Database.isReadOnly`.
     */
    val isReadOnly: Boolean
        get() = db.isReadOnly

    /**
     *  True when [saveToFile] can save the database: an H2 database, in memory or on file.
     */
    val canSaveToFile: Boolean
        get() = db.canSaveToFile

    /**
     *  Saves the results database to a new H2 file, which opens with `openH2KSLDatabase`.
     *  See `Database.saveToFile`.
     *
     *  @param path the path of the file to write, with or without the `.mv.db` suffix; a relative path is
     *  resolved against `KSL.dbDir`
     *  @param replace if true, an existing H2 database at the path is replaced; otherwise it is refused
     *  @return the path of the `.mv.db` file written
     *  @throws IllegalArgumentException if the database cannot be saved; see [canSaveToFile]
     */
    @JvmOverloads
    fun saveToFile(path: Path, replace: Boolean = false): Path = db.saveToFile(path, replace)

    /**
     *  Saves the results database to a new H2 file named [dbName] in `KSL.dbDir`; see the `Path` form.
     *
     *  @param dbName the name of the database, with or without the `.mv.db` suffix
     *  @param replace if true, an existing H2 database with the name is replaced; otherwise it is refused
     *  @return the path of the `.mv.db` file written
     */
    @JvmOverloads
    fun saveToFile(dbName: String, replace: Boolean = false): Path = db.saveToFile(dbName, replace)

    /**
     * Clears all data from user defined tables
     */
    fun clearAllData() {
        // remove all data from user tables
        var i = 0
        // the array-parameter table goes first (it refers to model elements), and only where a run has made it
        val tables = if (hasArrayParameterTable()) listOf(ARRAY_PARAMETER_TABLE) + TableNames else TableNames
        for (tblName in tables) {
            val b = db.deleteAllFrom(tblName, db.defaultSchemaName)
            if (b) {
                i++
            }
        }
        DatabaseIfc.logger.debug { "Cleared data for $i tables out of ${TableNames.size} tables for KSLDatabase ${db.label}" }
    }

    private fun checkTableNames(): Boolean {
        //check if supplied database is configured as KSL database
        // by checking if the names of the tables match with the KSL table names
        // an admittedly poor test, but it is something
        val tableNames = db.tableNames(defaultSchemaName)
        for (name in TableNames) {
            if (!containsTableName(name, tableNames)) {
                return false
            }
        }
        return true
    }

    private fun containsTableName(name: String, list: List<String>): Boolean {
        for (tn in list) {
            if (tn.equals(name, true)) {
                return true
            }
        }
        return false
    }

    private lateinit var currentExp: ExperimentTableData
    private var currentSimRun: SimulationRunTableData? = null

    /**
     * Returns the names of the experiments in the EXPERIMENT table.
     */
    val experimentNames: List<String>
        get() {
            val list = mutableSetOf<String>()
            val data: List<ExperimentTableData> = db.selectTableDataIntoDbData(::ExperimentTableData)
            for (d in data) {
                list.add(d.exp_name)
            }
            return list.toList()
        }

    /**
     *  Retrieves the data for the named experiment or null if an experiment
     *  with the provided [expName] name is not found in the database
     */
    fun fetchExperimentData(expName: String): ExperimentTableData? {
        val data: List<ExperimentTableData> = db.selectTableDataIntoDbData(::ExperimentTableData)
        for (d in data) {
            if (d.exp_name == expName) {
                return d
            }
        }
        return null
    }

    /**
     *  Retrieves the simulation-run records associated with the named experiment.
     *  Returns an empty list if no experiment with [expName] exists.
     */
    fun simulationRunDataFor(expName: String): List<SimulationRunTableData> {
        val expRecord = fetchExperimentData(expName) ?: return emptyList()
        return fetchSimulationRunRecords(expRecord.exp_id)
    }

    /**
     *  Retrieves the model-element records associated with the named experiment.
     *  Returns an empty list if no experiment with [expName] exists.
     */
    fun modelElementDataFor(expName: String): List<ModelElementTableData> {
        val expRecord = fetchExperimentData(expName) ?: return emptyList()
        return db.selectTableDataIntoDbData(::ModelElementTableData)
            .filter { it.exp_id_fk == expRecord.exp_id }
    }

    /**
     *  Retrieves the control records associated with the named experiment.
     *  Returns an empty list if no experiment with [expName] exists.
     */
    fun controlDataFor(expName: String): List<ControlTableData> {
        val expRecord = fetchExperimentData(expName) ?: return emptyList()
        return db.selectTableDataIntoDbData(::ControlTableData)
            .filter { it.exp_id_fk == expRecord.exp_id }
    }

    /**
     *  Retrieves the random-variable parameter records associated with the named experiment.
     *  Returns an empty list if no experiment with [expName] exists.
     */
    fun rvParameterDataFor(expName: String): List<RvParameterTableData> {
        val expRecord = fetchExperimentData(expName) ?: return emptyList()
        return db.selectTableDataIntoDbData(::RvParameterTableData)
            .filter { it.exp_id_fk == expRecord.exp_id }
    }

    /**
     *  The double-array parameter values the named experiment used, by random-variable name and then parameter
     *  name, each parameter's values in order. Empty when there is no such experiment, when it used no array
     *  parameters, or when the database has no array-parameter table (one made by an earlier release, before any
     *  run with an array parameter wrote to it).
     */
    fun rvArrayParameterDataFor(expName: String): Map<String, Map<String, List<Double>>> {
        if (!hasArrayParameterTable()) return emptyMap()
        val expRecord = fetchExperimentData(expName) ?: return emptyMap()
        val rows = db.selectTableDataIntoDbData(::RvArrayParameterTableData)
            .filter { it.exp_id_fk == expRecord.exp_id }
            .sortedBy { it.array_index }
        val result = linkedMapOf<String, LinkedHashMap<String, MutableList<Double>>>()
        for (r in rows) {
            result.getOrPut(r.rv_name) { linkedMapOf() }.getOrPut(r.param_name) { mutableListOf() }.add(r.param_value)
        }
        return result
    }

    /** Whether the database has the table of double-array parameter values, which a run makes when it first needs it. */
    private fun hasArrayParameterTable(): Boolean = db.containsTable(ARRAY_PARAMETER_TABLE, defaultSchemaName)

    /** Makes the table of double-array parameter values when the database does not have it. */
    private fun ensureArrayParameterTable() {
        if (hasArrayParameterTable()) return
        val ddl = if (defaultSchemaName == null) arrayParameterTableSQLite() else arrayParameterTableSQL(defaultSchemaName!!)
        check(db.executeCommands(ddl)) { "The table $ARRAY_PARAMETER_TABLE could not be created in database $label" }
    }

    /** Records [rows] of double-array parameter values, making their table first when it is missing. */
    internal fun insertRvArrayParameterData(rows: List<RvArrayParameterTableData>) {
        if (rows.isEmpty()) return
        ensureArrayParameterTable()
        db.insertAllDbDataIntoTable(rows, ARRAY_PARAMETER_TABLE)
    }

    /**
     *  Retrieves the within-replication response-statistic records associated with
     *  the named experiment.
     */
    fun withinRepStatDataFor(expName: String): List<WithinRepStatTableData> {
        val runIds = simulationRunDataFor(expName).map { it.run_id }.toSet()
        if (runIds.isEmpty()) return emptyList()
        return db.selectTableDataIntoDbData(::WithinRepStatTableData)
            .filter { it.sim_run_id_fk in runIds }
    }

    /**
     *  Retrieves the within-replication counter-statistic records associated with
     *  the named experiment.
     */
    fun withinRepCounterStatDataFor(expName: String): List<WithinRepCounterStatTableData> {
        val runIds = simulationRunDataFor(expName).map { it.run_id }.toSet()
        if (runIds.isEmpty()) return emptyList()
        return db.selectTableDataIntoDbData(::WithinRepCounterStatTableData)
            .filter { it.sim_run_id_fk in runIds }
    }

    /**
     *  Retrieves the across-replication statistic records associated with the named experiment.
     */
    fun acrossRepStatDataFor(expName: String): List<AcrossRepStatTableData> {
        val runIds = simulationRunDataFor(expName).map { it.run_id }.toSet()
        if (runIds.isEmpty()) return emptyList()
        return db.selectTableDataIntoDbData(::AcrossRepStatTableData)
            .filter { it.sim_run_id_fk in runIds }
    }

    /**
     *  Retrieves the batch-statistic records associated with the named experiment.
     */
    fun batchStatDataFor(expName: String): List<BatchStatTableData> {
        val runIds = simulationRunDataFor(expName).map { it.run_id }.toSet()
        if (runIds.isEmpty()) return emptyList()
        return db.selectTableDataIntoDbData(::BatchStatTableData)
            .filter { it.sim_run_id_fk in runIds }
    }

    /**
     *  Retrieves the time-series response records associated with the named experiment.
     */
    fun timeSeriesResponseDataFor(expName: String): List<TimeSeriesResponseTableData> {
        val runIds = simulationRunDataFor(expName).map { it.run_id }.toSet()
        if (runIds.isEmpty()) return emptyList()
        return db.selectTableDataIntoDbData(::TimeSeriesResponseTableData)
            .filter { it.sim_run_id_fk in runIds }
    }

    /**
     *  Checks if the supplied experiment name exists within the database.
     *  Experiment names should be unique within the database
     *  @param expName the name to check
     *  @return true if found
     */
    fun doesExperimentRecordExist(expName: String): Boolean {
        return experimentNames.contains(expName)
    }

    /**
     * Deletes all simulation data associated with the supplied model. In other
     * words, the simulation run data associated with a simulation with the
     * name and the experiment with the name.
     *
     * @param model the model to clear data from
     */
    fun clearSimulationData(model: Model) {
        val expName = model.experimentName
        // find the record and delete it. This should cascade all related records
        // deleteExperimentWithName(expName)
        deleteExperimentWithNameCascading(expName)
    }

    /**
     * The expName should be unique within the database. Many
     * experiments can be run with different names for the same simulation. This method
     * deletes the experiment record with the provided name AND all related data
     * associated with that experiment.  If an experiment record does not
     * exist with the expName, then nothing occurs.
     *
     * Note: This function is called from the clearSimulationData(model: Model) function
     * using the current model's experiment name.
     *
     * @param expName the experiment name for the simulation
     */
    fun deleteExperimentWithName(expName: String) {
        //println("In deleteExperimentWithName: deleting experiment $expName")
        //TODO note that this approach depends on the database implementing cascade delete
        try {
            DatabaseIfc.logger.trace { "Getting a connection to delete experiment $expName in database: $label" }
            db.getConnection().use { connection ->
                val ps =
                    DatabaseIfc.makeDeleteFromPreparedStatement(connection, "experiment", "exp_name", defaultSchemaName)
                ps.setString(1, expName)
                ps.execute()
            }
        } catch (e: SQLException) {
            DatabaseIfc.logger.warn { "There was an SQLException when trying to delete experiment $expName" }
            DatabaseIfc.logger.warn { "SQLException: $e" }
        }
    }

    /**
     *  Deletes by manual cascading any records related to the experiment
     *  with the provided name. If the database does not contain the specified
     *  experiment, then nothing occurs.
     *
     *  @param expName the name of the experiment to delete
     */
    fun deleteExperimentWithNameCascading(expName: String) {
        val experimentRecord = fetchExperimentData(expName)
        if (experimentRecord == null) {
            DatabaseIfc.logger.debug { "Database: $label : Delete Experiment Cascade: No experiment called $expName was in database, returning." }
            return
        }
        // run a transaction to cascade delete the related records
        db.getConnection().use { connection ->
            // do a transaction over the deletions
            try {
                connection.autoCommit = false
                // make all the prepared statements to execute
                val statements = mutableListOf<PreparedStatement>()
                // first control, rv_parameter, model_element
                statements.addAll(
                    makeExperimentCascadingDeletePreparedStatements(
                        connection, experimentRecord.exp_id,
                    )
                )
                // now need to delete simulation runs related to the experiment
                // first delete any data related to simulation runs related to the experiment
                val runRecords = fetchSimulationRunRecords(experimentRecord.exp_id)
                // need to iterate because an experiment can have many runs associated with it
                for (runRecord in runRecords) {
                    val ps = makeCascadingDeletePreparedStatements(connection, runRecord.run_id)
                    statements.addAll(ps)
                }
                //need to delete simulation runs associated with the experiment
                val deleteSimRunSQL = DatabaseIfc.deleteFromTableWhereSQL(
                    "simulation_run", "exp_id_fk", defaultSchemaName
                )
                val deleteSimRunPS = connection.prepareStatement(deleteSimRunSQL)
                deleteSimRunPS.setInt(1, experimentRecord.exp_id)
                statements.add(deleteSimRunPS)
                // need to delete experiment
                val deleteExpSQL = DatabaseIfc.deleteFromTableWhereSQL(
                    "experiment", "exp_id", defaultSchemaName
                )
                val deleteExpPS = connection.prepareStatement(deleteExpSQL)
                deleteExpPS.setInt(1, experimentRecord.exp_id)
                statements.add(deleteExpPS)
                // now execute all the prepared statements in the order created
                for (statement in statements) {
                    statement.execute()
                }
                connection.commit()
                connection.autoCommit = true
                DatabaseIfc.logger.debug { "Database: $label : Delete Experiment Cascade: Deleted all records associated with experiment: $expName in database." }
            } catch (e: SQLException) {
                connection.rollback()
                DatabaseIfc.logger.warn { "There was an SQLException when trying to delete Experiment: $expName" }
                DatabaseIfc.logger.warn { "SQLException: $e" }
                connection.autoCommit = true
            } finally {
                connection.autoCommit = true
            }
        }
    }

    /**
     *  Makes the prepared statements to delete controls, rv_parameters, and model elements
     *  related to the experiment with id [expId]
     */
    private fun makeExperimentCascadingDeletePreparedStatements(
        connection: Connection,
        expId: Int
    ): List<PreparedStatement> {
        val statements = mutableListOf<PreparedStatement>()
        val sqlStrings = makeExperimentCascadingDeleteSQL()
        for (sql in sqlStrings) {
            val ps = connection.prepareStatement(sql)
            ps.setInt(1, expId)
            statements.add(ps)
        }
        return statements
    }

    /**
     *  Makes the SQL strings for prepared statements to delete controls, rv_parameters, and model elements
     *  related to an experiment with a given id
     */
    private fun makeExperimentCascadingDeleteSQL(): List<String> {
        val list = mutableListOf<String>()
        // only where a run has made the table: a statement on a missing table would abort the transaction
        if (hasArrayParameterTable()) {
            list.add(DatabaseIfc.deleteFromTableWhereSQL(ARRAY_PARAMETER_TABLE, "exp_id_fk", defaultSchemaName))
        }
        val deleteControls = DatabaseIfc.deleteFromTableWhereSQL(
            "control", "exp_id_fk", defaultSchemaName
        )
        val deleteRVParameters = DatabaseIfc.deleteFromTableWhereSQL(
            "rv_parameter", "exp_id_fk", defaultSchemaName
        )
        val deleteModelElements = DatabaseIfc.deleteFromTableWhereSQL(
            "model_element", "exp_id_fk", defaultSchemaName
        )
        list.add(deleteControls)
        list.add(deleteRVParameters)
        list.add(deleteModelElements)
        return list
    }

    /**
     * The expName should be unique within the database. Many
     * experiments can be run with different names for the same simulation. This method
     * deletes any simulation runs for the given named experiment
     * from the simulation_run table by assuming the db or the design allows cascade deletion
     *
     * @param expId the experiment name for the simulation
     * @param runName the related simulation run name
     * @return true if the record was deleted, false if it was not
     */
    private fun deleteSimulationRunWithName(expId: Int, runName: String): Boolean {
        // get the simulation run identifier
        val simRunID = fetchSimulationRunID(expId, runName)
        if (simRunID == null) {
            DatabaseIfc.logger.debug { "\t Database: $label : There was no simulation run record for experiment: $expId and run name: $runName to delete. Returning" }
            return false
        }
        //TODO note that this approach depends on the database allowing cascade delete
        try {
            DatabaseIfc.logger.debug { "\t Database: $label : Getting a connection to delete simulation run $runName from experimentId = $expId" }
            db.getConnection().use { connection ->
                var sql = DatabaseIfc.deleteFromTableWhereSQL("simulation_run", "run_name", defaultSchemaName)
                sql = "$sql and exp_id_fk = ?"
                val ps = connection.prepareStatement(sql)
                ps.setString(1, runName)
                ps.setInt(2, expId)
                ps.execute()
                val deleted = if (ps.updateCount > 0) {
                    // deletions do not have result set, so use updateCount
                    DatabaseIfc.logger.debug { "\t Database: $label : Deleted SimulationRun, $runName, for experiment $expId." }
                    true
                } else {
                    DatabaseIfc.logger.warn { "\t Database: $label : PreparedStatement: SimulationRun, $runName, was not deleted, for experiment $expId." }
                    false
                }
                return deleted
            }
        } catch (e: SQLException) {
            DatabaseIfc.logger.warn { "Database: $label : There was an SQLException when trying to delete simulation run: $runName" }
            DatabaseIfc.logger.warn { "SQLException: $e" }
            return false
        }
    }

    /**
     * The expName should be unique within the database. Many
     * experiments can be run with different names for the same simulation. This method
     * deletes any simulation runs for the given named experiment
     * from the simulation_run table by manually cascading the deletions.
     *
     * @param expId the experiment name for the simulation
     * @param runName the related simulation run name
     * @return true if the record was deleted, false if it was not
     */
    private fun deleteSimulationRunWithNameCascading(expId: Int, runName: String): Boolean {
        //TODO assumes that db does not support cascade delete and will perform "manual" cascade

        // get the simulation run identifier
        val simRunID = fetchSimulationRunID(expId, runName)
        if (simRunID == null) {
            DatabaseIfc.logger.debug { "\t Database: $label : There was no simulation run record for experiment: $expId and run name: $runName" }
            return false
        }
        var deleteSimRunStr = DatabaseIfc.deleteFromTableWhereSQL(
            "simulation_run", "run_name", defaultSchemaName
        )
        deleteSimRunStr = "$deleteSimRunStr and exp_id_fk = ?"
        DatabaseIfc.logger.debug { "\t Database: $label : Getting a connection to delete simulation run $runName from experimentId = $expId in database." }
        db.getConnection().use { connection ->
            // do a transaction over the deletions
            try {
                connection.autoCommit = false
                val cascades = makeCascadingDeletePreparedStatements(connection, simRunID)
                for (statement in cascades) {
                    statement.execute()
                }
                val ps = connection.prepareStatement(deleteSimRunStr)
                ps.setString(1, runName)
                ps.setInt(2, expId)
                ps.execute()
                connection.commit()
                connection.autoCommit = true
                DatabaseIfc.logger.debug { "\t Database: $label : Completed cascade delete for run $runName from experimentId = $expId in database." }
                return true
            } catch (e: SQLException) {
                connection.rollback()
                DatabaseIfc.logger.warn { "There was an SQLException when trying to delete simulation run: $runName" }
                DatabaseIfc.logger.warn { "SQLException: $e" }
                connection.autoCommit = true
                return false
            } finally {
                connection.autoCommit = true
            }
        }
    }

    /**
     *  Retrieves the simulation runs related to the experiment
     */
    private fun fetchSimulationRunRecords(expId: Int): List<SimulationRunTableData> {
        val data: List<SimulationRunTableData> = db.selectTableDataIntoDbData(::SimulationRunTableData)
        val list = mutableListOf<SimulationRunTableData>()
        for (d in data) {
            if ((d.exp_id_fk == expId)) {
                list.add(d)
            }
        }
        return list
    }

    /**
     *  Retrieves the simulation run ID based on the experiment id and the run name.
     */
    private fun fetchSimulationRunID(expId: Int, runName: String): Int? {
        val data: List<SimulationRunTableData> = db.selectTableDataIntoDbData(::SimulationRunTableData)
        for (d in data) {
            if ((d.exp_id_fk == expId) && (d.run_name == runName)) {
                return d.run_id
            }
        }
        return null
    }

    private fun makeCascadingDeletePreparedStatements(
        connection: Connection,
        simRunID: Int
    ): List<PreparedStatement> {
        val statements = mutableListOf<PreparedStatement>()
        val sqlStrings = makeSimulationRunCascadingDeleteSQLStrings()
        for (sql in sqlStrings) {
            val ps = connection.prepareStatement(sql)
            ps.setInt(1, simRunID)
        }
        return statements
    }

    private fun makeSimulationRunCascadingDeleteSQLStrings(): List<String> {
        val statements = mutableListOf<String>()
        val deleteAcrossRepStats = DatabaseIfc.deleteFromTableWhereSQL(
            "across_rep_stat",
            "sim_run_id_fk", defaultSchemaName
        )
        val deleteWithinRepStats = DatabaseIfc.deleteFromTableWhereSQL(
            "within_rep_stat",
            "sim_run_id_fk", defaultSchemaName
        )
        val deleteBatchStats = DatabaseIfc.deleteFromTableWhereSQL(
            "batch_stat",
            "sim_run_id_fk", defaultSchemaName
        )
        val deleteWithinCounterStats = DatabaseIfc.deleteFromTableWhereSQL(
            "within_rep_counter_stat",
            "sim_run_id_fk", defaultSchemaName
        )
        val deleteFreqStats = DatabaseIfc.deleteFromTableWhereSQL(
            "frequency",
            "sim_run_id_fk", defaultSchemaName
        )
        val deleteHistogramStats = DatabaseIfc.deleteFromTableWhereSQL(
            "histogram",
            "sim_run_id_fk", defaultSchemaName
        )
        statements.add(deleteAcrossRepStats)
        statements.add(deleteWithinRepStats)
        statements.add(deleteBatchStats)
        statements.add(deleteWithinCounterStats)
        statements.add(deleteFreqStats)
        statements.add(deleteHistogramStats)
        return statements
    }

    val withinRepResponseViewStatistics: DataFrame<WithinRepResponseViewData>
        get() {
            var df = db.selectTableDataIntoDbData(::WithinRepResponseViewData).toDataFrame()
            df = df.remove("numColumns", "schemaName", "tableName")
            return df
        }

    val withinRepCounterViewStatistics: DataFrame<WithinRepCounterViewData>
        get() {
            var df = db.selectTableDataIntoDbData(::WithinRepCounterViewData).toDataFrame()
            df = df.remove("numColumns", "schemaName", "tableName")
            return df
        }

    val withinRepViewStatistics: DataFrame<WithinRepViewData>
        get() {
            var df = db.selectTableDataIntoDbData(::WithinRepViewData).toDataFrame()
            df = df.remove("numColumns", "schemaName", "tableName")
            return df
        }

    /**
     *  Returns a list containing the within replication data
     */
    fun withinRepViewData(): List<WithinRepViewData> {
        return db.selectTableDataIntoDbData(::WithinRepViewData)
    }

    /**
     *  Returns a map of maps. The outer map has the experiment name as its key.
     *  The inner map has the response's name as the key and the replication results
     *  as a list of double values. The list contains the observed replication statistic for the response variable
     *  or the final count for a counter for each replication.
     *
     *  The list may contain null values because an observation may be
     *  missing for a particular replication if no observations are observed.
     *
     *  This is a map view of the within replication view data (i.e. WithinRepViewData).
     *  This data is also available via the withRepViewData() function or the withinRepViewStatistics property that
     *  returns a data frame.
     *
     *  @return the map of maps
     */
    fun replicationDataByExperimentAndResponse(): Map<String, Map<String, List<Double?>>> {
        val map = mutableMapOf<String, MutableMap<String, MutableList<Double?>>>()
        val repViewData = withinRepViewData()
        for (repView in repViewData) {
            if (!map.containsKey(repView.exp_name)) {
                map[repView.exp_name] = mutableMapOf<String, MutableList<Double?>>()
            }
            // get the exp map
            val expMap = map[repView.exp_name]!!
            if (!expMap.containsKey(repView.stat_name)) {
                expMap[repView.stat_name] = mutableListOf<Double?>()
            }
            // get the list to add
            val repData = expMap[repView.stat_name]!!
            repData.add(repView.rep_value)
        }
        return map
    }

    /**
     *  Returns a map of maps. The outer map has the experiment name as its key.
     *  The inner map has the response's name as the key and the replication results
     *  as a double array. The array contains the observed replication statistic for the response variable
     *  or the final count for a counter for each replication.
     *
     *  The array may contain Double.NaN values because an observation may be
     *  missing for a particular replication if no observations are observed.
     *
     *  This is a map view of the within replication view data (i.e. WithinRepViewData).
     *  This data is also available via the withRepViewData() function or the withinRepViewStatistics property that
     *  returns a data frame.
     *
     *  @return the map of maps
     */
    fun replicationDataArraysByExperimentAndResponse(): Map<String, Map<String, DoubleArray>> {
        val map = mutableMapOf<String, MutableMap<String, DoubleArray>>()
        val m = replicationDataByExperimentAndResponse()
        for ((expName, repDataMap) in m) {
            if (!map.containsKey(expName)) {
                map[expName] = mutableMapOf()
            }
            val repMap = map[expName]!!
            for ((rName, dataList) in repDataMap) {
                repMap[rName] = dataList.toPrimitives(replaceNull = Double.NaN)
            }
        }
        return map
    }

    /**
     *  Returns a data frame that has columns (exp_name, rep_id, [responseName]) where
     *  the values in the [responseName] column have the value of the response for the named experiments
     *  and the replication id (number) for the value.
     */
    fun withinRepViewStatistics(responseName: String): AnyFrame {
        var dm = withinRepViewData()
            .filter { it.stat_name == responseName }
            .toDataFrame()
        dm = dm.select("exp_name", "rep_id", "rep_value")
        dm = dm.rename("rep_value").to { responseName }
        return dm
    }

    val acrossReplicationStatistics: DataFrame<AcrossRepStatTableData>
        get() {
            var df = db.selectTableDataIntoDbData(::AcrossRepStatTableData).toDataFrame()
            df = df.remove(
                "numColumns", "schemaName", "tableName", "autoIncField",
                "keyFields", "numInsertFields", "numUpdateFields"
            )
            return df
        }

    val acrossReplicationViewStatistics: DataFrame<AcrossRepViewData>
        get() {
            var df = db.selectTableDataIntoDbData(::AcrossRepViewData).toDataFrame()
            df = df.remove("numColumns", "schemaName", "tableName")
            return df
        }

    val withinReplicationResponseStatistics: DataFrame<WithinRepStatTableData>
        get() {
            var df = db.selectTableDataIntoDbData(::WithinRepStatTableData).toDataFrame()
            df = df.remove("numColumns", "schemaName", "tableName")
            return df
        }

    val withinReplicationCounterStatistics: DataFrame<WithinRepCounterStatTableData>
        get() {
            var df = db.selectTableDataIntoDbData(::WithinRepCounterStatTableData).toDataFrame()
            df = df.remove("numColumns", "schemaName", "tableName")
            return df
        }

    val batchingStatistics: DataFrame<BatchStatTableData>
        get() {
            var df = db.selectTableDataIntoDbData(::BatchStatTableData).toDataFrame()
            df = df.remove("numColumns", "schemaName", "tableName")
            return df
        }

    val batchStatViewStatistics: DataFrame<BatchStatViewData>
        get() {
            var df = db.selectTableDataIntoDbData(::BatchStatViewData).toDataFrame()
            df = df.remove("numColumns", "schemaName", "tableName")
            return df
        }

    val expStatRepViewStatistics: DataFrame<ExpStatRepViewData>
        get() {
            var df = db.selectTableDataIntoDbData(::ExpStatRepViewData).toDataFrame()
            df = df.remove("numColumns", "schemaName", "tableName")
            return df
        }

    val pairWiseDiffViewStatistics: DataFrame<PWDiffWithinRepViewData>
        get() {
            var df = db.selectTableDataIntoDbData(::PWDiffWithinRepViewData).toDataFrame()
            df = df.remove("numColumns", "schemaName", "tableName")
            return df
        }

    val histogramResults: DataFrame<HistogramTableData>
        get() {
            var df = db.selectTableDataIntoDbData(::HistogramTableData).toDataFrame()
            df = df.remove("numColumns", "schemaName", "tableName")
            return df
        }

    val frequencyResults: DataFrame<FrequencyTableData>
        get() {
            var df = db.selectTableDataIntoDbData(::FrequencyTableData).toDataFrame()
            df = df.remove("numColumns", "schemaName", "tableName")
            return df
        }

    val timeSeriesResponseViewData: DataFrame<TimeSeriesResponseViewData>
        get() {
            var df = db.selectTableDataIntoDbData(::TimeSeriesResponseViewData).toDataFrame()
            df = df.remove("numColumns", "schemaName", "tableName")
            return df
        }

    /**
     *  Returns all histogram bin records associated with the named experiment, or an empty
     *  list if the experiment is not found or has no histogram data.
     *
     *  The join is: experiment → simulation_run (via [SimulationRunTableData.exp_id_fk]) →
     *  histogram (via [HistogramTableData.sim_run_id_fk]).
     *
     *  @param expName the experiment name whose histogram data is requested
     *  @return the matching [HistogramTableData] records; empty if none exist
     */
    fun histogramDataFor(expName: String): List<HistogramTableData> {
        val expRecord = fetchExperimentData(expName) ?: return emptyList()
        val runIds = db.selectTableDataIntoDbData(::SimulationRunTableData)
            .filter { it.exp_id_fk == expRecord.exp_id }
            .map { it.run_id }
            .toSet()
        if (runIds.isEmpty()) return emptyList()
        return db.selectTableDataIntoDbData(::HistogramTableData)
            .filter { it.sim_run_id_fk in runIds }
    }

    /**
     *  Returns all frequency cell records associated with the named experiment, or an empty
     *  list if the experiment is not found or has no frequency data.
     *
     *  The join is: experiment → simulation_run (via [SimulationRunTableData.exp_id_fk]) →
     *  frequency (via [FrequencyTableData.sim_run_id_fk]).
     *
     *  @param expName the experiment name whose frequency data is requested
     *  @return the matching [FrequencyTableData] records; empty if none exist
     */
    fun frequencyDataFor(expName: String): List<FrequencyTableData> {
        val expRecord = fetchExperimentData(expName) ?: return emptyList()
        val runIds = db.selectTableDataIntoDbData(::SimulationRunTableData)
            .filter { it.exp_id_fk == expRecord.exp_id }
            .map { it.run_id }
            .toSet()
        if (runIds.isEmpty()) return emptyList()
        return db.selectTableDataIntoDbData(::FrequencyTableData)
            .filter { it.sim_run_id_fk in runIds }
    }

    internal fun beforeExperiment(model: Model) {
        val experimentRecord = fetchExperimentData(model.experimentName)
        if (experimentRecord == null) {
            DatabaseIfc.logger.debug { "\t Database: $label :  The experiment record was null. Insert new experiment record for simulation run = ${model.runName}" }
//            println("**** The experiment record was null. Insert new experiment record: Database: ${db.label} Experiment: ${model.experimentName}")
            // this is a new experiment
            // create and insert the new experiment
            currentExp = createExperimentData(model)
            checkStreamAdvanceFits(currentExp)
            val k = db.insertDbDataIntoTable(currentExp)
            if (k == 0) {
                throw DataAccessException("The experiment was not inserted")
            }
            DatabaseIfc.logger.debug { "\t Database: $label : Inserted new experiment record: exp_id = ${currentExp.exp_id}, exp_name = ${currentExp.exp_name}, model_name = ${currentExp.model_name}, sim_name = ${currentExp.sim_name}, num_chunks = ${currentExp.num_chunks}" }
            // create the simulation run associated with the new experiment
            // start simulation run record
            currentSimRun = createSimulationRunData(model)
            db.insertDbDataIntoTable(currentSimRun!!)
            DatabaseIfc.logger.debug { "\t Database: $label : Inserted new simulation_run record: run_id = ${currentSimRun!!.run_id}, exp_id_fk = ${currentSimRun!!.exp_id_fk}, run_name = ${currentSimRun!!.run_name}" }
            // a new experiment requires capturing the model elements, controls, and rv parameters
            // capture the model elements associated with the experiment
            val modelElements: List<ModelElement> = model.getModelElements()
            insertModelElementRecords(modelElements)
            // if the model has controls, capture them
            if (model.hasExperimentalControls()) {
                // insert controls if they are there
                val controls: Controls = model.controls()
                insertDbControlRecords(controls.asList())
            }
            // if the model has a rv parameter setter, capture the parameters
            if (model.hasParameterSetter()) {
                // insert the random variable parameters
                val ps: RVParameterSetter = model.rvParameterSetter
                insertDbRvParameterRecords(ps.rvParametersData)
                insertRvArrayParameterData(arrayParameterRecords(ps.rvArrayParametersData, currentExp.exp_id))
            }
        } else {
//            println("**** The experiment record was not null. Database: ${db.label} Experiment: ${model.experimentName}")
            DatabaseIfc.logger.debug { "\t Database: $label :  The experiment record was not null. Experiment: ${model.experimentName}" }
            // there was already and existing record for this experiment
            // this could be a chunk for an existing experiment
            // the experiment must be chunked or there is a potential user error
            if (model.numChunks > 1) {
                // run is a chunk, make sure there is not an existing simulation run
                // just assume user wants to write over any existing simulation runs with the same name for this
                // experiment during this simulation execution
                currentExp = experimentRecord
                DatabaseIfc.logger.debug { "\t Database: ${label} : Execution has chunks: If necessary delete experiment id = ${experimentRecord.exp_id} with simulation run = ${model.runName}" }
                // deleteSimulationRunWithName(experimentRecord.exp_id, model.runName)
                //TODO cascading
                deleteSimulationRunWithNameCascading(experimentRecord.exp_id, model.runName)
                // create the simulation run associated with the chunked experiment
                // because if it was there by mistake, we just deleted it
                // start simulation run record
                currentSimRun = createSimulationRunData(model)
                db.insertDbDataIntoTable(currentSimRun!!)
                DatabaseIfc.logger.debug { "\t Database: $label : Inserted new simulation_run record: run_id = ${currentSimRun!!.run_id}, exp_id_fk = ${currentSimRun!!.exp_id_fk}, run_name = ${currentSimRun!!.run_name}" }
            } else {
                // println(experimentRecord)
                // not a chunk, same experiment but not chunked, this is a potential user error
                reportExistingExperimentRecordError(model)
            }
        }
        /*
        if (experimentRecord != null) {
            // experiment record exists, this must be a simulation run related to a chunk
            if (model.isChunked) {
                // run is a chunk, make sure there is not an existing simulation run
                // just assume user wants to write over any existing chunks with the same name for this
                // simulation execution,
                currentExp = experimentRecord
                deleteSimulationRunWithName(experimentRecord.exp_id, model.runName)
            } else {
                // not a chunk, same experiment but not chunked, this is a potential user error
                reportExistingExperimentRecordError(model)
            }
        } else {
            currentExp = createExperimentData(model)
            checkStreamAdvanceFits(currentExp)
            val k = db.insertDbDataIntoTable(currentExp)
            if (k == 0) {
                throw DataAccessException("The experiment was not inserted")
            }
        }
        // start simulation run record
        currentSimRun = createSimulationRunData(model)
        db.insertDbDataIntoTable(currentSimRun!!)
        // insert the model elements into the database

        //TODO issue: when experiment is chunked, we do not need to re-insert model elements
        // should also not need to insert controls and parameters
        // need to delete them when deleting run or not try to re-insert them here

        val modelElements: List<ModelElement> = model.getModelElements()
        insertModelElementRecords(modelElements)
        if (model.hasExperimentalControls()) {
            // insert controls if they are there
            val controls: Controls = model.controls()
            insertDbControlRecords(controls.asList())
        }
        if (model.hasParameterSetter()) {
            // insert the random variable parameters
            val ps: RVParameterSetter = model.rvParameterSetter
            insertDbRvParameterRecords(ps.rvParametersData)
        }

         */
    }

    internal fun afterReplication(model: Model) {
        // insert the within replication statistics
        insertWithinRepResponses(model.currentReplicationId, model.responses)
        // insert the within replication counters
        insertWithinRepCounters(model.currentReplicationId, model.counters)
        // insert the batch statistics if available
        if (model.batchingElement != null) {
            val rMap = model.batchingElement!!.allResponseBatchStatisticsAsMap
            val twMap = model.batchingElement!!.allTimeWeightedBatchStatisticsAsMap
            insertResponseVariableBatchStatistics(model.currentReplicationId, rMap)
            insertTimeWeightedBatchStatistics(model.currentReplicationId, twMap)
        }
    }

    internal fun afterExperiment(model: Model) {
        // finalize current simulation run record
        finalizeCurrentSimulationRun(model)
        // insert across replication response statistics
        insertAcrossRepResponses(model.responses)
        // insert across replication counter statistics
        insertAcrossRepResponsesForCounters(model.counters)
        // insert the histogram data
        insertHistogramResponses(model.histograms)
        // insert the frequency data
        insertFrequencyResponses(model.frequencies)
        insertTimeSeriesResponses(model.timeSeriesResponses)
    }

    private fun insertTimeSeriesResponses(responses: List<TimeSeriesResponseCIfc>) {
        val list = mutableListOf<TimeSeriesResponseTableData>()
        for (response in responses) {
            val tsDataList = response.allTimeSeriesPeriodDataAsList()
            for (tsData in tsDataList) {
                val record = createTimeSeriesResponseTableRecord(tsData, currentSimRun!!.run_id)
                list.add(record)
            }
        }
        db.insertAllDbDataIntoTable(list, tableName = "time_series_response")
    }

    private fun createTimeSeriesResponseTableRecord(
        tsData: TimeSeriesPeriodData,
        runId: Int
    ): TimeSeriesResponseTableData {
        val record = TimeSeriesResponseTableData()
        record.element_id_fk = tsData.elementId
        record.sim_run_id_fk = runId
        record.rep_id = tsData.repNum
        record.stat_name = tsData.responseName
        record.period = tsData.period
        record.start_time = tsData.startTime
        record.end_time = tsData.endTime
        record.length = tsData.length
        record.value = tsData.value
        return record
    }

    private fun insertFrequencyResponses(frequencies: List<FrequencyResponseCIfc>) {
        val list = mutableListOf<FrequencyTableData>()
        for (freq in frequencies) {
            val freqRecords = createFrequencyDataRecords(freq, currentSimRun!!.run_id)
            list.addAll(freqRecords)
        }
        db.insertAllDbDataIntoTable(list, "frequency")
    }

    private fun createFrequencyDataRecords(
        freq: FrequencyResponseCIfc,
        simId: Int
    ): List<FrequencyTableData> {
        val list = mutableListOf<FrequencyTableData>()
        val freqData = freq.frequencyResponse.frequencyData()
        for (fd in freqData) {
            val record = FrequencyTableData()
            record.element_id_fk = freq.id
            record.sim_run_id_fk = simId
            record.name = freq.name
            record.cell_label = fd.cellLabel
            record.value = fd.value
            if (!fd.count.isNaN() && fd.count.isFinite()) {
                record.count = fd.count
            }
            if (!fd.cum_count.isNaN() && fd.cum_count.isFinite()) {
                record.cum_count = fd.cum_count
            }
            if (!fd.proportion.isNaN() && fd.proportion.isFinite()) {
                record.proportion = fd.proportion
            }
            if (!fd.cumProportion.isNaN() && fd.cumProportion.isFinite()) {
                record.cum_proportion = fd.cumProportion
            }
            list.add(record)
        }
        return list;
    }

    private fun insertHistogramResponses(histograms: List<HistogramResponseCIfc>) {
        val list = mutableListOf<HistogramTableData>()
        for (h in histograms) {
            val histRecords = createHistogramDataRecords(h, currentSimRun!!.run_id)
            list.addAll(histRecords)
        }
        db.insertAllDbDataIntoTable(list, "histogram")
    }

    private fun createHistogramDataRecords(
        histResponse: HistogramResponseCIfc,
        simId: Int
    ): List<HistogramTableData> {
        val list = mutableListOf<HistogramTableData>()
        val histData = histResponse.histogram.histogramData()
        for (hd in histData) {
            val record = HistogramTableData()
            record.element_id_fk = histResponse.id
            record.sim_run_id_fk = simId
            record.response_id_fk = histResponse.response.id
            record.response_name = histResponse.response.name
            record.bin_label = hd.binLabel
            record.bin_num = hd.binNum
            if (!hd.binLowerLimit.isNaN() && hd.binLowerLimit.isFinite()) {
                record.bin_lower_limit = hd.binLowerLimit
            }
            if (!hd.binUpperLimit.isNaN() && hd.binUpperLimit.isFinite()) {
                record.bin_upper_limit = hd.binUpperLimit
            }
            if (!hd.binCount.isNaN() && hd.binCount.isFinite()) {
                record.bin_count = hd.binCount
            }
            if (!hd.cumCount.isNaN() && hd.cumCount.isFinite()) {
                record.bin_cum_count = hd.cumCount
            }
            if (!hd.proportion.isNaN() && hd.proportion.isFinite()) {
                record.bin_proportion = hd.proportion
            }
            if (!hd.cumProportion.isNaN() && hd.cumProportion.isFinite()) {
                record.bin_cum_proportion = hd.cumProportion
            }
            list.add(record)
        }
        return list;
    }

    private fun finalizeCurrentSimulationRun(model: Model) {
        currentSimRun?.last_rep_id = model.startingRepId + model.numberReplicationsCompleted - 1
        currentSimRun?.run_end_time_stamp = Clock.System.now().toEpochMilliseconds()
        currentSimRun?.run_error_msg = model.runErrorMsg
        db.updateDbDataInTable(currentSimRun!!)
        DatabaseIfc.logger.trace { "Finalized SimulationRun record for simulation: ${model.simulationName}" }
    }

    private fun reportExistingExperimentRecordError(model: Model) {
        val simName: String = model.simulationName
        val expName: String = model.experimentName
        KSL.logger.error {
            "An experiment record exists for simulation: $simName, and experiment: $expName in database ${db.label}. " +
                    "The user attempted to run a simulation for an experiment that has the same name as an existing " +
                    "experiment without allowing its data to be cleared. Consider explicitly clearing the data associated " +
                    "with the experiment by using the clearAllData() or deleteExperimentWithName(expName=$expName) functions " +
                    "prior to rerunning, or change the name of the experiment before simulating the model. This error " +
                    "prevents the user from accidentally losing data."
        }
        throw DataAccessException("An experiment record already exists with the experiment name $expName. Check the ksl.log for details.")
    }

    private fun createExperimentData(model: Model): ExperimentTableData {
        val record = ExperimentTableData()
        record.sim_name = model.simulationName
        record.exp_name = model.experimentName
        record.model_name = model.name
        record.num_chunks = model.numChunks
        if (!model.lengthOfReplication.isNaN() && model.lengthOfReplication.isFinite()) {
            record.length_of_rep = model.lengthOfReplication
        }
        record.length_of_warm_up = model.lengthOfReplicationWarmUp
        record.rep_allowed_exec_time = model.maximumAllowedExecutionTime.inWholeMilliseconds
        record.rep_init_option = model.replicationInitializationOption
        record.reset_start_stream_option = model.resetStartStreamOption
        record.antithetic_option = model.antitheticOption
        record.adv_next_sub_stream_option = model.advanceNextSubStreamOption
        record.num_stream_advances = model.numberOfStreamAdvancesPriorToRunning
        record.gc_after_rep_option = model.garbageCollectAfterReplicationFlag
        return record
    }

    private fun createSimulationRunData(model: Model): SimulationRunTableData {
        val record = SimulationRunTableData()
        record.exp_id_fk = currentExp.exp_id
        record.num_reps = model.numberOfReplications
        record.run_name = model.runName
        record.start_rep_id = model.startingRepId
        record.run_start_time_stamp = Clock.System.now().toEpochMilliseconds()
        return record
    }

    private fun createDbModelElement(element: ModelElement, expId: Int): ModelElementTableData {
        val dbm = ModelElementTableData()
        dbm.exp_id_fk = expId
        dbm.element_name = element.name
        dbm.element_id = element.id
        dbm.class_name = element::class.simpleName!!
        if (element.myParentModelElement != null) {
            dbm.parent_id_fk = element.myParentModelElement!!.id
            dbm.parent_name = element.myParentModelElement!!.name
        }
        dbm.left_count = element.leftTraversalCount
        dbm.right_count = element.rightTraversalCount
        return dbm
    }

    private fun createDbControlRecord(control: ControlIfc, expId: Int): ControlTableData {
        val c = ControlTableData()
        c.exp_id_fk = expId
        c.element_id_fk = control.elementId
        c.key_name = control.keyName
        if (!control.value.isNaN() && control.value.isFinite()) {
            c.control_value = control.value
        }
        if (!control.lowerBound.isNaN() && control.lowerBound.isFinite()) {
            c.lower_bound = control.lowerBound
        }
        if (!control.upperBound.isNaN() && control.upperBound.isFinite()) {
            c.upper_bound = control.upperBound
        }
        c.property_name = control.propertyName
        c.control_type = control.type.toString()
        c.comment = control.comment
        return c
    }

    private fun createDbRvParameterRecord(rvParamData: RVParameterData, expId: Int): RvParameterTableData {
        val rvp = RvParameterTableData()
        rvp.exp_id_fk = expId
        rvp.element_id_fk = rvParamData.elementId
        rvp.class_name = rvParamData.clazzName
        rvp.data_type = rvParamData.dataType
        rvp.rv_name = rvParamData.rvName
        rvp.param_name = rvParamData.paramName
        rvp.param_value = rvParamData.paramValue
        return rvp
    }

    private fun createWithinRepStatRecord(repId: Int, response: ResponseCIfc, simId: Int): WithinRepStatTableData {
        val r = WithinRepStatTableData()
        r.element_id_fk = response.id
        r.sim_run_id_fk = simId
        r.rep_id = repId
        val s = response.withinReplicationStatistic
        r.stat_name = s.name
        if (!s.count.isNaN() && s.count.isFinite()) {
            r.stat_count = s.count
        }
        if (!s.weightedAverage.isNaN() && s.weightedAverage.isFinite()) {
            r.average = s.weightedAverage
        }
        if (!s.min.isNaN() && s.min.isFinite()) {
            r.minimum = s.min
        }
        if (!s.max.isNaN() && s.max.isFinite()) {
            r.maximum = s.max
        }
        if (!s.weightedSum.isNaN() && s.weightedSum.isFinite()) {
            r.weighted_sum = s.weightedSum
        }
        if (!s.sumOfWeights.isNaN() && s.sumOfWeights.isFinite()) {
            r.sum_of_weights = s.sumOfWeights
        }
        if (!s.weightedSumOfSquares.isNaN() && s.weightedSumOfSquares.isFinite()) {
            r.weighted_ssq = s.weightedSumOfSquares
        }
        if (!s.lastValue.isNaN() && s.lastValue.isFinite()) {
            r.last_value = s.lastValue
        }
        if (!s.lastWeight.isNaN() && s.lastWeight.isFinite()) {
            r.last_weight = s.lastWeight
        }
        return r
    }

    private fun createWithinRepCounterRecord(
        repId: Int,
        counter: CounterCIfc,
        simId: Int
    ): WithinRepCounterStatTableData {
        val r = WithinRepCounterStatTableData()
        r.element_id_fk = counter.id
        r.sim_run_id_fk = simId
        r.rep_id = repId
        r.stat_name = counter.name
        if (!counter.value.isNaN() && counter.value.isFinite()) {
            r.last_value = counter.value
        }
        return r
    }

    private fun createAcrossRepStatRecord(response: IdentityIfc, simId: Int, s: StatisticIfc): AcrossRepStatTableData {
        val r = AcrossRepStatTableData()
        r.element_id_fk = response.id
        r.sim_run_id_fk = simId
        r.stat_name = s.name
        if (!s.count.isNaN() && s.count.isFinite()) {
            r.stat_count = s.count
        }
        if (!s.average.isNaN() && s.average.isFinite()) {
            r.average = s.average
        }
        if (!s.standardDeviation.isNaN() && s.standardDeviation.isFinite()) {
            r.std_dev = s.standardDeviation
        }
        if (!s.standardError.isNaN() && s.standardError.isFinite()) {
            r.std_err = s.standardError
        }
        if (!s.halfWidth.isNaN() && s.halfWidth.isFinite()) {
            r.half_width = s.halfWidth
        }
        if (!s.confidenceLevel.isNaN() && s.confidenceLevel.isFinite()) {
            r.conf_level = s.confidenceLevel
        }
        if (!s.min.isNaN() && s.min.isFinite()) {
            r.minimum = s.min
        }
        if (!s.max.isNaN() && s.max.isFinite()) {
            r.maximum = s.max
        }
        if (!s.sum.isNaN() && s.sum.isFinite()) {
            r.sum_of_obs = s.sum
        }
        if (!s.deviationSumOfSquares.isNaN() && s.deviationSumOfSquares.isFinite()) {
            r.dev_ssq = s.deviationSumOfSquares
        }
        if (!s.lastValue.isNaN() && s.lastValue.isFinite()) {
            r.last_value = s.lastValue
        }
        if (!s.kurtosis.isNaN() && s.kurtosis.isFinite()) {
            r.kurtosis = s.kurtosis
        }
        if (!s.skewness.isNaN() && s.skewness.isFinite()) {
            r.skewness = s.skewness
        }
        if (!s.lag1Covariance.isNaN() && s.lag1Covariance.isFinite()) {
            r.lag1_cov = s.lag1Covariance
        }
        if (!s.lag1Correlation.isNaN() && s.lag1Correlation.isFinite()) {
            r.lag1_corr = s.lag1Correlation
        }
        if (!s.vonNeumannLag1TestStatistic.isNaN() && s.vonNeumannLag1TestStatistic.isFinite()) {
            r.von_neumann_lag1_stat = s.vonNeumannLag1TestStatistic
        }
        if (!s.numberMissing.isNaN() && s.numberMissing.isFinite()) {
            r.num_missing_obs = s.numberMissing
        }
        return r
    }

    private fun createBatchStatRecord(
        repId: Int,
        response: ResponseCIfc,
        simId: Int,
        s: BatchStatisticIfc
    ): BatchStatTableData {
        val r = BatchStatTableData()
        r.element_id_fk = response.id
        r.sim_run_id_fk = simId
        r.rep_id = repId
        r.stat_name = s.name
        if (!s.count.isNaN() && s.count.isFinite()) {
            r.stat_count = s.count
        }
        if (!s.average.isNaN() && s.average.isFinite()) {
            r.average = s.average
        }
        if (!s.standardDeviation.isNaN() && s.standardDeviation.isFinite()) {
            r.std_dev = s.standardDeviation
        }
        if (!s.standardError.isNaN() && s.standardError.isFinite()) {
            r.std_err = s.standardError
        }
        if (!s.halfWidth.isNaN() && s.halfWidth.isFinite()) {
            r.half_width = s.halfWidth
        }
        if (!s.confidenceLevel.isNaN() && s.confidenceLevel.isFinite()) {
            r.conf_level = s.confidenceLevel
        }
        if (!s.min.isNaN() && s.min.isFinite()) {
            r.minimum = s.min
        }
        if (!s.max.isNaN() && s.max.isFinite()) {
            r.maximum = s.max
        }
        if (!s.sum.isNaN() && s.sum.isFinite()) {
            r.sum_of_obs = s.sum
        }
        if (!s.deviationSumOfSquares.isNaN() && s.deviationSumOfSquares.isFinite()) {
            r.dev_ssq = s.deviationSumOfSquares
        }
        if (!s.lastValue.isNaN() && s.lastValue.isFinite()) {
            r.last_value = s.lastValue
        }
        if (!s.kurtosis.isNaN() && s.kurtosis.isFinite()) {
            r.kurtosis = s.kurtosis
        }
        if (!s.skewness.isNaN() && s.skewness.isFinite()) {
            r.skewness = s.skewness
        }
        if (!s.lag1Covariance.isNaN() && s.lag1Covariance.isFinite()) {
            r.lag1_cov = s.lag1Covariance
        }
        if (!s.lag1Correlation.isNaN() && s.lag1Correlation.isFinite()) {
            r.lag1_corr = s.lag1Correlation
        }
        if (!s.vonNeumannLag1TestStatistic.isNaN() && s.vonNeumannLag1TestStatistic.isFinite()) {
            r.von_neumann_lag1_stat = s.vonNeumannLag1TestStatistic
        }
        if (!s.numberMissing.isNaN() && s.numberMissing.isFinite()) {
            r.num_missing_obs = s.numberMissing
        }
        r.min_batch_size = s.minBatchSize.toDouble()
        r.min_num_batches = s.minNumBatches.toDouble()
        r.max_num_batches_multiple = s.minNumBatchesMultiple.toDouble()
        r.max_num_batches = s.maxNumBatches.toDouble()
        r.num_rebatches = s.numRebatches.toDouble()
        r.current_batch_size = s.currentBatchSize.toDouble()
        if (!s.amountLeftUnbatched.isNaN() && s.amountLeftUnbatched.isFinite()) {
            r.amt_unbatched = s.amountLeftUnbatched
        }
        if (!s.totalNumberOfObservations.isNaN() && s.totalNumberOfObservations.isFinite()) {
            r.total_num_obs = s.totalNumberOfObservations
        }
        return r
    }

    private fun insertModelElementRecords(elements: List<ModelElement>) {
        val list = mutableListOf<ModelElementTableData>()
        for (element in elements) {
            val dbModelElement = createDbModelElement(element, currentExp.exp_id)
            list.add(dbModelElement)
        }
        db.insertAllDbDataIntoTable(list, "model_element")
    }

    private fun insertDbControlRecords(controls: List<ControlIfc>) {
        val list = mutableListOf<ControlTableData>()
        for (c in controls) {
            val cr = createDbControlRecord(c, currentExp.exp_id)
            list.add(cr)
        }
        db.insertAllDbDataIntoTable(list, "control")
    }

    private fun insertDbRvParameterRecords(pData: List<RVParameterData>) {
        val list = mutableListOf<RvParameterTableData>()
        for (param in pData) {
            val r = createDbRvParameterRecord(param, currentExp.exp_id)
            list.add(r)
        }
        db.insertAllDbDataIntoTable(list, "rv_parameter")
    }

    private fun insertWithinRepResponses(repId: Int, responses: List<ResponseCIfc>) {
        val list = mutableListOf<WithinRepStatTableData>()
        for (response in responses) {
            val withinRepStatRecord = createWithinRepStatRecord(repId, response, currentSimRun!!.run_id)
            list.add(withinRepStatRecord)
        }
        db.insertAllDbDataIntoTable(list, "within_rep_stat")
    }

    private fun insertWithinRepCounters(repId: Int, counters: List<CounterCIfc>) {
        val list = mutableListOf<WithinRepCounterStatTableData>()
        for (counter in counters) {
            val withinRepCounterRecord = createWithinRepCounterRecord(repId, counter, currentSimRun!!.run_id)
            list.add(withinRepCounterRecord)
        }
        db.insertAllDbDataIntoTable(list, "within_rep_counter_stat")
    }

    private fun insertAcrossRepResponses(responses: List<ResponseCIfc>) {
        val list = mutableListOf<AcrossRepStatTableData>()
        for (response in responses) {
            val s = response.acrossReplicationStatistic
            val acrossRepStatRecord = createAcrossRepStatRecord(response, currentSimRun!!.run_id, s)
            list.add(acrossRepStatRecord)
        }
        db.insertAllDbDataIntoTable(list, "across_rep_stat")
    }

    private fun insertAcrossRepResponsesForCounters(counters: List<CounterCIfc>) {
        val list = mutableListOf<AcrossRepStatTableData>()
        for (counter in counters) {
            val s = counter.acrossReplicationStatistic
            val acrossRepCounterRecord = createAcrossRepStatRecord(counter, currentSimRun!!.run_id, s)
            list.add(acrossRepCounterRecord)
        }
        db.insertAllDbDataIntoTable(list, "across_rep_stat")
    }

    private fun insertResponseVariableBatchStatistics(repId: Int, rMap: Map<ResponseCIfc, BatchStatisticIfc>) {
        val list = mutableListOf<BatchStatTableData>()
        for (entry in rMap.entries.iterator()) {
            val r = entry.key
            val bs = entry.value
            val batchStatRecord = createBatchStatRecord(repId, r, currentSimRun!!.run_id, bs)
            list.add(batchStatRecord)
        }
        db.insertAllDbDataIntoTable(list, "batch_stat")
    }

    private fun insertTimeWeightedBatchStatistics(repId: Int, twMap: Map<TWResponseCIfc, BatchStatisticIfc>) {
        val list = mutableListOf<BatchStatTableData>()
        for (entry in twMap.entries.iterator()) {
            val tw = entry.key
            val bs = entry.value
            val batchStatRecord = createBatchStatRecord(repId, tw, currentSimRun!!.run_id, bs)
            list.add(batchStatRecord)
        }
        db.insertAllDbDataIntoTable(list, "batch_stat")
    }

    // -------------------------------------------------------------------------
    // Internal DTO-based insert/update methods for SnapshotBatchWriter.
    // These are thin wrappers over the underlying Database calls.  All existing
    // private insert methods above are unchanged; sequential KSLDatabaseObserver
    // path continues to call them exclusively.
    // -------------------------------------------------------------------------

    /** Inserts the experiment record; populates [data].exp_id with the generated key. */
    internal fun insertExperimentRecord(data: ExperimentTableData) {
        checkStreamAdvanceFits(data)
        db.insertDbDataIntoTable(data)
    }

    /**
     *  True when the experiment table stores the number of stream advances in a 32-bit column, as
     *  databases made by earlier releases do on Derby and PostgreSQL. SQLite's INTEGER holds 64 bits.
     */
    private val myStreamAdvanceColumnIs32Bit: Boolean by lazy {
        val product = db.getConnection().use { it.metaData.databaseProductName }
        if (product.contains("SQLite", ignoreCase = true)) {
            false
        } else {
            db.tableMetaData("experiment")
                .firstOrNull { it.name.equals("num_stream_advances", ignoreCase = true) }
                ?.type == java.sql.Types.INTEGER
        }
    }

    /**
     *  Refuses, with a message that says what to do, an experiment whose stream advance does not fit
     *  the database's column, rather than letting the insert fail inside the database driver.
     */
    private fun checkStreamAdvanceFits(data: ExperimentTableData) {
        if (data.num_stream_advances > Int.MAX_VALUE && myStreamAdvanceColumnIs32Bit) {
            throw IllegalStateException(
                "The database $label stores the number of stream advances as INTEGER, so it cannot record " +
                        "${data.num_stream_advances}. It was made by an earlier KSL release; use a new database, " +
                        "whose column is BIGINT."
            )
        }
    }

    /** Inserts the simulation run record; populates [data].run_id with the generated key. */
    internal fun insertSimulationRunRecord(data: SimulationRunTableData) {
        db.insertDbDataIntoTable(data)
    }

    /** Updates the simulation run record (end timestamp, last rep, error message). */
    internal fun updateSimulationRunRecord(data: SimulationRunTableData) {
        db.updateDbDataInTable(data)
    }

    internal fun insertModelElementData(data: List<ModelElementTableData>) {
        db.insertAllDbDataIntoTable(data, "model_element")
    }

    internal fun insertControlData(data: List<ControlTableData>) {
        db.insertAllDbDataIntoTable(data, "control")
    }

    internal fun insertRvParameterData(data: List<RvParameterTableData>) {
        db.insertAllDbDataIntoTable(data, "rv_parameter")
    }

    internal fun insertWithinRepStatData(data: List<WithinRepStatTableData>) {
        db.insertAllDbDataIntoTable(data, "within_rep_stat")
    }

    internal fun insertWithinRepCounterStatData(data: List<WithinRepCounterStatTableData>) {
        db.insertAllDbDataIntoTable(data, "within_rep_counter_stat")
    }

    internal fun insertBatchStatData(data: List<BatchStatTableData>) {
        db.insertAllDbDataIntoTable(data, "batch_stat")
    }

    internal fun insertAcrossRepStatData(data: List<AcrossRepStatTableData>) {
        db.insertAllDbDataIntoTable(data, "across_rep_stat")
    }

    internal fun insertHistogramData(data: List<HistogramTableData>) {
        db.insertAllDbDataIntoTable(data, "histogram")
    }

    internal fun insertFrequencyData(data: List<FrequencyTableData>) {
        db.insertAllDbDataIntoTable(data, "frequency")
    }

    internal fun insertTimeSeriesResponseData(data: List<TimeSeriesResponseTableData>) {
        db.insertAllDbDataIntoTable(data, "time_series_response")
    }

    /**
     * Returns the observations for the named experiment and the named statistical response
     * from the within replication data. If the experiment name [expNameStr] is not found, then an empty
     * array is returned. If the experiment is found, but the response name [statNameStr] is not
     * found, then an empty array is returned.
     * @return the array of replication responses for the named response or counter. If a replication
     * does not have observations of the response, then Double.NaN will be provided as the value. The
     * size of the array is determined by the number of replications in the experiment.
     */
    fun withinReplicationObservationsFor(expNameStr: String, statNameStr: String): DoubleArray {
        val expMap = replicationDataArraysByExperimentAndResponse()
        if (!expMap.containsKey(expNameStr)) {
            return doubleArrayOf()
        }
        // get the response
        val repMap = expMap[expNameStr]!!
        if (!repMap.containsKey(statNameStr)) {
            return doubleArrayOf()
        }
        return repMap[statNameStr]!!
//        var df = withinRepViewStatistics
//        val exp_name by column<String>()
//        val stat_name by column<String>()
//        val rep_value by column<Double>()
//        val rep_id by column<Double>()
//        df = df.filter { exp_name() == expNameStr && stat_name() == statNameStr }
//        df = df.select(rep_id, rep_value).sortBy(rep_id).select(rep_value)
//        val values = df.values()
//        val result = DoubleArray(values.count())
//        for ((index, v) in values.withIndex()) {
//            result[index] = v as Double
//        }
//        return result
    }

    /**
     * This prepares a map that can be used with MultipleComparisonAnalyzer. If the set of
     * simulation runs does not contain the provided experiment names, then an IllegalArgumentException
     * occurs.  If there are multiple simulation runs with the same experiment name, then
     * an IllegalArgumentException occurs. In other words, when running the experiments, the user
     * must make the experiment names unique in order for this map to be built.
     *
     * @param expNames     The set of experiment names for with the responses need extraction, must not
     *                     be empty
     * @param responseName the name of the response variable, time weighted variable or counter. If the
     * response name is not associated with the experiment, then an empty array will be returned.
     * @return a map with key exp_name containing an array of values, each value from each replication
     */
    fun withinReplicationViewMapForExperiments(expNames: List<String>, responseName: String): Map<String, DoubleArray> {
        require(expNames.isNotEmpty()) { "The list of experiment names was empty" }
        val eNames = experimentNames
        for (name in expNames) {
            if (!eNames.contains(name)) {
                throw IllegalArgumentException("There were no simulation runs with the experiment name $name")
            }
        }
        // all supplied experiments are within the data
        val expMap = replicationDataArraysByExperimentAndResponse()
        val theMap = mutableMapOf<String, DoubleArray>()
        for (name in expNames) {
//            theMap[name] = withinReplicationObservationsFor(name, responseName)
            val repArray = expMap[name]!![responseName]
            theMap[name] = repArray ?: doubleArrayOf()
        }
        return theMap
    }

    /**
     * This prepares a map that can be used with MultipleComparisonAnalyzer and
     * returns the MultipleComparisonAnalyzer. If the set of
     * simulation runs does not contain the provided experiment name, then an IllegalArgumentException
     * occurs.  If there are multiple simulation runs with the same experiment name, then
     * an IllegalArgumentException occurs. In other words, when running the experiments, the user
     * must make the experiment names unique in order for this map to be built.
     *
     * @param expNames     The set of experiment names for with the responses need extraction, must not be null
     * @param responseName the name of the response variable, time weighted variable or counter
     * @return a configured MultipleComparisonAnalyzer
     */
    fun multipleComparisonAnalyzerFor(expNames: List<String>, responseName: String): MultipleComparisonAnalyzer {
        val map = withinReplicationViewMapForExperiments(expNames, responseName)
        val mca = MultipleComparisonAnalyzer(map, responseName = responseName)
        mca.label = responseName
        return mca
    }

    companion object {
        /** The table of double-array parameter values, made by a run's first array-parameter row. */
        internal const val ARRAY_PARAMETER_TABLE = "rv_array_parameter"

        /** One row per value of each double-array parameter of a run, for [expId]. */
        internal fun arrayParameterRecords(data: List<RVArrayParameterData>, expId: Int): List<RvArrayParameterTableData> =
            data.flatMap { d ->
                d.values.mapIndexed { i, v ->
                    RvArrayParameterTableData(
                        exp_id_fk = expId, element_id_fk = d.elementId, class_name = d.clazzName, rv_name = d.rvName,
                        param_name = d.paramName, array_index = i, param_value = v
                    )
                }
            }

        private fun arrayParameterTableSQL(schema: String): List<String> = listOf(
            """CREATE TABLE $schema.RV_ARRAY_PARAMETER
            (
                RV_ARRAY_PARAM_ID INTEGER GENERATED ALWAYS AS IDENTITY (START WITH 1 INCREMENT BY 1) NOT NULL PRIMARY KEY,
                EXP_ID_FK         INTEGER          NOT NULL,
                ELEMENT_ID_FK     INTEGER          NOT NULL,
                CLASS_NAME        VARCHAR(510)     NOT NULL,
                RV_NAME           VARCHAR(510)     NOT NULL,
                PARAM_NAME        VARCHAR(510)     NOT NULL,
                ARRAY_INDEX       INTEGER          NOT NULL,
                PARAM_VALUE       DOUBLE PRECISION NOT NULL
            )""".trimIndent(),
            """ALTER TABLE $schema.RV_ARRAY_PARAMETER
                ADD CONSTRAINT RV_ARRAY_PARAM_EXP_ID_FK FOREIGN KEY (EXP_ID_FK)
                REFERENCES $schema.EXPERIMENT (EXP_ID) ON DELETE CASCADE""".trimIndent(),
            """ALTER TABLE $schema.RV_ARRAY_PARAMETER
                ADD CONSTRAINT RV_ARRAY_PARAM_MODEL_ELEMENT_FK FOREIGN KEY (EXP_ID_FK, ELEMENT_ID_FK)
                REFERENCES $schema.MODEL_ELEMENT (EXP_ID_FK, ELEMENT_ID) ON DELETE CASCADE""".trimIndent()
        )

        private fun arrayParameterTableSQLite(): List<String> = listOf(
            """CREATE TABLE RV_ARRAY_PARAMETER
            (
                RV_ARRAY_PARAM_ID INTEGER PRIMARY KEY,
                EXP_ID_FK         INTEGER          NOT NULL,
                ELEMENT_ID_FK     INTEGER          NOT NULL,
                CLASS_NAME        VARCHAR(510)     NOT NULL,
                RV_NAME           VARCHAR(510)     NOT NULL,
                PARAM_NAME        VARCHAR(510)     NOT NULL,
                ARRAY_INDEX       INTEGER          NOT NULL,
                PARAM_VALUE       DOUBLE PRECISION NOT NULL,
                FOREIGN KEY (EXP_ID_FK, ELEMENT_ID_FK)
                    REFERENCES MODEL_ELEMENT (EXP_ID_FK, ELEMENT_ID) ON DELETE CASCADE
            )""".trimIndent()
        )

        @JvmStatic
        val TableNames: List<String> = listOf(
            "time_series_response", "frequency", "histogram",
            "batch_stat", "within_rep_counter_stat", "across_rep_stat", "within_rep_stat",
            "rv_parameter", "control", "model_element", "simulation_run", "experiment"
        )

        @JvmStatic
        val ViewNames: List<String> = listOf(
            "within_rep_response_view", "within_rep_counter_view", "within_rep_view", "exp_stat_rep_view",
            "across_rep_view", "batch_stat_view", "pw_diff_within_rep_view"
        )

        const val SCHEMA_NAME = "KSL_DB"

        @JvmStatic
        val dbDir: Path = KSL.dbDir

        /**
         * Formerly the working-directory location that KSL schema-creation scripts
         * were copied into (from their classpath resources) so they could be executed
         * as files. Schema scripts are now executed directly from their classpath
         * resources (see `executeSchemaResource`), so this directory is no longer
         * created or used and may not exist.
         */
        @Deprecated(
            "KSL schema scripts are executed directly from classpath resources; " +
                "this directory is no longer used and may not exist."
        )
        @JvmStatic
        val dbScriptsDir: Path
            get() = KSL.outDir.resolve("dbScript")

        /**
         * Loads the KSL schema-creation script named [resourceName] from the classpath
         * and executes it against [db]. The script is read straight from the resource
         * stream and parsed exactly as the file-based path parses a script file (via
         * `DatabaseIfc.parseQueriesInString`), so embedded-database creation does not
         * depend on copying the script to a working-directory file — and thus on the
         * launch directory being writable. This makes creation behave identically in
         * IDE runs, tests, and packaged or headless servers.
         *
         * @param db the database to execute the schema script against
         * @param resourceName the classpath resource name of the SQL creation script
         * @throws DataAccessException if the resource is missing on the classpath or
         *   the script does not fully execute
         */
        private fun executeSchemaResource(db: Database, resourceName: String) {
            val script = this::class.java.classLoader.getResourceAsStream(resourceName)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: throw DataAccessException(
                    "Required KSL schema resource '$resourceName' was not found on the classpath"
                )
            val executed = db.executeCommands(DatabaseIfc.parseQueriesInString(script))
            if (!executed) {
                throw DataAccessException("The schema resource '$resourceName' did not fully execute")
            }
        }

        /** This method creates the database on disk and configures it to hold KSL simulation data.
         *
         * @param dbName the name of the database
         * @param dbDirectory the directory containing the database. By default, KSL.dbDir.
         * @return an empty embedded SQLite database configured to hold KSL simulation results
         */
        @JvmStatic
        @JvmOverloads
        fun createSQLiteKSLDatabase(dbName: String, dbDirectory: Path = dbDir): Database {
            DatabaseIfc.logger.debug { "Create SQLite Database for KSLDatabase: $dbName at path $dbDirectory" }
            val database = SQLiteDb.createDatabase(dbName, dbDirectory)
            // database.defaultSchemaName = "main"
            executeSchemaResource(database, "KSL_SQLite.sql")
            return database
        }

        /** This method creates the database on disk and configures it to hold KSL simulation data.
         *
         * @param dbName the name of the database
         * @param dbDirectory the directory containing the database. By default, KSL.dbDir.
         *
         * @return an empty embedded SQLite database configured to hold KSL simulation results
         */
        @JvmStatic
        @JvmOverloads
        fun createKSLDatabase(dbName: String, dbDirectory: Path = dbDir): KSLDatabase {
            val db = createSQLiteKSLDatabase(dbName, dbDirectory)
            return KSLDatabase(db)
        }

        /** This method creates the database on disk and configures it to hold KSL simulation data.
         *
         * @param dbName the name of the database
         * @param dbDirectory the directory containing the database. By default, KSL.dbDir.
         * @return an empty embedded Derby database configured to hold KSL simulation results
         */
        @Deprecated(
            "Derby is retired and will be removed in the next release; use createH2KSLDatabase",
            ReplaceWith("createH2KSLDatabase(dbName, dbDirectory)")
        )
        @Suppress("DEPRECATION")
        @JvmStatic
        @JvmOverloads
        fun createEmbeddedDerbyKSLDatabase(dbName: String, dbDirectory: Path = dbDir): Database {
            DatabaseIfc.logger.debug { "Create Derby Database for KSLDatabase: $dbName at path $dbDirectory" }
            val derbyDatabase = DerbyDb.createDatabase(dbName, dbDirectory)
            executeKSLDbCreationScriptOnDatabase(derbyDatabase)
            derbyDatabase.defaultSchemaName = SCHEMA_NAME
            return derbyDatabase
        }

        /** Creates a new H2 file database `dbDirectory/dbName.mv.db` holding the KSL schema, in schema
         * `KSL_DB`, replacing one that exists.
         *
         * @param dbName the name of the database, with or without the `.mv.db` suffix
         * @param dbDirectory the directory to hold the database. By default, KSL.dbDir.
         * @return an empty H2 database configured to hold KSL simulation results
         */
        @JvmStatic
        @JvmOverloads
        fun createH2KSLDatabase(dbName: String, dbDirectory: Path = dbDir): KSLDatabase {
            DatabaseIfc.logger.debug { "Create H2 Database for KSLDatabase: $dbName at path $dbDirectory" }
            val db = H2Db.createDatabase(dbName, dbDirectory)
            return configureNewH2(db)
        }

        /** Creates a new H2 database in memory holding the KSL schema. It lives until its `close()`, or until
         * the JVM ends, and its data go with it; `saveToFile` keeps them in an H2 file. Two in-memory databases
         * never share tables, whatever their labels.
         *
         * @param label the label of the database
         * @return an empty in-memory database configured to hold KSL simulation results
         */
        @JvmStatic
        @JvmOverloads
        fun createInMemoryKSLDatabase(label: String = "ksl"): KSLDatabase {
            DatabaseIfc.logger.debug { "Create in-memory H2 Database for KSLDatabase: $label" }
            return configureNewH2(H2Db.createInMemoryDatabase(label))
        }

        private fun configureNewH2(db: H2Db): KSLDatabase {
            try {
                executeSchemaResource(db, "KSL_Db.sql")
                db.defaultSchemaName = SCHEMA_NAME
                return KSLDatabase(db)
            } catch (e: RuntimeException) {
                db.close()
                throw e
            }
        }

        /** Opens an existing H2 file database holding KSL results, for reading and writing, in schema `KSL_DB`.
         *
         * @param path the path to the database, with or without the `.mv.db` suffix
         * @return the results database
         * @throws IllegalStateException if the file is not an H2 database, or does not hold the KSL schema,
         * naming the tables that are missing; see [hasKSLSchema]
         */
        @JvmStatic
        fun openH2KSLDatabase(path: Path): KSLDatabase = wrapOpenedH2(H2Db.openDatabase(path))

        /** Opens an existing H2 file database holding KSL results, read-only, in schema `KSL_DB`. H2 holds the
         * read-only setting only when no other connection in this JVM has the file open.
         *
         * @param path the path to the database, with or without the `.mv.db` suffix
         * @return the results database
         * @throws IllegalStateException if the file is not an H2 database, or does not hold the KSL schema,
         * naming the tables that are missing; see [hasKSLSchema]
         */
        @JvmStatic
        fun openH2KSLDatabaseReadOnly(path: Path): KSLDatabase = wrapOpenedH2(H2Db.openDatabaseReadOnly(path))

        private fun wrapOpenedH2(db: H2Db): KSLDatabase {
            // the file is released whenever it cannot be wrapped
            try {
                db.defaultSchemaName = SCHEMA_NAME
                val missing = missingKSLTables(db)
                check(missing.isEmpty()) {
                    "The H2 database ${db.label} does not hold the KSL schema; missing tables: ${missing.joinToString()}"
                }
                return KSLDatabase(db)
            } catch (e: Exception) {
                db.close()
                throw e
            }
        }

        /** The KSL tables that the database does not hold in its default schema, so that it cannot be wrapped as
         * a [KSLDatabase]; empty when it can. A database made by an earlier release qualifies.
         *
         * @param db the database, with its default schema set to where the KSL tables would be
         */
        @JvmStatic
        fun missingKSLTables(db: Database): List<String> {
            val present = db.tableNames(db.defaultSchemaName).map { it.lowercase() }.toSet()
            return TableNames.filter { it.lowercase() !in present }
        }

        /** True when the database holds the KSL tables in its default schema, so that it can be wrapped as a
         * [KSLDatabase]; see [missingKSLTables].
         *
         * @param db the database, with its default schema set to where the KSL tables would be
         */
        @JvmStatic
        fun hasKSLSchema(db: Database): Boolean = missingKSLTables(db).isEmpty()

        /** True when [dropKSLSchema] can remove the KSL schema from the database: an H2 or Derby database that
         * holds a `KSL_DB` schema with the KSL tables.
         *
         * @param db the database
         */
        @JvmStatic
        @Suppress("DEPRECATION")
        fun canDropKSLSchema(db: Database): Boolean {
            val engine = db is H2Db || db.dataSource is org.apache.derby.jdbc.EmbeddedDataSource
            if (!engine || db.isClosed || !db.containsSchema(SCHEMA_NAME)) return false
            val present = db.tableNames(SCHEMA_NAME).map { it.lowercase() }.toSet()
            return TableNames.all { it.lowercase() in present }
        }

        /** Removes the KSL schema, its views and its tables, from an H2 or Derby database, by running the
         * resource script `KSL_DbDropScript.sql`. (PostgreSQL drops its schema with `DROP SCHEMA ... CASCADE`;
         * SQLite has no schema to drop.)
         *
         * @param db the database
         * @throws IllegalArgumentException if the database is not an H2 or Derby database holding the KSL schema;
         * see [canDropKSLSchema]
         */
        @JvmStatic
        fun dropKSLSchema(db: Database) {
            require(canDropKSLSchema(db)) {
                "The database ${db.label} is not an H2 or Derby database holding the $SCHEMA_NAME schema"
            }
            // the array-parameter table is in the database only once a run has needed it
            if (db.containsTable(ARRAY_PARAMETER_TABLE, SCHEMA_NAME)) {
                check(db.executeCommand("drop table $SCHEMA_NAME.$ARRAY_PARAMETER_TABLE")) {
                    "The table $SCHEMA_NAME.$ARRAY_PARAMETER_TABLE could not be dropped from ${db.label}"
                }
            }
            executeSchemaResource(db, "KSL_DbDropScript.sql")
        }

        /** Executes the KSL database creation script on the database if the database does not already
         * have a KSL_DB schema. If the database already contains a KSL_DB schema then the creation
         * script is not executed. This method assumes that the underlying data source supports schemas.
         * For example, SQLite does not support schemas.
         *
         * @param db the database
         */
        @JvmStatic
        fun executeKSLDbCreationScriptOnDatabase(db: Database) {
            if (!db.containsSchema(SCHEMA_NAME)) {
                DatabaseIfc.logger.warn { "The database ${db.label} does not contain schema $SCHEMA_NAME" }
                DatabaseIfc.logger.warn { "Assume the schema has not been made and execute the creation script KSL_Db.sql" }
                executeSchemaResource(db, "KSL_Db.sql")
                DatabaseIfc.logger.debug { "Executed the creation script KSL_Db.sql for ${db.label}" }
            }
        }

        /**
         * Creates a new KSLDatabase. If the database contains a schema called "ksl_db"
         * it is dropped via cascade.
         *
         * @param dbServerName    the name of the database server, must not be null
         * @param dbName          the name of the database, must not be null
         * @param user            the user
         * @param pWord           the password
         * @return a reference to a KSLDatabase
         */
        @JvmStatic
        @JvmOverloads
        fun createPostgresSQLKSLDatabase(
            dbName: String,
            dbServerName: String = "localhost",
            user: String = "postgres",
            pWord: String = ""
        ): KSLDatabase {
            DatabaseIfc.logger.debug { "Create Postgres Database for KSLDatabase: $dbName" }
            val props: Properties = PostgresDb.createProperties(dbServerName, dbName, user, pWord)
            val db = Database.createDatabaseFromProperties(props)
            db.executeCommand("DROP SCHEMA IF EXISTS ksl_db CASCADE")
            executeKSLDbCreationScriptOnDatabase(db)
            db.defaultSchemaName = "ksl_db"
            return KSLDatabase(db)
        }

        /**
         * Creates a reference to a KSLDatabase. This method assumes that the data source
         * has an existing properly configured KSL schema. If it does not, an exception occurs. If it has
         * one the data from previous simulations remains. If the clear data option is
         * set to true then the data WILL be deleted immediately.
         *
         * @param clearDataOption whether the data will be deleted when the KSLDatabase instance is created
         * @param dbServerName    the name of the database server, must not be null
         * @param dbName          the name of the database, must not be null
         * @param user            the user
         * @param pWord           the password
         * @return a reference to a KSLDatabase
         */
        @JvmStatic
        @JvmOverloads
        fun connectPostgresKSLDatabase(
            clearDataOption: Boolean = false,
            dbName: String,
            dbServerName: String = "localhost",
            user: String = "postgres",
            pWord: String = ""
        ): KSLDatabase {
            val props: Properties = PostgresDb.createProperties(dbServerName, dbName, user, pWord)
            val kslDatabase: KSLDatabase = connectKSLDatabase(clearDataOption, props)
            DatabaseIfc.logger.debug { "Connected to a postgres KSL database ${kslDatabase.db.dbURL} " }
            return kslDatabase
        }

        /**
         * Creates a reference to a KSLDatabase. This method assumes that the data source
         * has an existing properly configured KSL schema. If it does not, an exception occurs. If it has
         * one the data from previous simulation runs will be deleted if the
         * clear data option is true. The deletion occurs immediately if configured as true.
         *
         * @param clearDataOption whether the data will be cleared of prior experiments when created
         * @param dBProperties    appropriately configured HikariCP datasource properties
         * @return a reference to a KSLDatabase
         */
        @JvmStatic
        @JvmOverloads
        fun connectKSLDatabase(
            clearDataOption: Boolean = false,
            dBProperties: Properties,
        ): KSLDatabase {
            val db: Database = Database.createDatabaseFromProperties(dBProperties)
            if (!db.containsSchema(KSLDatabase.SCHEMA_NAME)){
                throw KSLDatabaseNotConfigured()
            }
            db.defaultSchemaName = "ksl_db"
            return KSLDatabase(db, clearDataOption)
        }

    }
}

data class ExperimentTableData(
    var exp_id: Int = -1,
    var sim_name: String = "",
    var model_name: String = "",
    var exp_name: String = "",
    var num_chunks: Int = 1,
    var length_of_rep: Double? = null,
    var length_of_warm_up: Double? = null,
    var rep_allowed_exec_time: Long? = null,
    var rep_init_option: Boolean = true,
    var reset_start_stream_option: Boolean = false,
    var antithetic_option: Boolean = false,
    var adv_next_sub_stream_option: Boolean = true,
    var num_stream_advances: Long = -1,
    var gc_after_rep_option: Boolean = false
) : DbTableData("experiment", keyFields = listOf("exp_id"), autoIncField = true)

data class SimulationRunTableData(
    var run_id: Int = -1,
    var exp_id_fk: Int = -1,
    var run_name: String = "",
    var num_reps: Int = -1,
    var start_rep_id: Int = -1,
    var last_rep_id: Int? = null,
    var run_start_time_stamp: Long? = null,
    var run_end_time_stamp: Long? = null,
    var run_error_msg: String? = null
) : DbTableData("simulation_run", keyFields = listOf("run_id"), autoIncField = true)

data class ModelElementTableData(
    var exp_id_fk: Int = -1,
    var element_id: Int = -1,
    var element_name: String = "",
    var class_name: String = "",
    var parent_id_fk: Int? = null,
    var parent_name: String? = null,
    var left_count: Int = -1,
    var right_count: Int = -1
) : DbTableData("model_element", keyFields = listOf("exp_id_fk", "element_id"))

data class ControlTableData(
    var control_id: Int = -1,
    var exp_id_fk: Int = -1,
    var element_id_fk: Int = -1,
    var key_name: String = "",
    var control_value: Double? = null,
    var lower_bound: Double? = null,
    var upper_bound: Double? = null,
    var property_name: String = "",
    var control_type: String = "",
    var comment: String? = null
) : DbTableData("control", keyFields = listOf("control_id"), autoIncField = true)

data class RvParameterTableData(
    var rv_param_id: Int = -1,
    var exp_id_fk: Int = -1,
    var element_id_fk: Int = -1,
    var class_name: String = "",
    var data_type: String = "",
    var rv_name: String = "",
    var param_name: String = "",
    var param_value: Double = Double.NaN
) : DbTableData("rv_parameter", keyFields = listOf("rv_param_id"), autoIncField = true)

/** One value of a double-array parameter that a run used: the table made by a run's first array-parameter row. */
data class RvArrayParameterTableData(
    var rv_array_param_id: Int = -1,
    var exp_id_fk: Int = -1,
    var element_id_fk: Int = -1,
    var class_name: String = "",
    var rv_name: String = "",
    var param_name: String = "",
    var array_index: Int = -1,
    var param_value: Double = Double.NaN
) : DbTableData("rv_array_parameter", keyFields = listOf("rv_array_param_id"), autoIncField = true)

data class WithinRepStatTableData(
    var id: Int = -1,
    var element_id_fk: Int = -1,
    var sim_run_id_fk: Int = -1,
    var rep_id: Int = -1,
    var stat_name: String = "",
    var stat_count: Double? = null,
    var average: Double? = null,
    var minimum: Double? = null,
    var maximum: Double? = null,
    var weighted_sum: Double? = null,
    var sum_of_weights: Double? = null,
    var weighted_ssq: Double? = null,
    var last_value: Double? = null,
    var last_weight: Double? = null
) : DbTableData("within_rep_stat", keyFields = listOf("id"), autoIncField = true)

data class WithinRepCounterStatTableData(
    var id: Int = -1,
    var element_id_fk: Int = -1,
    var sim_run_id_fk: Int = -1,
    var rep_id: Int = -1,
    var stat_name: String = "",
    var last_value: Double? = null
) : DbTableData("within_rep_counter_stat", keyFields = listOf("id"), autoIncField = true)

data class AcrossRepStatTableData(
    var id: Int = -1,
    var element_id_fk: Int = -1,
    var sim_run_id_fk: Int = -1,
    var stat_name: String = "",
    var stat_count: Double? = null,
    var average: Double? = null,
    var std_dev: Double? = null,
    var std_err: Double? = null,
    var half_width: Double? = null,
    var conf_level: Double? = null,
    var minimum: Double? = null,
    var maximum: Double? = null,
    var sum_of_obs: Double? = null,
    var dev_ssq: Double? = null,
    var last_value: Double? = null,
    var kurtosis: Double? = null,
    var skewness: Double? = null,
    var lag1_cov: Double? = null,
    var lag1_corr: Double? = null,
    var von_neumann_lag1_stat: Double? = null,
    var num_missing_obs: Double? = null
) : DbTableData("across_rep_stat", keyFields = listOf("id"), autoIncField = true)

data class BatchStatTableData(
    var id: Int = -1,
    var element_id_fk: Int = -1,
    var sim_run_id_fk: Int = -1,
    var rep_id: Int = -1,
    var stat_name: String = "",
    var stat_count: Double? = null,
    var average: Double? = null,
    var std_dev: Double? = null,
    var std_err: Double? = null,
    var half_width: Double? = null,
    var conf_level: Double? = null,
    var minimum: Double? = null,
    var maximum: Double? = null,
    var sum_of_obs: Double? = null,
    var dev_ssq: Double? = null,
    var last_value: Double? = null,
    var kurtosis: Double? = null,
    var skewness: Double? = null,
    var lag1_cov: Double? = null,
    var lag1_corr: Double? = null,
    var von_neumann_lag1_stat: Double? = null,
    var num_missing_obs: Double? = null,
    var min_batch_size: Double? = null,
    var min_num_batches: Double? = null,
    var max_num_batches_multiple: Double? = null,
    var max_num_batches: Double? = null,
    var num_rebatches: Double? = null,
    var current_batch_size: Double? = null,
    var amt_unbatched: Double? = null,
    var total_num_obs: Double? = null
) : DbTableData("batch_stat", keyFields = listOf("id"), autoIncField = true)

data class HistogramTableData(
    var id: Int = -1,
    var element_id_fk: Int = -1,
    var sim_run_id_fk: Int = -1,
    var response_id_fk: Int = -1,
    var response_name: String = "",
    var bin_label: String = "",
    var bin_num: Int = -1,
    var bin_lower_limit: Double? = null,
    var bin_upper_limit: Double? = null,
    var bin_count: Double? = null,
    var bin_cum_count: Double? = null,
    var bin_proportion: Double? = null,
    var bin_cum_proportion: Double? = null
) : DbTableData("histogram", keyFields = listOf("id"), autoIncField = true)

data class FrequencyTableData(
    var id: Int = -1,
    var element_id_fk: Int = -1,
    var sim_run_id_fk: Int = -1,
    var name: String = "",
    var cell_label: String = "",
    var value: Int = -1,
    var count: Double? = null,
    var cum_count: Double? = null,
    var proportion: Double? = null,
    var cum_proportion: Double? = null
) : DbTableData("frequency", keyFields = listOf("id"), autoIncField = true)

data class TimeSeriesResponseTableData(
    var id: Int = -1,
    var element_id_fk: Int = -1,
    var sim_run_id_fk: Int = -1,
    var rep_id: Int = -1,
    var stat_name: String = "",
    var period: Int = -1,
    var start_time: Double? = null,
    var end_time: Double? = null,
    var length: Double? = null,
    var value: Double? = null
) : DbTableData("time_series_response", keyFields = listOf("id"), autoIncField = true)

data class WithinRepResponseViewData(
    var exp_name: String = "",
    var run_name: String = "",
    var num_reps: Int = -1,
    var start_rep_id: Int = -1,
    var last_rep_id: Int = -1,
    var stat_name: String = "",
    var rep_id: Int = -1,
    var average: Double? = null
) : TabularData("within_rep_response_view")

data class WithinRepCounterViewData(
    var exp_name: String = "",
    var run_name: String = "",
    var num_reps: Int = -1,
    var start_rep_id: Int = -1,
    var last_rep_id: Int = -1,
    var stat_name: String = "",
    var rep_id: Int = -1,
    var last_value: Double? = null
) : TabularData("within_rep_counter_view")

data class WithinRepViewData(
    var exp_name: String = "",
    var run_name: String = "",
    var num_reps: Int = -1,
    var start_rep_id: Int = -1,
    var last_rep_id: Int = -1,
    var stat_name: String = "",
    var rep_id: Int = -1,
    var rep_value: Double? = null
) : TabularData("within_rep_view")

data class ExpStatRepViewData(
    var exp_name: String = "",
    var stat_name: String = "",
    var rep_id: Int = -1,
    var rep_value: Double? = null
) : TabularData("exp_stat_rep_view")

data class AcrossRepViewData(
    var exp_name: String = "",
    var stat_name: String = "",
    var stat_count: Double? = null,
    var average: Double? = null,
    var std_dev: Double? = null
) : TabularData("across_rep_view")

data class BatchStatViewData(
    var exp_name: String = "",
    var run_name: String = "",
    var rep_id: Int = -1,
    var stat_name: String = "",
    var stat_count: Double? = null,
    var average: Double? = null,
    var std_dev: Double? = null
) : TabularData("batch_stat_view")

data class PWDiffWithinRepViewData(
    var sim_name: String = "",
    var stat_name: String = "",
    var rep_id: Int = -1,
    var a_exp_name: String = "",
    var a_value: Double? = null,
    var b_exp_name: String = "",
    var b_value: Double? = null,
    var diff_name: String = "",
    var a_minus_b: Double? = null
) : TabularData("pw_diff_within_rep_view")

data class TimeSeriesResponseViewData(
    var exp_name: String = "",
    var element_id_fk: Int = -1,
    var sim_run_id_fk: Int = -1,
    var stat_name: String = "",
    var period: Int = -1,
    var start_time: Double? = null,
    var end_time: Double? = null,
    var stat_count: Double? = null,
    var average: Double? = null,
    var std_dev: Double? = null,
    var minimum: Double? = null,
    var maximum: Double? = null,
) : TabularData("time_series_response_across_rep_view")

class KSLDatabaseNotConfigured(msg: String = "KSLDatabase: The supplied database was not configured as a KSLDatabase!") :
    RuntimeException(msg)
