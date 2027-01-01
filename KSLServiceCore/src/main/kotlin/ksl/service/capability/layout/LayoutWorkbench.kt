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


package ksl.service.capability.layout

import ksl.app.animation.layout.prunedTo
import ksl.app.animation.layout.withoutPlacesInLists
import ksl.app.animation.layout.AnimationLayout
import ksl.app.animation.layout.LayoutDocument
import ksl.app.document.Decoded
import ksl.app.animation.layout.LayoutDocuments
import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.io.AnimationWorkspace
import ksl.service.store.DocumentStore
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** A named, saved copy of a model's layout: its [name], when it was saved (epoch milliseconds) and its size. */
data class LayoutVersion(val name: String, val savedAt: Long, val bytes: Long)

/**
 * A model's working layouts and their saved versions, for an agent or any client without the desktop app.
 *
 * The working layout is the file the animation app opens: `<workspace>/KSLAnimation/<Model>/layouts/<name>.lay.toml`
 * (or `.lay.json`), where Model is the model's own name, as the app names the folder. Edits made here and edits
 * made by hand in the app meet in that one file, turn by turn; the app reloads it when it changes on disk. A
 * version is a named copy of the working layout kept on the [DocumentStore], so "I liked the previous one" can be
 * answered by restoring it.
 *
 * A layout or version name is anything that names one file: not blank, no path separator or control character,
 * not starting with a dot. Version keys encode both names so no two pairs of names share a key.
 *
 * @param workspace the active workspace, asked on each call so a change of workspace takes effect at once
 * @param documents where versions are kept
 */
class LayoutWorkbench(private val workspace: () -> Path, private val documents: DocumentStore) {

    /** The layouts folder of the model named [modelName] in the active workspace. */
    fun layoutsDir(modelName: String): Path = AnimationWorkspace.layoutsDir(workspace(), modelName)

    /** The names of the model's working layouts, without their extensions. */
    fun layouts(modelName: String): List<String> {
        val dir = layoutsDir(modelName)
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.list(dir).use { files ->
            files.map { it.fileName.toString() }
                .filter { (it.endsWith(TOML) || it.endsWith(JSON)) && !it.startsWith(".") }
                .map { baseName(it) }.distinct().sorted().toList()
        }
    }

    /** The file of the model's layout [name], or null when there is none. TOML is preferred when both exist. */
    fun fileOf(modelName: String, name: String): Path? {
        val base = baseName(checkName(name, "layout"))
        val dir = layoutsDir(modelName)
        return listOf(dir.resolve(base + TOML), dir.resolve(base + JSON)).firstOrNull { Files.isRegularFile(it) }
    }

    /** The layout in [text], JSON or TOML, or why it does not read. */
    fun decodeLayout(text: String): Decoded<LayoutDocument> = LayoutDocuments.decode(text)

    /** The model's layout [name]; an error when there is none. */
    fun read(modelName: String, name: String): AnimationLayout = readDocument(modelName, name).layout

    /** The model's layout [name] with its layers, areas and views; an error when there is none. */
    fun readDocument(modelName: String, name: String): LayoutDocument =
        LayoutDocument.read(fileOf(modelName, name) ?: throw IllegalArgumentException(noLayout(modelName, name)))

    /**
     * Writes [layout] as the model's layout [name], keeping the layers, areas, views, appearances and world scale the
     * file already has, less what they name that [layout] lacks. A background shape or clock is named by its place in
     * its list, so when [layout]'s shapes or clocks differ from the file's, what names them is dropped rather than
     * left naming another. Returns the file. See [writeDocument].
     */
    fun write(modelName: String, name: String, layout: AnimationLayout): Path {
        val old = fileOf(modelName, name)?.let { runCatching { LayoutDocument.read(it) }.getOrNull() }
        val kept = old?.presentation?.let {
            if (old.layout.background == layout.background && old.layout.clocks == layout.clocks) it else it.withoutPlacesInLists()
        }
        return writeDocument(modelName, name, LayoutDocument(layout, (kept ?: LayoutPresentation()).prunedTo(layout)))
    }

