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
 *  One setting of a control: the control's key, as a run configuration gives it, and a value.
 *
 *  @property controlKey the key of the control, built as `ksl.controls.ControlIfc.keyName` builds it
 *  @property numericValue for a numeric or Boolean control, the value as the control exports it (a Boolean as 1.0
 *  or 0.0); null for a string control
 *  @property textValue for a string control, the value; null for a numeric or Boolean control
 */
@Serializable
data class SettingCondition(
    val controlKey: String,
    val numericValue: Double? = null,
    val textValue: String? = null
)

/**
 *  A response that exists only under a setting: its element creates it when one of the settings holds and discards
 *  it otherwise. A model descriptor lists these whether or not the model's current settings created them, so that an
 *  application can offer the response with the setting that creates it.
 *
 *  @property name the name of the response
 *  @property presentWhen the settings under which the response exists; it exists when any one of them holds
 */
@Serializable
data class ConditionalResponse(
    val name: String,
    val presentWhen: List<SettingCondition>
)
