# Guide: `ksl.utilities.moda`

A task-oriented guide to Multiple-Objective Decision Analysis (MODA) in the KSL:
scoring alternatives on several metrics, transforming those scores into values,
and combining them into an overall ranking.

This guide complements two other resources rather than replacing them:

- The **API reference** (Dokka/KDoc) documents every member of every class.
  Use it when you need the exact signature of a method.
- The **[KSL Book](https://rossetti.github.io/KSLBook/)** covers the broader
  simulation-analysis context.

This guide answers *"how do I accomplish X with this package?"* The runnable
examples are adapted from the in-package demo
`KSLCore/.../ksl/utilities/moda/TestModa.kt` and the example demos
`KSLExamples/.../ksl/examples/general/utilities/TestMODAAnalyzer.kt` and
`KSLExamples/.../ksl/examples/general/reporting/MODAReportingDemo.kt`.

---

## 1. What this package is for

`ksl.utilities.moda` implements **Multiple-Objective Decision Analysis** — a
framework for choosing among competing alternatives when there is more than one
objective and the objectives conflict.

The motivating problem: you have several **alternatives** (simulation
configurations, candidate distributions, design options) and several **metrics**
on which to judge them (cost, utilization, system time, goodness-of-fit). The
metrics are measured in different units and pull in different directions —
*bigger is better* for some, *smaller is better* for others. MODA gives you a
principled way to:

1. **Score** each alternative on each metric.
2. **Transform** each raw score onto a common 0–1 *value* scale via a value
   function (so units and directions become comparable).
3. **Weight and combine** the per-metric values into a single overall value per
   alternative, then **rank** them.

It is used inside the KSL itself — `PDFModeler` uses an `AdditiveMODAModel` to
rank candidate distributions — and you can use it directly to compare simulation
experiments.

### How it relates to its neighbors

| Package | Role |
|---|---|
| `ksl.utilities.statistic` | Produces the raw responses/scores that become MODA metrics. |
| `ksl.utilities.distributions.fitting` | A built-in *consumer* of MODA — scores distribution fits. |
| `ksl.utilities.io` (`dbutil`, `report`) | Supplies experiment data and renders MODA results to reports/databases. |
| `ksl.utilities.moda` | **Combines** multi-metric scores into an overall ranking (this package). |

---

## 2. The mental model

Four concepts form a pipeline. Once you see how they chain, the API follows.

```
   Metric (+ direction, domain)
        │  raw measurement
        ▼
   Score  ──ValueFunction──▶  value in [0,1]
                                   │  weighted sum across metrics
                                   ▼
                          overall value per Alternative  ──▶  ranking
```

1. **`Metric` / `MetricIfc`** — one objective. It has a `name`, a `domain`
   (`Interval`), and a `direction` (`BiggerIsBetter` or `SmallerIsBetter`,
   defaulting to smaller-is-better). The metric defines *what* you are measuring
   and *which way is good*.

2. **`Score`** — one alternative's raw measurement on one metric: a `(metric,
   value, valid)` triple.

3. **`ValueFunctionIfc`** — maps a `Score` to a value in [0, 1], normalizing
   units and honoring direction. `LinearValueFunction` is the default;
   `LogisticFunction` is an S-curve alternative.

4. **`MODAModel`** — the engine. It holds the metric→value-function map and the
   alternatives (each a list of `Score`s). `AdditiveMODAModel` is the concrete
   model: it computes each alternative's **overall value as a weighted sum** of
   its per-metric values.

Two consequences worth internalizing:

- **Two layers of input define a model:** first the *metrics and their value
  functions* (`defineMetrics` / the constructor's `metricDefinitions`), then the
  *alternatives and their scores* (`defineAlternatives`). You cannot define
  alternatives before metrics exist.
- **`MODAAnalyzer` is the high-level shortcut** for the common case: comparing
  KSL simulation experiments straight from a `KSLDatabase`, with metrics derived
  from named responses.

---

## 3. Quick start

Build an additive model by hand: two metrics, three alternatives, then rank.

```kotlin
import ksl.utilities.Interval
import ksl.utilities.moda.AdditiveMODAModel
import ksl.utilities.moda.LinearValueFunction
import ksl.utilities.moda.Metric
import ksl.utilities.moda.MetricIfc
import ksl.utilities.moda.Score
import ksl.utilities.moda.ValueFunctionIfc

