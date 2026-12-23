/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2026  Manuel D. Rossetti, rossetti@uark.edu
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package ksl.examples.general.models.scooters

import ksl.controls.ControlType
import ksl.controls.KSLControl
import ksl.modeling.entity.Allocation
import ksl.modeling.entity.DelayResult
import ksl.modeling.entity.InterruptRule
import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.KSLProcessBuilder
import ksl.modeling.entity.ProcessModel
import ksl.modeling.entity.ResourceFailureBasis
import ksl.modeling.entity.ResourcePoolAllocation
import ksl.modeling.entity.ResourceWithQ
import ksl.modeling.variable.Counter
import ksl.modeling.variable.CounterCIfc
import ksl.modeling.variable.RandomVariable
import ksl.modeling.variable.RandomVariableCIfc
import ksl.modeling.variable.Response
import ksl.modeling.variable.ResponseCIfc
import ksl.modeling.variable.ResponseInterval
import ksl.modeling.variable.TWResponse
import ksl.modeling.variable.TWResponseCIfc
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import ksl.utilities.random.rvariable.DEmpiricalRV
import ksl.utilities.random.rvariable.ExponentialRV
import ksl.utilities.random.rvariable.RVariableIfc
import ksl.utilities.random.rvariable.TriangularRV
import ksl.utilities.statistic.Statistic
import ksl.utilities.statistic.StatisticIfc

/** A triangular distribution's parameters, in minutes. */
data class Triangular(val min: Double, val mode: Double, val max: Double) {
    val mean: Double get() = (min + mode + max) / 3.0
}

/**
 *  The scooter-share program of a university with three hubs: the numbers a [ScooterProgram] is built with unless
 *  it is told otherwise. Each is an initial value; the model's controls and random-variable parameters change them
 *  afterwards.
 */
object SSU {
    val HUBS = listOf("Residence Commons", "Library", "Engineering Quad")

    /** Students per hour arriving at each hub. */
    val ARRIVALS_PER_HOUR = listOf(24.0, 20.0, 20.0)

    /** `DESTINATIONS[i][j]` is the probability that a ride from hub i goes to hub j. */
    val DESTINATIONS = listOf(
        listOf(0.0, 0.50, 0.50),
        listOf(0.60, 0.0, 0.40),
        listOf(0.55, 0.45, 0.0)
    )

    /** The ride time between two hubs, the same in both directions. */
    val RIDE_TIMES = mapOf(
        (0 to 1) to Triangular(4.0, 6.0, 9.0),
        (0 to 2) to Triangular(5.0, 7.0, 11.0),
        (1 to 2) to Triangular(3.0, 4.0, 6.0)
    )

    /** The docks and the morning placement of the reference design. */
    val DOCKS = listOf(20, 20, 20)
    val PLACEMENT = listOf(14, 13, 13)

    /** The operating day in minutes, 7 a.m. to 11 p.m. */
    const val DAY_LENGTH = 960.0

    /** The ride time between hubs [i] and [j] in [rideTimes], in either direction. */
    fun rideTime(rideTimes: Map<Pair<Int, Int>, Triangular>, i: Int, j: Int): Triangular =
        rideTimes[i to j] ?: rideTimes[j to i] ?: error("No ride time for hubs $i and $j")
}

