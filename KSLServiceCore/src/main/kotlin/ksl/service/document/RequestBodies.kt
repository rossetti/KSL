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


package ksl.service.document

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import ksl.app.document.Decoded
import ksl.app.document.DocumentDecoder
import ksl.app.document.DocumentFormat

/**
 * Reads a transport's request body, JSON, the way documents are read: a body that does not read becomes
 * [Decoded.Invalid] with the reader's message, the field's path and a code, as [DocumentDecoder] describes, so a
 * server can answer it in the validation report's shape rather than in its web framework's words.
 */
object RequestBodies {

    /** The body [text] read with [serializer] through [json], or why it does not read. */
    fun <T> decode(text: String, serializer: KSerializer<T>, json: Json): Decoded<T> =
        DocumentDecoder.decodeIn(DocumentFormat.JSON, text, serializer.descriptor) { json.decodeFromString(serializer, it) }
}
