package ksl.simulation

import ksl.utilities.random.rng.RNStreamControlIfc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import ksl.controls.experiments.DesignPointRandomStreamPolicy
import ksl.controls.experiments.DesignedExperiment
import ksl.controls.experiments.ExperimentalDesignIfc
import ksl.controls.experiments.Factor
import ksl.controls.experiments.ParallelDesignedExperiment
import ksl.controls.experiments.TwoLevelFactor
import ksl.controls.experiments.TwoLevelFactorialDesign
import ksl.examples.book.appendixD.GIGcQueue
import ksl.utilities.random.rvariable.ExponentialRV
import org.jetbrains.kotlinx.dataframe.api.*
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

//@Disabled
class ParallelDesignedExperimentTest {

    companion object {
        private const val SERVER_LOW = 1.0
        private const val SERVER_HIGH = 2.0
        private const val ST_LOW = 0.5
        private const val ST_HIGH = 0.8
        private const val REPS_PER_POINT = 3
        private const val LENGTH = 1000.0
        private const val WARMUP = 200.0
        private const val ARRIVAL_STREAM = 1
        private const val SERVICE_STREAM = 2
    }

    private data class DoeSetup(
        val modelName: String,
        val serviceKey: String,
        val factorSettings: Map<Factor, String>,
        val design: ExperimentalDesignIfc
    )

    private fun buildModel(modelName: String, length: Double = LENGTH, warmUp: Double = WARMUP): Model {
        val model = Model(modelName, autoCSVReports = false)
        model.lengthOfReplication = length
        model.lengthOfReplicationWarmUp = warmUp
        GIGcQueue(
            model,
            numServers = 1,
            ad = ExponentialRV(1.0, ARRIVAL_STREAM),
            sd = ExponentialRV(0.5, SERVICE_STREAM),
            name = "MM1Q"
        )
        return model
    }

    private fun modelBuilder(modelName: String, length: Double = LENGTH, warmUp: Double = WARMUP): ModelBuilderIfc {
        return object : ModelBuilderIfc {
            override fun build(
                modelConfiguration: Map<String, String>?,
                experimentRunParameters: ExperimentRunParametersIfc?
            ): Model = buildModel(modelName, length, warmUp)
        }
    }

    private fun buildDoeSetup(modelName: String = "PDE_${System.nanoTime()}"): DoeSetup {
        val fServer = TwoLevelFactor("Server", SERVER_LOW, SERVER_HIGH)
        val fST = TwoLevelFactor("MeanST", ST_LOW, ST_HIGH)
        val design = TwoLevelFactorialDesign(setOf(fServer, fST))
        val serviceKey = "$modelName:ServiceTime.mean"
        val factors = mapOf<Factor, String>(
            fServer to "MM1Q.numServers",
            fST to serviceKey
        )
        return DoeSetup(modelName, serviceKey, factors, design)
    }

    private fun buildParallelDesignedExperiment(
        setup: DoeSetup = buildDoeSetup(),
        length: Double = LENGTH,
        warmUp: Double = WARMUP
    ): ParallelDesignedExperiment {
        return ParallelDesignedExperiment(
            name = "ParallelDesignedExperiment_${System.nanoTime()}",
            modelBuilder = modelBuilder(setup.modelName, length, warmUp),
            factorSettings = setup.factorSettings,
            design = setup.design
        )
    }

    private fun inputKey(run: ksl.controls.experiments.SimulationRun, setup: DoeSetup): Pair<Double, Double> {
        return run.inputs.getValue("MM1Q.numServers") to run.inputs.getValue(setup.serviceKey)
    }

