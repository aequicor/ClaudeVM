# ClaudeVM

ClaudeVM is a **Windows-only Kotlin desktop GUI** (Compose Multiplatform for Desktop —
**no CLI**) that deploys and manages a fleet of isolated **Hyper-V Windows VMs**, each
running a full graphical desktop with **Claude Code**, **Claude Desktop**, **git** and
**gh**. All workers operate on **one project in parallel**, each on its own git branch
`fleet/worker-N`, fully isolated from one another and from the host. The host machine is
left untouched.

You build one **golden** Windows image, then clone a fleet (**3 or more** workers) from it
using fast **differencing disks**, hand each worker a branch, and dispatch **headless**
coding tasks to every worker at once via the non-interactive `claude -p "<task>"`. When the
workers finish you compare their branches and open PRs.

---

## Architecture

```
  ┌──────────────────────────────────────────────────────────────────────────┐
  │ HOST: Windows Pro / Enterprise / Education (UNTOUCHED — host desktop only) │
  │                                                                            │
  │   ┌────────────────────────┐                                              │
  │   │  Compose Desktop GUI    │  :app  (Onboarding · Dashboard · Golden ·   │
  │   │  (single window)        │         Tasks · Logs · Results)             │
  │   └───────────┬────────────┘                                              │
  │               │ depends only on FleetController interface                 │
  │   ┌───────────▼────────────┐   ┌───────────────────────────────────┐     │
  │   │  FleetManager           │──▶│  WorkflowRunner (idempotent,       │     │
  │   │  (FleetController impl)  │   │  resumable; .claude-vm/state.json) │     │
  │   └───────────┬────────────┘   └───────────────────────────────────┘     │
  │               │ VmBackend abstraction                                     │
  │   ┌───────────▼────────────┐                                              │
  │   │  HyperVBackend          │  PowerShell cmdlets + PowerShell Direct     │
  │   │  (VirtualBoxBackend     │  (guest exec needs NO guest network)        │
  │   │   = Win-Home fallback)  │                                             │
  │   └───────────┬────────────┘                                              │
  │               │                                                            │
  │       ┌───────▼────────────────────── Hyper-V ──────────────────────┐     │
  │       │                                                              │     │
  │       │   golden.vhdx  (PARENT, READ-ONLY after finalize)            │     │
  │       │        │  differencing children (copy-on-write)              │     │
  │       │        ├──────────────┬──────────────┬──────────────┐        │     │
  │       │        ▼              ▼              ▼              ▼        │     │
  │       │   ┌─────────┐    ┌─────────┐    ┌─────────┐    ┌─────────┐   │     │
  │       │   │worker-1 │    │worker-2 │    │worker-3 │    │worker-N │   │     │
  │       │   │disk.vhdx│    │disk.vhdx│    │disk.vhdx│    │disk.vhdx│   │     │
  │       │   │ branch  │    │ branch  │    │ branch  │    │ branch  │   │     │
  │       │   │fleet/   │    │fleet/   │    │fleet/   │    │fleet/   │   │     │
  │       │   │worker-1 │    │worker-2 │    │worker-3 │    │worker-N │   │     │
  │       │   └────┬────┘    └────┬────┘    └────┬────┘    └────┬────┘   │     │
  │       │        │ each = isolated Windows desktop, own checkpoint     │     │
  │       └────────┼──────────────┼──────────────┼──────────────┼───────┘     │
  │                ▼              ▼              ▼              ▼               │
  │         Worker desktop access via RDP / Hyper-V console (manual sign-in)   │
  └──────────────────────────────────────────────────────────────────────────┘
```

* The Compose layer talks **only** to the `FleetController` interface (via `FleetViewModel`);
  `FleetManager` wires it to a `VmBackend` + `WorkflowRunner`.
* Each worker is a **differencing child** of the single golden parent VHDX, so clones are
  near-instant and space-efficient, and the parent is never written to after finalize.
* Workers are fully isolated: separate VMs, separate disks, separate branches
  (`fleet/worker-N`). You reach a worker's desktop manually over **RDP** or the **Hyper-V
  console** — that is where the human signs into Claude.

---

## Why a Windows guest, and why Hyper-V

**Why Windows guests.** Claude Desktop has **no Linux build**, and computer-use is a
Claude Desktop subscription feature. To run a full graphical desktop with Claude Desktop +
Claude Code, the guest must be Windows.

**Why Hyper-V.** It is the **native** Windows hypervisor, so it gives us:
* **Differencing disks** — copy-on-write children of a golden parent, for fast,
  space-efficient fleet clones.
