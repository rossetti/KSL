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
package ksl.modeling.guidedpath

import ksl.modeling.guidedpath.routing.Route

/**
 * What a speed policy is told about a zone a guided vehicle has just claimed and is about to travel.
 *
 * @param V the vehicle's type: a [GuidedTransporter], or the AGV that owns it
 * @property vehicle the vehicle about to travel the zone
 * @property zone the zone just claimed
 * @property route the route under way, whose next zone is [zone]. It is the transporter's own route and moves on
 *   as the transporter does, so read it during the call rather than keeping it
 * @property sampledVelocity the vehicle's own draw for this zone under its velocity sampling policy, before the
 *   link's velocity factor
 */
class GuidedStep<out V>(
    val vehicle: V,
    val zone: Zone,
    val route: Route,
    val sampledVelocity: Double
) {
    override fun toString(): String =
        "GuidedStep(vehicle=$vehicle, zone=${zone.name}, sampledVelocity=$sampledVelocity)"
}

/**
 * Told how a guided vehicle moves, zone by zone. Every method does nothing unless overridden, so a listener
 * overrides only what it needs. Each is called once the movement engine's own state is consistent.
 *
 * A listener observes. Commanding a vehicle, or taking or giving back zones, from it throws; schedule an event, even
 * with no delay, and do it from there. `TransporterArrivalListenerIfc` keeps the right to send a transporter on.
 *
 * @param V the vehicle's type: a [GuidedTransporter], or the AGV that owns it
 */
interface GuidedMovementListenerIfc<in V> {

    /** A move begins toward [destination], or a redirection takes effect at a zone boundary. */
    fun journeyStarted(vehicle: V, destination: GuidedPathNetwork.Intersection) {}

    /** The vehicle claimed [zone] and will travel it at [velocity], before the link's velocity factor. */
    fun zoneClaimed(vehicle: V, zone: Zone, velocity: Double) {}

    /** The vehicle finished entering [zone]: it covers it, before any redirection is applied. */
    fun zoneEntered(vehicle: V, zone: Zone) {}

    /** The vehicle waits for [awaitedZone], or for [awaitedLink] to change when a link holds it up. */
    fun blocked(vehicle: V, awaitedZone: Zone, awaitedLink: Link?) {}

    /**
     * The vehicle stopped waiting: it tries its claim again, or it was redirected. Follows each [blocked] once within
     * a replication; a replication that ends with the vehicle waiting tells nothing more.
     */
    fun unblocked(vehicle: V) {}

    /**
     * A movement gate stopped the vehicle at [zone]: the gate named [gateName], or, when [gateName] is null, a
     * fleet's own gate.
     */
    fun halted(vehicle: V, zone: Zone, gateName: String?) {}

    /**
     * A halt ended: the vehicle was resumed, or given a new move. A replication that ends with the vehicle halted
     * tells nothing more.
     */
    fun resumed(vehicle: V) {}

    /** The route ended: the vehicle is settled where it was going, before any arrival listener is told. */
    fun arrived(vehicle: V) {}
}

/**
 * Something holding a zone on a guided vehicle's remaining route: another vehicle, a crossing, a closure or a crowd.
 *
 * @property holder what holds the zone
 * @property zone the nearest zone of the route it holds
 * @property distance how far along the route the start of [zone] is from the vehicle's leading edge, in the zones'
 *   own lengths
 */
class HolderAhead(val holder: ZoneHolderIfc, val zone: Zone, val distance: Double) {

    /** The holder as a transporter, or null when it is not one. */
    val transporter: GuidedTransporter?
        get() = holder as? GuidedTransporter

    override fun toString(): String = "HolderAhead(holder=${holder.name}, zone=${zone.name}, distance=$distance)"
}
