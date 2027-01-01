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

package ksl.server.suite

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import ksl.book.search.BookSearch
import ksl.book.search.BookStore
import ksl.code.search.CodeSearch
import ksl.code.search.CodeStore
import ksl.server.mcp.KslMcpTools
import ksl.service.capability.run.BundleDirectoryWatcher
import ksl.service.capability.run.BundleRegistry
import ksl.service.config.ServerConfig
import ksl.service.config.ServerConfigToml
import ksl.service.config.WorkspaceService
import ksl.service.store.DocumentStore
import ksl.service.store.ArtifactStore
import ksl.service.store.ArtifactUrls
import ksl.service.store.ResultStore
import ksl.service.usage.UsageLevel
import ksl.service.usage.UsageStore
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/**
 * macOS: mark this process a UI accessory so it never registers a Dock tile or an app menu.
 *
 * This server renders report and plot images off-screen via AWT/Java2D. The first such render
 * initializes AWT, and an unmarked process then pops a "MainKt" Dock tile that lingers for the
 * life of the process — visible to every user who ever asks the assistant for a plot.
 *
 * Set in code, before anything touches AWT, so it holds on EVERY launch path: the generated
 * `ksl-suite` launcher, `java -jar ksl-suite-mcp.jar` (started by `ServerProcessInventory`), and
 * IDE/dev runs alike. `applicationDefaultJvmArgs` reaches only the first of those, which is why
 * the build's matching `-D` flag is a backstop rather than the fix.
 *
 * Deliberately NOT `java.awt.headless=true`: that would also remove the tile, but any render path
 * that is not fully headless-clean throws a `HeadlessException`. An accessory process keeps a full
 * display connection, so rendering keeps working — the same trade-off the tray agent and the
 * repo-wide test-JVM setting already make. Inert off macOS: no other toolkit reads the property.
 */
internal fun configureMacDesktop() {
    System.setProperty("apple.awt.UIElement", "true")
}

/**
 * HTTP entrypoint for the KSL MCP Suite — one long-running server exposing the enabled tool surfaces
 * (simulation, textbook, source-code) on a single MCP endpoint. `main(args)` either performs a
 * client-setup command (`--configure` / `--remove`, see `SetupCli`) or starts the server.
 *
 * The server is the composition root: it builds the heavy per-capability state ONCE, wraps each
 * enabled surface in an [McpToolCapability], and hands the list to the serving helper. Which surfaces
 * are enabled comes from `ServerConfig` (`[capabilities]`, or `KSL_CAPABILITY_{SIM,BOOK,CODE}`);
 * disabling `sim` skips the bundle registry and run services entirely, so a textbook-only deployment
 * starts light. The book/code stores load their JSON at first touch and their Lucene indexes build
 * lazily on the first search.
 */
fun main(args: Array<String>) {
    configureMacDesktop()
    if ("--version" in args) {
        println(SuiteBuildInfo.version)
        return
    }
    if (SetupCli.isSetupCommand(args)) {
        SetupCli.runAndReport(args)
        return
    }
    runServer()
}

