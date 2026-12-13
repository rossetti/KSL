package ksl.examples.general.animationbundle

import ksl.animation.AnimationLayout
import ksl.app.animation.diagnostics.LayoutDiagnostics
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.io.load
import ksl.examples.general.animationbundle.showcase.ShowcaseCapture
import ksl.examples.general.animationbundle.showcase.shippedModelNames
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertTrue

/**
 * The layout diagnostics against every shipped example, each judged across a fresh run of its model: a shipped
 * layout passes every check, and Tidy on the layout the generator proposes from that run never makes a check
 * that passed fail.
 */
class ShippedLayoutDiagnosticsTest {

    @TempDir
    lateinit var work: Path

    private val layoutRoot: Path = Path.of("../docs/animations/layouts")

    @Test
    @DisplayName("every shipped layout passes the checks, and Tidy never makes an auto-layout worse")
    fun shippedLayoutsPassAndTidyNeverMakesItWorse() {
        val problems = StringBuilder()
        for (name in shippedModelNames(layoutRoot)) {
            val captured = ShowcaseCapture.capture(name, work)
            val shipped = Files.walk(layoutRoot, 2).use { p -> p.filter { it.fileName.toString() == "$name.lay.toml" }.findFirst().get() }

            val findings = LayoutDiagnostics.check(AnimationSource.load(shipped, captured.traceFile))
            findings.forEach { problems.appendLine("$name (shipped): ${it.check.id}: ${it.message}") }

            // The capture wrote the layout the generator proposes from this run, untouched.
            val proposed = AnimationSource.load(captured.layoutFile, captured.traceFile)
            val before = LayoutDiagnostics.check(proposed).map { it.key }.toSet()
            val tidied = LayoutDiagnostics.tidy(proposed)
            val after = LayoutDiagnostics.check(
                AnimationSource(tidied.layout, proposed.header, proposed.events, proposed.assetBase)
            )
            after.filter { it.key !in before }
                .forEach { problems.appendLine("$name (tidied auto-layout): Tidy introduced ${it.check.id}: ${it.message}") }
            tidied.applied.filter { f -> after.any { it.key == f.key } }
                .forEach { problems.appendLine("$name (tidied auto-layout): Tidy's fix did not remove ${it.check.id}: ${it.message}") }
        }
        assertTrue(problems.isEmpty(), problems.toString())
    }
}
