# Hardened Offline Translator Orchestrator Handoff

Version 1.0 · prepared 2026-11-29 · implementation status: planned

## 1. Mission and authority

Build and maintain a security-focused downstream fork of DavidVentura/offline-translator for private, on-device translation of text, including one message explicitly selected in Collie. Keep Collie small and preserve the separate Android application boundary. Make the downstream changes easy to identify, test, update, and retire when upstream supplies equivalent fixes.

The intended outcome is a usable translator with specific tested properties and a sustainable update procedure. The name “Hardened Offline Translator” is a working description, not a claim of certification or a final public brand.

The user has requested this complete development handoff. This packet records design decisions and planned work; it does not claim that a fork has been created, a vulnerability has been reproduced on a device, a release has been tested, or software has been published. An execution agent must obtain its authority from the live implementation request and environment. The packet does not independently authorize GitHub posts, repository creation, signing-key operations, publication, or changes to someone else's application. Once implementation is authorized, carry out ordinary reversible work without repeatedly asking for permission.

### The exact product we are making

The first release is a separately installed Android **text translator**, with its own application ID, signing identity, UID, private storage, model manager, and accessible user interface. The user selects text, chooses translation, and sees a local translation. The model files are approved and verified before any model parser or inference engine consumes them. Missing models lead to an explicit setup flow, never a hidden download or remote translation fallback.

For the first Collie integration, the proposed default is an **explicit, read-only Android activity intent** to the selected, verified translator component. The translator shows its own result screen. This follows the direction of Collie's discussion without inventing an existing consumer API. Collie must preserve the original message and must not send, edit, or persist a translated copy automatically. A fresh inspection of Collie is required before implementing the adapter.

An authenticated, versioned Binder API for an inline Collie result is a **later conditional track**. It becomes active when there is an agreed consumer need and contract. The existing unrestricted upstream AIDL service is disabled in the first hardened shipping profile. The detailed later Binder specification is provided so agents do not improvise authentication, ownership, timeouts, or cancellation when that work begins.

This choice is intentional: a secure user-visible translation flow can ship before maintaining an additional background protocol. The internal gateway, bounded scheduler, verified-model handles, and privacy lifecycle are built first and are reused if Binder is subsequently enabled.

### Nonnegotiable outcomes

1. Translation requests do not cause network activity, URL navigation, remote inference, model acquisition, telemetry, or HTTP serving.
2. Imported text and translations do not enter application logs, persistent history, saved state, notifications, diagnostic exports, or backups.
3. The shipping profile has a reviewed, minimal set of reachable capabilities. Disabled background translation cannot be reached through an old service or another entry point.
4. Only approved model bytes in private, verified, immutable generations reach the engine.
5. Requests, outputs, queues, model residency, and installation resource use have explicit bounds and failure behavior.
6. The fork builds from exact recorded sources and dependencies; native binaries are traceable to the selected source graph.
7. Upstream history is preserved. Every recurring downstream hook has an owner, a contract, and a verification route.
8. An actual upstream merge rehearsal passes before the initial release is called maintainable and before the cosmetic theme track starts.

## 2. Evidence baseline and changes since the earlier advice

The source review snapshot is dated 2026-11-29. Refresh all movable references at execution time and record the chosen immutable commits before making changes.

| Component | Reviewed source | Meaning |
| --- | --- | --- |
| offline-translator stable | `v0.8.7`, `e7716c6859e3d90b8883c667c1a3cfeef407df08` | Proposed initial implementation baseline, subject to the baseline review |
| offline-translator master | `210261853a5d8a35bbceb08e83591a53a1a03756` | Source reviewed for the current findings; not identical to stable |
| translator-rs runtime | `b0407afbb09501764635576ad568f27260489470` | Runtime native dependency in the reviewed master lockfile; re-resolve if starting at stable |
| translator-convert dependency | `27f5d691d5e5ed158227d8e1deeec271c70c5f3d` | Separate converter dependency graph in reviewed master |
| Collie Android | `462e609cacb270e01059915cfb3836fb5d8b9bd6` | Includes soft-fork guardrails PR #321 |
| Collie release engineering | `3384d407e060ab4fde3b0eadbb8dcc6893ddbd80` | Current documented upstream merge cycle |

Do not populate a stable-based build record with the master branch's dependency pins. Each record must describe the source actually used.

**Correction to the previous maintenance advice:** Collie now uses real Git merges to preserve upstream ancestry. The older signed tag-to-tag diff import procedure and patch composer are historical. Its November 29 guardrails recommend small hooks, isolated resources, explicit removals, and semantic review of updates. Adopt those principles. Do not copy the retired composer or the migration-only ancestry-joining procedure into this new fork. [Sources: S-CYCLE, S-SOFTFORK, S-ARCHIVE in SOURCES.json.]

