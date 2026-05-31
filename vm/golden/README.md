# ClaudeVM Golden Image

This directory documents how the **golden parent VHDX** is built. Every worker
VM is a **Hyper-V differencing disk** layered on top of this single golden
parent, so the toolchain is installed **once** and shared (copy-on-write) by the
whole fleet. Worker VMs are created fast and stay isolated: each worker writes
only to its own diff disk and operates on its own git branch (`fleet/worker-N`).

The golden image is produced by the Kotlin workflow with id **`golden-image`**,
whose steps are (canonical ids, in order):

| Step id             | What it does                                                        | Human needed? |
|---------------------|--------------------------------------------------------------------|---------------|
| `preflight`         | Check Hyper-V present, admin rights, disk space, backend reachable. | no            |
| `ensure-workdir`    | Create the VM/VHDX working directory on the host.                   | no            |
| `create-golden-vm`  | Create a **Gen2** VM + a fresh OS VHDX; attach Windows ISO.         | no            |
| `install-windows`   | Run Windows Setup (optionally with `autounattend.xml`).            | **YES**       |
| `wait-guest-ready`  | Poll until PowerShell Direct answers inside the guest.              | no (waits)    |
| `provision-tooling` | Run `vm/provision/setup.ps1` over PowerShell Direct.               | partial\*     |
| `finalize-golden`   | Stop the VM, (optionally) checkpoint, mark it the golden parent.    | no            |

\* `provision-tooling` installs git, gh, Claude Code, and (best-effort) Claude
Desktop automatically. **Signing into Claude Desktop / Claude Code and enabling
computer-use are deliberate MANUAL handoffs** (see below).

> This tool **does not distribute Windows licenses**. You must supply your own
> legally-licensed Windows media and a valid product key, and you are
> responsible for activation.

---

## End-to-end build

> All host commands are **Hyper-V PowerShell cmdlets** and must run in an
> **elevated** PowerShell on a Windows host with the Hyper-V role enabled.
> The orchestration normally runs these for you via `HyperVBackend`; the manual
> equivalents below are for understanding / debugging.

### 0. Host prerequisites (`preflight`)
- Windows 10/11 **Pro/Enterprise/Education** or Windows Server with the
  **Hyper-V** role (`Get-WindowsOptionalFeature -Online -FeatureName Microsoft-Hyper-V`).
  - On **Windows Home**, Hyper-V is unavailable - use the **VirtualBox**
    fallback backend (`VirtualBoxBackend`). The provisioning script and answer
    file in this folder still apply; only the host VM commands differ.
- An **external or internal virtual switch** for guest networking
  (`Get-VMSwitch`). Internet access is required so the guest can install tooling
  and so the human can sign in to claude.ai and GitHub.
- Enough free disk for the golden VHDX plus N differencing disks.
- Your **Windows installation ISO**.

### 1. Working directory (`ensure-workdir`)
A host directory (configurable) holds the golden VHDX, per-worker diff disks,
and the workflow state file (`<stateDir>/state.json`). Created idempotently.

### 2. Create the golden VM (`create-golden-vm`)
Create a **Generation 2** VM (UEFI). Gen2 is required so that **PowerShell
Direct** (host -> guest over the VMBus, no network) works for provisioning:

```powershell
$vm   = "claudevm-golden"
$vhd  = "D:\ClaudeVM\golden\golden.vhdx"
$iso  = "D:\iso\Windows11.iso"

New-VHD -Path $vhd -SizeBytes 80GB -Dynamic
New-VM  -Name $vm -Generation 2 -MemoryStartupBytes 6GB -VHDPath $vhd -SwitchName "Default Switch"
Set-VM  -Name $vm -ProcessorCount 4 -DynamicMemory -MemoryMinimumBytes 2GB -MemoryMaximumBytes 8GB

# Attach the Windows install ISO and put the DVD first in the boot order.
Add-VMDvdDrive -VMName $vm -Path $iso
$dvd = Get-VMDvdDrive -VMName $vm
Set-VMFirmware -VMName $vm -FirstBootDevice $dvd

# Gen2 needs Secure Boot configured for a Windows guest (or disabled for some media).
Set-VMFirmware -VMName $vm -EnableSecureBoot On -SecureBootTemplate "MicrosoftWindows"

# Enable the Guest Service Interface (helps file copy / integration).
Enable-VMIntegrationService -VMName $vm -Name "Guest Service Interface"
```

To drive Setup unattended, inject `autounattend.xml` (see
[`autounattend.xml.sample`](./autounattend.xml.sample)). Windows Setup looks for
a file literally named `autounattend.xml` at the **root of removable media**
(e.g. a small secondary ISO/VHD or a FAT32 disk attached to the VM). Copy the
sample, fill in the placeholders, rename it to `autounattend.xml`, and attach it.

### 3. Install Windows (`install-windows`) - **MANUAL HANDOFF**
Start the VM and connect to its console:

```powershell
Start-VM -Name $vm
vmconnect.exe localhost $vm    # graphical console
```

- **With** a valid `autounattend.xml`: Setup runs hands-off, creates the local
  admin account `claude`, enables Remote Desktop, and reboots to the desktop.
- **Without** it: complete Windows Setup **by hand** (region, account named
  `claude`, etc.).

**The workflow cannot and must not click through Windows Setup or activation.**
The `install-windows` step detects completion via `isSatisfied` (PowerShell
Direct begins to answer). If it does not complete, the workflow surfaces a clear
manual-handoff message and stops - it will **not** loop forever.

