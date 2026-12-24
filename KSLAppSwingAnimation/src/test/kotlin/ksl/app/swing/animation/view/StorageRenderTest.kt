package ksl.app.swing.animation.view

import ksl.animation.AnimationEvent
import ksl.app.animation.layout.AnimationLayout
import ksl.animation.AnimationTraceHeader
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.ObjectClassDefinition
import ksl.app.animation.layout.StorageLayoutElement
import ksl.app.animation.layout.StorageStyle
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.replay.ReplayModel
import java.awt.image.BufferedImage
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertTrue

/** Verifies that a storage renders its delaying members (offscreen), here as a progress belt. */
class StorageRenderTest {

    @Test
    @DisplayName("progress-belt storage paints its members along the belt")
    fun progressBeltStoragePaintsMembers() {
        val layout = AnimationLayout(
            title = "Storage", width = 200.0, height = 100.0,
            objectClasses = listOf(ObjectClassDefinition("Part", color = "#d62728", size = 12.0)),
            storages = listOf(
                StorageLayoutElement("inspect", LayoutPoint(20.0, 50.0), style = StorageStyle.PROGRESS_BELT, width = 160.0)
            )
        )
        // Three parts delaying in "inspect" over [0, 20], so at t=10 they sit mid-belt.
        val events = (1L..3L).flatMap { id ->
            listOf(
                AnimationEvent.EntityCreated(0.0, id, "Part"),
                AnimationEvent.DelayStarted(0.0, id, duration = 20.0, arrivalTime = 20.0, suspensionName = "inspect")
            )
        }
        val model = ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), events))

        val canvas = SimulationCanvas()
        canvas.setSize(400, 200)
        canvas.replay = model
        canvas.currentTime = 10.0
        val image = BufferedImage(400, 200, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics(); canvas.paint(g); g.dispose()

        // The members are red (#d62728); expect a cluster of red pixels somewhere on the belt.
        val red = 0xd62728
        var redPx = 0
        for (y in 0 until image.height) for (x in 0 until image.width)
            if (image.getRGB(x, y) and 0xffffff == red) redPx++
        assertTrue(redPx > 50, "expected the storage to draw its red Part members, got $redPx red px")
    }

    @Test
    @DisplayName("an empty storage still draws its footprint box")
    fun emptyStorageStillDrawsItsFootprint() {
        val layout = AnimationLayout(
            title = "Storage", width = 200.0, height = 100.0,
            storages = listOf(StorageLayoutElement("inspect", LayoutPoint(20.0, 50.0), width = 160.0, height = 40.0))
        )
        // No events → no members → empty storage, but its footprint box must still render (Ex12).
        val model = ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), emptyList()))
        val canvas = SimulationCanvas().apply { setSize(400, 200); replay = model; currentTime = 0.0 }
        val image = BufferedImage(400, 200, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics(); canvas.paint(g); g.dispose()

        var nonWhite = 0
        for (y in 0 until image.height) for (x in 0 until image.width)
            if (image.getRGB(x, y) and 0xffffff != 0xffffff) nonWhite++
        assertTrue(nonWhite > 1000, "an empty storage should still draw its footprint box, got $nonWhite non-white px")
    }
}
