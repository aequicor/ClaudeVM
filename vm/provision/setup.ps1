<#
================================================================================
 ClaudeVM - Guest provisioning script  (vm/provision/setup.ps1)
================================================================================
 RUNS INSIDE the Windows guest VM while the GOLDEN image is being built.
 Invoked by the Kotlin workflow step `provision-tooling`
 (workflow id "golden-image") via PowerShell Direct:

     Invoke-Command -VMName <golden> -Credential <guest> -FilePath setup.ps1

 GOAL
 ----
 Install and configure the developer toolchain that every worker VM inherits
 through a differencing VHDX off this golden parent:
     * git
     * GitHub CLI (gh)
     * Claude Code   (headless `claude -p` + interactive)
     * Claude Desktop (graphical app; provides computer-use via the
                       claude.ai SUBSCRIPTION, not the API)

 --------------------------------------------------------------------------------
 AUTH / ToS / SECURITY RULES  (these are CONTRACTS - do not weaken them)
 --------------------------------------------------------------------------------
 1. NO ANTHROPIC_API_KEY. This script never reads, requires, sets, or stores an
    Anthropic API key. computer-use is delivered by Claude Desktop on the user's
    claude.ai subscription; it is NOT the API "computer use" tool and does NOT
    work over Bedrock / Vertex / Foundry.

 2. NEVER capture, store, log, or inject Claude subscription OAuth tokens.
    A HUMAN signs into Claude Desktop AND Claude Code BY HAND inside each VM.
    This script does not automate, screen-scrape, or persist that login. The
    sign-in is a deliberate MANUAL handoff (see vm/golden/README.md).

 3. Headless coding runs via the non-interactive command `claude -p "<task>"`
    inside the worker, on the subscription.
       NUANCE (warning, not a blocker): `claude -p` currently consumes the
       INTERACTIVE usage limits. Starting 2026-06-15 it instead draws from a
       SEPARATE monthly "Agent SDK" credit. Plan fleet usage accordingly.

 4. git uses a credential helper that reads GH_TOKEN FROM THE ENVIRONMENT at
    runtime. We configure the helper wiring only - we NEVER hardcode, echo to a
    file, or persist any token. If GH_TOKEN is unset at git time, auth simply
    fails (by design).

 5. The guest local-admin password is a throwaway SANDBOX credential (account
    "claude"), held in memory by the host only. It is NEVER a Claude or GitHub
    credential, and this script never logs or persists it.

 6. Running >=3 workers on one subscription is resource-heavy and near the edge
    of normal individual use. It is NOT an always-on / business workload.

 IDEMPOTENCY: every install/config block first probes existing state
 (Get-Command / registry / `git config`) and skips work that is already done,
 so this script is safe to re-run while iterating on the golden image.
================================================================================
#>

#requires -Version 5.1
[CmdletBinding()]
param(
    # Optional git identity for commits made inside worker VMs. These are NOT
    # secrets (a name + email are public on every commit). Leave empty to skip
    # and let the human / a later step configure identity.
    [string] $GitUserName  = "",
    [string] $GitUserEmail = "",

    # Where to drop the Claude Desktop installer if we have to download it.
    [string] $DownloadDir  = (Join-Path $env:TEMP "claudevm-provision"),

    # If set, do not attempt any network downloads (winget/choco/installer).
    # Useful for re-running config-only on an already-provisioned image.
    [switch] $SkipInstalls
)

# Fail fast: any unhandled error aborts the run so a half-provisioned golden
# image is never silently finalized. The workflow's isSatisfied() probe is the
# source of truth for "done"; a crash here is preferable to a false success.
$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

# ------------------------------------------------------------------------------
# Logging - verbose, timestamped, prefixed by severity.
# We deliberately do NOT log environment variables or credentials.
# ------------------------------------------------------------------------------
$script:LogFile = Join-Path $env:TEMP "claudevm-provision.log"

