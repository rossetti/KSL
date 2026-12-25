/*
 * The KSL provides a discrete-event simulation library for the Kotlin programming language.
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

package ksl.modeling.entity

import kotlinx.serialization.Serializable
import ksl.animation.AnimationEvent
import ksl.controls.ControlType
import ksl.controls.KSLControl
import ksl.modeling.queue.QueueCIfc
import ksl.modeling.variable.Response
import ksl.modeling.variable.ResponseCIfc
import ksl.modeling.variable.TWResponse
import ksl.modeling.variable.TWResponseCIfc
import ksl.simulation.KSLEvent
import ksl.simulation.ModelElement
import ksl.utilities.Interval

/**
 *  Returns the total number of available cells within the list.
 *  The count is regardless of the sequential nature of the cells.
 *  That is, regardless of whether intermediate cells are not available.
 *  This is simply the total number available.
 */
@Suppress("unused")
fun List<Conveyor.Cell>.numAvailable() : Int {
    var cnt = 0
    for(cell in this){
        if (cell.isAvailable){
            cnt++
        }
    }
    return cnt
}

/**
 *  Returns true if and only if all cells in the list are available.
 */
fun List<Conveyor.Cell>.allAvailable() : Boolean {
    for(cell in this.asReversed()){
        if (cell.isUnavailable){
            return false
        }
    }
    return true
}

/** A conveyor consists of a series of segments. A segment has a starting location (origin) and an ending location
 * (destination) and is associated with a conveyor. The start and end of each segment represent locations along
 * the conveyor where entities can enter and exit.  A conveyor does not utilize a spatial model. The locations
 * associated with its segments are names. Thus, movement on the conveyor is disassociated with any spatial model
 * associated with the entity using the conveyor, and riding a conveyor does not change the entity's current
 * location. The modeler is responsible for updating the entity's location, if the model uses one.
 *
 * A conveyor has a cell size, which represents the length of
 * each cell on all segments of the conveyor. A conveyor also has a maximum permitted number of cells that can be
 * occupied by an item riding on the conveyor.  A conveyor has an [initialVelocity].  Each segment moves at the same
 * velocity.
 *
 * Each segment has a specified length that is divided into a number of equally sized contiguous cells.
 * The length of any segment must be an integer multiple of the conveyor's cell size so that each segment will have
 * an integer number of cells to represent its length. If a segment consists of 12 cells and the length of the conveyor
 * is 12 feet then each cell represents 1 foot. If a segment consists of 4 cells and the length of the segment is 12 feet,
 * then each cell of the segment represents 3 feet.  Thus, a cell represents a generalized unit of distance along the segment.
 * Segments may have a different number of cells because they may have different lengths.
 *
 * The cells on a conveyor are numbered from 1 to n, with 1 at the entry of the first segment, and n at the exit of
 * the last segment, where n is the number of cells for the conveyor.
 *
 * Items that ride on the conveyor must be allocated cells and then occupy the cells while moving on the conveyor.  Items
 * can occupy more than one cell while riding on the conveyor.  For example, if the conveyor has 5 cells (1, 2, 3, 4, 5) and
 * the item needs 2 cells and is occupying cells 2 and 3, then the front cell associated with the item is cell 3 and the
 * rear cell associated with the item is cell 2.
 *
 * An entity trying to access the conveyor at an entry cell of the conveyor, waits until it can block the cell. A request
 * for entry on the conveyor will wait for the entry cell if the entry cell is unavailable (blocked or occupied) or if
 * another item is positioned to use the entry cell. Requests at an entry gain access in turn: a request waits while
 * another request is ahead of it at the same entry, even if it would fit. By default, an item riding on the conveyor
 * that is about to move into the entry cell goes first, and the request waits for it; `enteringPriorityAt` reverses
 * this at an entry. So that items can enter nose to tail, the request whose turn it is may block the entry cell while
 * the cell is still occupied by an item that is fully on the conveyor, whose rear cell it is, and that the next cell
 * move will move. The entering item then covers the entry cell as that item leaves it, and items that always wait to
 * enter are carried one every (cells per item) cell travel times.  Once
 * the entity has control of the entry cell, this creates a blockage on the conveyor, which may restrict conveyor movement.
 * For a non-accumulating conveyor the blockage stops all movement on the conveyor. For accumulating conveyors, the blockage
 * restricts movement behind the blocked cell.  Gaining control of the entry cell does not position the entity
 * to ride on the conveyor. The entity simply controls the entry cell and causes a blockage. The entity is not on the conveyor
 * during the blockage.
 *
 * If the entity decides to ride on the conveyor, the entity will be allocated
 * cells based on its request and occupy those cells while moving on the conveyor. First, the entity's request is
 * removed from the request queue and positioned to enter the conveyor at the entry cell. To occupy a cell, the entity
 * must move the distance represented by the cell (essentially covering the cell).  Thus, an entering entity takes
 * the time needed to move through its required cells before being fully on the conveyor.  An entity occupies a cell during the
 * time it traverses the cell's length. Thus, assuming a single item, the time to move from the start of a segment
 * to the end of the segment is the time that it takes to travel through all the cells of the segment, including the
 * entry cell and the exit cell.
 *
 * When an entity riding on the conveyor reaches its destination (an exit cell), the entity causes a blockage on the conveyor.
 * For a non-accumulating conveyor, the entire conveyor stops.  For an accumulating conveyor, the blockage restricts movement
 * behind the blockage causing items behind the blockage to continue to move until they cannot move forward. When an entity
 * exits the conveyor, there will be a delay for the entity to move through the cells that it occupies before the entity
 * can be considered completely off of the conveyor. Thus, exiting the conveyor is not assumed to be instantaneous. This implementation
 * assumes that the entity must move through the occupied cells to get off the conveyor.  Any delay to unload the item
 * from the conveyor will be in addition to the exiting delay.  Thus, a modeling situation in which the entity is picked up
 * off the conveyor may need to account for the "extra" exiting delay. This implementation basically assumes that the item
 * is pushed through the occupying cells at the end of the conveyor in order to exit. Scenarios where the item is
 * picked up would not necessarily require the time to move through the cells.
 *
 * A conveyor is considered circular if the entry location of the first segment is the same as the exit location of the last segment.
 *
 * To construct a conveyor, use the supplied builder or specify the segment data.
 *
 * @param parent the containing model element
 * @param velocity the initial velocity of the conveyor
 * @param segmentData the specification of the segments
 * @param maxEntityCellsAllowed the maximum number of cells that an entity can occupy while riding on the conveyor
 * @param name the name of the conveyor
 */
