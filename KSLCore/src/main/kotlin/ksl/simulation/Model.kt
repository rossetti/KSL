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

package ksl.simulation

import io.github.oshai.kotlinlogging.KLogger
import kotlin.time.Instant
import ksl.animation.AnimationSink
import ksl.animation.NullAnimationSink
import ksl.animation.animationInventory
import ksl.calendar.CalendarIfc
import ksl.calendar.PriorityQueueEventCalendar
import ksl.controls.ControlType
import ksl.controls.Controls
import ksl.controls.experiments.ExperimentRunDefaults
import ksl.modeling.elements.RandomElementIfc
import ksl.modeling.entity.DepotNotices
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.SpatialModel
import ksl.modeling.variable.*
import ksl.utilities.io.KSL
import ksl.utilities.io.LogPrintWriter
import ksl.utilities.io.OutputDirectory
import ksl.utilities.random.rng.RNStreamControlIfc
import ksl.utilities.random.rng.RNStreamFactory
import ksl.utilities.random.rng.RNStreamProvider
import ksl.utilities.random.rvariable.parameters.RVParameterSetter
import ksl.utilities.statistic.StatisticIfc
import io.github.oshai.kotlinlogging.KotlinLogging
import ksl.observers.textfile.CSVExperimentReport
import ksl.observers.textfile.CSVReplicationReport
import ksl.utilities.io.dbutil.KSLDatabase
import ksl.utilities.io.dbutil.KSLDatabaseObserver
import ksl.utilities.random.rvariable.parameters.RVParameterSetter.Companion.rvParamConCatChar
import java.nio.file.Path
import kotlin.time.Clock
import kotlin.time.Duration

private var simCounter: Int = 0

/**
 *  A simulation model is a representation of a system for the purpose of recreating the system's behavior
 *  over time. A KSL model consists of many model elements that represent the components of the system.
 *  The user create a model to contain model elements and adds the model elements prior to executing
 *  the simulation.
 *
 *  ```
 *     val model = Model("Drive Through Pharmacy", autoCSVReports = true)
 *     model.numberOfReplications = 30
 *     model.lengthOfReplication = 20000.0
 *     model.lengthOfReplicationWarmUp = 5000.0
 *     // add DriveThroughPharmacy to the main model
 *     val dtp = DriveThroughPharmacy(model, 1)
 *     dtp.arrivalRV.initialRandomSource = ExponentialRV(6.0, 1)
 *     dtp.serviceRV.initialRandomSource = ExponentialRV(3.0, 2)
 *     model.simulate()
 *     model.print()
 *  ```
 *  @param simulationName the name of the simulation model. This name must be unique within the context
 *  of the elements in this model. A unique name is assigned by default.
 *  @param pathToOutputDirectory the path specifying the location where simulation output files will be stored.
 *  By default, this is the simulation name augmented by "_OutputDir".
 *  @param autoCSVReports if true the simulation output results will automatically be stored in comma separated
 *  value files. The default is false.
 *  @param eventCalendar the event calendar to use for holding events. By default, this is a [PriorityQueueEventCalendar].
 *  Supply another if that one's handling of canceled events doesn't suit: it keeps them until their time comes, so a
 *  model canceling very many events far in the future holds on to them. Use one instance per model.
 */
