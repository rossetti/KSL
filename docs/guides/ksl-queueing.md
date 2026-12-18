# Guide: queueing results for verifying a simulation

**Package:** `ksl.utilities.queueing`

Runnable examples live in `KSLExamples/src/main/kotlin/ksl/examples/general/utilities/queueing/`:

| Example | What it shows | Run it with |
|---|---|---|
| `QueueingCalculatorExample` | A two-server pharmacy as M/M/c, with a limited waiting room, with less variable service, and staffed for a target chance of waiting | `:KSLExamples:queueingCalculator` |
| `LoadScreenExample` | Screening a four-station clinic before simulating it | `:KSLExamples:loadScreen` |
| `VerifyMMcExample` | Judging an M/M/2 simulation against the calculator: few replications, many with a warm-up, and a short run with none | `:KSLExamples:verifyMMc` |
| `GGcApproximationDemo` | Whitt's G/G/c approximation for one server | `:KSLExamples:ggcApproximationDemo` |

---

## 1. What this package is for

Before trusting a simulation model you check it against something you know. For a queueing
station, what you know is often a formula: the M/M/c waiting time, the Erlang loss probability,
an approximation for general times. This package gives three things for that check:

- **A calculator** of steady-state measures for single stations: seven exact models and three
  approximations. Each states the conditions it checked and the assumptions it makes, and each
  measure says whether it is exact or approximate. One more model, the infinite-server station
  under an arrival rate that changes over the day, gives its measures as functions of time.
- **A load screen** for a set of stations before simulating: which are heavily loaded (so need a
  long warm-up) and which are at or above capacity (so have no steady state to estimate).
- **A comparison** of a simulation estimate with an analytic value that returns a verdict:
  agrees, disagrees, cannot judge, or transient. It tests against a tolerance you name, so it
  can say the model agrees, not only that it failed to find a difference.

**When not to use it.** The formulas are for single stations in steady state under their stated
assumptions. A network's flows are not solved for you; time-varying arrivals (except at an
infinite-server station), priorities, balking and the like are outside every model here. A formula that does not match the system is
no oracle, and a verdict against it means nothing.

---

## 2. The mental model

Every station takes an arrival rate λ and a mean service time E[S], plus what its model needs
(servers, capacity, population, squared coefficients of variation). It gives the measures of
`QueueingMeasure`: L, Lq, W, Wq, the number busy B, utilization, the effective arrival rate, the
offered load, and where the model gives them P(wait) and P(loss).

| Model | Notation | Kind |
|---|---|---|
| `MM1Queue` | M/M/1 | exact |
| `MMcQueue` | M/M/c | exact |
| `MMcKQueue` | M/M/c/K | exact |
| `ErlangLossQueue` | M/G/c/c | exact (insensitive to the service distribution) |
| `MGInfinityQueue` | M/G/∞ | exact |
| `MG1Queue` | M/G/1 (Pollaczek-Khinchine) | exact |
| `FiniteSourceQueue` | M/M/c/K/K | exact |
| `KingmanGG1Queue` | G/G/1 (Kingman) | approximation |
| `AllenCunneenGGcQueue` | G/G/c (Allen-Cunneen) | approximation |
| `WhittGGcQueue` | G/G/c (Whitt) | approximation |

In an approximation only the waits and the measures that follow from them are approximate; the
utilization, the number busy and the loads are exact, and `kindOf(measure)` says which is which.

One model is outside this pattern. `MtGInfinityQueue` (Mt/G/∞) takes an arrival rate that is
constant on each period of a `PiecewiseConstantRateFunction` and a service distribution, starts
empty at time 0, and gives exact values that depend on time: the expected number present at a
time, its distribution, and the average number over a window of time.

A station that needs a condition (utilization below 1, capacity at least the servers) refuses
inputs that break it, and its companion has the check, so you can test first:
`MMcQueue.isStable(λ, E[S], c)`, `MMcKQueue.isValid(...)`, `GGApproximation.isStable(...)`,
`ErlangFunctions.isErlangCDefined(c, load)`.

