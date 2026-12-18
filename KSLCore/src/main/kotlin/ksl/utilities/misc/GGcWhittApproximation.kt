package ksl.utilities.misc

import ksl.utilities.queueing.ErlangFunctions
import ksl.utilities.queueing.MMcQueue
import ksl.utilities.queueing.WhittGGcQueue

/**
 *  Computes steady state queue performance for a G/G/c queue using
 *  Ward Whitt's G/G/c approximation.
 *
 *  Deprecated: moved to `ksl.utilities.queueing.WhittGGcQueue`, which takes an arrival rate
 *  (1/mtba) where this class takes a mean time between arrivals, and names its measures
 *  `expectedWaitInQueue` (was `waitInQ`), `expectedNumberInQueue` (`numInQ`),
 *  `expectedTimeInSystem` (`systemTime`), `expectedNumberInSystem` (`numInSys`),
 *  `expectedNumberBusy` (`numInService`) and `utilization` (`rho`). This class delegates to it.
 *
 *  @param mtba mean time between arrivals
 *  @param meanST mean service time
 *  @param servers number of servers
 *  @param arrivalSqCv squared coefficient of variation for the arrivals
 *  @param stSqCv squared coefficient of variation for the service process
 */
@Deprecated(
    "Moved to ksl.utilities.queueing.WhittGGcQueue.",
    ReplaceWith(
        "WhittGGcQueue(1.0 / mtba, meanST, servers, arrivalSqCv, stSqCv)",
        "ksl.utilities.queueing.WhittGGcQueue"
    )
)
class GGcWhittApproximation(
    val mtba: Double,
    val meanST: Double,
    val servers: Int = 1,
    val arrivalSqCv: Double = 1.0,
    val stSqCv: Double = 1.0,
) {

    init {
        require(mtba > 0.0) { "The mean time between arrivals must be > 0" }
    }

    private val myQueue = WhittGGcQueue(1.0 / mtba, meanST, servers, arrivalSqCv, stSqCv)

    @Deprecated("Use WhittGGcQueue.utilization.")
    val rho: Double
        get() = myQueue.utilization

    @Deprecated("Use WhittGGcQueue.expectedWaitInQueue.")
    val waitInQ: Double
        get() = myQueue.expectedWaitInQueue

    @Deprecated("Use WhittGGcQueue.expectedNumberInQueue.")
    val numInQ: Double
        get() = myQueue.expectedNumberInQueue

    @Deprecated("Use WhittGGcQueue.expectedNumberInSystem.")
    val numInSys: Double
        get() = myQueue.expectedNumberInSystem

    @Deprecated("Use WhittGGcQueue.expectedTimeInSystem.")
    val systemTime: Double
        get() = myQueue.expectedTimeInSystem

    @Deprecated("Use WhittGGcQueue.expectedNumberBusy.")
    val numInService: Double
        get() = myQueue.expectedNumberBusy

    @Suppress("DEPRECATION")
    override fun toString(): String {
        return StringBuilder().apply {
            appendLine("GGcWhittApproximation")
            appendLine("rho = $rho")
            appendLine("mtba = $mtba")
            appendLine("arrivalSqCv = $arrivalSqCv")
            appendLine("meanST = $meanST")
            appendLine("stSqCv = $stSqCv")
            appendLine("servers = $servers")
            appendLine("waitInQ = $waitInQ")
            appendLine("numInQ = $numInQ")
            appendLine("numInSys = $numInSys")
            appendLine("systemTime = $systemTime")
            appendLine("numInService = $numInService")
        }.toString()
    }

    companion object {

        /**
         *  Computes the steady state expected waiting time in queue for an M/M/c queue.
         *  @param rho the utilization
         *  @param mu the service rate
         *  @param c the number of servers
         */
        @Deprecated(
            "Use MMcQueue(rho * c * mu, 1.0 / mu, c).expectedWaitInQueue.",
            ReplaceWith("MMcQueue(rho * c * mu, 1.0 / mu, c).expectedWaitInQueue", "ksl.utilities.queueing.MMcQueue")
        )
        fun wqMMC(rho: Double, mu: Double, c: Int): Double {
            require((0.0 < rho) && (rho < 1.0)) { "Utilization must be (0,1)" }
            require(mu > 0.0) { "Service rate must be > 0.0" }
            require(c > 0) { "Number of servers must be > 0" }
            return MMcQueue(rho * c * mu, 1.0 / mu, c).expectedWaitInQueue
        }

        /**
         *  Computes the steady state expected number in queue for an M/M/c queue.
         *  @param rho the utilization
         *  @param mu the service rate
         *  @param c the number of servers
         */
        @Deprecated(
            "Use MMcQueue(rho * c * mu, 1.0 / mu, c).expectedNumberInQueue.",
            ReplaceWith("MMcQueue(rho * c * mu, 1.0 / mu, c).expectedNumberInQueue", "ksl.utilities.queueing.MMcQueue")
        )
        fun lqMMC(rho: Double, mu: Double, c: Int): Double {
            require((0.0 < rho) && (rho < 1.0)) { "Utilization must be (0,1)" }
            require(mu > 0.0) { "Service rate must be > 0.0" }
            require(c > 0) { "Number of servers must be > 0" }
            return MMcQueue(rho * c * mu, 1.0 / mu, c).expectedNumberInQueue
        }

        /**
         *  Computes the steady state probability of blocking for the M/M/c/c model. Customers
         *  arriving when all c = numServers are busy will be blocked (lost).
         *  The offered load is the arrival rate divided by the service rate.
         */
        @Deprecated(
            "Use ErlangFunctions.erlangB.",
            ReplaceWith("ErlangFunctions.erlangB(numServers, offeredLoad)", "ksl.utilities.queueing.ErlangFunctions")
        )
        fun erlangB(numServers: Int, offeredLoad: Double): Double = ErlangFunctions.erlangB(numServers, offeredLoad)

        /**
         *  Computes the steady state probability of delay for an arriving customer for
         *  an M/M/c queue with numServers servers and the given offered load, which must be below
         *  the number of servers (the queue has no steady state otherwise).
         */
        @Deprecated(
            "Use ErlangFunctions.erlangC.",
            ReplaceWith("ErlangFunctions.erlangC(numServers, offeredLoad)", "ksl.utilities.queueing.ErlangFunctions")
        )
        fun erlangC(numServers: Int, offeredLoad: Double): Double = ErlangFunctions.erlangC(numServers, offeredLoad)
    }
}
