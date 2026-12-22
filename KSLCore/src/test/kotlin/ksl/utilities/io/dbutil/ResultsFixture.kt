package ksl.utilities.io.dbutil

import ksl.examples.book.appendixD.GIGcQueue
import ksl.modeling.variable.HistogramResponse
import ksl.modeling.variable.IntegerFrequencyResponse
import ksl.modeling.variable.Response
import ksl.modeling.variable.TimeSeriesResponse
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ExponentialRV
import ksl.utilities.random.rvariable.PoissonRV
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue

/**
 * A model whose results fill every KSL results table: a queue (responses, time-weighted responses and a counter),
 * an observer of a Poisson count (an integer frequency, a histogram) and a time series of the observations.
 */
object ResultsFixture {

    private class Observer(parent: ModelElement) : ModelElement(parent, "Observer") {
        private val counts = PoissonRV(3.0, 7)
        private val response = Response(this, "Observed")
        private val frequency = IntegerFrequencyResponse(this, "ObservedFrequency")
        private val histogram = HistogramResponse(response)
        private val series = TimeSeriesResponse(this, 10.0, 5, setOf(response))
        private val gap = ExponentialRV(1.0, 8)

        override fun initialize() {
            schedule(this::observe, gap)
        }

        private fun observe(event: KSLEvent<Nothing>) {
            val x = counts.value.toInt()
            response.value = x.toDouble()
            frequency.value = x
            schedule(this::observe, gap)
        }
    }

    /** Runs the model, with its results going to [db]. */
    fun run(db: KSLDatabase, name: String = "ResultsFixture", experimentName: String = "fixtureExperiment") {
        val model = Model(name, autoCSVReports = false)
        model.numberOfReplications = 3
        model.lengthOfReplication = 60.0
        model.experimentName = experimentName
        GIGcQueue(model, name = "Queue")
        Observer(model)
        KSLDatabaseObserver(model, db)
        model.simulate()
    }

    /** Asserts that two results databases hold the same results, through every view and frame they offer. */
    fun assertSameResults(expected: KSLDatabase, actual: KSLDatabase) {
        val frames = listOf<Pair<String, (KSLDatabase) -> org.jetbrains.kotlinx.dataframe.AnyFrame>>(
            "within rep response view" to { it.withinRepResponseViewStatistics },
            "within rep counter view" to { it.withinRepCounterViewStatistics },
            "within rep view" to { it.withinRepViewStatistics },
            "across rep stat" to { it.acrossReplicationStatistics },
            "across rep view" to { it.acrossReplicationViewStatistics },
            "within rep stat" to { it.withinReplicationResponseStatistics },
            "within rep counter stat" to { it.withinReplicationCounterStatistics },
            "batch stat" to { it.batchingStatistics },
            "batch stat view" to { it.batchStatViewStatistics },
            "exp stat rep view" to { it.expStatRepViewStatistics },
            "pairwise difference view" to { it.pairWiseDiffViewStatistics },
            "histogram" to { it.histogramResults },
            "frequency" to { it.frequencyResults },
            "time series view" to { it.timeSeriesResponseViewData },
        )
        assertEquals(expected.experimentNames, actual.experimentNames)
        for ((label, frame) in frames) {
            val e = frame(expected)
            val a = frame(actual)
            assertEquals(e.rowsCount(), a.rowsCount(), "$label: row count")
            assertEquals(e.columnNames().map { it.lowercase() }, a.columnNames().map { it.lowercase() }, "$label: columns")
            // views carry no ORDER BY, so rows are compared without regard to their order
            assertEquals(rows(e), rows(a), "$label: rows")
        }
        assertTrue(expected.frequencyResults.rowsCount() > 0, "the fixture writes frequencies")
        assertTrue(expected.histogramResults.rowsCount() > 0, "the fixture writes histograms")
        assertTrue(expected.timeSeriesResponseViewData.rowsCount() > 0, "the fixture writes a time series")
    }

    private fun rows(frame: org.jetbrains.kotlinx.dataframe.AnyFrame): List<String> =
        (0 until frame.rowsCount()).map { r ->
            frame.columns().joinToString("|") { column -> normalize(column[r]).toString() }
        }.sorted()

    private fun normalize(v: Any?): Any? = when (v) {
        is Number -> {
            val d = v.toDouble()
            if (d.isNaN()) "NaN" else Math.round(d * 1e9) / 1e9
        }
        else -> v
    }
}
