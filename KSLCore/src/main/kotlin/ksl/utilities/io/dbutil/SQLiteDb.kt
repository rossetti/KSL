package ksl.utilities.io.dbutil

import ksl.utilities.io.KSL
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteDataSource
import org.sqlite.SQLiteOpenMode
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import javax.sql.DataSource

/**
 *  Facilitates the creation of a database backed by SQLite. The database
 *  will be empty.
 *
 * @param dbName the name of the database
 * @param dbDirectory the directory containing the database. By default, KSL.dbDir.
 * @param deleteIfExists If true, an existing database in the supplied directory with
 * the same name will be deleted and an empty database will be constructed.
 * @return an SQLite configured database
 */
@Suppress("LeakingThis")
open class SQLiteDb @JvmOverloads constructor(
    dbName: String,
    dbDirectory: Path = KSL.dbDir,
    deleteIfExists: Boolean = true
) : Database(dataSource = createDataSource(dbDirectory.resolve(dbName)), label = dbName) {

    init {
        if (deleteIfExists) {
            val pathToDb = dbDirectory.resolve(dbName)
            // if it exists, delete it
            if (Files.exists(pathToDb)) {
                deleteDatabase(pathToDb)
            }
        }
    }

    /** This constructs a simple SQLite database on disk.
     * The database will contain empty tables based on the table definitions.
     *  If the database already exists on disk, it will be deleted and recreated.
     *
     * @param tableDefinitions an example set of table definitions based on DbTableData specifications
     * @param dbName the name of the database
     * @param dbDirectory the directory containing the database. By default, KSL.dbDir.
     * @param deleteIfExists If true, an existing database in the supplied directory with
     * the same name will be deleted and an empty database will be constructed.
     * @return an empty embedded SQLite database
     */
    @JvmOverloads
    constructor(
        tableDefinitions: Set<DbTableData>,
        dbName: String,
        dbDirectory: Path = KSL.dbDir,
        deleteIfExists: Boolean = true
    ) : this(dbName, dbDirectory, deleteIfExists) {
        createSimpleDbTables(tableDefinitions)
    }

    companion object : EmbeddedDbIfc {

        private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

        /**
         * Checks if a file is a SQLite database, by SQLite's file header. A zero-length file is accepted too:
         * SQLite treats it as an empty database, and `createDatabase` leaves one until the first write.
         *
         * @param path the path to the database file, must not be null
         * @return true if the path points to a SQLite database file
         */
        @JvmStatic
        override fun isDatabase(path: Path): Boolean {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                return false
            }
            return try {
                if (Files.size(path) == 0L) return true
                val bytes = ByteArray(SQLITE_HEADER.size)
                val read = Files.newInputStream(path).use { it.readNBytes(bytes, 0, bytes.size) }
                read == SQLITE_HEADER.size && bytes.contentEquals(SQLITE_HEADER)
            } catch (e: IOException) {
                false
            }
        }

        /**
         * Deletes a SQLite database
         * Strategy:
         * - simply deletes the file at the end of the path
         * - it may or not be a valid SQLiteDatabase
         *
         * @param pathToDb the path to the database file, must not be null
         */
        @JvmStatic
        override fun deleteDatabase(pathToDb: Path) {
            try {
                Files.deleteIfExists(pathToDb)
                DatabaseIfc.logger.debug { "Deleting existing SQLite database $pathToDb" }
            } catch (e: IOException) {
                throw DataAccessException("Unable to delete SQLite database $pathToDb")
            }
        }

        /**
         * @param pathToDb the path to the database file, must not be null
         * @return the data source
         */
        @JvmStatic
        override fun createDataSource(pathToDb: Path): DataSource {
            val ds = SQLiteDataSource()
            ds.databaseName = pathToDb.toString()
            // there is a bug in the SQLiteDataSource class, it will not work without setting the URL
            // even though the name of the database has been set.
            ds.url = "jdbc:sqlite:$pathToDb"
            ds.config = createDefaultConfiguration()
            DatabaseIfc.logger.debug { "Created SQLite data source $pathToDb" }
            return ds
        }

        /** Creates a recommended configuration that has been tested for
         * performance.  https://ericdraken.com/sqlite-performance-testing/
         *
         * @param readOnly indicates read only mode
         * @return the configuration
         */
        @JvmStatic
        @JvmOverloads
        fun createDefaultConfiguration(readOnly: Boolean = false): SQLiteConfig {
            val config = SQLiteConfig()
            val cacheSize = 1000
            val pageSize = 8192
            config.setReadOnly(readOnly)
            config.setTempStore(SQLiteConfig.TempStore.MEMORY) // Hold indices in memory
            config.setCacheSize(cacheSize)
            config.setPageSize(pageSize)
            config.setJournalSizeLimit(cacheSize * pageSize)
            config.setOpenMode(SQLiteOpenMode.NOMUTEX)
            config.setLockingMode(SQLiteConfig.LockingMode.NORMAL)
            config.transactionMode = SQLiteConfig.TransactionMode.IMMEDIATE
            config.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL)
            config.enforceForeignKeys(true)
            // If read-only, then use the existing journal, if any
            // removed to prevent creation of shm and wal files
//        if (!readOnly) {
//            config.setJournalMode(SQLiteConfig.JournalMode.WAL);
//        }
            return config
        }

        /**
         * If the database already exists it is deleted
         *
         * @param dbName the name of the SQLite database. Must not be null
         * @param dbDir  a path to the directory to hold the database. Must not be null
         * @return the created database
         */
        @JvmStatic
        override fun createDatabase(dbName: String, dbDir: Path): Database {
            val pathToDb = dbDir.resolve(dbName)
            // if it exists, delete it
            if (Files.exists(pathToDb)) {
                deleteDatabase(pathToDb)
            }
            val ds: DataSource = createDataSource(pathToDb)
            return Database(ds, dbName)
        }

        /**
         * The database file must already exist at the path
         *
         * @param pathToDb the path to the database file, must not be null
         * @return the database
         */
        @JvmStatic
        fun openDatabaseReadOnly(pathToDb: Path): Database {
            check(isDatabase(pathToDb)) { "The path does represent a valid SQLite database $pathToDb" }
            // must exist and be at path
            val dataSource: SQLiteDataSource = createDataSource(pathToDb) as SQLiteDataSource
            dataSource.setReadOnly(true)
            return Database(dataSource, pathToDb.fileName.toString())
        }

        /**
         * The database file must already exist at the path
         *
         * @param pathToDb the path to the database file, must not be null
         * @return the database
         */
        @JvmStatic
        override fun openDatabase(pathToDb: Path): Database {
            check(isDatabase(pathToDb)) { "The path does represent a valid SQLite database $pathToDb" }
            // must exist and be at path
            val dataSource: SQLiteDataSource = createDataSource(pathToDb) as SQLiteDataSource
            return Database(dataSource, pathToDb.fileName.toString())
        }

    }

}