// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.davidv.translator.Language
import dev.davidv.translator.LanguageCatalog
import dev.davidv.translator.R
import dev.davidv.translator.localizedName
import dev.davidv.translator.ui.components.AppCard
import dev.davidv.translator.ui.components.VoiceInputUi
import dev.davidv.translator.ui.theme.appCardColor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val SPEECHDOG_PACKAGE = "im.collie.speechdog"
internal const val SPEECHDOG_DOWNLOAD_URL = "https://github.com/0cwa/SpeechDog#download--verification"
private const val VOICE_PREFS_NAME = "collieglot_voice_input_prefs"
private const val KEY_PREFER_EXTERNAL = "prefer_external_speech_app"

internal data class ExternalSpeechState(
  val speechDogInstalled: Boolean,
  val speechDogIsDefaultOrOnly: Boolean,
  val hasAnyExternalApp: Boolean,
  val defaultAppLabel: String?,
  val multipleNoDefault: Boolean,
)

internal sealed class VoiceEngineStatus {
  data class BuiltInAndExternal(
    val languageSummary: String,
    val externalLabel: String?,
    val multipleNoDefault: Boolean,
  ) : VoiceEngineStatus()

  data class BuiltInOnly(
    val languageSummary: String,
  ) : VoiceEngineStatus()

  data class ExternalOnly(
    val externalLabel: String?,
    val multipleNoDefault: Boolean,
  ) : VoiceEngineStatus()

  data object NoSpeechApp : VoiceEngineStatus()

  data object NotSetUp : VoiceEngineStatus()
}

internal fun summarizeLanguageNames(names: List<String>): String =
  when {
    names.isEmpty() -> ""
    names.size <= 3 -> names.joinToString(", ")
    else -> "${names.take(2).joinToString(", ")} +${names.size - 2}"
  }

internal fun resolveVoiceEngineStatus(
  preferExternal: Boolean,
  installedVoiceLanguageNames: List<String>,
  external: ExternalSpeechState,
): VoiceEngineStatus {
  val hasBuiltIn = installedVoiceLanguageNames.isNotEmpty()
  val summary = summarizeLanguageNames(installedVoiceLanguageNames)
  if (preferExternal) {
    return if (external.hasAnyExternalApp) {
      VoiceEngineStatus.ExternalOnly(external.defaultAppLabel, external.multipleNoDefault)
    } else {
      VoiceEngineStatus.NoSpeechApp
    }
  }
  return when {
    hasBuiltIn && external.hasAnyExternalApp ->
      VoiceEngineStatus.BuiltInAndExternal(summary, external.defaultAppLabel, external.multipleNoDefault)
    hasBuiltIn ->
      VoiceEngineStatus.BuiltInOnly(summary)
    external.hasAnyExternalApp ->
      VoiceEngineStatus.ExternalOnly(external.defaultAppLabel, external.multipleNoDefault)
    else ->
      VoiceEngineStatus.NotSetUp
  }
}

internal fun inspectExternalSpeechApps(context: Context): ExternalSpeechState {
  val pm = context.packageManager
  val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
  val activities = pm.queryIntentActivities(intent, 0)
  val speechDogInstalled = activities.any { it.activityInfo?.packageName == SPEECHDOG_PACKAGE }
  if (activities.isEmpty()) {
    return ExternalSpeechState(
      speechDogInstalled = false,
      speechDogIsDefaultOrOnly = false,
      hasAnyExternalApp = false,
      defaultAppLabel = null,
      multipleNoDefault = false,
    )
  }
  val resolved = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
  val resolvedPkg = resolved?.activityInfo?.packageName
  if (resolvedPkg == "android" && activities.size > 1) {
    return ExternalSpeechState(
      speechDogInstalled = speechDogInstalled,
      speechDogIsDefaultOrOnly = false,
      hasAnyExternalApp = true,
      defaultAppLabel = null,
      multipleNoDefault = true,
    )
  }
  val speechDogIsDefaultOrOnly =
    speechDogInstalled &&
      (resolvedPkg == SPEECHDOG_PACKAGE || (activities.size == 1 && activities[0].activityInfo?.packageName == SPEECHDOG_PACKAGE))
  val label =
    resolved?.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() }
      ?: activities.firstOrNull()?.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() }
  return ExternalSpeechState(
    speechDogInstalled = speechDogInstalled,
    speechDogIsDefaultOrOnly = speechDogIsDefaultOrOnly,
    hasAnyExternalApp = true,
    defaultAppLabel = label,
    multipleNoDefault = false,
  )
}

