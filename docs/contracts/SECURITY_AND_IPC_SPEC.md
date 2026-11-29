# Security and IPC specification

**Document version:** 1.0
**As of:** 2026-11-29
**Implementation status:** Planned throughout; no protection, test result, or integration described here is claimed implemented.
**Reviewed master:** `DavidVentura/offline-translator` commit `210261853a5d8a35bbceb08e83591a53a1a03756`. **Observed stable:** `v0.8.7` at `e7716c6859e3d90b8883c667c1a3cfeef407df08`. These are different source states; the implementation baseline is selected during groundwork.

## 1. Product scope and release boundary

V1 is a text-focused standalone Android translator in a separate APK and Android UID, with explicit verified model management. Its Collie transport is a **user-visible, read-only Android intent for one selected message**. There is no agreed new Collie Binder API. A versioned authenticated Binder service and inline Collie result display are a conditional later track, not prerequisites for the first intent-based release.

V1 disables browser, HTTP server, overlays, accessibility, assistant capture, camera, OCR, document translation, and TTS through both external and internal entry points. Preserve inert upstream source where this reduces update conflicts. Do not claim those native dependencies have been removed until the built artifact establishes it. Disable the existing unrestricted AIDL service in the hardened flavor.

There is no automatic incoming-chat translation, remote translation fallback, automatic download triggered by message content, or background batch translation. Batching is a later, separately bounded extension. Low-resource phones are a first-class validation target; the initial numbers below are conservative engineering defaults, not benchmarks.

Separate UIDs prevent ordinary translator access to Collie's private database and keys. They do not prevent an Internet-capable translator from transmitting text. V1 promises local inference and constrained networking behavior, verified by implementation and tests; it does not promise permission-enforced inability to network or hard termination of native inference.

## 2. Stable security invariants

| ID | Required property |
|---|---|
| S-01 | Input and translated text never enter logs, telemetry, exception diagnostics, notifications, or persistent history. |
| S-02 | Text translation cannot invoke URL fetching, browser navigation, remote inference, model downloads, HTTP serving, capture, or accessibility operations. |
| S-03 | Background translation is unavailable in V1. A later background API requires explicit enablement and approved client identity. |
| S-04 | Any later Binder authorization uses the calling UID captured synchronously during the incoming transaction, before dispatch or identity clearing. |
| S-05 | Work has bounded input/output, scheduling and ownership; terminal delivery occurs at most once. |
| S-06 | Sessions cannot cancel, retrieve, or receive another session's work. Later external clients have the same separation. |
| S-07 | Read-only requests never return replacement text. Returning behavior exists only when an explicitly supported capability and user action allow it. |
| S-08 | Inference uses one immutable snapshot of installed, verified models and allowed language IDs. |
| S-09 | Observed local cancellation, close, session expiry, death and restart do not restore or deliver stale sensitive content. Later authenticated remote deletion/expiry/revocation events suppress further delivery. A one-shot intent cannot observe a later Collie deletion; section 6 defines the exclusion and limitation. |
| S-10 | The final APK's capabilities match its declared profile, including manifest merging, internal routing and native features. |
| S-11 | Upstream updates preserve these behaviors; successful patch application or compilation alone is insufficient evidence. |

S-04 and client-grant portions of S-03/S-06 apply when the Binder track is activated. All remaining invariants apply to V1.

## 3. Architecture and ownership

Use additive fork-owned classes around existing upstream translation code. Retain upstream packages and directory structure unless a demonstrated boundary requires change:

1. Visible UI/intent adapter receives text and establishes a sensitive session.
2. Translation gateway validates capabilities, languages, sizes and lifecycle.
3. Bounded scheduler owns work and cancellation.
4. Engine adapter translates against a verified model snapshot.
5. The existing upstream engine performs inference.

The gateway contract contains bounded plain strings, typed language selections, opaque session/request tokens and structured outcomes. It accepts no arbitrary `Intent`, `Bundle`, URI, URL, file path, document, or application `Context`. Missing models return an error; they never invoke the downloader. The model manager is a separate explicit UI operation.

Suggested responsibilities are `TranslationPolicy`, `SensitiveSession`, `TranslationGateway`, `BoundedTranslationScheduler`, `TranslationEngineAdapter`, and `SafeDiagnostic`. These are logical boundaries initially, not a requirement for numerous Gradle modules. A later `CallerPolicy` and Binder adapter attach to the same gateway.

One platform integrator owns manifest, build-flavor and AIDL changes. Other agents propose edits to those files through that owner. Keep upstream entry-point modifications thin and security changes separate from theme work.