    @Test
    fun parallelDesignedExperimentMatchesDesignedExperimentWithDefaultIndependentStreams() = runBlocking {
        val setup = buildDoeSetup("PDE_Parity_${System.nanoTime()}")
        val sequentialModel = buildModel(setup.modelName)
        val sequential = DesignedExperiment(
            "SequentialDOEParity_${System.nanoTime()}",
            sequentialModel,
            setup.factorSettings,
            setup.design
        )
        sequential.simulateAll(numRepsPerDesignPoint = REPS_PER_POINT)

        val parallel = buildParallelDesignedExperiment(setup)
        parallel.simulateAll(numRepsPerDesignPoint = REPS_PER_POINT)

        val sequentialRuns = sequential.simulationRuns.associateBy { inputKey(it, setup) }
        val parallelRuns = parallel.simulationRuns.associateBy { inputKey(it, setup) }

        assertEquals(sequentialRuns.keys, parallelRuns.keys)
        for (key in sequentialRuns.keys) {
            assertArrayEquals(
                sequentialRuns.getValue(key).replicationObservations("System Time")!!,
                parallelRuns.getValue(key).replicationObservations("System Time")!!,
                1.0e-10,
                "Parallel design point $key must match legacy DesignedExperiment observations"
            )
        }
    }

    @Test
    fun parallelDesignedExperimentUsesDefaultNumRepsPerDesignPointWhenNoOverrideSupplied() = runBlocking {
        val parallel = buildParallelDesignedExperiment(length = 50.0, warmUp = 0.0)
        parallel.defaultNumRepsPerDesignPoint = 4

        parallel.simulateAll()

        assertEquals(4, parallel.numSimulationRuns, "2^2 design must produce four design-point runs")
        for (run in parallel.simulationRuns) {
            assertEquals(
                4,
                run.numberOfReplications,
                "defaultNumRepsPerDesignPoint should apply when no method override is supplied"
            )
        }
    }

    @Test
    fun parallelDesignedExperimentMethodArgumentOverridesDefaultNumRepsPerDesignPoint() = runBlocking {
        val parallel = buildParallelDesignedExperiment(length = 50.0, warmUp = 0.0)
        parallel.defaultNumRepsPerDesignPoint = 2

        parallel.simulateAll(numRepsPerDesignPoint = 5)

        assertEquals(4, parallel.numSimulationRuns, "2^2 design must produce four design-point runs")
        for (run in parallel.simulationRuns) {
            assertEquals(
                5,
                run.numberOfReplications,
                "simulateAll(numRepsPerDesignPoint) should take precedence over the class default"
            )
        }
    }

    @Test
    fun parallelDesignedExperimentUsesCumulativeIndependentStreamAdvancesByDefault() = runBlocking {
        val parallel = buildParallelDesignedExperiment(length = 50.0, warmUp = 0.0)

        parallel.simulateAll(numRepsPerDesignPoint = 3)

        assertEquals(DesignPointRandomStreamPolicy.INDEPENDENT_RANDOM_STREAMS, parallel.streamPolicy)
        assertEquals(
            listOf(0L, 3L, 6L, 9L),
            parallel.simulationRuns.map {
                it.experimentRunParameters.numberOfStreamAdvancesPriorToRunning
            }
        )
    }

    @Test
    fun parallelDesignedExperimentCanUseCommonRandomNumbers() = runBlocking {
        val parallel = buildParallelDesignedExperiment(length = 50.0, warmUp = 0.0)
        parallel.useCommonRandomNumbers()

        parallel.simulateAll(numRepsPerDesignPoint = 3)

        assertEquals(DesignPointRandomStreamPolicy.COMMON_RANDOM_NUMBERS, parallel.streamPolicy)
        assertEquals(
            listOf(0L, 0L, 0L, 0L),
            parallel.simulationRuns.map {
                it.experimentRunParameters.numberOfStreamAdvancesPriorToRunning
            }
        )
    }

    @Test
    fun parallelDesignedExperimentAppliesCustomIndependentStreamSpacing() = runBlocking {
        val parallel = buildParallelDesignedExperiment(length = 50.0, warmUp = 0.0)
        parallel.useIndependentRandomStreams(startingStreamAdvance = 2, streamAdvanceSpacing = 10)

        parallel.simulateAll(numRepsPerDesignPoint = 3)

        assertEquals(
            listOf(2L, 12L, 22L, 32L),
            parallel.simulationRuns.map {
                it.experimentRunParameters.numberOfStreamAdvancesPriorToRunning
            }
        )
    }

