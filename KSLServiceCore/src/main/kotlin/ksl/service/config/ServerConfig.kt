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

package ksl.service.config

import kotlinx.serialization.Serializable
import ksl.app.settings.UserSettingsStore
import ksl.app.settings.WorkspaceLayout
import ksl.service.store.ResultStore
import net.peanuuutz.tomlkt.TomlComment
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The server's own configuration as a document — consistent with the
 * document-centric design (Phase 8 plan §6): the server is configured by the
 * same kind of `@Serializable` + TOML artifact its workloads are. One
 * `~/.ksl/config.toml` centralizes the knobs that were otherwise scattered
 * across env vars and hard-coded defaults (the watched bundle dir and poll
 * interval, the result-cache location and retention caps, the listen ports, and
 * the job-concurrency limit).
 *
 * Precedence is **explicit env var > config file > built-in default**: the
 * resolution helpers ([bundlesDir], [resultCacheDir], [mcpPort], [restPort])
 * overlay the matching env var on top of the file value, so an operator can
 * still override a single setting without editing the file. An absent file
 * reproduces the pre-config behavior exactly (every field has a default).
 */
@Serializable
data class ServerConfig(
    val bundles: BundlesConfig = BundlesConfig(),
    val cache: CacheConfig = CacheConfig(),
    val server: ServerSettings = ServerSettings(),
    val capabilities: CapabilitiesConfig = CapabilitiesConfig(),
    val usage: UsageConfig = UsageConfig(),
) {
    /**
     * The bundle directories the server discovers, in priority order: the
     * server's own app folder (`KSLWork/KSLServer/bundles/`) first, then the
     * shared workspace folder (`KSLWork/bundles/`) — the same KSLWork layout the
     * desktop apps use, resolved through the user's active workspace. An explicit
     * `KSL_BUNDLES_DIR` env var or `bundles.dir` config value overrides both with a
     * single directory (the operator escape hatch). Directories are created if absent.
     */
    fun bundleDirs(): List<Path> = bundleDirs(UserSettingsStore().activeWorkspace())

    /** The bundle directories as [bundleDirs] gives them, for the given [workspace]. */
    fun bundleDirs(workspace: Path): List<Path> {
        System.getenv("KSL_BUNDLES_DIR")?.let { return listOf(ensureDir(expandHome(it))) }
        bundles.dir?.let { return listOf(ensureDir(expandHome(it))) }
        return listOfNotNull(
            WorkspaceLayout.bundlesDir(appFolder(workspace), createIfMissing = true),
            WorkspaceLayout.bundlesDir(workspace, createIfMissing = true),
            // The suite's shipped example bundles, present only when the server is running
            // from an install (the launcher passes -Dksl.builtinBundles). Without this a
            // freshly-installed server exposes no models at all. Last in the list = lowest
            // precedence, so a user's own copy of a shipped bundle id shadows it.
            WorkspaceLayout.builtinBundlesDir(),
        )
    }

    /**
     * The server's app folder under the active workspace (`<workspace>/KSLServer/`), created on demand with a
     * `README.txt` explaining the layout — so a user browsing the filesystem knows what `runs/`, `documents/`,
     * `bundles/`, and `result-cache/` are, and that they are server-managed (use the tools; safe to delete).
     */
    fun appFolder(): Path = appFolder(UserSettingsStore().activeWorkspace())

    /** The server's app folder under the given [workspace], as [appFolder] gives it. */
    fun appFolder(workspace: Path): Path {
        val dir = ensureDir(workspace.resolve(SERVER_APP_FOLDER))
        val readme = dir.resolve("README.txt")
        if (!Files.exists(readme)) runCatching { Files.writeString(readme, APP_FOLDER_README) }
        return dir
    }

    /** The primary bundle directory — the server's own app folder; first of [bundleDirs]. */
    fun bundlesDir(): Path = bundleDirs().first()

    private fun ensureDir(p: Path): Path {
        runCatching { Files.createDirectories(p) }
        return p
    }

    /**
     * The result-cache directory: `KSL_RESULT_CACHE_DIR` > `cache.dir` > `KSLWork/KSLServer/result-cache/`.
     * Kept beside the run artifacts in the KSLWork workspace (like the desktop apps) so `~/.ksl` stays
     * settings-only rather than growing a cache. Created if absent.
     */
    fun resultCacheDir(): Path = resultCacheDir(UserSettingsStore().activeWorkspace())

    /** The result-cache directory as [resultCacheDir] gives it, for the given [workspace]. */
    fun resultCacheDir(workspace: Path): Path =
        resolveDir("KSL_RESULT_CACHE_DIR", cache.dir, appFolder(workspace).resolve(RESULT_CACHE_FOLDER))

    /**
     * The root for run **work output** — each result's `output/` (captured Welch/
     * trace files and the KSL database) and rendered `artifacts/` — under the
     * server's KSLWork app folder (`KSLWork/KSLServer/runs/`), resolved through
     * the user's active workspace. This is the same KSLWork layout the desktop
     * apps write into; the `~/.ksl` tree stays settings-only (config), not caches or work output.
     * `KSL_OUTPUT_DIR` overrides it (the operator escape hatch). Created if absent.
     */
    fun outputRoot(): Path = outputRoot(UserSettingsStore().activeWorkspace())

    /** The run work-output root as [outputRoot] gives it, for the given [workspace]. */
    fun outputRoot(workspace: Path): Path {
        System.getenv("KSL_OUTPUT_DIR")?.let { return ensureDir(expandHome(it)) }
        return ensureDir(appFolder(workspace).resolve(RUNS_FOLDER))
    }

    /** The MCP listen port: `KSL_MCP_PORT` > `server.mcpPort`. */
    fun mcpPort(): Int = System.getenv("KSL_MCP_PORT")?.toIntOrNull() ?: server.mcpPort

    /** The REST listen port: `KSL_REST_PORT` > `server.restPort`. */
    fun restPort(): Int = System.getenv("KSL_REST_PORT")?.toIntOrNull() ?: server.restPort

    /** The HTTP bind interface: `KSL_BIND_HOST` > `server.bindHost` (default localhost). */
    fun bindHost(): String = System.getenv("KSL_BIND_HOST") ?: server.bindHost

    /** The job (whole-run) wall-clock deadline in seconds (0 = none): `KSL_RUN_TIMEOUT_SECONDS` > `server.runTimeoutSeconds`. */
    fun runTimeoutSeconds(): Int = System.getenv("KSL_RUN_TIMEOUT_SECONDS")?.toIntOrNull() ?: server.runTimeoutSeconds

    /** The job wall-clock deadline as a [Duration], or null when no limit is configured (0). */
    fun runDeadline(): Duration? = runTimeoutSeconds().takeIf { it > 0 }?.seconds

    /** The shared bearer token gating the HTTP servers (null when none configured): `KSL_AUTH_TOKEN` > `server.authToken`. */
    fun authToken(): String? = (System.getenv("KSL_AUTH_TOKEN") ?: server.authToken)?.takeIf { it.isNotBlank() }

    /** The bundle-directory poll interval. */
    fun pollInterval(): Duration = bundles.pollSeconds.seconds

    /** Whether the simulation tool surface is enabled: `KSL_CAPABILITY_SIM` > `capabilities.sim` > true. */
    fun simEnabled(): Boolean = capabilityEnabled("SIM", capabilities.sim)

    /** Whether the textbook-search surface is enabled: `KSL_CAPABILITY_BOOK` > `capabilities.book` > true. */
    fun bookEnabled(): Boolean = capabilityEnabled("BOOK", capabilities.book)

    /** Whether the source-code-search surface is enabled: `KSL_CAPABILITY_CODE` > `capabilities.code` > true. */
    fun codeEnabled(): Boolean = capabilityEnabled("CODE", capabilities.code)

    private fun capabilityEnabled(id: String, fileValue: Boolean): Boolean =
        System.getenv("KSL_CAPABILITY_$id")?.toBooleanStrictOrNull() ?: fileValue

    /** Whether the local usage study is recorded: `KSL_USAGE_ENABLED` > `usage.enabled` > true. */
    fun usageEnabled(): Boolean =
        System.getenv("KSL_USAGE_ENABLED")?.toBooleanStrictOrNull() ?: usage.enabled

    /** The directory holding the append-only usage log: `KSL_USAGE_DIR` > `usage.dir` > `<appFolder>/usage`. */
    fun usageDir(): Path = resolveDir("KSL_USAGE_DIR", usage.dir, appFolder().resolve(USAGE_FOLDER))

    /** The active study detail level: OFF when disabled, else `KSL_USAGE_DETAIL` > `usage.detail` > full. */
    fun usageDetail(): ksl.service.usage.UsageLevel =
        if (!usageEnabled()) {
            ksl.service.usage.UsageLevel.OFF
        } else {
            ksl.service.usage.UsageLevel.fromString(System.getenv("KSL_USAGE_DETAIL") ?: usage.detail)
        }

    /**
     * The directory holding the server's logs: `<appFolder>/logs`. The suite writes its own log there, and the
     * Server Manager sends the process's console output there, where the JVM reports a failure the log cannot
     * (running out of memory).
     */
    fun logDir(): Path = ensureDir(appFolder().resolve(LOG_FOLDER))

    private fun resolveDir(env: String, fileValue: String?, default: Path): Path {
        val chosen = System.getenv(env)?.let { expandHome(it) } ?: fileValue?.let { expandHome(it) } ?: default
        runCatching { Files.createDirectories(chosen) }
        return chosen
    }

    companion object {
        /** The server's own application folder under the KSLWork workspace
         *  (`KSLWork/KSLServer/`); its `bundles/` subfolder is searched before the
         *  shared `KSLWork/bundles/`. Shared by the MCP and REST transports. */
        const val SERVER_APP_FOLDER: String = "KSLServer"

        /** Subfolder of the server app folder holding per-result run output + artifacts
         *  (`KSLWork/KSLServer/runs/<resultId>/`). */
        const val RUNS_FOLDER: String = "runs"

        /** Subfolder of the server app folder holding its logs (`KSLWork/KSLServer/logs/`). */
        const val LOG_FOLDER: String = "logs"

        /** The suite's own log file, in [LOG_FOLDER]. */
        const val SUITE_LOG_FILE: String = "ksl-suite-mcp.log"

        /** The suite process's console output, in [LOG_FOLDER]: what the JVM itself writes. */
        const val SUITE_CONSOLE_FILE: String = "ksl-suite-mcp-console.log"

        /**
         * Set to `true` in a suite's environment when its console goes to [SUITE_CONSOLE_FILE]: the suite then
         * writes only warnings and errors to its console, since its log file already has everything.
         */
        const val SUITE_QUIET_CONSOLE_ENV: String = "KSL_SUITE_QUIET_CONSOLE"

        /** Subfolder of the server app folder holding the memoization result-cache
         *  (`KSLWork/KSLServer/result-cache/`) — kept in the workspace so `~/.ksl` stays settings-only. */
        const val RESULT_CACHE_FOLDER: String = "result-cache"

        /** Subfolder of the app folder holding the append-only usage-study log (`usage/usage.jsonl`). */
        const val USAGE_FOLDER: String = "usage"

        /** README written at the app-folder root so a user browsing the filesystem understands the layout. */
        private val APP_FOLDER_README: String = """
            KSL server working folder
            =========================
            Created and managed by the KSL server (the MCP and REST servers). You normally work with
            these through the server's tools, not by hand.

              bundles/       Model bundle JARs the server loads (also searched in KSLWork/bundles/).
              documents/     Configs and animation layouts you saved (save_document / export_layout).
              runs/          One folder per completed run, named by its result id (a content hash used
                             for caching). Each run folder contains:
                               meta.json   what the run was (model, experiment, kind, time)
                               artifacts/  downloadable outputs (traces .atf, rendered PNGs, exports)
                               output/     KSL runtime output (kslOutput.txt, the SQLite database, reports)
              result-cache/  The server's memoization cache (regenerable).

            Finding things: use the server's list_results / get_result / get_artifact tools — they map
            the cryptic result ids to what each run was. Every run folder also carries a meta.json.

            Housekeeping: everything here is regenerable and safe to delete to reclaim space (deleting a
            run just means it re-runs or re-caches next time). Server settings live separately in
            ~/.ksl/settings.toml.
        """.trimIndent()

        /** Loads the config from `KSL_CONFIG_FILE` (else `~/.ksl/config.toml`); defaults when absent or unreadable. */
        fun load(): ServerConfig {
            val path = System.getenv("KSL_CONFIG_FILE")?.let { expandHome(it) } ?: defaultConfigFile()
            if (!Files.isRegularFile(path)) return ServerConfig()
            return runCatching { ServerConfigToml.decode(Files.readString(path)) }.getOrDefault(ServerConfig())
        }

        /** `~/.ksl/config.toml` — the conventional config location. */
        fun defaultConfigFile(): Path = kslHome().resolve("config.toml")

        /**
         * The config file in effect: `KSL_CONFIG_FILE` when set, else [defaultConfigFile]. Writes that
         * persist a console change (capabilities, usage level) MUST target this — the same file [load]
         * reads — so persistence lands where the running server read from (and tests can redirect it).
         */
        fun activeConfigFile(): Path = System.getenv("KSL_CONFIG_FILE")?.let { expandHome(it) } ?: defaultConfigFile()

        /** `~/.ksl/bundles` — the default watched bundle directory. */
        fun defaultBundlesDir(): Path = kslHome().resolve("bundles")

        private fun kslHome(): Path = Path.of(System.getProperty("user.home")).resolve(".ksl")

        /** Expands a leading `~` to the user home; otherwise a literal path. */
        internal fun expandHome(p: String): Path =
            if (p == "~" || p.startsWith("~/")) {
                Path.of(System.getProperty("user.home")).resolve(p.removePrefix("~").trimStart('/'))
            } else {
                Path.of(p)
            }
    }
}

