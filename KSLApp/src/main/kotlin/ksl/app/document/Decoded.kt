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

import ksl.app.validation.ValidationResult

/**
 * The outcome of reading a document from text: the [Document] itself, or [Invalid] with the [ValidationResult]
 * that says why not. Decoding never throws for a document that does not read: every failure becomes a result with
 * a path and a code, so a desktop app, a capability service and a validate tool report it the same way.
 */
sealed class Decoded<out T> {

    /** The validation result: empty for a document, the reasons for an invalid one. */
    abstract val validation: ValidationResult

    /** The document read from the text. */
    data class Document<T>(val value: T) : Decoded<T>() {
        override val validation: ValidationResult
            get() = ValidationResult()
    }

    /** The text is not a valid document; [validation] has at least one error. */
    data class Invalid(override val validation: ValidationResult) : Decoded<Nothing>() {
        init {
            require(!validation.isValid) { "an invalid decode needs at least one error" }
        }
    }

    /** The document, or null when the text did not decode. */
    fun valueOrNull(): T? = (this as? Document<T>)?.value

    /** The document turned into something else by [transform], or this read's failure. */
    fun <R> map(transform: (T) -> R): Decoded<R> = when (this) {
        is Invalid -> this
        is Document -> Document(transform(value))
    }

    /**
     * Everything known about the text once the document is checked by [check]: the read's failure when it did not
     * decode, otherwise all [check] found, warnings included. A validate tool reports this whole.
     */
    fun validationBy(check: (T) -> ValidationResult): ValidationResult = when (this) {
        is Invalid -> validation
        is Document -> check(value)
    }

    /** This document checked by [check]: still a document when [check] finds no error, otherwise invalid. */
    fun validatedBy(check: (T) -> ValidationResult): Decoded<T> = when (this) {
        is Invalid -> this
        is Document -> {
            val result = check(value)
            if (result.isValid) this else Invalid(result)
        }
    }
}