The comparison takes a `SimulationEstimate` (average, standard deviation, replications), an
`AnalyticValue` (value, kind, relaxation time) and a `RunContext` (run length, warm-up). Its
tolerance D is δ|v| for an exact value (δ = 5% by default) and b|v| for an approximation (b = 10%
by default). Then, in order:

1. fewer than two replications: **cannot judge**;
2. a run that cannot represent steady state, judged from the station's relaxation time τ (the
   run after warm-up shorter than τ, or a warm-up under 3τ and a run under 4τ/δ): **transient**;
3. the confidence interval inside v ± D: **agrees**;
4. the interval entirely outside v ± D: **disagrees**;
5. otherwise **cannot judge**, with the replications that would decide.

A time-dependent value (from `MtGInfinityQueue`) carries the window of time it averages over. The
transient rule does not apply to it, since the start-up is what it describes; instead the run must
measure that window, with its warm-up at the window's start and its length at the window's end,
or the comparison refuses it. `AnalyticValue.isMeasuredBy(run)` is the check.

---

## 3. Quick start

The calculator:

```kotlin
val pharmacy = MMcQueue(arrivalRate = 12.0, meanServiceTime = 8.0 / 60.0, numServers = 2)
println(pharmacy.summary())
println(pharmacy.expectedTimeInSystem)
```

The M/M/2 pharmacy has L = 4.444, Wq = 0.237 hours, and P(wait) = 0.711.

The comparison, given the across-replication statistic of a response:

```kotlin
val result = AnalyticComparison.compare(
    SimulationEstimate.of(systemTime),
    AnalyticValue.of(pharmacy, QueueingMeasure.TIME_IN_SYSTEM),
    RunContext(lengthOfReplication = 10_000.0, warmUpLength = 1_000.0)
)
println(result.verdict)
println(result.summary())
```

---

## 4. How do I...?

### ...check whether a model applies before building it?

```kotlin
if (MMcQueue.isStable(12.0, 8.0 / 60.0, 1)) {
    println(MMcQueue(12.0, 8.0 / 60.0, 1).expectedWaitInQueue)
} else {
    println("one pharmacist cannot keep up: utilization ${12.0 * 8.0 / 60.0}")
}
```

### ...model a limited waiting room?

```kotlin
val limited = MMcKQueue(12.0, 8.0 / 60.0, numServers = 2, capacity = 6)
println(limited.probabilityOfLoss)
println(12.0 * limited.probabilityOfLoss)
```

With room for six, 7.6% of customers are turned away, about 0.91 an hour. Little's law uses the
effective arrival rate, `effectiveArrivalRate`, which excludes them.

### ...use an approximation when the times are not exponential?

```kotlin
val whitt = WhittGGcQueue(12.0, 8.0 / 60.0, numServers = 2, arrivalSCV = 1.0, serviceSCV = 0.5)
println(whitt.expectedWaitInQueue)
println(whitt.kindOf(QueueingMeasure.WAIT_IN_QUEUE))
```

A squared coefficient of variation (SCV) is the variance over the squared mean: 1 for exponential
times, 0 for constant ones.

### ...find the fewest servers for a target chance of waiting?

```kotlin
val load = 12.0 * 8.0 / 60.0
println(ErlangFunctions.minServers(load, 0.2))
println(ErlangFunctions.squareRootStaffing(load, 0.2))
```

`minServers` searches Erlang C and gives 4 here. `squareRootStaffing` is the Halfin-Whitt rule of
thumb, good for large loads; at a load of 1.6 it gives 3, too few.

### ...get the probability of a number in the system?

```kotlin
val pharmacy = MMcQueue(12.0, 8.0 / 60.0, 2)
val pNone = pharmacy.probabilityOfN(0)
val pMoreThanFour = 1.0 - (0..4).sumOf { pharmacy.probabilityOfN(it) }
```

