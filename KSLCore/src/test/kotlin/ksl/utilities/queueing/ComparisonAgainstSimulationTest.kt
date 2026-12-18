package ksl.utilities.queueing

import ksl.examples.book.appendixD.GIGcQueue
import ksl.simulation.Model
import ksl.utilities.random.rvariable.ExponentialRV
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The comparison judging seeded runs of an M/M/2 station (the GI/G/c test model with
 * exponential times) against the calculator's values: enough replications (50) with a warm-up agree,
 * a value off by 20% disagrees, few short replications cannot judge, and a run with no warm-up
 * shorter than the transient rule asks is transient.
 */
class ComparisonAgainstSimulationTest {

    private class Run(val model: Model, val queue: GIGcQueue) {
        val context: RunContext
            get() = RunContext(model.lengthOfReplication, model.lengthOfReplicationWarmUp)

        fun w() = SimulationEstimate.of(queue.systemTime.acrossReplicationStatistic)
        fun wq() = SimulationEstimate.of(queue.waitingQ.timeInQ.acrossReplicationStatistic)
        fun l() = SimulationEstimate.of(queue.numInSystem.acrossReplicationStatistic)
    }

    /** An M/M/2 at arrival rate 1 and mean service [meanService], run as given. */
    private fun run(meanService: Double, replications: Int, length: Double, warmUp: Double): Run {
        val model = Model("MM2Check", autoCSVReports = false)
        val queue = GIGcQueue(model, 2, ExponentialRV(1.0, 1), ExponentialRV(meanService, 2), "MM2")
        model.numberOfReplications = replications
        model.lengthOfReplication = length
        model.lengthOfReplicationWarmUp = warmUp
        model.simulate()
        return Run(model, queue)
    }

    private val station = MMcQueue(1.0, 1.6, 2) // rho = 0.8

    @Test
    fun enoughReplicationsWithAWarmUpAgree() {
        val r = run(1.6, 50, 102_000.0, 2_000.0)
        for ((e, m) in listOf(
            r.w() to QueueingMeasure.TIME_IN_SYSTEM,
            r.wq() to QueueingMeasure.WAIT_IN_QUEUE,
            r.l() to QueueingMeasure.NUMBER_IN_SYSTEM
        )) {
            val result = AnalyticComparison.compare(e, AnalyticValue.of(station, m), r.context)
            assertEquals(Verdict.AGREES, result.verdict, result.summary())
        }
        // a value off by 20% disagrees
        val wrong = AnalyticValue.of(station, QueueingMeasure.TIME_IN_SYSTEM).let { it.copy(value = it.value * 1.2) }
        val result = AnalyticComparison.compare(r.w(), wrong, r.context)
        assertEquals(Verdict.DISAGREES, result.verdict, result.summary())
    }

    @Test
    fun fewShortReplicationsCannotJudge() {
        val r = run(1.6, 5, 2_400.0, 400.0)
        val result = AnalyticComparison.compare(r.w(), AnalyticValue.of(station, QueueingMeasure.TIME_IN_SYSTEM), r.context)
        assertEquals(Verdict.CANNOT_JUDGE, result.verdict, result.summary())
    }

    @Test
    fun noWarmUpAndAShortRunAtAHighLoadIsTransient() {
        val heavy = MMcQueue(1.0, 1.8, 2) // rho = 0.9
        val r = run(1.8, 30, 2_000.0, 0.0)
        val result = AnalyticComparison.compare(r.w(), AnalyticValue.of(heavy, QueueingMeasure.TIME_IN_SYSTEM), r.context)
        assertEquals(Verdict.TRANSIENT, result.verdict, result.summary())
    }
}
