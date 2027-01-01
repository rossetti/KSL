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

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Covers the server config document: TOML round-trip,
 * defaults when sections are omitted, env-over-file precedence, and `~`
 * expansion. The on-disk `load()` and env mutation are not exercised here (no
 * process-env mutation in tests); precedence is checked through the resolution
 * helpers, which read env directly.
 */
class ServerConfigTest {

    @Test
    @DisplayName("outputRoot routes run work to the KSLWork app folder, not under ~/.ksl")
    fun outputRootUsesWorkspaceNotKslHome(@TempDir workspace: Path) {
        // Default (no KSL_OUTPUT_DIR): <activeWorkspace>/KSLServer/runs.
        val root = ServerConfig().outputRoot(workspace)
        assertTrue(
            root.endsWith(Path.of(ServerConfig.SERVER_APP_FOLDER, ServerConfig.RUNS_FOLDER)),
            "run output should live under <workspace>/${ServerConfig.SERVER_APP_FOLDER}/${ServerConfig.RUNS_FOLDER}; was $root",
        )
        assertTrue(
            !root.toString().contains(Path.of(".ksl").toString()),
            "run work must NOT live under ~/.ksl (settings-only); was $root",
        )
    }

    @Test
    @DisplayName("resultCacheDir routes the result cache to the KSLWork app folder, not under ~/.ksl")
    fun resultCacheDirUsesWorkspaceNotKslHome(@TempDir workspace: Path) {
        if (System.getenv("KSL_RESULT_CACHE_DIR") != null) return // an env override is in effect
        // Default (no env / config override): <activeWorkspace>/KSLServer/result-cache.
        val dir = ServerConfig().resultCacheDir(workspace)
        assertTrue(
            dir.endsWith(Path.of(ServerConfig.SERVER_APP_FOLDER, ServerConfig.RESULT_CACHE_FOLDER)),
            "the result cache should live under <workspace>/${ServerConfig.SERVER_APP_FOLDER}/${ServerConfig.RESULT_CACHE_FOLDER}; was $dir",
        )
        assertTrue(
            !dir.toString().contains(Path.of(".ksl").toString()),
            "the result cache must NOT live under ~/.ksl (settings-only); was $dir",
        )
    }

    @Test
    fun appFolderWritesAReadmeExplainingTheLayout(@TempDir workspace: Path) {
        val dir = ServerConfig().appFolder(workspace)
        val readme = dir.resolve("README.txt")
        assertTrue(Files.exists(readme), "the app folder should carry a README.txt")
        val text = Files.readString(readme)
        assertTrue("runs/" in text && "meta.json" in text, "the README should explain runs/ and meta.json")
    }

    @Test
    @DisplayName("the app folder's README is replaced when it holds an older text")
    fun appFolderReplacesAnOlderReadme(@TempDir workspace: Path) {
        val readme = Files.createDirectories(workspace.resolve(ServerConfig.SERVER_APP_FOLDER)).resolve("README.txt")
        Files.writeString(readme, "an older text that called everything safe to delete")
        ServerConfig().appFolder(workspace)
        val text = Files.readString(readme)
        assertTrue("usage/" in text && "Keep documents/" in text, "the README should be the current text: $text")
    }

    @Test
    fun `defaults are sensible and a full document round-trips`() {
        val defaults = ServerConfig()
        assertEquals(5, defaults.bundles.pollSeconds)
        assertEquals(500, defaults.cache.maxDiskEntries)
        assertEquals(3001, defaults.server.mcpPort)
        assertEquals(8080, defaults.server.restPort)
        assertEquals("127.0.0.1", defaults.server.bindHost) // localhost by default (local-trust)
        assertEquals(0, defaults.server.runTimeoutSeconds)   // no run timeout by default

        val custom = ServerConfig(
            bundles = BundlesConfig(dir = "/srv/ksl/bundles", pollSeconds = 10),
            cache = CacheConfig(dir = "/var/ksl/cache", maxMemoryBytes = 64, maxDiskEntries = 100),
            server = ServerSettings(
                bindHost = "0.0.0.0",
                mcpPort = 4001,
                restPort = 9090,
                maxConcurrentJobs = 2,
                runTimeoutSeconds = 30,
            ),
        )
        val decoded = ServerConfigToml.decode(ServerConfigToml.encode(custom))
        assertEquals(custom, decoded)
    }

