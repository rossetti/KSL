# Using `ksl.modeling.spatial`

A task-oriented usage guide. For each common task, the smallest amount
of code that does it, and the gotchas that matter in practice.
Reference detail (parameter lists, every overload) is on the Dokka API
pages; this guide gets you productive.

## 1. What this package is for

`ksl.modeling.spatial` is KSL's **spatial substrate**: locations,
distances, and the trackable elements that have a position. It supplies
four ready-made `SpatialModel` implementations (graph-of-distances,
Cartesian plane, lattice grid, lat/lon great-circle) plus the
`MovableResource` family — seizable resources that have a position and
can move.

It is **not** itself the movement engine. The suspending verbs that
move things over simulated time (`moveTo`, `move`) live in
`ksl.modeling.entity` on `KSLProcessBuilder`. This package supplies the
*topology* and the *trackable elements* those verbs operate on; the
entity package supplies the *scheduling* that turns "go from A to B at
velocity v" into a delay event.

Reach for it whenever a model needs distance-based delays — workers
walking between stations, forklifts shuttling pallets, delivery
vehicles traversing a road network, planes between airports. Reach for
something else when no distance is involved (process timing only) or
when the spatial model is the *whole* point of the model:

- `ksl.modeling.station` is a separate queueing-network view with its
  own passive `SResource`; it doesn't build on this spatial package.
- `ksl.modeling.agent` carries a *parallel* spatial system aimed at
  agent-based models (statechart-reactive, force-based dynamics, 3D
  variants). The two interoperate via `asSpatialModel()` (a
  `ProjectionSpatialModel`) when an agent model wants to share
  coordinates with the process view.

### How it relates to its neighbors

- `ksl.modeling.entity` — the home of `moveTo` / `move`. Movable
  resources live here but are used from entity-side `process { … }`
  bodies through the same `seize` / `release` API as any other
  resource.
- `ksl.modeling.station` — a separate, distance-free queueing-network
  view with its own passive `SResource`; not built on this package.
- `ksl.modeling.agent` — alternative spatial substrate for agent-based
  models; bridged via `asSpatialModel()`.
- `ksl.utilities.random` — velocity is a `GetValueIfc`; everything
  stochastic (`ConstantRV`, `TriangularRV`, …) plugs in directly.

### One picture

```
  Spatial model       ┌───────────────────────────────────────────┐
  (pick one)          │ DistancesModel  Euclidean2DPlane          │
                      │ RectangularGridSpatialModel2D             │
                      │ GreatCircleBasedSpatialModel              │
                      └────────────────┬──────────────────────────┘
                                       │ assign to a ProcessModel:
                                       │     spatialModel = ...
                                       ▼
  Trackable elements ─►  Entity.currentLocation     MovableResource(WithQ)
                          ▲                          ▲
                          │                          │
  Suspending verbs  ──────┴────  moveTo(loc)  move(forklift, toLoc)
  (live in ksl.modeling.entity)
```

---

## 2. The mental model

### A `SpatialModel` defines distance, not motion

`SpatialModel.distance(a, b)` answers *"how far is A from B?"*. The
entity package answers *"how long does it take?"* — it's
`distance / velocity`, scheduled as a delay event. Velocity comes from
the entity (or the movable resource) doing the moving; you can override
it per call.

### Locations are spatial-model-specific

A `Euclidean2DPlane.Point(3.0, 5.0)` is not interchangeable with a
`DistancesModel.Location("A")`. Cross-model use throws. Pick one
spatial model per `ProcessModel` and let it cascade to descendants.

### A model element inherits its parent's spatial model

By default, every `ModelElement` looks up its parent's
`spatialModel`. Assign `spatialModel = …` in your `ProcessModel`'s
`init` to override; the change cascades to children. Do this *before*
declaring entities and resources that depend on it — once a
`SpatialElement` is constructed, its spatial model is fixed.

### Entities and movable resources track position

Both implement `SpatialElementIfc`. Read/write `currentLocation`; the
entity's `moveTo(loc)` and the entity-side `move(forklift, toLoc)`
verbs update the position over simulated time. `SpatialElement` is a
lightweight tracker if you need to attach a position to something that
isn't an entity or a resource (a beacon, an inventory bin, a status
board).

### Velocity is a `GetValueIfc`

Use a `ConstantRV(2.0)` for fixed speed, a `RandomVariable` wrapping a
distribution for stochastic speed, or any computed value. Each call
resolves `velocity.value` once at the start of the motion — the moving
element doesn't accelerate or decelerate mid-leg.

---

## 3. Quick start

A two-station tandem queue where customers walk between stations on a
`DistancesModel`. Distances are in feet, velocity in feet-per-minute,
service times in minutes:

```kotlin
import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.entity.ResourceWithQ
import ksl.modeling.spatial.DistancesModel
import ksl.modeling.variable.RandomVariable
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ExponentialRV
import ksl.utilities.random.rvariable.TriangularRV

class WalkingTandem(parent: ModelElement, name: String? = null) :
    ProcessModel(parent, name) {

    private val dm = DistancesModel()
    private val entrance = dm.Location("Entrance")
    private val station1 = dm.Location("Station1")
    private val station2 = dm.Location("Station2")
    private val exit = dm.Location("Exit")

    init {
        dm.addDistance(entrance, station1, 60.0, symmetric = true)
        dm.addDistance(station1, station2, 30.0, symmetric = true)
        dm.addDistance(station2, exit, 60.0, symmetric = true)
        dm.defaultVelocity = TriangularRV(88.0, 176.0, 264.0)  // feet / min
        spatialModel = dm
    }

    private val worker1 = ResourceWithQ(this, "worker1")
    private val worker2 = ResourceWithQ(this, "worker2")
    private val st1 = RandomVariable(this, ExponentialRV(0.7, 2))
    private val st2 = RandomVariable(this, ExponentialRV(0.9, 3))

    private inner class Customer : Entity() {
        val script: KSLProcess = process(isDefaultProcess = true) {
            currentLocation = entrance
            moveTo(station1);  use(worker1, delayDuration = st1)
            moveTo(station2);  use(worker2, delayDuration = st2)
            moveTo(exit)
        }
    }
    private val gen = EntityGenerator(::Customer, ExponentialRV(1.0, 1), ExponentialRV(1.0, 1))
}

fun main() {
    val m = Model()
    WalkingTandem(m, "WT")
    m.numberOfReplications = 30
    m.lengthOfReplication = 20_000.0
    m.lengthOfReplicationWarmUp = 5_000.0
    m.simulate()
    m.print()
}
```

What this shows: declaring a `DistancesModel` and three locations,
wiring symmetric distances, binding the model into a `ProcessModel`'s
`init`, setting a customer's starting `currentLocation`, and using
`moveTo` between work steps. The customer's process body reads like
"walk in, do step 1, walk to step 2, do step 2, walk out."

This is the canonical pattern. Recipe 1 is the decision table for
which spatial model to use; the rest are variations.

---

## 4. How do I…?

### ...pick a spatial model — four options

| Use | When |
|---|---|
| `DistancesModel` | A graph of named locations with explicit pairwise distances — floorplans, route networks, anywhere you have a map with measured edges. |
| `Euclidean2DPlane` | Continuous `R²` with straight-line distance — open-floor warehouses, simulated terrain, anywhere coordinates and Euclidean distance make sense. |
| `RectangularGridSpatialModel2D` | A lattice — discrete cells with cell-based location queries. Good for grid-pattern factories or anywhere you want "which cell is at (col, row)?" |
| `GreatCircleBasedSpatialModel` | Lat/lon geographic distance with a circuity adjustment — long-haul logistics, fleet routing, anywhere real geography matters. |

Switching later is painful — locations are spatial-model-specific, so
plan on picking one per `ProcessModel`. The recipes below show each in
turn.

An animation trace says which of these each move is made in. At each
replication start it defines every spatial model the model's elements use
(`SpatialModelDefined`), and each move event names its model
(`spatialModelName`):

| Model | What the trace reports |
|---|---|
| `DistancesModel` | Units `NAMES`: there are no coordinates, so places are drawn by their names. |
| `Euclidean2DPlane` | Units `WORLD`: coordinates in the model's distance units. |
| `RectangularGridSpatialModel2D` | Units `WORLD`, with its rows, columns, cell width and height, upper-left corner, and `yDown`, since y runs downward. |
| `GreatCircleBasedSpatialModel` | Units `DEGREES`: a move's x and y are not numbers, and its `fromGeo` and `toGeo` give latitude and longitude. |

### ...use a `DistancesModel`

A graph of named locations with explicit distances. Symmetric routes
are the common case; asymmetric ones (one-way streets) require either
two `addDistance` calls or `symmetric = false`. Bulk loading from
`DistanceData` is supported for JSON round-trip.

```kotlin
class RouteNetworkModel(parent: ModelElement) : ProcessModel(parent) {
    private val dm = DistancesModel()
    val a = dm.Location("A")
    val b = dm.Location("B")
    val c = dm.Location("C")

    init {
        // Symmetric routes — common case.
        dm.addDistance(a, b, distance = 12.0, symmetric = true)
        dm.addDistance(b, c, distance = 8.0, symmetric = true)
        // Asymmetric route — only declare the direction(s) you need.
        dm.addDistance(a, c, distance = 25.0)

        // Or in bulk from data:
        dm.addDistances(
            listOf(
                DistanceData(fromLoc = "A", toLoc = "C", distance = 25.0),
                DistanceData(fromLoc = "C", toLoc = "A", distance = 30.0),
            )
        )

        dm.defaultVelocity = ConstantRV(5.0)
        spatialModel = dm
    }
}
```