fun main() {
    // 1) define metrics (what we measure + which direction is good)
    val cost = Metric("Cost", domain = Interval(0.0, 100.0))      // smaller is better (default)
    val throughput = Metric("Throughput", domain = Interval(0.0, 50.0))
    throughput.direction = MetricIfc.Direction.BiggerIsBetter

    // 2) attach a value function to each metric
    val metricDefs: Map<MetricIfc, ValueFunctionIfc> = mapOf(
        cost to LinearValueFunction(),
        throughput to LinearValueFunction()
    )

    // 3) create the additive model (equal weights by default)
    val model = AdditiveMODAModel(metricDefs)

    // 4) define alternatives by their raw scores on each metric
    model.defineAlternatives(
        mapOf(
            "Design A" to listOf(Score(cost, 40.0), Score(throughput, 30.0)),
            "Design B" to listOf(Score(cost, 25.0), Score(throughput, 20.0)),
            "Design C" to listOf(Score(cost, 60.0), Score(throughput, 45.0))
        )
    )

    // 5) read off overall values and rankings
    model.sortedMultiObjectiveValuesByAlternative().forEach { (name, value) ->
        println("%-10s overall value = %.4f".format(name, value))
    }
    println("Top: ${model.topAlternativesByMultiObjectiveValue()}")
}
```

---

## 4. How do I...?

### ...define metrics and their directions?

`Metric` takes a name and a domain; set `direction` when bigger is better.

```kotlin
import ksl.utilities.Interval
import ksl.utilities.moda.Metric
import ksl.utilities.moda.MetricIfc

val utilization = Metric("Utilization", domain = Interval(0.0, 1.0))
utilization.direction = MetricIfc.Direction.BiggerIsBetter   // default is SmallerIsBetter
```

### ...choose a value function?

`LinearValueFunction` maps scores linearly across the metric's domain.
`LogisticFunction` applies an S-shaped transform (useful when extreme values
should saturate).

```kotlin
import ksl.utilities.moda.LinearValueFunction
import ksl.utilities.moda.LogisticFunction

val linear = LinearValueFunction()
val logistic = LogisticFunction(location = 10.0, scale = 2.0)
```

For a fully custom transform, implement the single-method functional interface:

```kotlin
import ksl.utilities.moda.Score
import ksl.utilities.moda.ValueFunctionIfc

val custom = ValueFunctionIfc { score: Score -> /* return value in [0,1] */ score.value / 100.0 }
```

### ...set weights instead of using equal weights?

Pass a `metric -> weight` map to the constructor, or call `assignWeights`. The
model normalizes them. Every weight must be a finite number that is not
negative, and the weights must have a positive total; anything else is refused.
`AdditiveMODAModel.weightsProblem(weights)` says why a set of weights would be
refused (null when it would not), and `areValidWeights` answers yes or no.

```kotlin
import ksl.utilities.moda.AdditiveMODAModel

