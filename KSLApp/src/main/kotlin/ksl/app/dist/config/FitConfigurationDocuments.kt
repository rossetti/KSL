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


package ksl.app.dist.config

import java.nio.file.Path
import ksl.app.dist.validation.FitConfigurationValidator
import ksl.app.document.Decoded
import ksl.app.document.DocumentDecoder
import ksl.app.document.DocumentFormat

/** Reads a [FitConfiguration] from JSON or TOML text, as [DocumentDecoder] describes. */
object FitConfigurationDocuments {

    /** The document in [text], or why it does not read. */
    fun decode(text: String): Decoded<FitConfiguration> =
        DocumentDecoder.decode(
            text, FitConfiguration.serializer().descriptor, FitConfigurationJson::decode, FitConfigurationToml::decode,
        )

    /** The document in [text], checked by its validator, which needs no context. */
    fun decodeAndValidate(text: String): Decoded<FitConfiguration> =
        decode(text).validatedBy { FitConfigurationValidator.validate(FitSpec.Single(it)) }
}

/** Reads the distribution app's [AnalysisDocument], which is written in TOML only. */
object AnalysisDocuments {

    /** The document in the file at [path], or why it does not read, a file that cannot be opened among the reasons. */
    fun read(path: Path): Decoded<AnalysisDocument> = DocumentDecoder.readFile(path, "analysis", ::decode)

    /** The document in [text], or why it does not read. */
    fun decode(text: String): Decoded<AnalysisDocument> =
        DocumentDecoder.decodeIn(
            DocumentFormat.TOML, text, AnalysisDocument.serializer().descriptor, AnalysisDocumentToml::decode,
        )
}
