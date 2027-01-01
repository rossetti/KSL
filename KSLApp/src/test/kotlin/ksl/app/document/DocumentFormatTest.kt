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


package ksl.app.document

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** How the format of a document's text is told from its first significant line. */
class DocumentFormatTest {

    @Test
    @DisplayName("an object opening means JSON")
    fun objectOpeningIsJson() {
        assertEquals(DocumentFormat.JSON, DocumentFormat.sniff("{\"a\": 1}"))
        assertEquals(DocumentFormat.JSON, DocumentFormat.sniff("\n\n   {\n}"))
    }

    @Test
    @DisplayName("an array opening means JSON unless the line is a TOML table header")
    fun arrayOpeningIsJsonUnlessATableHeader() {
        assertEquals(DocumentFormat.JSON, DocumentFormat.sniff("[1, 2, 3]"))
        assertEquals(DocumentFormat.JSON, DocumentFormat.sniff("[\"a\", \"b\"]"))
        assertEquals(DocumentFormat.JSON, DocumentFormat.sniff("[\n  {\"a\": 1}\n]"))
        assertEquals(DocumentFormat.TOML, DocumentFormat.sniff("[outputConfig]\nanalysisName = \"x\""))
        assertEquals(DocumentFormat.TOML, DocumentFormat.sniff("[[scenarios]]\nname = \"s\""))
        assertEquals(DocumentFormat.TOML, DocumentFormat.sniff("[a.b-c] # a comment"))
        assertEquals(DocumentFormat.TOML, DocumentFormat.sniff("[\"quoted key\"]"))
    }

    @Test
    @DisplayName("comments and blank lines are passed over")
    fun commentsAndBlankLinesArePassedOver() {
        assertEquals(DocumentFormat.JSON, DocumentFormat.sniff("# written by hand\n\n{}"))
        assertEquals(DocumentFormat.TOML, DocumentFormat.sniff("# written by hand\nname = \"x\""))
    }

    @Test
    @DisplayName("empty text and key-value text mean TOML")
    fun emptyAndKeyValueTextIsToml() {
        assertEquals(DocumentFormat.TOML, DocumentFormat.sniff(""))
        assertEquals(DocumentFormat.TOML, DocumentFormat.sniff("   \n  "))
        assertEquals(DocumentFormat.TOML, DocumentFormat.sniff("name = \"x\""))
    }
}