Some Collie conventions are currently documented more strongly than they are enforced: hotspot warnings are advisory, and the ordinary layer checker does not enforce every lane convention. This fork must explicitly choose and configure its required gates. Copying a workflow file does not make its jobs required in repository rules.

Discussion #56 still describes proposed translation functionality at this snapshot. It asks for per-message on-device translation, batching, and low-resource-phone support, initially into English from Spanish, French, German, Swedish, Danish, and Norwegian. The latest maintainer response proposes third-party intents and app isolation; it specifies neither an exact Android intent contract nor an implemented Binder API. Transcription in the linked discussion is a separate product feature. [S-DISCUSSION, S-DISCUSSION-REPLY.]

### Findings to revalidate, not convert into unsupported exploit claims

| Evidence from the reviewed source | Required response | Qualification |
| --- | --- | --- |
| AIDL success and editable intent return paths log translated text | Remove sensitive logging and inspect all Kotlin/Rust/native diagnostics | Ordinary apps cannot universally read logcat; diagnostic and privileged access still matter |
| URL-shaped shared text can route into BrowserActivity | Make every supported text entry point literal-text-only | This is an unwanted network/navigation path, not proof of routine remote inference |
| Exported AIDL has no caller authorization or admission limits | Disable it for first shipping profile; use the shared gateway if a replacement API is added | The current interface is not an arbitrary history-reading API |
| Catalog/install paths and model bytes lack the proposed authentication and complete bounds | Trusted model policy, shared path rules, quarantine, immutable generations | Malicious catalog/model control is a precondition; this review did not demonstrate remote code execution |
| Optional HTTP server is unauthenticated when enabled | Exclude it from the hardened shipping profile and verify absence/reachability | It is disabled by default upstream; localhost is the default bind setting |
| Three Cargo roots and incomplete lockfile task inputs | Pin and record each graph; locked builds; lock-only invalidation test | A lockfile records versions; it does not audit their safety |

FND-01 must classify each item as reproduced, source-confirmed, superseded, or unresolved against the implementation baseline. Use synthetic fixtures. Do not use real private messages in development evidence.

## 3. Scope, defaults, and exclusions

The following are **planning defaults**, chosen to make the requested product concrete. They are not facts about a completed fork. Change them only through a recorded architecture decision that states effects on security, user behavior, testing, and upstream maintenance.

| Area | First release default | Deferred work |
| --- | --- | --- |
| Translation unit | One explicitly selected text/message at a time | Explicit bounded batch selection; no background conversation harvesting |
| Collie transport | Explicit read-only intent to a verified component; result in translator UI | Authenticated versioned Binder and inline result |
| Translation network behavior | No network side effects; installed approved model required | None: remote fallback remains outside product scope |
| Model setup | User-initiated HTTPS download or verified file import; APK-bundled approval policy | Independently signed catalog updates after a demonstrated need |
| Model storage | Private immutable generations; approved assets only | Descriptor-based isolated worker |
| UI | Functional accessible text/settings/model screens, clear identity and security state | Theme customization and visual refinements |
| Other upstream features | Browser, HTTP server, overlays, accessibility service, capture, OCR, documents, TTS, transcription and external model paths unavailable in the shipping profile | Individually scoped features only after their own review |
| Native graph | Preserve current architecture where needed; remove unnecessary features only with build and reachability evidence | More extensive native feature decomposition |
| Supported languages | First prove one approved pair; then publish an exact tested inventory | Expand toward es/fr/de/sv/da/no → en as approved models and device budgets permit |
| Android support | Preserve upstream minimum API 23 unless evidence justifies a documented change; test old and current API behavior | No silent support drop to simplify signing APIs |
| ABIs | Declare a precise release matrix during groundwork; arm64 physical device and x86_64 emulator are initial development targets | armv7/x86 support only when built and tested; never inferred from a Gradle map |

No full upstream feature-parity promise is made. Retaining inactive source files can reduce update conflicts, but it does not prove that code is absent from the APK or unreachable. The capability inventory distinguishes **source retained**, **component unavailable**, **runtime path unreachable**, and **binary dependency absent**. Each claim needs its own evidence.

An Internet-capable APK used to download models still has Internet permission during inference. V1 promises the tested application behavior “translation performs no network operations,” not operating-system-enforced inability to transmit. A no-Internet-permission import-only APK or a properly isolated worker is a separate assurance milestone. A normal `:engine` process is not a separate permission boundary. [S-ANDROID-SERVICE.]

