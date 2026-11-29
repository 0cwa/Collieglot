# Contract status and integration

The accompanying version 1.0 security and model specifications and seam registry are planning inputs, not evidence of enforcement or approval. The invariant and acceptance-case tables in those specifications define required behavior; the planned invariant-to-case audit below identifies intended coverage, while independent security review and evidence of passing coverage remain outstanding. Limits are provisional and unmeasured. The product handoff supplies the scope and support investigation matrix; language, API, ABI and device promises require measured evidence.

The seam registry assigns one proposed integration owner per seam. Owners must agree changes to inputs, outputs, authority, errors, side effects and lifetimes before dependent work proceeds; update the version and affected acceptance cases together. E-08 requires COL-00 to identify the actual Collie hook. E-09 Binder and E-10 theme are inactive. The registry includes observed source paths and symbols alongside proposals; these do not constitute a completed call-graph trace or enforced dependency policy. In particular, trace coordinator, session, browser, AIDL, HTTP and modality routes and model loaders before declaring the gateway unavoidable. The gateway must accept only text and language IDs, never URLs, paths or Android capabilities; model acquisition remains separate from inference. The specifications define outcomes and cancellation ownership; no runtime interface has yet been implemented.


## Planned invariant coverage audit

These mappings identify intended evidence, not passing tests. Some cases need expansion to cover all words of the invariant; the named task is an additional planned evidence obligation.

| Invariant | Planned cases or evidence |
|---|---|
| S-01 | AT-01, AT-09; planned evidence must inspect telemetry and notifications for input and translated text |
| S-02 | AT-02, AT-10, AT-11, AT-13, AT-14, AT-18 |
| S-03 | AT-03, AT-11; Binder portions conditional |
| S-04 | AT-04, conditional |
| S-05 | AT-05, AT-06, AT-07, AT-17 (Binder); terminal-delivery checks in SEC-03 |
| S-06 | AT-05; Binder repeat |
| S-07 | AT-08, AT-12 |
| S-08 | AT-10, AT-15, M-E06, M-E07 |
| S-09 | AT-07, AT-09, AT-16; Binder repeat |
| S-10 | AT-11, B-E02 |
| S-11 | RL-02 rehearsal and final RL-04 evidence |
| M-01 | M-E01, M-E02, M-E03 |
| M-02 | M-E04 |
| M-03 | M-E05, M-E06, M-E07 |
| M-04 | M-E01–M-E07; MD-02 legacy and asset-type coverage |
| B-01 | B-E01, NB-01 inventory and NB-02 graph review |
| B-02 | B-E02, RL-01 artifact, ABI and signer inventory |
| B-03 | NB-03 workflow credential review |
| U-01 | RL-02 merge ancestry and publication history review |
| U-02 | Seam registry review and RL-01 evidence audit |
| U-03 | RL-02 representative merge and deliberate regression |

## Proposed typed boundary and ownership

`TranslationRequest(session: SessionId, request: RequestId, text: BoundedText, source: AutoOrLanguageId, target: LanguageId)` contains no Android capability or path. The session owns request IDs and cancellation; the scheduler retains bounded text only until terminal completion. `Outcome` is either bounded literal `Success(text)` or a fixed error code from the security specification, delivered at most once to the owning live session. An opaque `GenerationLease` identifies an approved immutable generation and allowed language IDs; the model manager creates it and the engine holds it until native work and lazy reads actually cease, including after timeout. These are proposed interfaces, not existing types or evidence of enforcement.

One integration owner serializes each shared file: platform owns `app/build.gradle.kts`, `AndroidManifest.xml`, `MainActivity.kt`, `ProcessTextActivity.kt`, `SharedPayload.kt`, `TranslatorApplication.kt` and AIDL; native_build owns all consuming Cargo manifests/locks and retains technical responsibility for native build changes, proposing changes to `app/build.gradle.kts` and the manifest through platform; android_security owns `TranslationCoordinator.kt` and `TranslationService.kt`; models owns `PackInstaller.kt` and `CatalogRepository.kt`; native_core owns `CatalogModels.kt` and `app/src/main/bindings/src/uniffi_catalog.rs`. Other owners propose changes through that owner.

