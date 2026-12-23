/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2024  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.app.animation.replay

import ksl.animation.AnimationEvent

/** A queue as the run filled it: the most members it held at once, and when it first held that many. */
data class QueueFact(val name: String, val peak: Int, val peakTime: Double)

/** A resource as the run used it: its most units, its flow rank (0 most upstream) and the queue it seizes from. */
data class ResourceFact(val name: String, val capacity: Int?, val flowRank: Int?, val queue: String?)

/** A stretch of simulated time from [from] to [to]. */
data class TimeSpan(val from: Double, val to: Double) {
    val length: Double get() = to - from
}

/**
 * What a run's trace says about the run, for laying it out: the facts a layout cannot know and the person or
 * agent polishing it should not guess. How wide a machine is depends on its capacity; how long to draw a queue,
 * on how long it got; where to put things, on the order work flows through them; and which moments to look at,
 * on when the queues peak and where the run does nothing.
 *
 * Activity is any event that changes what the animation shows, other than a statistic's update: a long stretch
 * without any is time a replay spends showing nothing happening, worth skipping or explaining.
 *
 * @property start the time of the trace's first event
 * @property end the time of its last
 * @property replications how many replications the trace holds
 * @property firstActivity when something first happens, or null when nothing does
 * @property lastActivity when something last happens, or null when nothing does
 * @property longestQuiet the longest stretch with no activity, the start and end of the run included
 * @property queues each queue, the longest first
 * @property resources each resource, in flow order
 * @property stations each network station with its flow rank, in flow order
 * @property routes the moves between locations entities made, each once, in first-seen order
 * @property storages each storage with the most members it held at once
 * @property objectTypes the types of everything drawn moving
 * @property agentStates the states agents report, in first-seen order
 */
data class TraceFacts(
    val start: Double,
    val end: Double,
    val replications: Int,
    val firstActivity: Double?,
    val lastActivity: Double?,
    val longestQuiet: TimeSpan?,
    val queues: List<QueueFact>,
    val resources: List<ResourceFact>,
    val stations: List<Pair<String, Int>>,
    val routes: List<Pair<String, String>>,
    val storages: Map<String, Int>,
    val objectTypes: Set<String>,
    val agentStates: List<String>,
) {
    companion object {

        /** The facts of [events], a trace's events in time order, in one pass. */
        fun of(events: Sequence<AnimationEvent>): TraceFacts {
            val capacities = ResourceCapacities()
            val flow = FlowOrder()
            val stationFlow = StationFlow()
            val routes = EntityRoutes()
            val storages = StoragePeaks()
            val types = ObjectTypeNames()
            val states = AgentStateNames()
            val accumulators = listOf(capacities, flow, stationFlow, routes, storages, types, states)

            var start: Double? = null
            var end = 0.0
            var replications = 0
            var first: Double? = null
            var last: Double? = null
            var quiet: TimeSpan? = null
            val peaks = LinkedHashMap<String, QueueFact>()
            fun quietUntil(from: Double, to: Double) {
                if (to > from && (quiet == null || to - from > quiet!!.length)) quiet = TimeSpan(from, to)
            }
            for (event in events) {
                accumulators.forEach { it.accept(event) }
                val t = event.simTime
                if (start == null) start = t
                end = maxOf(end, t)
                if (event is AnimationEvent.ReplicationStarted) replications++
                if (event is AnimationEvent.QueueLengthChanged) {
                    val known = peaks[event.queueName]
                    if (known == null || event.length > known.peak) {
                        peaks[event.queueName] = QueueFact(event.queueName, event.length, t)
                    }
                }
                if (isActivity(event)) {
                    quietUntil(last ?: start!!, t)
                    if (first == null) first = t
                    last = t
                }
            }
            val begin = start ?: 0.0
            quietUntil(last ?: begin, end)

            val ranks = flow.result()
            val capacity = capacities.result()
            val resourceNames = LinkedHashSet<String>().apply { addAll(ranks.ranks.keys); addAll(capacity.keys) }
            val resources = resourceNames.map { name ->
                ResourceFact(name, capacity[name], ranks.ranks[name], ranks.queueOfResource[name])
            }.sortedWith(compareBy(nullsLast()) { it.flowRank })
            return TraceFacts(
                start = begin,
                end = end,
                replications = replications,
                firstActivity = first,
                lastActivity = last,
                longestQuiet = quiet,
                queues = peaks.values.sortedByDescending { it.peak },
                resources = resources,
                stations = stationFlow.result().entries.sortedBy { it.value }.map { it.key to it.value },
                routes = routes.result(),
                storages = storages.result(),
                objectTypes = types.result(),
                agentStates = states.result(),
            )
        }

        /**
         * Whether [event] changes what the animation shows. A statistic's update, the run's bookkeeping, a
         * definition read before anything moves and a pool's members stated without a move do not.
         */
        private fun isActivity(event: AnimationEvent): Boolean = when (event) {
            is AnimationEvent.ResponseObserved,
            is AnimationEvent.ExperimentStarted, is AnimationEvent.ExperimentEnded,
            is AnimationEvent.ReplicationStarted, is AnimationEvent.ReplicationEnded,
            is AnimationEvent.AgentRegistered -> false
            // a pool's members stated at a replication's start, or in a keyframe, are not a move
            is AnimationEvent.PoolMembershipChanged -> event.fromPool != null
            else -> event::class.simpleName?.endsWith("Defined") != true
        }
    }
}
