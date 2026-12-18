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

package ksl.utilities.random.rng

import ksl.utilities.IdentityIfc

class RNStreamFactory {

    companion object {
        /* private static constants global to all stream factories of this class */
        private const val m1 = 4294967087.0
        private const val m2 = 4294944443.0
        private const val a12 = 1403580.0
        private const val a13n = 810728.0
        private const val a21 = 527612.0
        private const val a23n = 1370589.0
        private const val norm = 2.328306549295727688e-10

        /* the following arrays are final and their elements should never be changed*/
        private val A1p76 = arrayOf(
                doubleArrayOf(82758667.0, 1871391091.0, 4127413238.0),
                doubleArrayOf(3672831523.0, 69195019.0, 1871391091.0),
                doubleArrayOf(3672091415.0, 3528743235.0, 69195019.0))

        private val A2p76 = arrayOf(
                doubleArrayOf(1511326704.0, 3759209742.0, 1610795712.0),
                doubleArrayOf(4292754251.0, 1511326704.0, 3889917532.0),
                doubleArrayOf(3859662829.0, 4292754251.0, 3708466080.0))

        private val A1p127 = arrayOf(
                doubleArrayOf(2427906178.0, 3580155704.0, 949770784.0),
                doubleArrayOf(226153695.0, 1230515664.0, 3580155704.0),
                doubleArrayOf(1988835001.0, 986791581.0, 1230515664.0))

        private val A2p127 = arrayOf(
                doubleArrayOf(1464411153.0, 277697599.0, 1610723613.0),
                doubleArrayOf(32183930.0, 1464411153.0, 1022607788.0),
                doubleArrayOf(2824425944.0, 32183930.0, 2093834863.0))

        /**
         * Multiply the first half of v by A with a modulo of m1
         * and the second half by B with a modulo of m2
         */
        private fun multMatVect(v: DoubleArray, A: Array<DoubleArray>, m1: Double,
                                B: Array<DoubleArray>, m2: Double) {
            val vv = DoubleArray(3)
            for (i in 0..2) vv[i] = v[i]
//          calls  ArithmeticMod.matVecModM(A, vv, vv, m1)
            matVecModM(A, vv, vv, m1)
            for (i in 0..2) v[i] = vv[i]
            for (i in 0..2) vv[i] = v[i + 3]
//          calls  ArithmeticMod.matVecModM(B, vv, vv, m2)
            matVecModM(B, vv, vv, m2)
            for (i in 0..2) v[i + 3] = vv[i]
        }

        /**
         * Returns (A raised to n) mod m for a 3x3 matrix A, using binary exponentiation.
         * Requires n >= 1. Because A here is always a power of a single jump matrix, the
         * accumulated factors commute, so multiplication order does not matter.
         */
        private fun subStreamJumpPower(A: Array<DoubleArray>, m: Double, n: Long): Array<DoubleArray> {
            val result = Array(3) { i -> DoubleArray(3) { j -> if (i == j) 1.0 else 0.0 } }
            val base = Array(3) { i -> A[i].copyOf() }
            var e = n
            while (e > 0L) {
                if (e and 1L == 1L) {
                    matMatModM(base, result, result, m) // result = base * result (mod m)
                }
                matMatModM(base, base, base, m)         // base = base * base (mod m)
                e = e shr 1
            }
            return result
        }

        /**
         * Throws IllegalArgument exception if seed is not valid
         *
         * @param seed the seed to check
         */
        private fun validateSeed(seed: LongArray) {
            require(seed.size >= 6) { "Seed must contain 6 values" }
            require(!(seed[0] == 0L && seed[1] == 0L && seed[2] == 0L)) { "The first 3 values must not be 0" }
            require(!(seed[3] == 0L && seed[4] == 0L && seed[5] == 0L)) { "The last 3 values must not be 0" }
            val m1 = 4294967087L
            require(!(seed[0] >= m1 || seed[1] >= m1 || seed[2] >= m1)) { "The first 3 values must be less than $m1" }
            val m2 = 4294944443L
            require(!(seed[3] >= m2 || seed[4] >= m2 || seed[5] >= m2)) { "The last 3 values must be less than $m2" }
        }

        /**
         * Used to check seeds to see if they are valid for the factory
         *
         * @param seed the seed to check
         * @return true if the supplied seed can be used, false otherwise
         */
        fun checkSeed(seed: LongArray): Boolean {
            if (seed.size < 6) return false
            if (seed[0] == 0L && seed[1] == 0L && seed[2] == 0L) return false
            if (seed[3] == 0L && seed[4] == 0L && seed[5] == 0L) return false
            val m1 = 4294967087L
            if (seed[0] >= m1 || seed[1] >= m1 || seed[2] >= m1) return false
            val m2 = 4294944443L
            return !(seed[3] >= m2 || seed[4] >= m2 || seed[5] >= m2)
        }

    }

    /**
     * Default seed of the package and seed for the next stream to be created.
     * This represents the state of the factory. This array changes
     * as streams are created. Here it is initialized to the default starting point.
     */
    private val nextSeed = doubleArrayOf(12345.0, 12345.0, 12345.0, 12345.0, 12345.0, 12345.0)

