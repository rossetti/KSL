/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2026  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.app.results

import ksl.utilities.io.dbutil.H2Db
import ksl.utilities.io.dbutil.SQLiteDb
import java.nio.file.Files
import java.nio.file.Path

/**
 * Tells the embedded database files the suite can open apart, by what is on disk rather than by file name.
 */
object EmbeddedDbFiles {

    /** The kind of embedded database a path holds. */
    enum class Kind {
        /** A SQLite database file, recognized by SQLite's file header. */
        SQLITE,

        /** An H2 database file (`<name>.mv.db`), recognized by H2's file header. */
        H2,

        /** An embedded Derby database, which is a directory holding a `service.properties` file. */
        DERBY,

        /** Not a database the suite can open: a missing path, an empty file, a text file, an H2 trace file. */
        NONE
    }

    /**
     * The kind of embedded database at [path]. A zero-length file is [Kind.NONE]: SQLite would open it as an empty
     * database, but it holds no tables, so it is never a results database.
     */
    fun kindOf(path: Path): Kind = when {
        Files.isDirectory(path) ->
            if (Files.isRegularFile(path.resolve("service.properties"))) Kind.DERBY else Kind.NONE
        !Files.isRegularFile(path) -> Kind.NONE
        H2Db.isDatabase(path) -> Kind.H2
        Files.size(path) > 0L && SQLiteDb.isDatabase(path) -> Kind.SQLITE
        else -> Kind.NONE
    }
}