private fun runServer() {
    val config = ServerConfig.load()
    // The workspace the server works in: the user's at startup, then wherever set_workspace moves it. The
    // bundle folders, run output, cached results and saved documents follow it; the log and the usage record
    // stay where the server started.
    val workspace = WorkspaceService(config)
    runCatching {
        ServerLogFile.attach(
            workspace.logDir(), ServerConfig.SUITE_LOG_FILE,
            quietConsole = System.getenv(ServerConfig.SUITE_QUIET_CONSOLE_ENV) == "true",
        )
    }
    // The store's level (from config) gates recording — including OFF for the opt-out — so recording can
    // be toggled live from the console without a restart.
    val usageDir = workspace.usageDir()
    val usage = UsageStore(usageDir, config.usageDetail())
    val capabilities = mutableListOf<McpToolCapability>()
    val cleanups = mutableListOf<() -> Unit>()
    // Only the simulation surface needs a readiness gate (its initial bundle scan); without it the
    // server is ready as soon as it is listening.
    val ready = AtomicBoolean(true)

    // Hoisted out of the sim block so the HTTP layer can serve artifacts from the same store the
    // tools write into. Stays null for a book/code-only deployment, which produces no artifacts —
    // and the serving route is then not mounted at all.
    var artifactStore: ArtifactStore? = null

    if (config.simEnabled()) {
        val registry = BundleRegistry.empty()
        ready.set(false) // not ready until the initial bundle scan completes
        val watcher = BundleDirectoryWatcher(registry, { workspace.bundleDirs() }, config.pollInterval())
        watcher.scanOnce()
        ready.set(true)
        val watcherScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        watcher.start(watcherScope)

        val resultStore = ResultStore(
            { workspace.resultCacheDir() },
            config.cache.maxMemoryBytes,
            config.cache.maxDiskEntries,
            config.cache.maxDiskBytes,
        )
        // The base URL is baked into the store so every artifact ref it lists carries an openable
        // link, whichever tool produced it — rather than each call site remembering to add one.
        val store = ArtifactStore(
            { workspace.outputRoot() },
            ArtifactUrls.baseUrl(config.bindHost(), config.mcpPort()),
        )
        artifactStore = store
        val kslTools = KslMcpTools(
            registry,
            resultStore,
            store,
            maxConcurrentJobs = config.server.maxConcurrentJobs,
            runDeadline = config.runDeadline(),
            documentStore = DocumentStore { workspace.documentsDir() },
            workspace = workspace,
        )
        capabilities += SimMcpCapability(kslTools, registry, usage.recorderFor("sim"))
        cleanups += {
            watcherScope.cancel()
            kslTools.close()
            registry.close()
        }
    }

    if (config.bookEnabled()) {
        val bookStore = BookStore.instance
        capabilities += BookMcpCapability(bookStore, BookSearch(bookStore), usage.recorderFor("book"))
    }

    if (config.codeEnabled()) {
        val codeStore = CodeStore.instance
        capabilities += CodeMcpCapability(codeStore, CodeSearch(codeStore), usage.recorderFor("code"))
    }

    require(capabilities.isNotEmpty()) {
        "No capabilities enabled — enable at least one of sim/book/code in [capabilities] or via KSL_CAPABILITY_*."
    }

    val adminOps = InProcessAdminOperations(SuiteBuildInfo.version, capabilities, usage)
    val usageControl = UsageControl(
        dir = usageDir.toString(),
        level = { usage.level },
        setLevel = { lvl -> usage.level = lvl; persistUsageLevel(lvl) },  // live + persisted (the opt-out)
        exportAll = usage::all,       // CSV / JSONL export = the durable all-time log, not the current-run view
        label = config.usage.label,   // optional student label stamped into the export filename
    )
    val server = KslSuiteMcpServer.create(
        capabilities = capabilities,
        adminOps = adminOps,
        host = config.bindHost(),
        port = config.mcpPort(),
        ready = ready::get,
        authToken = config.authToken(),
        usage = usageControl,
        artifactStore = artifactStore,
    )
    Runtime.getRuntime().addShutdownHook(Thread { cleanups.forEach { runCatching { it() } } })
    server.start(wait = true)
}

/** Persist the chosen usage level to the config file so the opt-out survives a restart. */
private fun persistUsageLevel(level: UsageLevel) {
    runCatching {
        val cfg = ServerConfig.load()
        val updated = cfg.copy(usage = cfg.usage.copy(enabled = level != UsageLevel.OFF, detail = level.name.lowercase()))
        val file = ServerConfig.activeConfigFile()   // the same file load() read — never clobber ~/.ksl when redirected
        Files.createDirectories(file.parent)
        Files.writeString(file, ServerConfigToml.encode(updated))
    }
}