## 4. V1 intent contract

Provisional wire contract, pending COL-00 consumer agreement: explicit `android.intent.action.PROCESS_TEXT`, MIME `text/plain`, `android.intent.extra.PROCESS_TEXT` as a plain `CharSequence`, and `android.intent.extra.PROCESS_TEXT_READONLY=true`. The receiver accepts a missing flag as read-only and ignores unrelated extras; streams and ClipData are rejected. It finishes with `RESULT_CANCELED` and no result data on every path. `canReturnText=false` is a planned integration capability, not an existing Android intent extra or a currently implemented discovery API. Other actions, including SEND, are outside this provisional contract until separately specified. Compatibility with Collie and existing upstream callers is unverified; upstream currently supports different routes and return behavior. No provider component or signer has been agreed.

Collie uses an explicit provider component and read-only text intent. It verifies the configured provider package/signing identity before transferring text. The provider package, certificates and supported action must be agreed during integration; placeholders must not ship as trusted identities. There is no clipboard relay or implicit broadcast.

The translator treats externally supplied text as untrusted. An exported activity being visible does not establish a trusted caller or prove a user initiated its launch. Caller metadata can be absent. **The initial safe policy requires the user to select the visible Translate button for an unverified external launch (a UI action, not a separate intent action).** A future verified-origin shortcut needs its own reviewed contract; claimed package names in extras never authenticate a caller.

V1 is planned to advertise and implement `canReturnText=false`. It accepts the provisional read-only PROCESS_TEXT input and displays the result in its own protected window. An absent read-only flag defaults to read-only. An editable request remains preview-only with clear UI; it does not silently acquire replacement capability. Back, close and errors return no translated-text result.

If returning intents are later supported, all of these are required: a documented action/result contract, advertised return capability, an explicitly editable request, and the user's Replace selection action. An unknown action or capability cannot infer permission to return text. Do not change the existing message or send a translated message automatically.

URL-shaped text is translated literally. Never route shared message text to `BrowserActivity`, even for `https:`, `file:`, `content:` or `intent:` strings. Reject unsupported actions, MIME types, URI streams and malformed extras safely. Ignore unrelated extras; do not adopt URI grants or `ClipData` capabilities into the text session. Check bounds before costly normalization, rendering or inference.

Read-only display, no-return behavior and unknown-origin handling are required baseline tests. Android's Process Text flag defines the platform read-only signal: [Intent reference](https://developer.android.com/reference/android/content/Intent#EXTRA_PROCESS_TEXT_READONLY).

## 5. Validation, resource limits and errors

These are provisional, centrally configured engineering defaults. Tune them using the agreed lower-end-device matrix before release. Reducing a limit is allowed; increasing it requires measured evidence and corresponding acceptance updates. Do not expose an unlimited setting.

| Control | Initial default |
|---|---:|
| Input text | 8,192 UTF-16 code units and 32 KiB UTF-8; both must pass |
| Output text | 32,768 UTF-16 code units and 128 KiB UTF-8; both must pass |
| Concurrent native text translations | 1 |
| Queued requests across the gateway | 4 |
| Outstanding work per sensitive session | 2, including active work |
| Queue residence | 10 seconds |
| Response deadline | 30 seconds from acceptance, including queue/model warm-up |
| Automatic retries | 0 |
| Later external Binder UID rate | 20 requests/minute, burst 4 |
| Later external Binder UID outstanding work | 2 across all its sessions |

Use a monotonic clock for deadlines, rate accounting and expiry. Submission must reject a full queue without blocking the main or Binder thread. A private session's own cancellation does not cancel other work. Avoid one coroutine/thread/native pool per submission. UI updates use bounded supersession/debouncing; they cannot create an unbounded hidden backlog.

Source selection is `Auto` or an exact installed language ID; target is an explicit installed language ID. IDs must be members of the verified catalog snapshot, with a length bound of 32 ASCII characters and a documented supported syntax. Never interpret them as paths. Unknown IDs fail; do not silently translate into a default language. If an upstream valid ID exceeds the chosen syntax, revise the contract intentionally before supporting it.

Results are **untrusted literal text**. Render without HTML/Markdown execution, automatic links, image loading, URI dispatch, or link previews. Preserve legitimate multilingual content; do not alter translation meaning to compensate for unsafe rendering. Keep the original message distinguishable and unchanged.

