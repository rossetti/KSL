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

package ksl.layering

import java.io.File

/** A source file of one module, with its path relative to the repository root. */
class SourceFile(val module: String, val path: String, val text: String) {

    /** The file's name, without its folders. */
    val fileName: String get() = path.substringAfterLast('/')
}

/**
 * The kind of a top-level declaration, as its source writes it. A kind that only carries data (a data class, an
 * enum, a sealed type or an annotation) may be named by any layer above the one that declares it.
 */
enum class DeclarationKind(val carriesData: Boolean) {
    DATA_CLASS(true), ENUM_CLASS(true), SEALED_CLASS(true), SEALED_INTERFACE(true), ANNOTATION_CLASS(true),
    VALUE_CLASS(false), CLASS(false), INTERFACE(false), FUN_INTERFACE(false), OBJECT(false), FUNCTION(false),
    PROPERTY(false), TYPE_ALIAS(false)
}

/** A top-level, non-private declaration: its fully qualified name, the module that declares it, and its kind. */
class Declaration(val name: String, val module: String, val kind: DeclarationKind)

/**
 * One reference from a source file to a `ksl` name: an import, a wildcard import, or a qualified name written in
 * code. [written] is the name as the source writes it; [declaration] is the declaration it resolves to, by its
 * longest declared prefix, or null when none is declared. [targetModules] are the modules it reaches: the
 * declaring module, or for a wildcard import or an unresolved name, every module that declares in that package.
 */
class Reference(
    val file: SourceFile,
    val line: Int,
    val written: String,
    val declaration: Declaration?,
    val wildcard: Boolean,
    val targetModules: Set<String>,
) {
    /** The referring module. */
    val module: String get() = file.module

    /** True when this reference names [name] itself or something declared inside it. */
    fun names(name: String): Boolean =
        listOfNotNull(written, declaration?.name).any { it == name || it.startsWith("$name.") }

    override fun toString(): String {
        val star = if (wildcard) ".*" else ""
        val what = declaration?.let { "$written$star, ${it.name} (${it.kind.name.lowercase().replace('_', ' ')})" }
            ?: if (wildcard) "$written.* (wildcard import)" else "$written (unresolved)"
        return "$module  ${file.path}:$line  $what"
    }
}

/**
 * The declarations of a set of source files and the references between them.
 *
 * Each file is first reduced to its code: comments, KDoc and string literals are blanked, keeping line breaks, so a
 * name in documentation or in a message is not a reference and line numbers still match the file. Declarations are
 * read from lines that start in the first column. A reference resolves to its longest prefix that some module
 * declares; when two modules declare that name, the referring module's own declaration wins.
 */
class SourceIndex(val files: List<SourceFile>) {

    /** Every top-level, non-private declaration, by fully qualified name. */
    val declarations: Map<String, List<Declaration>>

    /** The modules that declare something in each package. */
    val packageModules: Map<String, Set<String>>

    /** Every reference, the first in each file to each name. */
    val references: List<Reference>

    init {
        val decls = mutableMapOf<String, MutableList<Declaration>>()
        val packages = mutableMapOf<String, MutableSet<String>>()
        val code = files.associateWith { codeOnly(it.text) }
        for (file in files) {
            val text = code.getValue(file)
            val pkg = PACKAGE.find(text)?.groupValues?.get(1) ?: ""
            packages.getOrPut(pkg) { mutableSetOf() } += file.module
            for (line in text.lineSequence()) {
                if (line.isEmpty() || line[0].isWhitespace()) continue
                val d = declarationOf(line) ?: continue
                val name = if (pkg.isEmpty()) d.first else "$pkg.${d.first}"
                decls.getOrPut(name) { mutableListOf() } += Declaration(name, file.module, d.second)
            }
        }
        declarations = decls
        packageModules = packages
        references = files.flatMap { referencesIn(it, code.getValue(it)) }
    }

