// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator

import dev.davidv.translator.models.HardenedModels
import dev.davidv.translator.models.VerifiedCatalogBridge
import dev.davidv.translator.ui.HardenedVoiceInputUi
import dev.davidv.translator.ui.components.VoiceInputUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Hardened Collieglot application entry point. Keeps all upstream services active while wiring
 * [VerifiedCatalogBridge] into [CatalogRepository], [PackInstaller], [DownloadManager], and
 * external `ModelSetupActivity` store mutations.
 */
class HardenedTranslatorApplication :
  TranslatorApplication(),
  VoiceInputUi {
  private var bridge: VerifiedCatalogBridge? = null
  private val voiceInputUi by lazy { HardenedVoiceInputUi(this) }

  override val preferExternalSpeechApp
    get() = voiceInputUi.preferExternalSpeechApp

  @androidx.compose.runtime.Composable
  override fun SettingsVoiceInputCard(
    catalog: LanguageCatalog,
    sourceLanguages: List<Language>,
    onManageLanguages: () -> Unit,
  ) = voiceInputUi.SettingsVoiceInputCard(catalog, sourceLanguages, onManageLanguages)

  @androidx.compose.runtime.Composable
  override fun LanguageAsrSpeechNote(asrInstalled: Boolean) = voiceInputUi.LanguageAsrSpeechNote(asrInstalled)

  @androidx.compose.runtime.Composable
  override fun VoiceInputSheets(
    language: Language,
    hasBuiltInModelOption: Boolean,
    otherApp: (() -> Unit)?,
    onManageLanguages: (() -> Unit)?,
    showSetupSheet: Boolean,
    onDismissSetupSheet: () -> Unit,
    showPermissionDeniedSheet: Boolean,
    onDismissPermissionDeniedSheet: () -> Unit,
  ) = voiceInputUi.VoiceInputSheets(
    language = language,
    hasBuiltInModelOption = hasBuiltInModelOption,
    otherApp = otherApp,
    onManageLanguages = onManageLanguages,
    showSetupSheet = showSetupSheet,
    onDismissSetupSheet = onDismissSetupSheet,
    showPermissionDeniedSheet = showPermissionDeniedSheet,
    onDismissPermissionDeniedSheet = onDismissPermissionDeniedSheet,
  )

  override fun createVerifiedTranslationHook(): VerifiedTranslationHook =
    VerifiedCatalogBridge.create(
      context = this,
      specsProvider = { catalogRepository.translationPackSpecs() },
    ).also { bridge = it }

  override fun onVerifiedBridgeReady(hook: VerifiedTranslationHook?) {
    val activeBridge = bridge ?: return
    HardenedModels.onStoreChanged = {
      appScope.launch(Dispatchers.IO) {
        activeBridge.syncCatalog(catalogRepository, filePathManager)
      }
    }
  }
}
