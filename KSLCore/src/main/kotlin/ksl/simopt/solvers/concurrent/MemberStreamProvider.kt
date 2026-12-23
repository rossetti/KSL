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

package ksl.simopt.solvers.concurrent

import ksl.utilities.random.rng.RNStreamIfc
import ksl.utilities.random.rng.RNStreamProvider
import ksl.utilities.random.rng.RNStreamProviderIfc
import java.util.Collections
import java.util.IdentityHashMap

/**
 *  The solver-side stream provider of one member of a concurrent run: a fresh provider whose every
 *  stream is moved, once, to the start of sub-stream [subStreamOffset] when the provider first hands
 *  it out. Members numbered 0, 1, 2, ... therefore draw from independent sub-streams of the same
 *  streams, however many streams a solver draws as it runs (ISC opens one for each COMPASS search),
 *  and member 0 draws exactly what a solver on a fresh provider draws. Resetting a stream to its
 *  start returns it to sub-stream 0, so a member's solver must not do that.
 *
 *  @param subStreamOffset the sub-stream every stream starts at; must be >= 0
 */
internal class MemberStreamProvider(
    val subStreamOffset: Long,
    private val base: RNStreamProviderIfc = RNStreamProvider()
) : RNStreamProviderIfc by base {

    init {
        require(subStreamOffset >= 0) { "The sub-stream offset must be >= 0; was $subStreamOffset" }
    }

    private val positioned: MutableSet<RNStreamIfc> = Collections.newSetFromMap(IdentityHashMap())

    override fun defaultRNStream(): RNStreamIfc = position(base.defaultRNStream())

    override fun nextRNStream(): RNStreamIfc = position(base.nextRNStream())

    override fun rnStream(streamNum: Int): RNStreamIfc = position(base.rnStream(streamNum))

    private fun position(stream: RNStreamIfc): RNStreamIfc {
        synchronized(positioned) {
            if (positioned.add(stream)) stream.advanceSubStreams(subStreamOffset)
        }
        return stream
    }

    companion object {
        /**
         *  The solver-side provider for member [memberIndex] of a concurrent run; the prototype
         *  (a negative index, never run) gets sub-stream 0.
         */
        fun forMember(memberIndex: Int): MemberStreamProvider = MemberStreamProvider(maxOf(memberIndex, 0).toLong())
    }
}
