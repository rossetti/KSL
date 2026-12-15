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

package ksl.app.animation.scene

import ksl.app.animation.layout.LayoutShape
import ksl.app.animation.geom.ViewTransform
import ksl.app.animation.style.RgbaColor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import kotlin.math.PI

/** A turned glyph, rectangle or image is drawn turned, about its own middle, clockwise on screen. */
class Java2dSurfaceRotationTest {

    private val black = 0xff000000.toInt()
    private val white = 0xffffffff.toInt()

    private fun draw(command: DrawCmd, images: (String) -> BufferedImage? = { null }): BufferedImage {
        val image = BufferedImage(100, 100, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        val surface = Java2dSurface(g, 100.0, 100.0, images)
        surface.clear(RgbaColor.WHITE)
        surface.beginLayer(DrawSpace.SCREEN, ViewTransform(0.0, 0.0, 1.0))
        surface.draw(command)
        surface.endLayer()
        g.dispose()
        return image
    }

    @Test
    fun aTriangleTurnedAQuarterPointsEast() {
        val upright = draw(DrawCmd.Glyph(50.0, 50.0, Extent.px(40.0), LayoutShape.TRIANGLE, RgbaColor.BLACK))
        assertEquals(black, upright.getRGB(50, 36), "unturned, its point is up the page")
        assertEquals(white, upright.getRGB(65, 50))
        val turned = draw(DrawCmd.Glyph(50.0, 50.0, Extent.px(40.0), LayoutShape.TRIANGLE, RgbaColor.BLACK, rotation = PI / 2))
        assertEquals(white, turned.getRGB(50, 36))
        assertEquals(black, turned.getRGB(65, 50), "turned a quarter clockwise, its point is to the east")
        assertEquals(white, turned.getRGB(65, 35), "and not to the west, whose base would cover this")
    }

    @Test
    fun aRectangleTurnsAboutItsMiddle() {
        val turned = draw(DrawCmd.Rect(50.0, 50.0, Extent.px(40.0), Extent.px(10.0), fill = RgbaColor.BLACK, centered = true, rotation = PI / 2))
        assertEquals(black, turned.getRGB(50, 65), "a wide bar stood on end")
        assertEquals(white, turned.getRGB(65, 50))
        val corner = draw(DrawCmd.Rect(30.0, 45.0, Extent.px(40.0), Extent.px(10.0), fill = RgbaColor.BLACK, rotation = PI / 2))
        assertEquals(black, corner.getRGB(50, 65), "placed by its corner, it still turns about its middle")
        assertEquals(white, corner.getRGB(35, 50))
    }

    @Test
    fun anImageTurnsAboutItsMiddle() {
        val bar = BufferedImage(40, 10, BufferedImage.TYPE_INT_ARGB).apply {
            for (x in 0 until 40) for (y in 0 until 10) setRGB(x, y, black)
        }
        val turned = draw(DrawCmd.Image(30.0, 45.0, Extent.px(40.0), Extent.px(10.0), "bar", rotation = PI / 2)) { bar }
        assertEquals(black, turned.getRGB(50, 65))
        assertEquals(white, turned.getRGB(35, 50))
    }

    @Test
    fun aSkewedImageOrLineLiesAlongTheSkew() {
        // Width along (1, 1), height along (-1, 1): a 30 by 10 box from (40, 20) becomes a slanted strip.
        val floor = Skew(1.0, 1.0, -1.0, 1.0)
        val strip = draw(DrawCmd.Image(40.0, 20.0, Extent.px(30.0), Extent.px(10.0), "absent.png", fallbackFill = RgbaColor.BLACK, skew = floor))
        assertEquals(black, strip.getRGB(55, 40), "a point along the slant, inside the strip")
        assertEquals(white, strip.getRGB(68, 22), "a point where the unskewed box would have been")
        val red = BufferedImage(30, 10, BufferedImage.TYPE_INT_ARGB).apply { for (x in 0 until 30) for (y in 0 until 10) setRGB(x, y, 0xffff0000.toInt()) }
        val picture = draw(DrawCmd.Image(40.0, 20.0, Extent.px(30.0), Extent.px(10.0), "red.png", skew = floor), images = { red })
        assertEquals(0xffff0000.toInt(), picture.getRGB(55, 40), "a loaded picture is skewed the same way")
        assertEquals(white, picture.getRGB(68, 22))
        val line = draw(DrawCmd.Text(20.0, 20.0, "MMMMMMMMMM", RgbaColor.BLACK, size = Extent.px(14.0), skew = floor))
        val along = (0 until 50).count { d -> line.getRGB(20 + d, 18 + d) != white || line.getRGB(21 + d, 18 + d) != white }
        val across = (20 until 50).count { d -> line.getRGB(20 + d, 12) != white }
        org.junit.jupiter.api.Assertions.assertTrue(along > 10, "the text runs down the slant: $along")
        assertEquals(0, across, "and not across the page, where the line would run unskewed")
    }
}
