# KSL usage guides

Task-oriented guides covering the major KSL packages. Most follow the
same 7-section template (overview, mental model, quick start, recipes,
key types, gotchas, see also); a few — where a package's scope genuinely
doesn't fit seven sections — extend it, and say so near the top.
Library-guide code snippets are compile-verified against the source on
every build.

> **Looking for the desktop apps?** Step-by-step, student-facing user guides for the KSL
> desktop applications — [Single](apps/single.md), [Scenario](apps/scenario.md),
> [Experiment](apps/experiment.md), [Simopt](apps/simopt.md), [Animation](apps/animation.md),
> [Results](apps/results.md), [Distribution](apps/distribution.md), and
> [Bundle Workbench](apps/bundle-workbench.md) — plus the [`kslpkg`](apps/bundle-tools.md) CLI
> and the [KSL Server](apps/ksl-server.md) live under [`apps/`](apps/README.md). Those are
> hands-on walkthroughs; the guides below are developer/library references.

## Reading order

If you're new to KSL, read **Foundation** in order, then pick the
**modeling-domain package** that matches your problem, then dip into
the utility guides as you need them.

---

## Foundation

How the framework works.

| Guide | What it covers |
|---|---|
| [`ksl-simulation`](ksl-simulation.md) | `Model`, `ModelElement`, replications, the executive |
| [`ksl-modeling`](ksl-modeling.md) | `variable`, `queue`, elements, NHPP — the core modeling primitives |
| [`ksl-observers`](ksl-observers.md) | `ModelElementObserver`, observer wiring patterns |
| [`ksl-controls`](ksl-controls.md) | The controls package |
| [`ksl-controls-experiments`](ksl-controls-experiments.md) | `ksl.controls.experiments` — designed experiments and scenarios, sequential or concurrent |

## Modeling-domain packages

The high-level modeling abstractions. Pick the one whose mental
model matches your problem.

