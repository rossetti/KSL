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


package ksl.app.document

import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.io.IOException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecodingException
import ksl.app.validation.FieldError
import ksl.app.validation.ValidationResult
import ksl.app.validation.ValidationSeverity

/**
 * Reads a document from text in either format, and turns a failure into one [FieldError] with a path and a code.
 * Every document's decoder reads through here, so every document reports failures the same way.
 *
 * The format [DocumentFormat.sniff] picks is tried first; if it fails, the other is tried; if both fail, the first
 * format's failure is reported. The codes are:
 *
 * - [MISSING_FIELD], a required field is absent;
 * - [UNKNOWN_KEY], a key the document does not have;
 * - [WRONG_TYPE], a value of the wrong kind (a string where a number goes, an object where a string goes);
 * - [UNKNOWN_TYPE], a polymorphic `type` that names no subclass of the sealed type it fills;
 * - [INVALID_DOCUMENT], the document reads but breaks one of its own invariants;
 * - [UNREADABLE], anything else, a syntax error among them.
 *
 * A JSON failure is placed at the element the reader was in, written as the validators write paths
 * (`factors[0].name`); a missing field is placed under it. The TOML reader gives no position, so a TOML failure is
 * placed at the empty path, meaning the document as a whole, except for an unknown type whose place can be found
 * from the document's shape. The message is the reader's own, except for an unknown type, whose message names the
 * types that are expected.
 */
object DocumentDecoder {

    /** A required field is absent. */
    const val MISSING_FIELD = "missingField"

    /** A key the document does not have. */
    const val UNKNOWN_KEY = "unknownKey"

    /** A value of the wrong kind. */
    const val WRONG_TYPE = "wrongType"

    /** A polymorphic `type` that names no subclass of its sealed type. */
    const val UNKNOWN_TYPE = "unknownType"

    /** The document reads, but breaks one of its own invariants. */
    const val INVALID_DOCUMENT = "invalidDocument"

    /** The text cannot be read as the document, for any other reason. */
    const val UNREADABLE = "unreadable"

    /**
     * Reads [text] as a document whose shape is [descriptor], with [json] and [toml] the document's two codecs.
     */
    fun <T> decode(
        text: String,
        descriptor: SerialDescriptor,
        json: (String) -> T,
        toml: (String) -> T,
    ): Decoded<T> {
        val primary = DocumentFormat.sniff(text)
        fun codec(format: DocumentFormat) = if (format == DocumentFormat.JSON) json else toml
        val failure = try {
            return Decoded.Document(codec(primary)(text))
        } catch (e: Exception) {
            e
        }
        try {
            return Decoded.Document(codec(primary.other)(text))
        } catch (_: Exception) {
            // the first format's failure is the one reported
        }
        return invalid(failureOf(failure, primary, descriptor, text))
    }

    /** Reads [text] in one [format] only, for a document that has one codec. */
    fun <T> decodeIn(
        format: DocumentFormat,
        text: String,
        descriptor: SerialDescriptor,
        codec: (String) -> T,
    ): Decoded<T> = try {
        Decoded.Document(codec(text))
    } catch (e: Exception) {
        invalid(failureOf(e, format, descriptor, text))
    }

    /**
     * The text of the file at [path], read by [decode]. A file that cannot be opened is [unreadable], its message
     * naming the [kind] of document and the path.
     */
    fun <T> readFile(path: Path, kind: String, decode: (String) -> Decoded<T>): Decoded<T> {
        val text = try {
            Files.readString(path)
        } catch (e: IOException) {
            val reason = when {
                e is NoSuchFileException -> "there is no such file"
                e.message.isNullOrBlank() || e.message == path.toString() -> e::class.simpleName
                else -> e.message
            }
            return unreadable("the $kind file $path could not be read: $reason")
        }
        return decode(text)
    }

    /** A decode that failed for a reason outside the reader, such as a file that cannot be opened. */
    fun unreadable(message: String): Decoded.Invalid = invalid(error("", message, UNREADABLE))

    /** The one error [failure] becomes, for [text] read as [format] into a document shaped [descriptor]. */
    private fun failureOf(failure: Throwable, format: DocumentFormat, descriptor: SerialDescriptor, text: String): FieldError {
        val message = failure.message.orEmpty()
        subtypeFailure(message)?.let { (value, base) ->
            val objectPath = if (format == DocumentFormat.JSON) jsonElementPath(failure) else null
            return unknownType(value, base, objectPath, descriptor)
        }
        return when {
            failure is MissingFieldException -> {
                val base = if (format == DocumentFormat.JSON) pathInMessage(message) else ""
                val field = failure.missingFields.firstOrNull()
                val path = if (format == DocumentFormat.JSON && field != null) join(base, field) else base
                error(path, withoutPath(message), MISSING_FIELD)
            }
            failure is JsonDecodingException -> jsonFailure(failure, text)
            failure is SerializationException && failure::class.simpleName == "UnknownKeyException" ->
                error("", "Encountered an unknown key '$message'", UNKNOWN_KEY)
            failure is SerializationException -> error("", readerMessage(failure, format), UNREADABLE)
            failure::class == IllegalArgumentException::class -> error("", message, INVALID_DOCUMENT)
            else -> error("", readerMessage(failure, format), UNREADABLE)
        }
    }