`DistancesModel` distances are *absolute* per pair — the model does
not compose `a → b → c` to derive `a → c`. Declare every pair you'll
ever query, or trust your code never to ask for an undeclared pair.

### ...use a Euclidean 2D plane

Continuous `(x, y)` with straight-line distance. Construct locations
with `plane.Point(x, y, "name")`:

```kotlin
class EuclideanModel(parent: ModelElement) : ProcessModel(parent) {
    private val plane = Euclidean2DPlane()
    val origin = plane.Point(0.0, 0.0, "Origin")
    val depot = plane.Point(10.0, 5.0, "Depot")
    val store = plane.Point(20.0, 15.0, "Store")

    init {
        plane.defaultVelocity = ConstantRV(2.0)
        spatialModel = plane
    }
}
```

The plane has unbounded extent — there's no enclosing rectangle. Use
`RectangularGridSpatialModel2D` instead when you need bounded cells
or grid neighborhood queries.

### ...use a rectangular grid

A lattice with rows × columns over a `(width, height)` rectangle.
Locations are `GridPoint(x, y, name)` — the grid will project them to
the containing cell:

```kotlin
class GridModel(parent: ModelElement) : ProcessModel(parent) {
    private val grid = RectangularGridSpatialModel2D(
        width = 100.0,
        height = 100.0,
        numRows = 10,
        numCols = 10,
    )
    val nw = grid.GridPoint(0.0, 0.0, "NW")
    val center = grid.GridPoint(50.0, 50.0, "Center")
    val se = grid.GridPoint(100.0, 100.0, "SE")

    init {
        grid.defaultVelocity = ConstantRV(1.0)
        spatialModel = grid
    }
}
```

The origin is the upper-left corner; the y-axis grows downward (the
standard 2D screen convention). Distance is Euclidean across cells.

### ...use lat/lon coordinates

For real-world geography. `GPSCoordinate(lat, lon)` gives a location;
`circuityFactor` adjusts the great-circle distance to reflect that
real road / rail networks are longer than the geometric shortest path:

```kotlin
class GeoModel(parent: ModelElement) : ProcessModel(parent) {
    private val world = GreatCircleBasedSpatialModel()
    val ny = world.GPSCoordinate(latitude = 40.7128, longitude = -74.0060, aName = "NewYork")
    val la = world.GPSCoordinate(latitude = 34.0522, longitude = -118.2437, aName = "LosAngeles")

    init {
        world.circuityFactor = 1.2          // road network ~20% longer than great-circle
        world.defaultVelocity = ConstantRV(800.0)   // km / h, cruise speed
        spatialModel = world
    }
}
```

`earthRadius` is configurable too if you need a non-Earth body (the
defaults are Earth in km).

### ...bind a spatial model to a process model

Assign `spatialModel = …` inside the `ProcessModel`'s `init` *before*
declaring resources and entities. The override cascades to all
descendants:

```kotlin
class BindingPattern(parent: ModelElement) : ProcessModel(parent) {
    private val dm = DistancesModel()
    val home = dm.Location("Home")

    init {
        dm.addDistance(home, home, distance = 0.0)
        spatialModel = dm                      // bind first
    }

    // Now anything constructed below sees the DistancesModel.
    private val server = ResourceWithQ(this, "Server")
}
```

A `SpatialElement` (and anything that contains one — `Entity`,
`MovableResource`) resolves its spatial model at construction. Late
re-binding does not migrate already-constructed elements; build the
binding first.

### ...move an entity with `moveTo`

`moveTo(location)` lives on `KSLProcessBuilder` (in the entity
package). It uses the entity's default velocity unless you override
it. It also takes a location's name, `moveTo("B")`, looked up in the
spatial model of the entity's current location; a name that model does
not know raises. Initialize `currentLocation` before the first move:

```kotlin
class MoveToDemo(parent: ModelElement) : ProcessModel(parent) {
    private val dm = DistancesModel()
    private val a = dm.Location("A")
    private val b = dm.Location("B")

    init {
        dm.addDistance(a, b, distance = 100.0, symmetric = true)
        dm.defaultVelocity = ConstantRV(10.0)
        spatialModel = dm
    }

    private inner class Walker : Entity() {
        val script: KSLProcess = process(isDefaultProcess = true) {
            currentLocation = a                // initialize position
            moveTo(b)                          // 100 / 10 = 10 time units
            moveTo(a)                          // return
        }
    }
    private val gen = EntityGenerator(::Walker, ExponentialRV(5.0, 1), ExponentialRV(5.0, 1))
}
```

