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

import net.peanuuutz.tomlkt.Toml

/** TOML codec for a [FitConfiguration]; null fields are left out, as in the other KSL TOML codecs. */
object FitConfigurationToml {

    private val myToml = Toml {
        explicitNulls = false
    }

    /** Serializes [config] to TOML. */
    fun encode(config: FitConfiguration): String = myToml.encodeToString(FitConfiguration.serializer(), config)

    /** Deserializes a [FitConfiguration] from TOML. */
    fun decode(text: String): FitConfiguration = myToml.decodeFromString(FitConfiguration.serializer(), text)
}