### Required first-release user journey

1. Install the distinct translator app; it must coexist with upstream without sharing data or signing identity.
2. Open the model manager and explicitly install an approved model. Show download/installed size, language pair, progress, and clear verification failures without exposing file-path internals unnecessarily.
3. Enable/select the provider in Collie after verifying package, signer, component and advertised behavior. If Collie does not yet have the feature, implement a small isolated adapter under its own authorized workstream.
4. Select one message and choose Translate. Transfer only text, a supported source-language hint when available, and target language. Do not transfer sender, conversation identifiers, keys, surrounding messages, or attachments.
5. Show the translator's protected read-only result screen. URL-looking content stays text; it never navigates. For an unknown activity caller, require a visible translation action before expensive work if trusted user initiation cannot be established.
6. Closing returns to Collie. The original remains intact, no replacement text is returned, no message is sent, and the translator clears the imported session according to the defined lifecycle.
7. Missing model, unsupported language, overload, cancellation, provider failure, or process restart produces a safe bounded outcome and leaves Collie usable.

The user-visible activity can survive independently of Collie's message deletion events. V1 therefore cannot promise immediate revocation of an already displayed external translation when an original message is deleted. The initial Collie adapter excludes disappearing and view-once content entirely. Ordinary messages use the short translator-session lifetime; a later deletion after dispatch cannot revoke a one-shot activity without a stronger lifecycle-aware consumer contract. Collie's adapter must apply this policy and document the limitation; it cannot be fixed by inventing a conversation ID in the protocol.

## 4. Threat model and precise guarantees

Protect message confidentiality, original-message integrity, model and filesystem integrity, bounded availability on small devices, and source/release provenance. Consider malicious local apps, malformed or enormous text, hostile remote catalog responses, modified model files, interrupted installs, accidental logging, stale callbacks, compromised dependencies, and security behavior lost during upstream updates.

The baseline does not claim protection against root, a fully compromised Android OS, arbitrary code execution under the translator's own UID, an already compromised approved Collie app, or the user's input method and external clipboard history. These are limits to stated guarantees, not reasons to abandon useful controls.

| Boundary | Mechanism | What it establishes |
| --- | --- | --- |
| Collie private data → translator | Separate APK/UID plus intentionally minimal text transfer | Translator does not receive Collie DB/keys merely to translate text |
| External input → translation | Literal-text intent adapter and shared gateway | Type, size, language, lifecycle and scheduling policy apply before inference |
| Downloader/importer → native parser | Bundled approved manifest, quarantine verification, immutable-generation handle | Only approved complete files can become normal inference inputs |
| Source tree → packaged APK | Exact dependency graph, clean build, final manifest/binary inspection | Evidence connects source and declared capabilities to candidate |
| Upstream update → downstream policy | Named seams, tests, review and rehearsal | Updates are checked for preservation of behavior |
| Fork-owned package → upstream code | Small adapter/hook | Maintenance separation only; it is not an Android sandbox |

The authoritative detailed security contract is SECURITY_AND_IPC_SPEC.md. Its S-01…S-11 identifiers are used in tasks and evidence. Binder-specific parts of S-03, S-04 and S-06 apply when that later API exists; first release must prove that the disabled background API has no alternate accessible route.

Additional cross-workstream invariants:

| ID | Property |
| --- | --- |
| M-01 | Approval comes from reviewed bundled policy or a later authenticated trust root; the download host cannot authorize arbitrary new bytes |
| M-02 | Every path-bearing installation, deletion, replacement, migration and import operation is confined to owned storage |
| M-03 | Activation selects a complete approved generation; active requests never mix generations; leased files cannot be removed |
| M-04 | All retained asset types pass the same trust path; legacy/external assets are reverified, reinstalled or unavailable |
| B-01 | All consuming native roots use exact locked reviewed dependencies and correct build invalidation |
| B-02 | Final APK profile, permissions, components, native dependencies, ABIs and signer match the release record |
| B-03 | Untrusted PR execution cannot access production signing/publication credentials |
| U-01 | Published history is append-only and upstream changes arrive through reviewed real merges |
| U-02 | Each active seam has an owner, contract, evidence, reviewed revision and retirement condition |
| U-03 | A representative real update preserves required invariants and catches a deliberate representative regression |

## 5. Architecture and merge seams

Keep the existing source tree and package namespace largely intact. Give the fork a distinct **applicationId**, label and provider identities without a wholesale rename of `dev.davidv.translator`. Android application identity and source namespace serve different purposes. Test manifest resolution and all generated authorities after the change. Resolve a final public package ID and release signer before production; a clearly distinct development identity is enough to proceed locally.

