/*
 * The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2022  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.utilities.io.report.renderer

import ksl.utilities.io.KSL
import java.nio.file.Path

/**
 * Shared configuration passed to every [ksl.utilities.io.report.visitor.ReportVisitor]
 * renderer. Provides output paths, numeric formatting preferences, and rendering limits.
 *
 * Defaults are drawn from the [KSL] global singleton so callers need not specify
 * paths explicitly in the common case.
 *
 * @param outputDir        directory for report files; defaults to [KSL.outDir]
 * @param plotDir          directory for saved plot files; defaults to [KSL.plotDir]
 * @param confidenceLevel  default confidence level for [ksl.utilities.io.report.ast.ReportNode.StatTable]
 *                         nodes that do not specify their own; must be in (0, 1)
 * @param numericPrecision number of decimal places for formatted numeric values in comparison
 *                         tables ([ksl.utilities.io.report.ast.ReportNode.StatTable],
 *                         [ksl.utilities.io.report.ast.ReportNode.WeightedStatTable],
 *                         [ksl.utilities.io.report.ast.ReportNode.DataTable]); also used as
 *                         the significant-figure count for property sheet tables via
 *                         [fmtProperty]; must be in [0, 15]
 * @param maxPlotsPerSection maximum number of plots rendered per section before a
 *                           truncation notice is emitted; prevents very large HTML files
 *                           in models with many responses
 * @param plotMode         how an HTML report writes its plots: [PlotMode.INTERACTIVE] (the default)
 *                         loads the Lets-Plot library from the web, so plots have tooltips but are empty
 *                         boxes without a network connection; [PlotMode.STATIC_SVG] writes each plot as
 *                         an inline SVG image, so the file opens offline but has no tooltips. Other
 *                         renderers ignore it.
 */
data class RenderContext(
    val outputDir: Path = KSL.outDir,
    val plotDir: Path = KSL.plotDir,
    val confidenceLevel: Double = 0.95,
    val numericPrecision: Int = 4,
    val maxPlotsPerSection: Int = 20,
    val plotMode: PlotMode = PlotMode.INTERACTIVE
) {

    /** The context with interactive plots; keeps the five-argument constructor callable from Java. */
    constructor(
        outputDir: Path,
        plotDir: Path,
        confidenceLevel: Double,
        numericPrecision: Int,
        maxPlotsPerSection: Int
    ) : this(outputDir, plotDir, confidenceLevel, numericPrecision, maxPlotsPerSection, PlotMode.INTERACTIVE)

    init {
        require(confidenceLevel > 0.0 && confidenceLevel < 1.0) {
            "confidenceLevel must be in (0, 1), was $confidenceLevel"
        }
        require(numericPrecision in 0..15) {
            "numericPrecision must be in [0, 15], was $numericPrecision"
        }
        require(maxPlotsPerSection > 0) {
            "maxPlotsPerSection must be > 0, was $maxPlotsPerSection"
        }
    }

    /**
     * Formats a [Double] value to a string using [numericPrecision] **decimal places**
     * (`%f` format). Produces fixed-width columns suitable for side-by-side comparison
     * tables where vertical alignment across rows is important.
     * Returns `"—"` for [Double.isNaN] or [Double.isInfinite] values.
     *
     * Use [fmtProperty] instead when formatting values in a single-statistic property
     * sheet where magnitudes can vary widely across rows.
     */
    fun fmt(value: Double): String = when {
        value.isNaN() || value.isInfinite() -> "—"
        else -> "%.${numericPrecision}f".format(value)
    }

    /**
     * Formats a count, such as the number of observations or of missing values, as a whole number
     * when it is one, so that a count of 40 reads `40` rather than `40.0000`. A value with a
     * fractional part falls back to [fmt], and so does `NaN` or an infinite value.
     */
    fun fmtCount(value: Double): String = when {
        value.isNaN() || value.isInfinite() -> fmt(value)
        value == Math.rint(value) && kotlin.math.abs(value) < Long.MAX_VALUE.toDouble() -> value.toLong().toString()
        else -> fmt(value)
    }

    /**
     * Formats a [Double] value to a string using [numericPrecision] **significant figures**
     * (`%g` format). Adapts between fixed and scientific notation based on the magnitude of
     * the value, ensuring that properties spanning many orders of magnitude (e.g. Lag-1
     * covariance, Von Neumann test statistic, kurtosis) are rendered with consistent
     * precision rather than fixed decimal places.
     * Returns `"—"` for [Double.isNaN] or [Double.isInfinite] values.
     *
     * Use [fmt] instead when formatting columns in a multi-row comparison table where
     * fixed decimal alignment is more important than adaptive precision.
     */
    fun fmtProperty(value: Double): String = when {
        value.isNaN() || value.isInfinite() -> "—"
        else -> "%.${numericPrecision}g".format(value)
    }

    /**
     * Formats a [Double] as a percentage string (value × 100) with [numericPrecision]
     * decimal places and a `%` suffix. Returns `"—"` for [Double.isNaN] or
     * [Double.isInfinite] values.
     */
    fun pct(value: Double): String = when {
        value.isNaN() || value.isInfinite() -> "—"
        else -> "%.${numericPrecision}f%%".format(value * 100.0)
    }
}

/** How an HTML report writes its plots; see [RenderContext.plotMode]. */
enum class PlotMode {
    /** Each plot is a script that draws it with the Lets-Plot library, loaded from the web: tooltips, no offline view. */
    INTERACTIVE,

    /** Each plot is an inline SVG image and the page loads no script: it opens offline, without tooltips. */
    STATIC_SVG
}
