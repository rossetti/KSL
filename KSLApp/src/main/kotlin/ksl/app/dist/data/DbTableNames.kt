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


package ksl.app.dist.data

import ksl.utilities.io.dbutil.DatabaseIfc

/**
 * Table names as a data source gives them, and the SQL that refers to them. A name is `TABLE`, or `SCHEMA.TABLE` for
 * a table outside the database's default schema. It is matched against the database's tables without regard to case,
 * an exact match first, so that a name typed in a configuration finds a table whatever case the engine stored it in.
 */
object DbTableNames {

    /**
     * The name a data source uses for [table] in [schema]: the table alone when the schema is the database's default
     * (or the engine has no schemas), otherwise `SCHEMA.TABLE`.
     */
    fun displayName(db: DatabaseIfc, schema: String?, table: String): String {
        val default = db.defaultSchemaName
        return if (schema == null || default == null || schema.equals(default, ignoreCase = true)) table
        else "$schema.$table"
    }

    /**
     * The SQL reference, with each part quoted, to the one table of [db] that [name] matches. When no table, or more
     * than one, matches, [name] is returned as given and the database reports the problem.
     */
    fun sqlReference(db: DatabaseIfc, name: String): String {
        val tables = db.userDefinedTables.flatMap { (schema, names) -> names.map { schema to it } }
        val match = matchIn(tables, null, name)
            ?: name.lastIndexOf('.').takeIf { it > 0 }?.let { dot ->
                matchIn(tables, name.substring(0, dot), name.substring(dot + 1))
            }
            ?: return name
        val (schema, table) = match
        return if (schema == null) quote(table) else "${quote(schema)}.${quote(table)}"
    }

    private fun matchIn(tables: List<Pair<String?, String>>, schema: String?, table: String): Pair<String?, String>? {
        val inSchema = if (schema == null) tables else tables.filter { it.first.equals(schema, ignoreCase = true) }
        val exact = inSchema.filter { it.second == table }
        if (exact.size == 1) return exact.single()
        val loose = inSchema.filter { it.second.equals(table, ignoreCase = true) }
        return loose.singleOrNull()
    }

    private fun quote(identifier: String): String = "\"" + identifier.replace("\"", "\"\"") + "\""
}
