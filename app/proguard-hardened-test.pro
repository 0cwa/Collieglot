# Instrumentation inspects and supplies synthetic data to the in-memory session.
-keep class dev.davidv.translator.privacy.SensitiveSession { *; }
# The test runner calls this shared dependency after the target is shrunk.
-keep class androidx.tracing.Trace { *; }
# Shared Kotlin runtime and AndroidX lifecycle APIs are also used by the runner.
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class androidx.lifecycle.** { *; }
-keep class androidx.activity.** { *; }
-keep class androidx.savedstate.** { *; }
-keep class androidx.core.** { *; }
-keep class dev.davidv.translator.privacy.PendingImport { *; }
-keep class dev.davidv.translator.privacy.ImportActivity { *; }
-keep class dev.davidv.translator.HardenedTranslatorApplication { *; }
-keepclassmembers class dev.davidv.translator.TranslatorApplication {
    public *** getVerifiedTranslationHook();
}
# Release-like instrumentation imports approved fixture bytes through the real model manager.
-keep class dev.davidv.translator.models.HardenedModels {
    <init>(android.content.Context);
    *** copyLegacy(...);
    *** activate(...);
    *** gatewaySelection*(...);
    java.util.List installedPacks();
    void remove(java.lang.String);
}
-keep class dev.davidv.translator.models.ModelPack {
    java.lang.String getId();
}
-keep class dev.davidv.translator.models.ModelGenerationStore$Selection { *; }
-keep class dev.davidv.translator.models.QuarantinedPack
# The device test observes existing lease accounting while removing a model.
-keep class dev.davidv.translator.models.ModelGenerationStore {
    public static final dev.davidv.translator.models.ModelGenerationStore INSTANCE;
    java.util.Map leases;
}
# Compose UI test rules call into shared Compose runtime/UI classes that the shrunk target would otherwise drop.
-keep class androidx.compose.ui.** { *; }
-keep class androidx.compose.foundation.** { *; }
-keep class androidx.compose.runtime.** { *; }
