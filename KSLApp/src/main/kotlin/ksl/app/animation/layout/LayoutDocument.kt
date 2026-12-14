/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2024  Manuel D. Rossetti, rossetti@uark.edu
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

import ksl.animation.AnimationLayout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import net.peanuuutz.tomlkt.Toml
import net.peanuuutz.tomlkt.TomlElement
import net.peanuuutz.tomlkt.TomlTable
import java.nio.file.Files
import java.nio.file.Path

/**
 * A whole layout file: the [layout] and its [presentation] (layers, areas, views, appearances and world scale), which
 * the file holds as extra top-level entries. Every place the suite reads or writes a layout file goes through this
 * type, so they survive every save.
 *
 * The released library reads such a file unchanged, since its layout codec ignores keys it does not know; it simply
 * does not see them. A file without them is written exactly as the library writes it.
 *
 * @property layout the layout
 * @property presentation its layers, areas, views, appearances and world scale
 */
data class LayoutDocument(
    val layout: AnimationLayout,
    val presentation: LayoutPresentation = LayoutPresentation(),
) {

    /** The file's JSON text. */
    fun toJson(): String {
        if (presentation.isEmpty) return layout.toJson()
        val base = AnimationLayout.format.encodeToJsonElement(AnimationLayout.serializer(), layout).jsonObject
        val tables = LayoutPresentation.json.encodeToJsonElement(LayoutPresentation.serializer(), presentation).jsonObject
        return AnimationLayout.format.encodeToString(JsonObject.serializer(), JsonObject(base + tables))
    }

    /** The file's TOML text. */
    fun toToml(): String {
        if (presentation.isEmpty) return layout.toToml()
        val base = AnimationLayout.tomlFormat.encodeToTomlElement(AnimationLayout.serializer(), layout) as TomlTable
        val tables = TOML.encodeToTomlElement(LayoutPresentation.serializer(), presentation) as TomlTable
        return TOML.encodeToString(TomlElement.serializer(), TomlTable(base.content + tables.content))
    }

    /** The file's text, as TOML when [toml] is true and otherwise as JSON. */
    fun encode(toml: Boolean): String = if (toml) toToml() else toJson()

    /** Writes this document to [path], as TOML when its name ends in `.toml` and otherwise as JSON. */
    fun write(path: Path) {
        Files.writeString(path, encode(isToml(path)))
    }

    /** This document with [transform] applied to its layout, its presentation kept. */
    fun withLayout(transform: (AnimationLayout) -> AnimationLayout): LayoutDocument = copy(layout = transform(layout))

    companion object {

        /** The TOML settings for the extra entries: unknown keys are ignored, and absent values are not written. */
        private val TOML: Toml = Toml {
            ignoreUnknownKeys = true
            explicitNulls = false
        }

        /** Whether [path] names a TOML file. */
        fun isToml(path: Path): Boolean = path.fileName.toString().endsWith(".toml", ignoreCase = true)

        /** Reads a layout file in JSON. */
        fun fromJson(text: String): LayoutDocument =
            LayoutDocument(AnimationLayout.fromJson(text), LayoutPresentation.fromLayoutJson(text))

        /** Reads a layout file in TOML. */
        fun fromToml(text: String): LayoutDocument {
            val table = TOML.parseToTomlTable(text)
            fun <T> list(key: String, serializer: kotlinx.serialization.KSerializer<T>): List<T> =
                table[key]?.let { TOML.decodeFromTomlElement(ListSerializer(serializer), it) } ?: emptyList()
            val presentation = LayoutPresentation(
                layers = list("layers", LayoutLayer.serializer()),
                areas = list("areas", LayoutArea.serializer()),
                views = list("views", LayoutView.serializer()),
                appearance = list("appearance", ElementAppearance.serializer()),
                worldScale = table["worldScale"]?.let { TOML.decodeFromTomlElement(Double.serializer(), it) },
            )
            return LayoutDocument(AnimationLayout.fromToml(text), presentation)
        }

        /** Reads a layout file's text, in JSON when it starts with a brace and otherwise in TOML. */
        fun parse(text: String): LayoutDocument = if (text.trimStart().startsWith("{")) fromJson(text) else fromToml(text)

        /** Reads the layout file at [path], as TOML when its name ends in `.toml` and otherwise as JSON. */
        fun read(path: Path): LayoutDocument {
            val text = Files.readString(path)
            return if (isToml(path)) fromToml(text) else fromJson(text)
        }
    }
}