    @Test
    fun independentStreamAdvancesCanPassTheIntRange() = runBlocking {
        val parallel = buildParallelDesignedExperiment(length = 50.0, warmUp = 0.0)
        parallel.useIndependentRandomStreams(startingStreamAdvance = 0, streamAdvanceSpacing = 1_000_000_000)

        parallel.simulateAll(numRepsPerDesignPoint = 3)

        assertEquals(
            listOf(0L, 1_000_000_000L, 2_000_000_000L, 3_000_000_000L),
            parallel.simulationRuns.map {
                it.experimentRunParameters.numberOfStreamAdvancesPriorToRunning
            }
        )
    }

    @Test
    fun parallelDesignedExperimentRejectsInvalidFactorSettings() {
        val setup = buildDoeSetup("PDE_Invalid_${System.nanoTime()}")
        val badFactors = setup.factorSettings.toMutableMap()
        val firstFactor = badFactors.keys.first()
        badFactors[firstFactor] = "NotAControl.orParameter"

        val exception = assertFailsWith<IllegalArgumentException> {
            ParallelDesignedExperiment(
                name = "ParallelDesignedExperimentInvalid_${System.nanoTime()}",
                modelBuilder = modelBuilder(setup.modelName),
                factorSettings = badFactors,
                design = setup.design
            )
        }

        assertTrue(exception.message!!.contains("invalid input names"))
    }

    @Test
    fun parallelDesignedExperimentProducesDesignedExperimentStyleDataFrames() = runBlocking {
        val parallel = buildParallelDesignedExperiment()

        parallel.simulateAll(numRepsPerDesignPoint = REPS_PER_POINT)

        assertEquals(12, parallel.replicatedDesignPointsAsDataFrame().rowsCount())
        assertEquals(12, parallel.responseAsDataFrame("System Time").rowsCount())
        assertEquals(12, parallel.replicatedDesignPointsWithResponse("System Time").rowsCount())
        assertEquals(4, parallel.observationsAsMap("System Time").size)
    }

    @Test
    fun parallelDesignedExperimentCallbackUsesDesignPointOrder() = runBlocking {
        val parallel = buildParallelDesignedExperiment(length = 50.0, warmUp = 0.0)
        val callbackPoints = mutableListOf<Int>()

        parallel.simulateAll(
            numRepsPerDesignPoint = 1,
            onDesignPointComplete = { designPoint, snapshot ->
                callbackPoints.add(designPoint.number)
                assertTrue(snapshot != null, "Successful design point should provide a snapshot")
            }
        )

        assertEquals(
            parallel.design.designPoints().map { it.number },
            callbackPoints,
            "Callbacks should be emitted in design-point commit order"
        )
    }

    @Test
    fun parallelDesignedExperimentPropagatesCancellationInsteadOfRecordingDesignPointFailure() {
        val setup = buildDoeSetup("PDE_Cancel_${System.nanoTime()}")
        var buildCount = 0
        val cancellingBuilder = object : ModelBuilderIfc {
            override fun build(
                modelConfiguration: Map<String, String>?,
                experimentRunParameters: ExperimentRunParametersIfc?
            ): Model {
                buildCount++
                if (buildCount == 1) {
                    return buildModel(setup.modelName, length = 50.0, warmUp = 0.0)
                }
                throw CancellationException("intentional parallel design cancellation")
            }
        }
        val parallel = ParallelDesignedExperiment(
            name = "ParallelDesignedExperimentCancel_${System.nanoTime()}",
            modelBuilder = cancellingBuilder,
            factorSettings = setup.factorSettings,
            design = setup.design
        )

        assertFailsWith<CancellationException> {
            runBlocking { parallel.simulateAll(numRepsPerDesignPoint = 1) }
        }

        assertTrue(
            parallel.simulationRuns.isEmpty(),
            "Coroutine cancellation should not be converted into failed design-point runs"
        )
    }

    // ─────────────────────────────────────────────────────────────────
    //  experimentName override + useDesignPointOutputDirs (added when
    //  the Experiment GUI app started getting "Experiment_<counter>_DP_*"
    //  folder names whose prefix changed on every re-run; both knobs
    //  added together to give callers stable, human-readable names and
    //  a flat output layout when per-point dirs are not wanted).
    // ─────────────────────────────────────────────────────────────────