    /**
     * A counter to count the number of created streams
     */
    private var myStreamCounter = 0

    /**
     * Gets the default initial package seed: seed = {12345, 12345, 12345,
     * 12345, 12345, 12345};
     *
     * @return an array holding the initial seed values
     */
    fun defaultInitialFactorySeed(): LongArray {
        return longArrayOf(12345, 12345, 12345, 12345, 12345, 12345)
    }

    /**
     * Returns the current factory seed. This is essentially the "state" of the generator.
     *
     * @return the array of seed values for the current state
     */
    fun getFactorySeed(): LongArray {
        val seed = LongArray(6)
        for (i in 0..5) {
            seed[i] = nextSeed[i].toLong()
        }
        return seed
    }

    /**
     * Sets the initial seed to the six integers in the vector seed[0..5]. This
     * will be the seed (initial state) of the first stream. By default, this
     * seed is (12345, 12345, 12345, 12345, 12345, 12345).
     *
     *
     * If it is	called,	the first 3 values of the seed must all be less than m1
     * = 4294967087, and not all 0; and the last 3 values must all be less than
     * m2 = 4294944443, and not all 0. Throws illegal argument exception for
     * invalid seeds.
     *
     * @param seed the seeds
     */
    fun setFactorySeed(seed: LongArray = longArrayOf(12345, 12345, 12345, 12345, 12345, 12345)) {
        // Must use long because there is no unsigned int type.
        validateSeed(seed)
        for (i in 0..5) {
            nextSeed[i] = seed[i].toDouble()
        }
    }

    /**
     * Resets the package seed to the default initial package seed: seed =
     * {12345, 12345, 12345, 12345, 12345, 12345};
     */
    fun resetFactorySeed() {
        setFactorySeed(defaultInitialFactorySeed())
    }

    /**
     * Advances the seeds n times. Acts as if n streams were created, without
     * actually creating the streams. The seeds will be advanced 2^127 steps
     *
     * @param n the number of times to advance, must be 1 or more
     */
    fun advanceSeeds(n: Int = 1) {
        require(n > 0){
            "The number of times to advance must be > 0"
        }
        for (k in 1..n) {
            multMatVect(nextSeed, A1p127, m1, A2p127, m2)
        }
    }

    /**
     * Tells the factory to make and return a RNStream with the provided name
     *
     * @param name can be null
     * @return the made stream
     */
    fun nextStream(name: String? = null): RNStreamIfc {
        // create the stream using the current seed state of the factory
        return RNStream(name)
    }

