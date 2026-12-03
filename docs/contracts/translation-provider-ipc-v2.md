# Translation provider IPC v2

The v2 provider uses `org.collie.translation.ipc.v2.ITranslationProviderV2` and the explicit action `org.collie.translation.ipc.v2.action.TRANSLATE`. The client verifies the provider package, service, installed APK and current signer before binding. V1 retains its separate action and AIDL and continues to return installed direct routes.

The v2 capability wrapper contains the existing capability fields and an optional `pivotTag`. A successful v2 capability response has protocol version and minimum client version 2. `pivotTag = "en"` allows the client to offer a via-English choice only when both directed models are READY in the same snapshot. Missing or unknown capability values cannot authorize a pivot. Unauthorized clients receive no routes, versions, epochs or pivot tag. An authorized client without a grant receives only the version bounds.

Session opening, acknowledgments, callbacks and results reuse the v1 layouts. A v2 session negotiates version 2 and its grant and capability epochs must match the verified snapshot. Session tokens are specific to their endpoint. A client with a saved pivot choice waits for the verified v2 endpoint before sending text. It never converts the choice into a direct submission or two separate v1 requests.

Each v2 request wraps the existing request and requires an explicit route mode. `DIRECT` (1) uses the selected direct model and `VIA_ENGLISH` (2) uses the exact source to English and English to target models. Missing or unknown modes, self-routes, and pivots with English as an outer endpoint are invalid. The provider checks both installed generations before the first leg. It runs both legs offline under one request deadline and one cancellation token.

Only the final result can reach the callback. Removing a leg or changing the grant retires work and prevents stale result delivery under the existing epoch rules. Model setup still works for the individual direct legs through the v1 onboarding activity.
