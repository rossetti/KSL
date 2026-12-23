package ksl.simopt.solvers

/**
 *  Stops a solver once its cumulative requested replications reach the budget — the
 *  equal-effort termination rule for fair cross-algorithm comparison. Assign an instance
 *  to the solver's [Solver.solutionQualityEvaluator] property (and give the solver a
 *  generous maximum number of iterations so the budget, not the iteration limit, is the
 *  binding constraint).
 *
 *  The criterion is consulted between iterations, so solvers that consume many
 *  replications per iteration (population-based algorithms) may overshoot the budget by
 *  up to one generation. Consumers comparing algorithms should therefore read the
 *  solver's actual [Solver.numReplicationsRequested] after the run and normalize by it,
 *  rather than assuming the budget was consumed exactly.
 *
 *  How each solver uses it: stochastic hill climbing, simulated annealing, cross-entropy,
 *  R-SPLINE, the genetic algorithm, particle swarm and Bayesian optimization consult it in
 *  place of their own convergence test when it is set, so their convergence tests no longer
 *  stop them. ISC consults it in addition to its own phase logic and only between phases,
 *  so ISC can overshoot the budget by up to a whole phase. COMPASS and the niching genetic
 *  algorithm, run on their own, do not consult it.
 *
 *  The budget is a ceiling, not a floor, with respect to the iteration limit: a solver whose
 *  maximum number of iterations is reached first still stops there.
 *
 *  Instances are stateless — all accounting lives in the solver — so one instance may be
 *  shared across solvers, including concurrently executing ones.
 *
 *  @param replicationBudget the total number of requested replications at which the
 *  solver stops; must be positive
 */
class ReplicationBudgetStoppingCriterion(
    val replicationBudget: Int
) : SolutionQualityEvaluatorIfc {

    init {
        require(replicationBudget > 0) { "The replication budget must be > 0" }
    }

    override fun isStoppingCriteriaReached(solver: Solver): Boolean {
        return solver.numReplicationsRequested >= replicationBudget
    }
}
