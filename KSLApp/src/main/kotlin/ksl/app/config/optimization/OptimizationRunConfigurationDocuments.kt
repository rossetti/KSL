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


package ksl.app.config.optimization

import ksl.app.document.Decoded
import ksl.app.document.DocumentDecoder
import ksl.app.validation.OptimizationConfigurationValidator
import ksl.simulation.ModelProviderIfc

/** Reads an [OptimizationRunConfiguration] from JSON or TOML text, as [DocumentDecoder] describes. */
object OptimizationRunConfigurationDocuments {

    /** The document in [text], or why it does not read. */
    fun decode(text: String): Decoded<OptimizationRunConfiguration> =
        DocumentDecoder.decode(
            text,
            OptimizationRunConfiguration.serializer().descriptor,
            OptimizationRunConfigurationJson::decode,
            OptimizationRunConfigurationToml::decode,
        )

    /** The document in [text], checked for a run against the models [provider] supplies when one is given. */
    fun decodeAndValidate(text: String, provider: ModelProviderIfc?): Decoded<OptimizationRunConfiguration> =
        decode(text).validatedBy { OptimizationConfigurationValidator.validateForRun(it, provider) }
}
