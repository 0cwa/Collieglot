# Models, native build, and release specification

**Version:** 1.0
**As of:** 2026-11-29
**Status:** Planned; implementation and validation have not been completed by this document.
**Scope owner:** Models/build/release orchestrator, accountable to the overall orchestrator.

## 1. Product boundary and delivery order

V1 is a separate, text-focused hardened Android flavor. Its shipping profile exposes explicit model management and user-requested text translation. Collie first invokes an explicitly selected, user-visible, read-only intent. The unguarded legacy public AIDL service is disabled. Authenticated, versioned Binder integration and inline translation are a later conditional track, after the consumer contract is agreed; they are not prerequisites for first release.

Browser, HTTP server, overlays, accessibility, camera, OCR, document translation and TTS must not be reachable in the shipping profile. Retain inert upstream source where this reduces update conflicts. Reduce the native feature graph where the change is narrow and tested. Hiding UI is not evidence that native parsers or libraries were removed: inventory the actual APK and state what remains.

Delivery order is: pinned foundations → runnable prototype → model and runtime security → usable v1 candidate → G5/upstream-update rehearsal. Theming may start after G5 passes, independently of optional Binder integration, authenticated catalog updates or isolation. Production signing/distribution remains an authorized release step. Minimal name/package distinction is foundational; a broad visual redesign is deferred until G5. Missing production identity or signing custody must not stop local implementation, tests or unsigned candidate preparation when that implementation is authorized.

The prototype may use Spanish-to-English only after confirming an available approved pack. Inventory priorities are Spanish, French, German, Swedish, Danish and Norwegian to English. These are investigation priorities, not an assertion of available or supported models. Resolve Norwegian catalog identifiers and variants explicitly. Publish an exact tested direction/pack matrix before v1; do not infer reverse-direction support, quality, or pivot support from a language name.

## 2. Baseline and low-churn ownership

The reviewed Android source is commit `210261853a5d8a35bbceb08e83591a53a1a03756`. Latest stable `v0.8.7` is commit `e7716c6859e3d90b8883c667c1a3cfeef407df08`; they are different source states. Record the chosen implementation baseline, and never identify a master-based build as an unchanged upstream release.

| Independent Cargo root | Purpose | Reviewed baseline |
| --- | --- | --- |
| `app/src/main/bindings` | Runtime library | `translator-rs` at `b0407afbb09501764635576ad568f27260489470`; runtime MNN at `9c0d4527d5755de37affc5dd1517cf10073844ad`. |
| `app/src/main/model-converter` | Separate ONNX-to-MNN library | `translator-convert` at `27f5d691d5e5ed158227d8e1deeec271c70c5f3d`; MNN at `01b736b9e27320bdea6ab0eab207d6a934f4a515`. |
| `app/bindings-bindgen` | Host Kotlin-binding generator | Independent manifest and lockfile; include both in build provenance. |

