package dev.claudevm.core.workflow

import dev.claudevm.core.log.LogSink
import dev.claudevm.core.log.debug
import dev.claudevm.core.log.error
import dev.claudevm.core.log.info
import dev.claudevm.core.log.warn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.nio.file.Path

/**
 * Default [WorkflowRunner].
 *
 * Executes a [Workflow]'s steps in order, streaming [WorkflowEvent]s and persisting a
 * [WorkflowProgress] snapshot to `<stateDir>/state.json` after EVERY state transition so
 * an interrupted run (crash, cancel, power loss) can resume where it left off.
 *
 * Concurrency: several worker/task workflows run in parallel (the GUI launches one per
 * worker). Each `run(...)` is an independent cold flow keyed by its own [Workflow.id];
 * the shared on-disk file is serialized by a mutex inside [WorkflowStateStore].
 *
 * @param stateDir the tool's run directory (e.g. `~/.claude-vm`). Created on first write.
 */
class DefaultWorkflowRunner(private val stateDir: Path) : WorkflowRunner {

    private val store = WorkflowStateStore(stateDir)

    /**
     * Build a COLD [Flow] of events. Nothing runs until the flow is collected; each
     * collection re-executes the workflow, skipping steps already DONE/SKIPPED from a
     * prior persisted run (see [mergeInitialProgress]). The `flow { }` builder runs each
     * step's `delay()`/suspending IO on the collector's coroutine, so cancelling the
     * collector cancels the in-flight step.
     *
     * @param seed initial values for the per-step scratchpad ([StepContext.values]).
     *   These live in memory for the duration of one collection and are passed to every
     *   step in order. See the note on [WorkflowStateStore] about why the scratchpad is
     *   NOT persisted across runs.
     */
    override fun run(workflow: Workflow, log: LogSink, seed: Map<String, String>): Flow<WorkflowEvent> = flow {
        // LogSink has no hierarchy; use the workflow id as the log source for every line.
        val source = workflow.id

        // --- RESUME -----------------------------------------------------------------
        // Build a fresh all-PENDING snapshot from the CURRENT step list, then overlay any
        // persisted progress for this workflow id so steps that already reached
        // DONE/SKIPPED stay terminal and are not re-run. This is what makes a workflow
        // resumable after a crash/cancel and idempotent on a clean re-run.
        val persisted = store.load(workflow.id)
        var progress = mergeInitialProgress(workflow, persisted)

        // In-memory scratchpad shared across all steps in THIS collection. Seeded from
        // the caller's seed only. (WorkflowProgress carries no values field, so there is
        // nothing persisted to merge in — and we never persist secrets here either.)
        val values: MutableMap<String, String> = HashMap(seed)

        if (persisted != null) {
            log.info(source, "Resuming workflow: ${progress.completedCount}/${progress.total} step(s) already done")
        }

        emit(WorkflowEvent.Started(workflow.id, progress))

        workflow.steps.forEachIndexed { index, step ->
            val prior = progress.statusOf(step.id)
            // Idempotent resume: a step that already finished in a previous run is left
            // untouched. (PENDING/RUNNING/FAILED steps are still re-probed + re-run.)
            if (prior == StepStatus.DONE || prior == StepStatus.SKIPPED) {
                log.debug(source, "Step '${step.id}' already $prior; skipping")
                return@forEachIndexed
            }

            progress = progress.copy(currentStepIndex = index)

            // --- isSatisfied probe --------------------------------------------------
            // Cheap, side-effect-free check: if the work is already done (VM exists,
            // Windows installed, etc.) mark SKIPPED without running. A throwing probe is
            // treated as "not satisfied" so we fall through to run().
            val satisfied = try {
                step.isSatisfied(ctx(workflow.id, step.id, attempt = 1, log, values))
            } catch (c: CancellationException) {
                throw c // never swallow cancellation: let the collector's cancel propagate
            } catch (t: Throwable) {
                log.warn(source, "isSatisfied probe for '${step.id}' failed; will run step: ${t.message ?: t}")
                false
            }
            if (satisfied) {
                log.info(source, "Step '${step.id}' already satisfied; skipping")
                progress = progress.withStep(step.id, StepStatus.SKIPPED)
                // Persist BEFORE emitting so any observer reacting to the event sees a
                // consistent on-disk state. (Holds for every transition below too.)
                persist(log, source, progress)
                emit(WorkflowEvent.StepSkipped(workflow.id, step.id, progress))
                return@forEachIndexed
            }

            // --- run with retry -----------------------------------------------------
            val policy = step.retryPolicy
            var attempt = 0
            var lastError: Throwable? = null

            while (attempt < policy.maxAttempts) {
                attempt++
                progress = progress.withStep(step.id, StepStatus.RUNNING, attempts = attempt)
                persist(log, source, progress)
                emit(WorkflowEvent.StepStarted(workflow.id, step.id, index, progress))
                log.info(source, "Running step '${step.id}' (attempt $attempt/${policy.maxAttempts})")

                try {
                    step.run(ctx(workflow.id, step.id, attempt, log, values))
                    lastError = null
                    break // success
                } catch (c: CancellationException) {
                    // Cooperative cancellation (collector cancelled, scope torn down) is
                    // NOT a step failure: rethrow so the flow stops without rollback or
                    // retry. Progress so far is already persisted, so a later run resumes.
                    throw c
                } catch (t: Throwable) {
                    lastError = t
                    val cause = t.message ?: t.toString()
                    log.warn(source, "Step '${step.id}' attempt $attempt failed: $cause")
                    if (attempt < policy.maxAttempts) {
                        // Exponential backoff: initialBackoffMs * multiplier^(attempt-1).
                        // delay() is cooperative-cancellable, so a cancelled collector
                        // aborts the wait immediately instead of sleeping it out.
                        val backoff = backoffMillis(policy, attempt)
                        progress = progress.withStep(step.id, StepStatus.RUNNING, attempts = attempt, message = cause)
                        persist(log, source, progress)
                        // attempt+1 is the NEXT attempt the retry will make.
                        emit(WorkflowEvent.StepRetrying(workflow.id, step.id, attempt + 1, cause, progress))
                        delay(backoff)
                    }
                }
            }

            if (lastError != null) {
                // --- terminal failure ------------------------------------------------
                // All attempts exhausted. Mark FAILED, surface StepFailed + Failed, then
                // attempt best-effort rollback. Later steps are NOT run.
                val cause = lastError.message ?: lastError.toString()
                progress = progress
                    .withStep(step.id, StepStatus.FAILED, attempts = attempt, message = cause)
                    .copy(failed = true, finished = true)
                persist(log, source, progress)
                log.error(source, "Step '${step.id}' failed after $attempt attempt(s): $cause")
                emit(WorkflowEvent.StepFailed(workflow.id, step.id, cause, progress))
                emit(WorkflowEvent.Failed(workflow.id, step.id, cause, progress))

                // Rollback is best-effort cleanup; the Step contract says it should not
                // throw, but defend anyway. Cancellation still propagates.
                try {
                    step.rollback(ctx(workflow.id, step.id, attempt, log, values))
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    log.warn(source, "Rollback of '${step.id}' failed (ignored): ${t.message ?: t}")
                }
                return@flow // stop the workflow; do not run later steps
            }

            // --- success ------------------------------------------------------------
            progress = progress.withStep(step.id, StepStatus.DONE, attempts = attempt)
            persist(log, source, progress)
            log.info(source, "Step '${step.id}' completed")
            emit(WorkflowEvent.StepCompleted(workflow.id, step.id, progress))
        }

        // Reached only if every step ended DONE or SKIPPED (a failure returns early).
        progress = progress.copy(finished = true, failed = false, currentStepIndex = workflow.steps.size)
        persist(log, source, progress)
        log.info(source, "Workflow completed")
        emit(WorkflowEvent.Completed(workflow.id, progress))
    }

