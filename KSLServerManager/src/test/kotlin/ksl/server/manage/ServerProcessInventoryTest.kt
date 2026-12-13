package ksl.server.manage

import ksl.server.manage.ServerProcessInventory.Health
import ksl.server.manage.ServerProcessInventory.Kind
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ServerProcessInventoryTest {

    @Test
    @DisplayName("classify maps KSL command lines to kinds, most-specific first")
    fun classifyMapsCommandLines() {
        assertEquals(Kind.SUITE, ServerProcessInventory.classify("java -jar /opt/ksl/ksl-suite-mcp.jar"))
        assertEquals(Kind.BRIDGE, ServerProcessInventory.classify("java -jar ksl-bridge.jar --url http://127.0.0.1:3001/"))
        assertEquals(Kind.CODE, ServerProcessInventory.classify("java -jar ksl-code-mcp.jar"))
        assertEquals(Kind.BOOK, ServerProcessInventory.classify("java -jar ksl-book-mcp.jar"))
        assertEquals(Kind.MODEL, ServerProcessInventory.classify("java -cp x ksl.server.mcp.LauncherKt --stdio"))
        assertNull(ServerProcessInventory.classify("java -jar unrelated-app.jar"))
    }

    @Test
    @DisplayName("health of a dead port is DOWN")
    fun healthOfDeadPortIsDown() {
        assertEquals(Health.DOWN, ServerProcessInventory.health("http://127.0.0.1:59997/health"))
    }

    @Test
    @DisplayName("findKslProcesses enumerates live processes without throwing")
    fun findKslProcessesSmoke() {
        ServerProcessInventory.findKslProcesses() // must not throw; content is environment-dependent
    }
}

/** A started suite's console output is kept where a failure can be read, and never stops the suite starting. */
@org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
class SuiteConsoleTest {

    private fun launcher(dir: java.nio.file.Path, line: String): java.nio.file.Path {
        val script = dir.resolve("ksl-suite")
        java.nio.file.Files.writeString(script, "#!/bin/sh\necho \"$line\"\n")
        script.toFile().setExecutable(true)
        return script
    }

    @Test
    @DisplayName("The previous run's console survives the next start")
    fun thePreviousConsoleIsKept() {
        val dir = java.nio.file.Files.createTempDirectory("suite-console")
        val logs = java.nio.file.Files.createDirectories(dir.resolve("logs"))
        ServerProcessInventory.startSuiteLauncher(launcher(dir, "first run"), logDir = logs).waitFor()
        ServerProcessInventory.startSuiteLauncher(launcher(dir, "second run"), logDir = logs).waitFor()
        val console = logs.resolve(ksl.service.config.ServerConfig.SUITE_CONSOLE_FILE)
        kotlin.test.assertTrue(java.nio.file.Files.readString(console).contains("second run"))
        kotlin.test.assertTrue(java.nio.file.Files.readString(console.resolveSibling("${console.fileName}.1")).contains("first run"))
    }

    @Test
    @DisplayName("A console file that cannot be opened does not stop the suite starting")
    fun anUnwritableConsoleStillStarts() {
        val dir = java.nio.file.Files.createTempDirectory("suite-console-bad")
        val notADir = java.nio.file.Files.writeString(dir.resolve("logs"), "a file where the folder should be")
        val process = ServerProcessInventory.startSuiteLauncher(launcher(dir, "started"), logDir = notADir)
        assertEquals(0, process.waitFor())
    }
}
