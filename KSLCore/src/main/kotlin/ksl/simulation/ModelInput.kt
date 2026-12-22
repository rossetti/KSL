/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2026  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.simulation

import kotlinx.serialization.Serializable

/**
 *  The kinds of input an experiment can set on a model. Controls are set through the model's controls;
 *  random-variable parameters through its parameter setter.
 */
@Serializable
enum class ModelInputKind {
    /** A numeric control (`ksl.controls.ControlIfc`), its value a number. */
    NUMERIC_CONTROL,

    /** A boolean control, its value 1.0 for true and 0.0 for false. */
    BOOLEAN_CONTROL,

    /** A string control (`ksl.controls.StringControlIfc`), its value text. */
    STRING_CONTROL,

    /** A JSON control (`ksl.controls.JsonControlIfc`), its value a JSON text. */
    JSON_CONTROL,

    /** A double parameter of a random variable. */
    DOUBLE_PARAMETER,

    /** An integer parameter of a random variable, its value a whole number. */
    INTEGER_PARAMETER,

    /** A double-array parameter of a random variable, its value a list of numbers. */
    DOUBLE_ARRAY_PARAMETER
}

/**
 *  One input of a model, as `Model.modelInputs` lists it. A value can be infinite, so encode with a `Json`
 *  that allows special floating-point values, such as `ksl.controls.Controls.exportJson`.
 *
 *  @property key the input's key: a control's key, or for a random-variable parameter the random
 *  variable's name and the parameter's name joined by the model's concatenation character
 *  (for example `ServiceTimeRV.mean`)
 *  @property kind what kind of input it is, which also says how to set it
 *  @property elementName the name of the model element that holds the input: the element with the
 *  control, or the random variable
 *  @property value the current value of a numeric or boolean control, or of a double or integer parameter
 *  @property values the current value of a double-array parameter
 *  @property text the current value of a string or JSON control
 *  @property lowerBound the lower bound of a numeric control
 *  @property upperBound the upper bound of a numeric control
 *  @property allowedValues the values a string control allows; empty when any value is allowed
 *  @property ownerName for a random-variable parameter, the name of the model element that owns the random
 *  variable; null for a control
 *  @property distribution for a random-variable parameter, the random variable's class, such as "ExponentialRV";
 *  null for a control
 */
@Serializable
data class ModelInput(
    val key: String,
    val kind: ModelInputKind,
    val elementName: String,
    val value: Double? = null,
    val values: List<Double>? = null,
    val text: String? = null,
    val lowerBound: Double? = null,
    val upperBound: Double? = null,
    val allowedValues: List<String> = emptyList(),
    val ownerName: String? = null,
    val distribution: String? = null
)
