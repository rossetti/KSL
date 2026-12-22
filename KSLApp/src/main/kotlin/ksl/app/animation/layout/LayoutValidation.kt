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

package ksl.app.animation.layout

import ksl.animation.AnimationInventory
import ksl.animation.ValidationIssue
import ksl.animation.ValidationReport
import ksl.animation.animationInventory
import ksl.simulation.Model

/**
 * Validates this layout against [model] through the model's [AnimationInventory], the one list of names
 * that both capture selection and layout binding key off. A guide-path network whose key clashes with
 * another guide path's (see `AnimationInventory.guidedPathKeyConflicts`) is reported too, as a guide path
 * the layout cannot bind.
 */
fun AnimationLayout.validateAgainst(model: Model): ValidationReport {
    val report = validateAgainst(model.animationInventory())
    val clashes = AnimationInventory.guidedPathKeyConflicts(model)
        .map { ValidationIssue(ValidationIssue.Kind.UNMATCHED_GUIDED_PATH, model.name, it) }
    return if (clashes.isEmpty()) report else report.copy(issues = report.issues + clashes)
}

/**
 * Validates this layout against [inventory]: every queue, resource, movable resource, guide path, guided
 * transporter and response binding is checked against the names the model exposes, and an unmatched name is
 * reported with a nearest-name "did you mean?" hint. Response-style bindings (bar, plot, value, summary,
 * histogram) match against the responses and the counters, since both emit response values.
 *
 * Because the layout keys to the trace by name, an unmatched binding draws nothing and raises no error at
 * run time; this finds those mismatches while the layout is being written.
 *
 * **Not checked here:** station markers, space backdrops and object class names. A station marker is a
 * free-form position and label anchor, most of which are not station model elements, so checking it by name
 * would report false mismatches; space names are not structural keys; entity and agent type names are
 * checked against a produced trace instead.
 */
fun AnimationLayout.validateAgainst(inventory: AnimationInventory): ValidationReport {
    val queueNames = inventory.queues.toSet()
    val resourceNames = inventory.resources.toSet()
    val movableNames = inventory.movableResources.toSet()
    val guidedPathNames = inventory.guidedPaths.map { it.spaceName }.toSet()
    val guidedTransporterNames = inventory.guidedTransporters.toSet()
    val responseNames = (inventory.responses + inventory.counters).toSet()
    val issues = mutableListOf<ValidationIssue>()

    fun check(name: String, known: Set<String>, kind: ValidationIssue.Kind, what: String) {
        if (name !in known) {
            issues += ValidationIssue(kind, name, "$what '$name' has no match in the model.${didYouMean(name, known)}")
        }
    }

    queues.forEach { check(it.queueName, queueNames, ValidationIssue.Kind.UNMATCHED_QUEUE, "queue") }
    resources.forEach { check(it.resourceName, resourceNames, ValidationIssue.Kind.UNMATCHED_RESOURCE, "resource") }
    // A guided transporter styled as a movable resource is accepted: it moves, and a layout written before
    // the guided sections existed still validates. Its own section is `guidedTransporters`.
    movableResources.forEach {
        check(it.name, movableNames + guidedTransporterNames, ValidationIssue.Kind.UNMATCHED_MOVABLE_RESOURCE, "movable resource")
    }
    guidedPaths.forEach { check(it.spaceName, guidedPathNames, ValidationIssue.Kind.UNMATCHED_GUIDED_PATH, "guided path") }
    guidedTransporters.forEach {
        check(it.name, guidedTransporterNames, ValidationIssue.Kind.UNMATCHED_GUIDED_TRANSPORTER, "guided transporter")
    }
    bars.forEach { check(it.responseName, responseNames, ValidationIssue.Kind.UNMATCHED_RESPONSE, "bar response") }
    plots.forEach { check(it.responseName, responseNames, ValidationIssue.Kind.UNMATCHED_RESPONSE, "plot response") }
    values.forEach { check(it.responseName, responseNames, ValidationIssue.Kind.UNMATCHED_RESPONSE, "value response") }
    summaries.forEach { check(it.responseName, responseNames, ValidationIssue.Kind.UNMATCHED_RESPONSE, "summary response") }
    histograms.forEach { check(it.responseName, responseNames, ValidationIssue.Kind.UNMATCHED_RESPONSE, "histogram response") }

    return ValidationReport(issues)
}

/** A " Did you mean 'X'?" suffix for [target], from the nearest of [candidates] by edit distance. */
private fun didYouMean(target: String, candidates: Collection<String>): String {
    if (candidates.isEmpty()) return ""
    val threshold = maxOf(2, target.length / 3)
    val ranked = candidates
        .map { it to levenshtein(target, it) }
        .filter { it.second <= threshold }
        .sortedBy { it.second }
        .take(3)
        .map { it.first }
    return if (ranked.isEmpty()) "" else " Did you mean ${ranked.joinToString(", ") { "'$it'" }}?"
}

private fun levenshtein(a: String, b: String): Int {
    val prev = IntArray(b.length + 1) { it }
    val curr = IntArray(b.length + 1)
    for (i in 1..a.length) {
        curr[0] = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            curr[j] = minOf(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
        }
        System.arraycopy(curr, 0, prev, 0, curr.size)
    }
    return prev[b.length]
}