/**
 *  A scooter-share program: scooters docked at hubs, each hub a [DockStation] whose docks are a resource depot.
 *
 *  Students arrive at each hub until the end of the operating day. A student who finds no scooter is a lost ride.
 *  Otherwise the student takes a scooter from the hub's depot, rides to another hub, and returns the scooter to
 *  that hub's depot, riding on to the nearest hub with a free dock if every dock is full. After the day ends no
 *  student arrives, the riders still out finish their rides, and the replication ends when nothing is left to
 *  happen. The time-weighted measures are defined over the operating day only, so they are collected through a
 *  [ResponseInterval] from 0 to the day's length.
 *
 *  Three extensions are switched by controls: students who wait a patience time for a scooter ([studentsWait]),
 *  riders who wait up to [dockWait] minutes for a free dock ([ridersWaitForDocks]), and a rebalancing van that moves
 *  scooters between hubs during a shift ([vanInPlay]). A fourth, scooters that break down on their riding time, is
 *  structure ([scootersCanFail]).
 *
 *  The model is built with the numbers of [SSU], and a different structure, such as a single hub, is a different
 *  set of constructor arguments. Everything an experiment varies is changed afterwards: the docks and placement
 *  through each station's controls, the extensions through this model's controls, and the inputs through their
 *  random variables' parameters.
 *
 *  @param hubNames the hubs, in order
 *  @param rideTimes the ride-time triangles, by pair of hubs; for one hub, the single pair (0, 0)
 *  @param arrivalRatesPerHour the arrival rates' initial values
 *  @param destinationProbs the destination probabilities' initial values
 *  @param docks the docks' initial values, one per hub
 *  @param placement the placements' initial values, one per hub; the fleet in use is their sum
 *  @param maxFleet the most scooters the model can ever hold. The scooters are resources, which must exist before
 *  the model runs, so the fleet is built at this size and the placement decides how many of them are used
 *  @param scootersCanFail whether each scooter declares failures on its riding time; failures must be declared
 *  before the model runs, so this is structure, not a control
 *  @param ridingHoursBetweenFailures the initial mean time between failures, in hours of riding
 *  @param dayLength the operating day in minutes
 *  @param generateArrivals false for scripted tests, which add riders with [scheduleRider]
 *  @param occupancyEvery if set, the number docked at each hub is observed every this many minutes over the day
 */
