// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.ui.components

import androidx.compose.runtime.Composable
import dev.davidv.translator.Language
import dev.davidv.translator.LanguageCatalog
import kotlinx.coroutines.flow.StateFlow

/**
 * Optional hardened-flavor UI seam for voice input preferences, sheets, and contextual hints.
 * Standard upstream builds return null and preserve upstream behavior unchanged.
 */
interface VoiceInputUi {
  val preferExternalSpeechApp: StateFlow<Boolean>

  @Composable
  fun SettingsVoiceInputCard(
    catalog: LanguageCatalog,
    sourceLanguages: List<Language>,
    onManageLanguages: () -> Unit,
  )

  @Composable
  fun LanguageAsrSpeechNote(asrInstalled: Boolean)

  @Composable
  fun VoiceInputSheets(
    language: Language,
    hasBuiltInModelOption: Boolean,
    otherApp: (() -> Unit)?,
    onManageLanguages: (() -> Unit)?,
    showSetupSheet: Boolean,
    onDismissSetupSheet: () -> Unit,
    showPermissionDeniedSheet: Boolean,
    onDismissPermissionDeniedSheet: () -> Unit,
  )
}
