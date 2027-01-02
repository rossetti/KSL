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


package ksl.app.config.optimization

import ksl.simopt.problem.AppreciateDepreciateSequence
import ksl.simopt.problem.DynamicPolynomialPenalty
import ksl.simopt.problem.ParkKimPenalty
import ksl.simopt.problem.PenaltyFunction
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.problem.InequalityType as EngineInequalityType
import ksl.simopt.problem.OptimizationType as EngineOptimizationType

/**
 * Builds KSLCore's problem definition from the problem section: its inputs, its linear and response
 * constraints, and its default penalties. The solver factory builds the problem it solves with this, and the
 * validator builds the one it asks each algorithm's requirement of.
 *
 * @throws IllegalArgumentException when KSLCore refuses the problem, for example a constraint that names an
 *         input the problem does not have
 */
internal fun OptimizationProblemSpec.toProblemDefinition(): ProblemDefinition {
    val pd = ProblemDefinition(
        problemName       = problemName,
        // KSLCore's model identifier is a non-null string; an absent one becomes ""
        modelIdentifier   = modelIdentifier ?: "",
        objFnResponseName = objectiveResponseName,
        inputNames        = inputs.map { it.name },
        responseNames     = responseNames,
        optimizationType  = optimizationType.toEngine(),
        indifferenceZoneParameter = indifferenceZoneParameter,
        objFnGranularity          = objectiveGranularity
    )
    inputs.forEach {
        pd.inputVariable(it.name, it.lowerBound, it.upperBound, it.granularity)
    }
    linearConstraints.forEach {
        pd.linearConstraint(
            equation        = it.coefficients,
            rhsValue        = it.rhsValue,
            inequalityType  = it.inequalityType.toEngine(),
            penaltyFunction = it.penaltyFunction?.toEngine()
        )
    }
    responseConstraints.forEach {
        pd.responseConstraint(
            name            = it.name,
            rhsValue        = it.rhsValue,
            inequalityType  = it.inequalityType.toEngine(),
            target          = it.target,
            tolerance       = it.tolerance,
            penaltyFunction = it.penaltyFunction?.toEngine(),
            indicator       = it.indicator
        )
    }
    pd.defaultLinearPenalty   = defaultLinearPenalty.toEngine()
    pd.defaultResponsePenalty = defaultResponsePenalty.toEngine()
    return pd
}

private fun OptimizationType.toEngine(): EngineOptimizationType = when (this) {
    OptimizationType.MINIMIZE -> EngineOptimizationType.MINIMIZE
    OptimizationType.MAXIMIZE -> EngineOptimizationType.MAXIMIZE
}

private fun InequalityType.toEngine(): EngineInequalityType = when (this) {
    InequalityType.LESS_THAN    -> EngineInequalityType.LESS_THAN
    InequalityType.GREATER_THAN -> EngineInequalityType.GREATER_THAN
}

private fun PenaltyFunctionSpec.toEngine(): PenaltyFunction = when (this) {
    is PenaltyFunctionSpec.WithMemory ->
        DynamicPolynomialPenalty(basePenalty, iterationExponent, violationExponent)
    is PenaltyFunctionSpec.DynamicPolynomial ->
        DynamicPolynomialPenalty(basePenalty, iterationExponent, violationExponent)
    is PenaltyFunctionSpec.ParkKim ->
        ParkKimPenalty(
            AppreciateDepreciateSequence(appreciationFactor, depreciationFactor, initialLambda),
            DynamicPolynomialPenalty(fallbackBasePenalty, fallbackIterationExponent, fallbackViolationExponent)
        )
}
