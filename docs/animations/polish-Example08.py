#!/usr/bin/env python3
"""Polished showcase layout for Example08ConveyorTandem — a conveyor at its simplest.

One belt, four anchors, two workers: the introduction to the paradigm that Example 18 then bends into a
loop. The generator now places the workers on the anchors they serve (a part getting off a belt counts as
arriving), so the polish is scale, chrome, and making the belt look like a belt.
"""
import polishkit as kit

d, facts = kit.load("Example08ConveyorTandem")

kit.shift(d, 0.0, 96.0)
SIZE = 40.0
W, H = 1160.0, 680.0
d["title"] = "Tandem queue with a conveyor — parts ride between stations"
d["width"], d["height"] = W, H

place = {r["resourceName"]: (r["position"]["x"], r["position"]["y"]) for r in d["resources"]}
kit.station_row(d, facts, place, SIZE)
# Station 2's queue is the jam this model exists to show, twenty-odd parts at its worst: grown back along the
# belt it would run under station 1, so it hangs straight down from station 2, below the belt.
x2, y2 = place["worker2"]
kit.queue_down(d, facts, "worker2:Q", x2, y2 + 52.0, 15.0)
for oc in d["objectClasses"]:
    oc["size"] = round(SIZE * 0.34, 1)
    oc["color"] = "#1f77b4"

# A belt draws one square per cell at half its declared width, so left at the default the cells are specks
# with gaps between them. Sized from the pitch, they nearly touch and read as a conveyor.
belt = d["conveyors"][0]
anchors = dict(zip(facts.conveyor["anchorLocations"], facts.conveyor["anchorCells"]))
span_x = max(l["position"]["x"] for l in d["locations"]) - min(l["position"]["x"] for l in d["locations"])
belt["width"] = round(span_x / max(1, max(anchors.values())) * 1.75, 1)
belt["color"] = "#5b6470"
belt["showDirection"] = True

SHORT = {"worker1": "Station 1", "worker2": "Station 2"}
d["labels"] = (
    [kit.rename("RESOURCE", n, t, -(SIZE / 2 + 13)) for n, t in SHORT.items()]
    + [kit.count_only("QUEUE", "worker1:Q", dy=SIZE * 0.62), kit.count_only("QUEUE", "worker2:Q", dx=14.0, dy=4.0)]
    + [kit.hide("LOCATION", n) for n in ("Station1", "Station2")]
)

d["clocks"] = [kit.clock(36.0, 52.0, 22.0)]
d["background"] = list(d.get("background", [])) + [
    kit.text("Parts ride a belt between an entrance, two work stations and an exit.", 36.0, 96.0, 15.0),
    kit.text("Each square is one cell of the conveyor and fills when a part occupies it, so the belt shows",
             36.0, 130.0, 13.0, "#999999"),
    kit.text("its own load. Cells are a resource in their own right: a part that cannot get on waits at the",
             36.0, 151.0, 13.0, "#999999"),
    kit.text("entry, and the queue at station 2 is what happens when the far end cannot keep up.",
             36.0, 172.0, 13.0, "#999999"),
]
d["bars"] = [
    kit.bar("ConveyorTQ:NumInSystem", 36.0, 470.0, 340.0, 24.0,
            facts.scale_for("ConveyorTQ:NumInSystem"), "Parts in the system"),
    # Right of the column station 2's queue hangs in.
    kit.bar("Conveyor:NumOccupiedCells", 700.0, 470.0, 340.0, 24.0,
            facts.scale_for("Conveyor:NumOccupiedCells"), "Belt cells occupied", color="#5b6470"),
]
# Seen from one corner, a queue waits on the far side of its station, so a block as tall as it is wide would
# stand in front of the parts waiting for it. Work stations are benches: a third of their width high.
d["appearance"] = [kit.look("RESOURCE", r["resourceName"], height=round(SIZE / 3, 1)) for r in d["resources"]]
# From above, where a replay opens, and from above one corner, with things standing up.
kit.plan_and_isometric(d)
kit.save(d, "Example08ConveyorTandem")
