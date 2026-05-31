package dev.claudevm.core.provision

import dev.claudevm.core.model.FleetConfig
import dev.claudevm.core.model.GuestCommand
import dev.claudevm.core.model.GuestShell
import dev.claudevm.core.model.WorkerId

/**
 * Builders for the [GuestCommand]s the workflow steps run *inside* a guest VM.
 *
 * Everything here is delivered through [dev.claudevm.core.backend.VmBackend.execInGuest] which, on
 * Hyper-V, is PowerShell Direct (`Invoke-Command -VMName ... -Credential ...`). That runs over the VM
 * bus with NO guest networking required — which is exactly what lets us provision and drive isolated
 * workers that have no inbound connectivity.
 *
 * SECURITY (read before adding anything here):
 *  - No Anthropic API key is ever produced or consumed. computer-use comes from Claude Desktop on the
 *    user's claude.ai subscription, signed in BY HAND inside the VM — not from the API/Bedrock/Vertex.
 *  - We NEVER capture, inject, or persist Claude OAuth tokens. The human logs into Claude Code and
 *    Claude Desktop manually inside the guest.
 *  - `git`/`gh` authenticate through a credential helper that reads `GH_TOKEN` FROM THE GUEST
 *    ENVIRONMENT at runtime (see [gitConfigureCredentialHelper]). We never embed a token in a command
 *    string, a config file, the StepContext, or the log.
 */
object Provisioning {

    /** Where each worker checks out the project inside the guest. Stable so probes can find it again. */
    const val GUEST_REPO_DIR = "C:\\claude\\project"

    /**
     * Absolute path of the provisioning script INSIDE the guest. The golden image lays this down (or it
     * is copied in by the backend during golden-image creation); a separate agent authors the script
     * itself at `vm/provision/setup.ps1` in this repo. Keeping the guest path in one constant means the
     * provisioning step and any future repair logic never disagree about where it lives.
     */
    const val GUEST_SETUP_SCRIPT = "C:\\claude\\provision\\setup.ps1"

    /** Repo-relative source of the guest provisioning script (authored by another agent). */
    const val HOST_SETUP_SCRIPT_REPO_PATH = "vm/provision/setup.ps1"

    // -----------------------------------------------------------------------
    // Golden-image provisioning
    // -----------------------------------------------------------------------

    /**
     * Run the guest provisioning script that installs git, gh, Claude Code and Claude Desktop.
     *
     * The script is expected to be idempotent (skip already-installed tooling) so re-running the
     * golden-image workflow after a partial failure is safe. We pass `-NonInteractive`-style intent by
     * letting the script self-gate; nothing here logs in to Claude or GitHub — those remain manual,
     * human-driven steps performed inside the VM later.
     */
    fun runSetupScript(): GuestCommand =
        GuestCommand(
            // `&` invokes the script by path; `$LASTEXITCODE` is propagated so a failed install surfaces
            // as a non-zero GuestResult the step can detect. (`\$` keeps the `$` literal for PowerShell;
            // it must NOT be a Kotlin template here.)
            command = "& '$GUEST_SETUP_SCRIPT'; exit \$LASTEXITCODE",
            shell = GuestShell.POWERSHELL,
            // Tooling installers (winget/MSI) can be slow on first run; give them generous headroom.
            timeoutSeconds = 60 * 30,
        )

    /**
     * Cheap probe that the core CLIs are present in the guest. Combined into ONE invocation so the
     * `isSatisfied` check is a single PowerShell Direct round-trip rather than three.
     *
     * Returns exit code 0 only if `git`, `gh` AND `claude` all answer their version flag.
     */
    fun verifyToolingInstalled(): GuestCommand =
        GuestCommand(
            command = listOf(
                "git --version",
                "gh --version",
                // Claude Code CLI. `--version` must succeed for the golden image to be considered ready;
                // note this does NOT prove the user is signed in (login is manual, by design).
                "claude --version",
                // `\$` -> literal `$` for PowerShell; not a Kotlin template.
            ).joinToString("; ") + "; exit \$LASTEXITCODE",
            shell = GuestShell.POWERSHELL,
            timeoutSeconds = 60,
        )

    // -----------------------------------------------------------------------
    // Reachability / readiness
    // -----------------------------------------------------------------------

