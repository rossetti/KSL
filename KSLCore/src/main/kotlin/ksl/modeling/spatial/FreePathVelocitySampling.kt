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

/**
 * How often a free-path vehicle's velocity is drawn, when its velocity is random, for a journey made
 * through the movement seam (`driveTo`, or a free-path fleet). The `move` verbs draw once per move
 * whatever this says.
 *
 * Either way one velocity is kept for each step, so a step's duration, its operating time and the
 * credit for part of a step agree.
 */
enum class FreePathVelocitySampling {

    /**
     * Drawn once when a journey begins and kept to its end, across a halt and its resume. A
     * redirection is a new journey and draws again. Matches a guided transporter's
     * `VelocitySampling.PER_MOVE`, so a free-path model and a guided model of the same system draw
     * the same velocities for the same moves.
     */
    PER_MOVE,

    /** Drawn again for every step: a drive whose speed fluctuates over short distances. */
    PER_STEP
}
