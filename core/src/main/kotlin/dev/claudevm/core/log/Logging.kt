package dev.claudevm.core.log

/**
 * Logging contracts shared across the whole tool.
 *
 * Logs are first-class because the GUI streams *per-worker* output in real time. Every long-running
 * operation (provisioning, PowerShell calls, `claude -p` runs) takes a [LogSink] so its output can be
 * fanned out to the UI without the producer knowing anything about Compose.
 */

enum class LogLevel { DEBUG, INFO, WARN, ERROR }

/** A single structured log record. [source] is usually a worker name or subsystem ("worker-1", "hyperv"). */
data class LogLine(
    val timestampEpochMs: Long,
    val level: LogLevel,
    val source: String,
    val message: String,
)

/** Sink that receives log lines. SAM/`fun interface` so a lambda or a Flow emitter can be a sink. */
fun interface LogSink {
    fun emit(line: LogLine)
}

// --- Convenience emitters (stamp the time for the caller) ---

fun LogSink.log(level: LogLevel, source: String, message: String) =
    emit(LogLine(System.currentTimeMillis(), level, source, message))

fun LogSink.debug(source: String, message: String) = log(LogLevel.DEBUG, source, message)
fun LogSink.info(source: String, message: String) = log(LogLevel.INFO, source, message)
fun LogSink.warn(source: String, message: String) = log(LogLevel.WARN, source, message)
fun LogSink.error(source: String, message: String) = log(LogLevel.ERROR, source, message)

/** Discards everything. Handy as a default when a caller does not care about logs. */
object NoopLogSink : LogSink {
    override fun emit(line: LogLine) {}
}

/** Forwards to several sinks (e.g. an in-memory tail + a file + the UI). */
class FanoutLogSink(private val sinks: List<LogSink>) : LogSink {
    override fun emit(line: LogLine) {
        sinks.forEach { it.emit(line) }
    }
}

/**
 * Thread-safe bounded ring buffer of recent log lines, with optional [downstream] fan-out.
 *
 * Producers run on coroutine/IO threads while the UI reads [snapshot] on the main thread, so the
 * buffer is guarded by a simple monitor. [capacity] keeps memory bounded for long fleet runs.
 */
class BufferingLogSink(
    private val capacity: Int = 2000,
    private val downstream: LogSink? = null,
) : LogSink {
    private val lock = Any()
    private val buffer = ArrayDeque<LogLine>(minOf(capacity, 256))

    override fun emit(line: LogLine) {
        synchronized(lock) {
            buffer.addLast(line)
            while (buffer.size > capacity) buffer.removeFirst()
        }
        downstream?.emit(line)
    }

    fun snapshot(): List<LogLine> = synchronized(lock) { buffer.toList() }

    fun clear() = synchronized(lock) { buffer.clear() }
}