/** Bundle discovery and the dynamic-catalog watcher (Phase 8.6). */
@Serializable
data class BundlesConfig(
    @TomlComment("Watched bundle directory. Absent => ~/.ksl/bundles. KSL_BUNDLES_DIR overrides.")
    val dir: String? = null,
    @TomlComment("Seconds between directory scans for dropped/replaced/removed bundle JARs.")
    val pollSeconds: Long = 5,
)

/** The ResultStore's location and retention caps (Phase 8.4). */
@Serializable
data class CacheConfig(
    @TomlComment("Result-cache directory. Absent => KSLWork/KSLServer/result-cache. KSL_RESULT_CACHE_DIR overrides.")
    val dir: String? = null,
    @TomlComment("In-memory budget in bytes for retained result payloads (weight-based; default 64 MiB).")
    val maxMemoryBytes: Long = ResultStore.DEFAULT_MAX_MEMORY_BYTES,
    @TomlComment("Max results retained on disk; oldest are evicted past this. 0 = unbounded.")
    val maxDiskEntries: Int = 500,
    @TomlComment("On-disk byte budget for the result cache; oldest evicted past this. 0 = unbounded (default 128 MiB).")
    val maxDiskBytes: Long = ResultStore.DEFAULT_MAX_DISK_BYTES,
)