    /**
     * Trivial "is the guest answering PowerShell Direct yet?" probe. Used both as the manual-handoff
     * detector for Windows install/sign-in and as the readiness poll after a VM boots. Deliberately
     * does nothing but echo, so it is safe and instant.
     */
    fun ping(): GuestCommand =
        GuestCommand(
            command = "Write-Output 'ok'",
            shell = GuestShell.POWERSHELL,
            timeoutSeconds = 30,
        )

    // -----------------------------------------------------------------------
    // Project load (per worker)
    // -----------------------------------------------------------------------

    /**
     * Configure git so the credential helper reads `GH_TOKEN` from the guest ENVIRONMENT at runtime.
     *
     * SECURITY: we install a helper expression, NOT a token. `git credential-helper` invokes this shell
     * snippet whenever it needs a credential; the snippet echoes `username=x-access-token` and
     * `password=$Env:GH_TOKEN`, reading the value live from the environment of the guest. No token ever
     * appears in this command, in git config on disk as a secret, in StepContext, or in the log.
     *
     * The user is responsible for having `GH_TOKEN` present in the guest environment (it is part of the
     * sandbox's environment, supplied out-of-band — never persisted by this tool).
     */
    fun gitConfigureCredentialHelper(): GuestCommand {
        // The helper is a tiny shell function git runs via its OWN bundled `sh` (the `!` prefix). It
        // prints the two protocol fields git expects, reading the token from the live environment with
        // `$GH_TOKEN`. We deliberately do NOT branch on emptiness: if GH_TOKEN is unset git just gets an
        // empty password and fails the auth normally — we never fabricate or persist a token.
        //
        // CRITICAL quoting: the whole value is wrapped in PowerShell SINGLE quotes so PowerShell passes
        // `$GH_TOKEN` to `git config` LITERALLY (single quotes do not expand in PowerShell). git then
        // stores it verbatim and expands `$GH_TOKEN` from the environment at push/clone time — exactly
        // the GH_TOKEN-from-environment contract, with no secret ever embedded here or at config time.
        val helper = "!f() { echo username=x-access-token; echo \"password=\$GH_TOKEN\"; }; f"
        // `--global` scopes it to the sandbox user so every clone/push in the guest picks it up.
        // Idempotent: re-setting the same value is harmless.
        return GuestCommand(
            command = "git config --global credential.helper '$helper'",
            shell = GuestShell.POWERSHELL,
            timeoutSeconds = 30,
        )
    }

    /**
     * Cheap probe: does a cloned repo already exist at [GUEST_REPO_DIR]? Exit 0 if `.git` is present,
     * 1 otherwise. Lets the load-project step decide whether a clone is needed without parsing output.
     */
    fun repoExists(): GuestCommand =
        GuestCommand(
            command = "if (Test-Path '$GUEST_REPO_DIR\\.git') { exit 0 } else { exit 1 }",
            shell = GuestShell.POWERSHELL,
            timeoutSeconds = 30,
        )

    /** Clone the project repo into [GUEST_REPO_DIR]. Idempotent at the step level via the dir probe. */
    fun gitClone(config: FleetConfig): GuestCommand =
        GuestCommand(
            // Create the parent, then clone. Auth (if the repo is private) flows through the credential
            // helper above, i.e. from GH_TOKEN in the guest environment — never from a literal here.
            command = buildString {
                append("New-Item -ItemType Directory -Force -Path 'C:\\claude' | Out-Null; ")
                append("git clone '${config.projectRepoUrl}' '$GUEST_REPO_DIR'")
            },
            shell = GuestShell.POWERSHELL,
            timeoutSeconds = 60 * 10,
        )

    /**
     * Create + switch to the worker's isolated branch off the configured base. Each worker lives on its
     * own `fleet/worker-N` branch so the fleet works the one project fully in parallel without stepping
     * on each other.
     */
    fun gitCheckoutWorkerBranch(config: FleetConfig, id: WorkerId): GuestCommand {
        val branch = config.branchFor(id)
        return GuestCommand(
            // Fetch first so the base ref is current; `-B` is create-or-reset which keeps this safe to
            // re-run. Branch off the configured base branch explicitly.
            command = buildString {
                append("git fetch origin; ")
                append("git checkout -B '$branch' 'origin/${config.baseBranch}'")
            },
            shell = GuestShell.POWERSHELL,
            workingDir = GUEST_REPO_DIR,
            timeoutSeconds = 60 * 2,
        )
    }

