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


package ksl.service.capability.authoring

import ksl.app.document.Decoded
import ksl.app.document.DocumentDecoder
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A bundle authoring request that does not read says why, with the reader's message and the field path. */
class BundleAuthoringDocumentsTest {

    private val request = BundleAuthoringRequest(
        identity = BundleIdentity(bundleId = "demo"),
        models = listOf(ModelAuthoring(builderClass = "demo.Builder")),
    )

    @Test
    @DisplayName("a sound request reads back as written")
    fun soundRequestReads() {
        assertEquals(request, BundleAuthoringDocuments.decode(BundleAuthoringDocuments.encode(request)).valueOrNull())
    }

    @Test
    @DisplayName("a missing identity is reported as a missing field")
    fun missingIdentity() {
        val decoded = BundleAuthoringDocuments.decode("""{"models": []}""")
        assertIs<Decoded.Invalid>(decoded)
        val error = decoded.validation.errors.single()
        assertEquals(DocumentDecoder.MISSING_FIELD, error.code)
        assertTrue("identity" in error.message, error.message)
    }

    @Test
    @DisplayName("an unknown key is reported at the object that holds it")
    fun unknownKey() {
        val decoded = BundleAuthoringDocuments.decode("""{"identity": {"bundleId": "demo", "bundelId": "x"}}""")
        assertIs<Decoded.Invalid>(decoded)
        val error = decoded.validation.errors.single()
        assertEquals(DocumentDecoder.UNKNOWN_KEY, error.code)
        assertEquals("identity", error.path)
        assertTrue("bundelId" in error.message, error.message)
    }
}
