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

import kotlinx.serialization.json.Json

/**
 * JSON codec for a [FitConfiguration]. Defaults are always written, so the encoded text is the whole request: the
 * fit result's key hashes it, and these settings must not change without changing every stored fit's key.
 */
object FitConfigurationJson {

    private val myJson = Json {
        prettyPrint = true
        encodeDefaults = true
        allowSpecialFloatingPointValues = true
    }

    /** Serializes [config] to pretty-printed JSON. */
    fun encode(config: FitConfiguration): String = myJson.encodeToString(FitConfiguration.serializer(), config)

    /** Deserializes a [FitConfiguration] from JSON. */
    fun decode(text: String): FitConfiguration = myJson.decodeFromString(FitConfiguration.serializer(), text)
}
