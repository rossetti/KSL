/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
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


package ksl.app.swing.simopt.algorithm

import kotlinx.coroutines.CoroutineScope
import ksl.app.config.optimization.BoundarySpec
import ksl.app.config.optimization.InertiaSpec
import ksl.app.config.optimization.SolverSpec
import ksl.app.config.optimization.VelocityInitializerSpec
import ksl.app.validation.ValidationFeedbackBus
import ksl.simopt.solvers.SolverAlgorithm
import kotlin.reflect.KClass

/**
 * The particle swarm card: the replications per evaluation, the swarm size, the inertia and the cognitive and social
 * coefficients, with the inertia's parameters, the boundary, the velocity start, the speed limit, diameter stopping and
 * common random numbers under Advanced. An inertia parameter's field is enabled only while its inertia is chosen, and
 * the diameter threshold only while diameter stopping is on.
 */
class ParticleSwarmEditor(errors: ValidationFeedbackBus, scope: CoroutineScope) :
    SolverSpecEditor<SolverSpec.ParticleSwarm>(
        SolverAlgorithm.PARTICLE_SWARM, SolverSpec.ParticleSwarm::class, errors, scope
    ) {

    private val replicationsField = committedField()
    private val swarmSizeField = committedField()
    private val inertiaBox = ChoiceBox<KClass<out InertiaSpec>>(
        listOf(
            "Linear decreasing" to InertiaSpec.LinearDecreasing::class,
            "Constant" to InertiaSpec.Constant::class
        ),
        onChanged = ::choiceChanged
    )
    private val cognitiveField = committedField()
    private val socialField = committedField()
    private val initialInertiaField = committedField()
    private val finalInertiaField = committedField()
    private val constantInertiaField = committedField()
    private val boundaryBox = ChoiceBox(
        listOf("Clamp" to BoundarySpec.CLAMP, "Reflect" to BoundarySpec.REFLECT),
        onChanged = ::fieldsChanged
    )
    private val velocityBox = ChoiceBox(
        listOf("At rest" to VelocityInitializerSpec.ZERO, "Uniform random" to VelocityInitializerSpec.UNIFORM_RANDOM),
        onChanged = ::fieldsChanged
    )
    private val speedLimitField = committedField()
    private val diameterStoppingBox = committedCheckBox("Stop when the swarm's diameter is below", ::choiceChanged)
    private val diameterThresholdField = committedField()
    private val commonRandomNumbersBox =
        committedCheckBox("Common random numbers within an iteration", ::fieldsChanged)

    init {
        layOut(
            form(
                Triple("Replications/eval:", marked(replicationsField, "replicationsPerEvaluation"), null),
                Triple("Swarm size:", marked(swarmSizeField, "swarmSize"), null),
                Triple("Inertia:", inertiaBox, null),
                Triple("Cognitive coefficient:", marked(cognitiveField, "cognitiveCoefficient"), null),
                Triple("Social coefficient:", marked(socialField, "socialCoefficient"), null)
            ),
            stacked(
                form(
                    Triple("Initial inertia:", marked(initialInertiaField, "inertia.initialInertia"), null),
                    Triple("Final inertia:", marked(finalInertiaField, "inertia.finalInertia"), null),
                    Triple("Constant inertia:", marked(constantInertiaField, "inertia.inertia"), null),
                    Triple("Boundary:", boundaryBox, null),
                    Triple("Velocity start:", velocityBox, null),
                    Triple("Speed limit:", marked(speedLimitField, "vMaxFraction"), SPEED_NOTE)
                ),
                form(Triple("", diameterStoppingBox, null)),
                form(Triple("Diameter threshold:", marked(diameterThresholdField, "diameterThreshold"), null)),
                form(Triple("", commonRandomNumbersBox, null))
            )
        )
        initialInertiaField.text = InertiaSpec.LinearDecreasing().initialInertia.toString()
        finalInertiaField.text = InertiaSpec.LinearDecreasing().finalInertia.toString()
        constantInertiaField.text = InertiaSpec.Constant().inertia.toString()
        enableDependentFields()
    }

    override fun showSpec(spec: SolverSpec.ParticleSwarm) {
        show(replicationsField, spec.replicationsPerEvaluation.toString())
        show(swarmSizeField, spec.swarmSize.toString())
        inertiaBox.select(spec.inertia::class)
        when (val i = spec.inertia) {
            is InertiaSpec.LinearDecreasing -> {
                show(initialInertiaField, i.initialInertia.toString())
                show(finalInertiaField, i.finalInertia.toString())
            }
            is InertiaSpec.Constant -> show(constantInertiaField, i.inertia.toString())
        }
        show(cognitiveField, spec.cognitiveCoefficient.toString())
        show(socialField, spec.socialCoefficient.toString())
        boundaryBox.select(spec.boundary)
        velocityBox.select(spec.velocityInitializer)
        show(speedLimitField, spec.vMaxFraction.toString())
        diameterStoppingBox.isSelected = spec.diameterStopping
        show(diameterThresholdField, spec.diameterThreshold.toString())
        commonRandomNumbersBox.isSelected = spec.commonRandomNumbersWithinIteration
        enableDependentFields()
    }

    override fun readSpec(base: SolverSpec.ParticleSwarm): SolverSpec.ParticleSwarm? {
        val inertia = when (inertiaBox.value) {
            InertiaSpec.Constant::class -> InertiaSpec.Constant(constantInertiaField.doubleValue() ?: return null)
            else -> InertiaSpec.LinearDecreasing(
                initialInertiaField.doubleValue() ?: return null,
                finalInertiaField.doubleValue() ?: return null
            )
        }
        return base.copy(
            replicationsPerEvaluation = replicationsField.intValue() ?: return null,
            swarmSize = swarmSizeField.intValue() ?: return null,
            inertia = inertia,
            cognitiveCoefficient = cognitiveField.doubleValue() ?: return null,
            socialCoefficient = socialField.doubleValue() ?: return null,
            boundary = boundaryBox.value,
            velocityInitializer = velocityBox.value,
            vMaxFraction = speedLimitField.doubleValue() ?: return null,
            diameterStopping = diameterStoppingBox.isSelected,
            // The threshold is not read while diameter stopping is off, since its field is then disabled.
            diameterThreshold = if (diameterStoppingBox.isSelected) diameterThresholdField.doubleValue() ?: return null
            else base.diameterThreshold,
            commonRandomNumbersWithinIteration = commonRandomNumbersBox.isSelected
        )
    }

    override fun summary(): String =
        "swarm ${spec().swarmSize}, ${inertiaBox.nameOf(spec().inertia::class).lowercase()} inertia"

    private fun choiceChanged() {
        enableDependentFields()
        fieldsChanged()
    }

    private fun enableDependentFields() {
        val linear = inertiaBox.value == InertiaSpec.LinearDecreasing::class
        initialInertiaField.isEnabled = linear
        finalInertiaField.isEnabled = linear
        constantInertiaField.isEnabled = !linear
        diameterThresholdField.isEnabled = diameterStoppingBox.isSelected
    }

    private companion object {
        const val SPEED_NOTE = "(fraction of each input's range)"
    }
}
