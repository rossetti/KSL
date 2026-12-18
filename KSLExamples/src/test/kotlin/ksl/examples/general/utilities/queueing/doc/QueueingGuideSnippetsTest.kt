package ksl.examples.general.utilities.queueing.doc

import ksl.examples.general.utilities.queueing.runMM2
import ksl.modeling.nhpp.PiecewiseConstantRateFunction
import ksl.utilities.distributions.Lognormal
import ksl.utilities.queueing.AnalyticComparison
import ksl.utilities.queueing.AnalyticValue
import ksl.utilities.queueing.ErlangFunctions
import ksl.utilities.queueing.LoadScreen
import ksl.utilities.queueing.MMcKQueue
import ksl.utilities.queueing.MMcQueue
import ksl.utilities.queueing.MtGInfinityQueue
import ksl.utilities.queueing.QueueingMeasure
import ksl.utilities.queueing.StationLoad
import ksl.utilities.queueing.StationLoadLevel
import ksl.utilities.queueing.Verdict
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The queueing guide's code and numbers: every Kotlin block of the guide appears in the compiled
 * snippet host, every example the guide names exists with a `main` and a Gradle task, and the
 * values and verdicts the guide quotes are what the code gives.
 */
class QueueingGuideSnippetsTest {

    private companion object {
        const val GUIDE = "docs/guides/ksl-queueing.md"
        const val HOST = "KSLExamples/src/test/kotlin/ksl/examples/general/utilities/queueing/doc/QueueingGuideSnippets.kt"
        const val EXAMPLES = "KSLExamples/src/main/kotlin/ksl/examples/general/utilities/queueing"
        const val BUILD = "KSLExamples/build.gradle.kts"
    }

    /** Gradle starts in the module, IntelliJ at the root. */
    private fun repoFile(relative: String): File =
        listOf(relative, "../$relative").map(::File).firstOrNull { it.exists() }
            ?: fail("cannot locate $relative from ${File(".").absolutePath}")

    private fun kotlinBlocks(markdown: String): List<String> {
        val blocks = mutableListOf<String>()
        var inBlock = false
        val current = StringBuilder()
        for (line in markdown.lines()) {
            when {
                !inBlock && line.trimEnd() == "```kotlin" -> { inBlock = true; current.setLength(0) }
                inBlock && line.trimEnd() == "```" -> { inBlock = false; blocks += current.toString() }
                inBlock -> current.appendLine(line)
            }
        }
        check(!inBlock) { "the guide has an unterminated kotlin fence" }
        return blocks
    }

    private fun significant(text: String): List<String> = text.lines().map { it.trim() }.filter { it.isNotEmpty() }

    private fun contains(haystack: List<String>, needle: List<String>): Boolean =
        (0..(haystack.size - needle.size)).any { start -> needle.indices.all { haystack[start + it] == needle[it] } }

    @Test
    fun everyCodeBlockInTheGuideAppearsInTheCompiledSnippetHost() {
        val host = significant(repoFile(HOST).readText())
        val blocks = kotlinBlocks(repoFile(GUIDE).readText())
        assertTrue(blocks.size >= 10, "only ${blocks.size} code blocks found in the guide")
        val missing = blocks.withIndex().filterNot { (_, b) -> contains(host, significant(b)) }
            .map { (i, b) -> "block ${i + 1}, starting: ${significant(b).firstOrNull()}" }
        assertTrue(missing.isEmpty(), "these snippets of the guide are not in the snippet host: $missing")
    }

    @Test
    fun everyExampleTheGuideNamesExistsWithAMainAndATask() {
        val guide = repoFile(GUIDE).readText()
        val build = repoFile(BUILD).readText()
        val rows = Regex("""\| `(\w+)` \|[^|]*\| `:KSLExamples:(\w+)` \|""").findAll(guide).toList()
        assertEquals(4, rows.size, "expected 4 example rows in the guide")
        for (row in rows) {
            val (name, task) = row.destructured
            val file = File(repoFile(EXAMPLES), "$name.kt")
            assertTrue(file.isFile && file.readText().contains("fun main("), "$name.kt is missing or has no main")
            assertTrue(build.contains("\"$task\" to \"${name}Kt\""), "no Gradle task $task for $name")
        }
    }

