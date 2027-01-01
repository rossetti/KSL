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


package ksl.app.document

/**
 * The two text formats a document can be written in. [sniff] decides which a text is, the same for a file a
 * desktop app opens and for text a tool is given.
 */
enum class DocumentFormat {
    JSON, TOML;

    /** The other format, tried when this one fails to read a text. */
    val other: DocumentFormat
        get() = if (this == JSON) TOML else JSON

    companion object {

        /** A TOML table or array-of-tables header: bare, quoted or dotted keys in one or two brackets. */
        private val TABLE_HEADER = Regex(
            """^\[\[?\s*(?:[A-Za-z0-9_-]+|"[^"]*"|'[^']*')(?:\s*\.\s*(?:[A-Za-z0-9_-]+|"[^"]*"|'[^']*'))*\s*]]?\s*(?:#.*)?$"""
        )

        /**
         * The format [text] is written in. The first line that is neither blank nor a `#` comment decides: `{`
         * means JSON; `[` means JSON unless the line is a TOML table header; anything else, and a text with no
         * such line, means TOML.
         */
        fun sniff(text: String): DocumentFormat {
            val first = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                ?: return TOML
            return when {
                first.startsWith("{") -> JSON
                first.startsWith("[") -> if (TABLE_HEADER.matches(first)) TOML else JSON
                else -> TOML
            }
        }
    }
}