/** Transport and execution settings. */
@Serializable
data class ServerSettings(
    @TomlComment(
        "Network interface the HTTP servers (REST, MCP HTTP) bind to. Default\n" +
        "127.0.0.1 (localhost only) — the local-trust model. Use 0.0.0.0 to\n" +
        "accept connections from other machines; when you do, gate them with\n" +
        "[authToken] below and/or an SSH tunnel / firewall (the servers have no\n" +
        "TLS). KSL_BIND_HOST overrides."
    )
    val bindHost: String = "127.0.0.1",
    @TomlComment("MCP HTTP listen port. KSL_MCP_PORT overrides.")
    val mcpPort: Int = 3001,
    @TomlComment("REST listen port. KSL_REST_PORT overrides.")
    val restPort: Int = 8080,
    @TomlComment("Max concurrent runs/jobs before submissions are rejected at capacity.")
    val maxConcurrentJobs: Int = Runtime.getRuntime().availableProcessors(),
    @TomlComment(
        "Wall-clock deadline, in seconds, on a whole job (a run / experiment).\n" +
        "When a job outlives it the job is cancelled (a per-replication cap is the\n" +
        "enforcement backstop). 0 = no limit. KSL_RUN_TIMEOUT_SECONDS overrides."
    )
    val runTimeoutSeconds: Int = 0,
    @TomlComment(
        "Optional shared bearer token. When set (non-blank), the HTTP servers\n" +
        "(REST, MCP HTTP) require `Authorization: Bearer <token>` on every request\n" +
        "except the /health, /ready, /version probes; a missing/wrong token gets\n" +
        "401. Absent/blank = no auth (the local-trust default). Prefer the\n" +
        "KSL_AUTH_TOKEN env var over storing the secret in this file.\n" +
        "KSL_AUTH_TOKEN overrides."
    )
    val authToken: String? = null,
)