class Model @JvmOverloads constructor(
    val simulationName: String = "Simulation${++simCounter}",
    private val pathToOutputDirectory: Path = KSL.outputSubPath(simulationName.replace(" ", "_") + "_OutputDir"),
    var autoCSVReports: Boolean = false,
    eventCalendar: CalendarIfc = PriorityQueueEventCalendar(),
) : ModelElement(simulationName.replace(" ", "_")), ExperimentIfc {

    /** Per-model element-id counter.  Each Model owns its own elements,
     *  so element ids — and the auto-names derived from them — are reproducible across
     *  builds: identical construction order yields identical ids every time. */
    private var myElementCounter: Int = 0

    /** Next per-model element id.  Called from the ModelElement (parent, name) constructor
     *  via parent.myModel; not part of the public API. */
    internal fun nextElementId(): Int {
        myElementCounter = myElementCounter + 1
        return myElementCounter
    }

    /**
     *  When `true`, each run turns the per-replication CSV report on as it starts, whether it begins
     *  with [simulate] or [initializeReplications], regardless of [autoCSVReports]. Clearing the flag
     *  turns the report off at the next run, unless it was turned on in code. An independent switch
     *  for callers that want exactly one kind of CSV output, such as apps offering per-kind output
     *  toggles. Default `false`; [autoCSVReports] still implies both CSV reports when set.
     */
    var autoReplicationCSVReports: Boolean = false

    /**
     *  When `true`, each run turns the across-replication CSV report on as it starts, whether it begins
     *  with [simulate] or [initializeReplications], regardless of [autoCSVReports]. Clearing the flag
     *  turns the report off at the next run, unless it was turned on in code. The independent
     *  counterpart of [autoReplicationCSVReports]. Default `false`.
     */
    var autoExperimentCSVReports: Boolean = false

    /**
     *  A general user changeable identifier for a model. In general, the identifier might not be unique.
     *  The default is the name of the model, which must be unique within the model element hierarchy, but
     *  could possibly be the same **across** models (i.e. for different models). If it is required that
     *  the identifier is unique across models, it is up to the user and context to ensure that the identifier is unique.
     */
    var modelIdentifier: String = this.name

    private var myOutputDirectory: OutputDirectory? = null

    /**
     * The output directory for the simulation, created lazily on first access. Deferring
     * construction means runs that never produce file output (for example, parallel
     * simulation-optimization evaluations, or per-point and per-scenario models that
     * immediately redirect their output) never open a `kslOutput.txt` log file and never
     * hold its file handle. The property stays reassignable: assigning a value before the
     * first read replaces the default outright, so no default log file is ever opened. The
     * base directory `pathToOutputDirectory` is still created eagerly at construction; only
     * the OutputDirectory (and its log file) is deferred.
     *
     * @return the OutputDirectory for the simulation
     */
    var outputDirectory: OutputDirectory
        get() = myOutputDirectory
            ?: OutputDirectory(pathToOutputDirectory, "kslOutput.txt").also { myOutputDirectory = it }
        set(value) {
            myOutputDirectory = value
        }

    private var myCSVRepReport: CSVReplicationReport? = null
    private var myCSVExpReport: CSVExperimentReport? = null

    /** True when the CSV report flags, not a call in code, turned the per-replication report on. */
    private var myRepReportFromFlags = false

    /** True when the CSV report flags, not a call in code, turned the across-replication report on. */
    private var myExpReportFromFlags = false

    /**
     *  If this property is true, then the console printed summary report will automatically
     *  be printed to the console when the simulation run is completed. The default is false.
     */
    var autoPrintSummaryReport: Boolean = false

    /**
     *  The destination for animation events produced during a run. The model owns a
     *  single sink, reached by any model element as `model.animationSink`. The default
     *  is [NullAnimationSink], whose `isActive` is `false`, so when animation is not
     *  configured the cost is effectively zero: every emission site is guarded by
     *  `if (animationSink.isActive) animationSink.emit(...)`, and with the null sink the
     *  guarded event is never even constructed. [ksl.animation.AnimationCapture] installs a real
     *  sink before a run and restores the null sink afterward; capturing a trace needs only KSLCore
     *  (the application layer's trace attachment is a thin adapter over it).
     */
    var animationSink: AnimationSink = NullAnimationSink

    /**
     *  If supplied, the configuration manager will be called when the model
     *  is set up before running any replications.
     */
    var modelConfigurationManager: ModelConfigurationManagerIfc? = null

    /**
     *  If supplied, the configuration used by the model configuration manager.
     *  Setting this property causes the isConfigured property to report false until
     *  the configuration is applied when the experiment is set up.  If null
     *  is supplied, then isConfigured will always report false.
     */
    var configuration: Map<String, String>? = null
        set(value) {
            isConfigured = false
            field = value
        }

    /**
     *  Indicates if a configuration has been applied. If you supply a configuration
     *  and a model configuration manager, then during the execution of the setUpExperiment() function,
     *  the model will be configured and this property will then report true.
     *  No future configurations will be applied while this property is set to true. If you want
     *  future experiments to apply a configuration, then this property should be set to false.
     *  The only way to set this property to false is to set the configuration property.
     */
    var isConfigured: Boolean = false
        private set

    /**
     *  Controls the execution of events
     */
    internal val myExecutive: Executive = Executive(eventCalendar)

    init {
        // the resources' accounting is checked after every event when ksl.checkInvariants=true
        ksl.modeling.entity.ResourceInvariants.attachIfEnabled(this, myExecutive)
    }

    /**
     * Used internally to specify the model's experiment parameters
     */
    internal val myExperiment: Experiment = Experiment()

    /**
     *  Used internally to control all the random number streams
     */
    internal val myRNStreamProvider = RNStreamProvider(name="${name}:RNStreamProvider")

    /**
     *  The model has a default stream. This property controls which
     *  stream is assigned by default. The value must be >= 1.
     */
    var defaultStreamNumber: Int = myRNStreamProvider.defaultStreamNumber
        set(value) {
            require(value >= 1) {"The default stream number for the model must be >= 1"}
            field = value
        }

    /**
     *  An internal default stream if used will be the provider's default stream
     */
    internal val myDefaultStream by lazy { myRNStreamProvider.rnStream(defaultStreamNumber) }

    /** A flag to control whether a warning is issued if the user does not
     * set the replication run length
     */
    var repLengthWarningMessageOption : Boolean = true

    /**
     *  The base time units for the simulation model. By default, this is 1.0.
     */
    var baseTimeUnit: TimeUnit = TimeUnit.MILLISECOND

    private var myResponses: MutableList<Response> = ArrayList()
    val responses: List<ResponseCIfc>
        get() = myResponses

    /**
     * A list of all the Counters within the model
     */
    private var myCounters: MutableList<Counter> = ArrayList()
    val counters: List<CounterCIfc>
        get() = myCounters


    /**
     * A list of all the HistogramResponses within the model
     */
    private var myHistograms: MutableList<HistogramResponse> = ArrayList()
    val histograms: List<HistogramResponseCIfc>
        get() = myHistograms

    /**
     * A list of all the IntegerFrequencyResponses within the model
     */
    private var myFrequencies: MutableList<IntegerFrequencyResponse> = ArrayList()
    val frequencies: List<FrequencyResponseCIfc>
        get() = myFrequencies

    /**
     *  A list of the TimeSeriesResponse model elements in the model
     */
    val timeSeriesResponses: List<TimeSeriesResponseCIfc>
        get() {
            val list = mutableListOf<TimeSeriesResponseCIfc>()
            for ((_, element) in myModelElementMap) {
                if (element is TimeSeriesResponseCIfc) {
                    list.add(element)
                }
            }
            return list
        }

    /**
     *  The names of all the response variables and counters in the model
     */
    val responseNames: List<String>
        get() {
            val list = mutableListOf<String>()
            val r = myResponses.map { it.name }
            val c = myCounters.map { it.name }
            list.addAll(r)
            list.addAll(c)
            return list
        }

    /**
     * A list of all the Variables within the model
     */
    private var myVariables: MutableList<Variable> = ArrayList()
    val variables: List<VariableIfc>
        get() = myVariables

    /**
     * A list of all random elements within the model
     */
    private var myRandomElements: MutableList<RandomElementIfc> = ArrayList()

    /**
     * A Map that holds all the model elements in the order in which they are
     * created
     */
    private val myModelElementMap: MutableMap<String, ModelElement> = LinkedHashMap()

    /** to hold the controls if used
     *
     */
    private lateinit var myControls: Controls

    internal var batchingElement: StatisticalBatchingElement? = null

    /**
     * A StatisticalBatchingElement is used to control statistical batching for
     * single replication simulations. This method creates and attaches a
     * StatisticalBatchingElement to the model. For convenience, it also returns
     * the created element
     * @param batchingInterval the discretizing interval for TWResponse variables
     * @param name the name of the model element
     * @return the StatisticalBatchingElement
     */
    @Suppress("unused")
    @JvmOverloads
    fun statisticalBatching(batchingInterval: Double = 0.0, name: String? = null): StatisticalBatchingElement {
        if (batchingElement == null) {
            batchingElement = StatisticalBatchingElement(this, batchingInterval, name)
        }
        // We know it's not null at this point
        return batchingElement as StatisticalBatchingElement
    }

    /**
     * to hold the parameters of the random variables if used
     */
    private var myRVParameterSetter: RVParameterSetter? = null

    /**
     *  Checks if the model's rvParameterSetter property has been accessed
     *  and thus that an RVParameterSetter was requested for the model
     */
    fun hasParameterSetter(): Boolean {
        return myRVParameterSetter != null
    }

    /**
     *  The model's parameter setter, made the first time this property is read with the parameters the
     *  model's random variables have then. Changes staged through it are applied at the start of every
     *  run. Only what was staged through the setter is applied: a random source set by hand on a random
     *  variable is kept, and changing one random variable both ways is an error (see
     *  `RVParameterSetter.canApplyParameterChanges`). Reading the model's descriptor or catalog does not
     *  make a setter.
     *
     * @returns the RVParameterSetter of this model
     */
    val rvParameterSetter: RVParameterSetter
        get() {
            if (myRVParameterSetter == null) {
                myRVParameterSetter = RVParameterSetter(this)
            }
            // We know it's not null at this point
            return myRVParameterSetter as RVParameterSetter
        }

    /**
     * Controls the execution of replications
     */
    private val myReplicationProcess: ReplicationProcess = ReplicationProcess("Model: Replication Process")

    init {
        myModel = this
        myParentModelElement = null
        addToModelElementMap(this)
        addDefaultElements()
    }

    val simulationReporter: SimulationReporter = SimulationReporter(this)

    /**
     * Typed emitters for the four simulation lifecycle boundaries.
     *
     * Lazily initialized — accessing this property for the first time creates the
     * [SimulationLifeCycleEmitters] instance and attaches the bridge observer.
     * Zero overhead when unused. Attach subscribers before calling [simulate];
     * dynamic mid-run subscription is not supported.
     */
    val lifeCycleEmitters: SimulationLifeCycleEmitters by lazy {
        val emitters = SimulationLifeCycleEmitters()
        attachModelElementObserver(SimulationLifeCycleBridge(this, emitters))
        emitters
    }

    /**
     *  Constructs a data class that describes the model's current configuration.
     *
     *  The returned [ModelDescriptor] captures all three control families (numeric, string,
     *  and JSON) via [ksl.controls.Controls.exportAll], along with the model's intrinsic
     *  run-parameter defaults (via [ksl.controls.experiments.ExperimentRunDefaults]),
     *  random variable parameter data, and response names.
     *
     *  Runtime-identification values (`experimentName`, `experimentId`, `runName`) are
     *  deliberately omitted from the descriptor — they identify a particular run rather
     *  than the model itself, and including them would make the descriptor JSON vary
     *  byte-for-byte across builds for reasons unrelated to model content.
     *
     *  @return the model descriptor at the time of the call
     */
    fun modelDescriptor(): ModelDescriptor {
        val runDefaults = ExperimentRunDefaults(
            numberOfReplications                      = this.numberOfReplications,
            numChunks                                 = this.numChunks,
            startingRepId                             = this.startingRepId,
            lengthOfReplication                       = this.lengthOfReplication,
            lengthOfReplicationWarmUp                 = this.lengthOfReplicationWarmUp,
            replicationInitializationOption           = this.replicationInitializationOption,
            maximumAllowedExecutionTimePerReplication = this.maximumAllowedExecutionTimePerReplication,
            resetStartStreamOption                    = this.resetStartStreamOption,
            advanceNextSubStreamOption                = this.advanceNextSubStreamOption,
            antitheticOption                          = this.antitheticOption,
            numberOfStreamAdvancesPriorToRunning      = this.numberOfStreamAdvancesPriorToRunning,
            garbageCollectAfterReplicationFlag        = this.garbageCollectAfterReplicationFlag
        )
        return ModelDescriptor(
            modelIdentifier        = this.modelIdentifier,
            modelName              = this.name,
            responseNames          = this.responseNames.toSet(),
            experimentRunDefaults  = runDefaults,
            controls               = this.controls().exportAll(),
            rvParameterData        = RVParameterSetter(this).rvParametersData,
            configuration          = this.configuration,
            baseTimeUnit           = this.baseTimeUnit,
            catalog                = this.modelCatalog,
            animationInventory     = this.animationInventory(),
            inputs                 = this.modelInputs(),
            conditionalResponses   = this.conditionalResponseListing()
        )
    }

    /** The conditional responses of every element, merged by response name with their settings joined. */
    internal fun conditionalResponseListing(): List<ConditionalResponse> {
        val all = mutableListOf<ConditionalResponse>()
        collectConditionalResponses(all)
        val merged = linkedMapOf<String, MutableList<SettingCondition>>()
        for (cr in all) {
            val conditions = merged.getOrPut(cr.name) { mutableListOf() }
            for (c in cr.presentWhen) if (c !in conditions) conditions.add(c)
        }
        return merged.map { (n, c) -> ConditionalResponse(n, c) }
    }

    /**
     *  Model-assembly-level curation blocks, replayed (in call order) after the
     *  element roll-up during catalog assembly.  See [curateCatalog].
     */
    private val myCurationBlocks = mutableListOf<CatalogCurationScope.() -> Unit>()

    /**
     *  Curate the model's catalog at assembly time: add, override, remove, or
     *  clear nominations on top of what the element [ModelElement.specifyCatalog]
     *  roll-up produced.  Use it to add model-specific nominations, relabel an
     *  element's nomination (re-nominating a key replaces it — the model-level
     *  metadata wins), or prune a catalog that a heavily-reused element has
     *  over-populated:
     *
     *  ```
     *  model.curateCatalog {
     *      clearElementNominations()                 // start from a clean slate, then…
     *      output(bottleneck.utilization) { displayName = "Bottleneck Utilization" }
     *      denominateInputs { it.kind == NominatedInputKind.RV_PARAMETER }
     *  }
     *  ```
     *
     *  Blocks are stored and applied when the catalog is assembled (when
     *  [modelCatalog] or [modelDescriptor] is read).  An invalid nomination in a
     *  curation block throws `IllegalArgumentException` at that point; `denominate`
     *  operations are lenient (a no-op when the target is absent).
     */
    fun curateCatalog(block: CatalogCurationScope.() -> Unit) {
        myCurationBlocks.add(block)
    }

    /**
     *  Assembles the catalog: rolls up every element's [ModelElement.specifyCatalog]
     *  in tree order, then applies the [curateCatalog] blocks.  Returns the catalog
     *  (or `null` when empty) with the problems recorded during the lenient roll-up.
     */
    private fun assembleCatalog(): Pair<ModelCatalog?, List<String>> {
        val builder = ModelCatalogBuilder(this)
        return builder.assemble(
            rollUp = { b -> specifyCatalogActions(b) },
            curation = myCurationBlocks
        )
    }

    /**
     *  The author-curated catalog of nominated inputs and outputs, or `null` when
     *  nothing was nominated.  Recomputed on each access by rolling up every
     *  element's [ModelElement.specifyCatalog] and applying the [curateCatalog]
     *  blocks; flows into [modelDescriptor] as [ModelDescriptor.catalog].
     */
    val modelCatalog: ModelCatalog?
        get() = assembleCatalog().first

    /**
     *  Problems noticed while assembling the catalog — invalid element-level
     *  nominations that were skipped (e.g. a library element nominating a renamed
     *  response).  Empty when the roll-up was clean.  Useful for diagnosing a
     *  reusable element's `specifyCatalog`.
     */
    fun catalogIssues(): List<String> = assembleCatalog().second

    /**
     * Attaches the CSVReplicationReport to the model if not attached.
     * If you turn on the reporting, you need to do it before running the simulation.
     *
     */
    fun turnOnReplicationCSVStatisticReporting() {
        myRepReportFromFlags = false
        attachReplicationCSVReport()
    }

    private fun attachReplicationCSVReport() {
        if (myCSVRepReport == null) {
            myCSVRepReport = CSVReplicationReport(model)
        }
        // Use a local variable to avoid repeated non-null assertions
        val report = myCSVRepReport
        if (report != null && !isModelElementObserverAttached(report)) {
            attachModelElementObserver(report)
        }
    }

    /**
     * Detaches the CSVReplicationReport from the model.
     *
     */
    fun turnOffReplicationCSVStatisticReporting() {
        myRepReportFromFlags = false
        detachReplicationCSVReport()
    }

    private fun detachReplicationCSVReport() {
        // Use a local variable to avoid non-null assertion
        val report = myCSVRepReport
        if (report == null) {
            return
        }
        detachModelElementObserver(report)
        myCSVRepReport = null
    }

    /**
     * Attaches the CSVExperimentReport to the model if not attached.
     *
     */
    fun turnOnAcrossReplicationStatisticReporting() {
        myExpReportFromFlags = false
        attachAcrossReplicationCSVReport()
    }

    private fun attachAcrossReplicationCSVReport() {
        if (myCSVExpReport == null) {
            myCSVExpReport = CSVExperimentReport(model)
        }
        // Use a local variable to avoid repeated non-null assertions
        val report = myCSVExpReport
        if (report != null && !isModelElementObserverAttached(report)) {
            attachModelElementObserver(report)
        }
    }

    /**
     * Detaches the CSVExperimentReport from the model.
     *
     */
    fun turnOffAcrossReplicationStatisticReporting() {
        myExpReportFromFlags = false
        detachAcrossReplicationCSVReport()
    }

    private fun detachAcrossReplicationCSVReport() {
        // Use a local variable to avoid non-null assertion
        val report = myCSVExpReport
        if (report == null) {
            return
        }
        detachModelElementObserver(report)
        myCSVExpReport = null
    }

    /**
     *  Applies [autoCSVReports], [autoReplicationCSVReports] and [autoExperimentCSVReports] as each run
     *  starts. A flag that is set turns its report on. A flag that is clear turns its report off only if
     *  an earlier run's flags turned it on, so a report turned on in code stays on.
     */
    private fun applyCSVReportFlags() {
        if (autoCSVReports || autoReplicationCSVReports) {
            if (myCSVRepReport == null) myRepReportFromFlags = true
            attachReplicationCSVReport()
        } else if (myRepReportFromFlags) {
            myRepReportFromFlags = false
            detachReplicationCSVReport()
        }
        if (autoCSVReports || autoExperimentCSVReports) {
            if (myCSVExpReport == null) myExpReportFromFlags = true
            attachAcrossReplicationCSVReport()
        } else if (myExpReportFromFlags) {
            myExpReportFromFlags = false
            detachAcrossReplicationCSVReport()
        }
    }

    /**
     *  True when the next run will write the per-replication CSV report: [autoCSVReports] or
     *  [autoReplicationCSVReports] is set, or the report was turned on in code.
     */
    val isReplicationCSVReportOn: Boolean
        get() = autoCSVReports || autoReplicationCSVReports || (myCSVRepReport != null && !myRepReportFromFlags)

    /**
     *  True when the next run will write the across-replication CSV report: [autoCSVReports] or
     *  [autoExperimentCSVReports] is set, or the report was turned on in code.
     */
    val isAcrossReplicationCSVReportOn: Boolean
        get() = autoCSVReports || autoExperimentCSVReports || (myCSVExpReport != null && !myExpReportFromFlags)

    /**
     * Tells the model to capture statistical output for within replication
     * and across replication responses to comma-separated value files. If you do not
     * want both turned on, or you want to control the reporting more directly then use the
     * individual functions for this purpose.  Turning on the reporting only affects the next simulation run. So,
     * turn on the reporting before you simulate.  If you want the reporting all the time, then
     * supply the autoCSVReports option as true when you create the model.
     */
    fun turnOnCSVStatisticalReports() {
        turnOnReplicationCSVStatisticReporting()
        turnOnAcrossReplicationStatisticReporting()
    }

    /**
     *  Tells the model to stop collecting and reporting within and across replication
     *  statistics as comma separated value (CSV) files.
     */
    fun turnOffCSVStatisticalReports() {
        turnOffReplicationCSVStatisticReporting()
        turnOffAcrossReplicationStatisticReporting()
    }

    /**
     * A flag to indicate whether the simulation is done A simulation can be done if:
     * 1) it ran all of its replications 2) it was ended by a
     * client before completing all of its replications 3) it ended because it
     * exceeded its maximum allowable execution time before completing all of
     * its replications. 4) its end condition was satisfied
     *
     */
    @Suppress("unused")
    val isDone: Boolean
        get() = myReplicationProcess.isDone

    /**
     * Returns if the elapsed execution time exceeds the maximum time allowed.
     * Only true if the maximum was set and elapsed time is greater than or
     * equal to maximumAllowedExecutionTime
     */
    @Suppress("unused")
    val isExecutionTimeExceeded: Boolean
        get() = myReplicationProcess.isExecutionTimeExceeded

    /**
     * Returns system time in nanoseconds that the simulation started
     */
    @Suppress("unused")
    val beginExecutionTime: Instant
        get() = myReplicationProcess.beginExecutionTime

    /**
     * Gets the clock time in nanoseconds since the simulation was
     * initialized
     */
    @Suppress("unused")
    val elapsedExecutionTime: Duration
        get() = myReplicationProcess.elapsedExecutionTime

    /**
     * Returns system time in nanoseconds that the simulation ended
     */
    @Suppress("unused")
    val endExecutionTime: Instant
        get() = myReplicationProcess.endExecutionTime

    /**
     * The maximum allotted (suggested) execution (real) clock for the
     * entire iterative process in nanoseconds. This is a suggested time because the execution
     * time requirement is only checked after the completion of an individual
     * step. After it is discovered that cumulative time for executing the step
     * has exceeded the maximum time, then the iterative process will be ended
     * (perhaps) not completing other steps.
     */
    var maximumAllowedExecutionTime: Duration
        get() = myReplicationProcess.maximumAllowedExecutionTime
        set(value) {
            myReplicationProcess.maximumAllowedExecutionTime = value
        }

    /**
     * Returns the replications completed since the simulation was
     * last initialized
     *
     * @return the number of replications completed
     */
    val numberReplicationsCompleted: Int
        get() = myReplicationProcess.numberStepsCompleted

    /**
     * Checks if the simulation is in the created state. If the
     * simulation is in the created execution state, this method will return true.
     *
     * @return true if in the created state
     */
    @Suppress("unused")
    val isCreated: Boolean
        get() = myReplicationProcess.isCreated

    /**
     * Checks if the simulation is in the initialized state After the
     * simulation has been initialized, this method will return true
     *
     * @return true if initialized
     */
    @Suppress("unused")
    val isInitialized: Boolean
        get() = myReplicationProcess.isInitialized

    /**
     * A model is running if it has been told to simulate (i.e.,
     * simulate() or runNextReplication()) but has not yet been told to end().
     *
     */
    val isRunning: Boolean
        get() = myReplicationProcess.isRunning

    /**
     * The complement of isRunning
     */
    val isNotRunning: Boolean
        get() = !isRunning

    /**
     * True from the first event of a replication until its after-replication actions have finished. It is false
     * between replications and while a replication is set up, which includes every `initialize()`, although
     * [isRunning] is true then.
     *
     * An `initialize()` establishes the state at time zero and schedules what happens next. What happens in the
     * simulation itself, such as sending a vehicle or handing over a demand, a task or a signal, must wait for the
     * first event, and throws until this is true. To have it happen at time zero, schedule an event with no delay
     * and do it from there.
     */
    var hasReplicationStarted: Boolean = false
        private set

    /**
     * Tells one replication from every other of this model, over all its runs. It changes before any element is made
     * ready, so an object can see whether it was already made ready for this replication.
     */
    internal var replicationSetupCount: Long = 0
        private set

    /** Throws unless the replication has started: [operation] is something that happens during its events. */
    internal fun requireReplicationStarted(operation: String) {
        check(hasReplicationStarted) {
            "$operation is allowed only once the replication has started, not from initialize() or outside a " +
                "replication; to do it at time zero, schedule an event with no delay in initialize() and call it " +
                "from there. Model.hasReplicationStarted is the check."
        }
    }

    // How many movement callbacks (a speed policy, a movement listener or a movement gate of a guided transporter or
    // a movable resource) are running now. One count for the whole model, because a callback that commands any vehicle
    // re-enters a movement engine part way through another vehicle's step.
    private var myMovementCallbackDepth: Int = 0

    /**
     * True while a vehicle's speed policy, movement listener or movement gate is running. Commanding a vehicle then
     * throws; schedule an event, even with no delay, and command the vehicle from it.
     */
    val isInMovementCallback: Boolean
        get() = myMovementCallbackDepth > 0

    /** What this model's depots hold back from their listeners while a resource moves between pools. */
    internal val depotNotices: DepotNotices = DepotNotices()

    /** Runs [callback] as a movement callback, so that commands to vehicles from inside it are refused. */
    internal fun <T> inMovementCallback(callback: () -> T): T {
        myMovementCallbackDepth++
        try {
            return callback()
        } finally {
            myMovementCallbackDepth--
        }
    }

    /** Throws when a movement callback is running: [operation] would re-enter a movement engine part way through a step. */
    internal fun requireNotInMovementCallback(operation: String) {
        check(myMovementCallbackDepth == 0) {
            "$operation cannot be called while a speed policy, movement listener or movement gate is running; " +
                "schedule an event, even with no delay, and call it from there. Model.isInMovementCallback is the check."
        }
    }

    /**
     * Checks if the simulation is in the completed step state After the
     * simulation has successfully completed a replication, this property will be true.
     */
    @Suppress("unused")
    val isReplicationCompleted: Boolean
        get() = myReplicationProcess.isStepCompleted

    /**
     * Checks if the simulation is in the ended state. After the simulation has been ended, this property will return true
     */
    @Suppress("unused")
    val isEnded: Boolean
        get() = myReplicationProcess.isEnded

    /**
     * The simulation may end by a variety of means. This checks
     * if the simulation ended because it ran all of its replications, true if all completed
     */
    @Suppress("unused")
    val allReplicationsCompleted: Boolean
        get() = myReplicationProcess.allStepsCompleted

    /**
     * The simulation may end by a variety of means, this method checks
     * if the simulation ended because it was stopped, true if it was stopped via stop()
     */
    @Suppress("unused")
    val stoppedByCondition: Boolean
        get() = myReplicationProcess.stoppedByCondition


    /**
     * The simulation may end by a variety of means, this method checks
     * if the simulation ended but was unfinished, not all replications were completed.
     */
    @Suppress("unused")
    val isUnfinished: Boolean
        get() = myReplicationProcess.isUnfinished


    private fun addDefaultElements() {

    }

    override var mySpatialModel: SpatialModel? = Euclidean2DPlane()

    /**
     * This method can be used to ensure that all model elements within the
     * model use the same spatial model.
     *
     * @param model the spatial model
     */
    @Suppress("unused")
    fun setSpatialModelForAllElements(model: SpatialModel) {
        //set the model's spatial model
        spatialModel = model
        // iterate through all elements and set their spatial model
        for (m in myModelElementMap.values) {
            m.spatialModel = model
        }
    }

    /**
     *  Causes the specified model element to be removed from the model regardless of
     *  its location within the model hierarchy. Any model elements attached to the
     *  supplied model element will also be removed.
     *
     * Recursively removes the model element and the children of the model
     * element and all their children, etc. The children will no longer have a
     * parent and will no longer have a model.  This can only be done when
     * the simulation that contains the model is not running.
     *
     * This method has very serious side effects. After invoking this method:
     *
     * 1) All children of the model element will have been removed from the
     * model.
     * 2) The model element will be removed from its parent's model,
     * element list and from the model. The getParentModelElement() method will
     * return null. In other words, the model element will no longer be connected
     * to a parent model element.
     * 3) The model element and all its children will no longer be
     * connected. In other words, there is no longer a parent/child relationship
     * between the model element and its former children.
     * 4) This model element and all of its children will no longer belong to a model.
     * 5) The removed elements are no longer part of their former model's model element map.
     * 6) Warm up and timed update listeners are set to null.
     * 7) Any reference to a spatial model is set to null.
     * 8) All observers of the model element are detached.
     * 9) All child model elements are removed. It will no longer have any children.
     *
     * Since it has been removed from the model, it and its children will no
     * longer participate in any of the standard model element actions, e.g.,
     * initialize(), afterReplication(), etc.
     *
     *
     * Notes: 1) This method removes from the list of model elements. Thus, if a
     * client attempts to use this method, via code iterating the list, a
     * concurrent modification exception will occur.
     * 2) The user is responsible for ensuring that other references to the model
     * element are correctly handled.  If references to the model element exist within
     * other data structures/collections, then the user is responsible for appropriately
     * addressing those references. This is especially important for any observers
     * of the removed model element.  The observers will be notified that the model
     * element is being removed. It is up to the observer to correctly react to
     * the removal. If the observer is a subclass of ModelElementObserver, then
     * implementing the removedFromModel() method can be used. If the observer is a
     * general Observer, then use REMOVED_FROM_MODEL to check if the element is being removed.
     */
    @Suppress("unused")
    fun removeFromModel(element: ModelElement) {
        element.removeFromModel()
    }

    /**
     * @param option true means that streams will have their antithetic property set to true
     */
    fun antitheticOption(option: Boolean) {
        myRNStreamProvider.setAllStreamsAntitheticOption(option)
    }

    /**
     * Advances the streams, held by the model, n times. If n &lt;= 0, no
     * advancing occurs
     *
     * @param n the number of times to advance; must be less than
     * [ksl.utilities.random.rng.RNStreamControlIfc.SUB_STREAMS_PER_STREAM], the number of
     * sub-streams a stream holds
     */
    fun advanceSubStreams(n: Long) {
        if (n <= 0) {
            return
        }
        // O(log n) skip-ahead per stream rather than n single-sub-stream advances.
        myRNStreamProvider.advanceAllStreamsBySubStreams(n)
    }

    /**
     * Advances the streams, held by the model, n times. If n &lt;= 0, no
     * advancing occurs
     *
     * @param n the number of times to advance
     */
    fun advanceSubStreams(n: Int) {
        advanceSubStreams(n.toLong())
    }

    /**
     * Causes random number streams that have been added to the model to immediately
     * advance their random number sequence to the next sub-stream if the stream
     * permits advancement via the advanceToNextSubStreamOption.
     */
    fun advanceToNextSubStream() {
        myRNStreamProvider.advanceAllStreamsToNextSubStream()
    }

    /**
     * Causes random number streams that have been added to the model to immediately
     * reset their random number sequence to the beginning of their starting stream
     * if the stream permits resetting via the resetStartStreamOption
     */
    fun resetStartStream() {
        myRNStreamProvider.resetAllStreamsToStart()
    }

    /**
     * Causes random number streams that have been added to the model to immediately
     * reset their random number sequence to the beginning of their current sub-stream.
     */
    fun resetStartSubStream() {
        myRNStreamProvider.resetAllStreamsToStartOfCurrentSubStream()
    }

    /**
     *
     * @return the controls for the model
     */
    fun controls(): Controls {
        if (!::myControls.isInitialized) {
            myControls = Controls(this)
        }
        return myControls
    }

//    /**
//     *  Checks if the supplied string is a valid name for a control
//     *  or random variable parameter
//     */
//    @Suppress("unused")
//    fun validateInputNames(inputNames: Set<String>) : Boolean {
//        for (inputName in inputNames) {
//            if (!controls().hasControl(inputName)) { return false }
//        }
//        val rvp = rvParameterSetter.flatParametersAsDoubles
//        for (inputName in inputNames) {
//            if (!rvp.containsKey(inputName)) { return false }
//        }
//        return true
//    }

    /**
     *  Applies to a lookup argument the same rule the constructor applied to the name.
     *
     *  `ModelElement` replaces `.` with `_` when it stores a name, so a caller who builds a name
     *  containing a dot and later asks for it by what they wrote used to get null — the same answer
     *  as for a name that never existed. The rewrite happened on write and not on read, and the
     *  round trip did not close. Canonicalizing the query closes it, and costs nothing in
     *  precision: two elements whose names differ only by `.` versus `_` cannot both exist, because
     *  `addToModelElementMap` rejects the second as a duplicate of the first's stored name.
     *
     *  Reported at debug rather than warn. Under this rule the lookup now succeeds, so nothing has
     *  gone wrong; the line exists for someone puzzled that `element.name` is not the string they
     *  passed to the constructor.
     */
    private fun canonicalLookupName(name: String): String {
        val canonical = ModelElement.canonicalName(name)
        if (canonical != name) {
            logger.debug {
                "Model: the lookup name '$name' was canonicalized to '$canonical'. A model " +
                    "element's name cannot contain '.', so it is stored with '_' in its place; " +
                    "lookups accept either form."
            }
        }
        return canonical
    }

    /**
     * Returns the response associated with the name or null if the named
     * element is not in the model. Note that this will also return any
     * instances for subclasses of Response (i.e., including TWResponse)
     *
     * @param name The name of the Response model element
     *
     * @return the associated Response. May be null if the provided name
     * does not exist in the model
     * 
     * Note for Java users: This method may return null. Always check for null before using the result.
     */
    fun response(name: String): Response? {
        val key = canonicalLookupName(name)
        val v = myModelElementMap[key] ?: return null
        return v as? Response
    }

    /**
     * Returns the TWResponse associated with the name or null if the named
     * element is not in the model. Note that this will also return any
     * instances for subclasses of TWResponse.
     *
     * @param name The name of the TWResponse model element
     *
     * @return the associated TWResponse may be null if the provided name does not exist in the model
     * 
     * Note for Java users: This method may return null. Always check for null before using the result.
     */
    @Suppress("unused")
    fun timeWeightedResponse(name: String): TWResponse? {
        val r = response(name)
        return if (r == null) {
            null
        } else {
            r as? TWResponse
        }
    }

    /**
     * Returns the counter associated with the name or null if the named
     * element is not in the model.
     *
     * @param name The name of the Counter model element
     *
     * @return the associated Counter.  May be null if the provided name
     * does not exist in the model
     * 
     * Note for Java users: This method may return null. Always check for null before using the result.
     */
    fun counter(name: String): Counter? {
        val key = canonicalLookupName(name)
        val v = myModelElementMap[key] ?: return null
        return v as? Counter
    }

    /**
     * Removes the given model element from the Model's model element map. Any
     * child model elements of the supplied model element are also removed from
     * the map, until all elements below the given model element are removed.
     *
     * @param modelElement
     */
    internal fun removeFromModelElementMap(modelElement: ModelElement) {

        if (myModelElementMap.containsKey(modelElement.name)) {
            //	remove the associated model element from the map, if there
            myModelElementMap.remove(modelElement.name)
            if (modelElement is Response) {
                myResponses.remove(modelElement)
            }
            if (modelElement is Counter) {
                myCounters.remove(modelElement)
            }
            if (modelElement is RandomElementIfc) {
                myRandomElements.remove(modelElement as RandomElementIfc)
            }
            if (modelElement is Variable) {
                if (Variable::class == modelElement::class) {
                    myVariables.remove(modelElement)
                }
            }
            modelElement.currentStatus = Status.MODEL_ELEMENT_REMOVED
            logger.trace { "Model: Removed model element ${modelElement.name} from the model with parent ${modelElement.myParentModelElement?.name}" }
            // remove any of the modelElement's children and so forth from the map
            val i: Iterator<ModelElement> = modelElement.getChildModelElementIterator()
            var m: ModelElement
            while (i.hasNext()) {
                m = i.next()
                removeFromModelElementMap(m)
            }
        }
    }

    internal fun addToModelElementMap(modelElement: ModelElement) {

        if (isRunning) {
            val sb = StringBuilder()
            sb.append("Attempted to add a ${modelElement::class.simpleName} : name = ")
            sb.append(modelElement.name)
            sb.append(", while the simulation was running.")
            throw IllegalStateException(sb.toString())
        }

        if (myModelElementMap.containsKey(modelElement.name)) {
            val sb = StringBuilder()
            sb.append("A ModelElement with the name: ")
            sb.append(modelElement.name)
            sb.append(" has already been added to the Model.")
            sb.appendLine()
            sb.append("Every model element must have a unique name!")
            throw IllegalArgumentException(sb.toString())
        }

        myModelElementMap[modelElement.name] = modelElement
        logger.trace { "Added model element ${modelElement.name} to the model with parent ${modelElement.myParentModelElement?.name}" }

        if (modelElement is Response) {
            myResponses.add(modelElement)
        }

        if (modelElement is Counter) {
            myCounters.add(modelElement)
        }

        if (modelElement is HistogramResponse) {
            myHistograms.add(modelElement)
        }

        if (modelElement is IntegerFrequencyResponse) {
            myFrequencies.add(modelElement)
        }

        if (modelElement is RandomElementIfc) {
            //can't add stream control here. why? causes NullPointerException when trying to access the stream
            myRandomElements.add(modelElement as RandomElementIfc)
        }

        if (modelElement is Variable) {
            if (Variable::class == modelElement::class) {
                myVariables.add(modelElement)
            }
        }

        modelElement.currentStatus = Status.MODEL_ELEMENT_ADDED
    }

    /**
     * Checks to see if the model element has been registered with the Model
     * using it's uniquely assigned name.
     *
     * @param modelElementName the name of the model element to check
     * @return true if contained
     */
    fun containsModelElement(modelElementName: String): Boolean {
        return myModelElementMap.containsKey(canonicalLookupName(modelElementName))
    }

    /**
     * Returns the random variable associated with the name or null if the named
     * element is not in the model. Note that this will also return ANY
     * instances for subclasses of RandomVariable.
     *
     * @param name The name of the RandomVariable model element
     * @return the associated random variable. May be null if the provided name does
     * not exist in the model
     * 
     * Note for Java users: This method may return null. Always check for null before using the result.
     */
    fun randomVariable(name: String): RandomVariable? {
        val key = canonicalLookupName(name)
        val v: ModelElement? = myModelElementMap[key] ?: return null
        return v as? RandomVariable
    }

    /**
     *
     * @return a list containing all RandomVariables within the model
     */
    fun randomVariables(): List<RandomVariable> {
        val list: MutableList<RandomVariable> = mutableListOf()
        for (re in myRandomElements) {
            if (re is RandomVariable) {
                list.add(re)
            }
        }
        return list
    }

    /**
     * Returns the model element associated with the name. In some sense, this
     * model violates encapsulation for ModelElements, but since the client
     * knows the unique name of the ModelElement, we assume that the client
     * knows what they are doing.
     *
     * @param name The name of the model element, the name must not be null
     * @return The named ModelElement if it exists in the model by the supplied
     * name, null otherwise
     * 
     * Note for Java users: This method may return null. Always check for null before using the result.
     */
    fun getModelElement(name: String): ModelElement? {
        return myModelElementMap[canonicalLookupName(name)]
    }

    /**
     * Returns the model element that has the provided unique id or null if not
     * found
     *
     * @param id the identifier getId() of the desired ModelElement
     * @return the ModelElement
     * 
     * Note for Java users: This method may return null. Always check for null before using the result.
     */
    @Suppress("unused")
    fun getModelElement(id: Int): ModelElement? {
        for (entry in myModelElementMap.entries.iterator()) {
            if (entry.value.id == id) {
                return entry.value
            }
        }
        return null
    }

    /** The list is ordered parent-child, in the order of the model element hierarchy
     *
     * @return all the model elements in the model as a List
     */
    internal fun getModelElements(): List<ModelElement> {
        val list = mutableListOf<ModelElement>()
        getAllModelElements(list)
        return list
    }

    /**
     * Schedules the ending of the executive at the provided time
     *
     * @param time the time of the ending event. Must be &gt; 0
     */
    internal fun scheduleEndOfReplicationEvent(time: Double) {
        require(time > 0.0) { "The time must be > 0.0" }
        if (executive.isEndEventScheduled()) {
            // Use a local variable to avoid repeated non-null assertions
            val endEvent = executive.endEvent
            if (endEvent != null) {
                logger.trace { "Already scheduled end of replication event for time = ${endEvent.time} is being cancelled" }
                // already scheduled end event, cancel it
                endEvent.cancel = true
            }
        }
        // schedule the new time
        if (time.isFinite()) {
            logger.trace { "Scheduling end of replication at time: $time" }
            executive.endEvent = EndEventAction().schedule(time)
        } else {
            logger.trace { "Did not schedule end of replication event because time was $time" }
        }
    }

    private inner class EndEventAction : EventAction<Nothing>() {
        override fun action(event: KSLEvent<Nothing>) {
            executive.stop("Scheduled end event occurred at time $time")
        }

        fun schedule(time: Double): KSLEvent<Nothing> {
            return schedule(time, null, KSLEvent.DEFAULT_END_REPLICATION_EVENT_PRIORITY, name = "End Replication")
        }
    }

    /** Counts the number of pre-order traversals for the model element tree and
     * labels each model element with the appropriate left and right traversal
     * count.  Called from Simulation in ReplicationExecutionProcess.initializeIterations()
     *
     * @return the number of traversals in the model element hierarchy
     */
    private fun markPreOrderTraversalModelElementHierarchy() {
        markPreOrderTraversalTree(0)
    }

    private fun setUpReplication() {

        // remove any marked model elements were added during previous replication
//        removeMarkedModelElements();

        // setup warm-up period for the model
        individualElementWarmUpLength = lengthOfReplicationWarmUp

        // control streams for the antithetic option
        handleAntitheticReplications()

        // do all model element beforeReplication() actions
        logger.trace { "Executing before replication actions for model elements" }
        beforeReplicationActions()

        // schedule the end of the replication
        scheduleEndOfReplicationEvent(lengthOfReplication)

        // if necessary, initialize the model elements
        if (replicationInitializationOption) {
            // initialize the model and all model elements with initialize option on
            logger.trace { "Executing initialize() actions for model elements" }
            initializeActions()
        }

        // allow model elements to register conditional actions
        logger.trace { "Registering conditional actions for model elements" }
        registerConditionalActionsWithExecutive()

        // if the monte carlo option is on, call the model element's monteCarlo() methods
        if (monteCarloOption) {
            // since the monte carlo option was turned on, assume everyone wants to listen
            setMonteCarloOptionForModelElements(true)
            logger.trace { "Executing monteCarloActions() actions for model elements" }
            monteCarloActions()
        }
    }

    private fun handleAntitheticReplications() {
        // handle antithetic replications
        if (antitheticOption) {
            logger.trace { "Executing handleAntitheticReplications() setup" }
            if (currentReplicationNumber % 2 == 0) {
                // even number replications
                // return to the beginning of sub-stream
                resetStartSubStream()
                // turn on antithetic sampling
                antitheticOption(true)
            } else  // odd number replication
                if (currentReplicationNumber > 1) {
                    // turn off antithetic sampling
                    antitheticOption(false)
                    // advance to next sub-stream
                    advanceToNextPairSubStream()
                }
        }
    }

    /**
     * Moves the streams of an antithetic run to their next sub-stream. The advance options stay off during
     * such a run so that the end-of-replication advance does nothing, so they are on for this advance only.
     */
    private fun advanceToNextPairSubStream() {
        setAllAdvanceToNextSubStreamOptions(true)
        advanceToNextSubStream()
        setAllAdvanceToNextSubStreamOptions(false)
    }

    /**
     * Sets the reset start stream option for all RandomElementIfc in the model
     * to the supplied value, true is the default behavior. This method is used
     * by an experiment prior to beforeExperimentActions() being called Thus, any
     * RandomElementIfc must already have been created and attached to the model
     * elements
     *
     * @param option The option, true means to reset prior to each experiment
     */
    private fun setAllResetStartStreamOptions(option: Boolean) {
        RNStreamProvider.logger.debug {"Model: $name setting all reset start stream options to: $option"}
        myRNStreamProvider.setAllResetStartStreamOptions(option)
    }

    /**
     * Sets the advance to next sub stream option for all RandomElementIfc in the
     * model to the supplied value, true is the default behavior. True implies
     * that the sub-streams will be advanced at the end of the replication. This
     * method is used by an experiment prior to beforeExperimentActions() being called
     * Thus, any RandomElementIfc must already have been created and attached to
     * the model elements
     *
     * @param option The option, true means to reset prior to each replication
     */
    private fun setAllAdvanceToNextSubStreamOptions(option: Boolean) {
        RNStreamProvider.logger.debug {"Model: $name setting all advance to next sub-stream options to: $option"}
        myRNStreamProvider.setAllAdvanceToNextSubStreamOption(option)
    }

    //called from ReplicationProcess, so internal
    internal fun setUpExperiment() {
        logger.debug { "Setting up experiment $experimentName for the simulation." }
        ModelElement.logger.debug { "Setting up experiment $experimentName for the simulation." }
        executive.initializeCalendar()
        logger.debug { "The executive was initialized prior to any experiments. Current time = $time" }
        executive.terminationWarningMsgOption = false
        markPreOrderTraversalModelElementHierarchy()

        if (hasExperimentalControls()) {
            val cMap: Map<String, Double> = experimentalControls
            // extract controls and apply them
            val k: Int = controls().setControlsFromMap(cMap)
            logger.debug { "$k out of ${cMap.size} numeric controls were applied to Model $name to setup the experiment." }
        }

        if (hasExperimentalStringControls()) {
            val sMap: Map<String, String> = experimentalStringControls
            val k: Int = controls().setStringControlsFromMap(sMap)
            logger.debug { "$k out of ${sMap.size} string controls were applied to Model $name to setup the experiment." }
        }

        if (hasExperimentalJsonControls()) {
            val jMap: Map<String, String> = experimentalJsonControls
            val k: Int = controls().setJsonControlsFromMap(jMap)
            logger.debug { "$k out of ${jMap.size} JSON controls were applied to Model $name to setup the experiment." }
        }

        // if the user has asked for the parameters, then they may have changed
        // thus apply the possibly new parameters to set up the model
        if (myRVParameterSetter != null) {
            logger.debug { "Parameters may have changed. Apply the parameters to the model." }
            // Use a local variable to avoid non-null assertion
            val parameterSetter = myRVParameterSetter
            if (parameterSetter != null) {
                parameterSetter.applyParameterChanges(this)
                logger.debug { "The parameter setter applied the parameter changes." }
            }
        }

        if (!isConfigured && (configuration != null)) {
            configuration?.let {
                modelConfigurationManager?.configure(this, it)
                if (modelConfigurationManager != null){
                    logger.debug { "Model $name has been configured." }
                    isConfigured = true
                }
            }
        }

        // Apply changes that can create or replace random sources before stream positioning.
        // tell the model to use the reset specification from the experiment
        setAllResetStartStreamOptions(resetStartStreamOption)

        if (resetStartStreamOption) {
            logger.debug { "Resetting random number streams to the beginning of their starting stream." }
            resetStartStream()
        }

        if (antitheticOption) {
            // once running, the antithetic option controls stream resets and sub-stream advances by replication pair
            setAllResetStartStreamOptions(false)
        }

        if (numberOfStreamAdvancesPriorToRunning > 0) {
            logger.debug { "Advancing random number streams $numberOfStreamAdvancesPriorToRunning sub-streams prior to running." }
            // Explicit pre-run positioning must not depend on the experiment's
            // end-of-replication sub-stream advance option or a prior run's option.
            setAllAdvanceToNextSubStreamOptions(true)
            advanceSubStreams(numberOfStreamAdvancesPriorToRunning)
        }

        if (antitheticOption) {
            // make sure that streams are not advanced to next sub-streams after each replication.
            // the antithetic option will control this (every other replication)
            setAllAdvanceToNextSubStreamOptions(false)
        } else {
            // tell the model to use the end-of-replication advance specification from the experiment
            setAllAdvanceToNextSubStreamOptions(advanceNextSubStreamOption)
        }
        checkSubStreamsRemainForTheRun()

        // do all model element beforeExperiment() actions
        beforeExperimentActions()
    }

    /**
     * Refuses a run whose replications would need sub-streams past the last one of a stream, which
     * would draw from the sequence of the next stream. Each replication uses one sub-stream, an
     * antithetic pair shares one, and a stream holds
     * [ksl.utilities.random.rng.RNStreamControlIfc.SUB_STREAMS_PER_STREAM] of them.
     */
    private fun checkSubStreamsRemainForTheRun() {
        val needed = when {
            antitheticOption -> (numberOfReplications + 1L) / 2L
            advanceNextSubStreamOption -> numberOfReplications.toLong()
            else -> 1L
        }
        val itr = myRNStreamProvider.streams
        while (itr.hasNext()) {
            val stream = itr.next() as? RNStreamFactory.RNStream ?: continue
            check(stream.subStreamIndex + needed <= RNStreamControlIfc.SUB_STREAMS_PER_STREAM) {
                "The run needs $needed sub-streams of stream ${stream.name} from sub-stream ${stream.subStreamIndex}, " +
                        "but a stream holds ${RNStreamControlIfc.SUB_STREAMS_PER_STREAM}; reduce the advance prior to " +
                        "running or the number of replications."
            }
        }
    }

    internal fun runReplication() {
        try {
            runReplicationActions()
        } finally {
            hasReplicationStarted = false
        }
    }

    private fun runReplicationActions() {
        replicationSetupCount++
        if (maximumAllowedExecutionTimePerReplication > Duration.ZERO) {
            executive.maximumAllowedExecutionTime = maximumAllowedExecutionTimePerReplication
        }
        logger.trace { "Initializing the executive" }
        ModelElement.logger.trace { "Initializing the executive" }
        executive.initialize()
        logger.trace { "The executive was initialized prior to the replication. Current time = $time" }
        logger.trace { "Setting up the replications for model elements" }
        ModelElement.logger.trace { "Setting up the replications for model elements" }
        setUpReplication()
        logger.trace { "Executing the events" }
        ModelElement.logger.trace { "Executing the events" }
        hasReplicationStarted = true
        executive.executeAllEvents()
        logger.trace { "The executive finished executing events. Current time = $time" }
        logger.trace { "Performing end of replication actions for model elements" }
        ModelElement.logger.trace { "Performing end of replication actions for model elements" }
        replicationEndedActions()
        if (advanceNextSubStreamOption) {
            logger.trace { "Advancing random number streams to the next sub-stream" }
            RNStreamProvider.logger.trace {"Model: $name : end replication $currentReplicationNumber : advancing streams to next sub-stream"}
            advanceToNextSubStream()
        }
        logger.trace { "Performing after replication actions for model elements" }
        ModelElement.logger.trace { "Performing after replication actions for model elements" }
        isTerminatingEntities = true
        try {
            afterReplicationActions()
        } finally {
            isTerminatingEntities = false
        }
    }

    /**
     *  True only while the after-replication actions run, when the process models terminate the entities still
     *  waiting and their finally blocks and termination hooks run. A wake-up or activation asked for then is
     *  dropped; at any other time scheduling after the replication has ended is an error, as it has always been.
     */
    internal var isTerminatingEntities: Boolean = false
        private set

    internal fun endExperiment() {
        logger.debug { "Performing after experiment actions for model elements" }
        ModelElement.logger.debug { "Performing after experiment actions for model elements" }
        afterExperimentActions()
        // the last replication of an antithetic run leaves the streams antithetic and part way through a sub-stream.
        // A later run must not inherit that, and it starts on the next sub-stream, as it does after any other run.
        if (antitheticOption) {
            antitheticOption(false)
            advanceToNextPairSubStream()
        }
    }

    private inner class ReplicationProcess(name: String?) : IterativeProcess<ReplicationProcess>(name) {

        override fun initializeIterations() {
            super.initializeIterations()
            applyCSVReportFlags()
            logger.debug { "Starting the simulation for $simulationName" }
            logger.debug { "$name simulating all $numberOfReplications replications of length $lengthOfReplication with warm up $lengthOfReplicationWarmUp ..." }
            logger.debug { "$name Initializing the replications ..." }
            myExperiment.resetCurrentReplicationNumber()
            setUpExperiment()
            if (repLengthWarningMessageOption) {
                if (lengthOfReplication.isInfinite()) {
                    if (maximumAllowedExecutionTimePerReplication == Duration.ZERO) {
                        val sb = StringBuilder()
                        sb.append("Model: Preparing to run replications for model = ${model.simulationName}, experiment ${model.experimentName}:")
                        sb.appendLine()
                        sb.append("The experiment has an infinite horizon for each replication.")
                        sb.appendLine()
                        sb.append("There was no maximum real-clock execution time specified.")
                        sb.appendLine()
                        sb.append("The user is responsible for ensuring that the replications are stopped.")
                        sb.appendLine()
                        KSL.consoleAdvisory(logger) { sb.toString() }
                    }
                }
            }
        }

        override fun endIterations() {
            endExperiment()
            logger.debug { "$name completed $numberOfReplications replications out of $numberOfReplications." }
            logger.debug { "Ended the simulation for $simulationName" }
            super.endIterations()
        }

        override fun hasNextStep(): Boolean {
            return hasMoreReplications()
        }

        override fun nextStep(): ReplicationProcess? {
            return if (!hasNextStep()) {
                null
            } else this
        }

        override fun runStep() {
            myCurrentStep = nextStep()
            myExperiment.incrementCurrentReplicationNumber()
            logger.debug { "Running replication $currentReplicationNumber of $numberOfReplications replications" }
            ModelElement.logger.debug { "Running replication $currentReplicationNumber of $numberOfReplications replications" }
            model.runReplication()
            logger.debug { "Ended replication $currentReplicationNumber of $numberOfReplications replications" }
            ModelElement.logger.debug { "Ended replication $currentReplicationNumber of $numberOfReplications replications" }
            if (garbageCollectAfterReplicationFlag) {
                System.gc()
            }
        }

    }

    override val numChunks: Int
        get() = myExperiment.numChunks

    override val runName: String
        get() = myExperiment.runName

    override val repIdRange: IntRange
        get() = myExperiment.repIdRange

    override var runErrorMsg: String
        get() = myExperiment.runErrorMsg
        set(value) {
            myExperiment.runErrorMsg = value
        }

    override val experimentId: Int
        get() = myExperiment.experimentId

    override var experimentName: String
        get() = myExperiment.experimentName
        set(value) {
            myExperiment.experimentName = value
        }

    override var startingRepId: Int
        get() = myExperiment.startingRepId
        set(value) {
            myExperiment.startingRepId = value
        }

    override val currentReplicationId: Int
        get() = myExperiment.currentReplicationId

    override var numberOfReplications: Int
        get() = myExperiment.numberOfReplications
        set(value) {
            myExperiment.numberOfReplications = value
        }

    override fun numberOfReplications(numReps: Int, antitheticOption: Boolean) {
        myExperiment.numberOfReplications(numReps, antitheticOption)
    }

    override var lengthOfReplication: Double
        get() = myExperiment.lengthOfReplication
        set(value) {
            myExperiment.lengthOfReplication = value
        }

    override var lengthOfReplicationWarmUp: Double
        get() = myExperiment.lengthOfReplicationWarmUp
        set(value) {
            myExperiment.lengthOfReplicationWarmUp = value
        }

    override var replicationInitializationOption: Boolean
        get() = myExperiment.replicationInitializationOption
        set(value) {
            myExperiment.replicationInitializationOption = value
        }

    override var maximumAllowedExecutionTimePerReplication: Duration
        get() = myExperiment.maximumAllowedExecutionTimePerReplication
        set(value) {
            myExperiment.maximumAllowedExecutionTimePerReplication = value
        }

    override var resetStartStreamOption: Boolean
        get() = myExperiment.resetStartStreamOption
        set(value) {
            myExperiment.resetStartStreamOption = value
        }

    override var advanceNextSubStreamOption: Boolean
        get() = myExperiment.advanceNextSubStreamOption
        set(value) {
            myExperiment.advanceNextSubStreamOption = value
        }

    override val antitheticOption: Boolean
        get() = myExperiment.antitheticOption

    override var numberOfStreamAdvancesPriorToRunning: Long
        get() = myExperiment.numberOfStreamAdvancesPriorToRunning
        set(value) {
            myExperiment.numberOfStreamAdvancesPriorToRunning = value
        }

    override var garbageCollectAfterReplicationFlag: Boolean
        get() = myExperiment.garbageCollectAfterReplicationFlag
        set(value) {
            myExperiment.garbageCollectAfterReplicationFlag = value
        }

    override var experimentalControls: Map<String, Double>
        get() = myExperiment.experimentalControls
        set(value) {
            myExperiment.experimentalControls = value
        }

    override var experimentalStringControls: Map<String, String>
        get() = myExperiment.experimentalStringControls
        set(value) {
            myExperiment.experimentalStringControls = value
        }

    override var experimentalJsonControls: Map<String, String>
        get() = myExperiment.experimentalJsonControls
        set(value) {
            myExperiment.experimentalJsonControls = value
        }

    override val currentReplicationNumber : Int
        get() = myExperiment.currentReplicationNumber

    override fun hasExperimentalControls() : Boolean = myExperiment.hasExperimentalControls()

    override fun hasExperimentalStringControls(): Boolean = myExperiment.hasExperimentalStringControls()

    override fun hasExperimentalJsonControls(): Boolean = myExperiment.hasExperimentalJsonControls()

    override fun hasMoreReplications() : Boolean = myExperiment.hasMoreReplications()

    override fun changeRunParameters(runParameters: ExperimentRunParametersIfc) {
        myExperiment.changeRunParameters(runParameters)
    }

    override fun experimentInstance(): Experiment = myExperiment.experimentInstance()

    /**
     * Returns true if additional replications need to be run
     *
     * @return true if additional replications need to be run
     */
    @Suppress("unused")
    fun hasNextReplication(): Boolean {
        return myReplicationProcess.hasNextStep()
    }

    /**
     * Initializes the simulation in preparation for running
     */
    @Suppress("unused")
    fun initializeReplications() {
        myReplicationProcess.initialize()
    }

    /**
     * Runs the next replication if there is one
     */
    @Suppress("unused")
    fun runNextReplication() {
        myReplicationProcess.runNext()
    }

    /** A convenience method for running a simulation
     *
     * @param expName the name of the experiment
     * @param numReps the number of replications
     * @param runLength the length of the simulation replication
     * @param warmUp the length of the warmup period
     */
    @Suppress("unused")
    @JvmOverloads
    fun simulate(numReps: Int = 1, runLength: Double, warmUp: Double = 0.0, expName: String? = null) {
        if (expName != null) {
            experimentName = expName
        }
        numberOfReplications = numReps
        lengthOfReplication = runLength
        lengthOfReplicationWarmUp = warmUp
        simulate()
    }

    /**
     * Runs all remaining replications based on the current settings
     */
    fun simulate() {
        myReplicationProcess.run()
        if (autoPrintSummaryReport) {
            print()
        }
    }

    /**
     *  Prints basic text results to the console.
     *  @param histAndFreq If true, any histogram and integer frequency results are also printed.
     *  The default is true.
     */
    @JvmOverloads
    fun print(histAndFreq: Boolean = true) {
        println()
        println(this)
        println()
        simulationReporter.printHalfWidthSummaryReport()
        println()
        if (histAndFreq) {
            println(simulationReporter.histogramTextResults())
            println(simulationReporter.frequencyTextResults())
        }
    }

    /**
     * Signals the iterative-process loop to stop **after the current replication
     * has finished**.
     *
     * This method operates at the *experiment* level: it sets a flag that the
     * outer replication loop checks between replications.  The Executive's inner
     * event loop never inspects this flag while it is dispatching events.
     *
     * **Do not call from within a model event handler, process step, or any
     * [ModelElement] lifecycle override while a replication is executing.**
     * On an infinite-horizon model the call will be silently ignored and the
     * replication will hang indefinitely.
     *
     * To end the *current replication early* from within model code use
     * [ModelElement.stopReplication] instead, and to also run no further replications
     * use [endAfterCurrentReplication].
     *
     * @param msg optional message recorded as the reason for stopping
     * @throws IllegalStateException if the Executive is currently dispatching
     *   events, i.e. if called from within model code during a replication
     */
    @JvmOverloads
    fun endSimulation(msg: String? = null) {
        check(!myExecutive.isRunning) {
            "endSimulation() called while the Executive is running " +
            "(simTime=${myExecutive.currentTime}). " +
            "This has no effect on the current replication. " +
            "Use ModelElement.stopReplication() to end a replication from within model code, " +
            "and Model.endAfterCurrentReplication() to also run no further replications."
        }
        myReplicationProcess.end(msg)
    }

    /**
     * Runs no further replications once the current one has finished.
     *
     * Unlike [endSimulation], this is safe to call from model code while a replication is
     * executing, such as from an event or a process. The current replication runs to its end as
     * usual, unless model code also ends it early with [ModelElement.stopReplication], and its
     * statistics are collected. The experiment then ends with the stopping condition met, which
     * [stoppedByCondition] reports, instead of running the remaining replications.
     *
     * @param msg optional message recorded as the reason for stopping
     */
    @JvmOverloads
    fun endAfterCurrentReplication(msg: String? = null) {
        myReplicationProcess.stop(msg)
    }

    override fun toString(): String {
        val sb = StringBuilder()
        sb.append("Name: ")
        sb.append(simulationName)
        sb.appendLine()
        sb.append("Last Executive stopping message: ")
        sb.appendLine()
        sb.append("\t")
        sb.append(executive.stoppingMessage)
        sb.appendLine()
        sb.append("Replication Process Information:")
        sb.appendLine()
        sb.append("-------------------------------")
        sb.appendLine()
        sb.append(myReplicationProcess)
        sb.appendLine()
        sb.append("-------------------------------")
        sb.appendLine()
        sb.append(myExperiment.toString())
        sb.appendLine()
        sb.append("-------------------------------")
//        sb.appendLine()
//        sb.append(myExecutive)
        return sb.toString()
    }

    /**
     * The responses as a list of StatisticIfc
     *
     * @return a list of response variables and counters
     */
    val listOfAcrossReplicationStatistics: List<StatisticIfc>
        get() {
            val stats: MutableList<StatisticIfc> = ArrayList()
            for (r in myResponses) {
                val stat = r.acrossReplicationStatistic
                if (r.defaultReportingOption) {
                    stats.add(stat)
                }
            }
            for (c in myCounters) {
                val stat = c.acrossReplicationStatistic
                if (c.defaultReportingOption) {
                    stats.add(stat)
                }
            }
            return stats
        }

    /**
     *   Checks if the supplied set of strings are valid inputs (controls or random variable
     *   parameters).
     *
     *  For controls, by default, the key to associate with the value is the model element's name
     *  concatenated with the property annotated with the control.  For example, if
     *  the resource had the name Worker and annotated property initialCapacity, then the key
     *  will be "Worker.initialCapacity". Note the use of the "." character to separate
     *  the model element name and the property name.  Since the KSL model element naming
     *  convention requires unique names for each model element, the key will be unique for the control.
     *  However, the model element name may be a very long string depending on your approach
     *  to naming the model elements. The name associated with each control can be inspected by
     *  asking the model for its controls via model.controls() and then using the methods on the Controls
     *  class for the names. The controlsMapAsJsonString() or asMap() functions are especially helpful
     *  for this purpose.
     *
     *  For the parameters associated with random variables, the naming convention is different.
     *  Again, the model element name is used as part of the identifier. Then the value of
     *  rvParamConCatString from the companion object is concatenated between the name of the
     *  model element and the name of its parameter.  For example, suppose there is a
     *  random variable that has been named ServiceTimeRV that is exponentially distributed.
     *  Also assume that rvParamConCatString is ".", which is its default value. Then,
     *  to access the mean of the service time random variable, we use "ServiceTimeRV.mean".
     *  Thus, it is important to note the name of the random variable within the model and the
     *  default names used by the KSL for the random variable parameters.  When the modeler does
     *  not explicitly name random variables, the KSL will automatically provide a default
     *  unique name. Thus, if you plan to control a specific random variable's parameters, you
     *  should strongly consider providing an explicit name. To get the names (and current values)
     *  of the random variable parameters, you can print out the toString() method of the
     *  RVParameterSetter class after getting it from the model via the model's rvParameterSetter
     *  property.
     *
     *  @param inputKeys the set of keys to check
     *  @param conCatString the character used to concatenate random variables with their parameters.
     *  By default, this is "."
     *  @return true if all provided input keys are valid; the key of a parameter that holds an array of
     *  values is not, since an input takes a single value
     */
    @JvmOverloads
    fun validateInputKeys(inputKeys: Set<String>, conCatString: Char = rvParamConCatChar): Boolean {
        val rvs = RVParameterSetter(this)
        val controls = Controls(this)
        for (key in inputKeys) {
            if (controls.hasControl(key)) {
                continue
            } else {
                // not a control, check for parameter
                val rvKeys = RVParameterSetter.splitFlattenedRVKey(key, conCatString)
//                println(rvKeys.joinToString())
                if (rvs.containsParameter(rvKeys[0], rvKeys[1]) &&
                    rvs.parameterKind(rvKeys[0], rvKeys[1]) != ModelInputKind.DOUBLE_ARRAY_PARAMETER) {
                    // it is a parameter that takes a single value
                    continue
                } else {
                    // not a control and not a parameter
                    //println("***** Bad key: $key")
                    logger.trace { "The input key '$key' was not a valid control or rv parameter" }
                    return false
                }
            }
        }
        // if we get here, all have validated
        return true
    }

    /**
     *  Every input an experiment can set on this model, in one list with one key scheme: the numeric,
     *  boolean, string and JSON controls (see [controls]), then each parameter of each parameterized random
     *  variable, array parameters included. Each entry gives its key, its kind (which says whether it is
     *  set through the controls or the parameter setter), the element that holds it, and its current value,
     *  with a numeric control's bounds and a string control's allowed values. A bound that is not finite is
     *  left out. A value is kept exactly, and a control's value can be infinite (an event generator's
     *  ending time, by default), so encode the list with a `Json` that allows special floating-point
     *  values, such as `Controls.exportJson`.
     *
     *  The parameter values are those the model's random variables have now; a change staged through
     *  [rvParameterSetter] appears once it is applied. Reading the listing does not give the model a
     *  parameter setter. [inputKeys] and [inputSettings] are the numeric views of the same inputs.
     *
     *  @param conCatString the character joining a random variable's name to its parameter's name
     *  @return the model's inputs, controls first
     */
    @JvmOverloads
    fun modelInputs(conCatString: Char = rvParamConCatChar): List<ModelInput> {
        val inputs = mutableListOf<ModelInput>()
        val controls = controls()
        for (c in controls.asList()) {
            inputs.add(
                ModelInput(
                    key = c.keyName,
                    kind = if (c.type == ControlType.BOOLEAN) ModelInputKind.BOOLEAN_CONTROL else ModelInputKind.NUMERIC_CONTROL,
                    elementName = c.elementName,
                    value = c.value,
                    lowerBound = c.lowerBound.takeIf { it.isFinite() },
                    upperBound = c.upperBound.takeIf { it.isFinite() }
                )
            )
        }
        for (c in controls.stringControlsAsList()) {
            inputs.add(
                ModelInput(
                    key = c.keyName, kind = ModelInputKind.STRING_CONTROL, elementName = c.elementName,
                    text = c.value, allowedValues = c.allowedValues
                )
            )
        }
        for (c in controls.jsonControlsAsList()) {
            inputs.add(
                ModelInput(key = c.keyName, kind = ModelInputKind.JSON_CONTROL, elementName = c.elementName, text = c.value)
            )
        }
        // the element that owns each random variable, found as the parameter setter finds it
        val owners = randomVariables().associate { rv -> rv.name to ModelElementHierarchy.parentElement(rv)?.name }
        for ((rvName, parameters) in RVParameterSetter(this).rvParameters) {
            val owner = owners[rvName]
            val distribution = parameters.rvClassName
            for (p in parameters.doubleParameterNames) {
                inputs.add(
                    ModelInput("$rvName$conCatString$p", ModelInputKind.DOUBLE_PARAMETER, rvName,
                        value = parameters.doubleParameter(p), ownerName = owner, distribution = distribution)
                )
            }
            for (p in parameters.integerParameterNames) {
                inputs.add(
                    ModelInput("$rvName$conCatString$p", ModelInputKind.INTEGER_PARAMETER, rvName,
                        value = parameters.integerParameter(p).toDouble(), ownerName = owner, distribution = distribution)
                )
            }
            for (p in parameters.doubleArrayParameterNames) {
                inputs.add(
                    ModelInput("$rvName$conCatString$p", ModelInputKind.DOUBLE_ARRAY_PARAMETER, rvName,
                        values = parameters.doubleArrayParameter(p).toList(), ownerName = owner,
                        distribution = distribution)
                )
            }
        }
        return inputs
    }

    /**
     * Combines input keys from control keys and parameter keys into a single list.
     * These are the numeric inputs only; [modelInputs] lists every input.
     *
     * @param conCatString A character used as a delimiter for concatenating parameter keys. Defaults to `rvParamConCatChar`.
     * @return A list of strings representing combined input keys from controls and parameter keys.
     */
    @Suppress("unused")
    @JvmOverloads
    fun inputKeys(conCatString: Char = rvParamConCatChar) : List<String> {
        val rvs = RVParameterSetter(this)
        val controls = Controls(this)
        val keys = mutableListOf<String>()
        val rvParameters = rvs.flatParametersAsDoubles(conCatString)
        val rvKeys = rvParameters.keys
        val inputNames = controls.controlKeys()
        keys.addAll(inputNames)
        keys.addAll(rvKeys)
        return keys
    }

    /**
     * Combines inputs from controls and from random variable parameters single map of inputs (key, value)
     * These are the numeric inputs only; [modelInputs] lists every input.
     *
     * @param conCatString A character used as a delimiter for concatenating parameter keys. Defaults to `rvParamConCatChar`.
     * @return the map of current inputs for the model
     */
    @Suppress("unused")
    @JvmOverloads
    fun inputSettings(conCatString: Char = rvParamConCatChar) : Map<String, Double> {
        val map = mutableMapOf<String, Double>()
        val rvs = RVParameterSetter(this)
        val controls = Controls(this)
        map.putAll(controls.asMap())
        map.putAll(rvs.flatParametersAsDoubles(conCatString))
        return map
    }

    /**
     * Validates the provided set of response names are associated with the model's responses
     * ([ksl.modeling.variable.Response], [ksl.modeling.variable.TWResponse], or
     * [ksl.modeling.variable.Counter]).
     *
     * @param responseNames the set of response names to be validated
     * @return true if every name in [responseNames] is a response on this model;
     *         false if any name does not resolve. An empty input set returns true
     *         (vacuously satisfied).
     */
    fun validateResponseNames(responseNames: Set<String>): Boolean {
        val modelResponses = this.responseNames.toSet()
        return modelResponses.containsAll(responseNames)
    }

    /**
     *  Creates a default (SQLLite) database that uses the model's name and is
     *  created within the model's output database directory. The database can
     *  then be used by a KSLDatabaseObserver
     */
    fun createDefaultDatabase() : KSLDatabase {
        return KSLDatabase("${model.simulationName}.db".replace(" ", "_"),
            model.outputDirectory.dbDir)
    }

    /**
     *  Creates a KSLDatabaseObserver that uses a default (SQLLite) database
     *  with the model's name forming the database name and placing the database
     *  in the model's output database directory.
     */
    @Suppress("unused")
    @JvmOverloads
    fun createDefaultDatabaseObserver(clearDataBeforeExperimentOption: Boolean = false) : KSLDatabaseObserver {
        return KSLDatabaseObserver(model, createDefaultDatabase(), clearDataBeforeExperimentOption)
    }

    /**
     *  Creates a results database in memory, labeled with the simulation's name. It lives until its `close()`,
     *  or until the program ends, and its data go with it; its `saveToFile` keeps them in an H2 file. Pass it
     *  to [createDatabaseObserver] to collect the model's results in it.
     */
    fun createInMemoryDatabase(): KSLDatabase {
        return KSLDatabase.createInMemoryKSLDatabase(simulationName)
    }

    /**
     *  Creates a KSLDatabaseObserver that collects the model's results in the given database, such as one made by
     *  [createInMemoryDatabase] or [createDefaultDatabase].
     *
     *  @param db the database to hold the results
     *  @param clearDataBeforeExperimentOption indicates whether data should be cleared before each experiment
     */
    @JvmOverloads
    fun createDatabaseObserver(db: KSLDatabase, clearDataBeforeExperimentOption: Boolean = false): KSLDatabaseObserver {
        return KSLDatabaseObserver(model, db, clearDataBeforeExperimentOption)
    }

    companion object {

        /**
         * Used to assign unique enum constants
         */
        private var myEnumCounter_ = 0

        @Suppress("unused")
        @JvmStatic
        val nextEnumConstant: Int
            get() = ++myEnumCounter_

        /**
         *
         * @return a comparator that compares based on getId()
         */
        @Suppress("unused")
        @JvmStatic
        val modelElementComparator: Comparator<ModelElement>
            get() = ModelElementComparator()

        /**
         * A global logger for logging
         */
        @JvmStatic
        val logger: KLogger = KotlinLogging.logger {}
    }
}
