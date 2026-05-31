package dev.claudevm.core.workflow

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Persists workflow progress as a single JSON document at `<stateDir>/state.json`.
 *
 * The on-disk shape is a `Map<workflowId, WorkflowProgress>` so that the golden-image
 * workflow and every concurrent worker/task workflow share ONE file, keyed by their
 * stable workflow id (e.g. "golden-image", "worker-0", "task-worker-0"). This is what
 * lets [DefaultWorkflowRunner] resume any interrupted workflow after a crash.
 *
 * ## Concurrency
 * Multiple worker workflows run in parallel (the GUI launches one per worker), so every
 * read-modify-write of `state.json` MUST be serialized. A single [Mutex] guards ALL file
 * IO in this store; [upsert] does read+merge+write entirely inside the lock so two
 * workers persisting different ids at the same time can never clobber each other's entry.
 *
 * ## Secrets
 * Only [WorkflowProgress] is persisted (step ids, descriptions, status, attempt counts,
 * error messages). The per-step `values` scratchpad ([StepContext.values]) is NEVER
 * written here — partly because [WorkflowProgress] has no field for it, and partly to
 * honor the hard rule that NO secrets (tokens, guest admin password) ever hit disk. The
 * runner keeps `values` in memory for one run only. Step error [message]s are persisted,
 * so steps must keep secrets out of exception messages.
 */
internal class WorkflowStateStore(private val stateDir: Path) {

    private val stateFile: Path = stateDir.resolve("state.json")

    /** Guards every read/write of [stateFile] across coroutines. */
    private val mutex = Mutex()

    private val json = Json {
        prettyPrint = true
        // Tolerate fields written by a newer build so an upgrade does not wipe state.
        ignoreUnknownKeys = true
    }

    /** Read the full map, or empty if the file is missing/blank. */
    suspend fun loadAll(): Map<String, WorkflowProgress> =
        mutex.withLock { withContext(Dispatchers.IO) { readUnlocked() } }

    /** Read progress for a single [workflowId], or null if absent. */
    suspend fun load(workflowId: String): WorkflowProgress? =
        mutex.withLock { withContext(Dispatchers.IO) { readUnlocked()[workflowId] } }

    /**
     * Insert or replace the entry for [progress] (keyed by [WorkflowProgress.workflowId])
     * and flush the whole map back to disk.
     *
     * The read+merge+write happens inside the lock so a concurrent worker writing a
     * DIFFERENT workflow id cannot lose its entry to a stale snapshot. This is the single
     * primitive the runner calls after EVERY step transition, giving crash-resumable,
     * per-transition durability. Blocking nio IO is dispatched to [Dispatchers.IO] so
     * collecting the event flow never stalls a UI/default-dispatcher thread.
     */
    suspend fun upsert(progress: WorkflowProgress): Unit = mutex.withLock {
        withContext(Dispatchers.IO) {
            val merged = readUnlocked().toMutableMap()
            merged[progress.workflowId] = progress
            writeUnlocked(merged)
        }
    }

    // --- internals; callers already hold [mutex] and run on Dispatchers.IO ----------

    private fun readUnlocked(): Map<String, WorkflowProgress> {
        if (!Files.exists(stateFile)) return emptyMap()
        val text = Files.readString(stateFile)
        if (text.isBlank()) return emptyMap()
        return json.decodeFromString(text)
    }

    private fun writeUnlocked(state: Map<String, WorkflowProgress>) {
        // Create the run dir lazily so a first-ever run works without prior setup.
        Files.createDirectories(stateDir)
        val text = json.encodeToString(state)
        // Write to a temp file then move into place atomically: a crash mid-write can
        // never leave a half-written, unparseable state.json (which would break resume).
        val tmp = Files.createTempFile(stateDir, "state", ".json.tmp")
        try {
            Files.writeString(tmp, text)
            try {
                Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                // Some filesystems (e.g. certain network mounts) lack atomic move; fall back.
                Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            // Best-effort cleanup if the move failed and left the temp behind.
            Files.deleteIfExists(tmp)
        }
    }
}