    override suspend fun loadProgress(workflowId: String): WorkflowProgress? = store.load(workflowId)

    // --- helpers --------------------------------------------------------------------

    private fun ctx(workflowId: String, stepId: String, attempt: Int, log: LogSink, values: MutableMap<String, String>) =
        StepContext(workflowId = workflowId, stepId = stepId, attempt = attempt, log = log, values = values)

    /**
     * Persist [progress] to disk. Called after EVERY transition (RUNNING / SKIPPED /
     * DONE / FAILED / retry / completion) so the on-disk state.json always reflects the
     * most recent step outcome, making any interruption resumable. A persistence failure
     * is logged but never aborts the run: losing a checkpoint only degrades resume, it
     * must not kill an otherwise healthy workflow.
     */
    private suspend fun persist(log: LogSink, source: String, progress: WorkflowProgress) {
        try {
            store.upsert(progress)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            log.warn(source, "Failed to persist workflow progress (resume may be impaired): ${t.message ?: t}")
        }
    }

    private fun backoffMillis(policy: RetryPolicy, attempt: Int): Long {
        // attempt is 1-based; the first retry waits initialBackoffMs * multiplier^0.
        val factor = Math.pow(policy.backoffMultiplier, (attempt - 1).toDouble())
        return (policy.initialBackoffMs * factor).toLong()
    }