`moveTo(b)` resolves the entity's velocity, computes `distance(a, b) /
velocity`, schedules a delay event, then updates `currentLocation` to
`b` when the delay fires. From the simulation's perspective it's a
single suspension; from the script's perspective it's one line.

### ...override per-move velocity

Pass `velocity` to `moveTo` for a stochastic or context-specific
speed — useful when the entity moves at different speeds on different
legs (loaded vs. empty, careful vs. urgent):

```kotlin
class VariableVelocity(parent: ModelElement) : ProcessModel(parent) {
    private val dm = DistancesModel()
    private val a = dm.Location("A")
    private val b = dm.Location("B")
    private val slow = RandomVariable(this, TriangularRV(0.5, 1.0, 1.5))
    private val fast = ConstantRV(5.0)

    init {
        dm.addDistance(a, b, distance = 50.0, symmetric = true)
        dm.defaultVelocity = ConstantRV(2.0)
        spatialModel = dm
    }

    private inner class Mover : Entity() {
        val script: KSLProcess = process(isDefaultProcess = true) {
            currentLocation = a
            moveTo(b, velocity = slow.value)   // stochastic per move
            moveTo(a, velocity = fast.value)   // fast on the return leg
        }
    }
    private val gen = EntityGenerator(::Mover, ExponentialRV(5.0, 1), ExponentialRV(5.0, 1))
}
```

`velocity` resolves once at the start of the leg. The mover doesn't
accelerate; if you need acceleration, break the leg into segments and
override each.

### ...use a `MovableResourceWithQ`

A `MovableResourceWithQ` is a seizable, queueable resource that has a
position and can move. From the process body it looks like any other
resource (`seize` / `release`); the difference is that you also call
`move(forklift, toLoc)` between seize and release to relocate it:

```kotlin
class MovableResourceDemo(parent: ModelElement) : ProcessModel(parent) {
    private val dm = DistancesModel()
    private val dock = dm.Location("Dock")
    private val machine = dm.Location("Machine")

    init {
        dm.addDistance(dock, machine, distance = 30.0, symmetric = true)
        dm.defaultVelocity = ConstantRV(5.0)
        spatialModel = dm
    }

    private val forklift = MovableResourceWithQ(
        parent = this,
        initLocation = dock,
        defaultVelocity = ConstantRV(5.0),
        name = "Forklift",
    )

    private inner class Job : Entity() {
        val script: KSLProcess = process(isDefaultProcess = true) {
            val a = seize(forklift)            // wait for the forklift
            move(forklift, toLoc = dock)       // empty travel to pickup
            move(forklift, toLoc = machine)    // loaded travel to drop-off
            release(a)
        }
    }
    private val gen = EntityGenerator(::Job, ExponentialRV(15.0, 1), ExponentialRV(15.0, 1))
}
```

`MovableResource` is single-unit by design — capacity is 0 or 1. For
multiple forklifts of the same kind, use a pool. See `ksl-entity.md` §4
"...move an entity in space" for the same recipe seen from the
entity-package side.

### ...pool movable resources (`MovableResourcePoolWithQ`)

A pool of `MovableResource`s sharing one queue. The default selection
rule picks the closest available resource to the request location:

```kotlin
class MovableResourcePoolDemo(parent: ModelElement) : ProcessModel(parent) {
    private val dm = DistancesModel()
    private val zone1 = dm.Location("Zone1")
    private val zone2 = dm.Location("Zone2")

    init {
        dm.addDistance(zone1, zone2, distance = 40.0, symmetric = true)
        dm.defaultVelocity = ConstantRV(3.0)
        spatialModel = dm
    }

    private val r1 = MovableResource(this, zone1, ConstantRV(3.0), "F1")
    private val r2 = MovableResource(this, zone1, ConstantRV(3.0), "F2")
    private val r3 = MovableResource(this, zone2, ConstantRV(3.0), "F3")

    private val pool = MovableResourcePoolWithQ(
        parent = this,
        movableResources = listOf(r1, r2, r3),
        defaultVelocity = ConstantRV(3.0),
        name = "Forklifts",
    )

    private inner class Job(val pickup: LocationIfc, val drop: LocationIfc) : Entity() {
        val script: KSLProcess = process(isDefaultProcess = true) {
            val a = seize(pool, requestLocation = pickup)
            release(a)
        }
    }
}
```

`requestLocation = pickup` tells the closest-rule which resource to
pick. Override the rule by passing a `MovableResourceSelectionRule`
to `seize` for custom strategies (cheapest, latest-idle, etc.).

### ...track a custom `SpatialElement`

When the position-bearing thing isn't an entity or a resource — a
beacon, a sensor, a billboard — wrap it as a `SpatialElement` and
update its `currentLocation` directly. Updates from outside a process
body are instantaneous:

```kotlin
class CustomSpatialElement(parent: ModelElement) : ProcessModel(parent) {
    private val plane = Euclidean2DPlane()
    private val origin = plane.Point(0.0, 0.0, "Origin")

