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

import kotlinx.serialization.json.Json

/**
 * JSON codec for an [ExperimentConfiguration]. Defaults are always written, so the encoded text is the whole
 * request: the experiment result's key hashes it, and these settings must not change without changing every stored
 * experiment's key.
 */
object ExperimentConfigurationJson {

    private val myJson = Json {
        prettyPrint = true
        encodeDefaults = true
        allowSpecialFloatingPointValues = true
    }

    /** Serializes [config] to pretty-printed JSON. */
    fun encode(config: ExperimentConfiguration): String =
        myJson.encodeToString(ExperimentConfiguration.serializer(), config)

    /** Deserializes an [ExperimentConfiguration] from JSON; the document's own invariants are checked as it is built. */
    fun decode(text: String): ExperimentConfiguration =
        myJson.decodeFromString(ExperimentConfiguration.serializer(), text)
}