    /**
     * The error a JSON read's [failure] becomes. The reader words a value of the wrong type and broken syntax
     * alike ("Expected quotation mark"), so a text that is not well-formed JSON is unreadable whatever the
     * message says: only a value in a well-formed text can be of the wrong type.
     */
    private fun jsonFailure(failure: JsonDecodingException, text: String): FieldError {
        val short = failure.shortMessage
        val path = jsonPath(failure.path)
        val code = when {
            "unknown key" in short -> UNKNOWN_KEY
            "'EOF'" in short -> UNREADABLE
            !isWellFormedJson(text) -> UNREADABLE
            WRONG_TYPE_PATTERNS.any { it.containsMatchIn(short) } -> WRONG_TYPE
            else -> UNREADABLE
        }
        return error(path, short, code)
    }

    private fun isWellFormedJson(text: String): Boolean =
        runCatching { Json.parseToJsonElement(text) }.isSuccess

    private fun readerMessage(failure: Throwable, format: DocumentFormat): String {
        val message = failure.message
        return if (message.isNullOrBlank()) "the text could not be read as $format" else "$format: $message"
    }

    /** The patterns of the JSON reader's messages for a value of the wrong kind. */
    private val WRONG_TYPE_PATTERNS = listOf(
        Regex("""Expected (beginning of the string|start of the (object|array)|string literal|numeric literal|boolean literal|quotation mark)"""),
        Regex("""Failed to parse (literal|type)"""),
        Regex("""Unexpected symbol .* in numeric literal"""),
        Regex("""^Expected .* but got"""),
    )

    private val SUBTYPE = Regex("""Serializer for subclass '([^']*)' is not found in the polymorphic scope of '([^']*)'""")
    private val PATH_IN_MESSAGE = Regex("""\s+at path:\s+(\$\S*)""")

    private fun subtypeFailure(message: String): Pair<String, String>? =
        SUBTYPE.find(message)?.let { it.groupValues[1] to it.groupValues[2] }

    /** The element path of a JSON failure, from the exception or from its message. */
    private fun jsonElementPath(failure: Throwable): String =
        (failure as? JsonDecodingException)?.let { jsonPath(it.path) } ?: pathInMessage(failure.message.orEmpty())

    private fun pathInMessage(message: String): String =
        PATH_IN_MESSAGE.find(message)?.let { jsonPath(it.groupValues[1]) } ?: ""

    private fun withoutPath(message: String): String = PATH_IN_MESSAGE.replace(message, "")

    /** `$.factors[0].name` as the validators write it, `factors[0].name`; `$` alone is the empty path. */
    private fun jsonPath(path: String?): String =
        path.orEmpty().removePrefix("$").removePrefix(".")

    private fun join(base: String, name: String): String = if (base.isEmpty()) name else "$base.$name"

    private fun unknownType(value: String, base: String, objectPath: String?, descriptor: SerialDescriptor): FieldError {
        val positions = sealedPositions(descriptor, base)
        val expected = positions.firstOrNull()?.second?.let(::subclassNames).orEmpty()
        val path = when {
            objectPath != null -> join(objectPath, "type")
            positions.size == 1 && positions[0].first != null -> join(positions[0].first!!, "type")
            else -> ""
        }
        return error(path, unknownTypeMessage(value, expected), UNKNOWN_TYPE)
    }

    private fun unknownTypeMessage(value: String, expected: List<String>): String {
        if (expected.isEmpty()) return "unknown type '$value'"
        val prefixes = expected.map { it.substringBeforeLast('.', "") }.toSet()
        val shorts = expected.joinToString(", ") { it.substringAfterLast('.') }
        val prefix = prefixes.singleOrNull()?.takeIf { it.isNotEmpty() }
        return if (prefix == null) "unknown type '$value'; expected one of $shorts"
        else "unknown type '$value'; expected one of $shorts (full names begin $prefix.)"
    }

    /** The serial names of a sealed descriptor's subclasses. */
    @OptIn(ExperimentalSerializationApi::class)
    private fun subclassNames(sealed: SerialDescriptor): List<String> {
        val value = sealed.getElementDescriptor(1)
        return (0 until value.elementsCount).map { value.getElementName(it) }
    }

    /**
     * Each place in [root]'s shape that holds a sealed type named [base], with its path, or a null path when it sits
     * inside a list or map (the TOML reader gives no index).
     */
    @OptIn(ExperimentalSerializationApi::class)
    private fun sealedPositions(root: SerialDescriptor, base: String): List<Pair<String?, SerialDescriptor>> {
        val found = mutableListOf<Pair<String?, SerialDescriptor>>()
        val onStack = mutableSetOf<String>()
        fun named(d: SerialDescriptor): String = d.serialName.removeSuffix("?")
        fun walk(d: SerialDescriptor, path: String?) {
            val name = named(d)
            if (d.kind == PolymorphicKind.SEALED) {
                if (name == base || name.endsWith(".$base")) found += path to d
                if (!onStack.add(name)) return
                val subclasses = d.getElementDescriptor(1)
                for (i in 0 until subclasses.elementsCount) walk(subclasses.getElementDescriptor(i), path)
                onStack.remove(name)
                return
            }
            when (d.kind) {
                StructureKind.LIST, StructureKind.MAP -> {
                    for (i in 0 until d.elementsCount) walk(d.getElementDescriptor(i), null)
                }
                StructureKind.CLASS, StructureKind.OBJECT -> {
                    if (!onStack.add(name)) return
                    for (i in 0 until d.elementsCount) {
                        val child = if (path == null) null else join(path, d.getElementName(i))
                        walk(d.getElementDescriptor(i), child)
                    }
                    onStack.remove(name)
                }
                else -> Unit
            }
        }
        walk(root, "")
        return found
    }

    private fun error(path: String, message: String, code: String) =
        FieldError(path = path, message = message, severity = ValidationSeverity.ERROR, code = code)

    private fun invalid(error: FieldError) = Decoded.Invalid(ValidationResult(errors = listOf(error)))
}
