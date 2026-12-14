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

package ksl.animation.web

import ksl.app.animation.layout.ViewProjection
import kotlin.test.Test
import kotlin.test.assertEquals

/** A page's `data-ksl-projection` names the projection to draw, and a value it does not know leaves the view's. */
class AutoMountProjectionTest {

    @Test
    fun theAttributeNamesAProjection() {
        assertEquals(ViewProjection.ISOMETRIC, projectionOf("isometric"))
        assertEquals(ViewProjection.ISOMETRIC, projectionOf(" Isometric "))
        assertEquals(ViewProjection.PLAN, projectionOf("plan"))
        assertEquals(null, projectionOf(null), "no attribute: as the view says")
        assertEquals(null, projectionOf("oblique"), "a value it does not know: as the view says")
    }
}