val model = AdditiveMODAModel(
    metricDefinitions = metricDefs,
    weights = mapOf(cost to 0.7, throughput to 0.3)
)
// or change them later:
model.assignWeights(mapOf(cost to 0.5, throughput to 0.5))
```

To replace the metrics and their weights together, use
`defineMetrics(definitions, weights)`. The inherited `defineMetrics(definitions)`
gives the new metrics equal weights.

### ...add the alternatives to score?

Each alternative is a name mapped to a list of `Score`s — one score per metric.
Metrics must already be defined.

```kotlin
model.defineAlternatives(
    mapOf(
        "Two Workers"   to listOf(Score(cost, 40.0), Score(throughput, 30.0)),
        "Three Workers" to listOf(Score(cost, 55.0), Score(throughput, 42.0))
    )
)
```

### ...get the overall values and the ranking?

```kotlin
val overall: Map<String, Double> = model.multiObjectiveValuesByAlternative()
val sorted: List<Pair<String, Double>> = model.sortedMultiObjectiveValuesByAlternative()
val ranks: Map<String, Int> = model.alternativeRankedByMultiObjectiveValue()
val winners: Set<String> = model.topAlternativesByMultiObjectiveValue()

// the overall value for one alternative
val v = model.multiObjectiveValue("Three Workers")
```

Overall values that agree to within `tiedScoreRelativeTolerance` of the largest
of them tie: they share a rank (1, 1, 3), `topAlternativesByMultiObjectiveValue`
returns every one of them, and the sorted list gives them in name order. An
overall value that is not a number sorts last.

### ...choose how tied alternatives are ranked?

Ties are judged once, the same way for every ranking method. On each metric,
alternatives whose scores lie within `tiedScoreRelativeTolerance` of the
metric's scale of the best of them, or whose values are equal, tie; an
alternative whose score or value is not a number ranks last. The ranking method
only says what rank tied alternatives get:

| Method | Two alternatives tied for first, then one more |
|---|---|
| `Competition` (the default) | 1, 1, 3 |
| `Fractional` | 1.5, 1.5, 3 |
| `Dense` | 1, 1, 2 |
| `Ordinal` | 1, 2, 3, in the order the alternatives were declared |

Set `defaultRankingMethod` on the model, or pass a method to the functions that
take one. First-rank counts and rank frequency tables are always counted from
competition ranks, so they stay whole numbers under every method; average ranks
are the means of the chosen method's ranks.

```kotlin
import ksl.utilities.statistic.Statistic

model.defaultRankingMethod = Statistic.Companion.Ranking.Fractional
val averages = model.alternativeAverageRanking()
```

### ...inspect the intermediate scores, values, and ranks as data frames?

`MODAModel` exposes the whole computation as Kotlin DataFrames.

```kotlin
val scoresDf  = model.alternativeScoresAsDataFrame("Alternatives")   // raw scores
val valuesDf  = model.alternativeValuesAsDataFrame("Alternatives")   // transformed values
val ranksDf   = model.alternativeRanksAsDataFrame()                  // per-metric ranks
val resultsDf = model.alternativeResultsAsDataFrame("Alternatives")  // combined
println(scoresDf)
```

### ...rank by first-place finishes instead of overall value?

Besides the weighted-value ranking, the model can rank by how often an
alternative comes first across metrics. An alternative tied for first on a
metric counts it, so the counts can add up to more than the number of metrics,
and the ranking method does not change them.

```kotlin
val firstRankCounts = model.alternativeFirstRankCounts()
val byFirstRank: Set<String> = model.topAlternativesByFirstRankCounts()
```

### ...compare KSL simulation experiments directly (the high-level path)?

`MODAAnalyzer` builds and runs a per-replication MODA analysis straight from
within-replication data captured in a `KSLDatabase`. Describe each response with
a `MODAAnalyzerData` entry.

```kotlin
import ksl.utilities.Interval
import ksl.utilities.io.dbutil.KSLDatabaseObserver
import ksl.utilities.moda.MODAAnalyzer
import ksl.utilities.moda.MODAAnalyzerData
import ksl.utilities.moda.MetricIfc
import ksl.simulation.Model

// run two experiments, capturing results to a KSLDatabase
val model = Model("MODA Analyzer Testing")
model.numberOfReplications = 10
val dbObserver = KSLDatabaseObserver(model)
val db = dbObserver.db
// ... configure and simulate the alternatives, naming each experiment ...

