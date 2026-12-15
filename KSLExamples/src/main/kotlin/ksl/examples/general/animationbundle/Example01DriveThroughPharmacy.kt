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

package ksl.examples.general.animationbundle

import ksl.app.animation.layout.AnimationLayout
import ksl.examples.book.chapter6.DriveThroughPharmacy
import ksl.simulation.Model

/**
 * Example 1 — the simplest case: a single-server queue (the Ch6 drive-through pharmacy), animated
 * with the **process view**. There is no spatial movement in this model, so the animation shows the
 * three things the process view captures: the **queue** of waiting customers (one dot per waiting
 * entity), the **resource** (the pharmacist, colored by busy/idle state), and **statistics** (a live
 * WIP bar and a WIP time-series plot). This is the right starting point for understanding what a
 * zero-geometry model looks like in the viewer.
 *
 * Each animation example builds the KSL [Model] (here, reusing [DriveThroughPharmacy] from KSLExamples) in
 * [buildModel]. The layout is not code: it is made in the animation app and saved as a layout file, which
 * names each element by the **same name the model uses** (resource "Pharmacists", its queue "Pharmacists:Q",
 * the WIP response "DriveThrough:NumInSystem"). The polished layout ships with the suite.
 *
 * The animation app drives the rest: it runs the model with the trace attachment to capture a
 * replication, then replays the trace against the layout.
 */
object Example01DriveThroughPharmacy {

    private const val MODEL_NAME = "DriveThrough"

    /** Builds the model configured for a single, watchable replication (no warm-up, short run). */
    fun buildModel(): Model {
        // The Model and the ProcessModel must have distinct names; response names use the
        // ProcessModel's name ($MODEL_NAME), so only that one feeds the layout keys.
        val m = Model("${MODEL_NAME}PharmacyModel")
        // Two pharmacists, so the resource animates as 2 units (N-of-C busy/idle, 8A.3).
        DriveThroughPharmacy(m, numPharmacists = 2, name = MODEL_NAME)
        m.numberOfReplications = 1
        m.lengthOfReplication = 240.0 // minutes; ~240 customers at the default arrival rate
        return m
    }

}
