package ksl.animation

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The capture checks: a capture spec's selectors against the names an inventory exposes. */
class CaptureValidationTest {

    private val inventory = AnimationInventory(
        queues = listOf("WaitQ", "Worker:Q"),
        resources = listOf("Worker"),
        movableResources = listOf("Forklift"),
        responses = listOf("SystemTime"),
        counters = listOf("NumDone")
    )

    @Test
    fun `a CaptureSpec naming real elements validates clean`() {
        val spec = CaptureSpec(
            mode = CaptureMode.SELECTED,
            include = listOf(
                ElementSelector(ElementKind.RESOURCE, "Worker"),
                ElementSelector(ElementKind.MOVABLE_RESOURCE, "Forklift")
            ),
            exclude = listOf(ElementSelector(ElementKind.RESPONSE, "SystemTime"))
        )
        assertTrue(spec.validateAgainst(inventory).isValid, spec.validateAgainst(inventory).toString())
    }

    @Test
    fun `a CaptureSpec selector typo or wrong kind is flagged`() {
        val spec = CaptureSpec(
            mode = CaptureMode.SELECTED,
            include = listOf(
                ElementSelector(ElementKind.RESOURCE, "Workr"),        // typo -> Worker
                ElementSelector(ElementKind.QUEUE, "Worker")           // wrong kind (Worker is a resource)
            )
        )
        val report = spec.validateAgainst(inventory)
        assertFalse(report.isValid)
        assertTrue(report.issues.all { it.kind == ValidationIssue.Kind.UNMATCHED_SELECTOR })
        assertTrue(
            report.issues.any { it.name == "Workr" && it.message.contains("Worker") },
            "expected a 'did you mean Worker?' hint: $report"
        )
        assertTrue(report.issues.any { it.name == "Worker" }, "wrong-kind selector is flagged")
    }
}
