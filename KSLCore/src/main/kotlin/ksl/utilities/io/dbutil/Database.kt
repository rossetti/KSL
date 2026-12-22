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

//import org.ktorm.database.Database
//import org.ktorm.logging.Slf4jLoggerAdapter
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import ksl.utilities.io.KSL
import ksl.utilities.io.OutputDirectory
import org.apache.derby.jdbc.EmbeddedDataSource
import java.nio.file.Path
import java.sql.Connection
import java.util.*
import javax.sql.DataSource

open class Database @JvmOverloads constructor(
    final override val dataSource: DataSource,
    final override var label: String,
    final override var defaultSchemaName: String? = null
) : DatabaseIfc {

    final override var outputDirectory: OutputDirectory = KSL.myOutputDir

    private val lazyLongLastingConnection: Lazy<Connection> = lazy { getConnection() }
    final override val longLastingConnection: Connection
        get() = lazyLongLastingConnection.value

    @Volatile
    private var closed: Boolean = false

    /**
     *  True once [close] has been called. A closed database refuses new connections.
     */
    val isClosed: Boolean
        get() = closed

    /**
     *  True when the database lives in memory rather than in a file or on a server. Only an H2 database
     *  made by `H2Db.createInMemoryDatabase` (or the factories built on it) lives in memory.
     */
    open val isInMemory: Boolean
        get() = false

    /**
     *  Whether the database is read-only now, from its connection's metadata: true for a read-only open,
     *  such as `SQLiteDb.openDatabaseReadOnly` or `H2Db.openDatabaseReadOnly`, and for a file that cannot be
     *  written, which H2 opens read-only by itself.
     *
     *  @throws IllegalStateException if the database is closed; see [isClosed]
     */
    val isReadOnly: Boolean
        get() = getConnection().use { it.isReadOnly || it.metaData.isReadOnly }

    /**
     *  True when [saveToFile] can save this database: an H2 database, in memory or on file. A SQLite or
     *  Derby database is already a file, and a PostgreSQL database lives on its server.
     */
    open val canSaveToFile: Boolean
        get() = false

    /**
     *  Saves the database to a new H2 file. The copy is exact: schema, rows, identity positions and views.
     *  The saved file opens with `H2Db.openDatabase` and, for a KSL results database, with
     *  `KSLDatabase.openH2KSLDatabase`.
     *
     *  @param path the path of the file to write, with or without the `.mv.db` suffix; a relative path is
     *  resolved against `KSL.dbDir`
     *  @param replace if true, an existing H2 database at the path is replaced; otherwise it is refused
     *  @return the path of the `.mv.db` file written
     *  @throws IllegalArgumentException if this database cannot be saved (see [canSaveToFile]), or if a
     *  database exists at the path and [replace] is false
     *  @throws IllegalStateException if the database is closed, or if the existing file is open
     */
    @JvmOverloads
    open fun saveToFile(path: Path, replace: Boolean = false): Path {
        require(canSaveToFile) { "Only an H2 database can be saved to a file; database $label is not an H2 database" }
        error("saveToFile must be implemented by a database that can save itself")
    }

    /**
     *  Saves the database to a new H2 file named [dbName] in `KSL.dbDir`; see the `Path` form.
     *
     *  @param dbName the name of the database, with or without the `.mv.db` suffix
     *  @param replace if true, an existing H2 database with the name is replaced; otherwise it is refused
     *  @return the path of the `.mv.db` file written
     */
    @JvmOverloads
    fun saveToFile(dbName: String, replace: Boolean = false): Path = saveToFile(Path.of(dbName), replace)

    /**
     *  Called by [close] after the long-lasting connection has closed and before a closable data source
     *  is closed, for an engine that must be told to stop. This one does nothing.
     */
    protected open fun shutDown() {}

    /**
     * Releases the resources this database holds so its backing files can be deleted or replaced.
     * Idempotent. After close the database is unusable: [getConnection] throws, and metadata and query
     * operations route through [longLastingConnection], which is now closed.
     *
     * - Closes the single long-lived JDBC connection ([longLastingConnection]) if it was ever
     *   opened. A held connection is what locks the SQLite `.db` file on Windows; closing it
     *   releases the file.
     * - For an embedded Derby database, additionally issues the engine shutdown, because Derby
     *   keeps the database booted — holding `db.lck` — after every connection is closed, until an
     *   explicit `;shutdown=true`.
     * - Calls [shutDown], which frees an in-memory H2 database.
     * - If [dataSource] is a pool (a HikariCP `HikariDataSource`, used by the properties/Postgres
     *   path), closes it too. The plain embedded SQLite/Derby data sources are not `AutoCloseable`,
     *   so this is a no-op for them.
     */
    override fun close() {
        if (closed) return
        closed = true
        if (lazyLongLastingConnection.isInitialized()) {
            runCatching { lazyLongLastingConnection.value.close() }
                .onFailure { DatabaseIfc.logger.warn(it) { "Failed to close the long-lasting connection for database $label" } }
        }
        // Derby's shutdown stays here, keyed on its data source, so that every Derby database is shut down
        // however it was made; it goes when Derby does.
        @Suppress("DEPRECATION")
        (dataSource as? EmbeddedDataSource)?.let { eds ->
            runCatching { DerbyDb.shutDownDatabase(Path.of(eds.databaseName)) }
                .onFailure { DatabaseIfc.logger.warn(it) { "Failed to shut down embedded Derby database ${eds.databaseName}" } }
        }
        shutDown()
        (dataSource as? AutoCloseable)?.let { pool ->
            runCatching { pool.close() }
                .onFailure { DatabaseIfc.logger.warn(it) { "Failed to close the data source for database $label" } }
        }
    }

    /**
     *  A new connection from the data source; the caller closes it.
     *
     *  @throws IllegalStateException if the database is closed; see [isClosed]
     */
    final override fun getConnection(): Connection {
        check(!closed) { "The database $label is closed" }
        return super.getConnection()
    }

    final override val dbURL: String? = getConnection().use { it.metaData?.url }

    init {
        DatabaseIfc.logger.info { "Initialized Database $label with URL = $dbURL" }
    }

//    val db = Database.connect(dataSource, logger = Slf4jLoggerAdapter(DatabaseIfc.logger))

    override fun toString(): String {
        return asString()
    }

    companion object {

        //    val nonUserDefinedSysSchemas = setOf("SYS", "SYSIBM", "pg_catalog", "information_schema", "pg_toast" )

        /** This constructs a database on disk.
         * The database will contain empty tables based on the table definitions.
         *
         * @param tableDefinitions an example set of table definitions based on DbTableData specifications
         * @param dbName the name of the database
         * @param dbDirectory the directory containing the database. By default, KSL.dbDir.
         * @param deleteIfExists If true, an existing database in the supplied directory with
         * the same name will be deleted and an empty database will be constructed.
         * @param dbType The type of database (SQLite, H2 or Derby). The default is SQLite.
         * @return a database
         */
        @JvmOverloads
        @JvmStatic
        @Suppress("DEPRECATION") // the Derby branch, which goes when Derby does
        fun createSimpleDb(
            tableDefinitions: Set<DbTableData>,
            dbName: String,
            dbDirectory: Path = KSL.dbDir,
            deleteIfExists: Boolean = true,
            dbType: EmbeddedDbType = EmbeddedDbType.SQLITE
        ): Database {
            return when (dbType) {
                EmbeddedDbType.SQLITE -> {
                    SQLiteDb(tableDefinitions, dbName, dbDirectory, deleteIfExists)
                }
                EmbeddedDbType.H2 -> {
                    val exists = H2Db.databaseExists(dbName, dbDirectory)
                    val db = if (exists && !deleteIfExists) H2Db.openDatabase(dbName, dbDirectory)
                    else H2Db.createDatabase(dbName, dbDirectory)
                    try {
                        db.createSimpleDbTables(tableDefinitions)
                    } catch (e: RuntimeException) {
                        db.close()
                        throw e
                    }
                    db
                }
                EmbeddedDbType.DERBY -> {
                    DerbyDb(tableDefinitions, dbName, dbDirectory, deleteIfExists)
                }
            }
        }

        /** This constructs an H2 database in memory holding empty tables based on the table definitions.
         * It lives until its `close()`, or until the JVM ends; `saveToFile` keeps it in an H2 file.
         *
         * @param tableDefinitions an example set of table definitions based on DbTableData specifications. A
         * property named as an H2 keyword is refused; see `H2Db.reservedPropertyNames`.
         * @param dbName the label of the database
         * @return the database
         */
        @JvmStatic
        fun createInMemorySimpleDb(tableDefinitions: Set<DbTableData>, dbName: String): Database {
            val db = H2Db.createInMemoryDatabase(dbName)
            try {
                db.createSimpleDbTables(tableDefinitions)
            } catch (e: RuntimeException) {
                db.close()
                throw e
            }
            return db
        }

        /** Helper method for making a database
         *
         * @param dBProperties the properties, must not be null
         * @return the created database
         */
        @JvmStatic
        fun createDatabaseFromProperties(dBProperties: Properties): Database {
            val ds: DataSource = dataSource(dBProperties)
            val user = dBProperties.getProperty("dataSource.user")
            val name = dBProperties.getProperty("dataSource.databaseName")
            val dbLabel = user + "_" + name
            return Database(ds, dbLabel)
        }

        /**
         * Assumes that the properties are appropriately configured to create a DataSource
         * via  HikariCP
         *
         * @param properties the properties
         * @return a pooled connection DataSource
         */
        @JvmStatic
        fun dataSource(properties: Properties): DataSource {
            val config = HikariConfig(properties)
            return HikariDataSource(config)
        }

        /**
         * @param pathToPropertiesFile must not be null
         * @return a DataSource for making a database
         */
        @JvmStatic
        fun dataSource(pathToPropertiesFile: Path): DataSource {
            val config = HikariConfig(pathToPropertiesFile.toString())
            return HikariDataSource(config)
        }

    }

}