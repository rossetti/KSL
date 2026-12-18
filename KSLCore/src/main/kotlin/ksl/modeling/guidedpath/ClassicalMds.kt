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

package ksl.modeling.guidedpath

import org.hipparchus.linear.EigenDecompositionSymmetric
import org.hipparchus.linear.MatrixUtils
import kotlin.math.sqrt

/**
 * Classical (Torgerson) multidimensional scaling: two coordinate axes whose pairwise distances best
 * reproduce [dist], a square, symmetric matrix that may contain infinite entries for unknown pairs.
 * Unknown pairs are filled by shortest paths (Floyd–Warshall), and any pair still unreachable takes
 * twice the largest finite distance, so disconnected parts are placed apart rather than failing. The
 * result is centred on the origin in the matrix's own units; orientation is arbitrary.
 *
 * @param dist the distance matrix; modified in place by the completion
 */
internal fun classicalMdsAxes(dist: Array<DoubleArray>): Pair<DoubleArray, DoubleArray> {
    val n = dist.size
    for (k in 0 until n) for (i in 0 until n) for (j in 0 until n) {
        val through = dist[i][k] + dist[k][j]
        if (through < dist[i][j]) dist[i][j] = through
    }
    val maxFinite = dist.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 1.0
    for (i in 0 until n) for (j in 0 until n) if (!dist[i][j].isFinite()) dist[i][j] = maxFinite * 2.0
    // Squared distances for classical MDS.
    val d2 = Array(n) { i -> DoubleArray(n) { j -> dist[i][j] * dist[i][j] } }
    // Double-centering: B = -1/2 · J · D² · J, with J = I - (1/n)·11ᵀ.
    val rowMean = DoubleArray(n) { i -> d2[i].average() }
    val grand = rowMean.average()
    val b = Array(n) { i -> DoubleArray(n) { j -> -0.5 * (d2[i][j] - rowMean[i] - rowMean[j] + grand) } }

    val eig = EigenDecompositionSymmetric(MatrixUtils.createRealMatrix(b))
    val vals = eig.eigenvalues
    val order = vals.indices.sortedByDescending { vals[it] } // largest eigenvalues first
    fun axis(k: Int): DoubleArray {
        val idx = order.getOrNull(k) ?: return DoubleArray(n)
        val scale = sqrt(vals[idx].coerceAtLeast(0.0))
        val v = eig.getEigenvector(idx)
        return DoubleArray(n) { v.getEntry(it) * scale }
    }
    return axis(0) to axis(1)
}