    @Test
    fun explicitExperimentNameAnchorsPerPointNamesAndUseDirsFalseFlattensOutput() = runBlocking {
        val setup = buildDoeSetup("PDE_Anchored_${System.nanoTime()}")
        val outDir = java.nio.file.Files.createTempDirectory("pde-anchored-")
        val anchor = "MyAnchoredAnalysis"
        val parallel = ParallelDesignedExperiment(
            name = "ParallelDesignedExperiment_${System.nanoTime()}",
            modelBuilder = modelBuilder(setup.modelName, length = 50.0, warmUp = 0.0),
            factorSettings = setup.factorSettings,
            design = setup.design,
            pathToOutputDirectory = outDir,
            experimentName = anchor,
            useDesignPointOutputDirs = false
        )
        parallel.simulateAll(numRepsPerDesignPoint = 1)

        // Per-point experiment names persist with the anchor as prefix,
        // not the JVM-counter auto-name.
        val expNames = parallel.simulationRuns.map { it.experimentRunParameters.experimentName }
        assertTrue(
            expNames.isNotEmpty() && expNames.all { it.startsWith("${anchor}_DP_") },
            "All per-point experiment names should be '${anchor}_DP_<n>'; got $expNames"
        )

        // No per-point subdirectories AND no per-point diagnostic
        // log files in flat mode.  Previous behaviour materialised an
        // empty `kslOutput_DP_<n>.txt` per design point — that was
        // noise in the shared analysis directory and the substrate
        // now suppresses it (OutputDirectory.autoCreateOutFile = false
        // in flat mode).  The four format subdirectories
        // (excelDir/dbDir/csvDir/plotDir) are also no longer
        // pre-created since OutputDirectory's subdir properties are
        // lazy — they appear only if a model writes to them.
        val children = outDir.toFile().listFiles().orEmpty()
        val subdirs = children.filter { it.isDirectory }
        assertTrue(
            subdirs.none { it.name.endsWith("_OutputDir") },
            "useDesignPointOutputDirs = false should not create any *_OutputDir subdirs; got $subdirs"
        )
        val perPointLogs = children.filter { it.isFile && it.name.startsWith("kslOutput_DP_") }
        assertTrue(
            perPointLogs.isEmpty(),
            "useDesignPointOutputDirs = false should suppress per-point kslOutput_DP_<n>.txt " +
                "files; got ${perPointLogs.map { it.name }}"
        )
        val formatSubdirs = subdirs.filter { it.name in setOf("excelDir", "dbDir", "csvDir", "plotDir") }
        assertTrue(
            formatSubdirs.isEmpty(),
            "OutputDirectory subdirs (excelDir/dbDir/csvDir/plotDir) should be lazy and not " +
                "pre-created in flat mode; got ${formatSubdirs.map { it.name }}"
        )
    }

    @Test
    fun defaultsPreserveLegacyAutoCounterNamingAndPerPointSubdirs() = runBlocking {
        val setup = buildDoeSetup("PDE_Legacy_${System.nanoTime()}")
        val outDir = java.nio.file.Files.createTempDirectory("pde-legacy-")
        val parallel = ParallelDesignedExperiment(
            name = "ParallelDesignedExperiment_${System.nanoTime()}",
            modelBuilder = modelBuilder(setup.modelName, length = 50.0, warmUp = 0.0),
            factorSettings = setup.factorSettings,
            design = setup.design,
            pathToOutputDirectory = outDir
            // experimentName + useDesignPointOutputDirs defaults intentionally untouched.
        )
        parallel.simulateAll(numRepsPerDesignPoint = 1)

        // Legacy behaviour: the per-point name prefix is the template
        // model's auto-counter name (Experiment_<counter>), and each
        // point gets its own *_OutputDir subdir.
        val expNames = parallel.simulationRuns.map { it.experimentRunParameters.experimentName }
        assertTrue(
            expNames.isNotEmpty() && expNames.all { it.contains("_DP_") },
            "Per-point experiment names should follow '<prefix>_DP_<n>'; got $expNames"
        )
        val subdirs = outDir.toFile().listFiles().orEmpty().filter {
            it.isDirectory && it.name.endsWith("_OutputDir")
        }
        assertEquals(
            parallel.numSimulationRuns,
            subdirs.size,
            "Legacy default should create one *_OutputDir per design point; got ${subdirs.map { it.name }}"
        )
    }