class ScooterProgram(
    parent: ModelElement,
    val hubNames: List<String> = SSU.HUBS,
    val rideTimes: Map<Pair<Int, Int>, Triangular> = SSU.RIDE_TIMES,
    arrivalRatesPerHour: List<Double> = SSU.ARRIVALS_PER_HOUR,
    destinationProbs: List<List<Double>> = SSU.DESTINATIONS,
    docks: List<Int> = SSU.DOCKS,
    placement: List<Int> = SSU.PLACEMENT,
    val maxFleet: Int = placement.sum(),
    val scootersCanFail: Boolean = false,
    ridingHoursBetweenFailures: Double = 200.0,
    val dayLength: Double = SSU.DAY_LENGTH,
    private val generateArrivals: Boolean = true,
    val occupancyEvery: Double? = null,
    name: String? = "ScooterProgram"
) : ProcessModel(parent, name) {

    private val n = hubNames.size

    init {
        // the stream numbers below give each random variable its own stream for at most five hubs
        require(n in 1..5) { "The model numbers its streams for one to five hubs, not $n." }
        require(arrivalRatesPerHour.size == n && docks.size == n && placement.size == n)
        require(destinationProbs.size == n && destinationProbs.all { it.size == n })
        require(destinationProbs.all { kotlin.math.abs(it.sum() - 1.0) < 1e-9 }) { "Each row of destination probabilities must sum to 1." }
    }

    // Every scooter the model can hold. Which of them start the day, and where, is decided by the stations'
    // placements: the first n_1 start at hub 1, the next n_2 at hub 2, and so on.
    private val scooters: List<Scooter> = List(maxFleet) { k -> Scooter(this, k, "Scooter${k + 1}") }

    // Breakdowns on riding time: a broken scooter stays locked in its dock until the day ends.
    init {
        if (scootersCanFail) {
            for ((k, scooter) in scooters.withIndex()) {
                scooter.failures(
                    timeBetween = ExponentialRV(ridingHoursBetweenFailures * 60.0, streamNum = 100 + k),
                    repairTime = ConstantRV(dayLength),
                    basis = ResourceFailureBasis.BUSY_TIME,
                    rule = InterruptRule.RESUME
                )
            }
        }
    }

    /** The docking stations, one per hub; each owns its docks and its placement. */
    val stations: List<DockStation> = List(n) { i ->
        DockStation(this, i, docks[i], placement[i], dayLength, hubNames[i])
    }

    init {
        // a depot pool's fraction busy divides by its current members, which change as scooters move
        for (s in stations) s.depot.pool.fractionBusyUnits.defaultReportingOption = false
        for (s in stations) s.onPlacementChanged = { placeFleet() }
        placeFleet()
    }

    /** The scooters placed at the hubs each morning, the sum of the placements. */
    var fleetSize: Int = placement.sum()
        private set

    // Exponential time between arrivals at each hub, in minutes. Each generator holds it as its own random
    // variables, "<hub>:Arrivals:Generator:TimeUntilFirstEventRV" and "...:TimeBtwEventsRV", through which an
    // experiment changes the rate.
    private val timeBetweenArrivals: List<RVariableIfc> = List(n) { i ->
        ExponentialRV(60.0 / arrivalRatesPerHour[i], streamNum = 1 + i)
    }

    // The destination of a ride from each hub.
    private val destination: List<RandomVariable> = List(n) { i ->
        val probs = destinationProbs[i]
        val js = probs.indices.filter { probs[it] > 0.0 }
        val rv = if (js.size == 1) {
            ConstantRV(js.first().toDouble())
        } else {
            var cum = 0.0
            val cdf = DoubleArray(js.size) { k -> cum += probs[js[k]]; cum }
            cdf[cdf.lastIndex] = 1.0
            DEmpiricalRV(js.map { it.toDouble() }.toDoubleArray(), cdf, streamNum = 10 + i)
        }
        RandomVariable(this, rv, "${hubNames[i]}:DestinationRV")
    }

    // One ride-time variable per pair of hubs.
    private val myRideTime: Map<Pair<Int, Int>, RandomVariable> = buildMap {
        var stream = 20
        for (i in 0 until n) for (j in i until n) {
            val t = rideTimes[i to j] ?: rideTimes[j to i] ?: continue
            put(i to j, RandomVariable(this@ScooterProgram, TriangularRV(t.min, t.mode, t.max, stream++), "RideTime:$i-$j"))
        }
    }

    /** The ride time's random variable for the pair [i], [j]; a test or an experiment may replace its source. */
    fun rideTimeRV(i: Int, j: Int): RandomVariableCIfc = rideTimeElement(i, j)

    private fun rideTimeElement(i: Int, j: Int): RandomVariable =
        myRideTime[minOf(i, j) to maxOf(i, j)] ?: error("No ride time for hubs $i and $j")

    private fun rideTime(i: Int, j: Int): Triangular = SSU.rideTime(rideTimes, i, j)

    // A student's patience at each hub, exponential with mean 3 minutes, on streams of its own.
    private val myPatience: List<RandomVariable> = List(n) { i ->
        RandomVariable(this, ExponentialRV(3.0, streamNum = 40 + i), "${hubNames[i]}:PatienceRV")
    }

    /** The patience's random variable at hub [i]. */
    fun patienceRV(i: Int): RandomVariableCIfc = myPatience[i]

    // From each hub, the other hubs in order of mean ride time.
    private val nearestFrom: List<List<Int>> = List(n) { j ->
        (0 until n).filter { it != j }.sortedBy { rideTime(j, it).mean }
    }

    // ---- The waiting extensions and their parameters, as controls ----

    /** A student who finds no scooter waits for one for a patience time. */
    @set:KSLControl(controlType = ControlType.BOOLEAN)
    var studentsWait: Boolean = false

    /** A rider who finds every dock full waits up to [dockWait] minutes for one. */
    @set:KSLControl(controlType = ControlType.BOOLEAN)
    var ridersWaitForDocks: Boolean = false

    /** The longest a rider waits for a dock when riders wait for docks, in minutes. */
    @set:KSLControl(controlType = ControlType.DOUBLE, lowerBound = 0.0)
    var dockWait: Double = 2.0

    // Counts.
    private val myArrivals = List(n) { Counter(this, "${hubNames[it]}:Arrivals") }
    private val myLost = List(n) { Counter(this, "${hubNames[it]}:LostRides") }
    private val myRidesReaching = Counter(this, "RidesReachingAHub")
    private val myFullDocks = Counter(this, "FullDocks")
    private val myRedirected = Counter(this, "RidersSentOn")
    private val myBrokenRides = Counter(this, "RidesBrokenDown")
    private val myBrokenRideProportion = Response(this, "BrokenRideProportion")
    private val myFailures = Counter(this, "ScooterFailures")
    private val myScooterMinutes = Response(this, "ScooterMinutesInUse")
    private val myRidesStarted = List(n) { Counter(this, "${hubNames[it]}:RidesStarted") }

    /** Rides started at each hub. */
    val ridesStarted: List<CounterCIfc> get() = myRidesStarted

    /** The observation times, and the number docked at each hub at each time, over the days. */
    val occupancyTimes: List<Double> = occupancyEvery?.let { dt ->
        generateSequence(0.0) { it + dt }.takeWhile { it <= dayLength + 1e-9 }.toList()
    } ?: emptyList()
    val occupancy: List<List<Statistic>> = List(n) { List(occupancyTimes.size) { Statistic() } }

    // The lost-ride and full-dock proportions: an observation of 1 or 0 at each arrival and at each hub reached.
    // The full-dock proportion observes 1 when the rider is sent on from the hub, so a rider who waits and gets a
    // dock observes 0.
    private val myLostProportion = List(n) { Response(this, "${hubNames[it]}:LostRideProportion") }
    private val myLostProportionAll = Response(this, "LostRideProportion")
    private val myFullDockProportion = Response(this, "FullDockProportion")

    // The scooters in use.
    private val myInUse = TWResponse(this, "ScootersInUse")

    // The operating day, over which the time-weighted measures are defined.
    private val day = ResponseInterval(this, dayLength, "Day").apply { startTime = 0.0 }
    private val myInUseDuringDay: Response = day.addResponseToInterval(myInUse)

    // The fleet utilization: the day's average number in use divided by the fleet placed that day.
    private val myFleetUtilization = Response(this, "FleetUtilization")
    private val myDockedDuringDay: List<Response> = stations.map { day.addResponseToInterval(it.depot.numAtDepot) }

    val arrivals: List<CounterCIfc> get() = myArrivals
    val lostRides: List<CounterCIfc> get() = myLost
    val ridesReaching: CounterCIfc get() = myRidesReaching
    val fullDocks: CounterCIfc get() = myFullDocks

    /** Riders sent on from a full hub: without waits every full dock; with them, those whose wait ran out. */
    val ridersSentOn: CounterCIfc get() = myRedirected

    /** Rides cut short by a breakdown, their proportion of rides started, and the failures. */
    val ridesBrokenDown: CounterCIfc get() = myBrokenRides
    val brokenRideProportion: ResponseCIfc get() = myBrokenRideProportion
    val scooterFailures: CounterCIfc get() = myFailures

    /** The scooter-minutes in use over the whole replication: the busy time on which failures count. */
    val scooterMinutesInUse: ResponseCIfc get() = myScooterMinutes
    val lostRideProportion: List<ResponseCIfc> get() = myLostProportion
    val lostRideProportionOverall: ResponseCIfc get() = myLostProportionAll

    /** The proportion of the times a ride reaches a hub that end with the rider sent on. */
    val fullDockProportion: ResponseCIfc get() = myFullDockProportion
    val scootersInUse: TWResponseCIfc get() = myInUse

    /** The time-average number of scooters in use over the operating day, one value per day. */
    val inUseDuringDay: ResponseCIfc get() = myInUseDuringDay

    /** The time-average fraction of the fleet in use over the operating day, one value per day. */
    val fleetUtilization: ResponseCIfc get() = myFleetUtilization

    /** The time-average number docked at each hub over the operating day, one value per day. */
    val dockedDuringDay: List<ResponseCIfc> get() = myDockedDuringDay

    /** When the last replication ended. */
    var lastReplicationEndTime: Double = Double.NaN
        private set

    /**
     *  Set true in tests to check, after every change, that every placed scooter is either docked or held (by a
     *  rider or the van), and that the riders and the van hold no more scooters than are taken from the depots.
     */
    var checkConservation: Boolean = false
    var conservationViolations: Int = 0
        private set

    private val generators = if (generateArrivals) List(n) { i ->
        EntityGenerator(
            { Rider(i) }, timeBetweenArrivals[i], timeBetweenArrivals[i],
            timeOfTheLastEvent = dayLength, name = "${hubNames[i]}:Arrivals:Generator"
        )
    } else emptyList()

    private val scriptedRiders = mutableListOf<Triple<Int, Double, Int>>()

    /**
     *  Places the fleet at the depots for each replication: the first n_1 scooters at hub 1, the next n_2 at hub 2,
     *  and so on, and the rest are not used. Called whenever a placement changes, between runs; a placement total
     *  above [maxFleet] places what fits here and is refused when the run starts.
     */
    private fun placeFleet() {
        for (s in stations) {
            for (r in s.depot.pool.resources.toList()) s.depot.removeResource(r as Scooter)
        }
        var k = 0
        for (s in stations) repeat(s.placement) { if (k < maxFleet) s.depot.addResource(scooters[k++]) }
    }

    override fun beforeExperiment() {
        super.beforeExperiment()
        fleetSize = stations.sumOf { it.placement }
        require(fleetSize <= maxFleet) { "The placements total $fleetSize scooters; the model holds at most $maxFleet." }
        require(stations.sumOf { it.docks } >= fleetSize) { "The docks must hold the whole fleet." }
        van.behaviorActiveAtStart = vanInPlay
    }

    override fun initialize() {
        super.initialize()
        conservationViolations = 0
        inUseArea = 0.0
        inUseChanged = 0.0
        scootersInVan = 0
        vanHub = 0
        urgentPending.fill(false)
        jobLog.clear()
        if (vanInPlay && makeRoutineJobs) {
            var t = shiftStart
            while (t < shiftEnd) {
                schedule(this::routineJob, t)
                t += routineEvery
            }
        }
        for ((at, job) in scriptedJobs) activate(CrewJob(job.first, job.second, job.third, job.fourth).work, at)
        schedule(this::endOfDay, dayLength)
        for ((k, t) in occupancyTimes.withIndex()) schedule(this::observeOccupancy, t, message = k)
        for ((origin, at, to) in scriptedRiders) activate(Rider(origin, fixedDestination = to).trip, at)
    }

    private fun observeOccupancy(event: KSLEvent<Int>) {
        val k = event.message!!
        for (i in 0 until n) occupancy[i][k].collect(stations[i].count.toDouble())
    }

    private fun endOfDay(event: KSLEvent<Nothing>) {
        for (s in stations) s.recordDayExtremes()
    }

    override fun replicationEnded() {
        super.replicationEnded()
        lastReplicationEndTime = time
        inUseArea += myInUse.value * (time - inUseChanged)
        myScooterMinutes.value = inUseArea
        if (fleetSize > 0) myFleetUtilization.value = myInUseDuringDay.value / fleetSize
    }

    /** For scripted tests: a rider who arrives at hub [origin] at [time] and rides to [to]. */
    fun scheduleRider(origin: Int, time: Double, to: Int) {
        scriptedRiders.add(Triple(origin, time, to))
    }

    private fun conserve() {
        if (!checkConservation) return
        val docked = stations.sumOf { it.count }
        val taken = stations.sumOf { it.depot.pool.numBusy }
        if (docked + taken != fleetSize) conservationViolations++
        if (myInUse.value.toInt() + scootersInVan > taken) conservationViolations++
    }

    // The area under the number in use over the whole replication, for the busy time of the failure check.
    private var inUseArea = 0.0
    private var inUseChanged = 0.0

    private fun changeInUse(by: Int) {
        inUseArea += myInUse.value * (time - inUseChanged)
        inUseChanged = time
        myInUse.value = myInUse.value + by
    }

    private fun countLostRide(origin: Int) {
        myLost[origin].increment()
        myLostProportion[origin].value = 1.0
        myLostProportionAll.value = 1.0
    }

    private inner class Rider(val origin: Int, val fixedDestination: Int? = null) : Entity() {
        val trip: KSLProcess = process(isDefaultProcess = true) {
            val here = stations[origin]
            myArrivals[origin].increment()
            val a: ResourcePoolAllocation
            if (!studentsWait) {
                // a take that waits for no time: a student who finds no scooter, even one taken by another student
                // arriving in the same instant, walks
                val result = takeOrTimeout(here.depot, 0.0)
                if (result.timedOut) {
                    countLostRide(origin)
                    return@process
                }
                a = result.value
            } else {
                // the student waits for a scooter, but only for a patience time
                val result = takeOrTimeout(here.depot, myPatience[origin].value)
                if (result.timedOut) {
                    countLostRide(origin)
                    return@process
                }
                a = result.value
            }
            myLostProportion[origin].value = 0.0
            myLostProportionAll.value = 0.0
            myRidesStarted[origin].increment()
            changeInUse(+1)
            conserve()
            var i = origin
            var j = fixedDestination ?: destination[origin].value.toInt()
            if (!ride(a, i, j)) return@process
            while (true) {
                myRidesReaching.increment()
                val there = stations[j]
                if (there.hasFreeDock()) {
                    myFullDockProportion.value = 0.0
                    val s = a.scooter
                    returnTo(a, there.depot)
                    docked(s)
                    break
                }
                myFullDocks.increment()
                if (ridersWaitForDocks) {
                    // the rider waits for a dock, first come, first served, for at most dockWait minutes
                    val s = a.scooter
                    if (!returnToOrTimeout(a, there.depot, dockWait).timedOut) {
                        myFullDockProportion.value = 0.0
                        docked(s)
                        break
                    }
                }
                // every dock is full, so ride on to the nearest hub with a free dock
                myFullDockProportion.value = 1.0
                myRedirected.increment()
                val k = nearestFrom[j].first { stations[it].hasFreeDock() }
                i = j
                j = k
                if (!ride(a, i, j)) return@process
            }
        }

        /** A ride ended with the scooter docked, counting a failure that came while the rider waited. */
        private fun docked(s: Scooter) {
            if (s.isFailed) myFailures.increment()
            if (scootersCanFail) myBrokenRideProportion.value = 0.0
            changeInUse(-1)
            conserve()
        }

        /**
         *  Rides from [i] to [j]. Returns true if the ride ends at [j]. With breakdowns the ride can end early: the
         *  rider walks, and the broken scooter is locked in a free dock at the nearer end of the ride, or the
         *  nearest hub with a free dock.
         */
        private suspend fun KSLProcessBuilder.ride(a: ResourcePoolAllocation, i: Int, j: Int): Boolean {
            if (!scootersCanFail) {
                delay(rideTimeElement(i, j))
                return true
            }
            val result = delayOrInterrupt(rideTimeElement(i, j), uses = a.allocations)
            if (result is DelayResult.Completed) return true
            result as DelayResult.Interrupted
            myFailures.increment()
            myBrokenRides.increment()
            myBrokenRideProportion.value = 1.0
            val nearer = if (result.timeDone < result.duration / 2.0) i else j
            val h = if (stations[nearer].hasFreeDock()) nearer else nearestFrom[nearer].first { stations[it].hasFreeDock() }
            returnTo(a, stations[h].depot)
            changeInUse(-1)
            conserve()
            return false
        }
    }

    // ---- A rebalancing van, with its settings as controls ----

    /** Whether the van works the hubs. */
    @set:KSLControl(controlType = ControlType.BOOLEAN)
    var vanInPlay: Boolean = false

    /** The van's shift, in minutes after 7 a.m.; 10 a.m. to 6 p.m. is 180 to 660. */
    @set:KSLControl(controlType = ControlType.DOUBLE, lowerBound = 0.0)
    var shiftStart: Double = 180.0

    @set:KSLControl(controlType = ControlType.DOUBLE, lowerBound = 0.0)
    var shiftEnd: Double = 660.0

    /** An urgent job is made when a hub falls to this many scooters or fewer. */
    @set:KSLControl(controlType = ControlType.INTEGER, lowerBound = 0.0)
    var urgentLevel: Int = 2

    /** A routine job evens out the fullest and emptiest hubs every this many minutes of the shift. */
    @set:KSLControl(controlType = ControlType.DOUBLE, lowerBound = 1.0)
    var routineEvery: Double = 60.0

    /** The most scooters the van carries on one job. */
    @set:KSLControl(controlType = ControlType.INTEGER, lowerBound = 1.0)
    var maxLoad: Int = 5

    /** Whether the crew makes urgent jobs, and routine jobs; a scripted test turns both off. */
    @set:KSLControl(controlType = ControlType.BOOLEAN)
    var makeUrgentJobs: Boolean = true

    @set:KSLControl(controlType = ControlType.BOOLEAN)
    var makeRoutineJobs: Boolean = true

    private val van: ResourceWithQ = ResourceWithQ(this, "Van").apply {
        interruptRule = InterruptRule.RESUME
        behavior {
            goOffShift()
            delay(shiftStart)
            if (shiftEnd > shiftStart) {
                goOnShift()
                delay(shiftEnd - shiftStart)
                goOffShift()
            }
        }
    }

    /** The scooters in the van now. */
    var scootersInVan: Int = 0
        private set

    private var vanHub = 0
    private val urgentPending = BooleanArray(n)

    /** One line per finished crew job: (urgent, start, end), for scripted tests. */
    val jobLog = mutableListOf<Triple<Boolean, Double, Double>>()

    private val myUrgentJobs = Counter(this, "UrgentJobs")
    private val myRoutineJobs = Counter(this, "RoutineJobs")
    private val myPreemptions = Counter(this, "Preemptions")
    private val myScootersMoved = Counter(this, "ScootersMovedByVan")
    val urgentJobs: CounterCIfc get() = myUrgentJobs
    val routineJobs: CounterCIfc get() = myRoutineJobs
    val preemptions: CounterCIfc get() = myPreemptions
    val scootersMovedByVan: CounterCIfc get() = myScootersMoved

    private data class Job(val first: Int, val second: Int, val third: Int, val fourth: Boolean)
    private val scriptedJobs = mutableListOf<Pair<Double, Job>>()

    /** For scripted tests: a crew job at [time] that moves up to [amount] scooters from [from] to [to]. */
    fun scheduleJob(time: Double, from: Int, to: Int, amount: Int, urgent: Boolean) {
        scriptedJobs.add(time to Job(from, to, amount, urgent))
    }

    init {
        for (s in stations) s.onCountChanged = { checkUrgent(it) }
    }

    private fun onShift(): Boolean = time >= shiftStart && time < shiftEnd

    /** An urgent job when a hub falls to the urgent level during the shift, from the fullest other hub. */
    private fun checkUrgent(station: DockStation) {
        if (!vanInPlay || !makeUrgentJobs || !onShift()) return
        val h = station.hubId
        if (urgentPending[h] || station.count > urgentLevel) return
        val source = stations.filter { it.hubId != h }.maxBy { it.count }
        val amount = minOf(maxLoad, (source.count - station.count) / 2, station.docks - station.count)
        if (amount < 1) return
        urgentPending[h] = true
        activate(CrewJob(source.hubId, h, amount, urgent = true).work)
    }

    /** A routine job: even out the fullest and the emptiest hubs. */
    private fun routineJob(event: KSLEvent<Nothing>) {
        val source = stations.maxBy { it.count }
        val dest = stations.minBy { it.count }
        val amount = minOf(maxLoad, (source.count - dest.count) / 2, dest.docks - dest.count)
        if (amount >= 1) activate(CrewJob(source.hubId, dest.hubId, amount, urgent = false).work)
    }

    private fun vanTime(from: Int, to: Int): Double = if (from == to) 0.0 else rideTime(from, to).mean

    private inner class CrewJob(val from: Int, val to: Int, val amount: Int, val urgent: Boolean) : Entity() {
        val work: KSLProcess = process {
            val start = time
            priority = if (urgent) 1 else 10
            if (urgent) myUrgentJobs.increment() else myRoutineJobs.increment()
            val v = van
            val vanA = if (urgent) preempt(v, rule = InterruptRule.RESUME) else seize(v)
            drive(vanA, vanTime(vanHub, from))
            vanHub = from
            val load = mutableListOf<ResourcePoolAllocation>()
            while (load.size < amount) {
                // the crew loads only scooters that are there: it never waits for one
                val taken = takeOrTimeout(stations[from].depot, 0.0)
                if (taken.timedOut) break
                load.add(taken.value)
                scootersInVan++
                conserve()
            }
            drive(vanA, vanTime(from, to))
            vanHub = to
            for (a in load) {
                var h = vanHub
                if (!stations[h].hasFreeDock()) {
                    h = nearestFrom[vanHub].first { stations[it].hasFreeDock() }
                    drive(vanA, vanTime(vanHub, h))
                    vanHub = h
                }
                val s = a.scooter
                returnTo(a, stations[h].depot)
                if (s.isFailed) myFailures.increment()
                scootersInVan--
                myScootersMoved.increment()
                conserve()
            }
            release(vanA)
            if (urgent) urgentPending[to] = false
            jobLog.add(Triple(urgent, start, time))
        }

        /** Drives the van for [minutes]; if an urgent job takes the van, waits for it and resumes the time left. */
        private suspend fun KSLProcessBuilder.drive(vanA: Allocation, minutes: Double) {
            var left = minutes
            while (left > 0.0) {
                val r = delayOrInterrupt(left, uses = listOf(vanA))
                if (r is DelayResult.Completed) return
                r as DelayResult.Interrupted
                myPreemptions.increment()
                waitForFirst(r.by.restoredTrigger())
                left = r.timeRemaining
            }
        }
    }
}

