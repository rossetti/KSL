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


package ksl.app.config.experiment

import java.nio.file.Path
import ksl.app.document.Decoded
import ksl.app.document.DocumentDecoder
import ksl.app.document.DocumentFormat
import ksl.app.validation.ExperimentConfigurationValidator
import ksl.simulation.ModelDescriptor

/** Reads an [ExperimentConfiguration] from JSON or TOML text, as [DocumentDecoder] describes. */
object ExperimentConfigurationDocuments {

    /**
     * The document in the file at [path], read as TOML, the format the desktop apps write; or why it does not read,
     * a file that cannot be opened among the reasons. A file in JSON does not read, so a file the apps save over is
     * always one they read as TOML.
     */
    fun readToml(path: Path): Decoded<ExperimentConfiguration> =
        DocumentDecoder.readFile(path, "experiment") {
            DocumentDecoder.decodeIn(DocumentFormat.TOML, it, ExperimentConfiguration.serializer().descriptor, ExperimentConfigurationToml::decode)
        }

    /** The document in [text], or why it does not read. A document that breaks its own structure does not read. */
    fun decode(text: String): Decoded<ExperimentConfiguration> =
        DocumentDecoder.decode(
            text,
            ExperimentConfiguration.serializer().descriptor,
            ExperimentConfigurationJson::decode,
            ExperimentConfigurationToml::decode,
        )

    /** The document in [text], checked against the model [descriptor] describes. */
    fun decodeAndValidate(text: String, descriptor: ModelDescriptor): Decoded<ExperimentConfiguration> =
        decode(text).validatedBy { ExperimentConfigurationValidator.validate(it, descriptor) }
}