/**
 * Which MCP tool surfaces the aggregated suite serves. Disabling a surface skips constructing its
 * backend entirely — notably, disabling `sim` avoids loading the bundle registry and run services,
 * so a textbook-only deployment starts light. Each flag is overridable by `KSL_CAPABILITY_<ID>`
 * (SIM / BOOK / CODE). The single `ksl-suite` client entry is unchanged; the suite simply advertises
 * only the enabled surfaces' tools.
 */
@Serializable
data class CapabilitiesConfig(
    @TomlComment("Enable the simulation surface (run/experiment/optimize/fit). KSL_CAPABILITY_SIM overrides.")
    val sim: Boolean = true,
    @TomlComment("Enable the textbook search surface (search_textbook, ...). KSL_CAPABILITY_BOOK overrides.")
    val book: Boolean = true,
    @TomlComment("Enable the source-code search surface (search_code, ...). KSL_CAPABILITY_CODE overrides.")
    val code: Boolean = true,
)

/**
 * The local usage study: an append-only JSONL log of tool invocations (tool name, capability, timing,
 * ok/error, coarse client id — never arguments or results), for studying how students use the tools.
 * The console shows a bounded current-run view; this file is the durable all-time record. Nothing is
 * transmitted off the machine.
 */
@Serializable
data class UsageConfig(
    @TomlComment("Record the local usage study. KSL_USAGE_ENABLED overrides.")
    val enabled: Boolean = true,
    @TomlComment("Directory for the append-only usage log (usage.jsonl). Absent => <appFolder>/usage. KSL_USAGE_DIR overrides.")
    val dir: String? = null,
    @TomlComment("Detail level: off | counts (no free text) | full. KSL_USAGE_DETAIL overrides; enabled=false forces off.")
    val detail: String = "full",
    @TomlComment("Optional student label stamped into the exported usage filename (for attribution on hand-off).")
    val label: String? = null,
)
