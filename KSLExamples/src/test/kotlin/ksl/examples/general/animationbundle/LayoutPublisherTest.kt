package ksl.examples.general.animationbundle

import ksl.app.animation.layout.AnimationLayout
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.layout.ElementAppearance
import ksl.app.animation.layout.LayoutDocument
import ksl.app.animation.layout.LayoutLayer
import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.layout.LayoutView
import ksl.app.animation.layout.MemberKind
import ksl.app.animation.layout.MemberRef
import ksl.app.animation.layout.ViewProjection
import ksl.examples.general.animationbundle.showcase.LayoutPublisher
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals

/** A published layout keeps everything its polished document says: the layout, and its layers, views and appearance. */
class LayoutPublisherTest {

    @Test
    fun aPublishedLayoutKeepsItsPresentation(@TempDir dir: Path) {
        val jar = dir.resolve("bundle.jar")
        ZipOutputStream(Files.newOutputStream(jar)).use { zip ->
            zip.putNextEntry(ZipEntry("META-INF/ksl/bundle.toml"))
            zip.write("bundleId = \"edu.test.bundle\"\n[[models]]\nmodelId = \"Clinic\"\n".toByteArray())
            zip.closeEntry()
        }
        val layout = AnimationLayout(resources = listOf(ResourceLayoutElement("Nurse", LayoutPoint(100.0, 80.0))))
        val presentation = LayoutPresentation(
            layers = listOf(LayoutLayer("Staff", members = listOf(MemberRef(MemberKind.RESOURCE, "Nurse")))),
            views = listOf(LayoutView("Plan"), LayoutView("Isometric", projection = ViewProjection.ISOMETRIC)),
            appearance = listOf(ElementAppearance(MemberKind.RESOURCE, "Nurse", height = 2.0)),
            worldScale = 0.05,
        )
        val polished = Files.createDirectories(dir.resolve("polished"))
        Files.writeString(polished.resolve("Clinic.lay.json"), LayoutDocument(layout, presentation).toJson())

        val result = LayoutPublisher.publish(jar, polished, dir.resolve("out"))
        val shipped = LayoutDocument.read(result.written.single())
        assertEquals(layout.resources, shipped.layout.resources)
        assertEquals(presentation, shipped.presentation, "the layers, views, appearance and world scale ship too")
    }
}