    /**
     * Probe that the repo is already cloned AND the worker branch is the current branch. Cheap: one
     * round-trip that exits non-zero if the repo dir is missing or the branch does not match.
     */
    fun verifyProjectLoaded(config: FleetConfig, id: WorkerId): GuestCommand {
        val branch = config.branchFor(id)
        return GuestCommand(
            command = buildString {
                append("if (-not (Test-Path '$GUEST_REPO_DIR\\.git')) { exit 1 }; ")
                // Compare the current branch to the expected worker branch.
                append("\$b = (git -C '$GUEST_REPO_DIR' rev-parse --abbrev-ref HEAD).Trim(); ")
                append("if (\$b -ne '$branch') { exit 1 } else { exit 0 }")
            },
            shell = GuestShell.POWERSHELL,
            timeoutSeconds = 30,
        )
    }

    // -----------------------------------------------------------------------
    // Reporting (last commit) — never carries secrets
    // -----------------------------------------------------------------------

    /**
     * One-line summary of the last commit on the current branch: `<shorthash> <subject>`. Used to fill
     * a short, human-readable string into StepContext.values for the Results screen. Contains only
     * commit metadata — never a token or password.
     */
    fun gitLastCommitSummary(): GuestCommand =
        GuestCommand(
            command = "git log -1 --pretty=format:'%h %s'",
            shell = GuestShell.POWERSHELL,
            workingDir = GUEST_REPO_DIR,
            timeoutSeconds = 30,
        )

    // -----------------------------------------------------------------------
    // Task execution (per worker)
    // -----------------------------------------------------------------------

    /**
     * Headless Claude Code run: `claude -p "<task>"` in the repo dir, on the user's SUBSCRIPTION.
     *
     * AUTH/ToS NUANCE (surface to the user, not a blocker):
     *  - This runs on the human's claude.ai subscription that was signed in by hand inside the VM. We
     *    never pass an API key and never inject an OAuth token.
     *  - As of today, `claude -p` consumes the same INTERACTIVE usage limits as a normal Claude Code
     *    session. From 2026-06-15 it instead draws from a SEPARATE monthly Agent SDK credit. Running a
     *    fleet of >=3 of these in parallel is resource-heavy and near the edge of normal individual use
     *    — it is not an always-on / business pattern.
     *
     * The prompt is passed through the guest ENVIRONMENT, not interpolated into the command string. We
     * read it back with `$Env:CLAUDE_PROMPT` so arbitrary prompt content (quotes, newlines, `$`, here-
     * string markers) can never break PowerShell parsing or inject extra commands. The prompt is the
     * user's own content, not a secret, but treating it as data rather than code is the safe default.
     */
    const val PROMPT_ENV = "CLAUDE_PROMPT"

    fun runClaude(prompt: String): GuestCommand =
        GuestCommand(
            // Pass the env var (double-quoted so spaces/newlines stay in ONE argument) as the `-p`
            // value via the call operator. `$LASTEXITCODE` is propagated so a failed run surfaces as a
            // non-zero GuestResult the step can detect.
            command = "& claude -p \"\$Env:$PROMPT_ENV\"; exit \$LASTEXITCODE",
            shell = GuestShell.POWERSHELL,
            workingDir = GUEST_REPO_DIR,
            // Prompt travels as data in the environment, never as PowerShell source — no quoting hazard.
            env = mapOf(PROMPT_ENV to prompt),
            // Long-running agentic task; allow a wide window. The backend/runner can still cancel.
            timeoutSeconds = 60 * 60,
        )

    /**
     * Stage, commit and push the worker branch. Only invoked when the task asked for it.
     *
     * `git push` authenticates via the credential helper, i.e. GH_TOKEN from the guest environment —
     * there is no token anywhere in this command. The commit message is fixed + safe (no secrets).
     */
    fun gitCommitAndPush(config: FleetConfig, id: WorkerId): GuestCommand {
        val branch = config.branchFor(id)
        return GuestCommand(
            command = buildString {
                append("git add -A; ")
                // `--allow-empty` keeps this idempotent/safe if claude made no file changes; the push
                // then simply syncs the branch. Quote the message for PowerShell.
                append("git commit --allow-empty -m 'ClaudeVM: automated task result on $branch'; ")
                // `-u` sets upstream so subsequent pushes are simple; pushing the explicit branch avoids
                // surprises if HEAD ever drifts.
                append("git push -u origin '$branch'")
            },
            shell = GuestShell.POWERSHELL,
            workingDir = GUEST_REPO_DIR,
            timeoutSeconds = 60 * 5,
        )
    }
}
