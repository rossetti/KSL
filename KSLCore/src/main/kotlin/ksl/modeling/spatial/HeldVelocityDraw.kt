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

package ksl.modeling.spatial

import ksl.utilities.GetValueIfc

/**
 * One velocity held in front of a vehicle's velocity stream, so that reading the velocity a vehicle
 * will use next does not use up a draw.
 *
 * A move takes its velocity with [take]; anything that only wants to know that velocity, such as a
 * dispatching rule quoting a completion time, uses [peek]. The values moves receive are then the
 * stream's values in order, however often the velocity is read in between.
 *
 * Cleared after each replication by its owner, never at initialization, so a peek made during
 * another element's initialization is the value the first move uses.
 */
internal class HeldVelocityDraw(
    private val source: GetValueIfc,
    private val owner: String
) : GetValueIfc {

    private var held = Double.NaN

    /** The velocity the next [take] will return, drawn now if nothing is held. */
    fun peek(): Double {
        if (held.isNaN()) held = draw()
        return held
    }

    /** The held velocity, or a fresh draw if nothing is held; afterwards nothing is held. */
    fun take(): Double = if (held.isNaN()) draw() else held.also { held = Double.NaN }

    override fun value(): Double = take()

    /** Forgets any held velocity. */
    fun clear() {
        held = Double.NaN
    }

    private fun draw(): Double = source.value.also {
        check(it > 0.0) {
            "($owner) drew a velocity of $it. A velocity must be > 0.0, so the velocity random " +
                    "variable must not be able to produce zero or a negative value."
        }
    }
}
