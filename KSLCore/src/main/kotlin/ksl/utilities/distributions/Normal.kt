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
package ksl.utilities.distributions

import ksl.utilities.Interval
import ksl.utilities.random.rng.RNStreamProviderIfc
import ksl.utilities.random.rvariable.*
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt


/** Models normally distributed random variables
 * @param mean of the distribution
 * @param variance must be &gt; 0
 * @param name an optional name/label
 */
class Normal(mean: Double = 0.0, variance: Double = 1.0, name: String? = null) :
    Distribution(name), ContinuousDistributionIfc,
    LossFunctionDistributionIfc, ThirdOrderLossFunctionIfc, InverseCDFIfc, GetRVariableIfc,
    RVParametersTypeIfc by RVType.Normal, MomentsIfc {

    init {
        require(variance > 0) { "Variance must be positive" }
        require(mean.isFinite()) { "The mean must be finite" }
    }

    override var mean: Double = mean
        set(value) {
            require(value.isFinite()) { "The mean must be finite" }
            field = value
        }

    override var variance: Double = variance
        set(value) {
            require(value > 0) { "Variance must be positive" }
            field = value
        }

    /** Constructs a normal distribution with
     * mean = parameters[0] and variance = parameters[1]
     * @param parameters An array with the mean and variance
     */
    constructor(parameters: DoubleArray) : this(parameters[0], parameters[1], null)

    override fun instance(): Normal {
        return Normal(this@Normal.mean, this@Normal.variance)
    }

    override fun domain(): Interval {
        return Interval(Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY)
    }

    override fun mean(): Double {
        return this@Normal.mean
    }

    override fun variance(): Double {
        return this@Normal.variance
    }

    override fun cdf(x: Double): Double {
        return stdNormalCDF((x - this@Normal.mean) / standardDeviation())
    }

    override fun pdf(x: Double): Double {
        val z = (x - this@Normal.mean) / standardDeviation()
        return stdNormalPDF(z) / standardDeviation()
    }

    override fun invCDF(p: Double): Double {
        val z = stdNormalInvCDF(p)
        return z * standardDeviation() + this@Normal.mean
    }

    override fun sumLogLikelihood(data: DoubleArray): Double {
        if (data.isEmpty()) {
            return 0.0
        }
        val n = data.size.toDouble()
        val no2 = n / 2.0
        var sumSQDev = 0.0
        for (x in data) {
            sumSQDev = sumSQDev + (x - this@Normal.mean) * (x - this@Normal.mean)
        }
        val sumLL = -no2 * (ln2pi + ln(this@Normal.variance)) - (sumSQDev / (2.0 * this@Normal.variance))
        require(sumLL != Double.NEGATIVE_INFINITY) { "${this} : Log-Likelihood was negative $sumLL" }
        require(sumLL != Double.POSITIVE_INFINITY) { "${this} : Log-Likelihood was positive $sumLL" }
        return sumLL
    }

    /** Gets the kurtosis of the distribution
     * @return the kurtosis
     */
    override val kurtosis: Double
        get() = 0.0

    /** Gets the skewness of the distribution
     * @return the skewness
     */
    override val skewness: Double
        get() = 0.0

    override fun complementaryCDF(x: Double): Double {
        return stdNormalComplementaryCDF((x - this@Normal.mean) / standardDeviation())
    }

    override fun firstOrderLossFunction(x: Double): Double {
        return standardDeviation() * stdNormalFirstOrderLossFunction((x - this@Normal.mean) / standardDeviation())
    }

    /** The second order loss function, (1/2)E[max(X-x,0)^2]. */
    override fun secondOrderLossFunction(x: Double): Double {
        return this@Normal.variance * stdNormalSecondOrderLossFunction((x - this@Normal.mean) / standardDeviation())
    }

    /** The third order loss function, (1/6)E[max(X-x,0)^3]. */
    override fun thirdOrderLossFunction(x: Double): Double {
        val s = standardDeviation()
        return s * s * s * stdNormalThirdOrderLossFunction((x - this@Normal.mean) / s)
    }

    /** Sets the parameters for the distribution
     * mean = parameters[0] and variance = parameters[1]
     * @param params an array of doubles representing the parameters for the distribution
     */
    override fun parameters(params: DoubleArray) {
        this@Normal.mean = params[0]
        this@Normal.variance = params[1]
    }

    /** Gets the parameters for the distribution
     *
     * @return Returns an array of the parameters for the distribution
     */
    override fun parameters(): DoubleArray {
        return doubleArrayOf(this@Normal.mean, this@Normal.variance)
    }

    override fun randomVariable(streamNumber: Int, streamProvider: RNStreamProviderIfc): NormalRV {
        return NormalRV(this@Normal.mean, this@Normal.variance, streamNumber, streamProvider)
    }

    override fun toString(): String {
        return "Normal(mean=${this@Normal.mean}, variance=${this@Normal.variance})"
    }

    companion object {
        private val baseNorm = sqrt(2.0 * PI)

        private val ln2pi = ln(2.0 * PI)

        private const val errorFunctionConstant = 0.2316419

        private val coeffs = doubleArrayOf(0.31938153, -0.356563782, 1.781477937, -1.821255978, 1.330274429)

        private val a = doubleArrayOf(
            -3.969683028665376e+01, 2.209460984245205e+02,
            -2.759285104469687e+02, 1.383577518672690e+02,
            -3.066479806614716e+01, 2.506628277459239e+00
        )

        private val b = doubleArrayOf(
            -5.447609879822406e+01, 1.615858368580409e+02,
            -1.556989798598866e+02, 6.680131188771972e+01, -1.328068155288572e+01
        )

        private val c = doubleArrayOf(
            -7.784894002430293e-03, -3.223964580411365e-01,
            -2.400758277161838e+00, -2.549732539343734e+00,
            4.374664141464968e+00, 2.938163982698783e+00
        )

        private val d = doubleArrayOf(
            7.784695709041462e-03, 3.224671290700398e-01,
            2.445134137142996e+00, 3.754408661907416e+00
        )

        /** Computes the cumulative distribution function for a standard
         * normal distribution
         * from Abramovitz  and Stegun, see also Didier H. Besset
         * Object-oriented Implementation of Numerical Methods, Morgan-Kaufmann (2001)
         *
         * @param z the z-ordinate to be evaluated
         * @return the P(Z&lt;=z) for standard normal
         */
        fun stdNormalCDFAbramovitzAndStegun(z: Double): Double {
            if (z == 0.0) {
                return 0.5
            } else if (z > 0) {
                return 1 - stdNormalCDFAbramovitzAndStegun(-z)
            }
            val t = 1 / (1 - errorFunctionConstant * z)
            val phi =
                coeffs[0] + t * (coeffs[1] + t * (coeffs[2] + t * (coeffs[3] + t * coeffs[4])))
            return t * phi * stdNormalPDF(z)
        }

        /** Computes the cumulative distribution function for a standard
         * normal distribution using Taylor approximation.
         *
         * The approximation is accurate to absolute error less than 8 * 10^(-16).
         * *  Reference: Evaluating the Normal Distribution by George Marsaglia.
         * *  http://www.jstatsoft.org/v11/a04/paper
         *
         * @param z the z-ordinate to be evaluated
         * @return the P(Z&lt;=z) for standard normal
         */
        fun stdNormalCDF(z: Double): Double {
            require(!z.isNaN()) { "The supplied z value was Double.NaN in Normal.stdNormalCDF(z)" }
            if (z == Double.NEGATIVE_INFINITY) {
                return 0.0
            }
            if (z == Double.POSITIVE_INFINITY) {
                return 1.0
            }
            if (z < -8.0) return 0.0
            if (z > 8.0) return 1.0
            var sum = 0.0
            var term = z
            var i = 3
            while (sum + term != sum) {
                sum = sum + term
                term = term * z * z / i
                i += 2
            }
            // near |z| = 8 the series' rounding can step just past 0 or 1; a probability stays within them
            return (0.5 + sum * stdNormalPDF(z)).coerceIn(0.0, 1.0)
        }

        /** Computes the pdf function for a standard normal distribution
         * from Abramovitz and Stegun, see also Didier H. Besset
         * Object-oriented Implementation of Numerical Methods, Morgan-Kaufmann (2001)
         *
         * @param z the z-ordinate to be evaluated
         * @return the f(z) for standard normal
         */
        fun stdNormalPDF(z: Double): Double {
            return exp(-0.5 * z * z) / baseNorm
        }

        /** Computes the inverse cumulative distribution function for a standard
         * normal distribution
         * see, W. J. Cody, Rational Chebyshev approximations for the error function
         * Math. Comp. pp 631-638
         * this is without the extra refinement and has relative error of 1.15e-9
         * http://www.math.uio.no/~jacklam/notes/invnorm/
         * @param p the probability to be evaluated, p must be within [0,1]
         * p = 0.0 returns Double.NEGATIVE_INFINTITY
         * p = 1.0 returns Double.POSITIVE_INFINITY
         * @return the "z" value associated with the p
         */
        fun stdNormalInvCDF(p: Double): Double {
            require(!(p < 0.0 || p > 1.0)) { "Supplied probability was $p Probability must be (0,1)" }
            if (p <= 0.0) {
                return Double.NEGATIVE_INFINITY
            }
            if (p >= 1.0) {
                return Double.POSITIVE_INFINITY
            }

            // define the breakpoints
            val plow = 0.02425
            val phigh = 1 - plow
            var r: Double
            var q: Double
            var z: Double
            var x: Double
            var y: Double
            if (p < plow) { // rational approximation for the lower region
                q = sqrt(-2 * ln(p))
                x =
                    ((((c[0] * q + c[1]) * q + c[2]) * q + c[3]) * q + c[4]) * q + c[5]
                y = (((d[0] * q + d[1]) * q + d[2]) * q + d[3]) * q + 1
                z = x / y
                return z
            }
            if (phigh < p) { // rational approximation for upper region
                q = sqrt(-2 * ln(1.0 - p))
                x =
                    ((((c[0] * q + c[1]) * q + c[2]) * q + c[3]) * q + c[4]) * q + c[5]
                y = (((d[0] * q + d[1]) * q + d[2]) * q + d[3]) * q + 1
                z = -x / y
                return z
            }

            // rational approximation for central region
            q = p - 0.5
            r = q * q
            x =
                (((((a[0] * r + a[1]) * r + a[2]) * r + a[3]) * r + a[4]) * r + a[5]) * q
            y = ((((b[0] * r + b[1]) * r + b[2]) * r + b[3]) * r + b[4]) * r + 1
            z = x / y
            return z
        }

        /** Computes the complementary cumulative probability for the standard normal
         * distribution function for given value of z
         * @param z The value to be evaluated
         * @return The probability, 1-P{X&lt;=z}
         */
        fun stdNormalComplementaryCDF(z: Double): Double {
            return 1.0 - stdNormalCDF(z)
        }

        /** Computes the first order loss function for the standard normal
         * distribution function for given value of x, G1(z) = E[max(Z-z,0)]
         * @param z The value to be evaluated
         * @return The loss function value, E[max(Z-z,0)]
         */
        fun stdNormalFirstOrderLossFunction(z: Double): Double {
            return -z * stdNormalComplementaryCDF(z) + stdNormalPDF(z)
        }

        /** Computes the 3rd order loss function for the standard normal
         * distribution function for given value of z, G3(z) = (1/6)E[max(Z-z,0)^3]
         *
         * Expanding (u-z)^3 inside the integral and collecting the partial moments of the
         * standard normal leaves only the density and the complementary distribution
         * function. Note the units: G1 scales by sigma, G2 by sigma^2 and G3 by sigma^3, so
         * a missing power of sigma shows up as an answer of the wrong magnitude.
         * @param z The value to be evaluated
         * @return The loss function value, (1/6)E[max(Z-z,0)^3]
         */
        fun stdNormalThirdOrderLossFunction(z: Double): Double {
            return ((z * z + 2.0) * stdNormalPDF(z) -
                z * (z * z + 3.0) * stdNormalComplementaryCDF(z)) / 6.0
        }

        /** Computes the 2nd order loss function for the standard normal
         * distribution function for given value of z, G2(z) = (1/2)E[max(Z-z,0)^2]
         * @param z The value to be evaluated
         * @return The loss function value, (1/2)E[max(Z-z,0)^2]
         */
        fun stdNormalSecondOrderLossFunction(z: Double): Double {
            return 0.5 * ((z * z + 1.0) * stdNormalComplementaryCDF(z) - z * stdNormalPDF(z))
        }

    }

}