* **Checkpoints** — instant per-worker snapshots and rollback.
* **PowerShell Direct** — run commands inside a guest with **no guest networking**, which
  keeps isolated workers manageable.

**Editions.** Hyper-V requires **Windows Pro, Enterprise, or Education**. On **Windows
Home**, ClaudeVM falls back to **VirtualBox** (`BackendKind.VIRTUALBOX`).

> ⚠️ **Coexistence conflict.** Hyper-V and VirtualBox do not share the virtualization
> stack cleanly. With Hyper-V (or any Windows hypervisor platform feature, e.g. WSL2 /
> memory integrity) enabled, VirtualBox may run slowly or refuse to start hardware
> virtualization. Pick one backend per host; do not expect both to run well side by side.

**VT-x / SLAT.** Any backend needs hardware virtualization (**Intel VT-x / AMD-V**) and
**SLAT** (Second Level Address Translation). These are verified in **`preflight`** before
anything is built; if VT-x is disabled in BIOS/UEFI or SLAT is missing, preflight fails
with remediation guidance.

---

## Module layout

Two Gradle modules — **explicitly no `:cli` module** (this is a GUI-only product):

| Module  | What it is                          | Notes                                            |
| ------- | ----------------------------------- | ------------------------------------------------ |
| `:core` | Pure JVM orchestration library      | **No Compose.** Models, workflow engine, `VmBackend` (Hyper-V / VirtualBox), `FleetManager`, config store. |
| `:app`  | Compose Multiplatform Desktop GUI   | Single-window shell; depends on `:core` through the `FleetController` interface only. |

Package roots: `dev.claudevm.core.*` and `dev.claudevm.app.*`.

---

## Build & run

The toolchain is **already configured** (Kotlin 2.3.0, Compose Multiplatform 1.9.0,
Gradle 9.2.0, JDK 25 via JBR). Point `JAVA_HOME` at the JBR 25 runtime, then use Gradle.

```bash
# 1. Use the JetBrains Runtime 25 (JBR) — required.
export JAVA_HOME="/Users/kruz18/Library/Java/JavaVirtualMachines/jbr-25.0.3/Contents/Home"

# 2. Run the desktop app.
./gradlew :app:run

# 3. Package native installers (run these ON Windows for .msi/.exe artifacts).
./gradlew :app:packageMsi     # produces an .msi installer
./gradlew :app:packageExe     # produces an .exe installer
```

`packageMsi` / `packageExe` emit `.msi` / `.exe` artifacts under the `:app` build output.
Native Windows installers must be built on Windows.

> ℹ️ **Bleeding-edge toolchain.** Kotlin **2.3.0** / Compose Multiplatform **1.9.0** /
> Gradle **9.2** / JDK **25** are all very recent. If the Compose Gradle plugin warns that
> it has not been tested against Kotlin 2.3.0, **bump the Compose Multiplatform version** to
> the first release that lists Kotlin 2.3.0 as supported (or set the documented
> "suppress Kotlin version check" flag) — do not downgrade Kotlin.

---

## Usage flow

1. **Onboarding & preflight.** Configure the fleet (backend, golden VHDX path, project
   repo URL, base branch, fleet size, per-worker CPU/RAM/disk, network mode, work dir).
   Run **preflight** — it checks the backend, VT-x/SLAT, disk space and the work dir. The
   fleet size must be **≥ 3** (`FleetConfig.MIN_FLEET_SIZE`); the UI rejects anything
   smaller.
2. **Build the golden image** (`golden-image` workflow). This includes **manual** steps you
   perform in the Hyper-V console: **install/activate Windows**, then **sign into Claude
   Desktop and Claude Code by hand** and **enable the computer-use toggle**. ClaudeVM
   detects completion and never automates around these handoffs.
3. **Create the fleet** (`worker-<index>` workflows, one per worker). Each worker gets a
   differencing disk, boots, and checks out `fleet/worker-N`.
4. **Assign & run headless tasks** (`task-worker-<index>` workflows). Broadcast a prompt to
   all workers or target one; each runs `claude -p "<task>"` and optionally commits & pushes
   its branch.
5. **Compare branches / open PRs.** The Results screen shows each worker's last commit and a
   compare/PR URL to review and merge.

The GUI screens map to these phases: **Onboarding · Dashboard · Golden image · Tasks ·
Logs · Results**.

---

## Authentication, ToS & limits

> These are **warnings and operating constraints, not blockers**. ClaudeVM is built to
> respect Anthropic's Terms of Service and your subscription. Read this section before
> running a fleet.