    /**
     * Writes [document] as the model's layout [name], in the format of the file already there (TOML for a new one),
     * replacing it in one step where the file system allows, so the app never reads half a file. Returns the file.
     */
    fun writeDocument(modelName: String, name: String, document: LayoutDocument): Path {
        val file = fileOf(modelName, name) ?: layoutsDir(modelName).resolve(baseName(name) + TOML)
        Files.createDirectories(file.parent)
        val text = document.encode(toml = !file.fileName.toString().endsWith(JSON))
        val temp = Files.createTempFile(file.parent, ".editing-", ".tmp")
        try {
            Files.writeString(temp, text)
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
        return file
    }

    /** Saves the model's working layout [name] as version [version], replacing a version of that name. */
    fun saveVersion(modelName: String, name: String, version: String): LayoutVersion {
        checkName(version, "version")
        val text = readDocument(modelName, name).toJson()
        val key = key(name, version)
        // A file system that ignores case keeps the first spelling of a name; drop a version that is the same file
        // under another spelling, so the version is listed as it was named now. Elsewhere the two are kept apart.
        documents.list(kindOf(modelName)).filter { it.name != key && it.name.equals(key, ignoreCase = true) }.forEach {
            val other = Path.of(it.path)
            val same = other.resolveSibling(key)
            if (Files.exists(same) && Files.isSameFile(other, same)) documents.delete(kindOf(modelName), it.name)
        }
        val file = documents.save(kindOf(modelName), key, text)
        return LayoutVersion(version, Files.getLastModifiedTime(file).toMillis(), Files.size(file))
    }

    /** The model's saved versions of layout [name], the most recent first. */
    fun versions(modelName: String, name: String): List<LayoutVersion> {
        val prefix = encode(baseName(checkName(name, "layout"))) + SEP
        return documents.list(kindOf(modelName)).filter { it.name.startsWith(prefix) }.map { ref ->
            LayoutVersion(decode(ref.name.removePrefix(prefix)), Files.getLastModifiedTime(Path.of(ref.path)).toMillis(), ref.bytes)
        }.sortedByDescending { it.savedAt }
    }

    /** Makes version [version] of the model's layout [name] the working layout again; returns the file written. */
    fun restore(modelName: String, name: String, version: String): Path {
        val text = documents.load(kindOf(modelName), key(name, checkName(version, "version")))
            ?: throw IllegalArgumentException("layout '$name' of model '$modelName' has no version '$version'")
        return writeDocument(modelName, name, LayoutDocument.fromJson(text))
    }

    private fun kindOf(modelName: String): String = KIND + "." + AnimationWorkspace.modelFolderName(modelName)
    private fun key(name: String, version: String): String {
        val key = encode(baseName(checkName(name, "layout"))) + SEP + encode(version)
        require(key.length <= MAX_KEY) {
            "the names '$name' and '$version' are too long together to keep a version under; use shorter names " +
                "(letters, digits and '.' count once, every other character five times, $MAX_KEY in all)"
        }
        return key
    }

    private fun noLayout(modelName: String, name: String): String =
        "model '$modelName' has no layout '$name' in ${layoutsDir(modelName)}" +
            layouts(modelName).takeIf { it.isNotEmpty() }?.let { " (it has: ${it.joinToString()})" }.orEmpty()

    companion object {
        /** The document kind versions are kept under, one kind per model. */
        const val KIND: String = "layout-versions"
        private const val SEP = "--"
        private const val MAX_KEY = 240
        private const val TOML = ".lay.toml"
        private const val JSON = ".lay.json"

        private fun baseName(name: String): String = name.removeSuffix(TOML).removeSuffix(JSON)

        /** A layout or version name names one file: not blank, no path separator or control character, no leading dot. */
        private fun checkName(name: String, what: String): String {
            require(
                name.isNotBlank() && name.length <= 120 && !name.startsWith(".") &&
                    name.none { it == '/' || it == '\\' || it.isISOControl() }
            ) { "'$name' is not a usable $what name: it must name one file (no '/', '\\', or leading '.')" }
            return name
        }

        /** Letters, digits and dots as they are; every other character as '_' and four hex digits. Never yields "--". */
        private fun encode(name: String): String = buildString {
            for (c in name) if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '.') append(c)
                else append('_').append(c.code.toString(16).padStart(4, '0'))
        }

        private fun decode(encoded: String): String = buildString {
            var i = 0
            while (i < encoded.length) {
                if (encoded[i] == '_' && i + 5 <= encoded.length) {
                    append(encoded.substring(i + 1, i + 5).toInt(16).toChar()); i += 5
                } else {
                    append(encoded[i]); i++
                }
            }
        }
    }
}
