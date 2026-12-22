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

import ksl.utilities.io.KSL
import org.h2.jdbcx.JdbcDataSource
import org.h2.util.ParserUtil
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * An H2 database, on file or in memory. H2 is a pure-Java embedded database; KSL uses it as its second embedded
 * database beside SQLite, for KSL results databases and for simple-table databases.
 *
 * A file database `name` is the single file `name.mv.db` (plus `name.trace.db` when H2 traces). Every factory in the
 * companion returns an `H2Db`. KSL connects as user `sa` with an empty password, H2's own defaults, so H2's tools open
 * KSL's files and KSL opens theirs. Every URL that KSL makes sets `NON_KEYWORDS=VALUE`, so that a column named `VALUE`
 * (the KSL schema has two) can be used on every connection.
 *
 * **Open files.** The process that opens an H2 file holds an operating-system lock on it, and a second process is
 * refused. KSL keeps a registry, for this JVM, of the files its `H2Db` objects hold open, and [isOpen], [isDatabase] and
 * [deleteDatabase] answer from it for those files without touching them. A connection to an H2 file made outside KSL
 * is not in the registry.
 *
 * **In memory.** [createInMemoryDatabase] makes a database that lives until its [close], under a name generated for
 * it, so that two in-memory databases never share tables. If it is never closed it lives until the JVM ends, and its
 * data go with the JVM. [saveToFile] keeps its contents in an H2 file.
 */
