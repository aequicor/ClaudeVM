package dev.claudevm.core.process

import dev.claudevm.core.log.LogLevel
import dev.claudevm.core.log.LogSink
import dev.claudevm.core.log.debug
import dev.claudevm.core.log.error
import dev.claudevm.core.log.log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.nio.file.Path
import kotlin.time.Duration

/** Result of an external process invocation. */
data class ProcessResult(val exitCode: Int, val stdout: String, val stderr: String) {
    val ok: Boolean get() = exitCode == 0
}

class ProcessFailedException(val result: ProcessResult, message: String) : RuntimeException(message)

/**
 * Thin coroutine-friendly wrapper over [ProcessBuilder].
 *
 * The whole tool shells out a lot — Hyper-V cmdlets, `git`, `gh`, VirtualBox CLI, and (inside the
 * golden image) the provisioning scripts. This centralizes that so output is streamed line-by-line
 * to a [LogSink] (for the live GUI log panes) while also being captured for the return value.
 *
 * stdout/stderr are drained on separate coroutines to avoid the classic pipe-buffer deadlock where a
 * chatty child process blocks because no one is reading one of its streams.
 */
class ProcessRunner(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    suspend fun run(
        command: List<String>,
        workingDir: Path? = null,
        env: Map<String, String> = emptyMap(),
        log: LogSink? = null,
        source: String = "proc",
        timeout: Duration? = null,
    ): ProcessResult = withContext(ioDispatcher) {
        require(command.isNotEmpty()) { "command must not be empty" }
        log?.debug(source, "$ " + command.joinToString(" "))

        val pb = ProcessBuilder(command)
        workingDir?.let { pb.directory(it.toFile()) }
        pb.environment().putAll(env)

        val process = pb.start()
        val out = StringBuilder()
        val err = StringBuilder()

        // Drain both streams concurrently so neither pipe buffer can fill and stall the child.
        val outJob = launch { pump(process.inputStream.bufferedReader(), out, log, source, LogLevel.INFO) }
        val errJob = launch { pump(process.errorStream.bufferedReader(), err, log, source, LogLevel.WARN) }

        val exit: Int = if (timeout != null) {
            val finished = withTimeoutOrNull(timeout) { runInterruptible(ioDispatcher) { process.waitFor() } }
            if (finished == null) {
                process.destroyForcibly()
                log?.error(source, "process timed out after $timeout; killed")
                -1
            } else {
                finished
            }
        } else {
            runInterruptible(ioDispatcher) { process.waitFor() }
        }

        outJob.join()
        errJob.join()
        ProcessResult(exit, out.toString(), err.toString())
    }

    /** Like [run] but throws [ProcessFailedException] on a non-zero exit. */
    suspend fun runOrThrow(
        command: List<String>,
        workingDir: Path? = null,
        env: Map<String, String> = emptyMap(),
        log: LogSink? = null,
        source: String = "proc",
        timeout: Duration? = null,
    ): ProcessResult {
        val result = run(command, workingDir, env, log, source, timeout)
        if (!result.ok) {
            throw ProcessFailedException(result, "`${command.firstOrNull()}` exited ${result.exitCode}: ${result.stderr.trim().take(500)}")
        }
        return result
    }

    /**
     * Run a PowerShell script on the HOST. Hyper-V is driven entirely through PowerShell cmdlets, so
     * this is the workhorse on Windows. On a non-Windows dev host the executable is absent and this
     * fails fast — callers gate real use behind [dev.claudevm.core.backend.VmBackend.checkAvailable].
     *
     * `-NoProfile -NonInteractive` keep runs deterministic; `-ExecutionPolicy Bypass` lets us run the
     * generated scripts without changing the machine's policy.
     */
    suspend fun powershell(
        script: String,
        workingDir: Path? = null,
        env: Map<String, String> = emptyMap(),
        log: LogSink? = null,
        source: String = "powershell",
        timeout: Duration? = null,
    ): ProcessResult = run(
        command = listOf(
            "powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
            "-Command", script,
        ),
        workingDir = workingDir,
        env = env,
        log = log,
        source = source,
        timeout = timeout,
    )

    private fun pump(reader: BufferedReader, sink: StringBuilder, log: LogSink?, source: String, level: LogLevel) {
        try {
            reader.useLines { lines ->
                lines.forEach { line ->
                    sink.appendLine(line)
                    log?.log(level, source, line)
                }
            }
        } catch (_: Exception) {
            // Stream closed/interrupted (e.g. process killed on timeout) — nothing actionable here.
        }
    }
}