The exact models other than M/G/1 implement `StateProbabilitiesIfc`.

### ...get the expected occupancy over a day when the arrival rate changes?

```kotlin
val day = PiecewiseConstantRateFunction(doubleArrayOf(2.0, 3.0, 3.0), doubleArrayOf(5.0, 15.0, 8.0))
val clinic = MtGInfinityQueue(day, Lognormal(1.5, 2.0), lastRate = 0.0)
println(clinic.expectedNumberInSystem(5.0))
println(clinic.timeAverageNumberInSystem(1.0, 8.0))
val value = AnalyticValue.timeAverageOf(clinic, 1.0, 8.0)
val outcome = AnalyticComparison.compare(SimulationEstimate.of(numberInSystem), value, RunContext(8.0, 1.0))
```

Patients arrive at 5, 15 and 8 an hour over three periods of an 8-hour day, each stays a lognormal
time of mean 1.5 hours, and no one arrives after the day (`lastRate = 0.0`; the default, NaN,
repeats the pattern, as the NHPP generators do). Every patient has a room, so the number present is
Poisson at every time with mean m(t). The occupancy climbs through the busy period and is about
20.5 when it ends at hour 5, short of the 22.5 that 15 an hour would settle at. Its average from
hour 1 to hour 8 is about 14.0, the value a simulation's time-weighted number in the system
estimates when it starts empty at time 0, warms up for 1 hour and runs for 8. Exponential and
constant service are exact formulas; any other continuous distribution is integrated from its
CDF.

### ...screen a network's stations before simulating?

```kotlin
val screen = LoadScreen(heavyThreshold = 0.9).screen(
    listOf(
        StationLoad("Registration", arrivalRate = 1.0 / 6.0, meanServiceTime = 4.0, capacity = 1.0),
        StationLoad("Nurse", arrivalRate = 1.0 / 6.0, meanServiceTime = 8.4, capacity = 1.5),
        StationLoad("Lab", arrivalRate = 0.3 / 6.0, meanServiceTime = 21.0, capacity = 1.0)
    )
)
println(screen.summary())
println(screen.atOrAboveCapacity.map { it.station.name })
```

The arrival rates are what reaches each station, which you work out from the routing; a capacity
that follows a schedule is given as its time average. In the clinic example the lab, at a
utilization of 1.05, is at capacity, and the nurse and doctor are heavy.

### ...judge several measures at once?

```kotlin
val report = AnalyticComparison.compareAll(
    listOf(
        ComparisonCheck(SimulationEstimate.of(systemTime), AnalyticValue.of(pharmacy, QueueingMeasure.TIME_IN_SYSTEM), run),
        ComparisonCheck(SimulationEstimate.of(timeInQ), AnalyticValue.of(pharmacy, QueueingMeasure.WAIT_IN_QUEUE), run)
    )
)
println(report.summary())
```

The report gives each verdict at the chosen level and at the Bonferroni level for the family side
by side, and how many disagreements to expect by chance when every value is right.

### ...use my own tolerance or value?

```kotlin
val strict = ComparisonOptions(level = 0.99, detectableDifference = 0.02)
val bound = AnalyticValue(5.0, ValueKind.BOUND, BoundSide.UPPER, source = "my bound on W")
val outcome = AnalyticComparison.compare(SimulationEstimate.of(systemTime), bound, run, strict)
```

An upper bound agrees when the interval lies below v + D, a lower bound when it lies above
v − D. An approximation can carry its own relative band, `AnalyticValue(..., band = 0.2)`.

---

## 5. The key types at a glance