class H2Db private constructor(
    private val h2DataSource: JdbcDataSource,
    label: String,
    defaultSchemaName: String?,
    private val filePath: Path?
) : Database(h2DataSource, label, defaultSchemaName) {

    init {
        if (filePath == null) {
            // The first connection, made by Database's initializer, created the database. From now on a connection
            // may only find it: after close() no connection can create an empty database under the same name.
            h2DataSource.setURL(h2DataSource.getURL() + ";IFEXISTS=TRUE")
        } else {
            register(filePath, this)
        }
    }

    /**
     *  True when this database lives in memory rather than in a file.
     */
    override val isInMemory: Boolean
        get() = filePath == null

    /**
     *  The path of the database's `.mv.db` file, or null for an in-memory database.
     */
    val pathToDbFile: Path?
        get() = filePath?.let { mvFile(it) }

    override val canSaveToFile: Boolean
        get() = true

    override fun shutDown() {
        if (filePath == null) {
            // a connection from the data source itself: getConnection() refuses once the database is closed
            runCatching {
                h2DataSource.connection.use { it.createStatement().use { s -> s.execute("SHUTDOWN") } }
            }.onFailure { DatabaseIfc.logger.warn(it) { "Failed to shut down the in-memory H2 database $label" } }
        } else {
            unregister(filePath, this)
        }
    }

    /**
     *  Refuses a table whose property names are H2 keywords, which a table column cannot be named; see
     *  [reservedPropertyNames].
     */
    override fun <T : DbTableData> createSimpleDbTables(tableDefinitions: Set<T>, autoCreateSchema: Boolean) {
        val reserved = reservedPropertyNames(tableDefinitions)
        require(reserved.isEmpty()) {
            "H2 does not allow these property names as column names: " +
                    reserved.entries.joinToString("; ") { (table, names) -> "table $table: ${names.joinToString()}" } +
                    ". Rename the properties, or use SQLite."
        }
        super.createSimpleDbTables(tableDefinitions, autoCreateSchema)
    }

    override fun saveToFile(path: Path, replace: Boolean): Path {
        checkUsable()
        val target = resolve(path)
        val targetFile = mvFile(target)
        require(isValidPath(target)) { "An H2 database path cannot contain ';': $target" }
        require(filePath == null || filePath != target) { "The database cannot be saved over its own file $targetFile" }
        if (Files.exists(targetFile)) {
            require(replace) { "An H2 database already exists at $targetFile; pass replace = true to replace it" }
            check(!isOpen(targetFile)) { "The H2 database at $targetFile is open; close it before replacing it" }
        }
        Files.createDirectories(target.parent)
        // The copy is written beside the target under a staging name and moved into place only when it is complete,
        // so that a failure leaves an existing file as it was and no partial file behind.
        val staging = target.resolveSibling("${target.fileName}.saving-${System.nanoTime()}")
        val script = Files.createTempFile("ksl_h2_save", ".sql")
        try {
            getConnection().use { con ->
                con.createStatement().use { it.execute("SCRIPT TO ${sqlLiteral(script)}") }
            }
            // H2 scripts an in-memory database's tables as MEMORY tables, which in a file would load every row into
            // the heap on each open. The script quotes every identifier, so only the start of a statement is matched.
            // It also carries the in-memory database's DB_CLOSE_DELAY -1, which in a file would keep the file open
            // until the JVM ends; that setting is dropped, and the file closes with its last connection.
            val text = Files.readString(script, Charsets.UTF_8)
                .replace(Regex("(?m)^CREATE MEMORY TABLE "), "CREATE CACHED TABLE ")
                .replace(Regex("(?m)^SET DB_CLOSE_DELAY [^;]*;\\R?"), "")
            Files.writeString(script, text, Charsets.UTF_8)
            val ds = dataSource(fileURL(staging))
            ds.connection.use { con ->
                con.createStatement().use {
                    it.execute("RUNSCRIPT FROM ${sqlLiteral(script)}")
                    it.execute("SET DB_CLOSE_DELAY 0")
                }
            }
            deleteFiles(target)
            Files.move(mvFile(staging), targetFile)
        } finally {
            Files.deleteIfExists(script)
            deleteFiles(staging)
        }
        DatabaseIfc.logger.info { "Saved H2 database $label to $targetFile" }
        return targetFile
    }

    private fun checkUsable() {
        check(!isClosed) { "The database $label is closed" }
    }

    companion object : EmbeddedDbIfc {

        /** The suffix of an H2 database file. */
        const val FILE_SUFFIX = ".mv.db"

        /** The suffix of the trace file H2 writes beside a database file. */
        const val TRACE_SUFFIX = ".trace.db"

        private const val USER = "sa"
        private const val PASSWORD = ""
        private const val SETTINGS = ";NON_KEYWORDS=VALUE"
        private val HEADER = "H:2,".toByteArray(Charsets.ISO_8859_1)

        private val memoryCounter = AtomicInteger(0)

        /** The H2Db objects holding each file open in this JVM, by the absolute path without its suffix. */
        private val openFiles = ConcurrentHashMap<Path, MutableSet<H2Db>>()

        private fun register(path: Path, db: H2Db) {
            openFiles.compute(path) { _, set -> (set ?: ConcurrentHashMap.newKeySet()).apply { add(db) } }
        }

        private fun unregister(path: Path, db: H2Db) {
            openFiles.computeIfPresent(path) { _, set -> set.remove(db); if (set.isEmpty()) null else set }
        }

        private fun registered(path: Path): Boolean = openFiles[stripSuffix(path)]?.isNotEmpty() ?: false

        /**
         *  The path with any `.mv.db` suffix removed, resolved against [KSL.dbDir] when relative, and made absolute.
         */
        private fun resolve(path: Path): Path {
            val resolved = if (path.isAbsolute) path else KSL.dbDir.resolve(path)
            return stripSuffix(resolved.toAbsolutePath().normalize())
        }

        private fun stripSuffix(path: Path): Path {
            val name = path.fileName?.toString() ?: return path
            return if (name.endsWith(FILE_SUFFIX)) path.resolveSibling(name.removeSuffix(FILE_SUFFIX)) else path
        }

        private fun mvFile(base: Path): Path = base.resolveSibling(base.fileName.toString() + FILE_SUFFIX)

        private fun traceFile(base: Path): Path = base.resolveSibling(base.fileName.toString() + TRACE_SUFFIX)

        private fun fileURL(base: Path): String = "jdbc:h2:$base$SETTINGS"

        private fun dataSource(url: String, user: String = USER, password: String = PASSWORD): JdbcDataSource {
            val ds = JdbcDataSource()
            ds.setURL(url)
            ds.user = user
            ds.password = password
            return ds
        }

        private fun sqlLiteral(path: Path): String = "'" + path.toAbsolutePath().toString().replace("'", "''") + "'"

        private fun deleteFiles(base: Path) {
            Files.deleteIfExists(mvFile(base))
            Files.deleteIfExists(traceFile(base))
        }

        private fun labelOf(base: Path): String = base.fileName.toString()

        /**
         *  False when the path contains `;`, which an H2 URL cannot carry. The functions that create or open an H2
         *  file throw for such a path.
         *
         *  @param path the path to check
         */
        @JvmStatic
        fun isValidPath(path: Path): Boolean = !path.toString().contains(';')

        /**
         * Checks whether a path is an H2 database file: one of KSL's open H2 files, or a regular file that begins with
         * H2's file header. A file locked by another process, or made by H2's tools under another user, is
         * recognized. On Windows, where an open H2 file cannot be read through another handle, a `.mv.db` file whose
         * header cannot be read and that [isOpen] reports locked is taken to be H2.
         *
         * @param path the path to the `.mv.db` file
         * @return true if the path is an H2 database file
         */
        @JvmStatic
        override fun isDatabase(path: Path): Boolean {
            val name = path.fileName?.toString() ?: return false
            if (name.endsWith(FILE_SUFFIX) && registered(path.toAbsolutePath().normalize())) return true
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
            return try {
                val bytes = ByteArray(HEADER.size)
                val read = Files.newInputStream(path).use { it.readNBytes(bytes, 0, bytes.size) }
                read == HEADER.size && bytes.contentEquals(HEADER)
            } catch (e: IOException) {
                name.endsWith(FILE_SUFFIX) && isOpen(path.toAbsolutePath())
            }
        }

        /**
         * Whether the H2 file at the path is open now: held by one of KSL's `H2Db` objects in this JVM, or, for a file
         * KSL does not hold, locked by another process. A file that KSL holds is never touched, since closing any
         * channel on an H2 file in this JVM releases H2's lock on it.
         *
         * @param path the path to the database, with or without the `.mv.db` suffix
         * @return true if the database is open
         */
        @JvmStatic
        fun isOpen(path: Path): Boolean {
            val base = resolve(path)
            if (registered(base)) return true
            val file = mvFile(base)
            if (!Files.isRegularFile(file)) return false
            val writable = Files.isWritable(file)
            return try {
                val options = if (writable) arrayOf(StandardOpenOption.READ, StandardOpenOption.WRITE)
                else arrayOf(StandardOpenOption.READ)
                FileChannel.open(file, *options).use { channel ->
                    val lock = channel.tryLock(0, Long.MAX_VALUE, !writable)
                    if (lock == null) true else {
                        lock.release(); false
                    }
                }
            } catch (e: OverlappingFileLockException) {
                true
            } catch (e: IOException) {
                // Windows refuses to open a file that another process has locked
                true
            }
        }

        /**
         *  Whether an H2 database named `dbName` exists in the directory.
         *
         *  @param dbName the name of the database, with or without the `.mv.db` suffix
         *  @param dbDir the directory holding the database; a relative directory is resolved against [KSL.dbDir]
         */
        @JvmStatic
        @JvmOverloads
        fun databaseExists(dbName: String, dbDir: Path = KSL.dbDir): Boolean {
            val file = mvFile(resolve(dbDir.resolve(dbName)))
            return Files.exists(file) && isDatabase(file)
        }

        /**
         * Deletes the H2 database (its `.mv.db` file and any `.trace.db` file).
         *
         * @param pathToDb the path to the database, with or without the `.mv.db` suffix
         * @throws IllegalStateException if the database is open; see [isOpen]
         */
        @JvmStatic
        override fun deleteDatabase(pathToDb: Path) {
            val base = resolve(pathToDb)
            check(!isOpen(base)) { "The H2 database ${mvFile(base)} is open; close it before deleting it" }
            try {
                deleteFiles(base)
                DatabaseIfc.logger.debug { "Deleted H2 database ${mvFile(base)}" }
            } catch (e: IOException) {
                throw DataAccessException("Unable to delete H2 database ${mvFile(base)}")
            }
        }

        /**
         * Deletes the H2 database named `dbName` in the directory.
         *
         * @param dbName the name of the database, with or without the `.mv.db` suffix
         * @param dbDir the directory holding the database
         * @throws IllegalStateException if the database is open; see [isOpen]
         */
        @JvmStatic
        @JvmOverloads
        fun deleteDatabase(dbName: String, dbDir: Path = KSL.dbDir) {
            deleteDatabase(dbDir.resolve(dbName))
        }

        /**
         * An H2 data source for the database at the path, as user `sa`, with the URL settings that KSL uses.
         *
         * @param pathToDb the path to the database, with or without the `.mv.db` suffix
         */
        @JvmStatic
        override fun createDataSource(pathToDb: Path): DataSource {
            val base = resolve(pathToDb)
            require(isValidPath(base)) { "An H2 database path cannot contain ';': $base" }
            return dataSource(fileURL(base))
        }

        /**
         * A new, empty H2 file database `dbDir/dbName.mv.db`, replacing one that exists. A file held open by an
         * earlier `H2Db` in this JVM is closed first, so that object's `isClosed` turns true.
         *
         * @param dbName the name of the database, with or without the `.mv.db` suffix
         * @param dbDir the directory to hold the database, by default [KSL.dbDir]; a relative directory is resolved
         * against [KSL.dbDir]
         * @throws IllegalStateException if another process has the file open
         */
        @JvmStatic
        override fun createDatabase(dbName: String, dbDir: Path): H2Db {
            val base = resolve(dbDir.resolve(dbName))
            require(isValidPath(base)) { "An H2 database path cannot contain ';': $base" }
            openFiles[base]?.toList()?.forEach { it.close() }
            check(!isOpen(base)) { "The H2 database ${mvFile(base)} is open in another process" }
            deleteFiles(base)
            Files.createDirectories(base.parent)
            return H2Db(dataSource(fileURL(base)), labelOf(base), "PUBLIC", base)
        }

        private fun open(path: Path, user: String, password: String, readOnly: Boolean): H2Db {
            val base = resolve(path)
            require(isValidPath(base)) { "An H2 database path cannot contain ';': $base" }
            val file = mvFile(base)
            check(Files.exists(file) && isDatabase(file)) { "There is no H2 database at $file" }
            // a file KSL holds in this JVM can be opened again; one another program holds cannot
            check(registered(base) || !isOpen(base)) {
                "The H2 database at $file is in use by another program; close it there first"
            }
            val url = fileURL(base) + ";IFEXISTS=TRUE" + if (readOnly) ";ACCESS_MODE_DATA=r" else ""
            return H2Db(dataSource(url, user, password), labelOf(base), "PUBLIC", base)
        }

        /**
         * Opens an existing H2 file database, for reading and writing.
         *
         * @param pathToDb the path to the database, with or without the `.mv.db` suffix; a relative path is
         * resolved against [KSL.dbDir]
         * @throws IllegalStateException if there is no H2 database at the path, or another program has it open
         */
        @JvmStatic
        override fun openDatabase(pathToDb: Path): H2Db = open(pathToDb, USER, PASSWORD, readOnly = false)

        /**
         * Opens an existing H2 file database in [KSL.dbDir], for reading and writing.
         *
         * @param fileName the name of the database, with or without the `.mv.db` suffix
         */
        @JvmStatic
        override fun openDatabase(fileName: String): H2Db = openDatabase(KSL.dbDir.resolve(fileName))

        /**
         * Opens an existing H2 file database in the directory, for reading and writing.
         *
         * @param dbName the name of the database, with or without the `.mv.db` suffix
         * @param dbDir the directory holding the database
         */
        @JvmStatic
        fun openDatabase(dbName: String, dbDir: Path): H2Db = openDatabase(dbDir.resolve(dbName))

        /**
         * Opens an existing H2 file database made under another user, such as one made by H2's own tools.
         *
         * @param pathToDb the path to the database, with or without the `.mv.db` suffix
         * @param user the user name
         * @param password the password
         */
        @JvmStatic
        fun openDatabase(pathToDb: Path, user: String, password: String): H2Db =
            open(pathToDb, user, password, readOnly = false)

        /**
         * Opens an existing H2 file database read-only. H2 holds the read-only setting only when no other connection
         * in this JVM has the file open.
         *
         * @param pathToDb the path to the database, with or without the `.mv.db` suffix
         * @throws IllegalStateException if there is no H2 database at the path, or another program has it open
         */
        @JvmStatic
        fun openDatabaseReadOnly(pathToDb: Path): H2Db = open(pathToDb, USER, PASSWORD, readOnly = true)

        /**
         * A new H2 database in memory, with no tables. It lives until its `close()`, or until the JVM ends; its name
         * in H2 is generated, so it never shares tables with another in-memory database.
         *
         * @param label the label of the database, kept as its `label`; it is not part of the H2 URL
         */
        @JvmStatic
        @JvmOverloads
        fun createInMemoryDatabase(label: String = "ksl"): H2Db {
            val url = "jdbc:h2:mem:ksl_mem_${memoryCounter.incrementAndGet()};DB_CLOSE_DELAY=-1$SETTINGS"
            return H2Db(dataSource(url), label, "PUBLIC", null)
        }

        /**
         * The property names of the given table classes that H2 does not allow as column names, by table name, such
         * as `year`, `key` or `user`; empty when every class can be stored in H2. `value` is allowed, since KSL's
         * H2 URLs lift it.
         *
         * @param tableDefinitions the table classes
         */
        @JvmStatic
        fun reservedPropertyNames(tableDefinitions: Set<DbTableData>): Map<String, List<String>> {
            val result = linkedMapOf<String, List<String>>()
            for (td in tableDefinitions) {
                val reserved = td.extractPropertyNames().filter { isReservedColumnName(it) }
                if (reserved.isNotEmpty()) result[td.tableName] = reserved
            }
            return result
        }

        private fun isReservedColumnName(name: String): Boolean =
            !name.equals("VALUE", ignoreCase = true) && ParserUtil.isKeyword(name, true)

        /**
         * Checks whether the file is an H2 database file; see the `Path` form.
         *
         * @param file the file to check
         */
        @JvmStatic
        override fun isDatabase(file: File): Boolean = isDatabase(file.toPath())
    }
}
