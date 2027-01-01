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

package ksl.server.mcp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import ksl.service.capability.run.BundleRegistry
import ksl.service.capability.run.RunApplicationService
import ksl.service.capability.run.RunService
import ksl.service.config.ServerConfig
import ksl.service.job.JobManager
import ksl.service.store.ArtifactStore
import ksl.service.store.ResultStore

/**
 * What every MCP tool works with: the bundle registry, the result, artifact and document stores, the run lifecycle
 * and its job manager, the capability services and the workspace. It holds that state and nothing else.
 *
 * The tools themselves live one file per capability (`RunTools.kt`, `FitTools.kt`, `AnimationTools.kt` and so
 * on), each with its registration and its handlers, written as extension functions on this class so they read the
 * state it holds; what several capabilities share is in `McpToolSupport.kt`. A handler is a plain function
 * returning a `CallToolResult`, so it can be tested directly, without the MCP transport; [KslMcpServer] registers
 * the capabilities' tools on a server.
 *
 * Runs go through one long-lived [JobManager], whose replayable event journal lets a client poll progress from
 * any offset (`submit_run`, `get_run_events`, `get_run_result`): the MCP SDK's tool handlers have no channel for
 * pushed progress, so progress is read back from the journal.
 */
class KslMcpTools(
    internal val registry: BundleRegistry,
    internal val resultStore: ResultStore = ResultStore(),
    internal val artifactStore: ArtifactStore = ArtifactStore(),
    internal val documentStore: ksl.service.store.DocumentStore = ksl.service.store.DocumentStore(),
    internal val json: Json = Json {
        prettyPrint = true
        encodeDefaults = true
        allowSpecialFloatingPointValues = true // ControlData bounds can be ±∞
    },
    // The shared per-user settings store (~/.ksl/settings.toml). Resolves the
    // active workspace the same way every other KSL app does, so MCP file
    // output lands beside theirs. Injectable so tests stay off the real ~/.ksl.
    internal val settingsStore: ksl.app.settings.UserSettingsStore = ksl.app.settings.UserSettingsStore(),
    maxConcurrentJobs: Int = Runtime.getRuntime().availableProcessors(),
    runDeadline: kotlin.time.Duration? = null,
    // The workspace the server works in, when it is a server: the stores and the bundle watcher follow the same
    // one, and set_workspace moves it. Without one (in-process use) the settings store's active workspace is used.
    internal val workspace: ksl.service.config.ServerWorkspace? = null,
) : AutoCloseable {

    /** The workspace now: the server's, else the user's active one. */
    internal fun workspaceNow(): java.nio.file.Path = workspace?.current() ?: settingsStore.activeWorkspace()

    /** Hard cap on a single variate-generation request; guards against runaway samples. */
    internal val MAX_VARIATES = 10_000

    /** Above this sample size the full sample is written to a CSV and the inline `values`
     *  carry only a leading preview, so a large request never returns a giant array. */
    internal val INLINE_THRESHOLD = 1_000

    /**
     * Resolves `<activeWorkspace>/KSLServer/<sub>/`, creating it on demand. Every file-writing tool routes
     * through this so the server's artifacts (reports, data) land in the SAME app folder as its bundles and run
     * outputs (`ServerConfig.SERVER_APP_FOLDER`) — not a separate one. `~/.ksl/` stays settings-only.
     */
    internal fun workspaceAppDir(sub: String): java.nio.file.Path {
        val appDir = ksl.app.session.AppWorkspacePaths.appWorkspaceDir(workspaceNow(), ServerConfig.SERVER_APP_FOLDER)
        val dir = appDir.resolve(sub)
        java.nio.file.Files.createDirectories(dir)
        return dir
    }

    // Scope for the JobManager's bookkeeping coroutines (collector / awaiter /
    // TTL). The RunService owns its own KSLAppSession scope (the simulation
    // dispatcher), kept separate so runs execute off this scope.
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val runService = RunService.fromRegistry(registry, runDeadline = runDeadline)
    internal val runJobs = RunApplicationService.jobManager(scope, maxConcurrentJobs)
    internal val reportArtifacts = ksl.service.capability.report.ReportArtifactService()
    // The one run lifecycle: every run, optimization and experiment tool, blocking or not, goes through it.
    internal val runApp = RunApplicationService(registry, runService, runJobs, resultStore, artifactStore, reportArtifacts, json)
    internal val modaService = ksl.service.capability.moda.ModaService()
    // Every read of a stored result or of a result's database, shared with the REST server.
    internal val results = ksl.service.capability.results.ResultReadService(resultStore, artifactStore, json = json)
    internal val bundleAuthoring = ksl.service.capability.authoring.BundleAuthoringService()

    // Session-scoped raw fit observations (resultId -> data), bounded LRU. The fit
    // result keeps only summary stats, so get_fit_report needs the data to render
    // the diagnostic plots; it survives the session and degrades to a re-supplied
    // `data` argument otherwise.
    internal val recentFitData: MutableMap<String, DoubleArray> =
        java.util.Collections.synchronizedMap(
            object : LinkedHashMap<String, DoubleArray>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: Map.Entry<String, DoubleArray>): Boolean = size > 16
            },
        )

    /**
     * The live bundle catalog (id + model ids), reflecting any bundles loaded at
     * runtime. Used by the guided-workflow prompts to show the agent
     * a concrete menu of what is currently available.
     */
    internal fun availableBundles(): List<ksl.service.capability.run.BundleInfo> =
        registry.listBundles()

    /** A model's working layouts, in the workspace folder the animation app opens them from, and their versions. */
    internal val layoutBench = ksl.service.capability.layout.LayoutWorkbench({ workspaceNow() }, documentStore)

    /** One lock per run, so calls drawing frames of the same run take turns with its frames folder. */
    internal val frameLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    companion object {
        /** The code of a key that is not a field of the document where it is written. */
        internal const val UNKNOWN_KEY = "unknownKey"

        /**
         * The most characters of structured result a run tool returns inline. Above it the reply is the result's
         * outline with links: a client and its connection cope with a few hundred kilobytes, not tens of
         * megabytes, and an agent cannot use statistics that do not fit its context anyway.
         */
        const val MAX_INLINE_RESULT_CHARS: Int = 256 * 1024

        /** The most events `get_run_events` returns in one call, and the longest detail it gives one. */
        const val MAX_EVENTS_PER_CALL: Int = 500
        const val MAX_EVENT_DETAIL_CHARS: Int = 2000

        /** Frames rendered when no times are given, the most one call renders, and how many come back inline. */
        const val DEFAULT_FRAMES: Int = 6
        const val MAX_FRAMES: Int = 24
        const val MAX_INLINE_FRAMES: Int = 3

        /** The artifact folder a run's frames are saved in. */
        const val FRAMES_FOLDER: String = "frames"

        /** The most layout findings one reply lists; the count says how many there are in all. */
        const val MAX_FINDINGS: Int = 60

        /** The lists of statistics an outline replaces by their sizes. */
        internal val OUTLINED_LISTS = setOf("responses", "iterations")
    }

    internal val documentKinds = setOf("run", "experiment", "optimization", "fit", "layout")

    override fun close() {
        modaService.close()
        runApp.close()
        runService.close()
        scope.cancel()
    }
}