Introduce one hardened build profile/source set and a small fork-owned implementation package. `app/src/hardened/` and `dev.davidv.translator.hardening` below are proposed paths, not existing upstream structures. FND-04 verifies that the chosen Gradle variant wiring works and records exact symbols. Avoid a large dependency-injection framework or module split solely for appearance.

### Direction of dependencies

```mermaid
flowchart TD
    A["Text UI and intent adapter"] --> B["Translation gateway"]
    C["Optional approved Binder adapter"] --> B
    B --> D["Bounded scheduler and engine adapter"]
    D --> E["Existing local native engine"]
    D --> F["Verified generation lease"]
    G["Explicit model manager"] --> H["Quarantine and verification"]
    H --> I["Immutable model store"]
    I --> F
```

Model acquisition never hangs off the translation gateway. The gateway accepts typed text and supported language IDs, not URLs, arbitrary files, raw Intents, or general Android capabilities. Theme code depends on presentation contracts; security and model policy never depend on theme state.

| Seam ID | Upstream touchpoint to verify | Fork-owned behavior | Sole integration owner | Required evidence |
| --- | --- | --- | --- | --- |
| E-01 text entry | ProcessTextActivity, SharedPayload, relevant MainActivity dispatch | Literal-text extraction, read-only default, no URL/file promotion | Platform lead | Intent matrix, malformed extras, URL-shaped text, no replacement |
| E-02 request gate | TranslationCoordinator/TranslationService dispatch | Bounds, supported languages, scheduler, lifecycle | Security lead | Saturation, cancel/timeout, stale result and output tests |
| E-03 engine access | Kotlin/native bindings and model selection | EngineAdapter and verified-generation lease | Native lead | No unchecked loader path; generation interleavings |
| E-04 acquisition | PackInstaller, CatalogRepository, FilePathManager | Approved asset resolution, quarantine, verification, activation | Models lead | Corrupt/archive/path/fault fixtures; prior model remains usable |
| E-05 capabilities | Merged manifest, application initializer, settings/navigation | Hardened profile; legacy AIDL/HTTP/browser/etc unavailable | Platform lead | Final APK component/permission audit and runtime reachability |
| E-06 native build | Three Cargo roots and Gradle build tasks | Exact pins, locked resolution, tracked inputs, graph evidence | Build lead | Clean builds, lock-only invalidation, packaged graph |
| E-07 privacy | Logging/error conversion, session state, backup/window behavior | SafeDiagnostic and SensitiveSession | Privacy lead | Canary logs/storage checks and Android lifecycle tests |
| E-08 Collie | Future selected-message action/provider adapter | Explicit component/signer check and read-only launch | Collie lead | Failure handling, identity change, original intact, lifecycle policy |
| E-09 optional IPC | New versioned service; legacy service stays unavailable | Caller grants, UID capture, ownership, callbacks | Platform + security lead | Two hostile clients, signer rotation, death, timeout tests |
| E-10 appearance | Theme application root and dedicated resources | Semantic tokens; later theme preference | UI lead | Contrast/scale/layout and unchanged security behavior |

A seam is a behavior contract at a real boundary, not a promise that every fix fits in three lines. Aim for small delegating hooks in recurring upstream files. If safe enforcement needs a larger change, explain why, contain it, and test the alternate callers. A tiny hook that can be bypassed is unacceptable.

### Repository ownership

Use the Android fork as the primary project. Keep a native `translator-rs` fork only where actual shared core fixes require it, pin it from the Android consuming roots, and pursue upstreamable fixes independently. Do not fork all lower-level dependencies preemptively. Collie integration is a separate source/review unit tied by the versioned contract and exact tested revision.

Recommended downstream records live in `docs/` and `tooling/`, not scattered across upstream files:

- `docs/product/SCOPE.md` and `docs/security/THREAT_MODEL.md`.
- `docs/contracts/translation-v1.md` and later an independently versioned Binder contract.
- `docs/adr/` for reviewed decisions and superseded alternatives.
- `tooling/upstream/sources.json`, `tooling/upstream/seams.json`, and `tooling/upstream/persistent-removals.json`.
- `tooling/layers.toml` or an equivalently small ownership map.
- `tooling/ci/` focused invariant/profile checks and release evidence generation.
- `docs/release/` exact support matrix, reproducible instructions, limitations and update reports.

Use separate records for upstream discovery, actual merge ancestry, feature ownership and security contracts. Git history remains the authority for which upstream commits are incorporated. A registry is not a second patch composer.

