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

package ksl.animation

import kotlinx.serialization.Serializable

/**
 * Whether the animation trace captures **all** animatable elements (the default) or
 * only a **selected** subset (the `include`/`exclude` lists of a [CaptureSpec]). Part of the
 * capture/presentation split: this is the *what to capture* control, separate from the layout.
 */
enum class CaptureMode { ALL, SELECTED }

/**
 * The kinds of animatable model elements a [CaptureSpec] can select and an animation inventory can
 * enumerate. Shared vocabulary between the capture configuration ([CaptureSpec]) and the renderer's
 * element bindings, so selection and layout key off one identifier space. (`SPACE` is an agent
 * projection's spatial space; station resources are reported as `RESOURCE`.) `GUIDED_PATH` is a
 * guide path, named by its guide-path space (an element, so the name is unique) or, for a network no
 * space uses, by the network's own name; `GUIDED_TRANSPORTER` is a transporter on one, and `FLEET` a
 * fleet system, whose assignments are its own events.
 */
enum class ElementKind {
    QUEUE, RESOURCE, RESPONSE, COUNTER, STATION, NETWORK, AGENT, CONVEYOR, MOVABLE_RESOURCE, SPACE,
    ENTITY_TYPE, PROCESS, LOCATION, GUIDED_PATH, GUIDED_TRANSPORTER, FLEET, RESOURCE_POOL, RESOURCE_DEPOT
}

/**
 * Identifies one animatable element by its [kind] and trace [name] (the name it emits under). Used in a
 * [CaptureSpec]'s `include`/`exclude` lists to select what enters the trace.
 */
@Serializable
data class ElementSelector(val kind: ElementKind, val name: String) {
    init {
        require(name.isNotBlank()) { "ElementSelector.name must be non-blank" }
    }
}

/**
 * The simulated-time interval `[startTime, endTime]` during which the animation trace records events
 * (the modeler's "start at X, stop at Y"). Enforced at capture time by the `WindowedAnimationSink`; a
 * full-state keyframe is emitted at [startTime] so the window's opening frame is correct.
 * `null` (no window) means the whole run is captured.
 */
@Serializable
data class CaptureWindow(val startTime: Double, val endTime: Double) {
    init {
        require(startTime >= 0.0) { "captureWindow.startTime must be >= 0.0; was $startTime" }
        require(endTime >= startTime) { "captureWindow.endTime ($endTime) must be >= startTime ($startTime)" }
    }
}

/**
 * The animation **capture** configuration: *what* and *when* to record, separate from the
 * presentation/layout. Two axes:
 *  - **WHAT**: [mode] is [CaptureMode.ALL] (the default; every animatable element) or
 *    [CaptureMode.SELECTED] (only [include], minus [exclude]).
 *  - **WHEN**: [captureWindow] bounds capture to the interval from `startTime` to `endTime`;
 *    `null` = whole run.
 *
 * Defaults reproduce current behavior exactly (capture-all, no window), so embedding this in
 * the application layer's tracing configuration is additive. The selectors are *not* matched
 * against a model here: that author-time validation is done separately, when the capture is
 * authored; the attachment consumes this spec to register emitters selectively and to compose
 * the windowed sink + opening-frame snapshot.
 */
@Serializable
data class CaptureSpec(
    val mode: CaptureMode = CaptureMode.ALL,
    val include: List<ElementSelector> = emptyList(),
    val exclude: List<ElementSelector> = emptyList(),
    val captureWindow: CaptureWindow? = null
) {
    /**
     * Whether the element identified by [kind] and [name] should be captured: in [CaptureMode.ALL]
     * everything is captured except [exclude]; in [CaptureMode.SELECTED] only [include] is captured,
     * minus [exclude]. (`exclude` always wins.) Used by the trace attachment to register emitters
     * selectively.
     */
    fun captures(kind: ElementKind, name: String): Boolean {
        if (exclude.any { it.kind == kind && it.name == name }) return false
        return mode == CaptureMode.ALL || include.any { it.kind == kind && it.name == name }
    }

    /**
     * Whether a member of a captured owner is captured: the owner ([ownerKind], [ownerName]) must be
     * captured and the member ([kind], [name]) must not be excluded. Selecting a guide path therefore
     * brings its transporters with it, and an individual transporter can still be left out.
     */
    fun capturesMember(ownerKind: ElementKind, ownerName: String, kind: ElementKind, name: String): Boolean =
        captures(ownerKind, ownerName) && exclude.none { it.kind == kind && it.name == name }
}
