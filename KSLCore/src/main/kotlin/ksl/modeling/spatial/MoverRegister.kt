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
package ksl.modeling.spatial

import ksl.simulation.ModelElement
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A movable resource seen by a [MoverRegister] at the instant of a query.
 *
 * @property mover the movable resource
 * @property x where it is now, from its `planarPositionNow`
 * @property y where it is now, from its `planarPositionNow`
 * @property distance how far it is from the point the query asked about
 * @property isTravelling true while a journey through the movement seam is under way, halted or not
 * @property isHalted true while it is halted
 * @property velocity its `currentVelocity` while it moves; 0.0 when it is idle or halted
 * @property heading the direction of the leg it is travelling, in radians from the x axis; null when it is idle or
 *   halted
 */
class MoverAt(
    val mover: MovableResource,
    val x: Double,
    val y: Double,
    val distance: Double,
    val isTravelling: Boolean,
    val isHalted: Boolean,
    val velocity: Double,
    val heading: Double?
) {
    override fun toString(): String =
        "MoverAt(mover=${mover.name}, x=$x, y=$y, distance=$distance, velocity=$velocity, heading=$heading)"
}

/**
 * The movable resources of one [Euclidean2DPlane] that a model wants to find by where they are: which are within a
 * radius of a point, near a mover, or ahead of one. For a speed policy that slows a vehicle when another is close in
 * front, a gate that holds one back from a crowded place, or a rule that picks the nearest mover.
 *
 * Each query reads every member's `planarPositionNow`, `currentVelocity`, `isTravelling` and `isHalted` at that
 * instant, a linear scan that is exact and costs one pass over the members. Results are sorted by distance, ties by
 * model element id, so a run reproduces exactly. Idle and halted members are listed, with velocity 0.0 and no
 * heading; the caller decides what they mean. A member moved by a process verb's `move` reads as where it set out
 * from until it arrives, which is what its own `currentLocation` says.
 *
 * At a step boundary a member's position is the point its step is about to place, whichever event the calendar runs
 * first; its velocity, its heading and whether it is travelling change when its own step event runs, so at that
 * instant they depend on calendar order.
 *
 * Members are added and removed while the model is not running and are kept across replications; the register has
 * no state of its own between replications.
 *
 * @param parent the register's parent in the model
 * @param plane the spatial model every member moves in
 * @param name a name for the register
 */
class MoverRegister @JvmOverloads constructor(
    parent: ModelElement,
    val plane: Euclidean2DPlane,
    name: String? = null
) : ModelElement(parent, name) {

    private val myMembers = mutableListOf<MovableResource>()

    /** The registered movers, in the order added. */
    val members: List<MovableResource>
        get() = myMembers.toList()

    /** True when [mover] may be added: it moves in [plane], is not registered yet, and the model is not running. */
    fun canAdd(mover: MovableResource): Boolean =
        model.isNotRunning && mover.spatialModel === plane && myMembers.none { it === mover }

    /**
     * Registers [mover].
     *
     * @throws IllegalStateException while the model is running
     * @throws IllegalArgumentException for a mover of another spatial model, or one already registered
     */
    fun add(mover: MovableResource) {
        check(model.isNotRunning) { "Mover register $name cannot add ${mover.name} while the model is running." }
        require(mover.spatialModel === plane) {
            "Mover register $name keeps the movers of ${plane.name}; ${mover.name} moves in ${mover.spatialModel.name}."
        }
        require(myMembers.none { it === mover }) { "Mover register $name already has ${mover.name}." }
        myMembers.add(mover)
    }

    /**
     * Removes [mover]; false when it was not registered.
     *
     * @throws IllegalStateException while the model is running
     */
    fun remove(mover: MovableResource): Boolean {
        check(model.isNotRunning) { "Mover register $name cannot remove ${mover.name} while the model is running." }
        return myMembers.removeIf { it === mover }
    }

    /** The members within [radius] of the point ([x], [y]), nearest first. */
    fun within(x: Double, y: Double, radius: Double): List<MoverAt> {
        requireRadius(radius)
        return scan(x, y, radius) { true }
    }

    /** The members within [radius] of [center], nearest first. */
    fun within(center: LocationIfc, radius: Double): List<MoverAt> = within(center.x, center.y, radius)

    /** The other members within [radius] of where [mover] is now, nearest first. */
    fun neighborsOf(mover: MovableResource, radius: Double): List<MoverAt> {
        requireRadius(radius)
        val at = mover.planarPositionNow
        return scan(at.x, at.y, radius) { it !== mover }
    }

    /**
     * The other members within [radius] of [mover] and within [halfAngleDegrees] of its heading, nearest first: the
     * direction to a member makes an angle with the heading of at most [halfAngleDegrees], inclusive. The heading is
     * the direction of the leg it is travelling, so a mover that is idle or halted has nothing ahead and gets an
     * empty list. A member at exactly [mover]'s position has no direction and is not ahead.
     *
     * @throws IllegalArgumentException for a radius that is negative or NaN, or a half angle outside (0, 180]
     */
    fun ahead(mover: MovableResource, radius: Double, halfAngleDegrees: Double): List<MoverAt> {
        requireRadius(radius)
        require(halfAngleDegrees > 0.0 && halfAngleDegrees <= 180.0) {
            "Mover register $name was given a half angle of $halfAngleDegrees degrees; it must be in (0, 180]."
        }
        val heading = headingOf(mover) ?: return emptyList()
        val at = mover.planarPositionNow
        val hx = cos(heading)
        val hy = sin(heading)
        val limit = Math.toRadians(halfAngleDegrees)
        return scan(at.x, at.y, radius) { other ->
            if (other === mover) return@scan false
            val p = other.planarPositionNow
            val dx = p.x - at.x
            val dy = p.y - at.y
            val d = sqrt(dx * dx + dy * dy)
            if (d == 0.0) return@scan false
            val cosine = ((dx * hx + dy * hy) / d).coerceIn(-1.0, 1.0)
            acos(cosine) <= limit + ANGLE_TOLERANCE
        }
    }

    private fun scan(x: Double, y: Double, radius: Double, keep: (MovableResource) -> Boolean): List<MoverAt> {
        val found = mutableListOf<MoverAt>()
        for (m in myMembers) {
            val p = m.planarPositionNow
            val d = p.distanceTo(x, y)
            if (d > radius || !keep(m)) continue
            val moving = m.isTravelling && !m.isHalted
            found.add(
                MoverAt(
                    m, p.x, p.y, d, m.isTravelling, m.isHalted,
                    if (moving) m.currentVelocity else 0.0,
                    if (moving) headingOf(m) else null
                )
            )
        }
        found.sortWith(compareBy<MoverAt> { it.distance }.thenBy { it.mover.id })
        return found
    }

    private fun headingOf(mover: MovableResource): Double? {
        if (!mover.isTravelling || mover.isHalted) return null
        // the leg's ends, not its progress: inside the mover's own speed policy or gate no step is in flight
        val (from, to) = mover.legEndsNow() ?: return null
        val dx = to.x - from.x
        val dy = to.y - from.y
        if (dx == 0.0 && dy == 0.0) return null
        return atan2(dy, dx)
    }

    private fun requireRadius(radius: Double) {
        require(!radius.isNaN() && radius >= 0.0) {
            "Mover register $name was given a radius of $radius; a radius must be >= 0.0."
        }
    }

    private companion object {
        // so that a member on the boundary of the cone is ahead despite rounding in acos
        const val ANGLE_TOLERANCE = 1.0e-12
    }
}
