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

package ksl.app.moda

import ksl.app.validation.FieldError
import ksl.app.validation.ValidationResult
import ksl.app.validation.ValidationSeverity
import ksl.utilities.moda.AdditiveMODAModel
import ksl.utilities.moda.AggregationMethod
import ksl.utilities.statistic.Statistic
import java.nio.file.Paths

/**
 *  Checks a document before anything is run.
 *
 *  Everything wrong is reported together rather than stopping at the first problem, because fixing
 *  a study one error per attempt is tedious where the errors are usually independent. Problems that
 *  make a study impossible are separated from ones that merely suggest it does not say what was
 *  meant, so a study with only the latter still runs.
 *
 *  @param registry the value functions available to run with, so a document naming one that is not
 *  there is caught here rather than part way through a run
 *  @param resolver how sources are resolved, so a study whose data cannot be reached is caught
 *  before it starts rather than after some of it has happened
 */
class ModaDocumentValidator(
    private val registry: ValueFunctionRegistry = ValueFunctionRegistry.Default,
    private val resolver: ModaSourceResolver = ModaSourceResolver()
) {

    /**
     *  Every problem with [document], each at the path of the part it concerns (`metrics.<name>`, `source`) with a
     *  code naming the check (`modaValueFunctionUnknown`). Errors stop the study from running; warnings do not.
     */
    fun validate(document: ModaDocument): ValidationResult {
        val issues = mutableListOf<FieldError>()
        checkVersion(document, issues)
        checkShape(document, issues)
        checkMetrics(document, issues)
        checkWeights(document, issues)
        checkMethods(document, issues)
        checkSource(document, issues)
        checkInlineScores(document, issues)
        checkElicitation(document, issues)
        return ValidationResult(
            errors = issues.filter { it.severity == ValidationSeverity.ERROR },
            warnings = issues.filter { it.severity == ValidationSeverity.WARNING },
        )
    }

    /**
     *  Each score the document holds must be a finite number within its metric's declared limits. A score is
     *  built against the declared limits under every rescale policy (fitting only narrows a domain), so a score
     *  outside them would be refused when the study runs; it is reported here, under its metric, instead. Scores
     *  from a file or a provider are known only when the study runs, and are checked then.
     */
    private fun checkInlineScores(document: ModaDocument, issues: MutableList<FieldError>) {
        val inline = document.source as? ModaSourceReference.InlineScores ?: return
        for (metric in document.metrics) {
            if (!metric.hasUsableLimits) continue
            for ((alternative, byMetric) in inline.table.toSortedMap()) {
                val value = byMetric[metric.name] ?: continue
                val element = "metrics.${metric.name}"
                when {
                    !value.isFinite() -> issues.error(
                        element, "modaScoreOutOfRange",
                        "The score of alternative '$alternative' is $value, which is not a finite number."
                    )
                    value < metric.lowerLimit -> issues.error(
                        element, "modaScoreOutOfRange",
                        "The score of alternative '$alternative' is $value, below the metric's lower limit " +
                                "${metric.lowerLimit}. Declare limits that hold every score."
                    )
                    value > metric.upperLimit -> issues.error(
                        element, "modaScoreOutOfRange",
                        "The score of alternative '$alternative' is $value, above the metric's upper limit " +
                                "${metric.upperLimit}. Declare limits that hold every score."
                    )
                }
            }
        }
    }

    /** Whether the document can be run as written. */
    fun isRunnable(document: ModaDocument): Boolean = validate(document).isValid

    private fun MutableList<FieldError>.error(path: String, code: String, message: String) =
        add(FieldError(path, message, ValidationSeverity.ERROR, code))

    private fun MutableList<FieldError>.warn(path: String, code: String, message: String) =
        add(FieldError(path, message, ValidationSeverity.WARNING, code))

    private fun checkVersion(document: ModaDocument, issues: MutableList<FieldError>) {
        if (document.schemaVersion > ModaDocument.SCHEMA_VERSION) {
            issues.error(
                "schemaVersion", "modaSchemaVersion",
                "This document is version ${document.schemaVersion} but this reader understands up " +
                        "to ${ModaDocument.SCHEMA_VERSION}. It was written by a later version and " +
                        "cannot be read faithfully."
            )
        }
        if (document.schemaVersion < 1) {
            issues.error("schemaVersion", "modaSchemaVersion", "A document's version must be at least 1. It was ${document.schemaVersion}.")
        }
    }

    private fun checkShape(document: ModaDocument, issues: MutableList<FieldError>) {
        if (document.name.isBlank()) {
            issues.error("name", "modaNameMissing", "A study must be named, so its results can be told apart from another's.")
        }
        if (document.metrics.isEmpty()) {
            issues.error("metrics", "modaMetricsMissing", "A study must have at least one metric to compare alternatives on.")
        }
        if (document.alternatives.size < 2) {
            issues.error(
                "alternatives", "modaAlternativesTooFew",
                "A study must compare at least two alternatives. It has ${document.alternatives.size}."
            )
        }
        val duplicateAlternatives = document.alternatives.groupBy { it }.filter { it.value.size > 1 }.keys
        if (duplicateAlternatives.isNotEmpty()) {
            issues.error(
                "alternatives", "modaAlternativesRepeated",
                "Alternatives must be named only once. Repeated: ${duplicateAlternatives.sorted().joinToString(", ")}."
            )
        }
        if (document.metrics.isNotEmpty() && document.alternatives.isNotEmpty() &&
            document.metrics.size > document.alternatives.size
        ) {
            issues.warn(
                "metrics", "modaMetricsExceedAlternatives",
                "There are more metrics (${document.metrics.size}) than alternatives " +
                        "(${document.alternatives.size}). That is allowed, but with so few " +
                        "alternatives the metrics have little to separate."
            )
        }
    }

    private fun checkMetrics(document: ModaDocument, issues: MutableList<FieldError>) {
        val duplicates = document.metrics.groupBy { it.name }.filter { it.value.size > 1 }.keys
        if (duplicates.isNotEmpty()) {
            issues.error(
                "metrics", "modaMetricsRepeated",
                "Metric names must be unique within a study, since every report and record refers " +
                        "to them by name. Repeated: ${duplicates.sorted().joinToString(", ")}."
            )
        }
        for (metric in document.metrics) {
            val element = "metrics.${metric.name}"
            if (metric.name.isBlank()) {
                issues.error("metrics", "modaMetricUnnamed", "Every metric must be named.")
            }
            if (!registry.contains(metric.valueFunctionId)) {
                issues.error(
                    element, "modaValueFunctionUnknown",
                    "No value function is registered under '${metric.valueFunctionId}'. " +
                            "Available: ${registry.availableIds.joinToString(", ")}."
                )
            }
            if (metric.directionOrNull() == null) {
                issues.error(
                    element, "modaDirectionUnknown",
                    "'${metric.direction}' is not a direction. It must be one of: " +
                            ksl.utilities.moda.MetricIfc.Direction.entries.joinToString(", ") { it.name } + "."
                )
            }
            if (!metric.hasUsableLimits) {
                issues.error(
                    element, "modaLimitsOrder",
                    "The lower limit (${metric.lowerLimit}) must be below the upper limit " +
                            "(${metric.upperLimit}), and the range between them must be finite."
                )
            }
            if (document.rescalePolicy == RescalePolicy.FIXED && !metric.hasFiniteLimits) {
                issues.error(
                    element, "modaLimitsNotReal",
                    "The ${RescalePolicy.FIXED} policy needs real limits, because the weights are " +
                            "tied to them. This metric leaves a limit unbounded " +
                            "(${metric.lowerLimit} to ${metric.upperLimit})."
                )
            }
            if (metric.upperLimit == Double.MAX_VALUE && document.rescalePolicy != RescalePolicy.FIXED) {
                issues.warn(
                    element, "modaUpperLimitDefault",
                    "This metric has no real upper limit, which is the default rather than a " +
                            "considered choice. Values will be computed against whatever range the " +
                            "scores happen to cover."
                )
            }
        }
    }

    private fun checkWeights(document: ModaDocument, issues: MutableList<FieldError>) {
        if (document.metrics.isEmpty()) return
        var eachValid = true
        for (metric in document.metrics) {
            AdditiveMODAModel.weightProblem(metric.weight)?.let { problem ->
                eachValid = false
                issues.error("metrics.${metric.name}", "modaWeightInvalid", problem)
            }
        }
        // the total is judged only when every weight is usable, so one bad weight is reported once
        if (eachValid && !AdditiveMODAModel.areValidWeights(document.metrics.map { it.weight })) {
            issues.error(
                "metrics", "modaWeightsZero",
                "The weights must add up to something above zero, otherwise no metric counts " +
                        "towards the result."
            )
        }
    }

    private fun checkMethods(document: ModaDocument, issues: MutableList<FieldError>) {
        if (document.rankingMethodOrNull() == null) {
            issues.error(
                "rankingMethod", "modaRankingMethodUnknown",
                "'${document.rankingMethod}' is not a ranking method. It must be one of: " +
                        Statistic.Companion.Ranking.entries.joinToString(", ") { it.name } + "."
            )
        }
        if (document.aggregationMethodOrNull() == null) {
            issues.error(
                "aggregationMethod", "modaAggregationMethodUnknown",
                "'${document.aggregationMethod}' is not an aggregation method. It must be one of: " +
                        AggregationMethod.entries.joinToString(", ") { it.name } + "."
            )
        }
    }

    /**
     * Whether [path] is absolute on macOS, Linux **or** Windows, not only on the machine validating it.
     *
     * The warning exists for a study that has travelled, and the host's own `isAbsolute` cannot see one: a
     * `/data/scores.csv` written on macOS is root-relative to Windows, and a `C:\data\scores.csv` written on
     * Windows is a strangely named relative path to macOS. Either convention's absolute forms are recognised
     * wherever the check runs: a leading slash or backslash, or a drive letter followed by a separator.
     */
    internal fun isAbsoluteOnAnyPlatform(path: String): Boolean {
        val p = path.trim()
        if (p.startsWith("/") || p.startsWith("\\")) return true
        return DRIVE_PATH.containsMatchIn(p) || runCatching { Paths.get(p).isAbsolute }.getOrDefault(false)
    }

    private fun checkSource(document: ModaDocument, issues: MutableList<FieldError>) {
        val problem = resolver.resolutionProblem(document.source)
        if (problem != null) {
            issues.error("source", "modaSourceUnresolved", problem)
        }
        val source = document.source
        if (source is ModaSourceReference.DelimitedFile) {
            if (isAbsoluteOnAnyPlatform(source.path)) {
                issues.warn(
                    "source", "modaSourcePathAbsolute",
                    "The path '${source.path}' is absolute, so this study will only run on a machine " +
                            "with that exact layout. A path relative to the document travels with it."
                )
            }
            val named = document.metrics.map { it.name }.toSet()
            val unmatched = named - source.metricColumns.toSet()
            if (unmatched.isNotEmpty()) {
                issues.error(
                    "source", "modaSourceColumnsMissing",
                    "No column is named for metric(s): ${unmatched.sorted().joinToString(", ")}. " +
                            "The file supplies: ${source.metricColumns.joinToString(", ")}."
                )
            }
        }
        if (source is ModaSourceReference.InlineScores) {
            val missing = document.alternatives.filter { !source.table.containsKey(it) }
            if (missing.isNotEmpty()) {
                issues.error(
                    "source", "modaInlineScoresMissing",
                    "The document holds no scores for: ${missing.sorted().joinToString(", ")}."
                )
            }
        }
    }

    private fun checkElicitation(document: ModaDocument, issues: MutableList<FieldError>) {
        val elicitation = document.elicitation ?: return
        if (document.rescalePolicy != RescalePolicy.FIXED) {
            val detail = if (document.rescalePolicy == RescalePolicy.FROM_SCORES) {
                "This study fits its limits to the scores, so the ranges the weights were given " +
                        "against would change underneath them."
            } else {
                "Elicited weights need limits that are guaranteed not to move and that were real " +
                        "bounds when they were shown."
            }
            issues.error(
                "elicitation", "modaElicitationNeedsFixed",
                "Weights elicited from someone require the ${RescalePolicy.FIXED} policy. $detail"
            )
        }
        val metricNames = document.metrics.map { it.name }.toSet()
        val unknown = elicitation.ratings.keys - metricNames
        if (unknown.isNotEmpty()) {
            issues.error(
                "elicitation", "modaElicitationMetrics",
                "Weights were given for metric(s) the study does not have: ${unknown.sorted().joinToString(", ")}."
            )
        }
        val unrated = metricNames - elicitation.ratings.keys
        if (unrated.isNotEmpty()) {
            issues.error(
                "elicitation", "modaElicitationMetrics",
                "No weight was given for metric(s): ${unrated.sorted().joinToString(", ")}. " +
                        "Every metric must be rated for the weights to be comparable."
            )
        }
        var ratingsValid = true
        for ((metric, rating) in elicitation.ratings.toSortedMap()) {
            AdditiveMODAModel.weightProblem(rating)?.let { problem ->
                ratingsValid = false
                issues.error("elicitation", "modaElicitationRatings", "The rating of metric '$metric' is not usable. $problem")
            }
        }
        if (ratingsValid && !AdditiveMODAModel.areValidWeights(elicitation.ratings.values)) {
            issues.error("elicitation", "modaElicitationRatings", "At least one swing must have been rated above zero.")
        }
        // The ranges someone was shown, against what the document now declares. A document edited
        // after the weights were given is the case this catches, and the numbers look fine.
        val moved = document.metrics.filter { metric ->
            val elicited = elicitation.elicitedAgainst[metric.name] ?: return@filter false
            elicited.lowerLimit != metric.lowerLimit || elicited.upperLimit != metric.upperLimit
        }.map { it.name }
        if (moved.isNotEmpty()) {
            issues.error(
                "elicitation", "modaElicitationRangeMoved",
                "The weights were given against ranges the study no longer declares, for: " +
                        "${moved.sorted().joinToString(", ")}. A swing weight is tied to the range " +
                        "it was given against, so these weights no longer describe the study."
            )
        }
    }
}

/** A Windows drive path: a letter, a colon, then a separator of either kind. */
private val DRIVE_PATH = Regex("""^[A-Za-z]:[\\/]""")