function Write-Log {
    param(
        [Parameter(Mandatory)] [string] $Message,
        [ValidateSet("INFO", "WARN", "ERROR", "STEP", "MANUAL", "OK")]
        [string] $Level = "INFO"
    )
    $ts   = (Get-Date).ToString("yyyy-MM-dd HH:mm:ss.fff")
    $line = "[{0}] [{1,-6}] {2}" -f $ts, $Level, $Message
    switch ($Level) {
        "ERROR"  { Write-Host $line -ForegroundColor Red }
        "WARN"   { Write-Host $line -ForegroundColor Yellow }
        "MANUAL" { Write-Host $line -ForegroundColor Magenta }
        "OK"     { Write-Host $line -ForegroundColor Green }
        "STEP"   { Write-Host $line -ForegroundColor Cyan }
        default  { Write-Host $line }
    }
    # Best-effort file log; never let logging failures abort provisioning.
    try { Add-Content -Path $script:LogFile -Value $line -Encoding utf8 } catch { }
}

function Write-Banner {
    param([string] $Text)
    Write-Log ("=" * 72) "STEP"
    Write-Log $Text "STEP"
    Write-Log ("=" * 72) "STEP"
}

# ------------------------------------------------------------------------------
# Small helpers
# ------------------------------------------------------------------------------

# Idempotency primitive: is a command on PATH right now?
function Test-CommandExists {
    param([Parameter(Mandatory)] [string] $Name)
    # Refresh the in-process PATH first; winget/choco installs frequently extend
    # PATH via the machine/user environment but the change is not visible to the
    # already-running PowerShell session until we re-read it.
    Update-SessionPath
    return [bool](Get-Command -Name $Name -ErrorAction SilentlyContinue)
}

# Re-import PATH (and a few related vars) from the registry into this process so
# freshly-installed tools become callable without restarting the shell.
function Update-SessionPath {
    try {
        $machine = [System.Environment]::GetEnvironmentVariable("Path", "Machine")
        $user    = [System.Environment]::GetEnvironmentVariable("Path", "User")
        $merged  = @($machine, $user) | Where-Object { $_ } | ForEach-Object { $_.TrimEnd(';') }
        $env:Path = ($merged -join ';')
    } catch {
        Write-Log "Could not refresh PATH from registry: $($_.Exception.Message)" "WARN"
    }
}

# Is winget usable on this OS image? (Absent on stock Win10 LTSC / Server, and
# on freshly-installed images before App Installer self-updates.)
function Test-WingetAvailable {
    if ($SkipInstalls) { return $false }
    return [bool](Get-Command -Name "winget" -ErrorAction SilentlyContinue)
}

# Bootstrap Chocolatey on demand - our fallback when winget is missing.
function Ensure-Chocolatey {
    if (Test-CommandExists "choco") {
        Write-Log "Chocolatey already present." "OK"
        return $true
    }
    if ($SkipInstalls) {
        Write-Log "SkipInstalls set; not bootstrapping Chocolatey." "WARN"
        return $false
    }
    Write-Log "Bootstrapping Chocolatey (winget unavailable / package missing)..." "INFO"
    try {
        Set-ExecutionPolicy Bypass -Scope Process -Force
        # TLS 1.2 is required by community.chocolatey.org on older images.
        [System.Net.ServicePointManager]::SecurityProtocol =
            [System.Net.ServicePointManager]::SecurityProtocol -bor 3072
        Invoke-Expression ((New-Object System.Net.WebClient).DownloadString(
            'https://community.chocolatey.org/install.ps1'))
        Update-SessionPath
        $ok = Test-CommandExists "choco"
        if ($ok) { Write-Log "Chocolatey installed." "OK" }
        else     { Write-Log "Chocolatey install did not expose 'choco'." "ERROR" }
        return $ok
    } catch {
        Write-Log "Chocolatey bootstrap failed: $($_.Exception.Message)" "ERROR"
        return $false
    }
}

