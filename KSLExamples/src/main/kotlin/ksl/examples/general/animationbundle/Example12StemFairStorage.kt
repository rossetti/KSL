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

import ksl.examples.general.animationbundle.models.AnimatedStemFairMixer
import ksl.simulation.Model

/**
 * Example 12 — **storages for bare `delay()`s** (8K.4), on a venue students actually walk through.
 *
 * The STEM-fair mixer is a `DistancesModel`: five named locations (Entrance, NameTags, ConversationArea,
 * Recruiting, Exit) with students walking between them at a sampled speed. Two things then have to be
 * drawn, and they come from opposite ends of the trace:
 *
 *  - **The walking is free.** A `moveTo` reports the locations it runs between, so the students' paths
 *    through the venue are in the trace already and the renderer interpolates along them.
 *  - **The stopping is not.** Where a student *stops* is a bare `delay()`, which has no geometry and
 *    renders as nothing — and between them the two stops hold nearly everyone in the building. Storages
 *    are what make them visible, and a storage binds to a delay's **suspension name**:
 *      - `storage("NameTags", …)` — a packed region: a crowd at the name-tag table.
 *      - `storage("ConversationArea", …)` — a progress belt, each student drifting from one end to the
 *        other as their conversation elapses. At ~19 minutes against a walk's few seconds, this is where
 *        the fair actually happens.
 *
 * The recruiter visits are `use(...)` (seize+delay), so those students draw inside the resources
 * (in-service), not in a storage — storages catch exactly the otherwise-invisible delays.
 *
 * The model is [AnimatedStemFairMixer], a copy of chapter 8's `StemFairMixerEnhancedWithMovement` whose
 * only change is that those two delays are named. The book examples are left uninstrumented on purpose.
 */
object Example12StemFairStorage {

    fun buildModel(): Model {
        val m = Model("StemFairStorageModel")
        AnimatedStemFairMixer(m, "Mixer")
        m.numberOfReplications = 1
        m.lengthOfReplication = 360.0
        return m
    }

}
