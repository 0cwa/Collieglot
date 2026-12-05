/* Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later. */
package dev.davidv.translator

import dev.davidv.translator.models.HardenedModels
import dev.davidv.translator.models.VerifiedCatalogBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Hardened Collieglot application entry point. Keeps all upstream services active while wiring
 * [VerifiedCatalogBridge] into [CatalogRepository], [PackInstaller], [DownloadManager], and
 * external `ModelSetupActivity` store mutations.
 */
class HardenedTranslatorApplication : TranslatorApplication() {
  private var bridge: VerifiedCatalogBridge? = null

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