class Conveyor @JvmOverloads constructor(
    parent: ModelElement,
    segmentData: ConveyorSegments,
    conveyorType: Type = Type.ACCUMULATING,
    velocity: Double = 1.0,
    val maxEntityCellsAllowed: Int = 1,
    name: String? = null
) : ModelElement(parent, name) {
    init {
        require(maxEntityCellsAllowed >= 1) { "The maximum number of cells that can be occupied by an entity must be >= 1" }
        require(segmentData.isNotEmpty()) { "The segment data must not be empty." }
        require(velocity > 0.0) { "The initial velocity of the conveyor must be > 0.0" }
    }

    @Serializable
    enum class Type {
        ACCUMULATING, NON_ACCUMULATING
    }

    var conveyorType: Type = conveyorType
        private set(value) {
            field = value
        }

    @set:KSLControl(controlType = ControlType.BOOLEAN)
    var accumulating: Boolean = (conveyorType == Type.ACCUMULATING)
        set(value) {
            require(model.isNotRunning) {"The model must not be running when changing the conveyor type"}
            if (value){
                conveyorType = Type.ACCUMULATING
            } else {
                conveyorType = Type.NON_ACCUMULATING
            }
            field = value
        }

    var defaultMovementPriority = KSLEvent.DEFAULT_PRIORITY + 1

    /**
     * The initial velocity is the default movement velocity through cells on the
     * conveyor.  Changing the initial velocity will change the velocity that is
     * set at the beginning of each replication.
     */
    @set:KSLControl(
        controlType = ControlType.DOUBLE,
        lowerBound = 0.0
    )
    var initialVelocity: Double = velocity
        set(value) {
            require(value > 0.0) { "The initial velocity of the conveyor must be > 0.0" }
            field = value
        }

    internal val myExitingHoldQ = HoldQueue(this, "${this.name}:ExitingHoldQ")
    /**
     *  Holds entities that are suspended because they are in the process of exiting the conveyor.
     */
    @Suppress("unused")
    val exitingHoldQ: QueueCIfc<ProcessModel.Entity>
        get() = myExitingHoldQ

    internal val myRidingHoldQ = HoldQueue(this, "${this.name}:RidingHoldQ")
    /**
     *  Holds entities that are suspended because they are in the process of riding the conveyor.
     */
    @Suppress("unused")
    val ridingHoldQ: QueueCIfc<ProcessModel.Entity>
        get() = myRidingHoldQ

    internal val myAccessingHoldQ = HoldQueue(this, "${this.name}:AccessingHoldQ")
    /**
     *  Holds entities that are suspended because they are in the process of accessing the conveyor.
     */
    @Suppress("unused")
    val accessingHoldQ: QueueCIfc<ProcessModel.Entity>
        get() = myAccessingHoldQ

    init {
        statisticalReportingForHoldQueues(false)
    }

    private val conveyorSegments: ConveyorSegments = segmentData

    val cellSize: Int = conveyorSegments.cellSize

    // the totality of cells representing space on the conveyor
    val conveyorCells: List<Cell>

    val numOccupiedCells: Int
        get() {
            var sum = 0
            for (cell in conveyorCells) {
                if (cell.isOccupied) {
                    sum++
                }
            }
            return sum
        }

    // the cells associated with each entry location
    private val myEntryCells = mutableMapOf<String, Cell>()
    val entryCells: Map<String, Cell>
        get() = myEntryCells

    // the cells associated with each exit location
    private val myExitCells = mutableMapOf<String, Cell>()
    @Suppress("unused")
    val exitCells: Map<String, Cell>
        get() = myExitCells

    // holds the queues that hold requests that are waiting to use the conveyor associated with each entry location
    private val myAccessQueues = mutableMapOf<String, ConveyorQ>()
    @Suppress("unused")
    val accessQueues: Map<String, QueueCIfc<ConveyorRequest>>
        get() = myAccessQueues

    // holds the requests that have requested to ride after blocking an entry cell
    private val positionedToEnter = mutableMapOf<Cell, ConveyorRequest>()

    // items transferring onto this conveyor that wait, still on the conveyor they are leaving, for an entry cell
    // of this conveyor to be free: the entry cell and the request on the conveyor being left
    private val myWaitingToLand = mutableMapOf<Cell, ConveyorRequest>()

    /**
     *  Entry cells granted to a request whose entity has not yet resumed to block them. The cell is not blocked
     *  until the entity runs, so without this a second request could be granted the same cell in the same
     *  instant, and one of the two would never enter.
     */
    private val myGrantedEntries = mutableMapOf<Cell, ConveyorRequest>()

    /** indicates if entering items have priority at entry cell over items riding on the conveyor
     *  The default is no priority (false)
     */
    private val enteringPriority = mutableMapOf<String, Boolean>()

    fun hasItemPositionedToEnter(): Boolean = positionedToEnter.isNotEmpty()

    val segments: List<CSegment>

    init {
        // constructs the cells based on the segment data
        val cells = mutableListOf<Cell>()
        val segs = mutableListOf<CSegment>()
        for (segment in conveyorSegments.segments) {
            val numCells = segment.length / cellSize
            var entryCell: Cell?
            var exitCell: Cell?
            require(numCells >= 2) { "There must be at least 2 cells on each segment" }
            for (i in 1..numCells) {
                if (i == 1) {
                    entryCell = Cell(CellType.ENTRY, segment.entryLocation, segment, cells)
                    myEntryCells[segment.entryLocation] = entryCell
                    enteringPriority[segment.entryLocation] = false
                    myAccessQueues[segment.entryLocation] =
                        ConveyorQ(this, "${this.name}:${segment.entryLocation}:AccessQ")
                } else if (i == numCells) {
                    exitCell = Cell(CellType.EXIT, segment.exitLocation, segment, cells)
                    myExitCells[segment.exitLocation] = exitCell
                } else {
                    Cell(CellType.INNER, null, segment, cells)
                }
            }
        }
        require(cells.size >= 2) { "There must be 2 or more cells for the conveyor" }
        if (cells.size == 2) {
            require(cells.first().isEntryCell && cells.last().isExitCell) { "With 2 cells, there must be an entry cell and an exit cell." }
        }
        conveyorCells = cells.toList()
        for ((index, segment) in conveyorSegments.segments.withIndex()) {
            segs.add(CSegment(index + 1, myEntryCells[segment.entryLocation]!!, myExitCells[segment.exitLocation]!!))
        }
        segments = segs.toList()
        statisticalReportingForSegmentUtilization(false)
    }

    private val myNumOccupiedCells =
        TWResponse(this, "${this.name}:NumOccupiedCells", allowedDomain = Interval(0.0, conveyorCells.size.toDouble()))
    @Suppress("unused")
    val numberOfOccupiedCells: TWResponseCIfc
        get() = myNumOccupiedCells

    private val myCellUtilization = Response(this, "${this.name}:CellUtilization")
    @Suppress("unused")
    val cellUtilization: ResponseCIfc
        get() = myCellUtilization

    /**
     * The event associated with the movement of the items on the conveyor.
     * When this event is scheduled, this means that items are moving (traversing) through
     * the next cell, or exiting through their last cell to exit the conveyor. We
     * always allow the traversal to complete.
     *
     * The event will be set to null under the following conditions:
     * a) non-accumulating conveyor: a blockage exists or there are no items on the conveyor
     * b) accumulating conveyor: there are no items that can move due to blockages or no items on the conveyor
     */
    private var endCellTraversalEvent: KSLEvent<Nothing>? = null

    /**
     *  The time that remained of a cell move when it was paused, or NaN when no move is paused. The next cell
     *  move scheduled takes this time instead of a full cell travel time, so a pause costs exactly its length.
     */
    private var pausedTimeRemaining: Double = Double.NaN

    /**
     *  indicates if the conveyor has been stopped via the stopConveyor() function
     */
    var isStopped: Boolean = false
        private set

    /**
     *  Controls whether hold queue using within suspending functions
     *  accessConveyor(), rideConveyor(), exitConveyor() report
     *  statistics on the summary reports.
     *  @param option true means reporting occurs
     */
    fun statisticalReportingForHoldQueues(option: Boolean){
        myAccessingHoldQ.waitTimeStatOption = option
        myAccessingHoldQ.defaultReportingOption = option
        myRidingHoldQ.waitTimeStatOption = option
        myRidingHoldQ.defaultReportingOption = option
        myExitingHoldQ.waitTimeStatOption = option
        myExitingHoldQ.defaultReportingOption = option
    }

    /**
     *  Controls whether queues at conveyor entry cells (access points)
     *  have their statistics appear on summary output.
     *  The default is to have the results appear. This function turns
     *  reporting on or off for all access queues.  Individual control
     *  is available via the accessQueues property.
     *
     *  @param option  true means the results appear, false they do not
     */
    fun statisticalReportingForConveyorAccessQueues(option: Boolean){
        for((_, queue) in myAccessQueues){
            queue.defaultReportingOption = option
            queue.waitTimeStatOption = option
        }
    }

    /**
     *  Turns on or off the default reporting for the utilization and time average
     *  number of busy cells for each segment of the conveyor.  By default,
     *  the reporting for segments is off.
     *  @param option the option for reporting. True means reporting occurs
     */
    @Suppress("unused")
    fun statisticalReportingForSegmentUtilization(option: Boolean) {
        for (seg in segments) {
            seg.myNumOccupiedCells.defaultReportingOption = option
            seg.cellUtilization.defaultReportingOption = option
        }
    }

    /** The former, misspelled name of [statisticalReportingForSegmentUtilization]. */
    @Deprecated(
        "Misspelled; use statisticalReportingForSegmentUtilization.",
        ReplaceWith("statisticalReportingForSegmentUtilization(option)")
    )
    @Suppress("unused")
    fun statsticalReportingForSegmentUtilization(option: Boolean) = statisticalReportingForSegmentUtilization(option)

    /**
     *  Returns the queue that holds requests that are waiting to access the
     *  conveyor at the supplied [location]
     */
    fun accessQueueAt(location: String): QueueCIfc<ConveyorRequest> {
        require(myAccessQueues.contains(location)) { "The origin ($location) is not a valid entry location on the conveyor" }
        return myAccessQueues[location]!!
    }

    /**
     *  Sets who goes first at [entryLocation] when a request is waiting to enter and an item riding on the conveyor
     *  is about to move into the entry cell. By default (false) the riding item goes first, and the request waits
     *  until no riding item is about to move into the cell. With true, the waiting request goes first: it may take
     *  control of the entry cell, and the riding item waits behind the blockage. Requests at an entry gain access in
     *  turn either way.
     */
    fun enteringPriorityAt(entryLocation: String, priority: Boolean) {
        require(entryLocations.contains(entryLocation)) { "The location (${entryLocation}) is not an entry location for (${name})" }
        enteringPriority[entryLocation] = priority
    }

    /**
     *  The current velocity of the conveyor. A change will remain in effect
     *  until the end of a replication, at which time the velocity will be reset
     *  to the initial velocity associated with the conveyor at time 0.0
     */
    var velocity: Double = velocity
        set(value) {
            require(value > 0.0) { "The velocity of the conveyor must be > 0.0" }
            field = value
        }

    /**
     * The time that it takes an item on the conveyor to
     * travel through a cell in order to fully occupy the cell. This is
     * based on the cell size and the velocity of the conveyor.
     */
    val cellTravelTime: Double
        get() = cellSize / velocity

    /**
     *  Indicates if the conveyor's segments form a loop such that
     *  the location associated with the first segment is the same
     *  as the ending location of the last segment
     */
    val isCircular = conveyorSegments.isCircular

    /**
     *  The locations that can be used to enter (get on) the conveyor.
     */
    val entryLocations = conveyorSegments.entryLocations

    /**
     *  The locations that can be used as points of exit on the conveyor.
     */
    val exitLocations = conveyorSegments.exitLocations

    /**
     *  Determines if the [end] location is reachable from the [start] location.
     *  A location is reachable if the item can ride on the conveyor from
     *  the start location to the end location without exiting the conveyor.
     */
    fun isReachable(start: String, end: String): Boolean {
        return conveyorSegments.isReachable(start, end)
    }

    /**
     *  Determines if an item that needs [numCellsNeeded] cells can get on at the [start] location and ride to the
     *  [end] location: [end] must be reachable from [start], and the cells from the entry cell at [start] to the
     *  exit cell at [end] must number at least [numCellsNeeded], so that the item is fully on the conveyor by the
     *  time it reaches [end]. A ride that begins at an entry location must satisfy this.
     */
    fun canRide(start: String, end: String, numCellsNeeded: Int): Boolean {
        if (!isReachable(start, end)) {
            return false
        }
        val entryCell = myEntryCells[start] ?: return false
        val exitCell = myExitCells[end] ?: return false
        val numCells = if (exitCell.index >= entryCell.index) {
            exitCell.index - entryCell.index + 1
        } else {
            // around a circular conveyor
            conveyorCells.size - entryCell.index + exitCell.index + 1
        }
        return numCells >= numCellsNeeded
    }

    /**
     * A list of all conveyor requests that are currently associated with (occupying)
     * cells on the conveyor in the order from the furthest along (closest to the exit location of the last segment)
     * to the nearest request (closest to the entry location of the first segment).
     */
    @Suppress("unused")
    fun conveyorRequests(): List<ConveyorRequestIfc> {
        return conveyorRequests(conveyorCells)
    }

    /**
     *  Returns a list of items that are associated with
     *  the supplied cell list, ordered from the furthest cell to the closest cell
     *  based on the direction of travel on the conveyor.
     */
    private fun conveyorRequests(cellList: List<Cell>): List<ConveyorRequestIfc> {
        val list = mutableSetOf<ConveyorRequestIfc>()
        for (cell in cellList.reversed()) {
            val item = cell.item
            if (item != null) {
                list.add(item)
            }
        }
        return list.toList()
    }

    /**
     * If any of the cells of the conveyor are occupied by an entity,
     * then return true; otherwise, if there are no entities occupying
     * cells, return false.
     */
    fun isOccupied(): Boolean {
        for (cell in conveyorCells) {
            if (cell.isOccupied) {
                return true
            }
        }
        return false
    }

    /**
     *  Returns a list of the cells that are blocked in the
     *  order of cell number.
     */
    @Suppress("unused")
    fun blockedCells(): List<Cell> {
        return conveyorCells.filter { it.isBlocked }
    }

    /**
     * The entry locations that are blocked and the corresponding blocked cell
     */
    @Suppress("unused")
    fun blockedEntryCells(): Map<String, Cell> {
        return myEntryCells.filterValues { it.isBlocked }
    }

    /**
     *  The exit locations that are blocked and the corresponding blocked cell
     */
    @Suppress("unused")
    fun blockedExitCells(): Map<String, Cell> {
        return myExitCells.filterValues { it.isBlocked }
    }

    /**
     *  Checks if the conveyor has any blocked cells. A cell can be blocked
     *  for entry or for exit.
     */
    fun hasBlockedCells(): Boolean {
        for (cell in conveyorCells) {
            if (cell.isBlocked) {
                return true
            }
        }
        return false
    }

    /**
     *  Checks if the conveyor does not have any blocked cells
     */
    fun hasNoBlockedCells(): Boolean = !hasBlockedCells()

//    /**
//     *  Finds the first blocked cell from the end of the conveyor.
//     *  For example, suppose we have 12 cells (1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12).
//     *  Suppose cells 1, 5, 8 are blocked. Then, cell 8 is the first blocked cell from the end of the
//     *  conveyor. If no cells are blocked, then null is returned.
//     */
//    private fun firstBlockedCellFromEnd(): Cell? {
//        return conveyorCells.asReversed().firstOrNull { it.isBlocked }
//    }

    /**
     *  Finds the first occupied cell from the start of the conveyor.
     *  For example, suppose we have 12 cells (1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12).
     *  Suppose cells 5, 8 are occupied. Then, cell 5 is the first occupied cell from the start of the
     *  conveyor. If no cells are occupied then null is returned.
     */
    private fun firstOccupiedCellFromStart(): Cell? {
        return conveyorCells.firstOrNull { it.isOccupied }
    }

//    /**
//     * Finds the first blocked cell from the supplied cell going
//     * forward on the conveyor. If there are no blocked cells, then
//     * null is returned.
//     */
//    private fun firstBlockedCellForwardFromCell(startingCell: Cell): Cell? {
//        return conveyorCells.subList(startingCell.index, conveyorCells.size).firstOrNull { it.isBlocked }
//    }

//    /**
//     *  Finds the cells from the end of the conveyor until the first blockage.
//     *  The returned list does not include the first cell that is blocked.
//     *  If the conveyor has no blocked cells or the last cell of the conveyor
//     *  is the first blocked cell, then this function returns an empty list.
//     *  For example, suppose we have 12 cells (1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12).
//     *  Suppose cells 1, 5, 8 are blocked. Then the returned list contains
//     *  cells {9, 10, 11, 12} because cell 8 is the first blocked cell from the end of the
//     *  list.  These cells may or may not contain items.
//     */
//    private fun cellsFromEndUntilFirstBlockage(): List<Cell> {
//        if (conveyorCells.last().isBlocked || hasNoBlockedCells()) {
//            return emptyList()
//        }
//        // last is not blocked, and there is a blockage
//        val firstBlocked = firstBlockedCellFromEnd()!!
//        // don't include the blocked cell, but go to the end of the list
//        return conveyorCells.subList(firstBlocked.index + 1, conveyorCells.size)
//    }
//
//    /**
//     *  Partitions the conveyor cells into to sub lists. The first
//     *  of the pair contains all cells before (but not including) the first blocked
//     *  cell from the end of the list. The second of the pair contains
//     *  all cells after the blockage *including* the blockage.
//     *  For example, suppose we have 12 cells (1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12).
//     *  Suppose cells 1, 5, 8 are blocked. Because cell 8 is the first blocked cell from the end of the
//     *  list, the returned pair contains:
//     *
//     *  first = {1, 2, 3, 4, 5, 6, 7} (does not include the first blockage)
//     *  second = {8, 9, 10, 11, 12} (includes the first blockage)
//     *
//     *  If the conveyor has no blocked cells, then the pair is:
//     *
//     *  first = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12}
//     *  second = {}
//     *
//     *  where the second is an empty list because there is no blockage to include.
//     *
//     *  If the last cell is the first blocked cell, then the pair is:
//     *
//     *  first = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11}
//     *  second = {12}
//     */
//    private fun partitionAtFirstBlockageAfterInclusive(): Pair<List<Cell>, List<Cell>> {
//        val fbc = firstBlockedCellFromEnd()
//        if (fbc == null) {
//            // no blocked cell, first is empty, second is all the cells
//            return Pair(conveyorCells, emptyList())
//        } else {
//            if (conveyorCells.last() == fbc) {
//                return Pair(conveyorCells.subList(0, fbc.index), conveyorCells.subList(fbc.index, conveyorCells.size))
//            } else {
//                val first = conveyorCells.subList(0, fbc.index)
//                val second = conveyorCells.subList(fbc.index, conveyorCells.size)
//                return Pair(first, second)
//            }
//        }
//    }
//
//    /**
//     *  Partitions the conveyor cells into to sub lists. The first
//     *  of the pair contains all cells before (and including) the first blocked
//     *  cell from the end of the list. The second of the pair contains
//     *  all cells after the blockage excluding the blockage.
//     *  For example, suppose we have 12 cells (1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12).
//     *  Suppose cells 1, 5, 8 are blocked. Because cell 8 is the first blocked cell from the end of the
//     *  list, the returned pair contains
//     *  first = {1, 2, 3, 4, 5, 6, 7, 8} (includes the first blockage)
//     *  second = {9, 10, 11, 12} (excludes the first blockage)
//     *  If the conveyor has no blocked cells, then the pair is:
//     *  first = {}
//     *  second = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12}
//     *  where the first is an empty list.
//     *  If the last cell is the first blocked cell, then the pair is:
//     *  first = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12}
//     *  second = {}
//     */
//    private fun partitionAtFirstBlockageAfterExclusive(): Pair<List<Cell>, List<Cell>> {
//        val fbc = firstBlockedCellFromEnd()
//        if (fbc == null) {
//            // no blocked cell, first is empty, second is all the cells
//            return Pair(emptyList(), conveyorCells)
//        } else {
//            if (conveyorCells.last() == fbc) {
//                return Pair(conveyorCells, emptyList())
//            } else {
//                val first = conveyorCells.subList(0, fbc.index + 1)
//                val second = conveyorCells.subList(fbc.index + 1, conveyorCells.size)
//                return Pair(first, second)
//            }
//        }
//    }
//
//    /**
//     *  Finds the cells that are behind a cell that is marked
//     *  as blocked.  For each cell that is blocked, capture
//     *  a list of cells behind the blockage but before the previous blockage. The returned
//     *  list of cells may be empty if the blocking cell
//     *  is the first cell of the list or if there are two consecutive blocked cells.
//     *
//     *  The list must not be empty and the last cell of the list must be blocked.
//     *
//     *  For example, suppose we have 12 cells (1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12).
//     *  Suppose cells 1, 5, 11, 12 are blocked. Then, there will be map of lists as:
//     *  ```
//     *  1 : {empty}, because there are no cells in front of cell 1
//     *  5 : {2, 3, 4}
//     *  11 : {6, 7, 8, 9, 10}
//     *  12 : {empty}, because there are no cells between cell 11 and 12
//     *  ```
//     */
//    private fun cellsBehindBlockedCells(cells: List<Cell>): Map<Cell, List<Cell>> {
//        require(cells.isNotEmpty()) { "The supplied cell list was empty" }
//        require(cells.last().isBlocked) { "The last cell of the list was not blocked." }
//        val map = mutableMapOf<Cell, List<Cell>>()
//        if (cells[0].isBlocked) {
//            map[cells[0]] = emptyList()
//        }
//        var startIndex = 0
//        for (i in 1..cells.lastIndex) {
//            if (cells[i - 1].isBlocked && cells[i].isNotBlocked) {
//                // B --> U
//                startIndex = i
//            } else if (cells[i - 1].isNotBlocked && cells[i].isBlocked) {
//                // U --> B
//                map[cells[i]] = cells.subList(startIndex, i)
//            } else if (cells[i - 1].isBlocked && cells[i].isBlocked) {
//                // B --> B
//                map[cells[i]] = emptyList()
//            }
//        }
//        return map
//    }

    /**
     *  Processing the cells in reverse order, find the first cell that is occupied and for which its next cell exists and
     *  is available.  This returns the furthest cell (towards the end of the list) that can
     *  be traversed by an item. This cell holds the lead item of the list.
     *  If found, the lead cell must be occupied and cannot be blocked.
     */
    private fun findLeadingCell(cells: List<Cell>): Cell? {
        val reversedList = cells.asReversed()
        for (cell in reversedList) {
            if (cell.isOccupied) {
                if (cell.type != CellType.EXIT) {
                    // must be inner or entry cell, it *must* have a next cell
                    // the next cell must be either an inner cell or an exit cell
                    val nextCell = cell.nextCell
                    if (nextCell != null) {
                        if (nextCell.isAvailable) {
                            // use isAvailable, because the next cell could be an exit, which might be blocked
                            return cell
                        }
                    }
                } else {
                    // the cell must be an exit cell
                    // if the exit cell is blocked, we cannot move through it
                    // if the exit cell is not blocked and occupied, the item might be able to move
                    if (cell.isNotBlocked) {
                        // if the exit cell has an item that is exiting, then let it move
                        if (cell.item!!.status == ItemStatus.EXITING) {
                            return cell
                        }
                        // exit cell and not blocked, and not exiting
                        val nextCell = cell.nextCell
                        // it might be the LAST cell
                        if (nextCell != null) {
                            // not the LAST cell, because next cell exists, also could be end cell in circular conveyor
                            // use isAvailable, because the next cell will be an entry cell, which might be blocked
                            // next cell must be an entry cell
                            require(nextCell.isEntryCell) { "The cell must be an entry cell if this was reached." }
                            if (nextCell.isAvailable) {
                                // not blocked and not occupied, but entry cell could have something entering
                                if (positionedToEnter[nextCell] == null) {
                                    // nothing entering, cell is okay to enter
                                    return cell
                                }
                            }
                        } else {
                            // must be the last cell, and conveyor is not circular, because there is no next cell
                            //check(cell == conveyorCells.last()){"In findLeadingCell(): cell must be last cell of list"}
                            // the last cell is not blocked, and it is occupied
                            // to move forward, the occupying item must be exiting
                            if (cell.item!!.status == ItemStatus.EXITING) {
                                return cell
                            } else {
                                throw IllegalStateException("First movable cell was the cell at end of non-circular conveyor and item was not exiting")
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    /**
     *  True when [cell] is covered by an item that is fully on the conveyor, whose rear cell it is, and that the
     *  next cell move will move. That move frees the cell, so a waiting request may take control of it now and
     *  its item cover the cell as the item ahead leaves it: items enter nose to tail. If something stops the
     *  item before the move, the entering item waits, positioned, until the cell is free.
     */
    private fun isVacatedByNextMove(cell: Cell): Boolean {
        if (isStopped || cell.isBlocked) {
            return false
        }
        val item = cell.item ?: return false
        if (item.status != ItemStatus.ON || item.rearCell !== cell) {
            return false
        }
        return if (conveyorType == Type.ACCUMULATING) {
            movesOnNextMoveAccumulating(item)
        } else {
            if (hasBlockedCells()) {
                return false
            }
            val leadCell = findLeadingCell(conveyorCells) ?: return false
            findMovableCells(leadCell).any { it === cell }
        }
    }

    /**
     *  True when the next cell move of an accumulating conveyor moves [item]. The move takes the segments from
     *  the last to the first, so an item moves when the cell ahead of its front cell is free, or is covered by an
     *  item that itself moves, following the items ahead across segment boundaries. It stops where
     *  [findLeadingCell] would: at a blocked cell, at an exit cell whose item is not leaving, and at an entry
     *  cell that is blocked or that an item is positioned to enter.
     */
    private fun movesOnNextMoveAccumulating(item: ConveyorRequest): Boolean {
        var current = item
        repeat(conveyorCells.size) {
            val front = current.frontCell ?: return false
            if (front.isExitCell) {
                if (front.isBlocked) {
                    return false
                }
                if (current.status == ItemStatus.EXITING) {
                    return true
                }
            }
            val next = front.nextCell ?: return false
            if (next.isBlocked || positionedToEnter[next] != null) {
                return false
            }
            current = next.item ?: return true
        }
        // every cell of a circular conveyor is covered and nothing is leaving
        return false
    }

    /**
     *  True when a riding item is about to move into [entryCell]: its front cell is the cell just before the entry
     *  cell, and it is going on past it, not exiting there and not stopping there at its destination.
     */
    private fun isRiderWaitingFor(entryCell: Cell): Boolean {
        val previous = entryCell.previousCell ?: return false
        val rider = previous.item ?: return false
        if (rider.frontCell !== previous || rider.status == ItemStatus.EXITING || previous.isBlocked) {
            return false
        }
        return !(previous.isExitCell && rider.destination == previous.location)
    }

    /**
     *  True if there is at least one cell that is occupied that can move on the conveyor
     */
    fun hasMovableCell(): Boolean {
        return findLeadingCell(conveyorCells) != null
    }

    /**
     *  The supplied list of cells represents a sub-set of cells on the conveyor that may contain items
     *  that need to move forward by one cell. If the list is empty, nothing happens.
     *
     *  This method assumes that the last cell in the list
     *  contains an item and that the conveyor cell after the last cell is available
     *  to be occupied such that the item can be moved forward.  All items associated with the cells
     *  in the list are moved forward by one cell. There is no time taken for this movement. This
     *  is simply an assignment such that each item now occupies the cell in front of its current
     *  cell location on the conveyor.  As such, the item occupying the last cell is the lead item
     *  in the "train" of items moving forward by one cell.
     *
     *  Called from within endCellTraversal() event
     */
    private fun moveItemsForwardOneCell(cells: List<Cell>) {
        if (cells.isEmpty()) {
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR ($name): no movable cells" }
            return
        }
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR ($name): movable cells: [${cells.first().cellNumber}..${cells.last().cellNumber}]" }
        require(cells.last().isOccupied) { "CONVEYOR ($name): The last cell (${cells.last().cellNumber}) of the list was not occupied by an item" }
        // the last cell of the list MUST now be occupied by an item
        // the last cell of the list may be the cell at the end of a non-circular conveyor
        if (cells.last() == conveyorCells.last() && !isCircular) {
            // the last cell is the conveyor's last cell and the conveyor is not circular
            // the item at the last cell MUST be exiting
            val item = cells.last().item!!
            if (item.status != ItemStatus.EXITING) {
                throw IllegalStateException("The last cell in the move forward list was the last cell of the conveyor but the item was not exiting.")
            }
            // at this point the item in the last cell must be exiting
            // special case to allow movement to the exiting item at end of the conveyor
            moveItemsForwardThroughCells(cells)
        } else {
            // the last cell of the list is not the last cell of the conveyor, check to make sure that there is a next cell
            require(cells.last().nextCell != null) { "CONVEYOR ($name): The last cell of the list does not have a following cell" }
            val item = cells.last().item!!
            // item could be exiting or not, here. If it is not exiting, the next cell must be available. If it is exiting, then it moves through the final cell.
            if (item.status != ItemStatus.EXITING) {
                // item is not exiting, ensure that next cell is available
                require(cells.last().nextCell!!.isAvailable) { "CONVEYOR ($name): The cell (${cells.last().nextCell!!.cellNumber}) after the last cell (${cells.last().cellNumber}) is not available \n ${toString()}" }
            }
            moveItemsForwardThroughCells(cells)
        }
    }

    /**
     *  Causes the items that are occupying cells within the list to move forward
     *  by one cell. This is called by functions within the endOfCellTraversal() event.
     *  Each item is moved (copied) to the next cell starting with the last cell
     *  and working in reverse order. If the previous cell has an item,
     *  the item is moved to the next cell, and so forth.
     */
    private fun moveItemsForwardThroughCells(cells: List<Cell>) {
        var lastItem: ConveyorRequest? = null
        for (cell in cells.asReversed()) {
            if (cell.item != lastItem) {
                // new item, remember it
                lastItem = cell.item
                if (cell.item != null) {
                    cell.item!!.moveForwardOneCell()
                }
            }
        }
    }

    override fun beforeReplication() {
        super.beforeReplication()
        velocity = initialVelocity
        for (cell in conveyorCells) {
            cell.item = null
            cell.isBlocked = false
        }
        positionedToEnter.clear()
        myWaitingToLand.clear()
        myGrantedEntries.clear()
        pausedTimeRemaining = Double.NaN
        isStopped = false
    }

    override fun initialize() {
        super.initialize()
        emitConveyorDefined()
    }

    /**
     * Emits this conveyor's static cell structure for animation: every named entry/exit location and
     * its cell index, so a renderer can map cell indices to world positions. Guarded, so it costs
     * nothing without an animation sink.
     */
    private fun emitConveyorDefined() {
        val sink = model.animationSink
        if (!sink.isActive || !isCaptured()) return
        val names = ArrayList<String>()
        val cells = ArrayList<Int>()
        for ((loc, cell) in entryCells) { names.add(loc); cells.add(cell.index) }
        for ((loc, cell) in exitCells) { names.add(loc); cells.add(cell.index) }
        sink.emit(AnimationEvent.ConveyorDefined(time, name, names, cells))
    }

    /** Whether the capture selection includes this conveyor; its cell events are not registered per element. */
    private fun isCaptured(): Boolean =
        model.animationSink.captureSpec?.captures(ksl.animation.ElementKind.CONVEYOR, name) ?: true

    override fun replicationEnded() {
        myCellUtilization.value = myNumOccupiedCells.withinReplicationStatistic.weightedAverage / conveyorCells.size
        for (cSeg in segments) {
            cSeg.replicationEnded()
        }
    }

    /**
     *  Returns true if the entry location on the conveyor is blocked. Blocked
     *  means that an entity has control of the cell. A blockage causes non-accumulating
     *  conveyors to stop. For accumulating conveyors, items can continue moving until
     *  they reach the blockage and cannot move forward through the blockage. The
     *  entry cell remains blocked until released. The entity does not have to be
     *  on the conveyor to block the entry. The entity can release the blockage
     *  by exiting the conveyor (before getting on) or after riding on the conveyor. A
     *  blockage at an entry location is automatically released the instant that an item
     *  riding on a conveyor is completely on the conveyor. That is, when the item's
     *  rear most cell first occupies the entry cell.
     */
    @Suppress("unused")
    fun isEntryLocationBlocked(entryLocation: String): Boolean {
        require(entryLocations.contains(entryLocation)) { "The location ($entryLocation) is not a valid entry point on the conveyor" }
        val entryCell = myEntryCells[entryLocation]!!
        return entryCell.isBlocked
    }

    /**
     *  Returns true if the exit location on the conveyor is blocked. Blocked
     *  means that an entity has control of the cell. A blockage causes non-accumulating
     *  conveyors to stop. For accumulating conveyors, items can continue moving until
     *  they reach the blockage and cannot move forward through the blockage. An exit location
     *  is blocked when the item occupying the exit cell has reached its destination while
     *  still on the conveyor. The exit cell becomes unblocked the instant that the item
     *  is fully off of the conveyor
     */
    @Suppress("unused")
    fun isExitLocationBlocked(exitLocation: String): Boolean {
        require(exitLocations.contains(exitLocation)) { "The location ($exitLocation) is not a valid exit point on the conveyor" }
        val exitCell = myExitCells[exitLocation]!!
        return exitCell.isBlocked
    }

    /**
     *  If the conveyor has been stopped using the stopConveyor() function, this will start it moving: a cell
     *  move that was in progress when it stopped completes in the time that remained of it.
     *  If the conveyor has not been stopped using the stopConveyor() function, this method does nothing.
     */
    @Suppress("unused")
    fun startConveyor() {
        if (isStopped) {
            isStopped = false
            rescheduleConveyorMovement()
        }
    }

    /**
     *  Stops all movement on the conveyor until startConveyor() is called. A cell move in progress is paused,
     *  and completes after the restart in the time that remained of it, so a stop costs exactly its length.
     *  Nothing moves the conveyor while it is stopped; items may still gain access, and wait to enter.
     */
    @Suppress("unused")
    fun stopConveyor() {
        isStopped = true
        pauseConveyorMovement()
    }

    enum class ItemStatus {
        OFF, ENTERING, EXITING, ON
    }

    enum class CellType {
        ENTRY, EXIT, INNER
    }

    /**
     *  A cell represents a length of space along the conveyor that
     *  can be allocated to and occupied by conveyable items.  A conveyor is divided
     *  into a set of cells to represent its length.  A cell acts like a general
     *  unit of distance along the conveyor.
     */
    inner class Cell(
        val type: CellType,
        val location: String?,
        val segment: Segment,
        private val cellList: MutableList<Cell>
    ) {
        init {
            cellList.add(this)
        }

        internal lateinit var cSegment: CSegment

        val isEntryCell: Boolean
            get() = type == CellType.ENTRY

        val isExitCell: Boolean
            get() = type == CellType.EXIT

        @Suppress("unused")
        val isInnerCell: Boolean
            get() = type == CellType.INNER

        val conveyor: Conveyor = this@Conveyor

        val cellNumber: Int = cellList.size
        val index: Int
            get() = cellNumber - 1

        var item: ConveyorRequest? = null
            internal set

        val isFirst : Boolean
            get() = cellNumber == 1

        @Suppress("unused")
        val isLast: Boolean
            get() = cellNumber == cellList.size

        /**
         *  The cell in front of this cell (towards the end of the segment), unless
         *  this cell is the end cell of the final segment and the conveyor is
         *  circular, then the next cell is the first cell of the first segment.
         */
        val nextCell: Cell?
            get() {
                if (cellList.last() == this) {
                    // this cell is the last in the list
                    if (conveyor.isCircular) {
                        // return the first cell in the list
                        return cellList.first()
                    } else {
                        // not circular and reached the end
                        return null
                    }
                } else {
                    // this cell is not the last, the list is 0 index based
                    return cellList[index + 1]
                }
            }

        /**
         *  The cell immediately behind this cell (towards the front of the segment),
         *  unless the cell is first and the conveyor is circular, then the previous
         *  cell is the cell at the end of the last segment.
         */
        @Suppress("unused")
        val previousCell: Cell?
            get() {
                if (cellList.first() == this) {
                    // this cell is the first in the list
                    if (conveyor.isCircular) {
                        // return the last cell in the list
                        return cellList.last()
                    } else {
                        // not circular, therefore nothing before the first
                        return null
                    }
                } else {
                    // this cell is not the last, the list is 0 index based
                    return cellList[index - 1]
                }
            }

        /**
         *  A cell is occupied if it is covered by an item
         */
        val isOccupied: Boolean
            get() = item != null

        val isNotOccupied: Boolean
            get() = !isOccupied

        var isBlocked: Boolean = false
            internal set

        val isNotBlocked: Boolean
            get() = !isBlocked

        //TODO maybe this needs revision for entry cells, because they are not really available if
        // the item is positioned to ride and entering
        val isAvailable: Boolean
            get() = (!isOccupied && !isBlocked)

        val isUnavailable: Boolean
            get() = (isOccupied || isBlocked)

        /**
         * Returns this cell and the n-1 previous cells. There should
         * be at least 1 cell returned.  The first cell in the returned list
         * is the **furthest** cell from the current cell. The last cell
         * in the returned list is the current cell. If the conveyor is
         * circular, the returned list may contain cells "before" the starting
         * cell of the first entry cell.  If the number of previous cells
         * requested is larger than the number of cells in the conveyor, all
         * cells are returned. If the conveyor is not circular, then
         * the number of cells return may be less than requests because
         * there are no previous cells before the first cell of the conveyor.
         */
        fun previousCells(n: Int = 1): List<Cell> {
            require(n > 0) { "The number of cells to possibly get must be > 0" }
            if (conveyor.isCircular){
                if (cellNumber - n < 0){
                    // reaching back past the beginning of the conveyor
                    // get the first part. This gets cells [1, cellNumber]
                    val firstPart = cellList.subList(maxOf(0, cellNumber - n), cellNumber)
                    // need to get cells before and including the last cell
                    // number remaining to get
                    val r = n - firstPart.size
                    val secondPart = cellList.subList(maxOf(cellNumber,cellList.size - r ), cellList.size)
                    val whole = mutableListOf<Conveyor.Cell>()
                    whole.addAll(secondPart)
                    whole.addAll(firstPart)
                    return whole
                }
            }
            return cellList.subList(maxOf(0, cellNumber - n), cellNumber)
        }

        override fun toString(): String {
            return "Cell(segment=${segment.name}, cell=$cellNumber, location=${location}, type=$type, " +
                    "isOccupied=$isOccupied, isBlocked=$isBlocked, item=${item?.entity?.name}, item status = ${item?.status})"
        }
    }

    companion object {
        /**
         * Creates a builder that uses chained calls to construct a conveyor
         */
        fun builder(parent: ModelElement, name: String? = null): ConveyorTypeStepIfc {
            return Builder(parent, name)
        }
    }

    private class Builder(
        val parent: ModelElement,
        val name: String? = null
    ) : ConveyorTypeStepIfc, VelocityStepIfc,
        CellSizeStepIfc,
        FirstSegmentStepIfc, SegmentStepIfc {
        private var conveyorType = Type.ACCUMULATING
        private var velocity: Double = 1.0
        private var cellSize: Int = 1
        private var maxEntityCellsAllowed: Int = 1
        private lateinit var segmentsData: ConveyorSegments
        override fun conveyorType(type: Type): VelocityStepIfc {
            conveyorType = type
            return this
        }

        override fun velocity(value: Double): CellSizeStepIfc {
            require(value > 0.0) { "The velocity of the conveyor must be > 0.0" }
            velocity = value
            return this
        }

        override fun cellSize(value: Int): FirstSegmentStepIfc {
            require(value >= 1) { "The cell size must >= 1" }
            cellSize = value
            return this
        }

        override fun maxCellsAllowed(value: Int): FirstSegmentStepIfc {
            require(value >= 1) { "The maximum number of cells allowed to occupy must be >= 1" }
            maxEntityCellsAllowed = value
            return this
        }

        override fun firstSegment(start: String, end: String, length: Int): SegmentStepIfc {
            require(length >= 1) { "The length of the segment must be >= 1 unit" }
            segmentsData = ConveyorSegments(cellSize, start)
            segmentsData.toLocation(end, length)
            return this
        }

        override fun nextSegment(next: String, length: Int): SegmentStepIfc {
            require(length >= 1) { "The length of the segment must be >= 1 unit" }
            segmentsData.toLocation(next, length)
            return this
        }

        override fun build(): Conveyor {
            return Conveyor(parent, segmentsData, conveyorType, velocity, maxEntityCellsAllowed, name)
        }

    }

    interface ConveyorTypeStepIfc {
        fun conveyorType(type: Type): VelocityStepIfc
    }

    interface VelocityStepIfc {
        fun velocity(value: Double): CellSizeStepIfc
    }

    interface CellSizeStepIfc {
        fun cellSize(value: Int): FirstSegmentStepIfc
    }

    interface FirstSegmentStepIfc {
        fun maxCellsAllowed(value: Int): FirstSegmentStepIfc
        fun firstSegment(start: String, end: String, length: Int): SegmentStepIfc
    }

    interface SegmentStepIfc {
        fun nextSegment(next: String, length: Int): SegmentStepIfc

        fun build(): Conveyor
    }

    override fun toString(): String {
        val sb = StringBuilder()
        sb.appendLine("Conveyor : $name")
        sb.appendLine("type = $conveyorType")
        sb.appendLine("is circular = $isCircular")
        sb.appendLine("velocity = $initialVelocity")
        sb.appendLine("cellSize = $cellSize")
        sb.appendLine("max number cells allowed to occupy = $maxEntityCellsAllowed")
        sb.appendLine("cell Travel Time = $cellTravelTime")
        sb.appendLine("Segments:")
        sb.append(conveyorSegments)
        sb.appendLine("Segment Cells:")
        for (seg in segments) {
            sb.appendLine(seg)
        }
        sb.appendLine("Cells:")
        for (cell in conveyorCells) {
            sb.appendLine(cell)
        }
        return sb.toString()
    }

    /**
     *  This method is called after the item moves off the conveyor during the movement through cells.
     *  This method is called from ConveyorRequest.moveForwardOneCell().
     *  This method resumes the entity associated with the request that is exiting.
     */
    private fun itemFullyOffConveyor(request: ConveyorRequest, exitCell: Cell) {
        //TODO this is where entity is resumed after exiting
        require(request.isBlockingExit) { "The request must be in the blocking exit state when moving off the conveyor" }
        require(exitCell.isExitCell) { "The supplied cell was not an exit cell" }
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > Request (${request.name}): status = ${request.status}: entity_id = ${request.entity.id} : fully off the conveyor: removing blockage" }
        removeBlockage(exitCell)
        // item completed the exiting process, tell the entity that it can proceed
        myExitingHoldQ.removeAndResume(request.entity)
        // cause the transition to the complete state from the blocking exit state
        request.exitConveyor()
    }

    /**
     *  This method is called during the movement through cells, when an item
     *  reaches the exit cell that is its destination.
     *  This method is called from ConveyorRequest.moveForwardOneCell()
     */
    private fun itemReachedDestination(request: ConveyorRequest) {
        //TODO this is where the conveyor hold queue is resumed after riding, how does this get triggered
        // this is called in moveForwardOneCell()
        request.currentLocation = request.destination!!
        // the trip has ended, need to block exit, resume the entity to proceed with exit
        // or allow it to start its next ride
        val exitCell = myExitCells[request.destination]!!
        exitCell.isBlocked = true
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Request (${request.name}): status = ${request.status}: entity_id = ${request.entity.id} : has blocked exit cell (${exitCell.cellNumber} : itemReachedDestination())" }
        request.blockExitLocation() //I wonder if conveyor check and canceling should be in blockExitLocation()
        if (conveyorType == Type.NON_ACCUMULATING) {
            cancelConveyorMovement()
        }
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${request.entity.id} : resuming after reaching destination: (${request.destination}) : itemReachedDestination()" }
        myRidingHoldQ.removeAndResume(request.entity)
    }

    /**
     *  The main event routine for conveyor movement. The function processes the cells in the following order:
     *  1) moves any cells forward on the conveyor that can be moved
     *  2) move any items positioned to enter the conveyor at an entry cell onto the conveyor
     *  3) evaluates items waiting in access queues to see if they can move into position to enter
     *  4) determines whether further movement is needed and schedules the next end of cell traversal if needed.
     */
    private fun endOfCellTraversal(event: KSLEvent<Nothing>) {
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > EVENT : *** EXECUTING ... : event_id = ${event.id} : ***** started end of cell traversal action ***** : CONVEYOR (${this@Conveyor.name})" }
        // determine cells to move forward and move them forward
        moveCellsOnConveyor()
        // items transferring onto this conveyor may now be able to leave the conveyor they are on
        releaseItemsWaitingToLand()
        // move items that have asked to ride and occupy an entry cell
        processItemsPositionedToEnter()
        // entry cells may have become unblocked after processing items positioned to enter or moving items
        // process those items waiting to access the conveyor to allow them to block the entry
        processRequestsWaitingToAccessConveyor()
        // reschedule the conveyor movement if needed
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}) : checking for conveyor movement at end of move cycle" }
        rescheduleConveyorMovement()
        // after all the movement capture the cells that are occupied
        captureCellUsage()
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > EVENT : *** COMPLETED! : event_id = ${event.id} : ***** end of cell traversal action ***** : CONVEYOR (${this@Conveyor.name})" }
    }

    private fun captureCellUsage() {
        // called from endOfCellTraversal() event
        myNumOccupiedCells.value = numOccupiedCells.toDouble()
        for (seg in segments) {
            seg.myNumOccupiedCells.value = seg.numOccupiedCells.toDouble()
        }
    }

    /**
     *  Checks if a movement through cells is scheduled to occur
     */
    private fun isCellTraversalInProgress(): Boolean {
        return endCellTraversalEvent != null && endCellTraversalEvent!!.isScheduled && !endCellTraversalEvent!!.cancel
    }

    /**
     *  Items waiting to access the conveyor are checked to see if they can move into position
     *  to block an entry cell of the conveyor.
     */
    private fun processRequestsWaitingToAccessConveyor(){
        for ((location, cell) in myEntryCells) {
            if ((cell.isNotBlocked) && !positionedToEnter.containsKey(cell)) {
                // get the access queue at the entry location
                val queue = myAccessQueues[location]!!
                if (queue.isNotEmpty){
                    // peek at the first request in the queue to see if it no longer needs to wait
                    val request = queue.peekFirst()!!
                    if (!request.mustWait()){
                        dequeueRequest(request)
                        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${request.entity.id} : request = ${request.id} removed from queue = : ${queue.name}" }
                        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Request (${request.name}): status = ${request.status}: resuming entity_id = ${request.entity.id} at location ${location}" }
                        myGrantedEntries[cell] = request
                        myAccessingHoldQ.removeAndResume(request.entity)
                    } else {
                        // first request still needs to wait
                        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${request.entity.id} : request = ${request.id} must continue to wait for (${request.numCellsNeeded}) cells at location ${location}" }
                    }
                } else {
                    ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): processing waiting requests at location ${location}: no requests waiting" }
                }
            } else {
                ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): processing waiting requests: at location ${location}: cell (${cell.cellNumber}) : blocked = ${cell.isBlocked}  : ride request waiting ${positionedToEnter.containsKey(cell)}" }
            }
        }
    }

    /**
     *  If there is a traversal event pending, then it is cancelled. This will
     *  stop a scheduled movement of the conveyor.
     */
    private fun cancelConveyorMovement() {
        // if there is a traversal event pending then the conveyor is moving
        if (isCellTraversalInProgress()) {
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > cancel cell traversal event scheduled for time = ${endCellTraversalEvent!!.time} : CONVEYOR (${this@Conveyor.name})" }
            // all motion on conveyor stops
            endCellTraversalEvent!!.cancel = true
            endCellTraversalEvent = null
        }
    }

    /**
     *  Depending on the type of conveyor, move the cells on the conveyor that can be moved
     */
    private fun moveCellsOnConveyor() {
        // called from endOfCellTraversal() event
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}) : moving cells on the conveyor...." }
        if (conveyorType == Type.NON_ACCUMULATING) {
            nonAccumulatingConveyorMovement()
        } else {
            //accumulatingConveyorMovement()
            accumulatingConveyorMovementViaSegments()
        }
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}) : .... completed moving cells on the conveyor" }
    }

    /**
     *  Called from within the endOfCellTraversal() event
     */
    private fun nonAccumulatingConveyorMovement() {
        require(conveyorType == Type.NON_ACCUMULATING) { "The conveyor is not type non-accumulating" }
        if (!isOccupied() || hasBlockedCells()) {
            // nothing can move on a non-accumulating conveyor if it is blocked
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}):  Non-accumulating: not occupied or is blocked: nothing to move" }
            return
        }
        // conveyor is occupied and has no blocked cells
        val leadCell = findLeadingCell(conveyorCells)
        if (leadCell != null) {
            val movingCells = findMovableCells(leadCell)
            val trainEndCell = movingCells.first()
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}):  Non-accumulating: has no blocked cells: moving cells within [${trainEndCell.cellNumber}..${leadCell.cellNumber}] forward" }
            moveItemsForwardOneCell(movingCells)
        } else {
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}):  Non-accumulating: occupied with no blocked cells: no lead cell found!" }
        }
    }

    /**
     *  Called from nonAccumulatingConveyorMovement().  Assumes that the conveyor
     *  is occupied and has no blocked cells. Uses the lead cell to determine the
     *  cells behind the lead cell that can move forward for the cell traversal.
     */
    private fun findMovableCells(leadCell: Cell) : List<Cell> {
        // conveyor must have at least one occupied cell, the cell being passed in is the lead cell
        // of the train of cells and by definition must be occupied
        require(leadCell.isOccupied) {"The supplied leading cell must be occupied and was not."}
        // need first occupied cell from the start that can move as part of the train
        val candidateEndCell = firstOccupiedCellFromStart()!!
        val possibleTrainCells = conveyorCells.subList(candidateEndCell.index, leadCell.cellNumber)
        if (candidateEndCell == leadCell){
            return possibleTrainCells
        }
        // there may be entry cells between the candidate cell and the lead cell that form the train
        // process possible train cells in reverse and stop if there is an entry cell with an entering item
        for(cell in possibleTrainCells.asReversed()){
            if (cell.isEntryCell){
                if (cell.isOccupied){
                    val item = cell.item!!
                    if (item.status == ItemStatus.ENTERING){
                        return conveyorCells.subList(cell.index, leadCell.cellNumber)
                    }
                }
            }
        }
        // if we get here there will be no entry cells between the candidate cell and the lead cell
        // that break the train, we can return the whole train
        return possibleTrainCells
    }

    /**
     *  Items may be pre-positioned to enter the conveyor at entry cells. Cause the items
     *  to enter the conveyor by occupying the entry cell. The item will be in the entering state
     *  while it does not occupy all required cells.  Once it occupies all required cells, then
     *  the item is considered to on the conveyor.
     */
    private fun processItemsPositionedToEnter() {
        // make a copy of the waiting requests because they will be removed when fully on the conveyor
        val rideRequests = positionedToEnter.values.toList()
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Processing #(${rideRequests.size}) items positioned to ride on the conveyor..." }
        for (request in rideRequests) {
            // the request is off the conveyor and the entry cell is blocked for it to enter
            if (request.entryCell.isNotOccupied) {
                // make sure that the entry cell is not occupied
                request.enterConveyor()
            }
        }
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): .... completed processing items positioned to ride on the conveyor." }
    }

