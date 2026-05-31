package dev.claudevm.core.workflow

import dev.claudevm.core.log.LogSink
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/**
 * Idempotent, resumable, observable workflow engine.
 *
 * Operations (build golden image, create worker, provision, load project, run task) are modeled as an
 * ordered list of [Step]s rather than one monolith. Each step can cheaply probe whether it is already
 * done ([Step.isSatisfied]) so re-running a workflow "fills in" only what's missing — the basis for
 * resume-after-failure and for not clobbering manual steps a human already completed.
 *
 * The [WorkflowRunner] persists [WorkflowProgress] to `.claude-vm/state.json` and streams
 * [WorkflowEvent]s the GUI renders as a per-operation stage tracker.
 */

@Serializable
enum class StepStatus { PENDING, RUNNING, SKIPPED, DONE, FAILED }

/** Retry behavior for a single step. Exponential backoff via [backoffMultiplier]. */
@Serializable
data class RetryPolicy(
    val maxAttempts: Int = 1,
    val initialBackoffMs: Long = 0,
    val backoffMultiplier: Double = 2.0,
) {
    companion object {
        val NONE = RetryPolicy(maxAttempts = 1, initialBackoffMs = 0, backoffMultiplier = 1.0)
        fun retries(maxAttempts: Int, initialBackoffMs: Long = 1_000) =
            RetryPolicy(maxAttempts, initialBackoffMs, 2.0)
    }
}

/**
 * Per-invocation context handed to a step. [values] is a small string scratchpad shared across steps
 * of one workflow (e.g. a created VM's IP) and is persisted with progress, so keep it small + plain.
 */
class StepContext(
    val workflowId: String,
    val stepId: String,
    val attempt: Int,
    val log: LogSink,
    val values: MutableMap<String, String>,
)

/**
 * A single unit of work.
 *
 * Contract: [isSatisfied] is a cheap, side-effect-free probe; if it returns true the runner SKIPS
 * [run]. [run] performs the work and may write to [StepContext.values]. [rollback] is best-effort
 * cleanup on failure (optional). Steps that require a human (Claude login, computer-use toggle,
 * Windows activation, destructive confirmations) must NOT automate around the human — they should
 * report what the person must do and either pass once satisfied or surface a manual-handoff state.
 */
interface Step {
    val id: String
    val description: String
    val retryPolicy: RetryPolicy get() = RetryPolicy.NONE

    suspend fun isSatisfied(ctx: StepContext): Boolean
    suspend fun run(ctx: StepContext)
    suspend fun rollback(ctx: StepContext) {}
}

/** An ordered list of steps with a stable [id] (used as the persistence key). */
class Workflow(
    val id: String,
    val title: String,
    val steps: List<Step>,
)

// --- Observable / persisted progress ---

@Serializable
data class StepProgress(
    val id: String,
    val description: String,
    val status: StepStatus = StepStatus.PENDING,
    val attempts: Int = 0,
    val message: String? = null,
)

@Serializable
data class WorkflowProgress(
    val workflowId: String,
    val title: String,
    val steps: List<StepProgress>,
    val currentStepIndex: Int = -1,
    val finished: Boolean = false,
    val failed: Boolean = false,
) {
    val total: Int get() = steps.size
    val completedCount: Int
        get() = steps.count { it.status == StepStatus.DONE || it.status == StepStatus.SKIPPED }
    val fraction: Float get() = if (total == 0) 0f else completedCount.toFloat() / total
}

/** Streamed to the UI as a workflow executes. Every event carries the latest [WorkflowProgress]. */
sealed interface WorkflowEvent {
    val workflowId: String
    val progress: WorkflowProgress

    data class Started(override val workflowId: String, override val progress: WorkflowProgress) : WorkflowEvent
    data class StepStarted(override val workflowId: String, val stepId: String, val index: Int, override val progress: WorkflowProgress) : WorkflowEvent
    data class StepSkipped(override val workflowId: String, val stepId: String, override val progress: WorkflowProgress) : WorkflowEvent
    data class StepRetrying(override val workflowId: String, val stepId: String, val attempt: Int, val cause: String, override val progress: WorkflowProgress) : WorkflowEvent
    data class StepCompleted(override val workflowId: String, val stepId: String, override val progress: WorkflowProgress) : WorkflowEvent
    data class StepFailed(override val workflowId: String, val stepId: String, val cause: String, override val progress: WorkflowProgress) : WorkflowEvent
    data class Completed(override val workflowId: String, override val progress: WorkflowProgress) : WorkflowEvent
    data class Failed(override val workflowId: String, val failedStepId: String?, val cause: String, override val progress: WorkflowProgress) : WorkflowEvent
}

/**
 * Executes [Workflow]s. The returned [Flow] drives execution when collected (cold flow): it runs each
 * step in order, skipping satisfied ones, retrying per [RetryPolicy], persisting progress after every
 * transition, and emitting [WorkflowEvent]s. Resumes from the first not-yet-satisfied step.
 */
interface WorkflowRunner {
    fun run(workflow: Workflow, log: LogSink, seed: Map<String, String> = emptyMap()): Flow<WorkflowEvent>

    /** Last persisted progress for [workflowId], or null if never run. */
    suspend fun loadProgress(workflowId: String): WorkflowProgress?
}
