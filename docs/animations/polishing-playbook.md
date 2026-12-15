# Polishing an animation layout

How to take an auto-generated layout and make it worth showing. Written for two readers: someone doing
this by hand with the Swing app, and an agent driving the MCP server. The judgements are the same either
way — only the tool calls differ (see [Doing this over MCP](#doing-this-over-mcp)). An agent asks the
server for this guide with `get_animation_playbook`.

The premise that makes any of this affordable: **a trace and a layout are separate files bound by element
name.** Capture the trace once, then edit the layout freely — no recompiling, no re-running the model.
Every iteration below costs a render, not a simulation.

---

## The loop

1. **Capture** a trace and an auto-layout starting point.
2. **Render a contact sheet** — several frames spread across the run, not one. A layout that reads well at
   `t = 0` (everything idle, every queue empty) can be unreadable at steady state.
3. **Fix defects in the order below.** The order matters: it runs from the ones that change positions to
   the ones that decorate them, so later work is not invalidated by earlier work.
4. **Re-render and look again.** Stop when nothing in the frame is unexplained.

Start from the **auto-layout**. It is what a user actually gets — what the desktop app's *Auto Layout*
button and the MCP `auto_layout` tool both produce — so anything achieved from there is reproducible by them.
It also mines the trace for real positions, flow order, mover homes and observed extent, none of which a
hand-written layout knows.

Keep the polish as a **script that transforms the starting layout**, not as a hand-edited JSON blob. The
script is where each change carries its reason, and it lets the layout be regenerated when the model's
geometry changes. `polish-Example13.py` is the worked example.

---

## When the model has to change

Most polishing needs no model change at all: a trace already carries positions, movement, queues, resource
states and responses. One thing is different. A bare `delay()` has **no geometry and no name**, so it
renders as nothing, and an animation storage binds to a delay's *suspension name* — meaning an unnamed
delay cannot be drawn even in principle. Naming it is a model edit:

```kotlin
delay(myInteractionTimeRV, suspensionName = "ConversationArea")
```

This is metadata. It names a suspension point and touches neither the random number streams nor the
schedule, so every statistic the model produces is unchanged. Prove that rather than asserting it: capture
a trace before and after and diff them with `suspensionName` stripped. If the two are identical, the naming
changed nothing.

**Do not instrument a book example.** The book's models teach modelling, and threading animation concerns
through them puts a second subject into code written to explain one. Copy the model into
`ksl.examples.general.animationbundle.models` and instrument the copy — the student processes are private,
so a subclass cannot override them and a copy is the only option. `AnimatedStemFairMixer` is the worked
example: a copy of chapter 8's `StemFairMixerEnhancedWithMovement` whose sole difference is that its two
bare delays are named.

Movement needs no instrumentation. A `moveTo` already reports the locations it runs between, so paths come
out of the trace on their own.

---

## The defect catalogue

In fix order. Each entry is *symptom → cause → fix*.

Several of these are now handled by the generator itself, marked **auto**. They are still described, because
they remain the things to check, and because a hand-written layout can reintroduce any of them. Most are
also checked by the layout diagnostics (see [Checking your work](#checking-your-work)).

### 1. The process reads in the wrong direction — *auto*

**Symptom.** The first step of the process is on the right, or the flow zig-zags.

**Cause.** Placement that is faithful to the model has no idea which way a reader's eye travels. Classical
MDS in particular fixes only the *shape*: a configuration is determined up to rotation, reflection and
translation, so which end lands on the left is arbitrary.

**Fix.** Re-orient the whole configuration. The generator does this now — `LocationFlow` mines the reading
order from how entities moved and `withReadableOrientation` turns the placement — so reach for this only when
a hand-written layout has gone in backwards, or when the generator declined (it refuses rather than half-turn
when the first and last of the process are not on the outside of the placement). Because a rigid transform preserves every pairwise distance,
this costs nothing — a placement derived from a distance matrix stays a faithful placement. Search all
360° and both reflections for the orientation that satisfies your reading constraints (first step
leftmost, last step rightmost) and then optimise within the survivors — flattest is usually right, since
for a fixed shape spreading horizontally *is* flattening vertically.

**Verify it.** Assert that pairwise distances survive the transform. A sign error in the rotation still
produces a plausible-looking picture, with the wrong distances in it.

**What this cannot fix.** A station the model itself places far from everything else. No rigid transform
brings it in. Either keep the placement faithful and let scale and routes carry the composition, or
abandon the distance-faithful placement and place by hand — but do not quietly distort the distances while
still calling them a distance matrix.

### 2. Stations do not read as "queue + resource" — *auto*

**Symptom.** Long vertical stalks hanging off each station; the eye travels down when the process travels
right.

**Cause.** A queue authored with `growthDegrees = 90.0`, so members stack below the head.

**Fix.** `growthDegrees = 180.0`, head just left of the resource, members growing further left. A row then
reads *members → head → server*, in the same direction as the process. This is what the auto-layout
already does; hand-written layouts are where it goes wrong.

### 3. Everything is too small for the canvas

**Symptom.** A mostly white frame with specks in it.

**Cause.** Element sizes carried over from a small hand-placed canvas, now spread over an arrangement whose
extent comes from real distances.

**Fix.** Size elements to the *arrangement*, not to the old canvas. A useful anchor: the widest block
should be about a fifth of the arrangement's width. That reads as a machine; a twenty-fifth reads as a dot,
and a half reads as a wall.

Remember that **font sizes are world units**, so chrome grows with the elements. Anything sized as a
fraction of the world extent scales correctly; anything left at a constant does not. That now includes a
chart's caption, which takes a share of its own chart's height — so a panel of captions and bars holds
together at any window size instead of the text growing relative to the bars as the window shrinks.

### 4. A multi-server station's queue is tucked under its own block — *auto*

**Symptom.** The queue head disappears behind the leftmost server cell.

**Cause.** A resource is drawn as **one cell per unit of capacity**, in a row centred on its position, so
its half-width is `capacity × size / 2` — not `size / 2`. Assuming a single cell under-reserves the space.

**Fix.** Offset the queue head by the real half-width. Capacity is a property of the *run*, not of the
layout, so read it from the trace (`ResourceStateChanged` carries `capacity`).

### 5. Movers are parked on top of the machines — *auto*

**Symptom.** A worker glyph sits inside a server cell, hiding the entity being worked on.

**Cause.** A movable resource's drawn position resolves through the **location** of the same name. A
machine placed exactly on its location has workers land on it.

**Fix.** Offset the machine from its location. The location then reads as the spot on the floor where a
worker stands, and the machine sits beside it — both more legible and a truer picture. The location's own
open-square marker becomes meaningful: an empty parking spot, covered when a worker is there.

### 6. Stations float in white space — *auto*

**Symptom.** Correctly placed elements with nothing connecting them; large empty regions.

**Fix.** Draw the routes. The generator emits these now, from `EntityRoutes`: the station-to-station moves
that **entities** actually made (`MoveStarted` with `fromLocationName`/`toLocationName`), one `paths` entry
per distinct undirected pair. This costs no invention — every line is a move that happened — and it turns a scatter of
elements into a floor plan.

**Exclude the movers' own repositioning.** A worker will travel anywhere to fetch its next job, so
including `SpatialElementMoved` makes the route graph nearly complete and says nothing about how the system
is routed.

Empty space is also where chrome belongs. A read-out pinned to an edge adds to the emptiness; the same
read-out in the hole the elements left over fills it.

### 7. Four labels land on one point

**Symptom.** Overlapping text at every station.

**Cause.** A station typically attracts its own name, its resource's name, its queue's name and count, and
any mover parked on it — all at the same coordinates.

**Fix.** Hide the redundant ones *before* moving anything, so you are not solving collisions that should
not exist. Usually: hide the location name (it repeats the resource label), hide the queue name (same),
keep the queue's **count** (the only informative part), hide mover labels (they land on whatever the mover
is standing on). Retitle what remains to something a reader recognises — "Diagnostics", not
"DiagnosticWorkers".

Derive label offsets from **glyph size**, never from a constant: a 33-unit machine and a 25-unit worker
need different clearance, and one constant collides with one or the other.

### 8. Colours mean the wrong thing

**Symptom.** A mover camouflages against a station, or reads as a state change.

**Cause.** Red is the resource BUSY colour and green is IDLE. A red mover on a busy station disappears; a
green one looks like a state.

**Fix.** Pick mover hues the state palette does not use.

### 9. Internal elements clutter the picture — *auto*

**Symptom.** The longest line on screen belongs to something that is not part of the system being modelled.

**Fix.** Drop a resource pool's own queue (movers waiting to be assigned), and keep `maxShown` near the
length the queue actually reaches. A queue's extent line is `spacing × maxShown`, so a generous `maxShown`
advertises a capacity that never occurs and dominates the frame.

### 10. Seen from one corner, things hide and panels collide

**Symptom.** In the isometric view a queue disappears behind the block of its own station, a station's name
lands on the face of the block beside it, and the notes, keys and bars beside the system slide over one
another with the clock on top.

**Cause.** The isometric view looks from the corner where x and y are largest unless the view names another
(its `corner`), so whatever lies behind a block, on its side away from that corner, is hidden by it, the more
the taller the block. A queue growing back from its station
lies exactly there. Text and displays lie on the floor, so a column of panels laid out for the view from
above becomes one diagonal band.

**Fix.** Make work stations as low as benches (a stated height of about a third of their width) or turn a
queue toward the viewer. Name a station on its resource, whose label rides on top of the block, not on
its place on the floor. Put the notes and keys in one layer and the displays in another, and hide both in
the isometric view (`plan_and_isometric` in `polishkit.py` does this); keep the captions that name things on
the floor out of the notes layer. Where a block must stay tall, the view can look from another corner instead
(its `corner`), one from which the queue lies in front of the block.

---

## Checking your work

- **Run the diagnostics.** *Check* in the app's Layout tab (or `check_animation_layout`) judges the layout
  across a run, at rest and at moments spread over it and at each queue's peak, and lists what it finds,
  each with the fix where one can be computed. *Tidy* (`tidy_animation_layout`) applies those fixes one at a
  time and keeps each only if it removes its defect without adding another. What it leaves is for a person
  to decide.

  | Check | What it finds |
  |---|---|
  | `flow-direction` | the flow's first resource drawn to the right of its last (1) |
  | `queue-direction` | a queue growing towards or across its resource instead of away (2) |
  | `queue-under-resource` | a queue's head inside a resource's block (4), or its line, at the longest the queue gets, running under another resource's block |
  | `mover-on-resource` | a location, or a mover at rest, inside a resource's block (5) |
  | `elements-overlap` | two elements drawn over one another |
  | `display-over-elements` | a bar, plot or read-out covering an element |
  | `label-overlap` | two labels on one spot (7) |
  | `label-over-block` | a label covering a quarter or more of a resource's or a storage's block, other than that resource's own name and count |
  | `state-color` | an entity, mover or cart in a colour that means a state (8) |
  | `too-small` | the widest block under a twenty-fifth of the arrangement's width (3) |
  | `queue-too-short`, `queue-too-long` | a queue that shows fewer than it holds, or far more |
  | `missing-route` | two places entities travel between with nothing drawn between them (6) |
  | `outside-its-area` | something an area holds drawn outside the area's boundary |
  | `inside-another-area` | something inside an area's region that the area does not hold, which vanishes when the area is collapsed |
  | `hidden-behind` | in the isometric view only: an entity or agent (in a queue, a storage or on its way), a mover, a vehicle, a station or a place mostly hidden behind a nearer block (10) |

  The checks judge the layout from above. An isometric view is judged from above as well and, on top of that,
  for what stands in front of what: pass `projection: isometric` to `check_animation_layout`, or name an
  isometric view.

  Without a run, what needs the run is not judged: the flow's direction, queue lengths and directions, labels
  and displays during the run, entity colours and routes. Check with a run whenever there is one.
- **Render several frames across the run**, including the last. Idle-green end states and busy mid-run
  states fail differently.
- **Compare the two renderers.** The desktop canvas and the web player are separate implementations of the
  same layout. Exporting the same layout to HTML and comparing at a matched time is a cheap parity check —
  it is how the bar-caption difference in `SceneBuilder` was found.
- **Nothing in the frame should be unexplained.** If you cannot say what a mark means, a reader cannot
  either.

---

## Doing this over MCP

The same loop, driven by tools, usually with the modeler in it: the agent proposes, shows frames, and the
modeler says what to keep and what to fix, and may edit by hand in the app in between. The two meet in one
file, the model's **working layout** in `<workspace>/KSLAnimation/<Model>/layouts/`, which the desktop app
opens and reloads when it changes. Each turn starts from that file as it is now. The layout tools' `model`
is the model's own name, the `modelName` that `describe_model` reports, which is how the app names the
folder; it is often not the model's id in its bundle.

| Step | Tool | Notes |
|---|---|---|
| 1. Capture | `run_model` with `tracing=true` | The trace every later step reads. |
| 2. Starting layout | `auto_layout`, then `save_animation_layout` | Pass the run's `resultId` so the trace is mined for real positions, flow order and mover homes; saving makes it the working layout. |
| 3. Read the facts | `get_trace_facts` | Capacities, flow order, each queue's peak and when it happens, routes, storage crowds, quiet stretches. |
| 4. Look at it moving | `render_animation_frames` with `model` and `layoutName` | Frames at chosen times: pick the moments the facts point to (a queue at its peak), not only evenly spread ones. A few come back as images, all as links to show the modeler. `projection: isometric` draws the view from one corner. |
| 5. Keep a version | `save_layout_version` | Before each round of changes, so "I liked the previous one" is one call: `restore_layout_version`. `list_animation_layouts` lists them. |
| 6. Edit | `edit_animation_layout` | One named change per operation (move, label, queue, resource, storage, display, bar, plot, caption, clock, colours, title, canvas), applied all or none. Its list of changes is the account to give the modeler. |
| 7. Check the edit | `validate_animation_layout`, then `check_animation_layout` | The first catches names that do not exist in the model; a misspelt element name silently draws nothing. The second, given the run's `resultId`, lists the defects across the run, each with the `edit_animation_layout` operations that fix it. |
| 7a. Tidy | `tidy_animation_layout` | Applies every computable fix that leaves the layout better and saves the working layout; reports what it changed and what it left. Save a version first. |
| 8. The whole run | `render_animation_html` | The live animation in one self-contained page, to hand to the modeler. |

`open_animation_layout` reads the working layout at the start of a turn, since the modeler may have
changed it. `render_animation_layout` draws the layout at rest, without the run: positions and sizes only.

Two things an agent should know:

- **Do not judge a layout from a picture at rest.** Queue lengths, mover positions and label collisions
  only exist during replay. A layout drawn at rest will happily look clean while every station is
  unreadable at steady state; judge it from frames of the run.
- **The trace is the source of facts.** Capacity, routes, which queues actually fill, how long the run is
  — read them from the trace rather than assuming. Several fixes above (4 and 6 in particular) are
  impossible without it.

---

## Reproducing the worked example

```bash
# 1. capture the trace, an auto-layout starting point, and the example's own layout
#    (re-running overwrites the trace but never a layout you have started polishing)
./gradlew :KSLExamples:showcaseCapture -PmodelName=Example13MovableResources -Pout=build/showcase
./gradlew :KSLExamples:showcaseCapture -PmodelName=list      # everything capturable

# 2. apply the polish; publish converts build/showcase/polished/*.lay.json into the .lay.toml
#    files that ship, keyed <bundleId>/<modelId>
python3 docs/animations/polish-Example13.py
./gradlew :KSLExamples:publishAnimationLayouts

# 3. a contact sheet of frames across the run
./gradlew :KSLAppSwingAnimation:renderFrames \
  -Ptrace=build/showcase/Example13MovableResources.atf \
  -PlayoutFile=build/showcase/polished/Example13MovableResources.lay.json \
  -Pframes=6 -Pout=build/showcase/sheet -Pw=1000 -Ph=850

# 4. the same layout in the browser, for the parity check
./gradlew :KSLApp:exportAnimationHtml \
  -Ptrace=build/showcase/Example13MovableResources.atf \
  -PlayoutFile=build/showcase/polished/Example13MovableResources.lay.json \
  -Pout=build/showcase/Example13.html
```

Note `-PlayoutFile`, not `-Playout`, and `-PmodelName`, not `-Pmodel`: Gradle's `Project` already owns
`layout` and `model`, so `hasProperty` is always true and what arrives is the `Project` member, not your
value. A task that reads them silently ignores what you passed.


---

## Agent models are a different job

Almost none of the placement work above applies. The space comes from the model, the agents carry their own
coordinates, the generator frames both, and obstacle walls come out of the model's own geometry. Three
things do need doing, and they are the whole job:

- **Colour has to mean something.** State colours are assigned from a categorical palette in sorted-name
  order, which is deterministic and arbitrary. On an SIR model that produced blue *Infected* and green
  *Susceptible* — worse than no colouring, because red already reads as "bad" and a reader will trust it.
  Set them, and key every other coloured thing in the frame to the same assignments.
- **A field of dots needs a panel.** No clock, no counts, no scale. Put the chrome in a column beside the
  space rather than a strip beneath it: agent spaces are usually square, and a side panel makes the frame
  landscape. Start it *below* the top-right corner, which the screen-space legend owns and no layout can
  move. Give related counts one shared scale so their lengths can be compared — that is what makes an SIR
  crossover or a room emptying legible at a glance.
- **Check how much of the run is dead.** An agent model often finishes long before its replication does. The
  epidemic here cleared at t=38 of 120 and the evacuation at t=14.7 of 60, so most of both animations was a
  finished simulation. That is a model setting, and for a showcase it is worth fixing at the source.

Note that the grid space's origin is **not** where its agents are drawn: an agent's position is its cell
coordinate plus a fixed half-cell centring offset. Moving the space to make room for chrome slides every
agent off the grid it is standing on.

---

## Vehicle models are a different job too

A guide path's geometry belongs to the model, so the layout never redraws it: it only places it, by an
offset, a scale and a separation per floor. The ten `polish-<vehicle model>.py` scripts are the worked
examples, and the kit's vehicle helpers carry the mechanics.

- **Frame the path, then move everything with it.** `frame_path` sets the offset (and scale) and shifts every
  placed element by the same amount. Scaling also scales the floor separation, which is added after the
  scale. After changing the separation, `snap_locations` re-places stations at the intersections they name,
  since upper-floor stations move by an amount no translation captures.
- **North up.** A model's y axis usually points north and the screen's points down. A negative scale turns
  the path through 180 degrees, a rotation and not a mirror, so the direction of travel survives.
- **Red means blocked, so nothing else may be red.** Closures go amber; carts never take red, grey or orange
  (blocked, halted, charging); resources beside the path drop the default red busy colour; a free-path
  mover gets a `busyColor` of its own hue, or its carrying ring is drawn red.
- **Name carts in a key, not on the glyph.** Carts queue nose to tail exactly when the picture is most
  interesting, and labels on the glyphs collide there.
- **Draw where loads wait.** The transport system's pickup hold is never auto-placed, and in an active fleet
  it is the only place a waiting load is. When every load waits at one station, place the hold queue there;
  when they wait at several, one queue would misplace most of them, so count them in a bar instead.
- **A walk across the aisle is a delay.** Name it (`crossOnFoot` takes a `suspensionName`) and draw it as a
  progress belt across the crossing; prove the trace is otherwise identical, as above.
- **Render the moments that matter.** `renderFrames -Ptimes=t1,t2` draws chosen instants: a closure held, a
  cart blocked, a queue at its longest. Even spacing rarely lands on them. Read the times from the trace.

## What the generator already does

Worth knowing before polishing, so effort goes where it is needed. From the trace, `auto_layout` recovers:

| From | Accumulator | Used for |
|---|---|---|
| Seize order | `FlowOrder` | resources in flow-ordered columns, and each queue paired to its server |
| `StationEntered` order | `StationFlow` | network stations in a left-to-right lane |
| Entity movement order | `LocationFlow` | which end of a venue the process starts at |
| Entity moves between locations | `EntityRoutes` | the routes drawn between places |
| Arrival-then-seize | `ResourceLocations` | which location each machine stands at |
| `ResourceStateChanged` | `ResourceCapacities` | how wide a machine's block is, so its queue head clears it |
| `QueueLengthChanged` | `QueuePeaks` | how long to draw a queue's extent line |
| Named / bare delays | `DelayStorages` | which storages exist at all |
| A grid's blocked cells | model geometry | walls, drawn from what the model actually blocks |
| A grid's cell costs | model geometry | ground that is passable but slow, shaded by what it costs |

What it does **not** do, and will not: retitle anything ("DiagnosticWorkers" → "Diagnostics"), decide which
storage style suits a stage, choose colours against the resource-state palette, write a caption, or judge
that one element is more important than another. Those are the polish.