    /**
     * The declaration [written] resolves to from [module], by its longest declared prefix, or null. When two modules
     * declare the name, [module]'s own declaration wins; when one module declares it twice (a data class and a
     * factory function of the same name), the declaration that does not carry data wins, so the stricter kind
     * decides.
     */
    fun resolve(written: String, module: String): Declaration? {
        val parts = written.split('.')
        for (i in parts.size downTo 2) {
            val candidates = declarations[parts.subList(0, i).joinToString(".")] ?: continue
            val owner = candidates.firstOrNull { it.module == module }?.module ?: candidates.first().module
            val owned = candidates.filter { it.module == owner }
            return owned.firstOrNull { !it.kind.carriesData } ?: owned.first()
        }
        return null
    }

    /** The longest prefix of [name], [name] itself included, that some module declares in as a package, or null. */
    fun packageOf(name: String): String? {
        var candidate = name
        while (true) {
            if (candidate in packageModules) return candidate
            if ('.' !in candidate) return null
            candidate = candidate.substringBeforeLast('.')
        }
    }

    /** The source files of [module]. */
    fun filesOf(module: String): List<SourceFile> = files.filter { it.module == module }

    private fun referencesIn(file: SourceFile, text: String): List<Reference> {
        val starts = lineStarts(text)
        fun lineAt(offset: Int): Int = starts.binarySearch(offset).let { if (it >= 0) it + 1 else -it - 1 }
        val seen = mutableSetOf<String>()
        val found = mutableListOf<Reference>()
        fun add(written: String, offset: Int, wildcard: Boolean) {
            if (!seen.add(if (wildcard) "$written.*" else written)) return
            // A star import names a package, or the members of a class or object, which resolve like any name.
            val declaration = resolve(written, file.module)
            val targets = declaration?.let { setOf(it.module) }
                ?: packageOf(written)?.let { packageModules.getValue(it) }.orEmpty()
            found += Reference(file, lineAt(offset), written, declaration, wildcard, targets)
        }
        for (m in IMPORT.findAll(text)) {
            val name = m.groupValues[1]
            if (!name.startsWith("ksl.")) continue
            add(name, m.range.first, wildcard = m.groupValues[2].isNotEmpty())
        }
        for (m in QUALIFIED.findAll(text)) {
            val lineStart = text.lastIndexOf('\n', m.range.first) + 1
            if (HEADER_LINE.matches(text.substring(lineStart, m.range.first))) continue
            add(m.groupValues[1], m.range.first, wildcard = false)
        }
        return found
    }

