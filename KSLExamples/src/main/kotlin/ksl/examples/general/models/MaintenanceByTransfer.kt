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

package ksl.examples.general.models

import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.entity.Resource
import ksl.modeling.entity.ResourcePool
import ksl.modeling.entity.ResourcePoolWithQ
import ksl.modeling.variable.Counter
import ksl.modeling.variable.CounterCIfc
import ksl.modeling.variable.RandomVariable
import ksl.modeling.variable.Response
import ksl.modeling.variable.ResponseCIfc
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ExponentialRV
import ksl.utilities.random.rvariable.RVariableIfc

/**
 *  Preventive maintenance by moving machines between pools. Jobs are served by a pool of three machines on the
 *  floor. Every [maintenanceInterval] an inspection event moves one idle machine from the floor pool to the
 *  maintenance pool, where it stays for [maintenanceTime], and then moves it back. When no machine is idle at the
 *  inspection, the maintenance is skipped. Nothing seizes the maintenance pool; it holds the machines out of service
 *  and reports how busy it was kept.
 *
 *  Only an idle machine moves, so `canTransfer` is asked before `transfer`. A machine coming back is offered to the
 *  jobs waiting for the floor at once.
 *
 *  @param parent the parent model element
 *  @param timeBetweenJobs the time between job arrivals
 *  @param serviceTime a job's time on a machine
 *  @param maintenanceInterval the time between inspections
 *  @param maintenanceTime how long a machine stays in maintenance
 *  @param name the name of the model element
 */
class MaintenanceByTransfer @JvmOverloads constructor(
    parent: ModelElement,
    timeBetweenJobs: RVariableIfc = ExponentialRV(1.0, 1),
    serviceTime: RVariableIfc = ExponentialRV(2.4, 2),
    maintenanceInterval: Double = 60.0,
    maintenanceTime: Double = 15.0,
    name: String? = "Maintenance"
) : ProcessModel(parent, name) {

    private val machines = List(3) { Resource(this, "M${it + 1}") }
    private val spare = Resource(this, "Spare")
    private val floor = ResourcePoolWithQ(this, machines, name = "Floor")

    // The maintenance pool starts with a spare machine that never goes to the floor; a pool needs a member.
    private val shop = ResourcePool(this, listOf(spare), name = "Shop")

    private val myService = RandomVariable(this, serviceTime, name = "${this.name}:Service")
    private val myInterval = maintenanceInterval
    private val myMaintenanceTime = maintenanceTime

    private val mySystemTime = Response(this, "${this.name}:SystemTime")
    val systemTime: ResponseCIfc
        get() = mySystemTime
    private val myMaintained = Counter(this, "${this.name}:Maintained")
    val maintained: CounterCIfc
        get() = myMaintained
    private val mySkipped = Counter(this, "${this.name}:Skipped")
    val skipped: CounterCIfc
        get() = mySkipped

    private val myArrivals = EntityGenerator(::Job, timeBetweenJobs, timeBetweenJobs)

    override fun initialize() {
        schedule(this::inspect, myInterval)
    }

    private fun inspect(event: KSLEvent<Nothing>) {
        val machine = machines.firstOrNull { floor.canTransfer(it, shop) }
        if (machine == null) {
            mySkipped.increment()
        } else {
            floor.transfer(machine, shop)
            schedule(this::finishMaintenance, myMaintenanceTime, message = machine)
        }
        schedule(this::inspect, myInterval)
    }

    private fun finishMaintenance(event: KSLEvent<Resource>) {
        val machine = event.message!!
        shop.transfer(machine, floor)
        myMaintained.increment()
    }

    private inner class Job : Entity() {
        val work: KSLProcess = process(isDefaultProcess = true) {
            val a = seize(floor)
            delay(myService)
            release(a)
            mySystemTime.value = time - createTime
        }
    }
}

fun main() {
    val m = Model("MaintenanceByTransfer")
    MaintenanceByTransfer(m)
    m.numberOfReplications = 20
    m.lengthOfReplication = 10000.0
    m.simulate()
    m.print()
}