    init { spatialModel = plane }

    val beacon: SpatialElement = SpatialElement(this, initLocation = origin, aName = "Beacon")

    fun moveBeaconTo(p: LocationIfc) {
        beacon.currentLocation = p             // instant update; not a suspending move
    }
}
```

`SpatialElement` is observable — attach an `Observer<SpatialElementIfc>`
to react to position changes from elsewhere in the model.

### ...read distances and locations programmatically

Outside a `process { … }` body, you can still query the spatial model
for diagnostics, routing logic, or analytic checks:

```kotlin
fun computeDistances() {
    val m = Model()
    val mdl = MoveToDemo(m)
    val sm: SpatialModel = mdl.spatialModel
    val dm = mdl.spatialModel as DistancesModel    // when you know the type
    val locA = dm.locations.first()
    val locB = dm.locations.last()
    val d: Double = sm.distance(locA, locB)
    val d2: Double = locA.distanceTo(locB)         // equivalent
}
```

`spatialModel.distance(a, b)` and `location.distanceTo(other)` are
equivalent — pick whichever reads better at the call site. Both
throw on cross-model use.

### ...read movement statistics

`MovableResource` (and the `WithQ` variant) tracks three fractions in
addition to the standard `Resource` stats — what fraction of time it
spent moving in total, loaded, and empty:

```kotlin
fun readMovementStats(forklift: MovableResourceWithQ) {
    val moving   = forklift.fracTimeMoving.acrossReplicationStatistic.average
    val carrying = forklift.fracTimeTransporting.acrossReplicationStatistic.average
    val empty    = forklift.fracTimeMovingEmpty.acrossReplicationStatistic.average
    val busy     = forklift.numBusyUnits.acrossReplicationStatistic.average
    val waitTime = forklift.waitingQ.timeInQ.acrossReplicationStatistic.average
}
```

`fracTimeTransporting` is the productive movement (carrying load);
`fracTimeMovingEmpty` is the cost of deadheading. Together they're a
quick utilization-of-motion diagnostic.

Two odometers sit beside them and answer a different question — not
what fraction of the time, but how much:

```kotlin
val km      = forklift.distanceTravelled   // this replication, however it was moved
val running = forklift.operatingTime       // how long it spent moving
```

They count every journey the resource made, whether by `move`,
`moveWith`, `transportWith` or `driveTo`. An odometer that depended on
which verb was used would be worse than none.

### ...ask where a resource is *right now*

`currentLocation` is where a resource last **arrived**. It is what every
`move` verb sets, what everything observing a spatial element sees, and
what you want when you ask where something is in the ordinary sense.

`positionNow` is where it is **at this instant**. The two agree except
during a journey started with `driveTo`, over a spatial model that can
say where between two places is — and there `positionNow` is the live
answer:

```kotlin
val nearest = fleet.minByOrNull { it.pathDistanceTo(pickupPoint) }
```

Use `positionNow` (and `pathDistanceTo`, which is measured from it) for
**any decision about which vehicle to send**. A rule that scores
proximity from `currentLocation` scores every vehicle as of wherever it
last stopped, which on a busy fleet is a decision made about the wrong
fleet.

Whether the position is live is a property of the **spatial model**, not
of the resource. A `Euclidean2DPlane` and a rectangular grid can
interpolate; a `DistancesModel` is a table of pairwise distances with
nothing between two places, so there a journey is a single delay and
`positionNow` honestly reports the place the resource set out from until
it arrives. Give your own `SpatialModel` an `interpolate` override to
join in.

On a `Euclidean2DPlane`, `planarPositionNow` gives the same live answer as
coordinates, without making a location, so it may be read at every step of
every vehicle without changing the default names of points placed later:

```kotlin
val at = forklift.planarPositionNow
val gap = at.distanceTo(dock.x, dock.y)
```

At a step boundary it is the point the step is about to place, whichever
step event the calendar runs first. While a resource is halted it is where
it stopped; one moved by `move` reads as where it set out from until it
arrives. `destination` and `isTravelling` say where a `driveTo` journey is
going and whether one is under way, halted or not.

### ...interrupt or redirect a move

`move`, `moveWith` and `transportWith` are one delay to the destination
and cannot be stopped part way. `driveTo` can:

```kotlin
val arrived = driveTo(forklift, dock)   // false when something stopped it short
if (!arrived) {
    // it is where it stopped, not where it was going
    repair(forklift)
    forklift.resumeHalted()
    driveTo(forklift, dock)
}
```

- **Stop it**: `forklift.halt()` from anywhere — a breakdown, a flat
  battery, a controller's recall. Whoever halted it owns starting it
  again. The resource of a fleet vehicle is the exception: `canHalt` is
  false and `halt()` throws, because the vehicle's agent would send it on
  at once; stop a fleet vehicle with a movement gate.
- **Stop it at a condition**: add a movement gate, asked at every step
  boundary of a `driveTo` journey whether the resource may go on:

  ```kotlin
  forklift.addMovementGate("crossing") { _, at -> !crossingBusy(at) }
  ```

  A refusal halts it where the step left it, as `halt()` does, and
  `haltingGateName` says which gate refused until the halt ends. Gates are
  kept by name in the order added, replaced in place under the same name,
  not asked while the resource is towed, and kept across replications.
- **Redirect it**: call `beginTravelTo` again (or `driveTo` from another
  process) with a new destination. The odometer keeps growing across the
  turn, because a vehicle that turns round has still covered the ground
  it covered.

Both take effect at the next decision point, which `stepSize` sets:

```kotlin
val forklift = MovableResource(this, dock, ConstantRV(3.0), stepSize = 0.5)
```

Smaller means sooner and more events. It is ignored entirely on a
spatial model that cannot interpolate, where there is no next point
until arrival.

A random velocity is drawn once per journey and kept to arrival,
through a halt and its resume; a redirection is a new journey and
draws again. Set `velocitySampling = FreePathVelocitySampling.PER_STEP`
to draw once per step instead. Either way each step keeps one velocity,
so `operatingTime` equals the time spent moving. Reading
`currentVelocity` (or a fleet vehicle's `nominalVelocity`) shows the
velocity the next journey will use and draws nothing, so a dispatching
rule may read it as often as it likes without changing any travel time.

### ...set a free-path vehicle's speed from the state of the model

Give the resource a speed policy. It is asked once per step of a `driveTo`
journey, after the step's velocity is drawn, and its answer is the velocity
that step is travelled at:

```kotlin
forklift.speedPolicy = SpeedPolicyIfc { step ->
    if (register.ahead(step.vehicle, 30.0, 45.0).isNotEmpty()) step.sampledVelocity / 2.0
    else step.sampledVelocity
}
```

The `FreePathStep` names the vehicle, where the step starts, the leg's end,
the step's length, how much of the leg remains, and `sampledVelocity`, the
resource's own draw. The answer sets the step's duration, its operating
time, the credit for part of it at a halt, and its animation: a change of
speed part way along a leg draws the rest of the leg at the new speed. The
draw is kept, so under `PER_MOVE` every step is told the journey's own
velocity. The policy is not asked while the resource is towed, nor by `move`,
which is one delay. A change takes effect at the next step, so a smaller
`stepSize` gives tighter control for more events.

`currentVelocity` is what the resource is doing, the policy's answer while a
step is in flight; `nominalVelocity` is its own velocity whatever a policy
is doing. Without a policy the two are equal at every moment. An answer that
is not finite and positive throws. A policy must not command a vehicle or
draw from a random stream.

### ...watch a free-path vehicle move

Attach a movement listener; every method does nothing unless overridden.
`journeyStarted` (a `driveTo` from rest, or a redirection when it takes
effect at the next step boundary), `legStarted` (with the leg's two ends and
its first step's velocity), `stepCompleted` (after the step is placed, before
the gates are asked), `halted` (with the refusing gate's name, or null for a
`halt()` or a fleet's own stop), `resumed`, and `arrived` (before the driver
wakes):

```kotlin
forklift.attachMovementListener(object : FreePathMovementListenerIfc<MovableResource> {
    override fun halted(vehicle: MovableResource, at: LocationIfc, gateName: String?) {
        haltsAt.add(at.name)
    }
})
```

A speed policy, a listener and a gate observe; they do not command.
`beginTravelTo`, `halt` and `resumeHalted` called from one of them throw,
and `model.isInMovementCallback` is the check. Schedule an event, even with
no delay, and act from there.

### ...find the movers near a point

Register the movers of one plane with a `MoverRegister` before the run, and
ask it during the run:

```kotlin
val register = MoverRegister(this, plane, "Movers")
register.add(forklift)
register.add(tug)
// during the run
val near = register.within(dock, radius = 20.0)
val inFront = register.ahead(forklift, radius = 30.0, halfAngleDegrees = 45.0)
```

Each `MoverAt` gives the mover, where it is, its distance, whether it is
travelling or halted, its velocity, and its heading. Results are nearest
first, ties by element id, so a run reproduces exactly. `neighborsOf` leaves
the mover itself out. `ahead` keeps the members within the radius and within
the half angle of the mover's heading, the direction of the leg it travels,
so an idle or halted mover has nothing ahead. Idle and halted members are
listed, with velocity 0 and no heading. A member moved by `move` reads as
where it set out from until it arrives.

The register is planar only, takes members only while the model is not
running, and searches by a scan over every member, which suits fleets of
tens; a fleet's free-path vehicle is registered with `register.add(vehicle)`.

### ...take a vehicle off shift

All three kinds of vehicle — a free-path `MovableResource`, a
`GuidedTransporter`, and an agent-layer `MovableAgentResource` — go off
shift the same way:

```kotlin
forklift.goOffShift()    // cannot be seized; requests for it queue
forklift.goOnShift()     // back to its on-shift capacity
if (forklift.isOffShift) { … }
```

It is not a new mechanism: a resource with no capacity cannot be seized
and requests for it wait, which is what being off shift means. Work
already allocated finishes under the resource's own
`capacityChangeRule` (`IGNORE` by default), so a vehicle part way
through a job finishes it and then goes home.

> A `GuidedTransporter` off shift **stays where it is and keeps the
> space it occupies.** That is what a real vehicle parked at the end of
> a shift does, and the blocking that follows is a fact about the
> layout. Send it somewhere out of the way first if that is what your
> site does.

---

## 5. The key types at a glance

A compact tour. Member-level detail is on the Dokka pages.

**Speed, listeners, gates and nearness on a free path**

- `SpeedPolicyIfc` and `FreePathStep` — a resource's step velocity from the
  state of the model.
- `FreePathMovementListenerIfc` — told how a `driveTo` journey goes.
- `FreePathMovementGateIfc` — asked at each step boundary whether a resource
  may go on; added by name with `addMovementGate`.
- `PlanarPosition` — the coordinates `planarPositionNow` returns.
- `MoverRegister` and `MoverAt` — which movers of a plane are near a point
  or ahead of one.

**Spatial models**

- `SpatialModel` — abstract base; defines `distance`, `defaultLocation`,
  `defaultVelocity`.
- `DistancesModel` — graph of named locations + explicit pairwise
  distances. JSON round-trip via `DistanceData` / `DistancesData`.
- `Euclidean2DPlane` — continuous `R²` with Euclidean distance.
- `RectangularGridSpatialModel2D` — lattice with cell-based queries.
- `GreatCircleBasedSpatialModel` — lat/lon with great-circle distance
  + configurable `earthRadius` and `circuityFactor`.

**Locations**

- `LocationIfc` — the trait; every location has an `id`, a `name`, and
  a `distanceTo(other)` method.
- Concrete types are inner classes of each spatial model:
  `DistancesModel.Location`, `Euclidean2DPlane.Point`,
  `RectangularGridSpatialModel2D.GridPoint`,
  `GreatCircleBasedSpatialModel.GPSCoordinate`.

**Spatial elements**

- `SpatialElementIfc` — the trait for things-with-a-position;
  observable.
- `SpatialElement` — the standalone implementation for non-entity,
  non-resource cases.
- `SpatialModelElement` — the abstract base for `ProcessModel`s that
  *are themselves* spatial elements (e.g., a workstation with a fixed
  position).

**Velocity**

- `VelocityIfc` — the trait; every velocity-bearing object exposes
  `velocity: GetValueIfc`.

**Moving a vehicle**

- `VehicleMovementIfc` — what a fleet needs from whatever moves its
  vehicles: `positionNow`, `pathDistanceTo`, `beginTravelTo`,
  `isHalted` / `resumeHalted`, and two odometers. Implemented by
  `MovableResource` (free path), `GuidedTransporter` (guide path) and
  `MovableAgentResource` (continuous projection), so code written
  against it runs over all three.
- `MovePurpose` — what a journey is *for* (`SERVICE`, `HOME`, `TOW`).
  Never what the vehicle is carrying, which the substrate reads for
  itself.
- `MovePathIfc` — the geometry half: how far apart two places are and
  where between them is. `positionAlong` may answer null, and a
  geometry that cannot say makes a journey one step.
- `InterpolatedMovement` — the clockwork half: plan a step, wait,
  advance, re-plan. Driven by events the vehicle owns rather than by
  the traveller's process, which is what lets a fleet command a vehicle
  from outside it.
- `ShiftControl` (in `ksl.modeling.entity`) — takes a resource off
  shift and back by driving its capacity.
- `FleetSpaceIfc` — the other half of the seam: what and where
  "somewhere" is. A fleet asks a space to name a location and to say how
  far apart two are, and knows nothing else about it.

A `MovableResource` seized by an entity is the passive use of all this. To
put the decision the other way round — a dispatcher that tasks the fleet,
batches, negotiates and takes work back — `FreePathFleet` binds that
machinery to a spatial model. See [`ksl-fleet`](ksl-fleet.md).

**Movable resources**

- `MovableResource` — single-unit movable, seizable resource.
- `MovableResourceWithQ` — same, with a bundled request queue.
- `MovableResourcePool` — set of movable resources with selection /
  allocation rules.
- `MovableResourcePoolWithQ` — pool + bundled queue.
- `MovableResourceRules` — shipped selection / allocation strategies
  (closest-first by default).

**Serialization**

- `DistanceData` — `@Serializable` directed-distance datum.
- `DistancesData` — alias for `List<DistanceData>` (JSON round-trip
  shape for a `DistancesModel`).

---

## 6. Gotchas & best practices

- **Pick the spatial model that matches your distance metric.**
  `DistancesModel` for "route network with measured edges,"
  `Euclidean2DPlane` for "straight-line distance on (x,y),"
  `RectangularGridSpatialModel2D` for "I want lattice / cell
  semantics," `GreatCircleBasedSpatialModel` for "real geography."
  Switching later requires renaming locations and re-asserting
  distances.
- **Cross-model location use throws.** A `Euclidean2DPlane.Point` is
  invalid in a `DistancesModel.distance(...)` call. Validate at the
  authoring boundary; the runtime catches it but the error reads as a
  precondition failure.
- **Bind the spatial model before declaring entities/resources.**
  Assign `spatialModel = ...` *first* in your `ProcessModel`'s `init`.
  Once a `SpatialElement` resolves its spatial model at construction,
  late re-binding doesn't migrate it.
- **`moveTo` uses the entity's velocity by default.** Override per-leg
  with `moveTo(loc, velocity = ...)` when speed varies (loaded vs.
  empty, urgent vs. routine).
- **`MovableResource` is single-unit by design.** Capacity is 0 or 1.
  Use a pool for multiple resources of the same kind.
- **Set `currentLocation` before the first `moveTo`.** A freshly
  created entity has no spatial location until you assign one;
  `moveTo` from an unset location is ambiguous.
- **`addDistance(..., symmetric = true)` is your friend** for routes
  that are the same in both directions. The default is *asymmetric*
  (`symmetric = false`); declaring one direction does not implicitly
  declare the other.
- **Distances are absolute, not edge lists.** `DistancesModel` does
  *not* compose `a → b → c` to derive `a → c`. Declare every pair
  you'll ever query.
- **Velocity is sampled once per move.** No acceleration model. `driveTo`
  and free-path fleet vehicles draw once per journey too, unless
  `velocitySampling` is `PER_STEP`. For variable in-leg speed (slow then
  fast), split the move into legs.

---

## 7. See also

**Related KSL packages**

- `ksl.modeling.entity` — the process view that hosts `moveTo` and
  `move` (the suspending verbs that drive everything in this guide).
  Movable resources live here from the user's perspective even though
  their types are declared here.
- `ksl.modeling.station` — a separate, distance-free queueing-network
  view with its own passive `SResource`; not built on this package.
- `ksl.modeling.agent` — a parallel spatial system aimed at
  agent-based models (statechart-reactive, force dynamics, 3D
  variants). Bridged via `asSpatialModel()` when both views need to
  share coordinates.
- `ksl.utilities.random` — velocity is a `GetValueIfc`; constants,
  random variables, and computed values all plug in directly.

**Other usage guides** *(in `docs/guides/`)*

- `ksl-entity.md` — the process-view package this guide most directly
  serves.
- `ksl-station.md` — uses these resources for movable-server stations.
- `ksl-agent.md` — the parallel spatial system in agent-based models.
- `ksl-fleet.md` — dispatcher-driven vehicles over this substrate
  (`FreePathFleet`), and over a guide path.
- `ksl-transport.md` — the overview: which of the four transport
  subsystems to use, and the measurement that separates them.
- `ksl-modeling.md` — the underlying modeling primitives.
- `ksl-utilities-random.md` — velocity distributions, stream control.

**Examples** *(under `KSLExamples/.../`)*

| Where | Example | Showcases |
|---|---|---|
| `book/chapter8/` | `TandemQueueWithUnconstrainedMovement` | the canonical `DistancesModel` + walking customers |
| `book/chapter8/` | `TandemQueueWithConstrainedMovement` (V1–V3) | movable workers carrying customers between stations |
| `book/chapter8/` | `TestAndRepairShopWithMovableResources` | a richer `MovableResourcePool` example |
| `book/chapter8/` | `StemFairMixerEnhancedWithMovement` | movement layered on a class-aware model |
| `book/chapter8/` | `TandemQueueWithConveyors*` | conveyor + spatial integration |
| `general/spatial/` | `TestSpatialModels` | the four spatial models compared side by side |
| `general/spatial/` | `TransporterExample` | a transporter pattern (pool + spatial queue) |

**KSL Book**

For background on replications, warmup, output analysis, and variance
reduction, see [the KSL Book](https://rossetti.github.io/KSLBook/) —
Chapter 8 covers the movement and material-handling material this
guide accompanies.