# Install one package, preferring winget and falling back to Chocolatey.
#   $CheckCommand : a CLI that proves success (skips work if already on PATH)
#   $WingetId     : winget package identifier
#   $ChocoId      : chocolatey package id (or $null if none / handled elsewhere)
# Returns $true if the tool is present afterward.
function Install-Package {
    param(
        [Parameter(Mandatory)] [string] $DisplayName,
        [Parameter(Mandatory)] [string] $CheckCommand,
        [string] $WingetId = "",
        [string] $ChocoId  = ""
    )

    if (Test-CommandExists $CheckCommand) {
        Write-Log "$DisplayName already installed ('$CheckCommand' found) - skipping." "OK"
        return $true
    }
    if ($SkipInstalls) {
        Write-Log "$DisplayName not found and SkipInstalls is set." "WARN"
        return $false
    }

    # --- Attempt 1: winget ---
    if ($WingetId -and (Test-WingetAvailable)) {
        Write-Log "Installing $DisplayName via winget ($WingetId)..." "INFO"
        try {
            # --accept-* avoids interactive prompts; --silent for unattended;
            # --source winget pins to the public catalog (not msstore) so this
            # works on images without a Store account.
            & winget install --id $WingetId --exact --silent `
                --accept-package-agreements --accept-source-agreements `
                --source winget --disable-interactivity 2>&1 | ForEach-Object { Write-Log $_ "INFO" }
            # winget returns non-zero for "already installed" / "no upgrade";
            # treat presence of the command as the real success signal.
            if (Test-CommandExists $CheckCommand) {
                Write-Log "$DisplayName installed via winget." "OK"
                return $true
            }
            Write-Log "winget finished but '$CheckCommand' still missing; trying Chocolatey." "WARN"
        } catch {
            Write-Log "winget install of $DisplayName failed: $($_.Exception.Message)" "WARN"
        }
    } else {
        Write-Log "winget unavailable for $DisplayName; using Chocolatey fallback." "INFO"
    }

    # --- Attempt 2: Chocolatey ---
    if ($ChocoId) {
        if (Ensure-Chocolatey) {
            Write-Log "Installing $DisplayName via Chocolatey ($ChocoId)..." "INFO"
            try {
                & choco install $ChocoId -y --no-progress 2>&1 | ForEach-Object { Write-Log $_ "INFO" }
                if (Test-CommandExists $CheckCommand) {
                    Write-Log "$DisplayName installed via Chocolatey." "OK"
                    return $true
                }
                Write-Log "Chocolatey finished but '$CheckCommand' still missing." "WARN"
            } catch {
                Write-Log "Chocolatey install of $DisplayName failed: $($_.Exception.Message)" "WARN"
            }
        }
    } else {
        Write-Log "No Chocolatey package id provided for $DisplayName." "WARN"
    }

    Write-Log "Could not install $DisplayName automatically." "ERROR"
    return $false
}

# ==============================================================================
# 0. Preamble
# ==============================================================================
Write-Banner "ClaudeVM guest provisioning starting"
Write-Log "Host OS : $([System.Environment]::OSVersion.VersionString)"
Write-Log "PowerShell : $($PSVersionTable.PSVersion)"
Write-Log "Log file : $script:LogFile"
Write-Log "REMINDER: this script NEVER captures Claude OAuth tokens or an API key." "MANUAL"
Write-Log "REMINDER: the human signs into Claude Desktop AND Claude Code BY HAND." "MANUAL"

New-Item -ItemType Directory -Path $DownloadDir -Force | Out-Null

# Track overall success so we can fail the step if a REQUIRED tool is missing.
$failures = New-Object System.Collections.Generic.List[string]

