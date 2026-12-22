package ksl.utilities.io.dbutil

import java.io.Closeable
import java.nio.file.Path
import java.sql.DriverManager
import java.util.concurrent.TimeUnit

/**
 * Holds an H2 file open in another JVM, as another program would, until closed. The child prints a line once the
 * file is open, and exits when its input closes.
 */
class H2LockHolder private constructor(private val process: Process) : Closeable {

    override fun close() {
        process.outputStream.close()
        if (!process.waitFor(20, TimeUnit.SECONDS)) process.destroyForcibly()
    }

    companion object {

        /**
         * Starts a JVM that opens the H2 database at [base] (the path without its `.mv.db` suffix), creating it when
         * [create] is true, and keeps it open.
         */
        fun hold(base: Path, create: Boolean = false): H2LockHolder {
            val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
            val process = ProcessBuilder(
                java, "-cp", System.getProperty("java.class.path"),
                H2LockHolder::class.java.name, base.toAbsolutePath().toString(), create.toString()
            ).redirectErrorStream(true).start()
            val line = process.inputStream.bufferedReader().readLine()
            check(line == "open") { "The holding JVM did not open $base: $line" }
            return H2LockHolder(process)
        }

        @JvmStatic
        fun main(args: Array<String>) {
            val ifExists = if (args[1].toBoolean()) "" else ";IFEXISTS=TRUE"
            DriverManager.getConnection("jdbc:h2:${args[0]}$ifExists", "sa", "").use { con ->
                con.createStatement().use { it.execute("create table if not exists held (x integer)") }
                println("open")
                System.out.flush()
                // wait until the parent closes our input
                while (System.`in`.read() != -1) {
                    // keep reading
                }
            }
        }
    }
}