internal fun openExternalUrl(
  context: Context,
  url: String,
) {
  val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
  runCatching { context.startActivity(intent) }.onFailure {
    Toast.makeText(context, context.getString(R.string.voice_input_no_browser), Toast.LENGTH_SHORT).show()
  }
}

internal fun openSpeechDogApp(context: Context) {
  val pm = context.packageManager
  val launchIntent =
    pm.getLaunchIntentForPackage(SPEECHDOG_PACKAGE)
      ?: Intent(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_LAUNCHER)
        .setPackage(SPEECHDOG_PACKAGE)
  launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
  runCatching { context.startActivity(launchIntent) }
}

internal fun openAppPermissionSettings(context: Context) {
  val intent =
    Intent(
      Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
      Uri.fromParts("package", context.packageName, null),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
  runCatching { context.startActivity(intent) }
}

internal class HardenedVoiceInputUi(
  context: Context,
) : VoiceInputUi {
  private val appContext = context.applicationContext
  private val prefs by lazy { appContext.getSharedPreferences(VOICE_PREFS_NAME, Context.MODE_PRIVATE) }
  private val _preferExternal by lazy { MutableStateFlow(prefs.getBoolean(KEY_PREFER_EXTERNAL, false)) }

  override val preferExternalSpeechApp: StateFlow<Boolean> by lazy { _preferExternal.asStateFlow() }

  fun setPreferExternalSpeechApp(preferExternal: Boolean) {
    prefs.edit().putBoolean(KEY_PREFER_EXTERNAL, preferExternal).apply()
    _preferExternal.value = preferExternal
  }

  @Composable
  private fun rememberExternalSpeechState(): ExternalSpeechState {
    val context = LocalContext.current
    var state by remember(context) { mutableStateOf(inspectExternalSpeechApps(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
      state = inspectExternalSpeechApps(context)
    }
    return state
  }

  @OptIn(ExperimentalLayoutApi::class)
  @Composable
  override fun SettingsVoiceInputCard(
    catalog: LanguageCatalog,
    sourceLanguages: List<Language>,
    onManageLanguages: () -> Unit,
  ) {
    val context = LocalContext.current
    val preferExternal by preferExternalSpeechApp.collectAsState()
    val external = rememberExternalSpeechState()
    val installedVoiceNames =
      remember(catalog, sourceLanguages) {
        sourceLanguages
          .filter { catalog.availabilityFor(it)?.asrFiles == true }
          .map { it.localizedName() }
      }
    val status =
      remember(preferExternal, installedVoiceNames, external) {
        resolveVoiceEngineStatus(preferExternal, installedVoiceNames, external)
      }

    AppCard(
      modifier = Modifier.fillMaxWidth().testTag("export-section:Voice input"),
    ) {
      Column(
        modifier = Modifier.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text(
          text = stringResource(R.string.voice_input_settings_title),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
          fontStyle = FontStyle.Italic,
          color = MaterialTheme.colorScheme.primary,
        )

        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            text = stringResource(R.string.voice_input_status_kicker),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          when (status) {
            is VoiceEngineStatus.BuiltInAndExternal -> {
              Text(
                text = stringResource(R.string.voice_input_status_collieglot_for, status.languageSummary),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
              val externalLine =
                if (status.multipleNoDefault || status.externalLabel == null) {
                  stringResource(R.string.voice_input_status_android_asks_other)
                } else {
                  stringResource(R.string.voice_input_status_external_for_other, status.externalLabel)
                }
              Text(
                text = externalLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            is VoiceEngineStatus.BuiltInOnly -> {
              Text(
                text = stringResource(R.string.voice_input_status_collieglot_for, status.languageSummary),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
            }
            is VoiceEngineStatus.ExternalOnly -> {
              val label =
                if (status.multipleNoDefault || status.externalLabel == null) {
                  stringResource(R.string.voice_input_status_android_asks)
                } else {
                  status.externalLabel
                }
              Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
            }
            VoiceEngineStatus.NoSpeechApp -> {
              Text(
                text = stringResource(R.string.voice_input_status_no_speech_app),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            VoiceEngineStatus.NotSetUp -> {
              Text(
                text = stringResource(R.string.voice_input_status_not_set_up),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }

        HorizontalDivider(
          thickness = 1.dp,
          color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )

        Column(
          modifier = Modifier.selectableGroup(),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          VoiceEngineRadioOption(
            selected = !preferExternal,
            title = stringResource(R.string.voice_input_choice_collieglot_title),
            description = stringResource(R.string.voice_input_choice_collieglot_desc),
            onClick = { setPreferExternalSpeechApp(false) },
          )
          VoiceEngineRadioOption(
            selected = preferExternal,
            title = stringResource(R.string.voice_input_choice_external_title),
            description = stringResource(R.string.voice_input_choice_external_desc),
            onClick = { setPreferExternalSpeechApp(true) },
          )
        }

        HorizontalDivider(
          thickness = 1.dp,
          color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )

        FlowRow(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          FilledTonalButton(
            onClick = onManageLanguages,
            modifier = Modifier.heightIn(min = 48.dp),
          ) {
            Text(stringResource(R.string.voice_input_action_voice_models))
          }
          if (external.speechDogInstalled) {
            TextButton(
              onClick = { openSpeechDogApp(context) },
              modifier = Modifier.heightIn(min = 48.dp),
            ) {
              Text(stringResource(R.string.voice_input_action_open_speechdog))
            }
          } else {
            ExternalLinkRow(
              label = stringResource(R.string.voice_input_link_speechdog),
              a11yLabel = stringResource(R.string.voice_input_a11y_get_speechdog),
              onClick = { openExternalUrl(context, SPEECHDOG_DOWNLOAD_URL) },
            )
          }
        }
      }
    }
  }

  @Composable
  override fun LanguageAsrSpeechNote(asrInstalled: Boolean) {
    val context = LocalContext.current
    val external = rememberExternalSpeechState()
    if (external.speechDogInstalled) {
      val textRes =
        if (asrInstalled) {
          R.string.voice_input_lang_note_speechdog_also_installed
        } else {
          R.string.voice_input_lang_note_speechdog_installed
        }
      Text(
        text = stringResource(textRes),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier =
          Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 10.dp)
            .testTag("asr-speechdog-note"),
      )
    } else {
      val linkText = stringResource(R.string.voice_input_link_speechdog)
      val fullText = stringResource(R.string.voice_input_lang_note, linkText)
      val a11yLabel = stringResource(R.string.voice_input_a11y_get_speechdog)
      val primaryColor = MaterialTheme.colorScheme.primary
      val annotated =
        remember(fullText, linkText, primaryColor) {
          buildAnnotatedString {
            append(fullText)
            val start = fullText.indexOf(linkText)
            if (start >= 0) {
              addStyle(
                SpanStyle(
                  color = primaryColor,
                  fontWeight = FontWeight.Medium,
                  textDecoration = TextDecoration.Underline,
                ),
                start = start,
                end = start + linkText.length,
              )
            }
          }
        }
      Box(
        modifier =
          Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClickLabel = a11yLabel, role = Role.Button) {
              openExternalUrl(context, SPEECHDOG_DOWNLOAD_URL)
            }
            .padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 8.dp)
            .testTag("asr-speechdog-note"),
        contentAlignment = Alignment.CenterStart,
      ) {
        Text(
          text = annotated,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }

  @OptIn(ExperimentalMaterial3Api::class)
  @Composable
  override fun VoiceInputSheets(
    language: Language,
    hasBuiltInModelOption: Boolean,
    otherApp: (() -> Unit)?,
    onManageLanguages: (() -> Unit)?,
    showSetupSheet: Boolean,
    onDismissSetupSheet: () -> Unit,
    showPermissionDeniedSheet: Boolean,
    onDismissPermissionDeniedSheet: () -> Unit,
  ) {
    val context = LocalContext.current
    val external = rememberExternalSpeechState()

    if (showSetupSheet) {
      val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
      ModalBottomSheet(
        onDismissRequest = onDismissSetupSheet,
        sheetState = sheetState,
        containerColor = appCardColor(),
      ) {
        Column(
          modifier =
            Modifier
              .fillMaxWidth()
              .padding(start = 24.dp, end = 24.dp, bottom = 24.dp)
              .testTag("voice-setup-sheet"),
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          Text(
            text = stringResource(R.string.voice_input_setup_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text =
              if (hasBuiltInModelOption) {
                stringResource(R.string.voice_input_setup_body_language, language.localizedName())
              } else {
                stringResource(R.string.voice_input_setup_body_generic)
              },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          if (onManageLanguages != null) {
            Button(
              onClick = {
                setPreferExternalSpeechApp(false)
                onDismissSetupSheet()
                onManageLanguages()
              },
              modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
              Text(stringResource(R.string.voice_input_setup_choose_models))
            }
          }
          Text(
            text = stringResource(R.string.voice_input_setup_speechdog_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          ExternalLinkRow(
            label = stringResource(R.string.voice_input_link_speechdog),
            a11yLabel = stringResource(R.string.voice_input_a11y_get_speechdog),
            onClick = { openExternalUrl(context, SPEECHDOG_DOWNLOAD_URL) },
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
          ) {
            TextButton(
              onClick = onDismissSetupSheet,
              modifier = Modifier.heightIn(min = 48.dp),
            ) {
              Text(stringResource(R.string.provider_cancel))
            }
          }
        }
      }
    }

    if (showPermissionDeniedSheet) {
      val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
      ModalBottomSheet(
        onDismissRequest = onDismissPermissionDeniedSheet,
        sheetState = sheetState,
        containerColor = appCardColor(),
      ) {
        Column(
          modifier =
            Modifier
              .fillMaxWidth()
              .padding(start = 24.dp, end = 24.dp, bottom = 24.dp)
              .testTag("voice-permission-denied-sheet"),
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          Text(
            text = stringResource(R.string.voice_input_mic_off_title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text = stringResource(R.string.voice_input_mic_off_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Button(
            onClick = {
              onDismissPermissionDeniedSheet()
              openAppPermissionSettings(context)
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
          ) {
            Text(stringResource(R.string.voice_input_mic_off_open_settings))
          }
          if (otherApp != null && external.hasAnyExternalApp) {
            OutlinedButton(
              onClick = {
                onDismissPermissionDeniedSheet()
                otherApp()
              },
              modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
              val fallbackText =
                if (external.speechDogIsDefaultOrOnly) {
                  stringResource(R.string.voice_input_mic_off_use_speechdog)
                } else {
                  stringResource(R.string.voice_input_mic_off_use_speech_app)
                }
              Text(fallbackText)
            }
          }
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
          ) {
            TextButton(
              onClick = onDismissPermissionDeniedSheet,
              modifier = Modifier.heightIn(min = 48.dp),
            ) {
              Text(stringResource(R.string.provider_cancel))
            }
          }
        }
      }
    }
  }
}

@Composable
private fun VoiceEngineRadioOption(
  selected: Boolean,
  title: String,
  description: String,
  onClick: () -> Unit,
) {
  Row(
    modifier =
      Modifier
        .fillMaxWidth()
        .heightIn(min = 48.dp)
        .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
        .padding(vertical = 6.dp),
    verticalAlignment = Alignment.Top,
    horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    RadioButton(
      selected = selected,
      onClick = null,
      modifier = Modifier.padding(top = 2.dp),
    )
    Column(
      modifier = Modifier.weight(1f),
      verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
      Text(
        text = title,
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.onSurface,
      )
      Text(
        text = description,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun ExternalLinkRow(
  label: String,
  a11yLabel: String,
  onClick: () -> Unit,
) {
  Box(
    modifier =
      Modifier
        .heightIn(min = 48.dp)
        .clickable(role = Role.Button, onClick = onClick)
        .semantics { contentDescription = a11yLabel }
        .padding(horizontal = 4.dp),
    contentAlignment = Alignment.CenterStart,
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.labelLarge,
      color = MaterialTheme.colorScheme.primary,
      textDecoration = TextDecoration.Underline,
    )
  }
}