# ==============================================================================
# 1. git
# ==============================================================================
Write-Banner "Step: install git"
if (-not (Install-Package -DisplayName "Git" -CheckCommand "git" `
        -WingetId "Git.Git" -ChocoId "git")) {
    $failures.Add("git")
}

# ==============================================================================
# 2. GitHub CLI (gh)
# ==============================================================================
Write-Banner "Step: install GitHub CLI (gh)"
if (-not (Install-Package -DisplayName "GitHub CLI" -CheckCommand "gh" `
        -WingetId "GitHub.cli" -ChocoId "gh")) {
    $failures.Add("gh")
}

# ==============================================================================
# 3. Claude Code
#    Preferred: official winget package. Fallback: official install script.
#    Claude Code provides the headless `claude -p` used by task workflows.
# ==============================================================================
Write-Banner "Step: install Claude Code"
$claudeCodeOk = $false
if (Test-CommandExists "claude") {
    Write-Log "Claude Code already installed ('claude' found) - skipping." "OK"
    $claudeCodeOk = $true
} elseif (-not $SkipInstalls) {
    # Attempt the winget package first (id per Anthropic's published catalog).
    $claudeCodeOk = Install-Package -DisplayName "Claude Code" -CheckCommand "claude" `
        -WingetId "Anthropic.ClaudeCode" -ChocoId ""

    if (-not $claudeCodeOk) {
        # Fallback: the official Windows install script. We pipe Anthropic's
        # published installer to PowerShell. This installs the CLI only; it does
        # NOT log anyone in - sign-in remains a manual human step.
        Write-Log "Falling back to official Claude Code install script..." "INFO"
        try {
            [System.Net.ServicePointManager]::SecurityProtocol =
                [System.Net.ServicePointManager]::SecurityProtocol -bor 3072
            # Official one-line installer for Windows (irm | iex pattern).
            Invoke-RestMethod -Uri "https://claude.ai/install.ps1" |
                Invoke-Expression
            Update-SessionPath
            $claudeCodeOk = Test-CommandExists "claude"
            if ($claudeCodeOk) { Write-Log "Claude Code installed via official script." "OK" }
        } catch {
            Write-Log "Claude Code install script failed: $($_.Exception.Message)" "ERROR"
        }
    }
}
if (-not $claudeCodeOk) { $failures.Add("claude-code") }

if ($claudeCodeOk) {
    # Single quotes keep the literal command text exact (no backtick escaping).
    Write-Log 'Claude Code present. Headless usage will be: claude -p "<task>"' "INFO"
    Write-Log "NOTE: 'claude -p' consumes INTERACTIVE limits now; from 2026-06-15 it" "MANUAL"
    Write-Log "      draws from a SEPARATE monthly Agent SDK credit." "MANUAL"
    Write-Log "MANUAL: a human must run 'claude' once and sign in to the claude.ai" "MANUAL"
    Write-Log "        subscription. This script does NOT and MUST NOT automate login." "MANUAL"
}

# ==============================================================================
# 4. Claude Desktop
#    Graphical app that delivers computer-use via the claude.ai subscription.
#    Try winget; else download the official Windows installer and silent-install
#    if a silent flag exists; otherwise print a clearly-marked MANUAL step.
# ==============================================================================
Write-Banner "Step: install Claude Desktop"

# Probe: Claude Desktop is a GUI app with no reliable CLI on PATH, so detect it
# via the install footprint instead of Get-Command.
function Test-ClaudeDesktopInstalled {
    # 1) Per-user install location used by the official installer.
    $localApp = Join-Path $env:LOCALAPPDATA "AnthropicClaude\Claude.exe"
    if (Test-Path $localApp) { return $true }
    $programs = Join-Path $env:LOCALAPPDATA "Programs\Claude\Claude.exe"
    if (Test-Path $programs) { return $true }
    # 2) Uninstall registry keys (per-user and machine-wide), match DisplayName.
    $uninstallRoots = @(
        "HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\*",
        "HKLM:\Software\Microsoft\Windows\CurrentVersion\Uninstall\*",
        "HKLM:\Software\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall\*"
    )
    foreach ($root in $uninstallRoots) {
        try {
            $hit = Get-ItemProperty $root -ErrorAction SilentlyContinue |
                Where-Object { $_.DisplayName -like "*Claude*" -and $_.DisplayName -notlike "*Claude Code*" }
            if ($hit) { return $true }
        } catch { }
    }
    return $false
}

$claudeDesktopOk = $false
if (Test-ClaudeDesktopInstalled) {
    Write-Log "Claude Desktop already installed - skipping." "OK"
    $claudeDesktopOk = $true
} elseif ($SkipInstalls) {
    Write-Log "Claude Desktop not found and SkipInstalls is set." "WARN"
} else {
    # --- Attempt 1: winget (public catalog id per Anthropic) ---
    if (Test-WingetAvailable) {
        Write-Log "Installing Claude Desktop via winget (Anthropic.Claude)..." "INFO"
        try {
            & winget install --id "Anthropic.Claude" --exact --silent `
                --accept-package-agreements --accept-source-agreements `
                --source winget --disable-interactivity 2>&1 | ForEach-Object { Write-Log $_ "INFO" }
            if (Test-ClaudeDesktopInstalled) {
                Write-Log "Claude Desktop installed via winget." "OK"
                $claudeDesktopOk = $true
            }
        } catch {
            Write-Log "winget install of Claude Desktop failed: $($_.Exception.Message)" "WARN"
        }
    }

    # --- Attempt 2: download the official Windows installer ---
    if (-not $claudeDesktopOk) {
        # Official stable Windows download endpoint. The artifact is typically a
        # Squirrel/NSIS-style "ClaudeSetup.exe" per-user installer.
        $url       = "https://claude.ai/download/windows"
        $installer = Join-Path $DownloadDir "ClaudeSetup.exe"
        Write-Log "Downloading Claude Desktop installer from $url ..." "INFO"
        try {
            [System.Net.ServicePointManager]::SecurityProtocol =
                [System.Net.ServicePointManager]::SecurityProtocol -bor 3072
            Invoke-WebRequest -Uri $url -OutFile $installer -UseBasicParsing
            Write-Log "Saved installer to $installer" "INFO"

            # Squirrel installers honor `--silent`; NSIS honors `/S`. We try the
            # common silent flags, then fall back to a manual handoff. We do NOT
            # assume success from a zero exit code alone - we re-probe the
            # install footprint afterward (idempotency + correctness).
            $silentTried = $false
            foreach ($flag in @("--silent", "/S", "/silent")) {
                if ($claudeDesktopOk) { break }
                $silentTried = $true
                Write-Log "Attempting silent install: ClaudeSetup.exe $flag" "INFO"
                try {
                    $p = Start-Process -FilePath $installer -ArgumentList $flag `
                        -PassThru -Wait -ErrorAction Stop
                    Write-Log "Installer exited with code $($p.ExitCode) for flag '$flag'." "INFO"
                    Start-Sleep -Seconds 5   # Squirrel may finish copying async.
                    if (Test-ClaudeDesktopInstalled) {
                        Write-Log "Claude Desktop installed silently ('$flag')." "OK"
                        $claudeDesktopOk = $true
                    }
                } catch {
                    Write-Log "Silent flag '$flag' failed: $($_.Exception.Message)" "WARN"
                }
            }

            if (-not $claudeDesktopOk) {
                Write-Log "----------------------------------------------------------" "MANUAL"
                Write-Log "MANUAL STEP REQUIRED: Claude Desktop silent install did not" "MANUAL"
                Write-Log "succeed (no working silent flag detected on this build)." "MANUAL"
                Write-Log "Installer is staged at:" "MANUAL"
                Write-Log "    $installer" "MANUAL"
                Write-Log "Run it interactively inside the golden VM, complete the" "MANUAL"
                Write-Log "install, then re-run provisioning (idempotent) or proceed." "MANUAL"
                Write-Log "Continuing - this is a warning, not a fatal error." "MANUAL"
                Write-Log "----------------------------------------------------------" "MANUAL"
            }
        } catch {
            Write-Log "Failed to download Claude Desktop installer: $($_.Exception.Message)" "ERROR"
            Write-Log "MANUAL STEP: download Claude Desktop by hand from claude.ai/download" "MANUAL"
        }
    }
}

