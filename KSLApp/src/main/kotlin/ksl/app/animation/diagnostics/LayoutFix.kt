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
 *     along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package ksl.app.animation.diagnostics

import ksl.app.animation.layout.AnchorRef
import ksl.app.animation.layout.AnimationLayout
import ksl.animation.ElementKind
import ksl.app.animation.layout.LayoutShape
import ksl.app.animation.layout.labelFor
import ksl.app.animation.layout.positionOf
import ksl.app.animation.layout.withElementLabel
import ksl.app.animation.layout.withElementMoved
import ksl.app.animation.layout.withFunctionalPath
import ksl.app.animation.layout.withGuidedTransporterColor
import ksl.app.animation.layout.withMovableResourceColor
import ksl.app.animation.layout.withObjectClass
import ksl.app.animation.layout.withQueueProperties

/**
 * A change to a layout that removes what a check found. Each is one of the layout editor's own changes, so it
 * can be described to a person, applied by the app, or asked of the server's edit tool as one operation.
 */
sealed interface LayoutFix {

    /** What the change does, in a sentence. */
    val description: String

    /** The layout with this change made. */
    fun applyTo(layout: AnimationLayout): AnimationLayout

    /** Moves the element [kind] [name] to ([x], [y]). */
    data class Move(val kind: ElementKind, val name: String, val x: Double, val y: Double) : LayoutFix {
        override val description: String get() = "move ${kind.word()} $name to (${x.short()}, ${y.short()})"
        override fun applyTo(layout: AnimationLayout): AnimationLayout = layout.withElementMoved(kind, name, x, y)
    }

    /** Hides the name of the element [kind] [name], keeping its value (a queue's count, say) where it has one. */
    data class HideName(val kind: ElementKind, val name: String) : LayoutFix {
        override val description: String get() = "hide the name of ${kind.word()} $name"
        override fun applyTo(layout: AnimationLayout): AnimationLayout {
            val current = layout.labelFor(kind, name)
            return layout.withElementLabel(
                kind, name, current?.text, current?.dx ?: 0.0, current?.dy ?: DEFAULT_NAME_DY, visible = false,
                valueDx = current?.valueDx ?: 0.0, valueDy = current?.valueDy ?: DEFAULT_VALUE_DY,
                valueVisible = current?.valueVisible ?: true
            )
        }
    }

    /** Sets how queue [name] is drawn: the direction it grows in, the space between members and how many show. */
    data class Queue(val name: String, val growthDegrees: Double, val spacing: Double, val maxShown: Int) : LayoutFix {
        override val description: String
            get() = "draw queue $name growing at ${growthDegrees.short()} degrees, showing up to $maxShown"
        override fun applyTo(layout: AnimationLayout): AnimationLayout =
            layout.withQueueProperties(name, growthDegrees, spacing, maxShown)
    }

    /** Gives the movable resource [name] the colour [color]. */
    data class MoverColor(val name: String, val color: String) : LayoutFix {
        override val description: String get() = "colour mover $name $color"
        override fun applyTo(layout: AnimationLayout): AnimationLayout = layout.withMovableResourceColor(name, color)
    }

    /** Gives the transporter [name] the colour [color]. */
    data class TransporterColor(val name: String, val color: String) : LayoutFix {
        override val description: String get() = "colour transporter $name $color"
        override fun applyTo(layout: AnimationLayout): AnimationLayout = layout.withGuidedTransporterColor(name, color)
    }

    /** Gives the entity type [type] the colour [color], keeping its shape and size. */
    data class EntityColor(val type: String, val color: String) : LayoutFix {
        override val description: String get() = "colour entity type $type $color"
        override fun applyTo(layout: AnimationLayout): AnimationLayout {
            val current = layout.objectClasses.firstOrNull { it.typeName == type }
            return layout.withObjectClass(
                type, current?.shape ?: LayoutShape.CIRCLE, color, current?.size ?: DEFAULT_ENTITY_SIZE, current?.imageRef
            )
        }
    }

    /** Draws the route entities travel between [from] and [to] as a straight path. */
    data class Route(val from: AnchorRef, val to: AnchorRef) : LayoutFix {
        override val description: String get() = "draw the route from ${from.name} to ${to.name}"
        override fun applyTo(layout: AnimationLayout): AnimationLayout =
            layout.withFunctionalPath("${from.name}->${to.name}", from, to, emptyList())
    }

    /** Several changes made together, in order, because one without the others would leave the picture worse. */
    data class Together(val fixes: List<LayoutFix>) : LayoutFix {
        override val description: String get() = fixes.joinToString(", and ") { it.description }
        override fun applyTo(layout: AnimationLayout): AnimationLayout = fixes.fold(layout) { l, f -> f.applyTo(l) }
    }

    companion object {
        private const val DEFAULT_NAME_DY = -12.0
        private const val DEFAULT_VALUE_DY = 14.0
        private const val DEFAULT_ENTITY_SIZE = 10.0

        /** Moves [kind] [name] by ([dx], [dy]) from where [layout] has it, or null when it is not placed. */
        internal fun moveBy(layout: AnimationLayout, kind: ElementKind, name: String, dx: Double, dy: Double): Move? =
            layout.positionOf(kind, name)?.let { Move(kind, name, round1(it.x + dx), round1(it.y + dy)) }

        internal fun round1(v: Double): Double = Math.round(v * 10.0) / 10.0
    }
}

/** The element kind as a person names it. */
internal fun ElementKind.word(): String = when (this) {
    ElementKind.MOVABLE_RESOURCE -> "mover"
    ElementKind.GUIDED_TRANSPORTER -> "transporter"
    ElementKind.ENTITY_TYPE -> "entity type"
    else -> name.lowercase().replace('_', ' ')
}

/** A coordinate written for a person: at most one decimal, none when whole. */
internal fun Double.short(): String {
    val r = Math.round(this * 10.0) / 10.0
    return if (r == Math.floor(r)) r.toLong().toString() else r.toString()
}
