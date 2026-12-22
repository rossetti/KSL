package ksl.utilities.io

import kotlinx.serialization.json.Json
import ksl.controls.experiments.ExperimentRunParameters
import ksl.modeling.elements.Schedule
import ksl.modeling.elements.ScheduleItemData
import ksl.modeling.entity.CapacityItemData
import ksl.modeling.entity.CapacitySchedule
import ksl.modeling.entity.CapacityScheduleData
import ksl.modeling.station.config.QueueingNetworkJson
import ksl.modeling.station.config.QueueingNetworkSpec
import ksl.modeling.station.config.RoutingSpec
import ksl.modeling.station.config.SinkSpec
import ksl.modeling.station.config.SourceSpec
import ksl.modeling.station.config.StationSpec
import ksl.modeling.variable.RandomVariable
import ksl.simulation.Model
import ksl.utilities.collections.KSLMaps
import ksl.utilities.random.rvariable.RVType
import ksl.utilities.random.rvariable.metalog.Metalog2PRV
import ksl.utilities.random.rvariable.parameters.RVData
import ksl.utilities.random.rvariable.parameters.RVParameterSetter
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * The JSON writers for run parameters, schedules, capacity schedules, random variable data, a model's random
 * variable parameters, queueing network specifications and string-keyed maps of doubles write values that are not
 * finite, and their readers read them back.
 */
class NonFiniteJsonTest {

    private val lenient = Json { allowSpecialFloatingPointValues = true }

    @Test
    @DisplayName("Run parameters with an infinite replication length are written and read back")
    fun runParametersWithInfiniteLength() {
        val parameters = Model("NonFiniteJson").extractRunParameters()
        assertEquals(Double.POSITIVE_INFINITY, parameters.lengthOfReplication)
        val read = lenient.decodeFromString<ExperimentRunParameters>(parameters.toJson())
        assertEquals(parameters, read)
    }

    @Test
    @DisplayName("A schedule with an infinite length is written and configured back from its JSON")
    fun scheduleWithInfiniteLength() {
        val model = Model("NonFiniteJson")
        val schedule = Schedule(model)
        schedule.addItem(ScheduleItemData("first", 1.0, 2.0))
        assertEquals(Double.POSITIVE_INFINITY, schedule.scheduleData.scheduleLength)
        val json = schedule.settingsToJson()
        val other = Schedule(model, length = 10.0)
        val read = other.configureFromJson(json)
        assertEquals(schedule.scheduleData, read)
        assertEquals(Double.POSITIVE_INFINITY, other.scheduleData.scheduleLength)
    }

    @Test
    @DisplayName("A capacity schedule with an infinite item duration is written and configured back from its JSON")
    fun capacityScheduleWithInfiniteDuration() {
        val model = Model("NonFiniteJson")
        val schedule = CapacitySchedule(model)
        val data = CapacityScheduleData(listOf(CapacityItemData(2, 5.0), CapacityItemData(1, Double.POSITIVE_INFINITY)))
        schedule.capacityScheduleData = data
        val json = schedule.settingsToJson()
        val other = CapacitySchedule(model)
        val read = other.configureFromJson(json)
        assertEquals(data, read)
        assertEquals(data, other.capacityScheduleData)
    }

    @Test
    @DisplayName("Random variable data with an infinite parameter is written and read back")
    fun rvDataWithInfiniteParameter() {
        val data = RVData(RVType.Uniform, mapOf("min" to doubleArrayOf(0.0), "max" to doubleArrayOf(Double.POSITIVE_INFINITY)))
        val read = RVData.fromJson(data.toJson())
        assertEquals(data.rvType, read.rvType)
        assertEquals(data.parameters.keys, read.parameters.keys)
        for ((key, values) in data.parameters) {
            assertArrayEquals(values, read.parameters.getValue(key))
        }
    }

    @Test
    @DisplayName("A map of doubles holding NaN and infinities is written and read back")
    fun stringDoubleMapWithSpecialValues() {
        val map = mapOf("a" to 1.5, "b" to Double.NaN, "c" to Double.POSITIVE_INFINITY, "d" to Double.NEGATIVE_INFINITY)
        val read = KSLMaps.stringDoubleMapFromJson(KSLMaps.stringDoubleMapToJson(map))
        assertEquals(map, read)
    }

    @Test
    @DisplayName("A map of double arrays holding NaN and infinities is written and read back")
    fun stringDoubleArrayMapWithSpecialValues() {
        val map = mapOf("a" to doubleArrayOf(1.5, Double.NaN), "b" to doubleArrayOf(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY))
        val read = lenient.decodeFromString<Map<String, DoubleArray>>(KSLMaps.stringDoubleArrayMapToJson(map))
        assertEquals(map.keys, read.keys)
        for ((key, values) in map) {
            assertArrayEquals(values, read.getValue(key))
        }
    }

    @Test
    @DisplayName("A model's random variable parameters with infinite bounds are written and read back")
    fun parameterSetterWithInfiniteBounds() {
        val model = Model("NonFiniteJson")
        RandomVariable(model, Metalog2PRV(0.0, 1.0), name = "Metalog")
        val json = RVParameterSetter(model).parametersAsJson()
        val read = lenient.decodeFromString<Map<String, Map<String, Double>>>(json)
        assertEquals(Double.NEGATIVE_INFINITY, read.getValue("Metalog").getValue("lowerBound"))
        assertEquals(Double.POSITIVE_INFINITY, read.getValue("Metalog").getValue("upperBound"))
    }

    @Test
    @DisplayName("A queueing network specification with an infinite distribution parameter is written and read back")
    fun queueingNetworkWithInfiniteParameter() {
        val service = RVData(
            RVType.Metalog2P,
            mapOf(
                "a1" to doubleArrayOf(0.0), "a2" to doubleArrayOf(1.0),
                "lowerBound" to doubleArrayOf(0.0), "upperBound" to doubleArrayOf(Double.POSITIVE_INFINITY)
            )
        )
        val arrivals = RVData(RVType.Exponential, mapOf("mean" to doubleArrayOf(6.0)))
        val spec = QueueingNetworkSpec(
            name = "infinite",
            sources = listOf(SourceSpec("Arrivals", arrivals, routing = RoutingSpec.Direct("Station"))),
            stations = listOf(StationSpec("Station", service, routing = RoutingSpec.Direct("Exit"))),
            sinks = listOf(SinkSpec("Exit"))
        )
        val json = QueueingNetworkJson.encode(spec)
        val read = QueueingNetworkJson.decode(json)
        assertEquals(json, QueueingNetworkJson.encode(read))
        assertEquals(Double.POSITIVE_INFINITY, read.stations.single().activityTime!!.parameters.getValue("upperBound").single())
    }
}