Sources: [runtime lockfile](https://github.com/DavidVentura/offline-translator/blob/210261853a5d8a35bbceb08e83591a53a1a03756/app/src/main/bindings/Cargo.lock), [converter lockfile](https://github.com/DavidVentura/offline-translator/blob/210261853a5d8a35bbceb08e83591a53a1a03756/app/src/main/model-converter/Cargo.lock), [bindgen manifest](https://github.com/DavidVentura/offline-translator/blob/210261853a5d8a35bbceb08e83591a53a1a03756/app/bindings-bindgen/Cargo.toml).

Keep Android changes around `PackInstaller`, `CatalogRepository`, `FilePathManager`, the selected intent/gateway and flavor configuration. Put shared catalog/path/install invariants in `translator-rs`; keep exact dependency overrides until upstream incorporates those fixes. Fork lower native dependencies only for a concrete necessary change. Use small logical commits, an upstream-status ledger and one authoritative source tree; exported patches are derived review material.

Current bindings enable broad native features and explicitly request HTML. A text-focused profile is therefore a source-set, component and dependency task, not one feature-flag edit. Do not introduce a wholesale engine rewrite merely to obtain a smaller initial diff statistic. [Bindings manifest](https://github.com/DavidVentura/offline-translator/blob/210261853a5d8a35bbceb08e83591a53a1a03756/app/src/main/bindings/Cargo.toml).

## 3. APK-bundled trust policy for v1

The signed APK's bundled policy is the authority for approved models. A live unsigned catalog may not introduce a trusted hash, destination, model role or compatible engine. Initially, model inventory changes require an app-policy release. This avoids operating a separate online signing system before v1.

For every approved pack, record stable pack/asset identifiers, direction, role, source URL and provenance, applicable license/notice information, compatible model format and engine constraints, exact downloaded-byte SHA-256 and length, encoding, and exact resulting-file SHA-256 and length. Archive support, if required, additionally needs an exact member inventory and aggregate limits. Derive destinations from validated identifiers/roles under owned storage; never treat a fetched catalog's destination strings as filesystem authority.

Hashes must be approved through a recorded sourcing/review process. Downloading a model and its claimed hash from the same unsigned endpoint is not independent authentication. Record whether an origin signature, independently published digest, reproducible transformation or direct maintainer provenance was available. The compile-time allowlist pins the bytes approved for this build; origin authenticity and licensing provenance are separate evidence fields. A recorded provenance limitation remains a limitation; compiling a digest into the APK does not resolve it.

Cover every asset actually retained for text translation, including vocabulary, shortlist and sentence-splitting data where required. OCR/TTS/document assets are outside this shipping profile. Unapproved legacy assets and custom catalogs cannot become an implicit fallback. A manually chosen file receives the same checks as a download.

### Starting installation budgets

Use sequential pack installation initially, a bounded streaming buffer such as 64 KiB, a 30-second connection timeout and a 60-second idle-read timeout. Define an overall per-asset deadline from its approved length and a documented minimum transfer rate, with a finite upper bound; validate those values on supported devices and slow connections. These are initial engineering defaults, not measured guarantees.

Use HTTPS with normal certificate verification, reject downgrade or TLS-bypass options, and cap redirects at three. Redirect destinations must remain within the bundled approved origin/host policy. An unsigned response or HTTP header cannot authorize a different host or expand a resource budget.

The bundled approved lengths are authoritative. Abort when bytes exceed them and reject EOF before the exact expected length. Never enlarge a budget using HTTP headers, archive metadata or downloaded catalog claims. Reserve storage for the approved wire and expanded sizes plus a documented margin, initially at least 16 MiB or 20%, whichever is larger. Do not delete the active good generation to make space for its replacement.

Prefer raw and gzip inputs for v1 if the approved text packs permit them. Reject unnecessary formats. If ZIP is genuinely needed, implement exact-member verification, cumulative expanded-byte and member-count limits, duplicate/collision rejection, and rejection of links, special files, absolute paths and traversal. A compression-ratio check alone is insufficient.

## 4. Verification, activation and native loading contract

The only permitted asset lifecycle is: approved identifier → private quarantine → verify downloaded bytes → bounded decoding/extraction → verify resulting files → complete compatible generation → atomic activation → leased native use → safe retirement.

Authenticate compressed bytes before decoding. Do not deserialize native models while downloading, while checking their hashes, or from public/shared storage. Import copies go into private quarantine before verification. An installation failure leaves the existing approved generation usable, with a clear recoverable error.

Build immutable, content-addressed pack generations. Never overwrite a file in an active generation. One activation mechanism publishes the complete generation; translation, repair, update and deletion share the same lifecycle rules. Retain leases until native engines finish using every file, including lazy reads. Garbage collection cannot remove a leased generation. Old-generation fallback is allowed only while that generation is still approved by the current policy and compatible with the current engine.

The current native constructor takes paths, not verified descriptors. V1 uses private immutable content-addressed paths plus generation leases. The engine adapter resolves only an approved generation, retains its lease through all native use and lazy reads, and never permits an update, repair or deletion to overwrite those files. Treat native inference as part of the app's same-UID trust domain. This selected boundary does not require descriptor loading or an isolated Android worker. [Current slimt constructor](https://github.com/DavidVentura/slimt-sys/blob/06e2c0006e71f66df99ba6409ad3f3e2bbcdcbfe/bindings/slimt_wrapper.cpp#L157-L192).

Tests must exercise validation/open/activation/deletion interleavings and prove that all app-owned mutation paths obey the immutability and lease rules. These controls are not descriptor-bound verification against an adversarial same-UID writer. Arbitrary code execution within the app UID and root compromise are outside the v1 boundary; do not describe v1 as containing a compromised native engine.

If the APK needs Internet permission for user-requested model management, do not describe the entire APK or its same-UID inference as network-isolated. V1 must have no intended inference network path and must test that behavior; this is not an operating-system denial guarantee. Model management does not authorize browser features, arbitrary URL fetching from message content, or HTTP service exposure.

Only when optional ISO-01 is activated must the isolated-worker design supply descriptor-bound loading or another tested immutable-handle adapter and satisfy its actual network-denial contract. Keep transferred read-only descriptors alive for the full native lifetime. Do not assume an isolated UID can read ordinary app-private paths or that a `/proc/self/fd` bridge works without testing the loader. Under that optional isolation contract, failure to load must not silently fall back to the ordinary app process. These additional requirements are not v1 prerequisites.

## 5. Implementation task register

Tasks below are planned work, not completed findings. Each owner supplies the changed revisions, focused verification results, residual limitations and upstream disposition. Cross-workstream dependencies refer to the overall handoff's v1 intent/gateway/engine-security gates. Isolated-worker requirements apply only when optional ISO-01 is activated.

### NB-01 — Baseline, inventory and licensing provenance

**Depends on:** FND-01 and FND-03. **Owner:** native/build lead.

Record upstream/downstream revisions, all Cargo roots and lock digests, native Git/submodule revisions, enabled features, toolchains, ABIs, model-policy revision and patch ownership. Inventory licenses and notices for application source, Rust/native code, generated assets and every candidate model/data file. Determine what source/notice/distribution obligations must be satisfied for the selected artifact; route unresolved combinations for qualified review rather than inventing a compatibility conclusion.

**Accept when:** the inventory is complete and every floating source, undocumented local override, missing notice or provenance gap is identified. NB-02/NB-03 remediate resolution/build gaps; unresolved licensing items remain explicit release gates. Repeat the inventory on dependency, model, feature and distribution changes. This is an obligations/provenance inventory, not legal certification. Start with the upstream [application LICENSE](https://github.com/DavidVentura/offline-translator/blob/210261853a5d8a35bbceb08e83591a53a1a03756/LICENSE) and each dependency's actual license sources.

### NB-02 — Locked native builds and correct invalidation

**Depends on:** NB-01. **Owner:** native/build lead.

Add `--locked` to every retained Cargo invocation. Add converter and host-bindgen lockfiles to their Gradle task inputs; runtime already tracks its lock. Pin modified Git dependencies with full revisions and verify every separately resolved graph. Cargo overrides belong in the consuming workspace root: a patch present only inside a library dependency can be ignored.

**Accept when:** missing/stale locks fail; lock-only changes invalidate their tasks; clean builds show intended revisions; production builds cannot consume local path overrides. If the text flavor excludes the converter, prove its task and library are excluded; keep correct inputs for any retained build route. Sources: [Gradle tasks](https://github.com/DavidVentura/offline-translator/blob/210261853a5d8a35bbceb08e83591a53a1a03756/app/build.gradle.kts#L185-L377), [Cargo override rules](https://doc.rust-lang.org/cargo/reference/overriding-dependencies.html#the-patch-section), [Cargo locked builds](https://doc.rust-lang.org/cargo/commands/cargo-build.html#manifest-options).

### NB-03 — Controlled clean build environment

**Depends on:** NB-02. **Owner:** native/build lead.

Pin/record build image digest and toolchains; verify Gradle distribution/dependencies; constrain dependency repositories; use reviewed immutable workflow dependencies. Separate untrusted verification from privileged release jobs. Establish the clean build recipe and baseline artifact inventory. Final post-SEC-02 capability/native closure is NB-04, so early build acceptance does not depend on security features that have not been implemented yet.

**Accept when:** a clean build uses recorded inputs, supported target ABIs have explicit build routes, dependency verification is enforced and untrusted PR jobs lack release credentials. NB-04 later verifies disabled component reachability and actual packaged feature exclusions. Source baselines: [Dockerfile](https://github.com/DavidVentura/offline-translator/blob/210261853a5d8a35bbceb08e83591a53a1a03756/Dockerfile), [workflow](https://github.com/DavidVentura/offline-translator/blob/210261853a5d8a35bbceb08e83591a53a1a03756/.github/workflows/build.yml). A Dockerfile-derived cache tag does not pin its mutable base image or downloaded packages.

### NB-04 — Final native and shipping-profile closure

**Depends on:** NB-03, MD-05, SEC-02 and SEC-03. **Owner:** native/build lead.

Inspect the hardened merged manifest, packaged classes/libraries and runtime routes after capability controls exist. Remove unnecessary native features where the change is narrow and proven; record code retained in the binary separately from code made unreachable.

**Accept when:** disabled surfaces cannot launch, bind or reappear through aliases, boot receivers or fallback routes; packaged native libraries match the resolved reviewed graphs; retained/excluded features and supported ABI builds are evidenced. Do not rewrite the engine merely to improve a diff statistic.

### MD-01 — Approved pack policy and direction inventory

**Depends on:** NB-01. **Owner:** models lead.

Implement the bundled policy described above and investigate the priority direction matrix. Keep unknown availability, unapproved bytes and untested quality visibly distinct. Build a one-pair prototype only after approval, then expand the published v1 matrix deliberately.

**Initial acceptance:** policy-schema and fixture validation reject duplicate/ambiguous roles, unsafe IDs/paths and incompatible records; the approved prototype pair has complete metadata and separately recorded provenance; unsigned remote changes cannot extend trust. This unlocks installer implementation without requiring it to exist already. Final installed/native/device coverage for every published direction is evaluated after MD-05, under RL-01. Do not advertise automatic fallback to unapproved packs.

### MD-02 — Bounded quarantine verifier

**Depends on:** MD-01. **Owner:** models lead.

Implement one verifier for download/import/legacy migration; enforce approved lengths, digests, encoding rules and storage/time budgets. Keep message text out of installer logs and error reporting.

**Accept when:** truncation, extra bytes, digest mismatch, unexpected format/member, expansion overflow and interrupted download never produce loadable assets. Existing active data survives failure. The current [PackInstaller](https://github.com/DavidVentura/offline-translator/blob/210261853a5d8a35bbceb08e83591a53a1a03756/app/src/main/java/dev/davidv/translator/PackInstaller.kt#L101-L194) streams and renames without cryptographic verification; its progress total is not a security budget.

### MD-03 — Shared core path and plan validation

**Depends on:** MD-01; parallel with MD-02. **Owner:** native/core lead.

Create a validated internal plan boundary covering install, replacement, deletion, extraction, marker and migration paths. Enforce containment at filesystem operations, including relevant link/race behavior. Keep general validation in `translator-rs`, with narrow Android adapters.

**Accept when:** alternate core callers cannot bypass validation; hostile fixtures fail before mutation; tests cover deletion and migration as well as downloads. Sources: [catalog conversion](https://github.com/DavidVentura/translator-rs/blob/b0407afbb09501764635576ad568f27260489470/crates/translator-core/src/catalog_wire.rs#L235-L334), [installation](https://github.com/DavidVentura/translator-rs/blob/b0407afbb09501764635576ad568f27260489470/src/install.rs#L117-L229). A ZIP-member check does not validate all catalog destinations.

### MD-04 — Immutable activation, recovery and leases

**Depends on:** MD-02, MD-03. **Owner:** models/core leads.

Implement the generation lifecycle in section 4 with a single activation boundary, old-generation retention, compatibility checks, restart cleanup and leased retirement.

**Accept when:** process death, cancellation, full storage and concurrent update/repair/translation leave one complete approved generation; no mixed files or premature deletion occur; removed approvals cannot return through rollback. Current core publication moves files individually, so a catalog lock is not sufficient crash-atomicity evidence. [Existing commit path](https://github.com/DavidVentura/translator-rs/blob/b0407afbb09501764635576ad568f27260489470/src/install.rs#L164-L211).

### MD-05 — Native loading from the leased verified generation

**Depends on:** MD-04 and the v1 engine adapter contract. **Owner:** native/core lead.

Implement v1's private immutable path and generation-lease rules from section 4. Requests choose approved IDs; they never supply filesystem paths. Keep native changes upstreamable and concentrated at the engine-loading seam. A descriptor adapter or isolated worker belongs to optional ISO-01, not this task's baseline acceptance.

After MD-03/MD-04/MD-05 produce new native revisions, the E-06 native-build owner performs a serialized integration of those exact revisions into every affected retained consuming Cargo root: runtime bindings, model converter if retained, and host bindgen. Update the relevant manifests/locks, regenerate bindings when required, and recheck resolved graphs and packaged libraries. MD-05 includes these shared-path leases; NB-02's earlier locking work is not evidence that later native fixes are already consumed by Android.

**Accept when:** deterministic app-owned mutation/race tests preserve the selected verified generation; path-based loading works on supported Android/ABI combinations; leases survive all lazy native reads; engine/app restart restores verification and compatibility checks. Record the same-UID compromise limit. Inspect the packaged binary to establish that the patched core is actually shipped. If ISO-01 is later activated, add its descriptor, worker-restart, network-denial and no-silent-fallback evidence separately.

### RL-01 — Candidate evidence and exact support matrix

**Depends on:** NB-03, MD-05 and intent/gateway/privacy-security gates. **Owner:** release lead.

Produce source/dependency/toolchain manifests, enabled features/ABIs, model-policy digest and approved inventory, artifact hashes, focused test reports, licensing/notice materials, residual risks and upstream-diff summary. Publish exact tested language directions and device/API coverage.

**Accept when:** another reviewer can trace artifact to source to model policy; reports distinguish static analysis, fixtures, emulator and physical-device evidence; synthetic test text is used. Future public Binder integration is not a v1 release dependency.

### RL-02 — Upstream-update rehearsal

**Depends on:** RL-01. **Owner:** release lead with all owners.

Use an isolated checkout and two concrete upstream revisions. Perform a real upstream Git merge into a representative downstream branch, preserving merge ancestry; this is not a patch-reapplication or rebase rehearsal. Review the merge result, resolve conflicts, remove fixes now superseded upstream, and rerun security and model/build gates. Record merge base, merge commit, conflicts, ownership and effort. Verify that dependency changes and feature reintroduction cannot quietly bypass the profile.

**Accept when:** the rehearsal is documented and representative regressions are caught. A clean merge is not evidence that hardening survived; one rehearsal is not a guarantee about every future update.

### RL-03 — Authorized signing and distribution

**Depends on:** RL-04 and explicit production identity/signing/publication authority. **Owner:** release lead.

Prepare reviewable signing commands, release metadata, notices/source delivery and certificate/artifact verification. The owner selects package identity, key custody, recovery and distribution. Do not automatically create, rotate, upload, export or replace production keys, or publish an artifact.

**Accept when:** final certificate identity and artifact hashes match the authorized release; development/unsigned candidates remain clearly labeled. Production authority is a final release gate, not a reason to stop otherwise authorized local implementation or candidate testing.

### RL-04 — Final post-update evidence and independent rebuild

**Depends on:** RL-02. **Owner:** verification/release lead.

Regenerate RL-01 source, dependency, model-policy, profile and test evidence for the exact post-merge candidate. Perform an independent clean build and a defined unsigned-artifact/native-component comparison; record and explain differences. Unknown content/source mismatches block promotion. Claim reproducibility only when the independent comparison supports it. Prepare installation, update, uninstall and maintenance instructions.

**Accept when:** evidence refers to the actual final head and artifact, not the pre-merge candidate; the independent comparison and limitations are recorded; G5 is satisfied. TASKS.json is the canonical full dependency graph; this section summarizes domain tasks.

## 6. Required verification evidence

These are minimum meaningful scenarios, not instructions to add tests that merely duplicate implementation. Use synthetic fixtures for corruption, malformed metadata and race tests. Keep one approved real pack for end-to-end loading and translation. Record the artifact revision, policy revision, Android/API/ABI environment, test command or procedure, result and observed limitation for each applicable scenario.

| Evidence ID | Scenario and required result |
| --- | --- |
| M-E01 | Change only the unsigned remote catalog's hash, URL, role or destination. The bundled approved inventory remains authoritative and unauthorized assets are rejected. |
| M-E02 | Supply truncated, extended and same-length modified downloads, including incorrect compression. No native model parser is called before the required verification succeeds. |
| M-E03 | Supply an import whose shared-storage source changes while it is copied. Verify only the completed private copy; mismatched or incomplete bytes fail. A source mutation need not be detected if the resulting private copy exactly matches the approved length and digest, because that copy is the authority used for loading. |
| M-E04 | Exercise unsafe IDs and every path-bearing field, including deletion/replacement/migration, with traversal, absolute paths, embedded NULs, normalization collisions and applicable link races. No operation escapes owned storage. |
| M-E05 | Cancel, exhaust storage or kill the process before verification, during decoding, after generation creation and around activation. Restart selects a complete approved generation; quarantine cleanup preserves active data. |
| M-E06 | Pause an in-flight native load/translation while updating, repairing or deleting its pack. It keeps its original verified generation lease and immutable paths; later requests can use the new generation without a mixed model. |
| M-E07 | Mark a previously working generation incompatible or no longer approved. Repair and rollback cannot reactivate it; an actionable failure replaces a trust-bypassing fallback. |
| B-E01 | Change each retained Cargo root's lockfile without changing Rust source. Its Gradle task reruns; stale/missing locks fail; the packaged native artifact reflects the expected graph. |
| B-E02 | Build the text flavor from clean inputs, inspect merged manifests and APK contents, and attempt disabled component entry points. Absence of a menu is not accepted as reachability evidence. |
| R-E01 | Rebuild a candidate independently when claiming reproducibility; compare the defined unsigned artifact/material portions and explain differences. Record signing separately from build equivalence. |

For every published direction, additionally record the exact pack IDs, all required roles and digests, model format, compatible engine, installed-size budget and tested device/API/ABI combinations. After installer and engine integration exist, test cold start, offline operation after installation, repeated requests, engine/app-process death and restart, and model replacement. Add isolated-worker tests only under optional ISO-01. Include recognizable synthetic translation examples to detect wrong-direction or wrongly paired vocabulary/model errors; these examples establish basic functionality rather than a general translation-quality rating.

Do not assume an approved source model authorizes locally converted output. If conversion is introduced later, record the converter revision, flags, input digest and output approval process, and bring that separately locked build root into the release gates. For v1, prefer approved ready-to-load assets and omit the converter from the shipping profile where that exclusion is narrow and verified.

The evidence handoff must distinguish pass, fail, not run, unsupported and inconclusive. A tool unavailable in the environment produces a documented limitation, not a fabricated passing result. Required unsatisfied v1 properties block release-candidate approval; optional later features remain disabled. Keep the candidate available for review while resolving final owner identity/signing decisions, with its development or unsigned status visible.

## 7. Later work and claim limits

Independent catalog updates require a separate approved design: authenticated metadata, root/key rotation, rollback protection, engine compatibility, recovery and an explicit offline policy. Keep signing authority distinct from the download host. Existing verified offline models must remain usable according to that policy. Richer Binder/inline integration and ISO-01 isolation each require their own agreement and security gates. Theming starts after G5/upstream-update rehearsal, using isolated semantic-resource changes; it is independent of completion of those optional Binder, catalog and isolation tracks.

Evidence must not overclaim. Pinned dependencies are not audited dependencies; verified hashes are not proof of harmless model behavior; licenses inventoried are not legally certified; process-death recovery is not demonstrated power-loss durability; a separate process is not necessarily an isolated UID; and a successful build is not a reproducible build without independent comparison. A scanner cannot replace review of vendored native code. This specification establishes planned, testable properties and explicit limits, not an unconditional claim that the resulting fork is secure.