val alternativeNames = setOf("Two Workers", "Three Workers")
val responseDefinitions = setOf(
    MODAAnalyzerData("Worker Utilization", MetricIfc.Direction.BiggerIsBetter, domain = Interval(0.0, 1.0)),
    MODAAnalyzerData("System Time"),            // smaller is better, default value function
    MODAAnalyzerData("Total Processing Time")
)

val analyzer = MODAAnalyzer(alternativeNames, responseDefinitions, db.withinRepViewData())
analyzer.analyze()
analyzer.resultsAsDatabase("MODA_Analyzer_Results.db")   // persist results
```

Every alternative is scored on the same replications. When the experiments were
run for different numbers of replications, the analyzer scores each one on its
first n replications, where n is the fewest among them, so replications with the
same number stay paired; `analyzer.replicationsScored` gives n. At least two are
needed.

A response's domain may leave a limit open (infinite, or plus or minus
`Double.MAX_VALUE`; the default domain is zero to `Double.MAX_VALUE`). The
analyzer fills an open limit from the data it scores, by the same rule a model
uses to fit domains, and keeps every limit that was declared. Data that lies
beyond a declared limit is refused when the analyzer is built, since a declared
limit is a statement about the response: a response that can be negative needs a
declared lower limit below its data. Check before building:

```kotlin
val problems = MODAAnalyzer.domainProblems(alternativeNames, responseDefinitions, db.withinRepViewData())
problems.forEach { (response, reason) -> println("$response: $reason") }
```

A value that is not a finite number is left out of the domain and scored as the
metric's worst score.

### ...keep a result after the model has moved on?

`ModaSnapshot.of(model)` takes a complete, immutable record of an evaluated study.
It is the right thing to hold onto: a model can be given new alternatives, which
refits its domains and changes everything it reports, and none of that reaches a
snapshot already taken.

```kotlin
import ksl.utilities.moda.ModaSnapshot

val snapshot = ModaSnapshot.of(model)
snapshot.primaryRecommendation        // the alternative this study points to
snapshot.recommendationOrder          // best first
snapshot.overallValues                // per alternative
snapshot.metrics                      // declared and effective domains, weights, units
snapshot.warnings                     // typed, each naming the metric it concerns

// A result can be written without the model that produced it.
snapshot.resultsAsDatabase("StudyResults")
```

Each metric record carries both the domain you declared and the one the values
were actually computed over, because reporting only the first leaves the values
unexplained and reporting only the second hides that any fitting happened.

### ...see what the model did, and what it could not do?

Three questions, three answers:

```kotlin
// 1. What did it warn about?
for (w in model.warnings) {
    when (w) {
        is ModaWarning.TiedScores -> "metric ${w.metric} cannot separate anything"
        is ModaWarning.DomainNotApplied -> "a fitted domain for ${w.metric} was refused"
        is ModaWarning.DegenerateDomain -> "a fitted domain for ${w.metric} had no width"
    }
}

// 2. What did it not take in?
val result = model.defineAlternativesReporting(scores)
result.accepted            // names now held by the model
result.rejected            // one entry per alternative left out, with the reason

// 3. What range did it evaluate against?
model.effectiveDomainOf(metric)
```

### ...ask how much the recommendation depends on the weights?

A weight in an additive model is a scaling constant tied to a range, not a
statement of importance in the abstract, so "how sure are we about this weight?"
is a fair question to put to a study. `ModaSensitivity` answers it by finding the
weight at which the recommendation would change.

```kotlin
import ksl.utilities.moda.ModaSensitivity

val sensitivity = ModaSensitivity(snapshot)

// The weight the recommendation hangs on most, if any.
sensitivity.mostCriticalMetric()?.let { flip ->
    println("${flip.metric}: at ${flip.currentWeight}, ${flip.displacedBy} takes over " +
            "at ${flip.criticalWeight} -- a margin of ${flip.margin}")
}

