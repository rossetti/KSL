package ksl.utilities.io.plotting

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 *  A plot saves in every format KSL offers, and each file is that format. Raster formats go through lets-plot's
 *  AWT platform module, which needs no display, so this also runs in the headless test task.
 */
class PlotSaveFormatsTest {

    @TempDir
    lateinit var dir: Path

    private fun plot() = ScatterPlot(DoubleArray(20) { it.toDouble() }, DoubleArray(20) { it * 2.0 + 1.0 })

    private fun bytesOf(type: PlotIfc.ExtType): ByteArray {
        val file = plot().saveToFile("plot_${type.name.lowercase()}", dir, extType = type)
        assertTrue(file.isFile && file.length() > 0, "$type was written: $file")
        return file.readBytes()
    }

    private fun startsWith(bytes: ByteArray, vararg prefix: Int): Boolean =
        bytes.size >= prefix.size && prefix.indices.all { (bytes[it].toInt() and 0xFF) == prefix[it] }

    @Test
    @DisplayName("A plot saved as PNG is a PNG file")
    fun png() = assertTrue(startsWith(bytesOf(PlotIfc.ExtType.PNG), 0x89, 0x50, 0x4E, 0x47))

    @Test
    @DisplayName("A plot saved as JPEG is a JPEG file")
    fun jpeg() = assertTrue(startsWith(bytesOf(PlotIfc.ExtType.JPEG), 0xFF, 0xD8, 0xFF))

    @Test
    @DisplayName("A plot saved as TIF is a TIFF file")
    fun tif() {
        val b = bytesOf(PlotIfc.ExtType.TIF)
        assertTrue(startsWith(b, 0x49, 0x49, 0x2A, 0x00) || startsWith(b, 0x4D, 0x4D, 0x00, 0x2A))
    }

    @Test
    @DisplayName("A plot saved as SVG is an SVG document")
    fun svg() = assertTrue(String(bytesOf(PlotIfc.ExtType.SVG)).contains("<svg"))

    @Test
    @DisplayName("A plot saved as HTML loads the lets-plot 4.11.0 script")
    fun html() {
        val text = String(bytesOf(PlotIfc.ExtType.HTML))
        // lets-plot writes the page as an iframe whose srcdoc holds the escaped page and its script tag
        assertTrue(text.contains("<iframe"), "an iframe holding the plot's page")
        assertTrue(text.contains("lets-plot@v4.11.0/"), "the script of the lets-plot version in use")
    }
}