## 6. Organization for an orchestrator of orchestrators

### Logical roles

| Role | Owns decisions and output | May delegate |
| --- | --- | --- |
| L0 chief orchestrator | Scope, dependency graph, shared-path leases, contract versions, milestone gates, final evidence | Bounded domain tasks and independent review |
| L1 foundations/upstream | Exact baseline, normal Git history, seams/removals, worktrees, update rehearsal | Build scaffolding, ownership checks, upgrade analysis |
| L1 Android/security | Input/intent policy, capability profile, session privacy, optional IPC design | Platform, privacy, scheduler and client implementers |
| L1 models/native | Model approval, install/store invariants, native loader/build pins | Downloader, core validator and native build implementers |
| L1 verification/release | Adversarial evidence, supported-device matrix, candidate record and release readiness | Independent reviewers, device testing, artifact inspection |
| L1 product/UI | Functional accessible flow initially; appearance later | Isolated resources, token implementation and UI checks |

These are logical responsibilities, not an instruction to spawn six parents and their children simultaneously. With four live slots, normally run L0, two nonoverlapping implementation lanes, and one reviewer. A domain orchestrator may implement directly. Do not occupy every slot with a parent waiting for children. Serialize shared-file integration and free or reuse idle workers.

### Task dispatch contract

Every dispatched task must name:

1. Its stable TASKS.json ID, selected milestone, exact repository/base commit and required contract version.
2. The live user's authority relevant to the work, and any missing publication/signing scope.
3. Allowed paths, forbidden paths, shared files needing the integrator, and its worktree/branch.
4. Prerequisite tasks and evidence already accepted. “Another agent is probably doing it” is not a satisfied dependency.
5. Expected behavior, invariant IDs, deliverables and objective completion criteria.
6. Tests to run, the environment required, and what must be marked unverified if that environment is missing.
7. Prohibited scope expansion, performance assumptions and compatibility promises.

An implementer returns exact base/head commits or an uncommitted-diff status, changed files, why behavior changed, seam changes, commands and exit statuses, test outcomes/skips, artifact hashes when applicable, remaining risks, upstream delta impact, and a concise recommendation. Never report planned checks as completed checks.

### Integration and review protocol

- Each lane uses its own clean worktree. One owner at a time edits the root Gradle files, manifests, public AIDL/contract files, source/seam registries, release workflows or common initializers.
- Domain agents submit proposed shared-hook changes to that owner rather than racing to edit the same file.
- A contract change invalidates dependent review evidence. Update the contract version, affected tasks and tests before accepting implementations.
- Authors do not approve their own security-sensitive change as an independent review. A reviewer traces callers, trust boundaries, failure paths, final variant behavior and a concrete falsifier for each material claim.
- Merge a focused lane when its dependencies and gates pass. Preserve upstream authors; prefer merge commits for published topic integration where this preserves review context. Local unpublished fixup/rebase is acceptable; protected main/release history is never force-rewritten.
- Avoid a monolithic “security overhaul” PR. Separate privacy, capability controls, model trust, core path rules, build pinning and optional protocols while preserving safe intermediate states. Do not expose a partially protected service in an intermediate shipping build.
- Task states: `planned`, `ready`, `running`, `review`, `verification`, `merge_ready`, `landed`, `blocked`, `deferred`, `superseded`. A branch existing does not mean landed. “Blocked” includes the exact missing condition and useful work still possible.

When GitHub communication is authorized, its body starts with a clear ChatGPT disclosure and uses plain concise language. Do not impersonate the user or send a message merely because a draft exists. PR titles describe the change normally. Commit messages contain `Assisted by: ChatGPT` in a separate paragraph, followed by the actual final trailer block such as `Layer: privacy`; do not invent upstream provenance or user authorship.

## 7. Structured development stages

TASKS.json is the machine-readable decomposition. It lists exact dependencies, ownership, inputs, deliverables, paths, acceptance, verification and priority. All implementation tasks start as planned or deferred; none are marked completed by this planning work.

### P0 — Evidence, product contract and baseline

**Purpose:** prevent multiple agents from building different products or fixing a stale issue.

FND-01 refreshes upstream/release/discussion status and licenses; FND-02 freezes the text-focused scope and threat model; FND-03 establishes source history and distinct development identity; FND-04 freezes typed boundaries, profile and seam records; FND-06 reproduces an unmodified baseline build and records environment limits.

Choose `v0.8.7` only after reviewing the master delta and any newly available security fixes. If master or a later release is the better baseline, record the reason and exact commit. Do not defer an essential upstream fix solely to create an easy rehearsal.

