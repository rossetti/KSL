package ksl.testutils

import org.junit.jupiter.api.extension.ConditionEvaluationResult
import org.junit.jupiter.api.extension.ExecutionCondition
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import java.awt.GraphicsEnvironment

/**
 * Disables the annotated test class or method when the JVM is headless (no display).
 *
 * Rendering and saving a lets-plot figure needs no display: KSLCore brings no lets-plot
 * display frontend, and raster export goes through lets-plot's AWT platform module, so
 * report and plot tests run headless (the build's `headlessTest` tasks run them that way).
 * What needs a display is showing something on screen: a window, or a page opened in the
 * browser. A test that does that carries this annotation; it is reported as skipped in a
 * headless JVM and runs normally on any machine with a display.
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@ExtendWith(HeadlessCondition::class)
annotation class DisabledIfHeadless

/** Backing [ExecutionCondition] for [DisabledIfHeadless]. */
class HeadlessCondition : ExecutionCondition {
    override fun evaluateExecutionCondition(context: ExtensionContext): ConditionEvaluationResult =
        if (GraphicsEnvironment.isHeadless())
            ConditionEvaluationResult.disabled("Headless JVM - shows something on a display")
        else
            ConditionEvaluationResult.enabled("Display available")
}