Structured outcomes include `INVALID_INPUT`, `INPUT_TOO_LARGE`, `MODEL_NOT_INSTALLED`, `UNSUPPORTED_LANGUAGE`, `BUSY`, `CANCELLED`, `TIMEOUT`, `OUTPUT_TOO_LARGE`, `ENGINE_UNAVAILABLE`, and `INTERNAL_ERROR`. Binder adds authorization, rate, protocol and duplicate errors. Display fixed safe messages; never expose raw engine exceptions or interpolate user content into diagnostic text.

### Cancellation and native work

Remove cancelled queued work immediately. Mark active work non-deliverable and request cooperative cancellation where supported. A timeout/cancellation does not prove native code stopped. Keep the active slot occupied until it actually completes; discard its late output. Do not start new native work behind a supposedly freed slot.

Internal state reaches one terminal outcome. The receiver observes at most one result/error; process death can prevent any callback, so clients also handle disconnection/deadline locally. Catch native/interop and callback failures without logging raw payloads. A genuinely stuck engine may require process restart; V1 does not guarantee a hard native deadline.

### Model warm-up and cache accounting

Allow one warm-up/inference route at a time. Keep at most one warm route resident, initially at most two translation-model pairs for a supported pivot route. Unsupported larger routes fail explicitly. Do not prewarm every installed language or create parallel model loads for queued requests.

A warm-up occupies the active slot and counts toward the response deadline. Pending requests retain only bounded text and a snapshot reference, not independent model instances. Unload the prior route before warming a different route where the engine permits; release an idle route after a provisional 60-second idle period. Model update installation must not mutate files underlying an active snapshot.

Account for retained model handles, model versions, route count, actual native worker configuration, and measured peak process memory during load, language switching and cancellation. Artifact size is not a RAM estimate. If upstream caches cannot be evicted, implement an honest adapter/lifecycle solution or record a release blocker against the agreed low-resource budget; do not label dropping Kotlin references as successful native unloading.

## 6. Sensitive lifecycle and disappearing messages

