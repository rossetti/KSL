package ksl.service.capability.layout

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import ksl.app.animation.layout.AnchorRef
import ksl.app.animation.layout.AnimationLayout
import ksl.animation.ElementKind
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.LocationLayoutElement
import ksl.app.animation.layout.MovableResourceLayoutElement
import ksl.app.animation.layout.NetworkStationLayoutElement
import ksl.app.animation.layout.ObjectClassDefinition
import ksl.app.animation.layout.QueueLayoutElement
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.diagnostics.LayoutFix
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

/** Each fix, made through the edit operations a finding carries, gives the layout Tidy would make. */
class LayoutFindingsTest {

    private val layout = AnimationLayout(
        resources = listOf(ResourceLayoutElement("Press", LayoutPoint(300.0, 200.0))),
        queues = listOf(QueueLayoutElement("Press:Q", LayoutPoint(270.0, 200.0))),
        locations = listOf(LocationLayoutElement("Bay", LayoutPoint(300.0, 260.0)), LocationLayoutElement("Dock", LayoutPoint(600.0, 260.0))),
        stations = listOf(NetworkStationLayoutElement("Gate", LayoutPoint(100.0, 100.0))),
        movableResources = listOf(MovableResourceLayoutElement("Worker", color = "#d62728")),
        objectClasses = listOf(ObjectClassDefinition("Part", color = "#d62728", size = 12.0)),
    )

    private val fixes = listOf(
        LayoutFix.Move(ElementKind.QUEUE, "Press:Q", 250.0, 200.0),
        LayoutFix.HideName(ElementKind.LOCATION, "Bay"),
        LayoutFix.Queue("Press:Q", 180.0, 10.0, 7),
        LayoutFix.MoverColor("Worker", "#9467bd"),
        LayoutFix.TransporterColor("Cart", "#17becf"),
        LayoutFix.EntityColor("Part", "#1f77b4"),
        LayoutFix.EntityColor("Unstyled", "#1f77b4"),
        LayoutFix.Route(AnchorRef.location("Bay"), AnchorRef.location("Dock")),
        LayoutFix.Route(AnchorRef.station("Gate"), AnchorRef.location("Dock")),
        LayoutFix.Together(listOf(LayoutFix.Move(ElementKind.RESOURCE, "Press", 300.0, 150.0), LayoutFix.Move(ElementKind.QUEUE, "Press:Q", 270.0, 150.0))),
    )

    @Test
    @DisplayName("every kind of fix, as operations, makes the same change as the fix itself")
    fun operationsMakeTheFix() {
        for (fix in fixes) {
            val operations = LayoutFindings.operations(fix)
            assertEquals(fix.applyTo(layout), LayoutEdits.apply(layout, operations).layout, "$fix as $operations")
        }
    }

    private fun ops(text: String): JsonArray = Json.parseToJsonElement(text).jsonArray

    @Test
    @DisplayName("the new operations refuse what they cannot do")
    fun newOperationsRefuse() {
        assertThrows<LayoutEditException> { LayoutEdits.apply(layout, ops("""[{"op": "mover", "name": "Nobody", "color": "#1f77b4"}]""")) }
        assertThrows<LayoutEditException> { LayoutEdits.apply(layout, ops("""[{"op": "mover", "name": "Worker"}]""")) }
        assertThrows<LayoutEditException> { LayoutEdits.apply(layout, ops("""[{"op": "transporter", "name": "Cart", "color": "red"}]""")) }
        assertThrows<LayoutEditException> { LayoutEdits.apply(layout, ops("""[{"op": "route", "from": "Bay", "to": "Nowhere"}]""")) }
        assertThrows<LayoutEditException> { LayoutEdits.apply(layout, ops("""[{"op": "route", "from": "Bay", "to": "Bay"}]""")) }
    }
}