> **Activation:** enter your own product key and activate Windows yourself.
> ClaudeVM never supplies keys.

### 4. Wait for the guest (`wait-guest-ready`)
The workflow polls **PowerShell Direct** until the guest answers:

```powershell
# Throwaway SANDBOX admin password - held in memory by the host only, NEVER
# logged or persisted. NOT a Claude/GitHub credential.
$cred = Get-Credential claude
Invoke-Command -VMName $vm -Credential $cred -ScriptBlock { $env:COMPUTERNAME }
```

### 5. Provision tooling (`provision-tooling`)
The workflow copies and runs [`../provision/setup.ps1`](../provision/setup.ps1)
inside the guest over PowerShell Direct:

```powershell
Invoke-Command -VMName $vm -Credential $cred -FilePath ..\provision\setup.ps1
```

`setup.ps1` is **idempotent and verbose**. It:
- installs **git**, **GitHub CLI (gh)**, **Claude Code**, and **Claude Desktop**
  (winget first, Chocolatey fallback; Claude Desktop falls back to the official
  installer, then to a printed MANUAL step if no silent flag works);
- configures git's `user.name`/`user.email` (optional) and a **credential
  helper that reads `GH_TOKEN` from the environment at runtime** - no token is
  ever hardcoded or persisted.

It does **not** sign anyone in. See the constraints section.

### 6. Finalize (`finalize-golden`)
Cleanly shut the VM down, detach the install ISO, optionally take a baseline
checkpoint, and mark this VHDX as the **golden parent**. From here, each worker
VM gets a differencing child:

```powershell
Stop-VM -Name $vm -Force
Get-VMDvdDrive -VMName $vm | Remove-VMDvdDrive       # detach install media

# Each worker's OS disk is a diff child of the golden parent (copy-on-write):
New-VHD -Path "D:\ClaudeVM\workers\worker-1.vhdx" -ParentPath $vhd -Differencing
```

> **Do not boot the golden parent again after workers exist.** Booting a parent
> while differencing children reference it can invalidate the children. Treat
> the finalized golden VHDX as read-only; iterate by creating a new golden.

---

## The sysprep tradeoff (and our choice)

`sysprep /generalize` strips machine-specific identity from the image - most
importantly it resets the **machine SID** and removes the OOBE/computer name, so
every VM cloned from the image gets a **unique SID** on first boot.

**Pros of sysprep:**
- Avoids **SID collisions** between clones.
- Required/expected when machines join a **domain**, use WSUS, or any system
  that keys off the machine SID.

**Cons of sysprep:**
- **Generalize wipes the user profile and forces OOBE** on next boot - which
  means it would also wipe any **Claude Desktop / Claude Code sign-in** baked
  into the image, forcing the human to sign in again on every worker.
- It is slower and more fragile to automate.

**Our choice: SKIP sysprep for the fleet.** The workers are **isolated,
non-domain, throwaway sandboxes** on a private/NAT switch. In that setting
**duplicate SIDs are practically harmless** (the long-standing guidance is that
SID uniqueness matters for domain/WSUS scenarios, not for isolated standalone
boxes). Skipping sysprep also lets a human sign into Claude **once in the
golden image** and have every differencing worker inherit that session, which is
exactly what we want.

> If your environment **does** require unique SIDs (e.g. you later domain-join
> the workers), run `sysprep /generalize /oobe /shutdown` as the final golden
> step instead of `finalize-golden`'s plain shutdown - and accept that the human
> must then sign into Claude inside **each** worker after first boot.

---

## MANUAL handoffs (never automated - by ToS/design)

These steps require a human inside the VM. The workflow **detects** their
completion via cheap `isSatisfied` probes where it can; otherwise it prints a
clear handoff message and stops. It never tries to script around them.

1. **Windows installation & activation** - supply your own media/key; ClaudeVM
   does not distribute Windows licenses.
2. **Sign in to Claude Desktop** - launch Claude Desktop, sign in with your
   **claude.ai subscription** (this is what provides computer-use; it is **not**
   the API and does **not** work via Bedrock/Vertex/Foundry).
3. **Sign in to Claude Code** - run `claude` once and authenticate **by hand**.
4. **Enable computer-use in Claude Desktop** - toggle it on in settings.

### Why these are never automated
- We **never** capture, store, log, or inject Claude subscription **OAuth
  tokens**. Sign-in is performed by the human, by hand, every time.
- We **never** require or read an `ANTHROPIC_API_KEY`. computer-use comes from
  the Claude Desktop subscription, not the API.
- GitHub auth uses a credential helper that reads **`GH_TOKEN` from the
  environment at runtime**; no token is ever hardcoded or persisted.
- The guest local-admin password (account `claude`) is a **throwaway sandbox**
  credential held **in memory only** - never logged, never persisted, and never
  a Claude/GitHub credential.

---

## Usage / cost warnings

- Headless coding in workers runs via **`claude -p "<task>"`** on the
  subscription. **NUANCE:** `claude -p` **currently consumes interactive usage
  limits**; **from 2026-06-15 it draws from a separate monthly "Agent SDK"
  credit** instead. Plan fleet throughput around whichever applies.
- Running **>= 3 workers on a single subscription** is resource-heavy and sits
  near the edge of normal **individual** use. It is **not** an always-on or
  business workload - treat it as occasional, hands-on fleet runs.