if ($claudeDesktopOk) {
    Write-Log "MANUAL: a human must launch Claude Desktop, sign in to the claude.ai" "MANUAL"
    Write-Log "        subscription, and ENABLE computer-use. Not automated by design." "MANUAL"
} else {
    # Claude Desktop is allowed to be a manual handoff, so we do NOT add it to
    # the hard-failure list. The golden-image workflow's isSatisfied() probe
    # decides whether the manual step is still outstanding.
    Write-Log "Claude Desktop not auto-installed - left as a MANUAL handoff." "WARN"
}

# ==============================================================================
# 5. Configure git
#    - optional user.name / user.email (public identity, NOT secrets)
#    - credential.helper that reads GH_TOKEN from the ENVIRONMENT at runtime
#    NEVER hardcode or persist a token.
# ==============================================================================
Write-Banner "Step: configure git"

if (Test-CommandExists "git") {

    # --- 5a. Identity (optional) -------------------------------------------
    # Idempotent: only set when a value was supplied AND differs from current.
    function Set-GitGlobalIfNeeded {
        param([string] $Key, [string] $Value)
        if ([string]::IsNullOrWhiteSpace($Value)) { return }
        $current = (& git config --global --get $Key) 2>$null
        if ($current -eq $Value) {
            Write-Log "git $Key already set to requested value - skipping." "OK"
        } else {
            & git config --global $Key $Value
            Write-Log "git $Key configured." "OK"
        }
    }
    Set-GitGlobalIfNeeded "user.name"  $GitUserName
    Set-GitGlobalIfNeeded "user.email" $GitUserEmail
    if ([string]::IsNullOrWhiteSpace($GitUserName) -and
        [string]::IsNullOrWhiteSpace($GitUserEmail)) {
        Write-Log "No git identity supplied; leave for human / later step." "INFO"
    }

    # --- 5b. Credential helper reading GH_TOKEN from the environment --------
    #
    # We register an INLINE credential helper. Git invokes it as
    # `git credential-<helper> get` and reads key=value lines from stdout.
    # Our helper emits:
    #       username=x-access-token
    #       password=<value of $env:GH_TOKEN at run time>
    #
    # CRITICAL: the token is resolved from the ENVIRONMENT every time git runs.
    # It is NEVER written to .gitconfig, never logged, never persisted. If
    # GH_TOKEN is empty, the helper emits no password and auth fails - intended.
    #
    # Git's inline-helper syntax: a config value beginning with "!" is run as a
    # shell command. On Windows, Git for Windows ships an sh.exe (MSYS2/MinGW),
    # so a POSIX `sh -c '...'` snippet is portable. We print only password when
    # GH_TOKEN is set so that an unset token cannot masquerade as empty creds.
    #
    # The single-quoted here-string keeps PowerShell from expanding $env / $GH_*
    # variables - they MUST stay literal so git evaluates them at runtime.
    $credentialHelper = @'
!sh -c "echo username=x-access-token; if [ -n \"$GH_TOKEN\" ]; then echo password=$GH_TOKEN; fi"
'@.Trim()

    # Idempotent: replace any existing helper for github.com with exactly ours.
    # We scope the helper to github.com so it never leaks GH_TOKEN to other hosts.
    # NOTE: do NOT name this $host - that is a read-only PowerShell automatic
    # variable (the host UI object) and assigning to it throws under StrictMode.
    $ghHost   = "https://github.com"
    $cfgKey   = "credential.$ghHost.helper"
    $existing = (& git config --global --get $cfgKey) 2>$null

    if ($existing -eq $credentialHelper) {
        Write-Log "git credential helper for github.com already configured." "OK"
    } else {
        # Clear the cached value first to avoid stacking multiple helpers
        # (git treats credential.<url>.helper as multi-valued).
        & git config --global --unset-all $cfgKey 2>$null | Out-Null
        # An empty helper entry RESETS the helper chain so no inherited helper
        # (e.g. manager-core caching a stale token) can shadow ours.
        & git config --global --add $cfgKey "" 2>$null | Out-Null
        & git config --global --add $cfgKey $credentialHelper
        Write-Log "git credential helper configured to read GH_TOKEN from env." "OK"
    }

    # Sensible, non-secret global defaults that help worker branches behave.
    # fleet/worker-N branches are created per worker; keep pushes simple.
    & git config --global push.autoSetupRemote true 2>$null | Out-Null
    & git config --global init.defaultBranch main 2>$null | Out-Null
    # Avoid CRLF surprises on a Windows guest editing a cross-platform repo.
    & git config --global core.autocrlf input 2>$null | Out-Null

    Write-Log "SECURITY: no token was written to git config. GH_TOKEN is read from" "INFO"
    Write-Log "          the environment at runtime only." "INFO"
} else {
    Write-Log "git not available; skipping git configuration." "ERROR"
    if (-not ($failures -contains "git")) { $failures.Add("git-config") }
}