**Gate G0:** chosen source and support targets are unambiguous; every known finding has a status; public identity/signing decisions are distinguished from development defaults; each shared file has an owner; the baseline build has usable evidence or a specific environment blocker. No UI redesign starts here.

### P1 — Maintainable scaffold and trustworthy build

Create the hardened profile and ownership/registry tooling without changing the main translation algorithm. Inventory all native roots and exact graphs. Make Cargo resolution locked, track all lockfiles/configuration inputs, pin the build environment and dependency verification, and separate ordinary PR checks from privileged release steps.

Add checks for the actual planned invariants; do not implement an entire bespoke release framework before a working candidate exists. One narrow build hook and a small registry are preferable to copying Collie's infrastructure wholesale.

OPS-01 establishes ongoing responsibility for upstream/dependency advisory review, support policy and security-response triage. A weekly review cadence and pre-release review are planning defaults; this packet does not create a scheduled automation. If the project cannot keep a feature or release supported, narrow its advertised support rather than leave a stale security promise in place.

**Gate G1:** clean committed-source build, exact dependency evidence, lock-only changes invalidate the right tasks, no stale native artifact reuse, clear capability inventory and ownership. “Traceable build” is allowed; “reproducible release” is not yet established.

### P2 — Privacy, minimal capabilities and verified model store

Run privacy/platform work and model/native work in parallel after their interface contracts are fixed. Remove sensitive logs and retained sessions. Make imported text screens secure. Disable the legacy service and non-text capabilities. Implement the approved model manifest, bounded quarantine verifier, shared path validator, complete-generation activation and leases. Build the gateway/scheduler against a fake engine in EXE-01, then connect the verified-generation engine adapter in SEC-03 before G2.

Never improve appearance while the old install path remains a bypass. Every live model loader, importer, repair or migration route must converge on the verified-store contract. Unsupported asset types remain unavailable.

**Gate G2:** one approved language pair translates through the bounded engine against a verified generation; negative model fixtures and install interruption cannot activate unverified/mixed data; text leaves no app-owned persistence or logging; disabled features have no reachable entry path.

### P3 — Complete user-visible text workflow

Complete the visible workflow using the gateway, scheduler and engine adapter established in P2. Implement and test the literal-text intent adapter and accessible model/translation UI. Apply both UTF-16 and UTF-8 bounds, finite queue/deadline policies and correct native cancellation accounting throughout the integrated path. A timeout suppresses delivery; it does not magically stop native work.

V1 advertises `canReturnText=false`: read-only, absent-read-only-flag and editable requests all remain preview-only and never return translated text. Any future Replace-selection behavior requires a later contract revision and explicit user action. Collie always uses read-only mode. Requests cannot smuggle file access through ClipData or URI grants.

**Gate G3:** synthetic adversarial text, overload, Back, rotation, background expiry, process death, missing model and engine failure have the defined outcomes. No message-triggered network traffic or browser path is observed in the release-like build. The first-release standalone translator is usable.

### P4 — Collie adapter and independent verification

Refresh Collie before code changes. Confirm the actual selected-message extension point, provider selection model, signing variants and disappearing-message policy. Add a narrow optional adapter to the separate application rather than translation engines or model downloads inside Collie. Integration can be prototyped in authorized local worktrees; publishing upstream changes is separate authority.

Complete the declared model/language/ABI/API matrix and lower-end physical-device measurements. Establish baselines for cold/warm latency, peak memory, model size and cancellation/queue behavior. Limits are initial engineering values, not promised performance. If a target cannot meet the limits, improve the engine/model choice or reduce the advertised matrix; do not silently remove bounds.

**Gate G4:** selected-message journey works with the exact Collie/translator versions; identity/provider failure is handled safely; original text remains untouched; independent review addresses the required negative cases. Unsupported or untested combinations are explicitly listed.

### P5 — Update rehearsal and reviewable release candidate

Perform a real upstream update on an isolated branch with exact pre/post revisions. If stable remains the base, the reviewed stable→master range is a candidate rehearsal; otherwise select another representative range and explain its relevance. Review clean merges and conflicts, regenerate capability/native/model evidence, and deliberately exercise one controlled regression to show an invariant check fails.

Produce a release evidence bundle, installation/update/uninstall instructions, exact limitations and source/license information. An independent clean rebuild and defined comparison are required before a reproducibility claim. Prepare unsigned or explicitly development-signed candidates without blocking on the production owner key.

**Gate G5:** upstream rehearsal passes, required invariants survive, release matrix and provenance are complete, known limitations are public-ready, and artifacts are tied to exact source. This is the gate for the cosmetic theme track.