* **No `ANTHROPIC_API_KEY`, ever.** ClaudeVM never requires, reads, or sets an Anthropic API
  key. All Claude usage runs on **your Claude subscription** (claude.ai) inside the guest.
* **computer-use is the subscription feature, not the API tool.** computer-use comes from
  **Claude Desktop** via your subscription. It does **not** work through the API computer-use
  tool, and it does **not** work via Bedrock / Vertex / Foundry.
* **The tool never touches your subscription OAuth tokens.** ClaudeVM never captures, stores,
  logs, or programmatically injects Claude subscription OAuth tokens. **You sign into Claude
  Desktop and Claude Code by hand inside each VM.** That login is deliberately **not**
  automated.
* **git auth comes from the environment.** `git` uses a credential helper that reads
  **`GH_TOKEN` from the environment at runtime**. Tokens are **never** hardcoded, and
  **secrets are never persisted** to config or committed to git. (The config store is
  designed to hold no secret fields.)
* **The guest admin password is a throwaway sandbox account.** Each guest's local-admin
  credential is a disposable **sandbox** account inside the disposable VM — **not** a Claude
  or GitHub credential. It is held **in memory only** for the session and is never logged or
  persisted.
* **A fleet strains individual limits.** Running **≥ 3 workers** on a single subscription is
  resource-heavy and sits **near the edge of normal individual use**. This is **not** an
  always-on or business scenario; treat it as occasional, attended use.
* **`claude -p` and limits (changes 2026-06-15).** The non-interactive `claude -p` currently
  **consumes your interactive subscription limits**. **From 2026-06-15** it instead draws
  from a **separate monthly Agent SDK credit**. Plan fleet runs accordingly.

---

## Security & isolation

* **Kernel-level VM isolation bounds damage to the host.** Each worker runs in its own
  Hyper-V VM with its own disk, so a misbehaving agent's blast radius is contained to that
  disposable guest — the host stays untouched.
* **The network is NOT isolated by default.** VM isolation protects the *host*, not the
  outside world. With a token present (e.g. `GH_TOKEN` in the guest environment), an agent can
  still reach external services over the network. The default network mode is **NAT**
  (internet via the host switch; workers cannot see each other). For tighter control, use the
  **`RESTRICTED_OUTBOUND`** network mode, which keeps NAT but adds a host-firewall
  **allow-list** for git/gh and the Anthropic endpoints only.
* **Checkpoints give instant rollback.** Per-worker Hyper-V checkpoints let you snapshot a
  known-good state and roll back instantly if a task corrupts a worker.

---

## Acceptance criteria

- [ ] Windows-only **desktop GUI** (Compose for Desktop); **no CLI**.
- [ ] Manages a fleet of **≥ 3** isolated Hyper-V Windows VMs (`MIN_FLEET_SIZE = 3`).
- [ ] One **golden VHDX**; workers are **differencing children** of it; the parent is never
      modified after finalize.
- [ ] Each worker is a full **graphical desktop** with Claude Code, Claude Desktop, git, gh.
- [ ] Each worker works the **same project** on its **own branch** `fleet/worker-N`, isolated.
- [ ] The **host is untouched**; worker desktops reached via **RDP / Hyper-V console**.
- [ ] **VirtualBox fallback** on Windows Home, with the coexistence-conflict warning surfaced.
- [ ] **Preflight** verifies backend availability and **VT-x / SLAT**.
- [ ] Workflows are **idempotent, resumable, observable**; **manual** handoffs (Windows
      install/activation, Claude login, computer-use toggle, destructive confirms) are detected
      via `isSatisfied`, never automated around, and never loop forever.
- [ ] Headless tasks run via `claude -p "<task>"` on the **subscription** (no API key).
- [ ] **No** `ANTHROPIC_API_KEY`; **no** capture/store/injection of subscription OAuth tokens;
      `GH_TOKEN` read from the **environment**; **no secrets** persisted to config or git.
- [ ] Results view exposes per-worker **branch / commit / compare-or-PR** links.

## Out of scope

* **No CLI** — GUI only (no `:cli` module).
* **No API computer-use and no `ANTHROPIC_API_KEY`** — computer-use is the Claude Desktop
  subscription feature only.
* **No wrapping/automation of subscription OAuth tokens** — humans sign in by hand inside
  each VM.
* **No Windows license distribution** — you bring and activate your own Windows media.
* **Not always-on / not a server** — this is attended, occasional individual use, not a
  business or 24/7 workload.
* **macOS backend** — left for later behind the `VmBackend` abstraction; the v1 target is
  Hyper-V, with VirtualBox as the Windows-Home fallback.