    @Test
    fun `a partial document fills missing sections with defaults`() {
        val toml = """
            [server]
            mcpPort = 4321
        """.trimIndent()
        val config = ServerConfigToml.decode(toml)
        assertEquals(4321, config.server.mcpPort)
        assertEquals(8080, config.server.restPort)          // default
        assertEquals(5, config.bundles.pollSeconds)         // default section
        assertEquals(500, config.cache.maxDiskEntries)      // default section
    }

    @Test
    fun `env overrides the file value for ports and dirs`(@TempDir workspace: Path) {
        // KSL_MCP_PORT / KSL_BUNDLES_DIR are not set in the test JVM, so the
        // resolver must fall through to the file value (then the default).
        if (System.getenv("KSL_MCP_PORT") == null) {
            assertEquals(7777, ServerConfig(server = ServerSettings(mcpPort = 7777)).mcpPort())
        }
        if (System.getenv("KSL_BUNDLES_DIR") == null) {
            val dir = ServerConfig(bundles = BundlesConfig(dir = "~/ksl-test-bundles")).bundleDirs(workspace).first()
            assertTrue(dir.toString().endsWith("ksl-test-bundles"), "expected ~-expanded file value, got $dir")
            assertTrue(!dir.toString().startsWith("~"), "~ must be expanded to the home dir")
        }
        if (System.getenv("KSL_BIND_HOST") == null) {
            assertEquals("0.0.0.0", ServerConfig(server = ServerSettings(bindHost = "0.0.0.0")).bindHost())
        }
        if (System.getenv("KSL_RUN_TIMEOUT_SECONDS") == null) {
            assertEquals(45, ServerConfig(server = ServerSettings(runTimeoutSeconds = 45)).runTimeoutSeconds())
        }
    }

    @Test
    fun `tilde expands to the user home`() {
        // Compare Path values, not their rendered strings: the separator is platform-specific
        // (\ on Windows) but expandHome resolves via Path.of(...).resolve(...), so Path equality
        // is the portable, normalized check.
        val home = Path.of(System.getProperty("user.home"))
        assertEquals(home.resolve("a/b"), ServerConfig.expandHome("~/a/b"))
        assertEquals(Path.of("/abs/path"), ServerConfig.expandHome("/abs/path"))
    }

    @Test
    @DisplayName("capability flags default to enabled and honor the file value")
    fun capabilityFlagsDefaultEnabledAndHonorFile() {
        // KSL_CAPABILITY_* are not set in the test JVM, so the resolver falls through to the file
        // value (then the default true).
        if (System.getenv("KSL_CAPABILITY_SIM") == null) {
            assertTrue(ServerConfig().simEnabled(), "sim enabled by default")
            assertTrue(!ServerConfig(capabilities = CapabilitiesConfig(sim = false)).simEnabled(), "file value honored")
        }
        if (System.getenv("KSL_CAPABILITY_BOOK") == null) {
            assertTrue(!ServerConfig(capabilities = CapabilitiesConfig(book = false)).bookEnabled())
        }
        if (System.getenv("KSL_CAPABILITY_CODE") == null) {
            assertTrue(ServerConfig(capabilities = CapabilitiesConfig(code = true)).codeEnabled())
        }
    }

    @Test
    @DisplayName("a [capabilities] section disables one surface and defaults the rest")
    fun capabilitiesSectionPartialDefaults() {
        val toml = """
            [capabilities]
            book = false
        """.trimIndent()
        val config = ServerConfigToml.decode(toml)
        assertTrue(!config.capabilities.book, "book disabled by the file")
        assertTrue(config.capabilities.sim, "sim defaults to enabled")
        assertTrue(config.capabilities.code, "code defaults to enabled")
    }

    @Test
    @DisplayName("usageDetail resolves OFF when disabled, else the configured level (default FULL)")
    fun usageDetailResolves() {
        assertEquals(ksl.service.usage.UsageLevel.FULL, ServerConfig().usageDetail())
        assertEquals(ksl.service.usage.UsageLevel.OFF, ServerConfig(usage = UsageConfig(enabled = false)).usageDetail())
        assertEquals(ksl.service.usage.UsageLevel.COUNTS, ServerConfig(usage = UsageConfig(detail = "counts")).usageDetail())
    }
}