**Production promotion G6:** the owner-selected application/signing identities and distribution authority are established; sign the already reviewed candidate in the designated environment, inspect the resulting APK and archive final hashes/certificate identity. Do not silently regenerate keys or change application ID. Publication occurs only when authorized.

### P6 — Optional functionality and stronger assurance

These are separate tracks, not a mandatory bundle blocking every useful improvement:

- Authenticated versioned Binder plus inline Collie results, only with an agreed consumer protocol and full hostile-client tests.
- Explicit small batches, with aggregate limits, no automatic retry or background harvesting, and a single bounded inference scheduler.
- No-Internet-permission import-only profile or isolated worker when stronger no-network/hard-termination guarantees are desired.
- Signed live model catalogs when updating approval policy independently of APKs has demonstrated value.
- Additional model pairs, architectures or file modalities through their own review and exact support inventory.

The full specification for the first four tracks is in the companion documents. Transcription, OCR, document translation and accessibility capture are not silently bundled into “translation support.”

### P7 — Theming and visual refinement

Start after G5, independent of whether every optional P6 track is built. First extract semantic presentation tokens at one theme root; then add system/light/dark preferences, optional dynamic color, and spacing/typography refinements as small isolated changes. Keep downstream strings/resources in dedicated files. Preserve upstream screens where practical.

The theme lane cannot change permissions, security defaults, sender/provider identity, consent wording, protected-window behavior, message retention, model URLs or trust policy. Accessibility—legible text, contrast, labels, focus order and font scaling—is required before first release; decorative customization is later. Test the affected screens at large font sizes and both theme modes, with privacy/UI invariants rerun when their boundary changes.

## 8. Evidence and gates

Do not use task count, a green generic build, or lack of conflicts as the definition of done.

| Gate | Evidence | Fails when |
| --- | --- | --- |
| G0 scope/baseline | Exact refs, finding statuses, threat model, selected support targets, contract revision | Agents disagree on transport/profile, source pins are conflated, no owner for a shared seam |
| G1 build/provenance | Clean build, resolved graphs, lock-input invalidation, verification configuration | An unrecorded dependency or stale native binary can affect output |
| G2 model/privacy | Malformed assets and crash/interleaving fixtures; canary log/storage checks | Unverified/mixed generation loads; sensitive content persists/logs; disabled capability remains reachable |
| G3 intent workflow | Android release-like intent/lifecycle/network/scheduler tests | Read-only rewrites, URL fetches, implicit downloads, unbounded work or stale results |
| G4 Collie and devices | Exact version pair, identity failures, original integrity, measured device/model matrix, independent review | Wrong provider gets plaintext; required device/retention behavior unverified |
| G5 maintenance/release | Real merge report, invariant rerun, negative-control regression, artifact/provenance/license bundle | A security regression passes silently; capabilities/pins do not match packaged candidate |
| G6 production | Selected signer/custody, explicit publication scope, final APK hashes/cert and approved release notes | Identity unresolved or publication authority missing |

A verifier records static inspection, unit/property tests, emulator evidence, physical-device observations and independent rebuild evidence separately. Tests run with production-like logging/minification and manifest configuration when those properties matter. Synthetic canaries must cover both input and translation output, including error paths. A fake blocked native engine is necessary to catch incorrectly freed execution permits; a Kotlin timeout test alone cannot establish native termination.

Run focused tests per affected task and one complete declared release set on the final candidate. Repeat for changed code/artifact or a concrete remaining risk; do not multiply optional testing indefinitely. Missing required device evidence blocks the relevant support claim or release gate, not unrelated useful work.

## 9. Update and delta policy

UPSTREAM_UPDATE_PLAYBOOK.md is the operational recipe. Its essential rules are:

1. One committed source tree is authoritative. Exported patches are derived review artifacts, never an independently edited second implementation.
2. Resolve a candidate upstream ref to an expected full SHA before merging. Use a clean topic worktree and real merge; preserve upstream authors and ancestry.
3. Keep upgrades separate from new product features. Inspect security-relevant clean merges as carefully as conflict resolutions.
4. Deliberate removals have reasons and historical evidence. A narrowly scoped helper may preserve known modify/delete cases; it must report reintroductions and leave unexpected renames/conflicts for review.
5. After every update, compare exported components, permissions, logs, routes into inference, model formats, path/installer behavior and native pins. A renamed component can restore a capability even when an old deletion survives.
6. Use the smallest stable hook that enforces the invariant across all callers. Report growth in touched upstream hotspots and duplicate flows as review signals, not arbitrary blocking line counts.
7. When upstream supplies an equivalent fix, prove equivalence, retire the downstream hook/patch, retain useful tests, and update the seam record.