/**
 *  Builds a scooter model with [build], configures it with [configure] after it is built, as an experiment would,
 *  runs it for [replications] days, and returns it with its statistics.
 */
fun runScooterProgram(
    replications: Int = 30,
    checkConservation: Boolean = false,
    build: (Model) -> ScooterProgram = { ScooterProgram(it) },
    configure: ScooterProgram.() -> Unit = {}
): ScooterProgram {
    val model = Model("SSUScooterProgram", autoCSVReports = false)
    val program = build(model)
    program.configure()
    program.checkConservation = checkConservation
    model.numberOfReplications = replications
    model.simulate()
    return program
}

/**
 *  One hub whose rides all return to it, 24 students per hour, ride times triangular (6, 10, 14) minutes, with
 *  [scooters] scooters and as many docks: a loss system, so its lost-ride proportion is Erlang B's.
 */
fun oneHubModel(model: Model, scooters: Int): ScooterProgram = ScooterProgram(
    model,
    hubNames = listOf("Residence Commons"),
    rideTimes = mapOf((0 to 0) to Triangular(6.0, 10.0, 14.0)),
    arrivalRatesPerHour = listOf(24.0),
    destinationProbs = listOf(listOf(1.0)),
    docks = listOf(scooters),
    placement = listOf(scooters)
)