| Guide | When to use |
|---|---|
| [`ksl-entity`](ksl-entity.md) | **Process view** — each entity's life is written as a suspending coroutine (`delay`, `seize`, `release`, `move`) |
| [`ksl-waits-tutorial`](ksl-waits-tutorial.md) *(experimental)* | **Waits with a deadline, or for whichever comes first, by worked example** — eight process-view cases (impatient callers, the textbook's walk-in clinic rewritten, first free of two providers, a shuttle that leaves full or on time, kitting with expediting, hospital beds from a pool, a bin of two colours of part, timed auctions among agents), each given in full and checked against an exact queueing result or the same system written another way |
| [`ksl-resources-tutorial`](ksl-resources-tutorial.md) *(experimental)* | **Breaks, breakdowns and urgent work, by worked example** — six process-view cases (a doctor's breaks taken by the resource's own behavior, a machine that fails and is repaired, rush orders that preempt routine work, a job that reroutes around a failure, two doctors taken by critical patients, a machine on shifts whose breaks a supervisor cancels while it breaks down and jams), each given in full and checked against an exact queueing result or the same system written another way |
| [`ksl-transport`](ksl-transport.md) | **Start here for vehicles** — which of the four transport subsystems to use, and why; free path vs guide path, passive vs dispatcher-driven |
| [`ksl-transport-tutorial`](ksl-transport-tutorial.md) | **Vehicles by worked example** — the ten runnable examples as cases: problem, model (with a figure of the network), the example's complete code explained part by part, measured result, and what each is evidence for. Self-contained: nothing has to be opened to follow it |
| [`ksl-spatial`](ksl-spatial.md) | **Spatial substrate** — locations, distances, movable resources; the substrate that `move` operates on |
| [`ksl-station`](ksl-station.md) *(experimental)* | **Queueing-network view** — passive stations route jobs |
| [`ksl-agent`](ksl-agent.md) *(experimental)* | **Agent-based view** — statechart-reactive autonomous actors |
| [`ksl-guidedpath`](ksl-guidedpath.md) *(experimental)* | **Guided path transporters** — vehicles on a fixed network that must claim the space ahead of them, and block each other when they cannot |
| [`ksl-fleet`](ksl-fleet.md) *(experimental)* | **Active vehicle fleets** — the decision moved out of the entity and into a dispatcher that can batch, negotiate, and take work back; substrate-independent, bound to a guide path (`ksl.modeling.agv`) or to a spatial model |
| [`ksl-supplychain`](ksl-supplychain.md) *(experimental)* | **Multi-echelon supply-chain** domain layer |
| [`ksl-decision`](ksl-decision.md) *(experimental)* | **Sequential decision making** — declare what a rule may see, change and be scored on, then swap rules without editing the model |
| [`ksl-decision-tutorial`](ksl-decision-tutorial.md) *(experimental)* | **Start here for decisions.** A hands-on, step-by-step tutorial: three fully described systems — a stock room, a two-stage clinic and a distribution depot — taken from "there is a decision buried in here" through a defensible comparison of rules, a trajectory on disk you can train from, and a parameter search run by `simopt`, with runnable companion code |

These guides cross-reference each other in their §7 "See also"
sections — if the right view isn't obvious from the table, start with
`ksl-entity` and follow the pointers.

### Runnable examples

Every transport example under `KSLExamples` has a Gradle task, and
[`ksl-transport-tutorial`](ksl-transport-tutorial.md) walks through all ten in
this order — each stating its problem, its model, what it measured, and what
that is evidence for.

| # | Example | Run it with |
|---|---|---|
| 1 | `general.guidedpath.SimpleAGVExample` | `:KSLExamples:simpleAgvExample` |
| 2 | `general.agv.TwoParadigmsExample` | `:KSLExamples:twoParadigmsExample` |
| 3 | `book.chapter8.TestAndRepairShopWithGuidedTransporters` | *(a model class, not a study)* |
| 4 | `general.agv.DispatchingRuleComparison` | `:KSLExamples:dispatchingRuleComparison` |
| 5 | `general.agv.RetaskingInFlightExample` | `:KSLExamples:retaskingExample` |
| 6 | `general.agv.MultiFloorHospitalExample` | `:KSLExamples:multiFloorHospitalExample` |
| 7 | `general.agv.TwoLaneWarehouseExample` | `:KSLExamples:twoLaneWarehouseExample` |
| 8 | `general.fleet.FreePathFleetExample` | `:KSLExamples:freePathFleetExample` |
| 9 | `general.guidedpath.GuidedPathThroughputBenchmark` | `:KSLExamples:guidedPathBenchmark` |
| 10 | `general.agv.AgvThroughputBenchmark` | `:KSLExamples:agvBenchmark` |

Cases 9 and 10 are **benchmarks rather than tests**: they measure wall-clock
time, so their answers belong to the machine that ran them. Record the figure
alongside the hardware and compare like with like.

The process-view tutorials work the same way. Each example is given in full in
its tutorial, and each is checked against an exact queueing result or the same
system written another way.

| # | Example, in `general.processview.waits` | Run it with |
|---|---|---|
| 1 | `ImpatientCallers` | `:KSLExamples:impatientCallers` |
| 2 | `WalkInHealthClinicViaTimedSeize` | `:KSLExamples:walkInClinicTwoWays` |
| 3 | `FirstFreeOfTwo` | `:KSLExamples:firstFreeOfTwo` |
| 4 | `ShuttleStop` | `:KSLExamples:shuttleStop` |
| 5 | `KittingWithExpediting` | `:KSLExamples:kittingWithExpediting` |
| 6 | `HospitalBeds` | `:KSLExamples:hospitalBeds` |
| 7 | `TwoColourBin` | `:KSLExamples:twoColourBin` |
| 8 | `TimedAuction` | `:KSLExamples:timedAuction` |

These are the cases of [`ksl-waits-tutorial`](ksl-waits-tutorial.md).

| # | Example, in `general.processview.resources` | Run it with |
|---|---|---|
| 1 | `ClinicBreaks` | `:KSLExamples:clinicBreaks` |
| 2 | `MachineBreakdowns` | `:KSLExamples:machineBreakdowns` |
| 3 | `RushOrders` | `:KSLExamples:rushOrders` |
| 4 | `Rerouting` | `:KSLExamples:rerouting` |
| 5 | `EmergencyDoctors` | `:KSLExamples:emergencyDoctors` |
| 6 | `ShiftsAndBreakdowns` | `:KSLExamples:shiftsAndBreakdowns` |
| Pitfalls | `BehaviorState` | `:KSLExamples:behaviorState` |

These are the cases of [`ksl-resources-tutorial`](ksl-resources-tutorial.md).

## Simulation optimization

| Guide | What it covers |
|---|---|
| [`ksl-simopt-tutorial`](ksl-simopt-tutorial.md) | **Start here.** A hands-on, step-by-step tutorial for undergraduates new to the KSL: three worked simulation-optimization problems (a noisy math function, a constrained discrete-event inventory model, and a maximizing newsvendor) taken all the way from mathematical statement through a running solver to a benchmark study, with runnable companion code |
| [`ksl-simopt`](ksl-simopt.md) | `ksl.simopt` and all of its sub-packages: problems, the evaluator/oracle, every solver (full parameter reference), trackers, caches, and an orientation to the benchmark harness |
| [`ksl-simopt-benchmark`](ksl-simopt-benchmark.md) | Benchmarking simopt solvers in depth: the `ksl.simopt.benchmark` harness (problems × solver cases × macro-reps under equal budgets), the synthetic problem ladder, the results database and analysis feeds, and the pilot-study walkthrough |

## Running as a server

Drive your models from outside the JVM with an AI assistant over MCP. The **KSL Server**
gives an assistant searchable, tool-driven access to all three surfaces of KSL — running
models, the source code, and the textbook — from one process, with one-click setup and a
web console.

| Guide | What it covers |
|---|---|
| [`apps/ksl-server`](apps/ksl-server.md) | The **KSL Server** — install it, open the console, connect a client with one click, and run models, textbook search, and source search from your assistant. |

## Random numbers, distributions, statistics

| Guide | What it covers |
|---|---|
| [`ksl-utilities-random`](ksl-utilities-random.md) | RNGs, `RVariableIfc`, `StreamProviderIfc`, stream-number conventions |
| [`ksl-utilities-distributions`](ksl-utilities-distributions.md) | The distribution catalog and `CDFIfc` |
| [`ksl-utilities-distributions-fitting`](ksl-utilities-distributions-fitting.md) | PDF / distribution fitting |
| [`ksl-metalog`](ksl-metalog.md) | The metalog family: fitting, elicitation from quantiles, when not to use one |
| [`ksl-mixture`](ksl-mixture.md) *(experimental)* | Fitting a mixture of distributions to multimodal data: the modeler, the five pieces behind it, and how much to trust the component count |
| [`ksl-mixture-tutorial`](ksl-mixture-tutorial.md) *(experimental)* | **Start here for mixtures.** Eight runnable steps on one shipped dataset: why one distribution is not enough, fitting a mixture, choosing k, taking the facade apart, judging the result against a known truth, and asking whether the answer survives resampling |
| [`ksl-utilities-statistic`](ksl-utilities-statistic.md) | `Statistic`, `WeightedStatistic`, `TimeWeighted`, batch-means |
| [`ksl-queueing`](ksl-queueing.md) | Queueing results for verifying a simulation: exact and approximate single-station measures, a load screen before simulating, and a comparison of estimates with analytic values that returns a verdict |

## I/O, reporting, decision analysis

| Guide | What it covers |
|---|---|
| [`ksl-utilities-io`](ksl-utilities-io.md) | The report DSL, CSV / Markdown / HTML output |
| [`ksl-utilities-moda`](ksl-utilities-moda.md) | Multi-objective decision analysis |
| [`ksl-utilities-misc`](ksl-utilities-misc.md) | Remaining `ksl.utilities` subpackages (batched coverage) |

---

## Conventions

- The reference guides follow the same 7-section template; the tutorials are organized by worked case.
- Status banners (e.g. *experimental*) appear near the top when an
  API may change between releases.
- Code snippets are adapted from real, runnable examples under
  `KSLExamples` — the prevailing convention, since the cited file
  compiles on every normal build. A few older guides instead host
  snippets verbatim in a compile-only `doc/` package under a module's
  own `src/test` (e.g. `ksl.modeling.agent.doc`). Either way, a build
  break in the cited source is a guide-doc break.
- Cross-references between guides use plain `ksl-XXX.md` filenames so
  they keep working regardless of where the docs directory lives in
  the rendered output.