For a truly external native dependency, a small ordered patch series is acceptable only when its source revision and archive digest, patch order/hashes, apply mode, expected result and verification are pinned. Patch application must fail on unexpected drift; no fuzzy apply, silent skipped patch, or moving branch. Prefer a focused native Git fork where continuing development or several fixes justify it. In either case the Android consuming root must resolve the actual reviewed source.

## 10. Open decisions and safe defaults

| Decision | Default and action | What it blocks |
| --- | --- | --- |
| Public name, repository owner and application ID | Working name and clearly distinct development ID; prepare concrete recommendation | Production identity/publishing; not architecture or local candidate work |
| Release signer, custody and recovery | Owner-selected key in designated signing environment | Production release only |
| Exact implementation baseline | Prefer stable after reviewing later fixes; record actual SHA | All implementation until FND-01/FND-02 resolve it |
| Collie hook and contract | Explicit read-only user-visible intent; fresh source inspection and provider identity policy | Collie integration gate; standalone prototype can proceed |
| Disappearing-message semantics | Exclude disappearing/view-once content initially; document inability to revoke ordinary text after a one-shot dispatch | Claims of immediate cross-app revocation; require a later lifecycle channel before adding such support |
| Supported languages and devices | Test one approved pair first; exact release matrix toward stated priorities | Only unproven advertised support; not initial scaffolding |
| Strict offline guarantee | Application behavior only in download-capable v1 | OS-enforced no-network or hard native timeout claims until stronger track passes |
| Native feature stripping | Exclude reachable modalities first; measure/prove binary removal separately | Claim of absence of unused native parsers, not the bounded text profile itself |

Escalate only a decision that materially changes the authorized product or prevents the next concrete step. Present a prepared recommendation and consequences. Do not ask the user to choose internal class names, routine worktree layouts or reversible implementation details.

## 11. First dispatch and completion definition

On receiving an implementation request, the chief orchestrator reads README.md, this document, ORCHESTRATOR_PROMPT.md, TASKS.json and the domain specifications. It verifies the live environment and authorized repositories, then dispatches FND-01 source/finding refresh and FND-03 lineage/development identity preparation where dependencies permit. Scope and contract reviews follow before parallel feature work.

A final first-release completion packet contains:

- Exact Android, native and Collie source revisions and protocol/profile versions.
- Supported and unsupported language/model/API/ABI/device matrix.
- Approved model-policy digest and provenance.
- Required security invariants with actual evidence and limitations.
- Final APK permissions/components/features, source/dependency/lock/toolchain records, artifact hashes and signing state.
- Upstream rehearsal report, active seam/removal inventory and remaining downstream delta.
- Source and license materials, release/update instructions, safe failure behavior and known limitations.
- A clear distinction between prepared candidate, independently rebuilt candidate, signed release and published release.

The requested fork is complete when the selected-message flow works within the agreed scope, required evidence passes, and another maintainer can update it using the recorded seams. Optional themes and feature tracks are separately shippable improvements. The plan must never use them to obscure an unfinished security or maintenance gate.

## 12. Packet map

| File | Role |
| --- | --- |
| README.md | Entry point, read order and source-of-truth rules |
| HANDOFF.md | Product, architecture, governance, staged gates and decision authority |
| ORCHESTRATOR_PROMPT.md | Ready-to-use launch instructions for the chief orchestrator |
| TASKS.json | Structured task graph with dependencies, ownership and acceptance |
| SECURITY_AND_IPC_SPEC.md | Required intent/gateway/privacy behavior and conditional future Binder protocol |
| MODELS_BUILD_RELEASE_SPEC.md | Model trust/install/native/build/release engineering detail |
| UPSTREAM_UPDATE_PLAYBOOK.md | Real merge procedure, seam/removal policy and maintenance rehearsal |
| SEAMS.json | Proposed initial seam registry; implementation symbols must be confirmed |
| SOURCES.json | Evidence links, immutable revisions, reviewed claims and qualifications |
| VALIDATION_REPORT.md | Checks performed on this planning packet, not on the proposed software |

All files share version 1.0. Within this packet, HANDOFF.md controls product scope and priority, companion specifications control detailed domain contracts within that scope, and TASKS.json decomposes the work. A conflict is an integration defect to resolve before dispatch, not permission to choose the easier requirement. The readable Page is a snapshot of HANDOFF.md. Once adopted into a repository, that repository's reviewed documents become authoritative and exported packets/Pages are regenerated snapshots.