/** Runs [oneHubModel] with [scooters] scooters. */
fun runOneHub(scooters: Int, replications: Int = 30, checkConservation: Boolean = false, configure: ScooterProgram.() -> Unit = {}) =
    runScooterProgram(replications, checkConservation, build = { oneHubModel(it, scooters) }, configure = configure)

/**
 *  The three hubs with so many docks and scooters that no hub empties or fills, so the number in use follows
 *  Little's law. The model is built to hold 600 scooters; the stations' controls set the rest.
 */
fun runUnconstrained(replications: Int = 30, checkConservation: Boolean = false, configure: ScooterProgram.() -> Unit = {}) =
    runScooterProgram(replications, checkConservation, build = { ScooterProgram(it, maxFleet = 600) }) {
        for (s in stations) {
            s.docks = 1000
            s.placement = 200
        }
        configure()
    }

/**
 *  Prints the reference design's measures. The argument "waits" switches on both waits, "crew" adds the van to
 *  them, and "v2" switches on all four extensions, breakdowns included.
 */
fun main(args: Array<String>) {
    val arg = args.firstOrNull()
    val h = runScooterProgram(build = { ScooterProgram(it, scootersCanFail = arg == "v2") }) {
        if (arg in listOf("waits", "crew", "v2")) {
            studentsWait = true
            ridersWaitForDocks = true
        }
        if (arg in listOf("crew", "v2")) vanInPlay = true
    }
    fun line(label: String, r: StatisticIfc) {
        println("%-40s %8.4f +/- %.4f".format(label, r.average, r.halfWidth))
    }
    line("Lost-ride proportion, overall", h.lostRideProportionOverall.acrossReplicationStatistic)
    for ((i, r) in h.lostRideProportion.withIndex()) line("Lost-ride proportion, ${h.hubNames[i]}", r.acrossReplicationStatistic)
    line("Full-dock proportion", h.fullDockProportion.acrossReplicationStatistic)
    line("Fleet utilization", h.fleetUtilization.acrossReplicationStatistic)
    for ((i, r) in h.dockedDuringDay.withIndex()) line("Docked, ${h.hubNames[i]}", r.acrossReplicationStatistic)
    line("Riders sent on from a full hub", h.ridersSentOn.acrossReplicationStatistic)
    if (h.scootersCanFail) {
        line("Rides broken down, proportion", h.brokenRideProportion.acrossReplicationStatistic)
        line("Scooter failures per day", h.scooterFailures.acrossReplicationStatistic)
    }
    if (h.vanInPlay) {
        line("Scooters moved by the van", h.scootersMovedByVan.acrossReplicationStatistic)
        line("Urgent jobs", h.urgentJobs.acrossReplicationStatistic)
        line("Preemptions", h.preemptions.acrossReplicationStatistic)
    }
}
