package ksl.examples.general.animationbundle

import ksl.animation.animatableModelElements
import ksl.app.animation.layout.AnimationLayout
import ksl.app.animation.layout.scaffoldLayout
import ksl.app.animation.layout.validateAgainst
import ksl.examples.general.animationbundle.showcase.FeaturedVehicles
import ksl.modeling.spatial.DistancesModel
import ksl.simulation.Model
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The starter scaffold on the shipped examples: what it places for each kind of model, and that the result
 * validates against its model and survives both codecs.
 */
class LayoutScaffoldTest {

    private fun examples(): List<Pair<String, () -> Model>> = listOf(
        "Example01DriveThroughPharmacy" to { Example01DriveThroughPharmacy.buildModel() },
        "Example08ConveyorTandem" to { Example08ConveyorTandem.buildModel() },
        "Example09DistancesTandem" to { Example09DistancesTandem.buildModel() },
        "Example12StemFairStorage" to { Example12StemFairStorage.buildModel() },
        "Example13MovableResources" to { Example13MovableResources.buildModel() },
        "Example18ConveyorTestRepair" to { Example18ConveyorTestRepair.buildModel() },
    ) + FeaturedVehicles.modelIds.map { id -> id to { FeaturedVehicles.build(id) } }

    @Test
    fun `every scaffold validates against its model and survives both codecs`() {
        for ((name, build) in examples()) {
            val m = build()
            val layout = m.scaffoldLayout()
            assertTrue(layout.validateAgainst(m).isValid, "$name: ${layout.validateAgainst(m)}")
            assertEquals(layout, AnimationLayout.fromJson(layout.toJson()), "$name through JSON")
            assertEquals(layout, AnimationLayout.fromToml(layout.toToml()), "$name through TOML")
        }
    }

    @Test
    fun `a distance model's locations are placed for the movers to travel between`() {
        val m = Example13MovableResources.buildModel()
        val layout = m.scaffoldLayout()
        val distances = m.animatableModelElements().firstNotNullOfOrNull { it.spatialModel as? DistancesModel }
            ?: (m.spatialModel as DistancesModel)
        val placed = layout.locations.filter { it.position != null }.map { it.locationName }.toSet()
        assertEquals(distances.locations.map { it.name }.toSet(), placed)
        assertTrue(layout.movableResources.isNotEmpty(), "the movers are declared")
    }

    @Test
    fun `a conveyor's entry and exit locations are laid along a lane`() {
        val layout = Example08ConveyorTandem.buildModel().scaffoldLayout()
        assertTrue(layout.locations.size >= 2, "the belt's anchors are placed: ${layout.locations.map { it.locationName }}")
        assertTrue(layout.locations.all { it.position != null })
    }

    @Test
    fun `a guide path is fitted into the canvas with its transporters styled, not boxed`() {
        for (id in FeaturedVehicles.modelIds) {
            val m = FeaturedVehicles.build(id)
            val layout = m.scaffoldLayout()
            if (layout.guidedPaths.isEmpty()) continue
            val transporters = layout.guidedTransporters.map { it.name }.toSet()
            assertTrue(transporters.isNotEmpty(), "$id: its transporters are styled")
            assertTrue(layout.resources.none { it.resourceName in transporters }, "$id: transporters are not boxes")
            assertTrue(layout.guidedPaths.all { it.scale > 0.0 }, "$id: each guide path has a scale")
        }
    }
}