    companion object {
        /**
         * Build the starting [WorkflowProgress]: one [StepProgress] per step in the
         * CURRENT [workflow] (so adding / removing / reordering steps between runs is
         * handled gracefully — orphaned persisted steps are simply dropped), seeded
         * PENDING and then overlaid with any matching [persisted] status.
         *
         * Resume rules per persisted status:
         *  - DONE / SKIPPED  -> kept, so the runner skips the step entirely.
         *  - FAILED          -> kept as FAILED but the step is RE-PROBED and re-run on
         *                       this pass (a fresh run is the user's "retry").
         *  - RUNNING         -> reset to PENDING: a RUNNING state persisted from a crashed
         *                       run is not trustworthy, so re-probe + re-run.
         */
        internal fun mergeInitialProgress(
            workflow: Workflow,
            persisted: WorkflowProgress?,
        ): WorkflowProgress {
            val priorById = persisted?.steps?.associateBy { it.id } ?: emptyMap()
            val steps = workflow.steps.map { step ->
                val prior = priorById[step.id]
                val status = when (prior?.status) {
                    StepStatus.DONE, StepStatus.SKIPPED, StepStatus.FAILED -> prior.status
                    StepStatus.RUNNING, StepStatus.PENDING, null -> StepStatus.PENDING
                }
                StepProgress(
                    id = step.id,
                    // Always take the description from the live workflow definition so an
                    // edited description shows up on resume.
                    description = step.description,
                    status = status,
                    attempts = prior?.attempts ?: 0,
                    message = prior?.message,
                )
            }
            return WorkflowProgress(
                workflowId = workflow.id,
                title = workflow.title,
                steps = steps,
                // Fresh run: not finished/failed yet, no current step.
                currentStepIndex = -1,
                finished = false,
                failed = false,
            )
        }
    }
}

// --- small immutable-update helpers on the persisted snapshot -----------------------

/** Status of [stepId] in this snapshot, or PENDING if not tracked. */
private fun WorkflowProgress.statusOf(stepId: String): StepStatus =
    steps.firstOrNull { it.id == stepId }?.status ?: StepStatus.PENDING

/**
 * Return a copy with the [stepId] entry transitioned to [status]. [attempts] keeps the
 * existing count when omitted. [message] is set EXACTLY as given — passing null (the
 * default) clears any stale note, so a DONE/SKIPPED transition never carries forward an
 * error message from a previous failed attempt; callers pass the cause explicitly on
 * retry/failure transitions.
 */
private fun WorkflowProgress.withStep(
    stepId: String,
    status: StepStatus,
    attempts: Int? = null,
    message: String? = null,
): WorkflowProgress = copy(
    steps = steps.map { sp ->
        if (sp.id != stepId) sp
        else sp.copy(
            status = status,
            attempts = attempts ?: sp.attempts,
            message = message,
        )
    },
)