    // ─────────────────────────────────────────────────────────────────
    //  Per-design-point cancellation + per-point lifecycle callbacks
    //  (added for the Experiment app's live status display +
    //  per-point Cancel button).
    // ─────────────────────────────────────────────────────────────────

    @Test
    fun onDesignPointStartFiresBeforeEachPerPointCoroutine() = runBlocking {
        val setup = buildDoeSetup("PDE_StartCb_${System.nanoTime()}")
        val started = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val completed = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val parallel = ParallelDesignedExperiment(
            name = "PDE_${System.nanoTime()}",
            modelBuilder = modelBuilder(setup.modelName, length = 30.0, warmUp = 0.0),
            factorSettings = setup.factorSettings,
            design = setup.design,
            pathToOutputDirectory = java.nio.file.Files.createTempDirectory("pde-startcb-")
        )

        parallel.simulateAll(
            numRepsPerDesignPoint = 1,
            onDesignPointStart = { dp -> started += dp.number },
            onDesignPointComplete = { dp, _ -> completed += dp.number }
        )

        assertEquals(parallel.numSimulationRuns, started.size,
            "onDesignPointStart should fire once per design point")
        assertEquals(parallel.design.designPoints().map { it.number }.toSet(), started.toSet(),
            "onDesignPointStart should fire for every point in the design")
        assertEquals(started.toSet(), completed.toSet(),
            "Every started point should also complete (none missing)")
    }