## Source trace and remaining work

At baseline, `MainActivity.handleIntent` and `ProcessTextActivity.handleIntent/handleShare` receive intents; `parseSendIntent` classifies shares. `TranslationCoordinator.translateText` calls `TranslationService.translate`, which calls `CatalogModels`' `translateTextWithAlternatives`, then `CatalogHandle::translate_text_with_alternatives` in `uniffi_catalog.rs`, forwarding to `TranslatorSession`. `preloadModel` follows `warmTranslationModels` to `warm_translation_models`. `PackInstaller.installPlan` calls `CatalogRepository.beginInstall`, stages downloads and calls `commitInstall`; `CatalogHandle::open` opens a `TranslatorSession`. These are observed source edges, not proof of complete reachability or verified loading. Additional routes and loader observations follow; complete reachability and runtime behavior remain unverified. Merged manifest and runtime behavior are unverified.


### Additional observed bypasses and loader path

At the reviewed Android baseline, `browser/TranslatorJsBridge.kt` `translateHtmlFragments` and `translateTexts` call `TranslationService` directly, bypassing `TranslationCoordinator`. `http_server.rs` `ForeignServerHost::session` exposes the catalog's `Arc<TranslatorSession>` to translator-rs HTTP; `src/http/api.rs` `translate_one` calls session text or HTML translation directly, and document requests call `translate_document_bytes`. These routes must be removed, disabled or brought under the planned boundary as appropriate; this trace does not establish that any route is disabled.

In translator-rs b0407af, `TranslatorSession::open` builds a catalog snapshot. `warm`, `translate_text` and `translate_text_with_alternatives` take a snapshot and lock the shared engine (`src/session.rs:114,252–290`). `Translator::translate_text_with_alternatives` resolves a plan, then loads it (`crates/translator-translate/src/translate.rs:64–99,685–690`). Plan construction resolves installed catalog files to paths, with a language-pair cache key (`translate.rs:523–565`). `BergamotEngine::load_model_into_cache` skips loading on a key hit and otherwise constructs `SlimtModel` from paths (`bergamot.rs:78–95`). A snapshot is not a verified generation lease. Refresh and catalog replacement swap snapshots while retaining the engine; core language deletion explicitly evicts matching keys. Pair-only cache keys can retain old models across a generation update, so implementation must coordinate invalidation with in-flight work and retain the old generation until all native reads and cached model references cease. The precise native read lifetime remains unverified; do not infer it from constructor return.

### Additional entrypoints, mutation and privacy observations

`ui/TranslationSession.kt` invokes the coordinator for preload, steer, text and image work. `BrowserViewModel` calls `TranslationService` for preload directly. `AidlTranslationService` calls text translation, `DocumentTranslationService` handles documents, and the accessibility and voice interaction overlays invoke image translation. `uniffi_catalog.rs` exports warm, text, HTML, alternatives, steer, mixed text, image and document operations. These source observations identify integration targets, not an exhaustive proof that all callers are mediated.

`CatalogRepository` exposes refresh, install and deletion mutations; `FilePathManager` chooses the base directory and catalog/data paths, including an external Documents location in one configuration. In translator-rs b0407af, `TranslatorSession::commit_install` stages and validates the install root, moves into place, then applies the delete plan; deletion preparation evicts language keys. This ordering alone does not establish atomicity, trust, or safety under concurrent inference.

`TranslationSession.resetInput` cancels the current job and clears input, output and OCR cache; `replaceJob` cancels the previous job. Cancellation does not establish that native work or native reads have stopped. `BergamotEngine` holds a map of `SlimtModel` values, and the translator-rs smoke test describes mapped models persisting until eviction or drop. The Slimt implementation is not locally available, so the exact lifetime of all native reads remains unverified. No runtime pass establishes it.

`TranslationService` logs exceptions and `TranslationSession.steer` logs an error message; content-free diagnostics need review. The source manifest enables backup and references sample rules without active exclusions. The merged APK and actual backup behavior are unverified. These observations do not establish security enforcement.
