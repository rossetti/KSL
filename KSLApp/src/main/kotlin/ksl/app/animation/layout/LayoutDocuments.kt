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


package ksl.app.animation.layout

import ksl.app.document.Decoded
import ksl.app.document.DocumentDecoder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Reads a [LayoutDocument] from JSON or TOML text, or from a layout file, as [DocumentDecoder] describes. A file is
 * read by its text, the same as text a tool is given, so its name does not decide its format.
 */
object LayoutDocuments {

    /** The layout in [text], or why it does not read. */
    fun decode(text: String): Decoded<LayoutDocument> =
        DocumentDecoder.decode(
            text, AnimationLayout.serializer().descriptor, LayoutDocument::fromJson, LayoutDocument::fromToml,
        )

    /** The layout in the file at [path], or why it does not read, a file that cannot be opened among the reasons. */
    fun read(path: Path): Decoded<LayoutDocument> {
        val text = try {
            Files.readString(path)
        } catch (e: IOException) {
            return DocumentDecoder.unreadable("the layout file $path could not be read: ${e.message ?: e::class.simpleName}")
        }
        return decode(text)
    }
}
