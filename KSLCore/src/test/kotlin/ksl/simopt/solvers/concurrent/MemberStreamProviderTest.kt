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

import ksl.utilities.random.rng.RNStreamProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class MemberStreamProviderTest {

    private fun firstDraws(provider: ksl.utilities.random.rng.RNStreamProviderIfc): List<Double> =
        listOf(provider.rnStream(0).randU01(), provider.nextRNStream().randU01(), provider.rnStream(5).randU01())

    @Test
    @DisplayName("Member 0 draws as a fresh provider does; member 1 draws otherwise")
    fun memberZeroMatchesAFreshProvider() {
        val fresh = firstDraws(RNStreamProvider())
        assertEquals(fresh, firstDraws(MemberStreamProvider.forMember(0)))
        assertEquals(fresh, firstDraws(MemberStreamProvider.forMember(SolverFactoryIfc.PROTOTYPE_MEMBER_INDEX)))
        val one = firstDraws(MemberStreamProvider.forMember(1))
        for (i in fresh.indices) assertNotEquals(fresh[i], one[i]) { "stream draw $i" }
    }

    @Test
    @DisplayName("Member k's streams start at sub-stream k, each moved once however often it is asked for")
    fun streamsStartAtTheMembersSubStream() {
        val reference = RNStreamProvider().rnStream(3).apply { advanceSubStreams(2) }.randU01()
        val member = MemberStreamProvider.forMember(2)
        val stream = member.rnStream(3)
        assertEquals(stream, member.rnStream(3))
        assertEquals(reference, stream.randU01())
        assertThrows<IllegalArgumentException> { MemberStreamProvider(-1) }
    }
}
