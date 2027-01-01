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


package ksl.service.capability.authoring

import kotlinx.serialization.json.Json
import ksl.app.document.Decoded
import ksl.app.document.DocumentDecoder
import ksl.app.document.DocumentFormat

/**
 * Reads a [BundleAuthoringRequest] from JSON text, the one form a caller writes it in. A request that does not
 * read comes back as [Decoded.Invalid] carrying the reader's message and the field path, as
 * [DocumentDecoder] describes.
 */
object BundleAuthoringDocuments {

    private val json = Json {
        encodeDefaults = true
    }

    /** The request in [text], or why it does not read. */
    fun decode(text: String): Decoded<BundleAuthoringRequest> =
        DocumentDecoder.decodeIn(
            DocumentFormat.JSON, text, BundleAuthoringRequest.serializer().descriptor,
        ) { json.decodeFromString(BundleAuthoringRequest.serializer(), it) }

    /** The request as JSON text, in the form [decode] reads. */
    fun encode(request: BundleAuthoringRequest): String =
        json.encodeToString(BundleAuthoringRequest.serializer(), request)
}