| Type | Role |
|---|---|
| `QueueingStationIfc` | A station's measures, notation, kind, conditions, assumptions, relaxation time and `summary()` |
| `StateProbabilitiesIfc` | `probabilityOfN(n)` for the models that give the state distribution |
| `QueueingMeasure` | The measures, each with a symbol and a description |
| `ValueKind`, `BoundSide` | Exact steady-state value, exact time-dependent value, approximation, or bound (and its side) |
| `MtGInfinityQueue` | The infinite-server station under a piecewise-constant arrival rate: m(t), Pn at a time, arrivals and the average number over a window |
| `ErlangFunctions` | `erlangB`, `erlangC`, `isErlangCDefined`, `minServers`, `squareRootStaffing` |
| `GGApproximation` | The base of the three approximations, with their shared stability check |
| `StationLoad`, `LoadScreen`, `LoadScreenResult` | The load screen's input, the screen, and its findings |
| `SimulationEstimate`, `AnalyticValue`, `TimeWindow`, `RunContext`, `ComparisonOptions` | The comparison's inputs |
| `AnalyticComparison` | `compare` and `compareAll` |
| `ComparisonResult`, `ComparisonReport`, `Verdict` | The comparison's outputs |

---

## 6. Gotchas and best practices

- **Containment is not agreement.** "The interval contains the value" is what many people check.
  A short run's wide interval contains almost anything, and a long run's narrow one excludes a
  value off by a difference too small to matter. The comparison reports containment beside its
  verdict, and the two can differ either way.
- **A cannot-judge verdict is an answer.** It says the run cannot tell agreement from a difference
  of the tolerance. Run the replications it suggests, or accept a wider tolerance; do not read it
  as agreement.
- **Name the tolerance before running.** Choosing δ after seeing the result makes any verdict
  available.
- **Steady-state values need a steady-state run.** A station near capacity takes a long time to
  settle; its relaxation time grows as 1/(1 − √ρ)². Without a warm-up a short run is judged
  transient, because its average is biased toward the empty start. Without a relaxation time
  (M/M/c/K, M/G/∞, the loss and finite-source models), give a warm-up you chose by other means.
- **A time-dependent value needs the run that matches it.** `MtGInfinityQueue` starts empty at
  time 0, where the rate function starts, so the simulation must too, with the same rate function
  and the same choice after its range. The value is an average over its window: compare it with
  the time-weighted number in the system, from a run whose warm-up and length are the window's ends.
- **Measured inputs are not known inputs.** When λ, E[S] or an SCV are estimated from the same run,
  their error is not in the tolerance; set `RunContext(inputsMeasured = true)` and the result
  says so.
- **Utilization does not rank waits.** A station at 0.85 with very variable service can have a
  longer wait than one at 0.9 with constant service; the load screen says so in its summary.
- **Many checks make chance disagreements.** At 95%, about one check in forty disagrees by chance
  when every value is right. Read the Bonferroni column before hunting for a fault.
- **The approximations are not oracles for small differences.** Their error depends on the
  coefficients of variation and the load; a 10% band is a guide, not a guarantee.
- **Where a printed formula differs from the calculator**, check the formula: the KSL book's
  queueing appendix has known errors that the calculator does not repeat.
- **`GGcWhittApproximation` has moved.** The class in `ksl.utilities.misc` is deprecated and
  delegates to `WhittGGcQueue`, which takes an arrival rate where the old class took a mean time
  between arrivals. Its `erlangC` now refuses a load at or above the number of servers, where it
  used to return a value that is not a probability.

---

## 7. See also

- [`ksl-station`](ksl-station.md) — stations and networks to model the systems these formulas
  describe.
- [`ksl-utilities-statistic`](ksl-utilities-statistic.md) — `Statistic` and the sample-size
  estimate the comparison uses.
- [`ksl-modeling`](ksl-modeling.md) — `Response` and `TWResponse`, whose across-replication
  statistics feed `SimulationEstimate.of`.
- Gross, Shortle, Thompson and Harris, *Fundamentals of Queueing Theory*, for the exact models;
  Whitt, "Approximations for the GI/G/m queue" (1993), for the G/G/c approximation.
