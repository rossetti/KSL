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

package ksl.server.manage

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import ksl.service.config.ServerConfig
import ksl.service.config.WorkspaceService
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.stream.Collectors

/**
 * The pure-JDK process side of server management: discover, health-check, start, stop, and clean up
 * the KSL MCP suite and its related JVMs. `ProcessHandle` + `java.net.http` only — no Swing, no engine
 * — so it is unit-testable and shared by the launcher and any front-end. Re-homed from the Swing
 * seed's `SuiteProcessManager` into the GUI-agnostic management layer.
 */
object ServerProcessInventory {

    /** What a discovered KSL JVM is, inferred from its command line. */
    enum class Kind { SUITE, BRIDGE, MODEL, CODE, BOOK }

    data class KslProcess(
        val pid: Long,
        val kind: Kind,
        val command: String,
        val parentPid: Long?,
    ) {
        /** Orphaned == reparented to init (pid 1): its launching client is gone (a leaked process). */
        val isOrphan: Boolean get() = parentPid == 1L
    }

    enum class Health { UP, DOWN }

    const val DEFAULT_HEALTH_URL: String = "http://127.0.0.1:3001/health"

    // Order matters: match the more specific suffixes before the bare "ksl-mcp" (a substring of the
    // suite/code/book names). The classpath-launched thin model server shows its main class instead.
    private val markers: List<Pair<String, Kind>> = listOf(
        "ksl-suite-mcp" to Kind.SUITE,
        "ksl-bridge" to Kind.BRIDGE,
        "ksl-code-mcp" to Kind.CODE,
        "ksl-book-mcp" to Kind.BOOK,
        "server.mcp.LauncherKt" to Kind.MODEL,
        "ksl-mcp" to Kind.MODEL,
    )

    /** Classify a command line by its most specific KSL marker, or null if it is not a KSL JVM. */
    fun classify(command: String): Kind? = markers.firstOrNull { command.contains(it.first) }?.second

    /** All live JVMs that look like a KSL MCP suite / bridge / server, classified by kind. */
    fun findKslProcesses(): List<KslProcess> {
        val handles = ProcessHandle.allProcesses().collect(Collectors.toList())
        return handles.mapNotNull { ph ->
            val cmd = ph.info().commandLine().orElse("")
            if (cmd.isBlank()) return@mapNotNull null
            val kind = classify(cmd) ?: return@mapNotNull null
            KslProcess(ph.pid(), kind, cmd, ph.parent().map { it.pid() }.orElse(null))
        }
    }

    /** Orphaned (client-less) KSL JVMs — the leaked processes the stdio-exit fix prevents going forward. */
    fun findOrphans(): List<KslProcess> = findKslProcesses().filter { it.isOrphan }

    /** HTTP health of a running suite (GET /health). DOWN on any connection or timeout error. */
    fun health(url: String = DEFAULT_HEALTH_URL, timeout: Duration = Duration.ofSeconds(2)): Health =
        try {
            val client = HttpClient.newBuilder().connectTimeout(timeout).build()
            val req = HttpRequest.newBuilder(URI.create(url)).timeout(timeout).GET().build()
            val resp = client.send(req, HttpResponse.BodyHandlers.ofString())
            if (resp.statusCode() in 200..299 && resp.body().contains("\"status\"")) Health.UP else Health.DOWN
        } catch (e: Exception) {
            Health.DOWN
        }

    fun isSuiteRunning(url: String = DEFAULT_HEALTH_URL): Boolean = health(url) == Health.UP

    /**
     * Graceful-then-forceful termination: `destroy()` (SIGTERM) every pid, wait up to [graceMillis],
     * then `destroyForcibly()` any survivors. Returns the pids that are no longer alive afterward.
     */
    fun terminate(pids: List<Long>, graceMillis: Long = 3000): List<Long> {
        val handles = pids.mapNotNull { ProcessHandle.of(it).orElse(null) }
        handles.forEach { it.destroy() }
        val deadline = System.nanoTime() + graceMillis * 1_000_000
        while (System.nanoTime() < deadline && handles.any { it.isAlive }) Thread.sleep(100)
        handles.filter { it.isAlive }.forEach { it.destroyForcibly() }
        return pids.filter { ProcessHandle.of(it).map { h -> !h.isAlive }.orElse(true) }
    }

    /** The server's log folder, or null when the workspace cannot be resolved. */
    fun defaultLogDir(): Path? = runCatching { WorkspaceService(ServerConfig.load()).logDir() }.getOrNull()

    /**
     * Starts [pb] with its console output in [logDir], so that what the JVM itself reports (running out of
     * memory, a crash) is kept. The previous run's output is kept beside it, as `.1`, because a suite that
     * failed is usually restarted before anyone reads why. The suite is told its console is a file, so it
     * writes only warnings there. When there is no folder, or the file cannot be opened (a workspace on a
     * disconnected drive), the suite still starts, with its output discarded.
     */
    private fun startWithConsole(pb: ProcessBuilder, logDir: Path?): Process {
        pb.redirectErrorStream(true)
        val file = logDir?.resolve(ServerConfig.SUITE_CONSOLE_FILE)
        if (file != null) {
            runCatching {
                if (Files.exists(file)) {
                    Files.move(file, file.resolveSibling("${file.fileName}.1"), StandardCopyOption.REPLACE_EXISTING)
                }
            }
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(file.toFile()))
            pb.environment()[ServerConfig.SUITE_QUIET_CONSOLE_ENV] = "true"
            try {
                return pb.start()
            } catch (e: IOException) {
                pb.environment().remove(ServerConfig.SUITE_QUIET_CONSOLE_ENV)
            }
        }
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        return pb.start()
    }

    /** Start the aggregator jar as a detached background process, its console output in [logDir]. */
    fun startSuite(suiteJar: Path, port: Int? = null, kslWork: Path? = null, logDir: Path? = defaultLogDir()): Process {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        // Exit on running out of memory: a server that cannot serve should stop and show as stopped, not keep
        // a process whose listener has died. (The launcher script carries the same flag.)
        val pb = ProcessBuilder(
            java, "-XX:+ExitOnOutOfMemoryError", "-Dlogback.configurationFile=logback-ksl-suite-mcp.xml",
            // kotlin-logging 8 prints a startup message on standard output, into the console log, unless this is false.
            "-Dkotlin-logging.logStartupMessage=false",
            "-jar", suiteJar.toString(),
        )
        port?.let { pb.environment()["KSL_MCP_PORT"] = it.toString() }
        kslWork?.let { pb.environment()["KSLWORK"] = it.toString() }
        return startWithConsole(pb, logDir)
    }

    /**
     * Start the suite via its installed launcher SCRIPT (the distribution suite jar is thin — no
     * Main-Class, no deps — so `java -jar` cannot start it; the launcher assembles the shared-lib
     * classpath and the -Dksl.builtinBundles flag). Detached, its console output in the log folder. This is
     * how the tray agent and the local launcher start the packaged suite; [startSuite] stays for a fat/test jar.
     */
    fun startSuiteLauncher(launcher: Path, port: Int? = null, logDir: Path? = defaultLogDir()): Process {
        val pb = ProcessBuilder(launcher.toString())
        pb.directory(launcher.toAbsolutePath().parent?.toFile())
        port?.let { pb.environment()["KSL_MCP_PORT"] = it.toString() }
        return startWithConsole(pb, logDir)
    }
}