    /**
     * Instances of RNStream are what is made by the factory. Each created
     * stream should be 2 to 127 {@literal 2^127} steps ahead of the last stream created.
     */
    inner class RNStream(sName: String? = null) : IdentityIfc, RNStreamIfc,
            RNStreamNewInstanceIfc, GetAntitheticStreamIfc {

        override var streamProvider: RNStreamProviderIfc? = null
            internal set

        override var advanceToNextSubStreamOption: Boolean = true

        override var resetStartStreamOption: Boolean = true

        /**
         * The id of this object
         */
        override val id : Int = ++myStreamCounter

        /**
         * Describes the stream (for writing the state, error messages, etc.).
         */
        override val name: String = sName ?: (this::class.simpleName + "_" + id)

        override var label: String? = null

        /**
         * This stream generates antithetic variates if and only if {\tt antithetic = true}.
         */
        override var antithetic : Boolean = false

        /**
         * The previous U generated (returned) by randU01()
         */
        override var previousU : Double = Double.NaN
            private set

        override val antitheticValue: Double
            get() = 1.0 - previousU

        // The arrays Cg, Bg and Ig contain the current state,
        // the starting point of the current sub-stream,
        // and the starting point of the stream, respectively.
        private var Cg0 = 0.0
        private var Cg1 = 0.0
        private var Cg2 = 0.0
        private var Cg3 = 0.0
        private var Cg4 = 0.0
        private var Cg5 = 0.0
        private val Bg = DoubleArray(6)
        private val Ig = DoubleArray(6)

        private var mySubStreamIndex = 0L

        /**
         * The index of the current sub-stream within this stream, counted from 0 at the stream's
         * start. It reaches [RNStreamControlIfc.SUB_STREAMS_PER_STREAM] only as an end position,
         * after the last sub-stream: no sub-stream of this stream lies there.
         */
        val subStreamIndex: Long
            get() = mySubStreamIndex

        init {
            //previousU = Double.NaN
            // copies the current factory seed value to the initial state vector
            // of the newly created stream
            // copies the current factory seed value to the initial state vector
            // of the newly created stream
            for (i in 0..5) Ig[i] = nextSeed[i]
            // cause Bg to be set to Ig, and Cg set to Bg
            // cause Bg to be set to Ig, and Cg set to Bg
            resetStartStream()
            // advances nextSeed by 2^127 steps, to be ready for next stream
            multMatVect(nextSeed, A1p127, m1, A2p127, m2)
        }

        override fun resetStartStream() {
            for (i in 0..5) Bg[i] = Ig[i]
            mySubStreamIndex = 0L
            resetStartSubStream()
            RNStreamProvider.logger.trace{"Resetting $this to its starting stream."}
        }

        override fun resetStartSubStream() {
            Cg0 = Bg[0]
            Cg1 = Bg[1]
            Cg2 = Bg[2]
            Cg3 = Bg[3]
            Cg4 = Bg[4]
            Cg5 = Bg[5]
        }

        override fun advanceToNextSubStream() {
            check(mySubStreamIndex < RNStreamControlIfc.SUB_STREAMS_PER_STREAM) {
                "The stream $name is past its last sub-stream; advancing it again would run into the next stream"
            }
            mySubStreamIndex++
            multMatVect(Bg, A1p76, m1, A2p76, m2)
            resetStartSubStream()
            RNStreamProvider.logger.trace{"Advancing $this to its next sub-stream."}
        }

        override fun advanceSubStreams(n: Long) {
            require(n >= 0) { "The number of sub-streams to advance must be >= 0; was $n" }
            require(n <= RNStreamControlIfc.SUB_STREAMS_PER_STREAM - mySubStreamIndex) {
                "The stream $name is on sub-stream $mySubStreamIndex of ${RNStreamControlIfc.SUB_STREAMS_PER_STREAM}; " +
                        "advancing it $n sub-streams would run into the next stream"
            }
            if (n == 0L) return
            mySubStreamIndex += n
            // Apply the n-fold 2^76 sub-stream jump to Bg in O(log n): Bg = (A^n) * Bg (mod m),
            // for each half under its modulus. Equivalent to n calls of advanceToNextSubStream().
            val p1 = subStreamJumpPower(A1p76, m1, n)
            val p2 = subStreamJumpPower(A2p76, m2, n)
            val half = DoubleArray(3)
            for (i in 0..2) half[i] = Bg[i]
            matVecModM(p1, half, half, m1)
            for (i in 0..2) Bg[i] = half[i]
            for (i in 0..2) half[i] = Bg[i + 3]
            matVecModM(p2, half, half, m2)
            for (i in 0..2) Bg[i + 3] = half[i]
            resetStartSubStream()
            RNStreamProvider.logger.trace{"Advancing $this by $n sub-streams."}
        }

        /**
         * Returns the seed for the start of the sub-stream
         *
         * @return the seed for the start of the sub-stream
         */
        fun startingSubStreamSeed(): LongArray {
            val seed = LongArray(6)
            for (i in 0..5) {
                seed[i] = Bg[i].toLong()
            }
            return seed
        }

        /**
         * Returns the current state C_g of this stream. This is a vector of 6
         * integers. This method is convenient if we want to save the state for
         * subsequent use.
         *
         * @return the current state of the generator
         */
        fun state(): LongArray {
            return longArrayOf(Cg0.toLong(), Cg1.toLong(), Cg2.toLong(),
                    Cg3.toLong(), Cg4.toLong(), Cg5.toLong())
        }

        override fun randU01(): Double {
            previousU = U01()
            return previousU
        }

        /**
         * The primary method for getting pseudo-random numbers
         */
        private fun U01(): Double {
            /* Component 1 */
            var p1: Double = a12 * Cg1 - a13n * Cg0
            var k: Int = (p1 / m1).toInt()
            p1 -= k * m1
            if (p1 < 0.0) p1 += m1
            Cg0 = Cg1
            Cg1 = Cg2
            Cg2 = p1
            /* Component 2 */
            var p2: Double = a21 * Cg5 - a23n * Cg3
            k = (p2 / m2).toInt()
            p2 -= k * m2
            if (p2 < 0.0) p2 += m2
            Cg3 = Cg4
            Cg4 = Cg5
            Cg5 = p2
            /* Combination */
            val u = if (p1 > p2) (p1 - p2) * norm else (p1 - p2 + m1) * norm
            return if (antithetic) 1 - u else u
        }

        override fun crnInstance(name: String?): RNStreamIfc {
            val s: RNStream = RNStream(name)
            s.antithetic = antithetic
            s.resetStartStreamOption = resetStartStreamOption
            s.advanceToNextSubStreamOption = advanceToNextSubStreamOption
            s.previousU = previousU
            s.mySubStreamIndex = mySubStreamIndex
            s.Cg0 = Cg0
            s.Cg1 = Cg1
            s.Cg2 = Cg2
            s.Cg3 = Cg3
            s.Cg4 = Cg4
            s.Cg5 = Cg5
            for (i in 0..5) {
                s.Bg[i] = Bg[i]
                s.Ig[i] = Ig[i]
            }
            return s
        }

        override fun antitheticInstance(name: String?): RNStreamIfc {
            val s = crnInstance(name)
            s.antithetic = !s.antithetic
            return s
        }

        override fun toString(): String {
            return "RNStream(id=$id, name='$name', label=$label, antithetic=$antithetic)"
        }

    }

}