    @Test
    fun theCalculatorValuesTheGuideQuotes() {
        val pharmacy = MMcQueue(12.0, 8.0 / 60.0, 2)
        assertEquals(4.444, pharmacy.expectedNumberInSystem, 5e-4)
        assertEquals(0.237, pharmacy.expectedWaitInQueue, 5e-4)
        assertEquals(0.711, pharmacy.probabilityOfWaiting, 5e-4)
        val limited = MMcKQueue(12.0, 8.0 / 60.0, 2, 6)
        assertEquals(0.076, limited.probabilityOfLoss, 5e-4)
        assertEquals(0.91, 12.0 * limited.probabilityOfLoss, 5e-3)
        assertEquals(4, ErlangFunctions.minServers(1.6, 0.2))
        assertEquals(3, ErlangFunctions.squareRootStaffing(1.6, 0.2))
    }

    @Test
    fun theTimeVaryingValuesTheGuideQuotes() {
        val day = PiecewiseConstantRateFunction(doubleArrayOf(2.0, 3.0, 3.0), doubleArrayOf(5.0, 15.0, 8.0))
        val clinic = MtGInfinityQueue(day, Lognormal(1.5, 2.0), lastRate = 0.0)
        assertEquals(20.5, clinic.expectedNumberInSystem(5.0), 0.05)
        assertEquals(14.0, clinic.timeAverageNumberInSystem(1.0, 8.0), 0.05)
        val peak = (0..100).map { it * 0.1 }.maxBy { clinic.expectedNumberInSystem(it) }
        assertEquals(5.0, peak, 1e-9, "the occupancy is highest as the busy period ends")
    }

    @Test
    fun theLoadScreenFindingsTheGuideQuotes() {
        val result = LoadScreen().screen(
            listOf(
                StationLoad("Registration", 1.0 / 6.0, 4.0, 1.0),
                StationLoad("Nurse", 1.0 / 6.0, 8.4, 1.5),
                StationLoad("Doctor", 0.9 / 6.0, 12.5, 2.0),
                StationLoad("Lab", 0.3 / 6.0, 21.0, 1.0)
            )
        )
        val levels = result.stations.associate { it.station.name to it.level }
        assertEquals(StationLoadLevel.AT_OR_ABOVE_CAPACITY, levels["Lab"])
        assertEquals(1.05, result.highestUtilization.utilization, 1e-12)
        assertEquals(StationLoadLevel.HEAVY, levels["Nurse"])
        assertEquals(StationLoadLevel.HEAVY, levels["Doctor"])
        assertEquals(StationLoadLevel.LIGHT, levels["Registration"])
    }

    @Test
    fun theVerificationExampleGivesEachVerdict() {
        val station = MMcQueue(1.0, 1.6, 2)
        val w = AnalyticValue.of(station, QueueingMeasure.TIME_IN_SYSTEM)
        val few = runMM2(1.6, 5, 2_400.0, 400.0)
        assertEquals(Verdict.CANNOT_JUDGE, AnalyticComparison.compare(few.timeInSystem(), w, few.context).verdict)
        val many = runMM2(1.6, 50, 102_000.0, 2_000.0)
        assertEquals(Verdict.AGREES, AnalyticComparison.compare(many.timeInSystem(), w, many.context).verdict)
        val short = runMM2(1.8, 30, 2_000.0, 0.0)
        val heavy = AnalyticValue.of(MMcQueue(1.0, 1.8, 2), QueueingMeasure.TIME_IN_SYSTEM)
        assertEquals(Verdict.TRANSIENT, AnalyticComparison.compare(short.timeInSystem(), heavy, short.context).verdict)
    }
}
