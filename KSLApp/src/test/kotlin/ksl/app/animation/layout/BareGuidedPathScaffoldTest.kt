package ksl.app.animation.layout

import ksl.app.animation.replay.buildAutoLayout
import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A guide-path network no guide-path space uses gets a layout element keyed by its own name. */
class BareGuidedPathScaffoldTest {

    private class Walkers(parent: ModelElement, name: String = "Walkers") : ProcessModel(parent, name) {
        val net: GuidedPathNetwork = GuidedPathNetwork.builder("Floor")
            .intersection("A", x = 0.0, y = 0.0)
            .intersection("B", x = 30.0, y = 0.0)
            .link("AB", "A", "B", length = 30.0, zoneLength = 10.0)
            .build()

        init {
            spatialModel = net
        }

        private inner class Walker : Entity() {
            val walk: KSLProcess = process {
                currentLocation = net.requireLocation("A")
                moveTo(net.requireLocation("B"), 10.0)
            }
        }

        override fun initialize() {
            activate(Walker().walk)
        }
    }

    @Test
    @DisplayName("The scaffold builds a guide-path element for a bare network, and the layout check matches it")
    fun scaffoldBuildsTheBareNetwork() {
        val m = Model("BareScaffold", autoCSVReports = false)
        Walkers(m)
        val layout = m.scaffoldLayout()
        assertEquals(listOf("Floor"), layout.guidedPaths.map { it.spaceName })
        val report = layout.validateAgainst(m)
        assertTrue(report.isValid, report.toString())
    }

    @Test
    @DisplayName("A layout built from the model places a bare network's intersections on its drawn path")
    fun intersectionsSitOnTheDrawnPath() {
        val m = Model("BareOnPath", autoCSVReports = false)
        Walkers(m)
        val layout = m.buildAutoLayout()
        val style = layout.guidedPaths.single { it.spaceName == "Floor" }
        val placed = layout.locations.associate { it.locationName to it.position }
        for ((name, x, y) in listOf(Triple("A", 0.0, 0.0), Triple("B", 30.0, 0.0))) {
            val p = assertNotNull(placed[name], "$name is a layout location, so a walker resolves to it")
            assertEquals(style.offset.x + style.scale * x, p.x, 1e-9, "$name x")
            assertEquals(style.offset.y + style.scale * y, p.y, 1e-9, "$name y")
        }
    }

    @Test
    @DisplayName("A layout check reports a bare network whose name clashes with another's")
    fun aClashIsReported() {
        val m = Model("BareClash", autoCSVReports = false)
        Walkers(m)
        Walkers(m, "Others")
        val report = AnimationLayout().validateAgainst(m)
        assertTrue(report.issues.any { it.kind == ksl.animation.ValidationIssue.Kind.UNMATCHED_GUIDED_PATH && "Floor" in it.message }, report.toString())
    }
}