// Or ask about one metric, or trace the whole curve.
sensitivity.flipPointsForWinner("Cost")
sensitivity.weightSweep("Cost")          // SweepPoint: weight, overallValues, winner
```

A small margin means the recommendation rests on a weight the decision maker may
not have felt strongly about, which is worth reporting alongside the answer.

Flip points describe changes of the weighted-value recommendation. A snapshot
taken with `AggregationMethod.FIRST_RANK_COUNT` recommends by counts, which the
weights do not decide, so `flipPointsForWinner` and `mostCriticalMetric` refuse
it; `canFindFlipPoints()` says which case applies. The sweep and the crossings
between alternatives still work. Overall values that tie are resolved by name,
as the snapshot resolves them.

### ...report MODA results?

`AdditiveMODAModel` integrates with the `ksl.utilities.io.report` DSL via
`toReport(...)`, which renders to browser/HTML/Markdown.

```kotlin
import ksl.utilities.io.report.extensions.toReport
import ksl.utilities.io.report.showInBrowser
import ksl.utilities.io.report.writeHtml
import ksl.utilities.io.report.writeMarkdown

model.toReport("MODA Evaluation").showInBrowser()
model.toReport("MODA Evaluation").writeHtml()
model.toReport("MODA Evaluation").writeMarkdown()
```

### ...where do the scores come from in practice?

A common pattern (used by `PDFModeler`) is to let another component produce the
evaluation model for you. `PDFModeler.evaluateScoringResults(...)` returns a
ready-built `AdditiveMODAModel` whose alternatives are candidate distributions:

```kotlin
import ksl.utilities.distributions.fitting.PDFModeler
import ksl.utilities.random.rvariable.ExponentialRV