    companion object {
        private val PACKAGE = Regex("""(?m)^package\s+([\w.]+)""")
        private val IMPORT = Regex("""(?m)^import\s+(?:static\s+)?([\w.]+?)(\.\*)?(?:\s+as\s+\w+)?\s*;?\s*$""")
        private val QUALIFIED = Regex("""(?<![\w.])(ksl(?:\.[a-z]\w*)+(?:\.[A-Za-z]\w*)(?:\.[A-Z]\w*)*)""")
        private val HEADER_LINE = Regex("""\s*(package|import)\s.*""")
        private val MODIFIERS = setOf(
            "public", "internal", "private", "protected", "data", "sealed", "enum", "abstract", "open", "inline",
            "value", "annotation", "const", "suspend", "operator", "infix", "expect", "actual", "final", "static",
            "external", "tailrec", "lateinit", "fun",
        )
        private val DECLARATION = Regex(
            """^(?:@[\w.]+(?:\([^)]*\))?\s+)*((?:\w+\s+)*)(class|interface|object|fun|val|var|typealias|enum|record)\s+""" +
                """(?:<[^>]*>\s*)?(?:[\w.<>?, *]+\.)?`?(\w+)`?"""
        )

        /** The simple name and kind declared on [line], or null when it declares nothing visible outside its file. */
        fun declarationOf(line: String): Pair<String, DeclarationKind>? {
            val m = DECLARATION.find(line) ?: return null
            val mods = m.groupValues[1].split(Regex("""\s+""")).filter { it.isNotEmpty() }
            if (mods.any { it !in MODIFIERS } || "private" in mods) return null
            val kind = when (m.groupValues[2]) {
                "class" -> when {
                    "data" in mods -> DeclarationKind.DATA_CLASS
                    "enum" in mods -> DeclarationKind.ENUM_CLASS
                    "sealed" in mods -> DeclarationKind.SEALED_CLASS
                    "annotation" in mods -> DeclarationKind.ANNOTATION_CLASS
                    "value" in mods -> DeclarationKind.VALUE_CLASS
                    else -> DeclarationKind.CLASS
                }
                "interface" -> when {
                    "sealed" in mods -> DeclarationKind.SEALED_INTERFACE
                    "fun" in mods -> DeclarationKind.FUN_INTERFACE
                    else -> DeclarationKind.INTERFACE
                }
                "enum" -> DeclarationKind.ENUM_CLASS
                "object" -> DeclarationKind.OBJECT
                "fun" -> DeclarationKind.FUNCTION
                "val", "var" -> DeclarationKind.PROPERTY
                "typealias" -> DeclarationKind.TYPE_ALIAS
                else -> DeclarationKind.CLASS
            }
            return m.groupValues[3] to kind
        }

        /** The offset at which each line of [text] starts. */
        private fun lineStarts(text: String): IntArray {
            val starts = mutableListOf(0)
            text.forEachIndexed { i, c -> if (c == '\n') starts += i + 1 }
            return starts.toIntArray()
        }

        /**
         * [text] with every comment, KDoc block and string or character literal replaced by spaces, keeping line
         * breaks. Block comments nest, as Kotlin's do; a plain string ends at its line's end at the latest, so an
         * unusual literal cannot hide the rest of the file. A string template is blanked with its string, so a
         * quote inside a template can end the string early: at worst a name later on that line is missed, or a
         * string inside the template is read as code.
         */
        fun codeOnly(text: String): String = scan(text, keepCode = true)

        /**
         * [text] with only its comments and KDoc kept: code and string or character literals are replaced by
         * spaces, keeping line breaks, so line numbers still match the file. Read the same way as [codeOnly].
         */
        fun commentsOnly(text: String): String = scan(text, keepCode = false)

        /** [text] with either its code or its comments kept, and everything else, literals always, blanked. */
        private fun scan(text: String, keepCode: Boolean): String {
            val n = text.length
            val out = StringBuilder(n)
            fun blank(from: Int, to: Int) {
                for (k in from until to) out.append(if (text[k] == '\n') '\n' else ' ')
            }
            fun comment(from: Int, to: Int) {
                if (keepCode) blank(from, to) else out.append(text, from, to)
            }
            var i = 0
            while (i < n) {
                val c = text[i]
                when {
                    text.startsWith("//", i) -> {
                        val j = text.indexOf('\n', i).let { if (it < 0) n else it }
                        comment(i, j); i = j
                    }
                    text.startsWith("/*", i) -> {
                        var depth = 1
                        var j = i + 2
                        while (j < n && depth > 0) {
                            when {
                                text.startsWith("/*", j) -> { depth++; j += 2 }
                                text.startsWith("*/", j) -> { depth--; j += 2 }
                                else -> j++
                            }
                        }
                        j = minOf(j, n); comment(i, j); i = j
                    }
                    text.startsWith("\"\"\"", i) -> {
                        val end = text.indexOf("\"\"\"", i + 3)
                        var j = if (end < 0) n else end + 3
                        while (j < n && text[j] == '"') j++
                        blank(i, j); i = j
                    }
                    c == '"' || c == '\'' -> {
                        var j = i + 1
                        while (j < n && text[j] != c && text[j] != '\n') j += if (text[j] == '\\') 2 else 1
                        j = minOf(j + 1, n); blank(i, j); i = j
                    }
                    else -> { if (keepCode || c == '\n') out.append(c) else out.append(' '); i++ }
                }
            }
            return out.toString()
        }

        /**
         * The main sources (Kotlin and Java) of every module in [directories], a map from module name to its folder
         * relative to [root].
         */
        fun readMainSources(root: File, directories: Map<String, String>): SourceIndex =
            SourceIndex(directories.flatMap { (module, dir) -> sourcesUnder(root, module, "$dir/src/main") })

        /** Every Kotlin and Java file under [relativeDir] of [root], as sources of [module]. */
        fun sourcesUnder(root: File, module: String, relativeDir: String, extensions: Set<String> = setOf("kt", "java")) =
            root.resolve(relativeDir).walkTopDown()
                .filter { it.isFile && it.extension in extensions }
                .sortedBy { it.path }
                .map { SourceFile(module, it.relativeTo(root).invariantSeparatorsPath, it.readText()) }
                .toList()
    }
}