Remove content-bearing logs in Kotlin and native paths, including the known AIDL result log and returning-intent response log. Use fixed event codes for diagnostics; omit message content, contact identities and arbitrary exception strings. Verify the release build, not just a debug configuration. Android documents the risks of putting sensitive data in logcat: [Log Info Disclosure](https://developer.android.com/privacy-and-security/risks/log-info-disclosure).

No imported text/result is stored in preferences, database/history, saved-state bundles, disk cache, crash reports or notification previews. Backups and device-transfer configuration must exclude sensitive session state and later client grants. Model files may persist; message content may not. Review native token/output caches and their lifetimes explicitly.

Release references on completion, cancellation or close. JVM strings and native buffers cannot be promised securely erased by garbage collection. State this limitation; avoid retaining unnecessary copies.

Apply `FLAG_SECURE` before imported content is rendered and verify recent-app snapshots. Imported sessions do not inherit a standalone setting that permits screenshots. The platform flag is documented here: [WindowManager.LayoutParams](https://developer.android.com/reference/android/view/WindowManager.LayoutParams#FLAG_SECURE).

On backgrounding, obscure imported sensitive content and clear its session after a provisional 30-second grace period. Configuration changes may preserve an active in-memory session; process death must not restore it. Close/Back ends the session. A later draft-history feature requires separate opt-in and retention design.

Copy is explicit, never automatic. If offered, mark the clip sensitive using supported platform APIs, and clear only a still-matching application-owned clip after the defined clipboard timeout. Do not delete a newer user clip. Clipboard histories, third-party keyboards and a compromised OS are outside complete application control.

### Collie deletion/expiry

Collie checks that the message still exists and is eligible immediately before dispatch. Translation does not defeat deletion by saving a second history in either app.

**V1 limitation:** A one-shot read-only intent gives the translator no authenticated deletion/expiry notification after dispatch. The translator therefore cannot guarantee instantaneous disappearance when Collie deletes or expires the original. Do not imply that it can. Conservative initial integration excludes disappearing/view-once content until a lifecycle contract exists; ordinary messages use the short sensitive-session lifetime above. If requirements demand identical deletion semantics, that contract becomes a release prerequisite for those messages.

In the later Binder track, Collie owns an opaque local mapping from request to message. On deletion, expiry, chat close or integration disablement it cancels the request and removes any displayed result. On callback it rechecks existence, eligibility and current session generation before rendering. The translator suppresses cancelled/expired outputs and deletes session references. Cancellation cannot retract text already viewed or explicitly copied.

## 7. Conditional authenticated Binder track

Activate only when a consumer needs background/inline translation and its protocol is agreed. The following work is not on the first-release critical path.

Use a separate versioned fork interface; do not silently reorder existing AIDL transactions. Keep the unrestricted legacy service disabled, or adapt it through the same complete policy if explicitly supported later. Background service defaults off; boot must not enable it.

Capabilities cover protocol version, input/output limits, supported operations and return behavior. A client verifies those capabilities before sending content. Required operations are bounded submission, acknowledgement, one asynchronous outcome and owner-only cancellation. No history/result-fetch endpoint exists.

### Caller identity

Capture `Binder.getCallingUid()` at the beginning of every incoming operation, before coroutine dispatch or `clearCallingIdentity()`. Resolve packages through the platform and require an enabled grant matching package plus approved signing identity. Store grants by identity, never by UID alone; reinstallations can reuse UIDs. Revalidate changes and invalidate grants/caches on package replacement, removal or explicit revocation.

Do not trust package extras, PID, work-source UID, or a UID read later inside a worker coroutine. Android states that `getCallingUid()` returns the current process's UID outside an incoming transaction: [Binder reference](https://developer.android.com/reference/android/os/Binder#getCallingUid()).

Define certificate rotation, multiple signers, shared-UID and legacy-Android behavior before enabling the service. API 28+ has rotation-aware signing queries: [PackageManager.hasSigningCertificate](https://developer.android.com/reference/android/content/pm/PackageManager#hasSigningCertificate(java.lang.String,%20byte[],%20int)). A same-signature permission alone does not authorize independently signed Collie and translator packages.

Approval happens through intentional translator UI. An unapproved background call returns `NOT_AUTHORIZED`; it cannot repeatedly open permission screens. Collie binds an explicit component, verifies provider signer/package and protocol, and rechecks after reconnect/replacement. Alternative distribution keys require an explicit supported trust policy.

### IDs, duplicates and callbacks

Use non-content-derived opaque IDs scoped to verified UID plus session epoch. Reject duplicate active IDs, including a repeated ID with different text. Keep at most **256 terminal ID records globally for at most five minutes**, evicting oldest/expired entries; records contain no text, translation or text hash. Within retention, reject duplicates without replaying cached results. Beyond retention, reuse may be treated as a new request; this is bounded duplicate suppression, not permanent replay protection.

Active ownership records are bounded separately by queue/active limits and must not be evicted to make space for history. Rate/outstanding quotas apply across every session for a UID. A transferred session Binder does not grant another UID cancellation or submission authority.

Callbacks are nonblocking/oneway where appropriate, off the main thread, with remote/dead-object and transaction failures handled. Track death recipients, suppress late callbacks, and release each resource once. On revocation, remove queued work and prevent active-result delivery. No plaintext is sent before provider verification and explicit user enablement.

## 8. Profiles and future isolation

The hardened flavor must fail explicit launches of disabled activities/services, remove internal menu/routes, disable boot restoration of excluded features and reject URI/file payloads. A hidden button is insufficient. Inspect the merged manifest and actual APK, including dependency-contributed components. Native HTTP/OCR/TTS code may still be present initially; reachability reduction and binary removal are distinct claims.

An optional later strict-offline APK can omit Internet permission and use verified pack import. An optional isolated inference service can separate downloading authority from inference. Neither guarantee is part of V1.

`android:process=":engine"` alone retains ordinary application permissions. `android:isolatedProcess="true"` provides a process with no permissions of its own, but requires read-only model-descriptor plumbing, native loading/mmap adaptation and reliable worker lifecycle handling. See [service manifest documentation](https://developer.android.com/guide/topics/manifest/service-element#isolated). Do not apply the flag and assume existing app-private file access will continue working. Hard native termination or permission-enforced no-network requirements move this work into the critical path.

## 9. Acceptance cases and evidence

All cases below are planned. Tests use synthetic canaries and malicious fixtures, never real conversations. Record artifact/source IDs, profile, Android/device configuration and observed pass/fail. A passing source scan alone does not establish runtime behavior.

| ID | Scope | Required observation |
|---|---|---|
| AT-01 | V1; repeat for Binder | Input and output canaries absent from release logs, saved state, persistent storage and diagnostic exports across success/error/background paths. |
| AT-02 | V1 | URL-shaped text through every accepted action causes no browser, fetch, download or remote fallback. |
| AT-03 | V1 then Binder | Legacy AIDL cannot bind/run in hardened APK. Later wrong signer, unapproved/revoked identity and package replacement cannot obtain background translation. |
| AT-04 | Binder only | An asynchronous request is authorized/accounted using the incoming UID; a deliberate post-dispatch identity lookup implementation fails the test. |
| AT-05 | V1 session; Binder client | Interleaved requests/cancellations never cross ownership; unknown or other-session IDs have no effect. |
| AT-06 | V1; repeat for Binder | Boundary-sized/oversized Unicode, large output, full queue and rapid submission remain within queue limits without crashing. Binder additionally tests dead callbacks and UID quotas. |
| AT-07 | V1 | A blocked fake native engine times out without delivery; its slot remains occupied until work truly stops. Late completion cannot overwrite a new session. |
| AT-08 | V1 | Read-only, absent flag and editable requests return no translated text with `canReturnText=false`. Later return-capability tests require explicit Replace selection. |
| AT-09 | V1 | Rotation preserves only valid active memory state; close, background expiry and process recreation cannot resurrect imported text. |
| AT-10 | V1 | Missing/corrupt/rejected model fails without networking; changing installed models does not mutate an active request's snapshot. |
| AT-11 | V1 | APK manifest inspection and explicit/internal launch attempts show all excluded capabilities unreachable, including boot-start paths. |
| AT-12 | V1 integration | Collie transfers only selected text via explicit verified provider, preserves original content, never sends/replaces automatically, and handles provider absence/failure. |
| AT-13 | V1 | Unknown language IDs, path-like IDs, unsupported actions, URI grants and wrong payload types cannot escape the text-only contract. |
| AT-14 | V1 | HTML/script/image/link/intent-shaped output renders literally and causes no execution, fetch or implicit navigation. |
| AT-15 | V1 | Cold load, repeated language switches, queued work and cancellation obey route/warm-up counts; measured native retention/memory meet the recorded low-resource budget. |
| AT-16 | V1; later Binder | Deletion before intent dispatch prevents transfer; unsupported disappearing content is excluded. Binder later cancels on deletion/expiry and discards callback-after-deletion races. |
| AT-17 | Binder only | Duplicate active/retained IDs reject; terminal map never exceeds 256 records or five minutes, and contains no payload/hash. Expiry semantics are explicit. |
| AT-18 | V1 | An unverified activity launch displays bounded content but requires visible Translate action; fabricated caller extras cannot enable background or automatic processing. |

Keep tests focused on these actual boundaries. Run affected cases after relevant changes and the defined release set on the final candidate; repeat for a changed artifact or concrete unresolved risk, not merely to accumulate green runs.

## 10. Work packages and coordination

| Task | Dependencies | Deliverable/owner |
|---|---|---|
| SEC-00 | Baseline snapshot | Orchestrator/security lead freezes profile, invariants, text contract and limits. |
| SEC-01 | SEC-00 | Privacy agent removes unsafe logging and implements sensitive lifecycle. |
| SEC-02 | SEC-00 | Platform integrator owns flavor, manifest, routing and legacy-service disablement. |
| SEC-03 | FND-04; EXE-01; MD-05; SEC-01 | Engine agent connects the verified snapshot adapter and model accounting before G2; EXE-01 supplies the bounded gateway/scheduler. |
| INT-01 | SEC-01/02/03 | Android agent integrates visible read-only intents and literal output. |
| COL-01 | INT-01; agreed provider identity/action | Collie adapter verifies provider and applies per-message/expiry eligibility policy. |
| SEC-04 | V1 implementation | Independent reviewer checks final profile and adversarial evidence. |
| IPC-01/02 | Consumer decision; SEC-00 contract revision | Later identity/grants and versioned Binder protocol/scheduler adapter. |
| IPC-03 | IPC-01/02 | Later inline Collie result and deletion/cancellation contract. |
| ISO-01 | Explicit stronger guarantee; model FD design | Optional isolated worker prototype and enforceable-boundary tests. |
| UI-01 | G5 complete, including RL-02 rehearsal and RL-04 final evidence | Theme tokens and appearance; no policy/capability changes. |

This table summarizes domain responsibilities. TASKS.json is the canonical dependency graph, including FND-04 contract integration, EXE-01 scheduler work, COL-00 discovery, and release/update gates. First-release security integration uses INT-01/COL-01 and SEC-04; G5 additionally requires the release evidence and upstream rehearsal. Binder and isolation remain conditional. Use one orchestrator, two nonoverlapping implementation owners and one independent reviewer within four concurrent slots. Handoffs name exact revisions, changed invariants, tests, limitations and upstream-sensitive edits. Security contract changes and shared-file integration are sequential.

Remaining release decisions include supported Android/device floor, agreed measured memory budget, provider package/certificates, language syntax compatibility, upstream native cancellation/cache behavior and whether later disappearing-message lifecycle guarantees are required. Resolve implementation choices from measured evidence; never turn a documented limitation into an unsupported security claim.