val data = ExponentialRV(10.0).sample(1000)
val modeler = PDFModeler(data)
val model = modeler.estimateAndEvaluateScores().evaluationModel  // an AdditiveMODAModel
println(model.alternativeValuesAsDataFrame("Distributions"))
```

---

## 5. The key types at a glance

For full member lists, see the Dokka API reference. This is the orientation map.

| Type | Role |
|---|---|
| `MetricIfc` / `Metric` | One objective: `name`, `domain`, `direction` (`BiggerIsBetter`/`SmallerIsBetter`). |
| `Score` | An alternative's raw value on a metric: `(metric, value, valid)`. |
| `ValueFunctionIfc` | Maps a `Score` to a [0,1] value. Functional interface — easy to customize. |
| `LinearValueFunction` | The default linear score→value transform. |
| `LogisticFunction` | An S-curve value function (`location`, `scale`). |
| `MultiAttributeValueFunctionIfc` | The contract for combining per-metric values into an overall value. |
| `MODAModel` | Abstract engine: holds metrics + alternatives; exposes scores/values/ranks as data frames. |
| `AdditiveMODAModel` | Concrete model: overall value = weighted sum of per-metric values. |
| `MODAAnalyzer` | High-level driver: per-replication MODA over `KSLDatabase` experiment data. |
| `MODAAnalyzerData` | Describes one response for `MODAAnalyzer` (`responseName`, `direction`, `weight`, `valueFunction`, `domain`). |
| `ModaSnapshot` | A complete, immutable result: recommendation, values, ranks, metric records, warnings. Survives the model. |
| `MetricRecord` | One metric within a snapshot — declared *and* effective domain, weight, units, whether it was rescaled or tied. |
| `ModaWarning` | Something worth reporting, naming its metric: `TiedScores`, `DomainNotApplied`, `DegenerateDomain`. Not errors. |
| `AlternativeDefinitionResult` | What `defineAlternativesReporting` returns: what was accepted, and why anything was not. |
| `ModaSensitivity` | How far a weight must move before the recommendation changes (`flipPoints`, `overallValuesAt`, `winnerAt`). |
| `ElicitationRecord` | Weights obtained by swing elicitation, with the ranges they were given against, so a later range change can be detected. |

---

## 6. Gotchas and best practices

- **Define metrics before alternatives.** `defineAlternatives` throws if no
  metrics have been defined — the metric→value-function map must exist first
  (via the constructor or `defineMetrics`).

- **Get the direction right.** The default is `SmallerIsBetter`. For
  utilization, throughput, or goodness-of-fit correlations, set
  `direction = BiggerIsBetter`, or the ranking will be inverted.

- **Each alternative needs a score for each metric, or it is left out.** An
  alternative missing a metric, or scoring one twice, cannot be compared with one
  scored on all of them, so the model does not take it in. It is simply absent
  from the results, which looks the same as never having been offered — use
  `defineAlternativesReporting` instead of `defineAlternatives` when you want to
  be told what was left out and why.

- **Domains matter for linear value functions, and the fitted domain is not the
  declared one.** `LinearValueFunction` scales a score across the metric's domain.
  By default the model fits that domain to the scores the alternatives realized,
  so the value function discriminates over the range that matters
  (`allowRescalingByMetrics` in `defineAlternatives`; pass `false` for fixed,
  externally-meaningful scales).

  Fitting does **not** modify your metric. Ask the model what it used:

  ```kotlin
  model.defineAlternatives(scores)
  val used = model.effectiveDomainOf(cost)   // what the values were computed over
  val declared = cost.domain                 // unchanged, still what you declared
  if (model.wasRescaled(cost)) { /* the two differ */ }
  ```

  A fitted domain is held within the limits the metric declared — a utilization
  declared over zero to one is never fitted past one — and the room left around
  the realized scores is a share of their spread, 1/(n − 1) for n scores, capped
  by `MODAModel.maximumDomainMarginFraction`. Fitted limits are not rounded, so a
  response measured in fractions keeps its scale.

- **A metric everything ties on cannot separate anything.** Where every
  alternative scores the same on a metric, it adds the same amount to every
  overall value and counts as a first rank for every alternative. Under the
  Competition, Fractional and Dense methods it gives every alternative the same
  rank, which shifts average ranks without reordering them; under Ordinal it ranks
  them in the order they were declared. When the model fits that metric's domain,
  a `ModaWarning.TiedScores` names the metric; `MetricRecord.hadTiedScores`
  records the tie on a snapshot whether or not the domain was fitted.

- **Metric names must be unique.** Two metrics sharing a name are two metrics in
  the model but one name in every report, data frame and database row, so
  `defineMetrics` refuses them rather than producing results that cannot be read.

- **Weights are normalized.** You can pass un-normalized weights; the additive
  model normalizes them. Equal weights are the default. A weight that is not a
  finite number, or is negative, is refused, as are weights whose total is zero.

- **Two ranking notions exist.** Overall weighted value
  (`topAlternativesByMultiObjectiveValue`) and first-rank frequency
  (`topAlternativesByFirstRankCounts`) can disagree — choose the one that matches
  your decision rule, or report both. A snapshot's `bestAlternatives` gives the
  best group under the aggregation it was taken with.

- **`MODAAnalyzer` needs simulation data.** It consumes
  `KSLDatabase.withinRepViewData()`, so capture results with a
  `KSLDatabaseObserver` and run your experiments first.

---

## 7. See also

- **The data being scored:** `ksl.utilities.statistic` responses and
  `ksl.utilities.distributions.fitting` (which builds an `AdditiveMODAModel`
  internally via `PDFModeler.evaluateScoringResults`).
- **Experiment data & reporting:** `ksl.utilities.io.dbutil`
  (`KSLDatabase`/`KSLDatabaseObserver`) and `ksl.utilities.io.report`
  (`toReport`, `writeHtml`, `writeMarkdown`).
- **Runnable examples:** `ksl/utilities/moda/TestModa.kt` (in `KSLCore`),
  `TestMODAAnalyzer.kt` and `MODAReportingDemo.kt` (in `KSLExamples`).
- **Theory and workflow:** the [KSL Book](https://rossetti.github.io/KSLBook/).
