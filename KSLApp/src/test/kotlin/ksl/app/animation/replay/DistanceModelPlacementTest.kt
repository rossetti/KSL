package ksl.app.animation.replay

import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.proposeCoordinates
import ksl.app.animation.layout.withDistanceModelPositions
import ksl.animation.AnimationInventory
import ksl.animation.LocationInfo
import ksl.modeling.entity.ProcessModel
import ksl.modeling.spatial.DistancesModel
import ksl.simulation.Model
import ksl.simulation.ModelElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A distance model's named locations have no coordinates, so auto layout places them by classical
 * multidimensional scaling of the distances, in an 800 by 500 box with a margin of 60.
 */
class DistanceModelPlacementTest {

    private class DistModel(parent: ModelElement) : ProcessModel(parent, "dist") {
        val dm = DistancesModel()

        init {
            val a = dm.Location("A")
            val b = dm.Location("B")
            val c = dm.Location("C")
            val d = dm.Location("D")
            dm.addDistance(a, b, 10.0, symmetric = true)
            dm.addDistance(b, c, 20.0, symmetric = true)
            dm.addDistance(a, c, 25.0, symmetric = true)
            dm.addDistance(c, d, 5.0, symmetric = true)
            spatialModel = dm
        }
    }

    @Test
    fun autoLayoutPlacesADistanceModelsLocationsByScaling() {
        val m = Model("DistanceLayout")
        val model = DistModel(m)
        val expected = model.dm.proposeCoordinates()
        val placed = m.buildAutoLayout().locations.associate { it.locationName to it.position }
        for (name in listOf("A", "B", "C", "D")) {
            val p: LayoutPoint? = placed[name]
            assertNotNull(p, "$name is placed: $placed")
            assertEquals(expected.getValue(name), p, "$name sits where scaling puts it")
        }
    }

    private class TwoPlaces(parent: ModelElement, name: String, distance: Double) : ProcessModel(parent, name) {
        val dm = DistancesModel()

        init {
            val a = dm.Location("A")
            val far = dm.Location("Far$name")
            dm.addDistance(a, far, distance, symmetric = true)
            spatialModel = dm
        }
    }

    @Test
    fun aPositionAlreadyKnownIsKeptAndTheFirstDistanceModelToNameALocationPlacesIt() {
        val m = Model("TwoDistanceModels")
        val first = TwoPlaces(m, "first", 10.0)
        TwoPlaces(m, "second", 300.0)
        val inventory = AnimationInventory(
            locationInfos = listOf(LocationInfo("A"), LocationInfo("Farfirst", 1.0, 2.0), LocationInfo("Farsecond"))
        ).withDistanceModelPositions(m)
        val byName = inventory.locationInfos.associateBy { it.name }
        val a = first.dm.proposeCoordinates().getValue("A")
        assertEquals(LocationInfo("A", a.x, a.y), byName["A"], "the first distance model to name A places it")
        assertEquals(LocationInfo("Farfirst", 1.0, 2.0), byName["Farfirst"], "a known position is kept")
        assertNotNull(byName.getValue("Farsecond").x, "the second distance model places its own location")
    }
}
