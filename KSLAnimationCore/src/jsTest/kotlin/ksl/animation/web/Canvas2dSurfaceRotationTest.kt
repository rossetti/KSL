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

import kotlinx.browser.document
import ksl.app.animation.layout.LayoutShape
import ksl.app.animation.geom.ViewTransform
import ksl.app.animation.scene.DrawCmd
import ksl.app.animation.scene.DrawSpace
import ksl.app.animation.scene.Extent
import ksl.app.animation.style.RgbaColor
import org.w3c.dom.CanvasRenderingContext2D
import org.w3c.dom.HTMLCanvasElement
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A turned glyph or rectangle is drawn turned, about its own middle, clockwise on screen, as on the desktop. */
class Canvas2dSurfaceRotationTest {

    private val black = listOf(0, 0, 0)
    private val white = listOf(255, 255, 255)

    private fun draw(command: DrawCmd): (Int, Int) -> List<Int> {
        val canvas = document.createElement("canvas") as HTMLCanvasElement
        canvas.width = 100
        canvas.height = 100
        val ctx = canvas.getContext("2d") as CanvasRenderingContext2D
        val surface = Canvas2dSurface(ctx, 100.0, 100.0, ImageCache(null))
        surface.clear(RgbaColor.WHITE)
        surface.beginLayer(DrawSpace.SCREEN, ViewTransform(0.0, 0.0, 1.0))
        surface.draw(command)
        surface.endLayer()
        return { x, y ->
            val d = ctx.getImageData(x.toDouble(), y.toDouble(), 1.0, 1.0).data.asDynamic()
            listOf(d[0] as Int, d[1] as Int, d[2] as Int)
        }
    }

    @Test
    fun aTriangleTurnedAQuarterPointsEast() {
        val upright = draw(DrawCmd.Glyph(50.0, 50.0, Extent.px(40.0), LayoutShape.TRIANGLE, RgbaColor.BLACK))
        assertEquals(black, upright(50, 36), "unturned, its point is up the page")
        assertEquals(white, upright(65, 50))
        val turned = draw(DrawCmd.Glyph(50.0, 50.0, Extent.px(40.0), LayoutShape.TRIANGLE, RgbaColor.BLACK, rotation = PI / 2))
        assertEquals(white, turned(50, 36))
        assertEquals(black, turned(65, 50), "turned a quarter clockwise, its point is to the east")
        assertEquals(white, turned(65, 35), "and not to the west, whose base would cover this")
    }

    @Test
    fun aRectangleTurnsAboutItsMiddle() {
        val turned = draw(DrawCmd.Rect(50.0, 50.0, Extent.px(40.0), Extent.px(10.0), fill = RgbaColor.BLACK, centered = true, rotation = PI / 2))
        assertEquals(black, turned(50, 65), "a wide bar stood on end")
        assertEquals(white, turned(65, 50))
        val corner = draw(DrawCmd.Rect(30.0, 45.0, Extent.px(40.0), Extent.px(10.0), fill = RgbaColor.BLACK, rotation = PI / 2))
        assertEquals(black, corner(50, 65), "placed by its corner, it still turns about its middle")
        assertEquals(white, corner(35, 50))
    }

    @Test
    fun aMissingImageFallsBackToATurnedBox() {
        val turned = draw(DrawCmd.Image(30.0, 45.0, Extent.px(40.0), Extent.px(10.0), "absent.png", fallbackFill = RgbaColor.BLACK, rotation = PI / 2))
        assertEquals(black, turned(50, 65))
        assertEquals(white, turned(35, 50))
    }

    @Test
    fun aSkewedImageOrLineLiesAlongTheSkew() {
        // Width along (1, 1), height along (-1, 1): a 30 by 10 box from (40, 20) becomes a slanted strip.
        val floor = ksl.app.animation.scene.Skew(1.0, 1.0, -1.0, 1.0)
        val strip = draw(DrawCmd.Image(40.0, 20.0, Extent.px(30.0), Extent.px(10.0), "absent.png", fallbackFill = RgbaColor.BLACK, skew = floor))
        assertEquals(black, strip(55, 40), "a point along the slant, inside the strip")
        assertEquals(white, strip(68, 22), "a point where the unskewed box would have been")
        val line = draw(DrawCmd.Text(20.0, 20.0, "MMMMMMMMMM", RgbaColor.BLACK, size = Extent.px(14.0), skew = floor))
        var along = 0
        var across = 0
        for (d in 0 until 50) if (line(20 + d, 18 + d) != white || line(21 + d, 18 + d) != white) along++
        // Where the line would run unskewed, along the top of its letters, the skewed one leaves the page blank.
        for (d in 20 until 50) if (line(20 + d, 12) != white) across++
        assertTrue(along > 10, "the text runs down the slant: $along")
        assertEquals(0, across, "and not across the page")
    }
}