# ==============================================================================
# 6. gh -> git integration note (no auth performed here)
# ==============================================================================
Write-Banner "Step: gh auth posture"
if (Test-CommandExists "gh") {
    # We deliberately do NOT run `gh auth login`. At runtime the worker's
    # environment carries GH_TOKEN; gh reads GH_TOKEN automatically, and git
    # uses the helper above. Nothing to persist.
    Write-Log "gh present. It will read GH_TOKEN from the environment at runtime." "OK"
    Write-Log "No 'gh auth login' performed; no token stored." "INFO"
} else {
    Write-Log "gh not available." "WARN"
}

# ==============================================================================
# 7. Summary
# ==============================================================================
Write-Banner "Provisioning summary"

# Emit a "<name> : <present?>" line at OK level when present, ERROR/WARN if not.
function Write-Summary {
    param([string] $Name, [bool] $Present, [string] $MissingLevel = "ERROR")
    $level = if ($Present) { "OK" } else { $MissingLevel }
    Write-Log ("{0,-14}: {1}" -f $Name, $Present) $level
}
Write-Summary "git"           (Test-CommandExists "git")
Write-Summary "gh"            (Test-CommandExists "gh")
Write-Summary "claude (code)" (Test-CommandExists "claude")
# Claude Desktop is allowed to be a manual handoff, so its absence is a WARN.
Write-Summary "Claude Desktop" (Test-ClaudeDesktopInstalled) "WARN"

Write-Log "OUTSTANDING MANUAL HANDOFFS (by design - never automated):" "MANUAL"
Write-Log "  1. Windows activation (this tool does not distribute licenses)." "MANUAL"
Write-Log "  2. Sign in to Claude Desktop  (claude.ai subscription)." "MANUAL"
Write-Log "  3. Sign in to Claude Code     (run 'claude', authenticate by hand)." "MANUAL"
Write-Log "  4. Enable computer-use in Claude Desktop." "MANUAL"

if ($failures.Count -gt 0) {
    # Hard failure: a REQUIRED CLI (git/gh/claude-code) is missing. Exit non-zero
    # so the `provision-tooling` step is reported as failed and is retried /
    # surfaced, rather than the golden image being finalized incomplete.
    $msg = "Provisioning incomplete. Missing required tools: " + ($failures -join ", ")
    Write-Log $msg "ERROR"
    throw $msg
}

Write-Log "Provisioning completed successfully (manual handoffs may remain)." "OK"
exit 0
