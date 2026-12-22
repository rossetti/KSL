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

import ksl.observers.ModelElementObserver
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.io.KSL

/** The observer is automatically attached to the model upon creation. Use startObserving() or stopObserving() as needed.
 *
 * The observer does not close its database. To collect results in memory, with no file to name or clean up, pass
 * `KSLDatabase.createInMemoryKSLDatabase()` (or use `createInMemoryKSLDatabaseObserver`), and close the database
 * when done with it; `saveToFile` keeps its contents in an H2 file.
 *
 * @param model the model to observe
 * @param db the properly configured databased to hold KSL related results. By default, a new SQLite file named for
 * the simulation in the model's database directory
 * @param clearDataBeforeExperimentOption indicates whether data should be cleared before each experiment. The
 * default is false. Data will not be cleared if multiple simulations of the same model are executed within
 * the same execution frame. An error is issued if the experiment name has not changed.
 */
class KSLDatabaseObserver @JvmOverloads constructor(
    private val model: Model,
    val db: KSLDatabase = KSLDatabase("${model.simulationName}.db".replace(" ", "_"), model.outputDirectory.dbDir),
    var clearDataBeforeExperimentOption: Boolean = false
) {

    private val myObserver = SimulationDatabaseObserver()

    init {
        model.attachModelElementObserver(myObserver)
//        db.label = model.simulationName.replace(" ", "_").plus("_KSL_DB")
        db.outputDirectory = model.outputDirectory
    }

    /**
     * Tells the observer to stop collecting simulation result data
     */
    fun stopObserving() {
        model.detachModelElementObserver(myObserver)
    }

    /**
     * Tells a stopped observer to start collecting simulation result data
     */
    fun startObserving() {
        if (!model.isModelElementObserverAttached(myObserver)) {
            model.attachModelElementObserver(myObserver)
        }
    }

    private inner class SimulationDatabaseObserver : ModelElementObserver() {
        override fun beforeExperiment(modelElement: ModelElement) {
            super.beforeExperiment(modelElement)
            val simName: String = model.simulationName
            val expName: String = model.experimentName
            Model.logger.debug { "KSLDatabaseObserver.beforeExperiment(${modelElement.name}):  $expName of simulation $simName for db ${db.label}" }
            Model.logger.debug { "KSLDatabaseObserver.beforeExperiment(${modelElement.name}):  clearDataBeforeExperimentOption = $clearDataBeforeExperimentOption" }
            DatabaseIfc.logger.debug { "KSLDatabaseObserver.beforeExperiment(${modelElement.name}):  $expName of simulation $simName for db ${db.label}" }
            DatabaseIfc.logger.debug { "KSLDatabaseObserver.beforeExperiment(${modelElement.name}):  clearDataBeforeExperimentOption = $clearDataBeforeExperimentOption" }
            //handle clearing of database here
            if (clearDataBeforeExperimentOption) {
                db.clearSimulationData(model)
                Model.logger.debug { "KSLDatabaseObserver cleared data for experiment $expName of simulation $simName for db ${db.label}" }
                DatabaseIfc.logger.debug { "KSLDatabaseObserver cleared data for experiment $expName of simulation $simName for db ${db.label}" }
            } else {
                Model.logger.debug { "KSLDatabaseObserver no clear option set for experiment $expName of simulation $simName for db ${db.label}" }
                DatabaseIfc.logger.debug { "KSLDatabaseObserver no clear option set for experiment $expName of simulation $simName for db ${db.label}" }
                if (model.numChunks > 1) {
                    Model.logger.debug { "Run ${model.runName} is a chunk of Experiment $expName of simulation $simName for db ${db.label}." }
                    // WARN because chunked ACROSS_REP_STAT results change how the database contents must be interpreted
                    Model.logger.warn { "KSLDatabase ACROSS_REP_STAT results only reflect the results for each individual chunk, not the overall experiment for db ${db.label}" }
                    DatabaseIfc.logger.debug { "Run ${model.runName} is a chunk of Experiment $expName of simulation $simName for db ${db.label}." }
                    DatabaseIfc.logger.warn { "KSLDatabase ACROSS_REP_STAT results only reflect the results for each individual chunk, not the overall experiment for db ${db.label}" }
                }
            }
            // experiment record may exist if run is a chunk
            db.beforeExperiment(model)
            Model.logger.debug { "Before Experiment: KSLDatabaseObserver set up the database for run ${model.runName} of experiment $expName of simulation $simName for db ${db.label}" }
            DatabaseIfc.logger.debug { "Before Experiment: KSLDatabaseObserver set up the database for run ${model.runName} of experiment $expName of simulation $simName for db ${db.label}" }
        }

        override fun afterReplication(modelElement: ModelElement) {
            super.afterReplication(modelElement)
            db.afterReplication(model)
            val simName: String = model.simulationName
            val expName: String = model.experimentName
            Model.logger.debug { "After replication ${model.currentReplicationId}: KSLDatabaseObserver inserted replication results for experiment $expName of simulation $simName for db ${db.label}" }
        }

        override fun afterExperiment(modelElement: ModelElement) {
            super.afterExperiment(modelElement)
            db.afterExperiment(model)
            val simName: String = model.simulationName
            val expName: String = model.experimentName
            Model.logger.debug { "After Experiment: KSLDatabaseObserver inserted across replication results for experiment $expName of simulation $simName for db ${db.label}" }
        }
    }

    companion object {

        /**
         *  An observer writing to a new SQLite file named for the simulation in the model's database directory.
         *
         *  @param model the model to observe
         */
        @JvmStatic
        fun createSQLiteKSLDatabaseObserver(model: Model): KSLDatabaseObserver {
            return KSLDatabaseObserver(model)
        }

        /**
         *  An observer writing to a new H2 file `dbName.mv.db` in the model's database directory, replacing one
         *  that exists.
         *
         *  @param model the model to observe
         *  @param dbName the name of the database. By default, the simulation's name.
         */
        @JvmStatic
        @JvmOverloads
        fun createH2KSLDatabaseObserver(
            model: Model,
            dbName: String = model.simulationName.replace(" ", "_")
        ): KSLDatabaseObserver {
            val kslDb = KSLDatabase.createH2KSLDatabase(dbName, model.outputDirectory.dbDir)
            return KSLDatabaseObserver(model, kslDb, false)
        }

        /**
         *  An observer writing to a new in-memory results database labeled with the simulation's name. The
         *  database is the observer's `db`; close it when done with it, and use its `saveToFile` to keep it.
         *
         *  @param model the model to observe
         */
        @JvmStatic
        fun createInMemoryKSLDatabaseObserver(model: Model): KSLDatabaseObserver {
            val kslDb = KSLDatabase.createInMemoryKSLDatabase(model.simulationName)
            return KSLDatabaseObserver(model, kslDb, false)
        }

        /**
         *  An observer writing to a new embedded Derby database named for the simulation.
         *
         *  @param model the model to observe
         */
        @Deprecated(
            "Derby is retired and will be removed in the next release; use createH2KSLDatabaseObserver",
            ReplaceWith("createH2KSLDatabaseObserver(model)")
        )
        @Suppress("DEPRECATION")
        @JvmStatic
        fun createDerbyKSLDatabaseObserver(model: Model): KSLDatabaseObserver {
            val db = KSLDatabase.createEmbeddedDerbyKSLDatabase(
                model.simulationName.replace(" ", "_"),
                model.outputDirectory.dbDir
            )
            val kslDb = KSLDatabase(db, false)
            return KSLDatabaseObserver(model, kslDb, false)
        }

        /**
         *  Creates a Postgres KSL based database and returns a KSLDatabaseObserver
         *  configured to observe the supplied model. The database will have a schema called "ksl_db" created if
         *  it does not exist.  If it already exists, it will be dropped and recreated. All current data
         *  will be deleted.
         *
         *  @param model the model to observe
         *  @param dbName the name of the database that the user is logging into. Defaults to "postgres"
         *  This is typically the user's name because users are given a database
         *  @param dbServerName the name of the postgres server, defaults to "localhost"
         *  @param user the username, defaults to "postgres"
         *  @param pWord the password as a string, defaults to ""
         */
        @JvmStatic
        @JvmOverloads
        fun createPostgresKSLDatabaseObserver(
            model: Model,
            dbName: String,
            dbServerName: String = "localhost",
            user: String = "postgres",
            pWord: String = ""
        ): KSLDatabaseObserver {
            val kslDb = KSLDatabase.createPostgresSQLKSLDatabase(
                dbName = dbName, dbServerName = dbServerName, user = user, pWord = pWord)
            return KSLDatabaseObserver(model, db = kslDb)
        }
    }
}