//    /**
//     * Finds the first blocked cell from the supplied cell going
//     * forward in the list. If there are no blocked cells, then
//     * null is returned.
//     */
//    private fun firstBlockedCellForwardFromEntryCell(entryCell: Cell): Cell? {
//        return conveyorCells.subList(entryCell.index + 1, conveyorCells.size).firstOrNull { it.isBlocked }
//    }

    private fun rescheduleConveyorMovement() {
        if (conveyorType == Type.NON_ACCUMULATING) {
            rescheduleNonAccumulatingConveyorMovement()
        } else {
            rescheduleAccumulatingConveyorMovement()
        }
    }

    private fun rescheduleNonAccumulatingConveyorMovement() {
        val occupied = isOccupied()
        val blocked = hasBlockedCells()
        if (!occupied && !blocked && hasItemPositionedToEnter()) {
            // nothing is on the conveyor, but an item waits to enter: it moves to let the item on, as an
            // accumulating conveyor does. The item's entry is made at the end of the cell move.
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Non-accumulating: not occupied, has an item positioned to enter: movement scheduled" }
            scheduleConveyorMovement()
            return
        }
        if (!occupied || blocked) {
            endCellTraversalEvent = null
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Non-accumulating: occupied = $occupied, blocked = $blocked: no movement scheduled" }
            return
        }
        //is occupied and has no blocked cells, move the cells
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Non-accumulating: occupied and no blocked cells: movement scheduled" }
        scheduleConveyorMovement()
    }

    private fun rescheduleAccumulatingConveyorMovement() {
        if (!isOccupied()) {
            // the conveyor is not occupied, but it could have items positioned to enter, or an item on another
            // conveyor waiting to land on a cell that is now free, which lands at the end of a cell move
            if (hasItemPositionedToEnter() || hasLandingReady()) {
                ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Accumulating: has at least one item positioned to enter: movement scheduled" }
                scheduleConveyorMovement()
                return
            }
            endCellTraversalEvent = null
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Accumulating: not occupied and no entering items: no movement scheduled" }
            return
        }
        // conveyor must be occupied, find the leading cell
        val leadingCell = findLeadingCell(conveyorCells)
        if (leadingCell == null) {
            // no leading cell, thus no cells to move, may have items positioned to enter or a landing ready
            if (hasItemPositionedToEnter() || hasLandingReady()) {
                ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Accumulating: no movable items but has at least one item positioned to enter: movement scheduled" }
                scheduleConveyorMovement()
                return
            }
            endCellTraversalEvent = null
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Accumulating: no movable items and no entering items: no movement scheduled" }
            return
        }
        // must have at least one movable cell so make it move
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Accumulating: at least one movable cell: movement possible" }
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Accumulating: first movable cell = ${leadingCell.cellNumber}: item (${leadingCell.item?.entity?.name})" }
        scheduleConveyorMovement()
    }

    /**
     *  This function removes the blockage at the supplied cell and
     *  may cause the conveyor to start moving.  This method is called from:
     *
     *  1) Conveyor.BlockingEntry.exit() when an entity "exits" w/o riding from an entry cell
     *  2) Conveyor.itemFullyOffConveyor() during the movement cycle when an item moves through the exit cell (and off of the conveyor)
     *  3) Conveyor.startExitingProcess() when an entity indicates that it wants to exit (after riding) this
     *  allows the exiting cell to be unblocked during the movement, which allows following items to move into the exit cell
     *  during the move cycle
     *  4) Conveyor.BlockingExit.ride() when an entity continues to ride after reaching its destination
     */
    private fun removeBlockage(blockedCell: Cell) {
        blockedCell.isBlocked = false // this unblocks the cell
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): removed blockage at cell (${blockedCell.cellNumber}) : type (${blockedCell.type}) : location (${blockedCell.location})" }
        // Within a cell move, the rescheduling at the end of the move takes account of the blockage removed. The
        // callers outside a cell move (leaving an entry without riding, starting to exit, riding on from an exit)
        // reschedule movement themselves.
    }

    /**
     *  Pauses the cell move in progress, if there is one: its event is cancelled and the time that remained of it
     *  is kept, for the next cell move scheduled to complete in. Used where all movement must stop: stopping the
     *  conveyor, and any blockage on a non-accumulating conveyor.
     */
    private fun pauseConveyorMovement() {
        if (isCellTraversalInProgress()) {
            pausedTimeRemaining = endCellTraversalEvent!!.time - time
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): paused the cell move due at t = ${endCellTraversalEvent!!.time}, remaining = $pausedTimeRemaining" }
            endCellTraversalEvent!!.cancel = true
            endCellTraversalEvent = null
        }
    }

    private fun scheduleConveyorMovement() {
        if (isStopped) {
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): scheduleConveyorMovement(): conveyor stopped, no traversal scheduled" }
            return
        }
        if (isCellTraversalInProgress()) {
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): scheduleConveyorMovement(): cell traversal already pending, new traversal not scheduled" }
            return
        }
        // a paused cell move completes in the time that remained of it
        val moveTime = if (pausedTimeRemaining.isNaN()) cellTravelTime else pausedTimeRemaining
        pausedTimeRemaining = Double.NaN
        endCellTraversalEvent = schedule(
            this::endOfCellTraversal,
            moveTime,
            priority = defaultMovementPriority,
            name = "End of Cell Traversal"
        )
        endCellTraversalEvent!!.name = "End of Cell Traversal"
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): scheduled event ( event_id = ${endCellTraversalEvent?.id}): the end of cell traversal for t = ${(time + moveTime)}" }
    }

    internal fun enqueueRequest(request: ConveyorRequest) {
        myAccessQueues[request.entryLocation]!!.enqueue(request)
    }

    internal fun dequeueRequest(request: ConveyorRequest) {
        myAccessQueues[request.entryLocation]!!.remove(request)
    }

    /**
     *  The request has blocked an entry cell at an entry location.
     *  The entity has asked for the request to begin riding.
     *  The request will either be handled by an already scheduled cell traversal
     *  or it must initiate movement.
     */
    private fun beginRiding(request: ConveyorRequest) {
        //TODO beginRiding(): this logic causes riding to schedule to start because of rideConveyor()
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${request.entity.id} : status = ${request.status}: begin riding..." }
        // the request has asked to start riding for the very first time
        if (!isCellTraversalInProgress()) {
            // no movement scheduled (pending), item arrived and is positioned to ride, its entry cell is not blocked
            if (conveyorType == Type.NON_ACCUMULATING) {
                if (!isOccupied()) {
                    ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Non-accumulating: begin riding: conveyor not occupied: schedule conveyor movement" }
                    scheduleConveyorMovement()
                    return
                }
                // must be occupied to be here
                if (!hasMovableCell()) {
                    // no movable cells
                    ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Non-accumulating: begin riding: conveyor has no movable cells" }
                    if (hasNoBlockedCells()) {
                        // no movable cells and conveyor is not blocked somewhere
                        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Non-accumulating: begin riding: conveyor is not blocked anywhere: schedule conveyor movement" }
                        scheduleConveyorMovement()
                        return
                    } else {
                        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Non-accumulating: begin riding: conveyor has blocked cells: no conveyor movement scheduled" }
                    }
                } else {
                    // has movable cells
                    ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Non-accumulating: begin riding: has movable cells" }
                    if (hasNoBlockedCells()) {
                        // movable cells and no blocked cells
                        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Non-accumulating: begin riding: has no blocked cells" }
                        scheduleConveyorMovement()
                    } else {
                        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Non-accumulating: begin riding: has blocked cells" }
                    }
                }
                ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Non-accumulating: begin riding: no conveyor movement scheduled" }
            } else {
                // cell traversal not in progress, accumulating conveyor, item is positioned to ride, needs movement scheduled
                if (!isOccupied()) {
                    ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Accumulating: begin riding: conveyor not occupied: schedule conveyor movement" }
                    scheduleConveyorMovement()
                    return
                }
                // must be occupied to be here
                if (!hasMovableCell()) {
                    // no movable cells
                    ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Accumulating: begin riding: conveyor has no movable cells: schedule conveyor movement" }
                    scheduleConveyorMovement()
                    return
                }
                // must be occupied and have movable cells to get here, with no cell traversal scheduled
                // do not schedule because movable cells will be noticed at end of cell traversal
                ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Accumulating: begin riding: conveyor occupied and has movable cells: no new movement scheduled" }
                return
            }
            return
        }
        // movement is pending, what to do? nothing
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): begin riding: cell traversal in progress case: don't schedule conveyor movement" }
    }

    /**
     *  The item of [request] has transferred from another conveyor: its moves off that conveyor brought it onto
     *  this one, so it lands now, even part way through a cell move, rather than entering at the next move. It
     *  occupies the entry cell and, if it is longer than one cell, the cells ahead of it, since its front was
     *  already on this conveyor while its tail left the other: as many cells as are free in a row, up to its
     *  length (see [canLandOn]). Any cells it does not cover yet, it covers one per move, as an entering item does.
     *  It moves on with this conveyor's moves, and requests waiting at the entry are checked at once, so the next
     *  item may take the entry cell behind it.
     */
    private fun landTransferredItem(request: ConveyorRequest) {
        request.myArrivesByTransfer = false
        positionedToEnter[request.entryCell] = request
        request.entryCell.isBlocked = false
        // removes the request from those positioned to enter once the item is fully on
        request.enterConveyor()
        while (request.status == ItemStatus.ENTERING && canLandOn(request.frontCell!!.nextCell)) {
            // the item's front goes one cell further on, as a cell move would take it; arriving at its
            // destination this way is arriving
            request.moveForwardOneCell()
        }
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${request.entity.id} : landed by transfer on entry cell (${request.entryCell.cellNumber}) : status = ${request.status}" }
        if (!isCellTraversalInProgress()) {
            rescheduleConveyorMovement()
        }
        processRequestsWaitingToAccessConveyor()
    }

    /**
     *  True if a landing item's front may go on into [cell]: the cell exists (the conveyor has not ended), is
     *  neither occupied nor blocked, and no item is positioned to enter it. These are the cells a cell move would
     *  let the item's front move into.
     */
    private fun canLandOn(cell: Cell?): Boolean {
        return cell != null && cell.isAvailable && positionedToEnter[cell] == null
    }

    /**
     *  This method is called from ProcessModel within the exitConveyor() method.
     *  The request must be blocking the exit in order to start the exiting process.
     *  Exiting requires that the item move completely through the exit cell. An item
     *  is off of the conveyor when it occupies no cells. That is, when its tail
     *  no longer occupies a cell. Exiting requires that the cells move forward to
     *  "push" the item off of the conveyor. The exit cell is unblocked during the
     *  exiting process.
     */
    internal fun startExitingProcess(request: ConveyorRequest) {
        require(request.isBlockingExit) { "The request must be blocking the exit to start the exiting process" }
        // an item transferring to another conveyor leaves this one only when it can land on the other
        val target = request.myTransferTo
        if (target != null && target.entryCell.isOccupied) {
            holdUntilLanding(request, target)
            return
        }
        // the request is blocking the exit, it must be in the BlockingExit state
        request.status = ItemStatus.EXITING
        val destination = request.destination!!
        val exitCell = myExitCells[destination]!!
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${request.entity.id} : status = ${request.status}: starting the exit process: unblocked cell (${exitCell.cellNumber})" }
        // This only unblocks the cell, the request remains in the BlockingExit state
        // removing the blockage may allow movement forward on the conveyor
        removeBlockage(exitCell)
        if (conveyorType == Type.NON_ACCUMULATING) {
            rescheduleConveyorMovement()
        } else {
            if (!isCellTraversalInProgress()) {
                rescheduleConveyorMovement()
            }
        }
        // the exit was blocked when the last cell move decided which waiting requests could take an entry cell
        processRequestsWaitingToAccessConveyor()
    }

    /**
     *  The item of [request] is transferring to [target]'s conveyor, whose entry cell is still covered by the item
     *  ahead, which leaves it on that conveyor's next move. An item cannot be between conveyors, so this one stays
     *  in its exit cell, which stays blocked, and the items behind it wait. It leaves at the later of the end of
     *  the push-off it would otherwise have made, recorded here, and the moment the entry cell is free, when the
     *  other conveyor releases it (`releaseToLand`).
     */
    private fun holdUntilLanding(request: ConveyorRequest, target: ConveyorRequest) {
        request.myPushOffTime = time + timeToEndOfNextMove()
        target.conveyor.myWaitingToLand[target.entryCell] = request
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${request.entity.id} : waits to land on (${target.conveyor.name}) at (${target.entryLocation}), push-off due at ${request.myPushOffTime}" }
    }

    /**
     *  The time until the cell move that would push an exiting item off this conveyor ends: the move in progress,
     *  a paused move's remaining time, or a full cell move.
     */
    private fun timeToEndOfNextMove(): Double {
        return if (isCellTraversalInProgress()) {
            endCellTraversalEvent!!.time - time
        } else if (!pausedTimeRemaining.isNaN()) {
            pausedTimeRemaining
        } else {
            cellTravelTime
        }
    }

    /**
     *  Called at the end of this conveyor's cell move: an item waiting on another conveyor to transfer onto this
     *  one is released once the entry cell it is waiting for is free.
     */
    private fun releaseItemsWaitingToLand() {
        if (myWaitingToLand.isEmpty()) {
            return
        }
        for ((cell, request) in myWaitingToLand.toList()) {
            if (cell.isNotOccupied) {
                myWaitingToLand.remove(cell)
                request.conveyor.releaseToLand(request)
            }
        }
    }

    /**
     *  The entry cell that the item of [request] is transferring to is free. If the push-off it would have made
     *  is over, the item crosses now, and the items behind it move up at this conveyor's next move. Otherwise
     *  it exits as usual, its push-off ending when it was due.
     */
    private fun releaseToLand(request: ConveyorRequest) {
        val pushOffTime = request.myPushOffTime
        request.myPushOffTime = Double.NaN
        if (time >= pushOffTime && !isStopped) {
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${request.entity.id} : released to land, push-off over: crosses now" }
            request.status = ItemStatus.EXITING
            removeBlockage(myExitCells[request.destination!!]!!)
            // its first move off this conveyor, made now; a longer item finishes leaving with this conveyor's moves
            request.moveForwardOneCell()
            if (!isCellTraversalInProgress()) {
                rescheduleConveyorMovement()
            }
            processRequestsWaitingToAccessConveyor()
        } else {
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${request.entity.id} : released to land, push-off due at $pushOffTime" }
            if (!isCellTraversalInProgress() && !isStopped) {
                pausedTimeRemaining = maxOf(0.0, pushOffTime - time)
            }
            startExitingProcess(request)
        }
    }

    /**
     *  Gives up [request] at once, whatever its state, because its entity was terminated: the request leaves the
     *  access queue it waits in, gives up the entry or exit cell it blocks and the cells its item covers, stops
     *  being positioned to enter, and, for an item held in its exit cell to land on another conveyor, leaves that
     *  conveyor's line of items waiting to land. It is then completed, so the events already scheduled for it (its
     *  arrival, a ride start, an exit start) do nothing. The conveyor then goes on as if the item had left: its
     *  movement is rescheduled if none is in progress, and the requests waiting at its entries are looked at
     *  again. An item that covered cells is shown leaving in the animation trace. A completed request is left
     *  as it is.
     */
    internal fun withdraw(request: ConveyorRequest) {
        // an item held in its exit cell until it can land gives up its place in the other conveyor's line of items
        // waiting to land, whatever state the request is in
        val target = request.myTransferTo
        if (target != null) {
            request.myTransferTo = null
            request.myPushOffTime = Double.NaN
            target.conveyor.forgetLanding(request, target.entryCell)
        }
        // a request granted its entry cell whose entity is terminated before it blocks it gives the grant up
        if (myGrantedEntries[request.entryCell] === request) myGrantedEntries.remove(request.entryCell)
        if (request.isCompleted) {
            return
        }
        val accessQueue = myAccessQueues[request.entryLocation]!!
        if (accessQueue.contains(request)) {
            accessQueue.remove(request, false)
        }
        if (request.isBlockingEntry) {
            removeBlockage(request.entryCell)
        }
        if (request.isBlockingExit && request.status != ItemStatus.EXITING) {
            removeBlockage(myExitCells[request.currentLocation]!!)
        }
        if (positionedToEnter[request.entryCell] === request) {
            positionedToEnter.remove(request.entryCell)
        }
        val coveredCells = request.occupiesCells
        val location = request.currentLocation
        request.leaveCells()
        request.status = ItemStatus.OFF
        request.state = requestCompletedState
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > CONVEYOR (${this@Conveyor.name}): entity_id = ${request.entity.id} : request withdrawn: its entity was terminated" }
        if (coveredCells) {
            val sink = model.animationSink
            if (sink.isActive && isCaptured()) {
                sink.emit(AnimationEvent.ConveyorExited(time, request.entity.id, name, location))
            }
        }
        reconsiderAfterWithdrawal()
    }

    /**
     *  True when an item waits to land on a cell of this conveyor that is free. A landing waits only behind an item
     *  covering its cell; the cell is free with the landing still waiting only once that item has been withdrawn,
     *  so a jam, where the covering item is stopped, does not count and makes the conveyor no empty moves.
     */
    private fun hasLandingReady(): Boolean = myWaitingToLand.keys.any { it.isNotOccupied }

    /** Takes [item] out of this conveyor's line of items waiting to land, if it is the one waiting for [entryCell]. */
    private fun forgetLanding(item: ConveyorRequest, entryCell: Cell) {
        if (myWaitingToLand[entryCell] === item) {
            myWaitingToLand.remove(entryCell)
        }
    }

    /**
     *  After a withdrawal, outside a cell move: items stopped by what was withdrawn are set moving if no cell move
     *  is in progress, and the requests waiting at the entries are looked at again. An item waiting to land on this
     *  conveyor, on a cell the withdrawal freed, keeps it moving (see the rescheduling), and lands at the end of a
     *  cell move, as every landing does.
     */
    private fun reconsiderAfterWithdrawal() {
        // a cell move paused for the items withdrawn belongs to them: with nothing left to move, the next move is a
        // full one
        if (!isOccupied() && !hasItemPositionedToEnter() && !hasLandingReady()) {
            pausedTimeRemaining = Double.NaN
        }
        if (!isCellTraversalInProgress()) {
            rescheduleConveyorMovement()
        }
        processRequestsWaitingToAccessConveyor()
        captureCellUsage()
    }

    /**
     *  A conveyor request represents the holding of cells on a conveyor and acts as
     *  a "ticket" to use the conveyor.  Once an entity has a conveyor request, the entity
     *  has control over the cells at the start of the segment associated with the entry
     *  location along the conveyor.  After receiving a request to
     *  access the conveyor the entity can either ride on the conveyor or exit. The conveyor
     *  request blocks at the point of access until riding or exiting. The request is placed
     *  in the blocking entry state.  When the entity
     *  asks to ride the conveyor then the request will be placed in the riding state. If the entity
     *  never rides the conveyor, then the request stays in the blocking entry state.  The property isWaitingForEntry
     *  indicates that the conveyor request is waiting to be allowed to block the entry cell of the conveyor
     *  at its current location. Once the conveyor request is used to ride the conveyor, the isWaitingToConvey property will
     *  report false. The isBlockingEntry property will report true until the request begins
     *  riding.  Once the request reaches its destination, the isBlockingExit property will be true and the
     *  request is in the blocking exit state.  When the request exits the conveyor the isCompleted property is true
     *  and the request is in the completed state.  Once in the completed state, the request can no longer be used
     *  for any interaction with the conveyor.
     */
    inner class ConveyorRequest(
        requestingEntity: ProcessModel.Entity,
        override val numCellsNeeded: Int,
        override val entryLocation: String,
        override val accessResumePriority: Int
    ) : QObject(), ConveyorRequestIfc {
        init {
            require(numCellsNeeded >= 1) { "The number of cells requested must be >= 1" }
            require(numCellsNeeded <= maxEntityCellsAllowed) {
                "The entity requested more cells ($numCellsNeeded) than " +
                        "the allowed maximum ($maxEntityCellsAllowed) for for conveyor (${this@Conveyor.name})"
            }
            require(entryLocations.contains(entryLocation))
            { "The location (${entryLocation}) of requested cells is not on conveyor (${this@Conveyor.name})" }
            priority = requestingEntity.priority
        }

        override var entity: ProcessModel.Entity = requestingEntity
            internal set //TODO to allow transfer of request to another entity

        /**
         *  For an item leaving this conveyor by a transfer, its request on the conveyor it transfers to; its move
         *  off this conveyor is its move onto that one.
         */
        internal var myTransferTo: ConveyorRequest? = null

        /**
         *  True for a request made by a transfer, until its item lands: the item is already at the entry cell when
         *  it rides, so it takes the cell at once rather than at the next cell move.
         */
        internal var myArrivesByTransfer: Boolean = false

        /**
         *  When the push-off of an item held in its exit cell, waiting to land on the conveyor it transfers to,
         *  would have ended; NaN when the item is not held.
         */
        internal var myPushOffTime: Double = Double.NaN

        override val conveyor = this@Conveyor

        override var status: ItemStatus = ItemStatus.OFF
            internal set

        override val entryCell: Cell = myEntryCells[entryLocation]!!

        override var currentLocation: String = entryLocation
            internal set

        // this is set when the scheduleConveyorAction() function occurs, called from suspending function: rideConveyor()
        override var destination: String? = null
            internal set

        internal var state: RequestState = requestWaitingForEntryState

        override val isWaitingForEntry: Boolean
            get() = state == requestWaitingForEntryState

        override val isBlockingEntry: Boolean
            get() = state == requestBlockingEntryState

        override val isRiding: Boolean
            get() = state == requestRidingState

        override val isBlockingExit: Boolean
            get() = state == requestBlockingExitState

        override val isCompleted: Boolean
            get() = state == requestCompletedState

        internal fun blockEntryLocation() {
            if (myGrantedEntries[entryCell] === this) myGrantedEntries.remove(entryCell)
            state.blockEntryCell(this)
            entryCell.isBlocked = true
            // any blockage stops a non-accumulating conveyor at once
            if (conveyorType == Type.NON_ACCUMULATING) {
                pauseConveyorMovement()
            }
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : caused blockage for entry cell (${entryCell.cellNumber}) at location (${entryLocation})" }
        }

        internal fun startRiding() {
            // behavior depends on state (blocking entry or blocking exit)
            state.ride(this)
        }

        internal fun blockExitLocation() {
            state.blockExitCell(this)
        }

        internal fun exitConveyor() {
            state.exit(this)
        }

        private val myCellsOccupied: ArrayDeque<Cell> = ArrayDeque()

        override val occupiesCells: Boolean
            get() = myCellsOccupied.isNotEmpty()

        override val numCellsOccupied: Int
            get() = myCellsOccupied.size

        override val hasReachedAnExitCell: Boolean
            get() {
                if (frontCell == null) {
                    return false
                } else {
                    return frontCell!!.type == CellType.EXIT
                }
            }

        override val hasReachedDestination: Boolean
            get() = destination == currentLocation

        @Suppress("unused")
        val isNextCellOccupied: Boolean
            get() {
                val fc = frontCell
                return if (fc == null) {
                    false // if the next cell does not exit it cannot be occupied
                } else {
                    val nc = fc.nextCell
                    nc?.isOccupied ?: false
                }
            }

        /**
         *  The cell that is occupied by the item that is the furthest forward (closest to the end) on the conveyor
         *  that the item is currently occupying.  Null means that the item is not occupying any cells.
         *  An item may occupy 1 or more cells depending on the number of cells that it
         *  needs while riding on the conveyor.  If the conveyor has 5 cells (1, 2, 3, 4, 5) and
         *  the item needs 2 cells and is occupying cells 2 and 3, then its front cell is 3.
         */
        override val frontCell: Cell?
            get() = if (myCellsOccupied.isNotEmpty()) myCellsOccupied.last() else null

        /**
         *  The cell that is occupied by the item that is closest to the origin of the conveyor
         *  that the item is currently on.  Null means that the item is not occupying any cells.
         *  An item may occupy 1 or more cells depending on the number of cells that it
         *  needs while riding on the conveyor. If the segment has 5 cells (1, 2, 3, 4, 5) and
         *  the item needs 2 cells and is occupying cells 2 and 3, then its rear cell is 2.
         */
        override val rearCell: Cell?
            get() = if (myCellsOccupied.isNotEmpty()) myCellsOccupied.first() else null

//        internal fun moveForwardOneCellElaboratedVersion() {
//            require(frontCell != null) { "The item cannot move forward because it does not occupy any cells" }
//            if (frontCell!!.isExitCell) {
//                // item may be exiting or passing through cell
//                if (status == ItemStatus.EXITING) {
//                    // need to move the item forward, through its front cell, which is the exit cell
//                    ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: is exiting the conveyor from cell (${frontCell?.cellNumber}) at location (${frontCell?.location?.name})" }
//                    // item is exiting, move it forward and check if it is off the conveyor
//                    val exitCell = frontCell!! // captures the exit cell, because popping moves the item
//                    popRearCell() // moves item forward, item no longer occupies its rear cell, it now covers its exit cell (or is off conveyor)
//                    if (!occupiesCells) {
//                        // no longer on the conveyor
//                        status = ItemStatus.OFF
//                        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: has moved off the conveyor" }
//                        conveyor.itemFullyOffConveyor(this, exitCell)
//                    }
//                } else {
//                    // item is not exiting, it must be passing through the exit cell onto the next segment, need to move it forward
//                    // front cell is an exit cell, but item is not exiting, there needs to be a next cell
//                    check(frontCell!!.nextCell != null) { "The item cannot move forward because it has reached the end of the conveyor" }
//                    // there is a next cell, because the item's front cell is an exit cell, the next cell must be an entry cell
//                    require(status == ItemStatus.ON) { "The item is not exiting at an exit cell and there is a next cell. The item must have the ON status" }
//                    ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: moved from cell (${frontCell?.cellNumber}) to cell (${frontCell?.nextCell?.cellNumber})" }
//                    occupyCell(frontCell!!.nextCell!!) //this moves the item one cell forward
//                    ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: occupied cells: (${frontCell!!.cellNumber}..${rearCell!!.cellNumber})" }
//                    // The items' front cell must be an entry cell, an entry cell cannot be a destination
//                    // nothing further to check
//                }
//            } else {
//                // the front cell is not an exit cell, the item must not be exiting
//                require(status != ItemStatus.EXITING) { "CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : The item (${this.name}) cannot exit when its front cell ${frontCell?.cellNumber} is not an exit cell" }
//                // if the front cell is not an exit cell, then it must either be an entry cell or an inner cell
//                // in which case there MUST be a next cell
//                check(frontCell!!.nextCell != null) { "The item cannot move forward because it has reached the end of the conveyor" }
//                ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: moved from cell (${frontCell?.cellNumber}) to cell (${frontCell?.nextCell?.cellNumber})" }
//                occupyCell(frontCell!!.nextCell!!) //this moves the item one cell forward
//                ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: occupied cells: (${frontCell!!.cellNumber}..${rearCell!!.cellNumber})" }
//                // item has moved forward, if entering, it may be fully on the conveyor
//                if (status == ItemStatus.ENTERING) {
//                    if (numCellsNeeded == numCellsOccupied) {
//                        status = ItemStatus.ON
//                        positionedToEnter.remove(entryCell)
//                        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: is fully on the conveyor" }
//                        // item is fully on the conveyor
//                    }
//                }
//                // item has moved forward, it may have reached its destination
//                if (frontCell!!.isExitCell) {
//                    ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: destination = (${destination?.name}): has reached exit cell (${frontCell!!.cellNumber}) at location (${frontCell!!.location?.name})" }
//                    // reached an exit cell
//                    if (destination == frontCell!!.location) {
//                        // reached the intended destination
//                        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: has reached cell (${frontCell?.cellNumber}) and its destination: (${destination?.name})" }
//                        conveyor.itemReachedDestination(this)
//                    }
//                }
//            }
//        }

        /**
         *  Causes an item already on the conveyor to move through the cell that it occupies.  This
         *  causes the cells that the item occupies to be updated to the next cell.
         *  We assume that moving forward has been triggered by a time delay that
         *  represents the item moving through the cell. This represents the completion
         *  of that movement.  At the end of this movement, the item is fully covering the cell that it
         *  occupies.  This function is called from within function moveItemsForwardThroughCells()
         *  which is called by functions within the endOfCellTraversal() event.
         */
        internal fun moveForwardOneCell() {
            require(frontCell != null) { "The item cannot move forward because it does not occupy any cells" }
            // the front cell cannot be null, safe to use
            // two cases, item is on conveyor or item is exiting the conveyor
            // in order to exit, the front cell must be an exit cell
            if ((status == ItemStatus.EXITING) && (frontCell!!.isExitCell)) {
                // need to move the item forward, through its front cell, which is the exit cell
                // item no longer occupies its rear cell
                ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: is exiting the conveyor from cell (${frontCell?.cellNumber}) at location (${frontCell?.location})" }
                val exitCell = frontCell!! // captures the exit cell, because popping moves the item
                popRearCell() // moves item forward, item no longer occupies its rear cell, now cover exit cell (or is off conveyor)
                if (!occupiesCells) {
                    // no longer on the conveyor
                    status = ItemStatus.OFF
                    ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: has moved off the conveyor" }
                    conveyor.itemFullyOffConveyor(this, exitCell)
                }
                return
            }
            // must not be exiting, which means the front cell must not be an exit cell
            // if the front cell is not an exit cell, then it must either be an entry cell or an inner cell
            // in which case there MUST be a next cell
            check(frontCell!!.nextCell != null) { "The item cannot move forward because it has reached the end of the conveyor" }
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: moved from cell (${frontCell?.cellNumber}) to cell (${frontCell?.nextCell?.cellNumber})" }
            occupyCell(frontCell!!.nextCell!!)
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: occupied cells: (${frontCell!!.cellNumber}..${rearCell!!.cellNumber})" }
            if (status == ItemStatus.ENTERING) {
                if (numCellsNeeded == numCellsOccupied) {
                    status = ItemStatus.ON
                    positionedToEnter.remove(entryCell)
                    ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: is fully on the conveyor" }
                    // item is fully on the conveyor
                 }
            }
            // item has moved forward, it may have reached its destination
            if (frontCell!!.isExitCell) {
                ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: destination = (${destination}): has reached exit cell (${frontCell!!.cellNumber}) at location (${frontCell!!.location})" }
                // reached an exit cell
                if (destination == frontCell!!.location) {
                    // reached the intended destination
                    ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: has reached cell (${frontCell?.cellNumber}) and its destination: (${destination})" }
                    conveyor.itemReachedDestination(this)
                }
                // this should be the end of a segment
            }
            emitConveyorMove() // animation: item advanced to a new front cell
        }

        /**
         * Emits the item's new cell position for animation. Guarded, so it costs nothing without an
         * animation sink. No-op once the item is fully off the conveyor (no front cell).
         */
        private fun emitConveyorMove() {
            val fc = frontCell ?: return
            val sink = this@Conveyor.model.animationSink
            if (sink.isActive && isCaptured()) {
                sink.emit(AnimationEvent.ConveyorItemMoved(this@Conveyor.time, entity.id, this@Conveyor.name, fc.index))
            }
        }

        /**
         *  Causes the item to occupy the supplied cell.  No checking of the contiguous nature of cells
         *  is performed.  The cell is added to the end of the cells occupied and if the number of
         *  cells needs is reached, the oldest cell is removed from the cells occupied.
         */
        private fun occupyCell(cell: Cell) {
            require(cell.isNotOccupied) { "r=${model.currentReplicationNumber}, $time > Conveyor request attempted to occupy cell ${cell.cellNumber} but it is occupied! \n occupying request: ${cell.item?.asString()} \n offending request:  ${this.asString()}}" }
            if (myCellsOccupied.size < numCellsNeeded) {
                myCellsOccupied.add(cell)
                cell.item = this
            } else {
                popRearCell() // remove from front of the list
                myCellsOccupied.add(cell)  // add new cell to the end of the list
                cell.item = this
            }
        }

        /**
         *  Causes the item to occupy the entry cell
         */
        internal fun enterConveyor() {
            check(status == ItemStatus.OFF) { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: Request status must be OFF to enter the conveyor for the first time" }
            check(entryCell.isNotOccupied) { "CONVEYOR: entity_id = ${entity.id} : Tried to enter the conveyor at cell (${entryCell.cellNumber}) and the cell was occupied by entity (${entryCell.item?.entity?.name}) \n ${this@Conveyor}" }
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: entering the conveyor at cell (${entryCell.cellNumber}) : : cells needed: $numCellsNeeded :" }
            occupyCell(entryCell)
            if (numCellsNeeded == numCellsOccupied) {
                // item is fully on the conveyor
                status = ItemStatus.ON
                // no longer getting on
                positionedToEnter.remove(entryCell)
                ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: : cells needed: $numCellsNeeded : is fully on the conveyor" }
            } else {
                status = ItemStatus.ENTERING
            }
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${entity.id} : status = $status: cells needed: $numCellsNeeded : entered conveyor at location (${entryLocation}) occupied entry cell (${entryCell.cellNumber})" }
        }

        /**
         *  Removes the cell that is oldest from the occupied cells. The cell that is
         *  closest to the origin is removed.
         */
        private fun popRearCell(): Boolean {
            return if (myCellsOccupied.isNotEmpty()) {
                val first = myCellsOccupied.removeFirst()
                first.item = null
                true
            } else {
                false
            }
        }

        /** Frees every cell the item covers; it covers none afterwards. */
        internal fun leaveCells() {
            while (popRearCell()) {
                // pops each cell, from the rear, freeing it
            }
        }

        internal fun mustWait(): Boolean {
            // request must wait if another request is positioned to enter at the request's entry cell
            if (positionedToEnter.containsKey(entryCell)){
                return true
            }
            // or if the entry cell has been granted to another request whose entity has not yet blocked it
            val granted = myGrantedEntries[entryCell]
            if (granted != null && granted !== this) {
                return true
            }
            // requests gain access in turn: one behind another request at the same entry waits, even if it would fit
            if (!isFirstInLine()) {
                return true
            }
            // if the entry cell is the first cell in a non-circular conveyor
            // then we only need to test is it is unavailable
            if (!conveyor.isCircular){
               if (entryCell.isFirst){
                   return entryCell.isUnavailable && !mayEnterBehind()
               }
            }
            // unless entering items have priority here, a riding item about to move into the entry cell goes first
            if (!enteringPriority[entryLocation]!! && isRiderWaitingFor(entryCell)) {
                return true
            }
            // now we can test to see if space is available.
            val requestedCells = entryCell.previousCells(numCellsNeeded)
            require(requestedCells.size >= numCellsNeeded)
            { "r=${model.currentReplicationNumber}, $time > Requested number of cells ($numCellsNeeded) cannot ever be filled \n offending request: ${this.asString()}}" }
            // it need not wait if all the cells are available
            if (requestedCells.allAvailable()) {
                return false
            }
            // nor if only the entry cell is unavailable, because the item covering it leaves it on the next move
            val behindEntryCell = requestedCells.dropLast(1)
            return !(behindEntryCell.allAvailable() && mayEnterBehind())
        }

        /**
         *  True when this request may take its entry cell while the item covering it leaves it on the next move.
         *  Not for a transfer onto a non-accumulating conveyor: the transfer holds the entry cell blocked while its
         *  item leaves the other conveyor, which stops this conveyor, so the item covering the cell would never
         *  leave it.
         */
        private fun mayEnterBehind(): Boolean {
            if (conveyorType == Type.NON_ACCUMULATING && entity is ProcessModel.CTransferEntity) {
                return false
            }
            return isVacatedByNextMove(entryCell)
        }

        /**
         *  True when no request is ahead of this one in its entry location's access queue. A request gains access
         *  only in its turn, never ahead of one that has waited longer.
         */
        private fun isFirstInLine(): Boolean = myAccessQueues[entryLocation]!!.peekFirst() === this

    }

    /**
     * These states are defined within Conveyor so that they can be
     * shared across the many requests that are created. These state define
     * permitted behavior for requests rather that actual internal state.
     */
    private val requestWaitingForEntryState = WaitingForEntry()
    private val requestBlockingEntryState = BlockingEntry()
    private val requestRidingState = Riding()
    private val requestBlockingExitState = BlockingExit()
    private val requestCompletedState = Completed()

    internal abstract inner class RequestState(val stateName: String) {

        open fun blockEntryCell(request: ConveyorRequest) {
            errorMessage("blockEntryCell()")
        }

        open fun ride(request: ConveyorRequest) {
            errorMessage("ride()")
        }

        open fun blockExitCell(request: ConveyorRequest) {
            errorMessage("blockExitCell()")
        }

        open fun exit(request: ConveyorRequest) {
            errorMessage("complete()")
        }

        private fun errorMessage(routineName: String) {
            val sb = StringBuilder()
            sb.appendLine("Using $routineName : Tried to transition a cell request for $name to an illegal state from state $stateName")
            throw ksl.utilities.exceptions.IllegalStateException(sb.toString())
        }
    }

    /**
     *  Represents a conveyor request that has been created and is waiting in
     *  an access queue to enter the conveyor. To transition out of the waiting
     *  state the request must block an entry cell and transition into the
     *  BlockingEntry state.
     */
    internal inner class WaitingForEntry : RequestState("Waiting") {
        override fun blockEntryCell(request: ConveyorRequest) {
            request.state = requestBlockingEntryState
        }
    }

    /**
     * From the BlockingEntry state a conveyor request may transition into
     * the RidingState by calling ride() or release the blockage by calling
     * exit(). ride() places the request in the RidingState and exit() places
     * the request in the Completed state.
     */
    internal inner class BlockingEntry : RequestState("BlockingEntry") {
        /**
         * The state becomes the Riding and the request is positioned to enter
         * the entry cell during the next movement cycle. The entry cell becomes
         * unblocked. The request may begin riding. This may initiate movement if it
         * is not already initiated.
         */
        override fun ride(request: ConveyorRequest) {
            // place the request as riding
            request.state = requestRidingState
            if (request.myArrivesByTransfer && request.entryCell.isNotOccupied) {
                landTransferredItem(request)
                return
            }
            // remember that the request needs to move into the entry cell
            positionedToEnter[request.entryCell] = request
            request.entryCell.isBlocked = false //TODO why here? because movement event needs cell unblocked to move cell
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${request.entity.id} : status = ${request.status}: positioned for entry cell (${request.entryCell.cellNumber}): removed cell blockage" }
            beginRiding(request)
        }

        /**
         * Causes the request to transition into the Completed state.
         * The blockage at the entry cell is removed.
         */
        override fun exit(request: ConveyorRequest) {
            request.state = requestCompletedState
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): entity_id = ${request.entity.id} : status = ${request.status}:exiting w/o riding" }
            // need to remove the blockage at the entry cell
            removeBlockage(request.entryCell)
            // this is not within a cell move, so items stopped behind the blockage must be set moving again here
            if (!isCellTraversalInProgress()) {
                rescheduleConveyorMovement()
            }
            // the entry cell is free now, not at the next cell move
            processRequestsWaitingToAccessConveyor()
        }
    }

    /**
     *  Represents that the request is either positioned to enter during the next movement
     *  cycle or is already riding on the conveyor. In either case, the request is now
     *  using the conveyor. The use continues until it exits.  To exit, the request
     *  must transition to the BlockingExit state.  This occurs automatically when
     *  the request reaches its destination.
     */
    internal inner class Riding : RequestState("Riding") {
        override fun blockExitCell(request: ConveyorRequest) {
            request.state = requestBlockingExitState
        }
    }

    /**
     *  Represents when the request has reached the destination associated with its
     *  riding on the conveyor.  While in the BlockingExit state the request can only
     *  exit() or ride() to another destination
     */
    internal inner class BlockingExit : RequestState("BlockingExit") {
        /**
         * Transitions back to the Riding state and unblocks the exit. The request
         * does not exit the conveyor.
         */
        override fun ride(request: ConveyorRequest) {
            request.state = requestRidingState
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR ($name): entity_id = ${request.entity.id} : status = ${request.status}: continue riding" }
            // need to remove the blockage at the exit cell
            val exitCell = myExitCells[request.currentLocation]!!
            removeBlockage(exitCell)
            // just stay on the conveyor
            // request to continue riding may not be within movement cycle and thus movement may need to be initiated
            // need to ensure movement if this request is the only item than can move
            if (!isCellTraversalInProgress()) {
                rescheduleConveyorMovement()
            }
            // the exit was blocked when the last cell move decided which waiting requests could take an entry cell
            processRequestsWaitingToAccessConveyor()
        }

        /**
         * The request is transitioned to the Completed state.  It can
         * no longer use the conveyor.
         */
        override fun exit(request: ConveyorRequest) {
            request.state = requestCompletedState
        }
    }

    /**
     * When a request is in the Completed state it can no longer be used to interact
     * with the conveyor.
     */
    internal inner class Completed : RequestState("Completed")

    /**
     *  Called from ProcessModel via the requestConveyor() function.
     *  Creates the conveyor request that remembers the entity to allow the
     *  resumption of the suspension. The returned request is used as a "ticket"
     *  to ride the conveyor (like a resource allocation). The request is scheduled
     *  to arrive at the conveyor at the current simulated time using the request
     *  priority to order competing requests at different access points.
     */
    internal fun receiveEntity(
        entity: ProcessModel.Entity,
        numCellsNeeded: Int,
        entryLocation: String,
        accessPriority: Int,
        accessResumePriority: Int
    ): ConveyorRequest {
        // create the request
        val request = ConveyorRequest(entity, numCellsNeeded, entryLocation, accessResumePriority)
        // schedule the access event with the request at the current time using the access priority
        // this scheduled event handles the priority of the competing request calls for the conveyor
        schedule(::receiveRequest, 0.0, message = request, priority = accessPriority)
        // return the created request
        return request
    }

    private fun receiveRequest(event: KSLEvent<ConveyorRequest>) {
        //TODO this resumes the entity waiting to access the conveyor
        val request = event.message!!
        // withdrawn in the instant between the request and its arrival: its entity was terminated
        if (request.isCompleted) return
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > EVENT : *** EXECUTING ... : event_id = ${event.id} : entity_id = ${request.entity.id} : arrive for cells" }
        // a new request for cells has arrived at an entry point of the conveyor
        // always enter the queue to get statistics on waiting to enter the conveyor
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... executing event : event_id = ${event.id} : entity_id = ${request.entity.id} : enqueue request_id = ${request.id} at ${request.entryLocation}" }
        enqueueRequest(request)
        // check if the request does not have to wait
        if (!request.mustWait()) {
            // remove the request from the queue and start it processing
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... executing event : event_id = ${event.id} : entity_id = ${request.entity.id} : dequeue request_id = ${request.id} at ${request.entryLocation}" }
            dequeueRequest(request)
            myGrantedEntries[request.entryCell] = request
            myAccessingHoldQ.removeAndResume(request.entity)
        } else {
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... executing event : event_id = ${event.id} : entity_id = ${request.entity.id} : must wait for cells..." }
        }
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > EVENT : *** COMPLETED! : event_id = ${event.id} : entity_id = ${request.entity.id} : arrival for cells " }
    }

    /**
     *  This function causes the ride action to be scheduled.
     */
    internal fun scheduleConveyAction(
        conveyorRequest: ConveyorRequest,
        destination: String,
        ridePriority: Int
    ) {
        conveyorRequest.destination = destination
        if (conveyorRequest.myArrivesByTransfer && conveyorRequest.isBlockingEntry) {
            // an item transferred from another conveyor is already at the entry cell and lands now
            schedule(::startRideAction, 0.0, message = conveyorRequest, priority = ridePriority)
            return
        }
        // need to check if a cell traversal is in progress if so, don't make the request until after it ends
        if (isCellTraversalInProgress()) {
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > : entity_id = ${conveyorRequest.entity.id} : cell traversal in progress : arrival of ride request" }
            // handle cell traversal in progress differently by type of conveyor
            if (conveyorType == Type.NON_ACCUMULATING) {
                // item has asked to ride non-accumulating conveyor and will block the cell
                // pause the current traversal; it completes, after the ride starts, in the time that remained
                pauseConveyorMovement()
                // schedule the need for conveyance at the current time, this will cause the blockage
                schedule(::startRideAction, 0.0, message = conveyorRequest, priority = ridePriority)
                ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > : entity_id = ${conveyorRequest.entity.id} : cell traversal in progress : scheduled start of ride for current time = $time : Non-Accumulating" }
            } else {
                // cell traversal is in progress, must wait to end of current movement before engaging conveyor for ride
                // determine time of end of cell traversal
                val timeUntilEndOfTraversal = endCellTraversalEvent!!.timeRemaining
                schedule(::startRideAction, timeUntilEndOfTraversal, message = conveyorRequest, priority = ridePriority)
                ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > : entity_id = ${conveyorRequest.entity.id} : cell traversal in progress : scheduled start of ride for time = ${time + timeUntilEndOfTraversal} : Accumulating" }
            }
        } else {
            // cell traversal is not in progress
            // schedule the need for conveyance at the current time
            schedule(::startRideAction, 0.0, message = conveyorRequest, priority = ridePriority)
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > : entity_id = ${conveyorRequest.entity.id} : cell traversal NOT in progress : scheduled start of ride for time = $time" }
        }
    }

    private fun startRideAction(event: KSLEvent<ConveyorRequest>) {
        val request = event.message!!
        // withdrawn between the request to ride and the ride: its entity was terminated
        if (request.isCompleted) return
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > EVENT : *** EXECUTING ... : event_id = ${event.id} : entity_id = ${request.entity.id} : start ride action" }
        request.startRiding()
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > EVENT : *** COMPLETED! : event_id = ${event.id} : entity_id = ${request.entity.id} : start ride action" }
    }

    internal fun scheduleExitAction(
        conveyorRequest: ConveyorRequest,
        exitPriority: Int
    ) {
        if (conveyorRequest.isBlockingEntry) {
            // the request cannot be riding or completed, if just blocking the entry, it must just complete
            val entity = conveyorRequest.entity
            conveyorRequest.exitConveyor()
            logger.trace { "r = ${model.currentReplicationNumber} : $time > PROCESS: exitConveyor(): Entity (${entity.name}) released blockage at entry location ${conveyorRequest.currentLocation} for (${this.name})" }
        } else {
            // schedule the need for exit at the current time
            schedule(::startExitAction, 0.0, message = conveyorRequest, priority = exitPriority)
        }
    }

    private fun startExitAction(event: KSLEvent<ConveyorRequest>) {
        val request = event.message!!
        // withdrawn between the request to exit and the exit: its entity was terminated
        if (request.isCompleted) return
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > EVENT : *** EXECUTING ... : event_id = ${event.id} : entity_id = ${request.entity.id} : start exit action" }
        startExitingProcess(request)
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > EVENT : *** COMPLETED! : event_id = ${event.id} : entity_id = ${request.entity.id} : start exit action" }
    }

    inner class CSegment(
        val number: Int,
        val entryCell: Cell,
        val exitCell: Cell
    ) {
        init {
            require(number > 0) { "The segment number must be > 0" }
            require(entryCell.isEntryCell) { "The starting cell of the segment was not an entry cell" }
            require(exitCell.isExitCell) { "The ending cell of the segment was not an exit cell" }
        }

        val cells = conveyorCells.subList(entryCell.index, exitCell.cellNumber)

        init {
            for (cell in cells) {
                cell.cSegment = this
            }
        }

        val numOccupiedCells: Int
            get() {
                var sum = 0
                for (cell in cells) {
                    if (cell.isOccupied) {
                        sum++
                    }
                }
                return sum
            }

        internal val myNumOccupiedCells = TWResponse(
            this@Conveyor,
            "${this@Conveyor.name}:${this.name}:NumOccupiedCells",
            allowedDomain = Interval(0.0, cells.size.toDouble())
        )
        @Suppress("unused")
        val numberOfOccupiedCells: TWResponseCIfc
            get() = myNumOccupiedCells

        private val myCellUtilization = Response(this@Conveyor, "${this@Conveyor.name}:${this.name}:CellUtilization")

        val cellUtilization: ResponseCIfc
            get() = myCellUtilization

//        internal val myTraversalTime = Response(this@Conveyor,"${this@Conveyor.name}:${this.name}:TraversalTime")
//        val traversalTime: ResponseCIfc
//            get() = myTraversalTime

        internal fun replicationEnded() {
            myCellUtilization.value = myNumOccupiedCells.withinReplicationStatistic.weightedAverage / cells.size
        }

        @Suppress("unused")
        val isLastSegment: Boolean
            get() = conveyorCells.last() == exitCell

        @Suppress("unused")
        val isFirstSegment: Boolean
            get() = conveyorCells.first() == entryCell

        val entryLocation: String
            get() = entryCell.location!!

        val exitLocation: String
            get() = exitCell.location!!

        val firstOccupiedCell: Cell?
            get() = cells.firstOrNull { it.isOccupied }

        val isOccupied: Boolean
            get() = firstOccupiedCell != null

        @Suppress("unused")
        val isNotOccupied: Boolean
            get() = !isOccupied

        val leadingCell: Cell?
            get() = findLeadingCell(cells)

        val name: String
            get() = "${entryLocation}->${exitLocation}"

        fun movableCells(): List<Cell> {
            val foc = firstOccupiedCell ?: return emptyList()
            val leader = leadingCell ?: return emptyList()
            // the foc could be the last cell of the list
            // the leader cell must be occupied, and it cannot be blocked
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR.CSegment($name): foc cell # = ${foc.cellNumber}, leader cell # = ${leader.cellNumber}" }
            //ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > CONVEYOR.CSegment: foc cell index = ${foc.index}, leader cell index = ${leader.index}"}
            return conveyorCells.subList(foc.index, leader.cellNumber)
        }

        internal fun moveCellsForward() {
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR.CSegment($name): moving cells forward" }
            val mc = movableCells()
            moveItemsForwardOneCell(mc)
        }

        override fun toString(): String {
            return "Locations[$name] = Cells[${entryCell.cellNumber}..${exitCell.cellNumber}]"
        }

    }

    private fun accumulatingConveyorMovementViaSegments(){
        if (!isOccupied()) {
            ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}):  Accumulating conveyor: not occupied: nothing to move" }
            return
        }
        if (isCircular) {
            val last = conveyorCells.last()
            if (last.isOccupied && last.isNotBlocked) {
                if (last.item!!.status != ItemStatus.EXITING) {
                    // continuing around, movement is special
                    handleAccumulatingCircularConveyorCase()
                    return
                }
            }
        }
        // could be circular or not, if circular it does not have an item continuing around
        // move items by segment
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Accumulating conveyor: has blocked cells: moving cells by segments forward" }
        for (segment in segments.reversed()) {
            segment.moveCellsForward()
        }
    }

    private fun handleAccumulatingCircularConveyorCase() {
        ProcessModel.logger.trace { "r = ${model.currentReplicationNumber} : $time > ... event executing : CONVEYOR (${this@Conveyor.name}): Accumulating conveyor: has blocked cells: item in last cell is re-circulating" }
        val ms = segments.firstOrNull { (it.leadingCell != null) }
        if (ms != null) {
            // a segment exists that has a movable item
            if (ms != segments.last()) {
                // the last segment is not the first movable segment
                val (f, s) = segments.partition { it.number <= ms.number }
                val rf = f.asReversed()
                val rs = s.asReversed()
                val n = rf + rs
                // move all segments forward starting with the one that could move
                for (segment in n) {
                    segment.moveCellsForward()
                }
            } else {
                // the last segment is the first movable segment
                // the exit cell must be the movable item if we get here
                // we can move the cells forward in the last segment if and only if
                // the entry cell of the first segment is available and nothing is positioned to enter
                val entryCell = segments.first().entryCell
                if (entryCell.isAvailable && positionedToEnter[entryCell] == null) {
                    // go through all segments because movement in last segment could allow
                    // movement in following segment
                    for (segment in segments.reversed()) {
                        segment.moveCellsForward()
                    }
                }
            }
        }
    }
}



