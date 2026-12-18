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

// The capture checks and the deprecated layout checks compile into one class, so that code compiled
// before they were split into two files still finds them where it did.
@file:JvmName("AnimationValidationKt")
@file:JvmMultifileClass

package ksl.animation

/**
 * One problem found by a validation: a name a capture selector or a layout binding uses that the model
 * does not have, or an entity type or process a trace shows that the model does not declare. Because
 * animation keys to the trace by name string, an unmatched name renders or captures nothing with no
 * runtime error; this surfaces those silent mismatches at author time.
 */
data class ValidationIssue(val kind: Kind, val name: String, val message: String) {
    enum class Kind {
        UNMATCHED_QUEUE,
        UNMATCHED_RESOURCE,
        UNMATCHED_MOVABLE_RESOURCE,
        UNMATCHED_RESPONSE,
        UNMATCHED_SELECTOR,
        UNMATCHED_GUIDED_PATH,
        UNMATCHED_GUIDED_TRANSPORTER,
        /** A type/process observed in a produced trace but absent from the manifest (a nudge, not an error). */
        UNDECLARED_ENTITY_TYPE,
        UNDECLARED_PROCESS
    }
}

/** The result of a validation: the issues found, none when the names all match. */
data class ValidationReport(val issues: List<ValidationIssue>) {
    /** True when no unmatched binding was found. */
    val isValid: Boolean get() = issues.isEmpty()

    override fun toString(): String {
        if (issues.isEmpty()) return "Animation layout validation: OK (no unmatched bindings)."
        return buildString {
            appendLine("Animation layout validation: ${issues.size} unmatched binding(s):")
            for (i in issues) appendLine("  - [${i.kind}] ${i.message}")
        }
    }
}

/**
 * Validates this capture spec against [inventory]: every `include`/`exclude` [ElementSelector]
 * must name an element the inventory actually exposes for its [ElementKind]. A selector that names a
 * non-existent element (or names one of the wrong kind) silently captures nothing, so this surfaces the
 * typo at author time with a nearest-name hint drawn from that kind's names.
 */
fun CaptureSpec.validateAgainst(inventory: AnimationInventory): ValidationReport {
    val issues = mutableListOf<ValidationIssue>()

    fun check(selector: ElementSelector, where: String) {
        val known = inventory.namesOf(selector.kind)
        if (selector.name !in known) {
            issues += ValidationIssue(
                ValidationIssue.Kind.UNMATCHED_SELECTOR,
                selector.name,
                "$where ${selector.kind} '${selector.name}' has no match in the model.${didYouMean(selector.name, known)}"
            )
        }
    }

    include.forEach { check(it, "included") }
    exclude.forEach { check(it, "excluded") }

    return ValidationReport(issues)
}

/**
 * Cross-checks a **produced trace** against this manifest, the trace-side check of the inventory. Walks
 * [events], collecting every entity **type** (`EntityCreated.entityType`) and every
 * **process** (`ProcessActivated`, keyed by the composite `"Type.process"` via the `entityId → type` join),
 * and reports each that the manifest does not declare. These are **nudges**, not errors: capture defaults to
 * all, so an undeclared type/process still animates — the warning simply tells the author to declare it
 * (`entityType<T>()` / `@KSLAnimatedEntity`, `@KSLAnimatedProcess`) so it appears in the editor *before* a run.
 *
 * Processes whose entity has no `EntityCreated` (e.g. station-network QObjects) are skipped, since they carry
 * no type to qualify the composite name.
 */
fun AnimationInventory.validateTrace(events: Iterable<AnimationEvent>): ValidationReport {
    val knownTypes = entityTypes.mapTo(HashSet()) { it.typeName }
    val knownProcesses = entityTypes.flatMapTo(HashSet()) { t -> t.processes.map { "${t.typeName}.${it.name}" } }
    val typeOf = HashMap<Long, String>()
    val observedTypes = LinkedHashSet<String>()
    val observedProcesses = LinkedHashSet<String>()
    for (e in events) when (e) {
        is AnimationEvent.EntityCreated -> { typeOf[e.entityId] = e.entityType; observedTypes += e.entityType }
        is AnimationEvent.ProcessActivated -> typeOf[e.entityId]?.let { observedProcesses += "$it.${e.processName}" }
        else -> {}
    }
    val issues = mutableListOf<ValidationIssue>()
    for (t in observedTypes) if (t !in knownTypes) {
        issues += ValidationIssue(
            ValidationIssue.Kind.UNDECLARED_ENTITY_TYPE, t,
            "entity type '$t' appeared in the trace but is not declared; add entityType<$t>() or @KSLAnimatedEntity to surface it in the editor before a run."
        )
    }
    for (p in observedProcesses) if (p !in knownProcesses) {
        val procName = p.substringAfter('.', p)
        issues += ValidationIssue(
            ValidationIssue.Kind.UNDECLARED_PROCESS, p,
            "process '$p' appeared in the trace but is not declared; annotate its property with @KSLAnimatedProcess(name=\"$procName\") to surface it in the editor before a run."
        )
    }
    return ValidationReport(issues)
}

/** A "Did you mean 'X'?" suffix for [target] using nearest [candidates] (mirrors ModelCatalogBuilder). */
internal fun didYouMean(target: String, candidates: Collection<String>): String {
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

internal fun levenshtein(a: String, b: String): Int {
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
