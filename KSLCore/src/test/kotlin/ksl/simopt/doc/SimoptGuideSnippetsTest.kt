/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2026  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.simopt.doc

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File

/**
 *  The code blocks of the simopt guides' sections on choosing an algorithm, evaluator factories,
 *  concurrent restarts, the recommended answer, and the benchmark's stop, progress, retained results,
 *  dispatcher and checks must each appear in `SimoptGuideSnippets.kt`, which compiles. A host that only
 *  compiles could drift from the guide; this test holds the two together. Indentation and blank lines
 *  are ignored; everything else must match.
 */
class SimoptGuideSnippetsTest {

    private fun repoFile(relative: String): File? =
        listOf(relative, "../$relative").map(::File).firstOrNull { it.isFile }

    /** The ```kotlin blocks of the section whose heading starts with [heading], up to the next heading of its level or above. */
    private fun sectionBlocks(markdown: String, heading: String): List<List<String>> {
        val lines = markdown.lines()
        val start = lines.indexOfFirst { it.startsWith(heading) }
        check(start >= 0) { "the guide has no section '$heading'" }
        val level = heading.takeWhile { it == '#' }.length
        val end = (start + 1 until lines.size).firstOrNull { k ->
            val hashes = lines[k].takeWhile { it == '#' }.length
            hashes in 1..level && lines[k].getOrNull(hashes) == ' '
        } ?: lines.size
        val blocks = mutableListOf<List<String>>()
        var current: MutableList<String>? = null
        for (line in lines.subList(start, end)) {
            when {
                current == null && line.trimEnd() == "```kotlin" -> current = mutableListOf()
                current != null && line.trimEnd() == "```" -> { blocks.add(significant(current)); current = null }
                current != null -> current.add(line)
            }
        }
        check(current == null) { "section '$heading' has an unterminated fence" }
        return blocks
    }

    private fun significant(lines: List<String>): List<String> = lines.map { it.trim() }.filter { it.isNotEmpty() }

    private fun contains(haystack: List<String>, needle: List<String>): Boolean =
        (0..(haystack.size - needle.size)).any { start -> needle.indices.all { haystack[start + it] == needle[it] } }

    private fun check(guide: String, headings: List<String>, expectedBlocks: Int) {
        val markdown = repoFile("docs/guides/$guide")?.readText()
        assertTrue(markdown != null) { "docs/guides/$guide was not found from ${File(".").absolutePath}" }
        val host = significant(repoFile("KSLCore/src/test/kotlin/ksl/simopt/doc/SimoptGuideSnippets.kt")!!.readLines())
        val blocks = headings.flatMap { h -> sectionBlocks(markdown!!, h).map { h to it } }
        assertEquals(expectedBlocks, blocks.size) { "$guide: the checked sections' block count changed: ${blocks.map { it.first }}" }
        val missing = blocks.filter { (_, block) -> !contains(host, block) }.map { (h, block) -> "$h: ${block.first()}" }
        assertTrue(missing.isEmpty()) { "these $guide blocks are not in SimoptGuideSnippets.kt, so nothing compiles them: $missing" }
    }

    @Test
    @DisplayName("The simopt guide's blocks on algorithms, evaluator factories, restarts and the recommended answer compile")
    fun simoptGuideBlocksAreHosted() = check(
        "ksl-simopt.md",
        listOf(
            "### ...choose an algorithm a problem allows",
            "### ...build a solver on an evaluator you already have",
            "### ...restart any algorithm concurrently",
            "### ...read the recommended answer"
        ),
        expectedBlocks = 5
    )

    @Test
    @DisplayName("The benchmark guide's blocks on stopping, progress, retained results, the dispatcher and checks compile")
    fun benchmarkGuideBlocksAreHosted() = check(
        "ksl-simopt-benchmark.md",
        listOf("### 7.2", "### 7.3", "### 7.4", "### 7.5", "### 7.6"),
        expectedBlocks = 6
    )
}
