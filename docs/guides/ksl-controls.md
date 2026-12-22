# Guide: `ksl.controls`

A task-oriented guide to the KSL's **control** system: exposing model parameters
as named, externally-settable values that can be read, written, validated, and
serialized without touching the model classes directly.

This guide complements two other resources rather than replacing them:

- The **API reference** (Dokka/KDoc) documents every member of every class.
- The **[KSL Book](https://rossetti.github.io/KSLBook/)** covers the broader
  experimentation context.

This guide answers *"how do I accomplish X with this package?"* The runnable
examples are adapted from
`KSLTestModels/.../general/controls/VanControlsDemo.kt`.

> **Scope.** This guide covers the control-annotation system in the top-level
> `ksl.controls` package. The **`ksl.controls.experiments`** subpackage
> (factorial designs, scenarios, designed experiments) builds on controls and is
> covered in a separate guide.

---

## 1. What this package is for

`ksl.controls` lets you mark selected properties of your model elements as
**controls** — named parameters that external code can discover and set at run
time. This decouples *who runs the model* from *how the model is built*: an
optimization routine, a designed experiment, a batch runner, or a GUI can change
"the number of workers" or "the service rate" by name, without referencing your
classes or recompiling.

The payoff: you annotate a setter once, and the parameter becomes addressable as
a key like `"PWC.numWorkers"`, settable from a `Map`, from JSON, or
programmatically — with bounds-checking and validation handled for you.

### Three families of control

| Family | Annotation | Value type | For... |
|---|---|---|---|
| **Numeric** | `@KSLControl` | `Double` (covers Int, Long, Short, Byte, Boolean too) | Numeric and boolean parameters. |
| **String** | `@KSLStringControl` | `String` | Categorical/text parameters, optionally constrained to allowed values. |
| **JSON** | `@KSLJsonControl` | JSON `String` | Structured parameters (`List`, `Map`) via kotlinx.serialization. |

### How it relates to its neighbors

| Package | Role |
|---|---|
| `ksl.simulation` | Source of controls — `model.controls()` extracts them from the element tree. |
| `ksl.modeling.*` | Where you place the annotated properties (on your `ModelElement`s). |
| `ksl.controls.experiments` | Designed experiments / scenarios that *drive* controls (separate guide). |
| `ksl.utilities.io.report` | Renders control reports (`toReport`, `controlsReport`). |

---

## 2. The mental model

The whole system is one short pipeline:

```
@set:KSLControl on a `var` setter        (1) declare
        │
        ▼
model.controls()  ──▶  Controls           (2) extract  (reflection over the element tree)
        │
        ▼
controls.control("Element.property")      (3) address by key
        │   control.value = ...
        ▼
writes through to the model element property   (4) apply (with bounds/validation)
```

1. **Declare.** Put the annotation on a **property setter** (`@set:KSLControl`)
   of a `var` in your `ModelElement`. Only annotated setters become controls.
2. **Extract.** `model.controls()` reflects over the entire model-element tree
   and returns a `Controls` collection of everything annotated.
3. **Address.** Each control has a **key** of the form
   `"<elementName>.<propertyName>"` (e.g. `"PWC.numWorkers"`,
   `"Van_1.numSeats"`). You look controls up by key.
4. **Apply.** Setting `control.value` writes through to the real property —
   clamped to declared bounds (numeric) or validated against allowed values
   (string), throwing `ControlUpdateException` on an invalid set.

Three things follow from this design:

- **Controls are a view, not a copy.** Writing a control mutates the live model
  element. Extract `controls()` after the tree is built.
- **Everything is a `Double` for numeric controls** — including booleans, by the
  `1.0`/`0.0` convention. Bounds are enforced by clamping.
- **The three families are addressed separately** — numeric via `control(key)`,
  string via `stringControl(key)`, JSON via `jsonControl(key)` — and each has its
  own `size`, key set, map setter, and JSON I/O.

---

## 3. Quick start

Annotate a parameter, then discover and set it through `Controls`.

```kotlin
import ksl.controls.ControlType
import ksl.controls.KSLControl
import ksl.simulation.Model
import ksl.simulation.ModelElement

class PalletWorkCenter(parent: ModelElement, name: String? = null) :
    ModelElement(parent, name) {

    @set:KSLControl(controlType = ControlType.INTEGER, lowerBound = 1.0)
    var numWorkers: Int = 2
        set(value) {
            require(value >= 1) { "The number of workers must be >= 1" }
            field = value
        }
}

fun main() {
    val model = Model("Pallet Model")
    val pwc = PalletWorkCenter(model, name = "PWC")

    val controls = model.controls()                 // extract all controls

    controls.controlKeys().forEach(::println)       // e.g. "PWC.numWorkers"

    val c = controls.control("PWC.numWorkers")!!     // look up by key
    c.value = 3.0                                    // writes through to the property
    println("num workers = ${pwc.numWorkers}")       // 3
}
```

---

## 4. How do I...?

### ...expose a numeric (or boolean) parameter as a control?

Annotate the `var`'s setter with `@set:KSLControl`, giving the `controlType` and
(optionally) bounds, a name, and a comment.

```kotlin
@set:KSLControl(
    controlType = ControlType.INTEGER,
    name        = "numberOfSeats",     // optional; defaults to the property name
    lowerBound  = 1.0,
    upperBound  = 18.0,
    comment     = "0 seats == autonomous?"
)
var numSeats: Int = 3

@set:KSLControl(controlType = ControlType.DOUBLE)
var price: Double = 1.2345

@set:KSLControl(controlType = ControlType.BOOLEAN)
var isStickShift: Boolean = true
```

`ControlType` values: `DOUBLE`, `INTEGER`, `LONG`, `FLOAT`, `SHORT`, `BYTE`,
`BOOLEAN`.

### ...expose a string or structured (JSON) parameter?

```kotlin
// constrained string control
@set:KSLStringControl(allowedValues = ["GASOLINE", "DIESEL", "ELECTRIC", "HYBRID"])
var fuelType: String = "GASOLINE"

// unconstrained string control
@set:KSLStringControl(comment = "Exterior paint colour")
var colour: String = "WHITE"

// JSON controls for List / Map valued properties
@set:KSLJsonControl(comment = "Gross weight per axle in kg")
var axleWeights: List<Double> = listOf(4500.0, 6000.0, 6000.0)
```

#### The shape a string control usually takes in practice

The `Van` above is a teaching fixture: its `fuelType` really is a `String`. Most string
controls in the KSL itself are not. They are **name adapters** over a property whose real
type is an object or an enum, added so a scenario, a designed experiment or a GUI can
choose a policy by name without holding the policy object or importing its class:

```kotlin
@set:KSLStringControl(
    allowedValues = ["Closest", "Furthest", "LeastUsed", "Cyclical"],
    comment = "Which idle transporter of the pool is sent to a pickup"
)
override var allocationRuleName: String
    get() = nameOfTransporterAllocationRule(allocationRule) ?: allocationRule.toString()
    set(value) {
        allocationRule = createTransporterAllocationRule(value)
    }
```

Three things about that shape are worth copying:

- **The typed property stays.** `allocationRule` is still there and is still how a model
  written in Kotlin sets the rule. The adapter adds a control surface; it does not become
  the API.
- **The getter never throws.** A rule that no name stands for — one constructed with a
  stream or a location, say — is reported through its own `toString`. Reading a control is
  a question, and a question about a state the name set cannot express should answer
  honestly rather than fail.
- **`allowedValues` lists only the values a name fully defines.** A policy that is
  constituted by its numbers — a batch of two with a five-minute cap is a different policy
  from a batch of ten with a one-minute cap, not the same policy tuned differently — gets
  no name, because a name standing for one would let a study vary the label while silently
  freezing the number.

The library's own string controls, all of this shape, are worth reading as worked
examples:

| Property | On | Chooses |
|---|---|---|
| `allocationRuleName` | `GuidedTransporterPool` | Which idle transporter is sent to a pickup |
| `idleDispositionRuleName` | `GuidedTransporterPool` | Where a released transporter waits |
| `zoneContentionRuleName` | `GuidedPathSpace` | Which waiting transporter is let into a freed zone |
| `arbiterName` | `ZoneCrossing` | The crossing's admission discipline |
| `assignmentPolicyName` | `Dispatcher` | How a fleet task is assigned to a vehicle |
| `loadFormingOptionName` | `DemandLoadBuilder` | The automatic load-formation strategy |

**Not everything numeric is a control, and that is deliberate.** A vehicle's
`lengthInZones`, `loadCapacity` and `physicalLength` are constructor `val`s and are not
sweepable. Widening them would need an `isNotRunning` guard and, more to the point, an
answer to what a mid-study change to a vehicle's *size* means for the zones it is
standing on at that instant. Until that has an answer, these stay construction-time
facts: vary them by building the model differently, not by setting a control.

### ...discover the controls in a model?

```kotlin
val controls = model.controls()

println("numeric: ${controls.size}, string: ${controls.stringControlSize}, json: ${controls.jsonControlSize}")
controls.controlKeys()        // numeric keys
controls.stringControlKeys()  // string keys
controls.printControls()      // human-readable dump
println(controls.controlDataAsString())
```

### ...see every input of a model?

`model.modelInputs()` lists everything an experiment can set on the model, in one
list with one key scheme: the numeric, boolean, string and JSON controls, then each
parameter of each parameterized random variable, array parameters included.

```kotlin
for (input in model.modelInputs()) {
    println("${input.key}  ${input.kind}  ${input.value ?: input.values ?: input.text}")
}
```

A control's key is its control key (`Van_1.numSeats`); a parameter's key is the
random variable's name and the parameter's name (`ServiceTimeRV.mean`). The kind says
how to set the input: a control through `model.controls()`, a parameter through
`model.rvParameterSetter`. Each entry also carries a numeric control's bounds and a
string control's allowed values. The list is serializable; a control's value can be
infinite (an event generator's ending time, by default), so encode it with
`Controls.exportJson`, which allows special floating-point values. `model.inputKeys()` and
`model.inputSettings()` are the numeric views: they leave out string and JSON controls
and array parameters.

A parameter's entry also names the element that owns its random variable
(`ownerName`) and the distribution (`distribution`, such as `ExponentialRV`), so a
tool can group a model's parameters by station. The same list is part of the
model's descriptor (`model.modelDescriptor().inputs`), which a bundle carries, so
an application can list a model's inputs without building it.

Before a run, `model.rvParameterSetter.validationMessages()` says which staged
parameter changes would not build a random variable (a negative mean, say), by
random variable name, and `parameterKind(rvName, paramName)` says whether a
parameter is a single number or an array. A single value sent to an array
parameter is an error: `changeParameter` throws.

### ...read and set a control by key?

```kotlin
// numeric: value is a Double, clamped to declared bounds
val seats = controls.control("Van_1.numSeats")
seats?.value = 100.0          // clamped to upperBound (18)

// boolean: 1.0 == true, 0.0 == false
controls.control("Van_2.isStickShift")?.value = 0.0

// string: validated against allowedValues
val fuel = controls.stringControl("Van_1.fuelType")
fuel?.value = "ELECTRIC"

// json: value is a JSON string
controls.jsonControl("Truck_0.axleWeights")?.value = "[5000.0, 7000.0, 7000.0]"
```

### ...inspect a control's metadata?

Each `ControlIfc` exposes `keyName`, `type`, `lowerBound`, `upperBound`,
`propertyName`, `elementName`, and `comment`, plus helpers:

```kotlin
val c = controls.control("PWC.numWorkers")!!
println("${c.keyName} type=${c.type} [${c.lowerBound}, ${c.upperBound}]")
println(c.withinRange(5.0))      // true if 5.0 is in bounds
println(c.limitToRange(100.0))   // clamps to the bound
```

### ...set many controls at once (Map or JSON)?

```kotlin
// numeric, from a map of key -> Double
controls.setControlsFromMap(mapOf("PWC.numWorkers" to 4.0))

// numeric, from / to JSON
val applied = controls.setControlsFromJson(jsonString)
val json = controls.controlsMapAsJsonString()

// string controls, from a map (invalid entries are skipped)
controls.setStringControlsFromMap(mapOf("Van_0.fuelType" to "DIESEL"))

// json controls, from a map
controls.setJsonControlsFromMap(mapOf("Truck_1.axleWeights" to "[3000.0, 5500.0]"))
```

Bulk setters return the **count of successfully applied** entries; invalid keys
or values are skipped (string/JSON) or clamped (numeric).

### ...snapshot and restore all controls?

Export a full snapshot across all three families, mutate freely, then restore.

```kotlin
val snapshot = controls.exportAllAsJson()   // capture current state
// ... mutate controls / run scenarios ...
val result = controls.importAllFromJson(snapshot)   // restore
// inspect result for success count, validation failures, missing keys
```

### ...handle an invalid control assignment?

Invalid string/JSON sets throw `ControlUpdateException`, which carries the
offending key and attempted value.

```kotlin
import ksl.controls.ControlUpdateException

try {
    controls.stringControl("Van_1.fuelType")?.value = "HYDROGEN"   // not allowed
} catch (e: ControlUpdateException) {
    println("Rejected ${e.attemptedValue} for ${e.controlKey}: ${e.message}")
}
```

### ...produce a report of a model's controls?

The `ksl.utilities.io.report` extensions render controls to HTML/Markdown.

```kotlin
import ksl.utilities.io.report.extensions.toReport
import ksl.utilities.io.report.showInBrowser

controls.toReport("Model Controls").showInBrowser()
```

---

## 5. The key types at a glance

For full member lists, see the Dokka API reference. This is the orientation map.

**Annotations (put on `var` setters)**

| Annotation | Declares | Key parameters |
|---|---|---|
| `@KSLControl` | A numeric/boolean control. | `controlType`, `lowerBound`, `upperBound`, `name`, `comment`, `include`. |
| `@KSLStringControl` | A string control. | `allowedValues`, `name`, `comment`, `include`. |
| `@KSLJsonControl` | A JSON-serializable structured control. | `comment`, `include`. |

**Core types**

| Type | Role |
|---|---|
| `Controls` | The extracted collection: `control`/`stringControl`/`jsonControl(key)`, `controlKeys()`, `asMap()`, the `setControlsFrom*` setters, `exportAllAsJson`/`importAllFromJson`, sizes, and dumps. |
| `ControlIfc` / `Control` | A single numeric control: `value` (Double), `keyName`, `type`, bounds, `withinRange`, `limitToRange`. |
| `StringControlIfc` / `StringControl` | A single string control: `value` (String), `allowedValues`. |
| `JsonControlIfc` / `JsonControl` | A single JSON control: `value` (JSON String), `typeHint`. |
| `ControlType` | The numeric type enum (`DOUBLE`, `INTEGER`, `LONG`, `FLOAT`, `SHORT`, `BYTE`, `BOOLEAN`). |
| `ControlData` / `StringControlData` / `JsonControlData` | Serializable snapshots of a control's metadata + value. |
| `ControlUpdateException` | Thrown on an invalid set; carries `controlKey` and `attemptedValue`. |
| `ModelControlsExport` | A serializable export of all of a model's controls. |

---

## 6. Gotchas and best practices

- **Annotate the setter, not the property.** Use `@set:KSLControl` (and the
  string/JSON variants) — the annotations target `PROPERTY_SETTER`. The property
  must be a `var`.

- **Extract `controls()` after the model is built.** Control extraction reflects
  over the current element tree; create all your elements first, then call
  `model.controls()`.

- **Keys are `elementName.propertyName`.** Name your model elements meaningfully
  (e.g. `PalletWorkCenter(model, name = "PWC")`) so control keys are stable and
  readable. Unnamed elements get generated names, making keys fragile.

- **Numeric controls are `Double`, including booleans.** Set a boolean via
  `1.0`/`0.0`. Out-of-bounds numeric values are **clamped**, not rejected — check
  `withinRange` first if you need to detect that.

- **String/JSON invalid sets throw; numeric clamps.** A disallowed string value
  or malformed JSON raises `ControlUpdateException`; catch it (or use the bulk
  map setters, which skip invalid entries and report the applied count).

- **Address the right family.** `control(key)` only finds numeric controls;
  use `stringControl(key)` / `jsonControl(key)` for the others. Each family has
  its own size and key set.

- **Setting a control mutates the live model.** Snapshot with `exportAllAsJson()`
  before experimentation if you need to restore the original configuration.

- **Guard structural setters against running changes.** A common pattern is to
  `require(!model.isRunning)` in the setter so a control can't be changed
  mid-replication.

---

## 7. See also

- **Where controls come from:** `ksl.simulation` (`Model.controls()`) and your
  `ksl.modeling.*` model elements that carry the annotations.
- **What drives controls:** `ksl.controls.experiments` (factorial designs,
  scenarios, designed experiments) — a separate guide.
- **Reporting:** `ksl.utilities.io.report` (`toReport`, `controlsReport`).
- **Runnable examples:** `VanControlsDemo.kt` (numeric, boolean, string, and JSON
  controls, plus bulk set, export/import, and reporting).
- **Theory and workflow:** the [KSL Book](https://rossetti.github.io/KSLBook/).