    /**
     *  Parks point 1 inside its own experiment so the test can cancel a
     *  point that is provably running and provably unfinished. Reaching
     *  `beforeExperiment` proves the coroutine body started (and so has
     *  registered itself); blocking there proves no replication has
     *  completed, so the cancel cannot be racing a finished result.
     */
    private class ParkPointOne(
        parent: ModelElement,
        private val reached: kotlinx.coroutines.CompletableDeferred<Unit>,
        private val release: CountDownLatch
    ) : ModelElement(parent, "ParkPointOne") {

        override fun beforeExperiment() {
            if (!model.experimentName.endsWith("_DP_1")) return
            // Must be a CompletableDeferred, not a latch: the test awaits
            // this from the runBlocking coroutine, which shares its single
            // thread with the launched simulateAll. A blocking wait there
            // would stall the event loop and the run would never start.
            reached.complete(Unit)
            // Deadlock safety valve only; no assertion depends on it.
            release.await(60, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    @Test
    fun cancelDesignPointSkipsTargetedPointAndContinuesOthers() = runBlocking {
        val setup = buildDoeSetup("PDE_CancelOne_${System.nanoTime()}")
        val outDir = java.nio.file.Files.createTempDirectory("pde-cancel-")
        // Point 1 is parked inside its experiment rather than given a
        // "long-ish" replication and a prayer. The previous version bet
        // that a length-2000 run would outlast the round trip from the
        // start callback to cancelDesignPoint. That held on a developer
        // machine with a core per design point and failed under a
        // container CPU quota, where siblings queue and the test thread
        // waits for a timeslice — the cancel then landed after point 1
        // had already finished, and the run reported nothing cancelled.
        val reached = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val parallel = ParallelDesignedExperiment(
            name = "PDE_${System.nanoTime()}",
            modelBuilder = object : ModelBuilderIfc {
                override fun build(
                    modelConfiguration: Map<String, String>?,
                    experimentRunParameters: ExperimentRunParametersIfc?
                ): Model {
                    val model = buildModel(setup.modelName, length = 2000.0, warmUp = 0.0)
                    ParkPointOne(model, reached, release)
                    return model
                }
            },
            factorSettings = setup.factorSettings,
            design = setup.design,
            pathToOutputDirectory = outDir
        )

        val cancelled = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val simJob = launch {
            parallel.simulateAll(
                numRepsPerDesignPoint = 1,
                onDesignPointCancelled = { dp -> cancelled += dp.number }
            )
        }
        // Point 1 is now inside its experiment and cannot finish until released.
        reached.await()
        assertTrue(
            parallel.cancelDesignPoint(1),
            "cancelDesignPoint should accept a point that is parked mid-experiment"
        )
        release.countDown()
        simJob.join()

        assertTrue(
            1 in cancelled,
            "Point 1 should have been cancelled; got cancelled = $cancelled"
        )
        // Cancelled point is NOT recorded in simulationRuns (the commit
        // phase skips DB writes + run accounting for cancelled outcomes).
        val completedPointIds = parallel.simulationRuns.map { run ->
            run.experimentRunParameters.experimentName.substringAfterLast("_DP_").toInt()
        }
        assertTrue(
            1 !in completedPointIds,
            "Cancelled point should not appear in simulationRuns; got $completedPointIds"
        )
        assertTrue(
            completedPointIds.isNotEmpty(),
            "At least one non-cancelled point should have completed"
        )
    }

    @Test
    fun lengthOfReplicationOverrideAppliesToEveryDesignPoint() = runBlocking {
        val setup = buildDoeSetup("PDE_LenOverride_${System.nanoTime()}")
        val outDir = java.nio.file.Files.createTempDirectory("pde-len-")
        val overrideLength = 73.5
        val parallel = ParallelDesignedExperiment(
            name = "PDE_${System.nanoTime()}",
            modelBuilder = modelBuilder(setup.modelName, length = LENGTH, warmUp = 0.0),
            factorSettings = setup.factorSettings,
            design = setup.design,
            pathToOutputDirectory = outDir,
            lengthOfReplication = overrideLength
        )
        parallel.simulateAll(numRepsPerDesignPoint = 1)
        for (run in parallel.simulationRuns) {
            assertEquals(
                overrideLength,
                run.experimentRunParameters.lengthOfReplication,
                "Override $overrideLength should reach every per-point run; got " +
                    "${run.experimentRunParameters.lengthOfReplication} for " +
                    run.experimentRunParameters.experimentName
            )
        }
    }

    @Test
    fun lengthOfReplicationWarmUpOverrideAppliesToEveryDesignPoint() = runBlocking {
        val setup = buildDoeSetup("PDE_WarmOverride_${System.nanoTime()}")
        val outDir = java.nio.file.Files.createTempDirectory("pde-warm-")
        val overrideWarm = 12.0
        val parallel = ParallelDesignedExperiment(
            name = "PDE_${System.nanoTime()}",
            modelBuilder = modelBuilder(setup.modelName, length = LENGTH, warmUp = 0.0),
            factorSettings = setup.factorSettings,
            design = setup.design,
            pathToOutputDirectory = outDir,
            lengthOfReplicationWarmUp = overrideWarm
        )
        parallel.simulateAll(numRepsPerDesignPoint = 1)
        for (run in parallel.simulationRuns) {
            assertEquals(
                overrideWarm,
                run.experimentRunParameters.lengthOfReplicationWarmUp,
                "Warm-up override $overrideWarm should reach every per-point run"
            )
        }
    }

    @Test
    fun runParameterOverridesNullPreservesModelDefaults() = runBlocking {
        val setup = buildDoeSetup("PDE_NoOverride_${System.nanoTime()}")
        val outDir = java.nio.file.Files.createTempDirectory("pde-noor-")
        val parallel = ParallelDesignedExperiment(
            name = "PDE_${System.nanoTime()}",
            modelBuilder = modelBuilder(setup.modelName, length = LENGTH, warmUp = WARMUP),
            factorSettings = setup.factorSettings,
            design = setup.design,
            pathToOutputDirectory = outDir
            // both overrides intentionally omitted (default null)
        )
        parallel.simulateAll(numRepsPerDesignPoint = 1)
        for (run in parallel.simulationRuns) {
            assertEquals(LENGTH, run.experimentRunParameters.lengthOfReplication)
            assertEquals(WARMUP, run.experimentRunParameters.lengthOfReplicationWarmUp)
        }
    }

    @Test
    fun onDesignPointReplicationsFiresOncePerPointWithMatchingKeyAndNonEmptyReps() = runBlocking {
        // Regression guard for the Comparison Analyzer empty-state bug:
        // ExperimentOrchestrator routes per-design-point ReplicationCompleted
        // snapshots into BatchCompleted.replicationsByItem via this
        // callback; without it the Experiment app's Comparison
        // Analyzer tab always rendered "No completed experiment with
        // per-replication data yet."  Two invariants matter here:
        //   1. The callback fires once per design point.
        //   2. The map key the callback uses matches the
        //      snapshot's experiment.exp_name — otherwise downstream
        //      lookups (BatchCompletedComparisonSource keys by
        //      snap.experiment.exp_name) silently miss.
        val setup = buildDoeSetup("PDE_RepsCallback_${System.nanoTime()}")
        val parallel = ParallelDesignedExperiment(
            name = "ParallelDesignedExperiment_${System.nanoTime()}",
            modelBuilder = modelBuilder(setup.modelName, length = 20.0, warmUp = 0.0),
            factorSettings = setup.factorSettings,
            design = setup.design,
            pathToOutputDirectory = java.nio.file.Files.createTempDirectory("pde-reps-cb-")
        )
        val numReps = 3
        val captured = mutableMapOf<String, List<ksl.utilities.io.dbutil.SimulationSnapshot.ReplicationCompleted>>()
        val capturedSnapshotNames = mutableListOf<String?>()
        parallel.simulateAll(
            numRepsPerDesignPoint = numReps,
            onDesignPointComplete = { _, snap -> capturedSnapshotNames.add(snap?.experiment?.exp_name) },
            onDesignPointReplications = { name, reps -> captured[name] = reps }
        )
        // Every design point fired the callback.
        assertEquals(
            parallel.numSimulationRuns,
            captured.size,
            "onDesignPointReplications should fire once per design point"
        )
        // Each captured list contains numReps ReplicationCompleted entries.
        for ((name, reps) in captured) {
            assertEquals(
                numReps, reps.size,
                "design point '$name' should yield $numReps ReplicationCompleted snapshots; got ${reps.size}"
            )
        }
        // Keys match the experiment.exp_name on the corresponding
        // snapshot — this is what BatchCompletedComparisonSource looks
        // up with.  Mismatch would silently empty every comparison row.
        val snapshotNames = capturedSnapshotNames.filterNotNull().toSet()
        assertEquals(
            snapshotNames, captured.keys,
            "replications keys should equal the set of snapshot experiment.exp_names"
        )
    }

    @Test
    fun cancelDesignPointOnUnknownIdReturnsFalse() = runBlocking {
        val setup = buildDoeSetup("PDE_CancelUnknown_${System.nanoTime()}")
        val parallel = ParallelDesignedExperiment(
            name = "PDE_${System.nanoTime()}",
            modelBuilder = modelBuilder(setup.modelName, length = 10.0, warmUp = 0.0),
            factorSettings = setup.factorSettings,
            design = setup.design,
            pathToOutputDirectory = java.nio.file.Files.createTempDirectory("pde-cancel-unk-")
        )
        // Before any run is in flight, no point is active.
        assertFalse(
            parallel.cancelDesignPoint(999),
            "cancelDesignPoint on an unknown / inactive point should return false"
        )
        // Even after a completed run, prior points are no longer active.
        parallel.simulateAll(numRepsPerDesignPoint = 1)
        assertFalse(
            parallel.cancelDesignPoint(1),
            "cancelDesignPoint on a completed point should return false"
        )
    }

    @Test
    fun independentStreamsStartingPastTheLastSubStreamAreRefusedWhenSet() {
        val parallel = buildParallelDesignedExperiment(length = 50.0, warmUp = 0.0)
        assertFailsWith<IllegalArgumentException> {
            parallel.useIndependentRandomStreams(startingStreamAdvance = RNStreamControlIfc.SUB_STREAMS_PER_STREAM)
        }
    }
}
