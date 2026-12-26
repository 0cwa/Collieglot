/*
 * Copyright (C) 2024 David V
 * Copyright (C) 2026 Collieglot contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package dev.davidv.translator.ui.screens

import android.content.Context
import android.content.Intent
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.davidv.translator.DictionaryInfo
import dev.davidv.translator.DownloadId
import dev.davidv.translator.DownloadManager
import dev.davidv.translator.DownloadRequest
import dev.davidv.translator.DownloadStatus
import dev.davidv.translator.Feature
import dev.davidv.translator.LangAvailability
import dev.davidv.translator.Language
import dev.davidv.translator.LanguageCatalog
import dev.davidv.translator.LanguageMetadata
import dev.davidv.translator.LanguageMetadataManager
import dev.davidv.translator.LanguageStateManager
import dev.davidv.translator.R
import dev.davidv.translator.SettingsManager
import dev.davidv.translator.TtsVoicePackInfo
import dev.davidv.translator.encodeVoiceOverride
import dev.davidv.translator.inFlightProgress
import dev.davidv.translator.languageNameComparator
import dev.davidv.translator.localizedName
import dev.davidv.translator.parseVoiceOverride
import dev.davidv.translator.ui.components.AppCard
import dev.davidv.translator.ui.components.SamplePlaybackState
import dev.davidv.translator.ui.components.SamplePlayer
import dev.davidv.translator.ui.theme.AppLayout
import dev.davidv.translator.ui.theme.LayoutDensity
import dev.davidv.translator.ui.theme.appCanvasColor
import dev.davidv.translator.ui.theme.appCardColor
import java.io.File
import kotlin.math.roundToInt

private const val ROW_EXPAND_ANIMATION_MS = 160
private const val PPOCR_ENGINE = "ppocr"
private const val MODEL_SETUP_ACTIVITY_CLASS = "dev.davidv.translator.ui.ModelSetupActivity"
private const val EXTRA_MODEL_SETUP_START_ADVANCED = "dev.davidv.translator.model.START_ADVANCED"
private const val MIDDLE_DOT_SEPARATOR = " · "

private fun languageTtsDownloads(
  downloads: Map<DownloadId, DownloadStatus>,
  language: Language,
): Map<DownloadId, DownloadStatus> = downloads.filterKeys { it is DownloadId.Tts && it.language == language }

// A language's voice row stands for all of its queued packs: show the one transferring, else
// one waiting, else a failure to retry.
private fun languageTtsStatus(
  downloads: Map<DownloadId, DownloadStatus>,
  language: Language,
): DownloadStatus? {
  val statuses = languageTtsDownloads(downloads, language).values
  return statuses.firstOrNull { it is DownloadStatus.Running }
    ?: statuses.firstOrNull { it == DownloadStatus.Queued }
    ?: statuses.firstOrNull()
}

private sealed class FavoriteEvent {
  data class Star(
    val language: Language,
  ) : FavoriteEvent()

  data class Unstar(
    val language: Language,
  ) : FavoriteEvent()
}

private data class PendingSharedDelete(
  val language: Language,
  val dictionarySharedWith: List<Language>,
  val asrSharedWith: List<Language>,
  val features: Set<Feature>,
)

private sealed interface PendingModelDelete {
  data class FullLanguage(
    val language: Language,
  ) : PendingModelDelete

  data class Direction(
    val language: Language,
    val toEnglish: Boolean,
  ) : PendingModelDelete
}

private data class PendingTtsVoicePicker(
  val language: Language,
)

private data class PaddleUpgrade(
  val languages: List<Language>,
  val totalBytes: Long,
) {
  companion object {
    val EMPTY = PaddleUpgrade(emptyList(), 0L)
  }
}

private data class TranslationUpgrade(
  val languages: List<Language>,
  val totalBytes: Long,
) {
  companion object {
    val EMPTY = TranslationUpgrade(emptyList(), 0L)
  }
}

private data class TtsUpgrade(
  val languages: List<Language>,
  val totalBytes: Long,
) {
  companion object {
    val EMPTY = TtsUpgrade(emptyList(), 0L)
  }
}

@Composable
internal fun AdvancedModeFilterChip(
  selected: Boolean,
  onToggle: () -> Unit,
  modifier: Modifier = Modifier,
) {
  FilterChip(
    selected = selected,
    onClick = onToggle,
    modifier = modifier.heightIn(min = 36.dp),
    label = {
      Text(
        text = stringResource(R.string.langmgr_advanced_mode),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    },
    leadingIcon =
      if (selected) {
        {
          Icon(
            painter = painterResource(id = R.drawable.check_plain),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
          )
        }
      } else {
        null
      },
    colors =
      FilterChipDefaults.filterChipColors(
        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
        selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
      ),
  )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoicePickerDialog(
  context: Context,
  language: Language,
  catalog: LanguageCatalog,
  languageStateManager: LanguageStateManager,
  settingsManager: SettingsManager,
  downloads: Map<DownloadId, DownloadStatus>,
  onDownloadVoice: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  val regions = catalog.ttsVoicePickerRegions(language.code)
  val installedRegions = catalog.installedTtsVoicePickerRegions(language.code)
  val installedPackIds =
    remember(installedRegions) {
      installedRegions.flatMap { region -> region.voices.map { it.packId } }.toSet()
    }
  val showRegions = regions.size > 1
  val voicesWithRegion =
    remember(regions, showRegions) {
      regions.flatMap { region ->
        region.voices.map { pack -> VoiceWithRegion(pack, region.displayName.takeIf { showRegions }) }
      }
    }
  val downloaded = voicesWithRegion.filter { it.pack.packId in installedPackIds }
  val available = voicesWithRegion.filterNot { it.pack.packId in installedPackIds }

  val settings by settingsManager.settings.collectAsState()
  val override = parseVoiceOverride(settings.ttsVoiceOverrides[language.code])
  val installedVoiceNames = downloaded.map { it.pack.voiceName }
  val effectiveDefaultVoiceName =
    override?.voiceName?.takeIf { it in installedVoiceNames }
      ?: installedVoiceNames.minOrNull()

  val initialDefaultVoiceName =
    remember(language.code) {
      val initialOverride =
        parseVoiceOverride(settingsManager.settings.value.ttsVoiceOverrides[language.code])
      val initialNames =
        catalog
          .installedTtsVoicePickerRegions(language.code)
          .flatMap { region -> region.voices.map { it.voiceName } }
      initialOverride?.voiceName?.takeIf { it in initialNames } ?: initialNames.minOrNull()
    }

  val orderedDownloaded =
    downloaded.sortedWith(
      compareByDescending<VoiceWithRegion> { it.pack.voiceName == initialDefaultVoiceName }
        .thenBy { it.regionName ?: "" }
        .thenBy { it.pack.displayName },
    )
  val orderedAvailable =
    available.sortedWith(
      compareBy<VoiceWithRegion> { it.regionName ?: "" }
        .thenBy { it.pack.displayName },
    )

  val playerScope = rememberCoroutineScope()
  val samplePlayer =
    remember(language.code) {
      SamplePlayer(
        cacheRoot = File(context.cacheDir, "tts_samples"),
        scope = playerScope,
      )
    }
  DisposableEffect(samplePlayer) {
    onDispose { samplePlayer.release() }
  }

  val setDefault: (String, String) -> Unit = { packId, voiceName ->
    settingsManager.update { current ->
      current.copy(
        ttsVoiceOverrides =
          current.ttsVoiceOverrides + (language.code to encodeVoiceOverride(packId, voiceName)),
      )
    }
  }

  BasicAlertDialog(onDismissRequest = onDismiss) {
    Surface(
      modifier = Modifier.testTag("export-section:Voice picker"),
      shape = RoundedCornerShape(24.dp),
      color = MaterialTheme.colorScheme.surfaceContainerHigh,
      tonalElevation = 6.dp,
    ) {
      Column(
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = stringResource(R.string.langmgr_voices_for_language, language.localizedName()),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
          )
          FilledTonalIconButton(
            onClick = onDismiss,
            modifier = Modifier.size(48.dp),
            colors =
              IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
              ),
          ) {
            Icon(
              painter = painterResource(id = R.drawable.cancel),
              contentDescription = stringResource(R.string.a11y_close),
              modifier = Modifier.size(20.dp),
            )
          }
        }
        Spacer(modifier = Modifier.height(16.dp))
        Column(
          modifier =
            Modifier
              .heightIn(max = 520.dp)
              .verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          val dimAvailable = orderedDownloaded.isNotEmpty()
          if (orderedDownloaded.isNotEmpty()) {
            VoiceSectionHeader(stringResource(R.string.voice_section_downloaded))
            orderedDownloaded.forEach { entry ->
              VoiceRow(
                voice = entry,
                isInstalled = true,
                isDefault = entry.pack.voiceName == effectiveDefaultVoiceName,
                dimmed = false,
                player = samplePlayer,
                onTap = { setDefault(entry.pack.packId, entry.pack.voiceName) },
                downloadStatus = VoiceRowStatus.Idle,
                onAction = {
                  if (entry.pack.voiceName == effectiveDefaultVoiceName) {
                    val nextPack =
                      downloaded.firstOrNull { it.pack.packId != entry.pack.packId }?.pack
                    settingsManager.update { current ->
                      val newOverrides =
                        if (nextPack != null) {
                          current.ttsVoiceOverrides +
                            (language.code to encodeVoiceOverride(nextPack.packId, nextPack.voiceName))
                        } else {
                          current.ttsVoiceOverrides - language.code
                        }
                      current.copy(ttsVoiceOverrides = newOverrides)
                    }
                  }
                  languageStateManager.deleteTtsPack(language, entry.pack.packId)
                },
              )
            }
          }
          if (orderedAvailable.isNotEmpty()) {
            if (orderedDownloaded.isNotEmpty()) {
              HorizontalDivider(
                thickness = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant,
                modifier = Modifier.padding(vertical = 8.dp),
              )
            }
            VoiceSectionHeader(stringResource(R.string.voice_section_available))
            orderedAvailable.forEach { entry ->
              val downloadStatus =
                when (val status = downloads[DownloadId.Tts(language, entry.pack.packId)]) {
                  is DownloadStatus.Running -> VoiceRowStatus.Active(status.fraction)
                  DownloadStatus.Queued -> VoiceRowStatus.Queued
                  is DownloadStatus.Failed, null -> VoiceRowStatus.Idle
                }
              VoiceRow(
                voice = entry,
                isInstalled = false,
                isDefault = false,
                dimmed = dimAvailable,
                player = samplePlayer,
                onTap = null,
                onAction = {
                  if (downloadStatus == VoiceRowStatus.Idle) {
                    onDownloadVoice(entry.pack.packId)
                  }
                },
                downloadStatus = downloadStatus,
              )
            }
          }
        }
      }
    }
  }
}

private data class VoiceWithRegion(
  val pack: TtsVoicePackInfo,
  val regionName: String?,
)

@Composable
private fun VoiceSectionHeader(label: String) {
  Text(
    text = label,
    style = MaterialTheme.typography.labelMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    fontWeight = FontWeight.SemiBold,
    letterSpacing = 0.8.sp,
    modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
  )
}

private sealed interface VoiceRowStatus {
  data object Idle : VoiceRowStatus

  data class Active(
    val progress: Float,
  ) : VoiceRowStatus

  data object Queued : VoiceRowStatus
}

@Composable
private fun VoiceRow(
  voice: VoiceWithRegion,
  isInstalled: Boolean,
  isDefault: Boolean,
  dimmed: Boolean,
  player: SamplePlayer,
  onTap: (() -> Unit)?,
  onAction: () -> Unit,
  downloadStatus: VoiceRowStatus,
) {
  val pack = voice.pack
  val rowModifier =
    if (onTap != null && !isDefault) {
      Modifier.fillMaxWidth().clickable(onClick = onTap)
    } else {
      Modifier.fillMaxWidth()
    }
  val nameColor =
    if (dimmed) {
      MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
    } else {
      MaterialTheme.colorScheme.onSurface
    }
  val metaColor =
    if (dimmed) {
      MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
    } else {
      MaterialTheme.colorScheme.onSurfaceVariant
    }
  val iconTint =
    if (dimmed) {
      MaterialTheme.colorScheme.onSurfaceVariant
    } else {
      LocalContentColor.current
    }
  val nameWeight = if (isInstalled) FontWeight.SemiBold else FontWeight.Normal
  val qualityText = formatQualityLabelText(pack.quality)
  val sizeText = formatSizeText((if (isInstalled) pack.sizeBytes else pack.downloadSizeBytes).toLong())
  val speakerCount = pack.speakerCount.toInt()
  val speakerCountLabel = pluralStringResource(R.plurals.langmgr_voice_speaker_count, speakerCount, speakerCount)
  val metaParts =
    buildList {
      add(qualityText)
      add(sizeText)
      if (speakerCount > 1) {
        add(speakerCountLabel)
      }
      voice.regionName?.let { add(it) }
    }

  Row(
    modifier = rowModifier.heightIn(min = 56.dp).padding(vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(
      modifier = Modifier.weight(1f),
      verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          text = pack.displayName,
          style = MaterialTheme.typography.bodyLarge,
          fontWeight = nameWeight,
          color = nameColor,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f, fill = false),
        )
        if (isDefault) {
          StatusBadge(
            text = stringResource(R.string.langmgr_default),
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
          )
        }
      }
      Text(
        text = metaParts.joinToString(MIDDLE_DOT_SEPARATOR),
        style = MaterialTheme.typography.bodySmall,
        color = metaColor,
      )
    }
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.End,
    ) {
      SampleButton(
        packId = pack.packId,
        sampleUrl = pack.sampleUrl,
        player = player,
        tint = iconTint,
      )
      val actionIcon = if (isInstalled) R.drawable.delete else R.drawable.download
      val actionDescription =
        stringResource(if (isInstalled) R.string.a11y_delete_voice else R.string.a11y_download_voice)
      when (downloadStatus) {
        is VoiceRowStatus.Active -> {
          Box(
            modifier = Modifier.size(48.dp),
            contentAlignment = Alignment.Center,
          ) {
            CircularProgressIndicator(
              progress = { downloadStatus.progress },
              modifier = Modifier.size(20.dp),
              strokeWidth = 2.dp,
              color = MaterialTheme.colorScheme.primary,
            )
          }
        }

        VoiceRowStatus.Queued -> {
          Box(
            modifier = Modifier.size(48.dp),
            contentAlignment = Alignment.Center,
          ) {
            CircularProgressIndicator(
              modifier = Modifier.size(20.dp),
              strokeWidth = 2.dp,
              color = iconTint.copy(alpha = 0.5f),
            )
          }
        }

        VoiceRowStatus.Idle -> {
          IconButton(
            onClick = onAction,
            modifier = Modifier.size(48.dp),
          ) {
            Icon(
              painter = painterResource(id = actionIcon),
              contentDescription = actionDescription,
              modifier = Modifier.size(20.dp),
              tint = if (isInstalled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun SampleButton(
  packId: String,
  sampleUrl: String?,
  player: SamplePlayer,
  tint: Color = LocalContentColor.current,
) {
  val size = 48.dp
  if (sampleUrl == null) {
    Spacer(modifier = Modifier.size(size))
    return
  }
  val state = player.state
  val isLoading = state is SamplePlaybackState.Loading && state.packId == packId
  val isPlaying = state is SamplePlaybackState.Playing && state.packId == packId
  IconButton(
    onClick = { player.toggle(packId, sampleUrl) },
    modifier = Modifier.size(size),
  ) {
    if (isLoading) {
      CircularProgressIndicator(
        modifier = Modifier.size(18.dp),
        strokeWidth = 2.dp,
        color = tint,
      )
    } else {
      val iconRes = if (isPlaying) R.drawable.stop else R.drawable.volume_up
      val description = stringResource(if (isPlaying) R.string.a11y_stop_sample else R.string.a11y_play_sample)
      Icon(
        painter = painterResource(id = iconRes),
        contentDescription = description,
        modifier = Modifier.size(20.dp),
        tint = tint,
      )
    }
  }
}

@Composable
private fun FavoriteButton(
  isFavorite: Boolean,
  language: Language,
  onEvent: (FavoriteEvent) -> Unit,
) {
  IconButton(
    onClick = {
      if (isFavorite) {
        onEvent(FavoriteEvent.Unstar(language))
      } else {
        onEvent(FavoriteEvent.Star(language))
      }
    },
    modifier = Modifier.size(AppLayout.dimens.assetRowButtonSize),
  ) {
    Icon(
      painter = painterResource(id = if (isFavorite) R.drawable.star_filled else R.drawable.star),
      contentDescription =
        stringResource(if (isFavorite) R.string.a11y_favorite_remove else R.string.a11y_favorite_add),
      tint = if (isFavorite) Color.Unspecified else MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.size(20.dp),
    )
  }
}

@Composable
private fun StatusBadge(
  text: String,
  containerColor: Color,
  contentColor: Color,
  @DrawableRes iconRes: Int? = null,
) {
  Surface(
    shape = RoundedCornerShape(8.dp),
    color = containerColor,
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      if (iconRes != null) {
        Icon(
          painter = painterResource(id = iconRes),
          contentDescription = null,
          tint = contentColor,
          modifier = Modifier.size(12.dp),
        )
      }
      Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = contentColor,
        maxLines = 1,
      )
    }
  }
}

private data class LanguageExtraRow(
  val label: String,
  val secondaryLabel: String? = null,
  val verified: Boolean = false,
  val installed: Boolean,
  val downloadStatus: DownloadStatus?,
  val onDownload: () -> Unit,
  val onInstalledAction: () -> Unit,
  val onCancel: () -> Unit,
  @DrawableRes val installedIconRes: Int = R.drawable.delete,
  val installedDescription: String,
  val downloadDescription: String? = null,
  val actionTag: String? = null,
)

@Immutable
private data class LanguageAssetRow(
  val language: Language,
  val availability: LangAvailability,
  val dictionaryInfo: DictionaryInfo?,
  val translationVisible: Boolean,
  val dictionaryVisible: Boolean,
  val ttsVisible: Boolean,
  val asrVisible: Boolean,
  val translationSizeBytes: Long,
  val ttsSizeBytes: Long,
  val isOneWayOnly: Boolean,
  val hasToEnglishDirection: Boolean,
  val hasFromEnglishDirection: Boolean,
  val toEnglishSizeBytes: Long,
  val fromEnglishSizeBytes: Long,
  val isToEnglishVerified: Boolean,
  val isFromEnglishVerified: Boolean,
  val asrSizeBytes: Long,
) {
  val hasToEnglish: Boolean get() = availability.hasToEnglish
  val hasFromEnglish: Boolean get() = availability.hasFromEnglish
  val translationInstalledAny: Boolean get() = translationVisible && availability.translatorFiles
  val isTranslationPartiallyInstalled: Boolean
    get() =
      translationVisible &&
        !isOneWayOnly &&
        hasToEnglishDirection &&
        hasFromEnglishDirection &&
        (hasToEnglish != hasFromEnglish)
  val isTranslationFullyInstalled: Boolean
    get() =
      translationVisible &&
        when {
          isOneWayOnly -> hasToEnglish
          hasToEnglishDirection && hasFromEnglishDirection -> hasToEnglish && hasFromEnglish
          else -> availability.translatorFiles
        }
  val dictionaryInstalled: Boolean get() = dictionaryVisible && availability.dictionaryFiles
  val ttsInstalled: Boolean get() = ttsVisible && availability.ttsFiles
  val asrInstalled: Boolean get() = asrVisible && availability.asrFiles
  val hasAnyInstalled: Boolean get() = translationInstalledAny || dictionaryInstalled || ttsInstalled || asrInstalled
  val visibleFeatureCount: Int get() = listOf(translationVisible, dictionaryVisible, ttsVisible, asrVisible).count { it }
  val installedFeatureCount: Int
    get() = listOf(isTranslationFullyInstalled, dictionaryInstalled, ttsInstalled, asrInstalled).count { it }
  val fullyInstalled: Boolean get() = visibleFeatureCount > 0 && installedFeatureCount == visibleFeatureCount
  val missingDirectionSizeBytes: Long
    get() =
      when {
        !isTranslationPartiallyInstalled -> 0L
        !hasToEnglish -> toEnglishSizeBytes
        else -> fromEnglishSizeBytes
      }
  val displayTranslationSizeBytes: Long
    get() =
      if (translationSizeBytes > 0L) {
        translationSizeBytes
      } else {
        (if (hasToEnglishDirection) toEnglishSizeBytes else 0L) +
          (if (hasFromEnglishDirection) fromEnglishSizeBytes else 0L)
      }
  val installedTranslationSizeBytes: Long
    get() =
      when {
        !translationInstalledAny -> 0L
        isTranslationPartiallyInstalled -> if (hasToEnglish) toEnglishSizeBytes else fromEnglishSizeBytes
        translationSizeBytes > 0L -> translationSizeBytes
        else -> (if (hasToEnglish) toEnglishSizeBytes else 0L) + (if (hasFromEnglish) fromEnglishSizeBytes else 0L)
      }
  val installedTotalSizeBytes: Long
    get() =
      installedTranslationSizeBytes +
        (if (dictionaryInstalled) dictionaryInfo?.size ?: 0L else 0L) +
        (if (ttsInstalled) ttsSizeBytes else 0L) +
        (if (asrInstalled) asrSizeBytes else 0L)
  val isTranslationVerified: Boolean
    get() =
      when {
        isOneWayOnly -> isToEnglishVerified
        hasToEnglishDirection && hasFromEnglishDirection -> isToEnglishVerified && isFromEnglishVerified
        hasToEnglishDirection -> isToEnglishVerified
        hasFromEnglishDirection -> isFromEnglishVerified
        else -> false
      }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LanguageAssetManagerScreen(
  context: Context,
  languageStateManager: LanguageStateManager,
  languageMetadataManager: LanguageMetadataManager,
  settingsManager: SettingsManager,
  downloadManager: DownloadManager,
  listHeader: (@Composable () -> Unit)? = null,
  onBack: (() -> Unit)? = null,
  showTopBar: Boolean = true,
  advancedMode: Boolean? = null,
  onAdvancedModeChange: ((Boolean) -> Unit)? = null,
) {
  var internalAdvancedMode by rememberSaveable { mutableStateOf(false) }
  val isAdvanced = advancedMode ?: internalAdvancedMode
  val setAdvanced: (Boolean) -> Unit = onAdvancedModeChange ?: { internalAdvancedMode = it }

  val content: @Composable (Modifier) -> Unit = { contentModifier ->
    LanguageAssetManagerBody(
      context = context,
      languageStateManager = languageStateManager,
      languageMetadataManager = languageMetadataManager,
      settingsManager = settingsManager,
      downloadManager = downloadManager,
      isAdvanced = isAdvanced,
      showInlineAdvancedChip = !showTopBar && onAdvancedModeChange == null,
      onToggleAdvanced = { setAdvanced(!isAdvanced) },
      listHeader = listHeader,
      modifier = contentModifier,
    )
  }

  if (showTopBar) {
    Scaffold(
      containerColor = appCanvasColor(),
      topBar = {
        TopAppBar(
          title = {
            Text(
              text = stringResource(R.string.langmgr_title),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          },
          colors =
            TopAppBarDefaults.topAppBarColors(
              containerColor = appCanvasColor(),
            ),
          navigationIcon = {
            if (onBack != null) {
              IconButton(
                onClick = onBack,
                modifier = Modifier.size(48.dp),
              ) {
                Icon(
                  painter = painterResource(id = R.drawable.arrow_back),
                  contentDescription = stringResource(R.string.a11y_back),
                )
              }
            }
          },
          actions = {
            AdvancedModeFilterChip(
              selected = isAdvanced,
              onToggle = { setAdvanced(!isAdvanced) },
              modifier = Modifier.padding(end = 12.dp),
            )
          },
        )
      },
    ) { paddingValues ->
      content(Modifier.fillMaxSize().padding(paddingValues).imePadding())
    }
  } else {
    content(Modifier.fillMaxSize().imePadding())
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LanguageAssetManagerBody(
  context: Context,
  languageStateManager: LanguageStateManager,
  languageMetadataManager: LanguageMetadataManager,
  settingsManager: SettingsManager,
  downloadManager: DownloadManager,
  isAdvanced: Boolean,
  showInlineAdvancedChip: Boolean,
  onToggleAdvanced: () -> Unit,
  listHeader: (@Composable () -> Unit)?,
  modifier: Modifier = Modifier,
) {
  val dimens = AppLayout.dimens
  val catalog by languageStateManager.catalog.collectAsState()
  val languageMetadata by languageMetadataManager.metadata.collectAsState()
  val downloads by downloadManager.state.collectAsState()
  val expandedLanguages = remember { mutableStateMapOf<String, Boolean>() }
  val listState = rememberLazyListState()
  var filterQuery by rememberSaveable { mutableStateOf("") }
  var pendingSharedDelete by remember { mutableStateOf<PendingSharedDelete?>(null) }
  var pendingModelDelete by remember { mutableStateOf<PendingModelDelete?>(null) }
  var pendingTtsVoicePicker by remember { mutableStateOf<PendingTtsVoicePicker?>(null) }

  val manualImportIntent =
    remember(context) {
      Intent()
        .setClassName(context, MODEL_SETUP_ACTIVITY_CLASS)
        .takeIf { it.resolveActivity(context.packageManager) != null }
    }

  // Re-check the filesystem on entry: install state can drift without a
  // download event (files lost to storage issues, a newly fetched catalog
  // orphaning an on-disk variant), and this screen is where that surfaces
  // as the repair banner.
  LaunchedEffect(Unit) {
    languageStateManager.refreshLanguageAvailability()
  }

  // Toggling Advanced inserts the manual-import card above the first language
  // section. LazyColumn anchors the existing first visible item, pushing the
  // new card above the viewport unless we scroll back to item 0 after layout.
  var wasAdvanced by remember { mutableStateOf(isAdvanced) }
  LaunchedEffect(isAdvanced) {
    val justEnabled = isAdvanced && !wasAdvanced
    wasAdvanced = isAdvanced
    if (justEnabled && manualImportIntent != null && listState.firstVisibleItemIndex <= 1) {
      withFrameNanos { }
      listState.animateScrollToItem(0)
    }
  }

  val normalizedFilter = filterQuery.trim().lowercase()
  val rows =
    remember(catalog, normalizedFilter) {
      catalog.languageRows
        .sortedWith(compareBy(languageNameComparator()) { it.language.localizedName() })
        .mapNotNull { entry ->
          val language = entry.language
          val availability = entry.availability
          val dictInfo = catalog.dictionaryInfoFor(language)
          val translationVisible = !language.isEnglish
          val dictionaryVisible = dictInfo != null
          val ttsVisible = catalog.hasTtsVoices(language.code)
          val asrVisible = catalog.hasSpeechModel(language.code)
          if (!translationVisible && !dictionaryVisible && !ttsVisible && !asrVisible) {
            null
          } else {
            LanguageAssetRow(
              language = language,
              availability = availability,
              dictionaryInfo = dictInfo,
              translationVisible = translationVisible,
              dictionaryVisible = dictionaryVisible,
              ttsVisible = ttsVisible,
              asrVisible = asrVisible,
              translationSizeBytes = catalog.sizeBytesForFeature(language.code, Feature.CORE),
              ttsSizeBytes = catalog.sizeBytesForFeature(language.code, Feature.TTS),
              isOneWayOnly = catalog.isOneWayOnly(language),
              hasToEnglishDirection = catalog.hasToEnglishDirection(language),
              hasFromEnglishDirection = catalog.hasFromEnglishDirection(language),
              toEnglishSizeBytes = catalog.directionSizeBytes(language, toEnglish = true),
              fromEnglishSizeBytes = catalog.directionSizeBytes(language, toEnglish = false),
              isToEnglishVerified = catalog.isDirectionVerified(language, toEnglish = true),
              isFromEnglishVerified = catalog.isDirectionVerified(language, toEnglish = false),
              asrSizeBytes = catalog.sizeBytesForFeature(language.code, Feature.ASR),
            )
          }
        }.filter { row ->
          if (normalizedFilter.isBlank()) {
            true
          } else {
            val language = row.language
            val haystack =
              listOf(language.localizedName(), language.displayName, language.shortDisplayName, language.code)
                .joinToString(" ")
                .lowercase()
            normalizedFilter in haystack
          }
        }
    }

  val installedRows = remember(rows) { rows.filter { it.hasAnyInstalled } }
  val availableRows = remember(rows) { rows.filterNot { it.hasAnyInstalled } }
  val totalInstalledBytes = remember(installedRows) { installedRows.sumOf { it.installedTotalSizeBytes } }

  // Packs with files on disk but missing required ones (partial download, or a
  // catalog change that orphaned the installed variant): without a repair these
  // read as not-installed and their feature silently stops working (issue #246).
  // Suppress the banner while other downloads are in flight so finishing one
  // direction of a bidirectional language doesn't flash a false alarm.
  val hasActiveNonRepairDownload =
    downloads.any { (id, status) ->
      id != DownloadId.Repair && (status is DownloadStatus.Queued || status is DownloadStatus.Running)
    }
  val repairPlanSize =
    remember(catalog) {
      catalog.planRepair().takeIf { it.tasks.isNotEmpty() }?.totalSize?.toLong() ?: 0L
    }

  val ppocrModelUpgrade =
    remember(catalog, rows) {
      val languages =
        rows
          .filter { PPOCR_ENGINE in catalog.installedOcrEngines(it.language.code) }
          .map { it.language }
      val plan = catalog.planOcrEngineUpgrades(languages.map { it.code }, PPOCR_ENGINE)
      if (plan.tasks.isEmpty()) {
        PaddleUpgrade.EMPTY
      } else {
        PaddleUpgrade(languages = languages, totalBytes = plan.totalSize.toLong())
      }
    }

  val translationUpgrade =
    remember(catalog, rows) {
      val codes = catalog.translationUpgradeLanguageCodes().toSet()
      val languages = rows.map { it.language }.filter { it.code in codes }
      val plan = catalog.planTranslationUpgrades(languages.map { it.code })
      if (plan.tasks.isEmpty()) {
        TranslationUpgrade.EMPTY
      } else {
        TranslationUpgrade(languages = languages, totalBytes = plan.totalSize.toLong())
      }
    }

  val ttsUpgrade =
    remember(catalog, rows) {
      val codes = catalog.ttsUpgradeLanguageCodes().toSet()
      val languages = rows.map { it.language }.filter { it.code in codes }
      val plan = catalog.planTtsUpgrades(languages.map { it.code })
      if (plan.tasks.isEmpty()) {
        TtsUpgrade.EMPTY
      } else {
        TtsUpgrade(languages = languages, totalBytes = plan.totalSize.toLong())
      }
    }

  val sharedDictionaryUsersByLanguageCode =
    remember(rows) {
      rows
        .asSequence()
        .filter { it.dictionaryInstalled }
        .groupBy { it.language.dictionaryCode }
        .mapValues { (_, installedDictRows) ->
          installedDictRows
            .map { it.language }
            .sortedBy { it.displayName }
        }.flatMap { (_, languages) ->
          languages.map { language ->
            language.code to languages.filter { it.code != language.code }
          }
        }.toMap()
    }

  // Sharing a model with a language nobody set up is not worth a warning.
  fun asrSharedWith(language: Language): List<Language> =
    catalog.speechModelLanguages(language.code).filter {
      it.code != language.code && (it.isEnglish || catalog.availabilityFor(it)?.translatorFiles == true)
    }

  fun deleteFeatures(
    language: Language,
    features: Set<Feature>,
  ) = features.forEach { feature ->
    when (feature) {
      Feature.CORE -> languageStateManager.deleteLanguage(language)
      Feature.TTS -> languageStateManager.deleteTts(language)
      Feature.ASR -> languageStateManager.deleteAsr(language)
      Feature.DICTIONARY -> languageStateManager.deleteDict(language)
    }
  }

  fun requestDelete(
    language: Language,
    features: Set<Feature>,
  ) {
    val dictionarySharedWith =
      if (Feature.DICTIONARY in features) sharedDictionaryUsersByLanguageCode[language.code].orEmpty() else emptyList()
    val asrSharedWith = if (Feature.ASR in features) asrSharedWith(language) else emptyList()
    if (dictionarySharedWith.isEmpty() && asrSharedWith.isEmpty()) {
      deleteFeatures(language, features)
    } else {
      pendingSharedDelete = PendingSharedDelete(language, dictionarySharedWith, asrSharedWith, features)
    }
  }

  val onFavorite: (FavoriteEvent) -> Unit = { event ->
    when (event) {
      is FavoriteEvent.Star -> {
        val current = languageMetadata[event.language] ?: LanguageMetadata()
        languageMetadataManager.updateLanguage(event.language, current.copy(favorite = true))
      }

      is FavoriteEvent.Unstar -> {
        val current = languageMetadata[event.language] ?: LanguageMetadata()
        languageMetadataManager.updateLanguage(event.language, current.copy(favorite = false))
      }
    }
  }

  PullToRefreshBox(
    isRefreshing = downloads[DownloadId.Catalog].inFlightProgress != null,
    onRefresh = { downloadManager.enqueue(DownloadRequest.Catalog) },
    modifier = modifier,
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxSize()
          .padding(horizontal = dimens.assetListHorizontalPadding),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        LanguageFilterField(
          query = filterQuery,
          onQueryChange = { filterQuery = it },
          modifier = Modifier.weight(1f),
        )
        if (showInlineAdvancedChip) {
          AdvancedModeFilterChip(
            selected = isAdvanced,
            onToggle = onToggleAdvanced,
          )
        }
      }

      LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        if (listHeader != null) {
          item(key = "list-header") { listHeader() }
        }
        if (isAdvanced && manualImportIntent != null) {
          item(key = "manual-import-row") {
            ManualImportActionCard(
              onClick = {
                context.startActivity(
                  Intent(manualImportIntent).putExtra(EXTRA_MODEL_SETUP_START_ADVANCED, true),
                )
              },
            )
          }
        }

        if (repairPlanSize > 0L && !hasActiveNonRepairDownload) {
          item(key = "repair-banner") {
            RepairCard(
              totalBytes = repairPlanSize,
              isDownloading = downloads[DownloadId.Repair].inFlightProgress != null,
              onRepair = { downloadManager.enqueue(DownloadRequest.Repair) },
            )
          }
        }

        if (ppocrModelUpgrade.languages.isNotEmpty()) {
          item(key = "ppocr-upgrade") {
            UpgradeCard(
              text = stringResource(R.string.langmgr_ocr_upgrade_available),
              totalBytes = ppocrModelUpgrade.totalBytes,
              isDownloading = downloads[DownloadId.OcrUpgrade(PPOCR_ENGINE)].inFlightProgress != null,
              onDownload = {
                downloadManager.enqueue(DownloadRequest.OcrUpgrade(ppocrModelUpgrade.languages, PPOCR_ENGINE))
              },
            )
          }
        }

        if (translationUpgrade.languages.isNotEmpty()) {
          item(key = "translation-upgrade") {
            UpgradeCard(
              text =
                stringResource(
                  R.string.langmgr_translation_upgrade_available,
                  translationUpgrade.languages.joinToString(", ") { it.localizedName() },
                ),
              totalBytes = translationUpgrade.totalBytes,
              isDownloading = downloads[DownloadId.TranslationUpgrade].inFlightProgress != null,
              onDownload = {
                downloadManager.enqueue(DownloadRequest.TranslationUpgrade(translationUpgrade.languages))
              },
            )
          }
        }

        if (ttsUpgrade.languages.isNotEmpty()) {
          item(key = "tts-upgrade") {
            UpgradeCard(
              text =
                stringResource(
                  R.string.langmgr_tts_upgrade_available,
                  ttsUpgrade.languages.joinToString(", ") { it.localizedName() },
                ),
              totalBytes = ttsUpgrade.totalBytes,
              isDownloading = downloads[DownloadId.TtsUpgrade].inFlightProgress != null,
              onDownload = {
                downloadManager.enqueue(DownloadRequest.TtsUpgrade(ttsUpgrade.languages))
              },
            )
          }
        }

        if (rows.isEmpty() && filterQuery.isNotBlank()) {
          item(key = "empty-search") {
            EmptySearchCard(
              query = filterQuery.trim(),
              onClearSearch = { filterQuery = "" },
            )
          }
        }

        if (installedRows.isNotEmpty()) {
          item(key = "section-installed") {
            val countLabel =
              pluralStringResource(
                R.plurals.langmgr_installed_language_count,
                installedRows.size,
                installedRows.size,
              )
            val summary =
              stringResource(
                R.string.langmgr_installed_summary,
                countLabel,
                formatSizeText(totalInstalledBytes),
              )
            LanguageSectionHeader(
              title = stringResource(R.string.langmgr_section_installed),
              summary = summary,
              accent = true,
            )
          }
          items(installedRows, key = { it.language.code }) { row ->
            LanguageAssetItem(
              row = row,
              isAdvanced = isAdvanced,
              expanded = expandedLanguages[row.language.code] == true,
              isFavorite = languageMetadata[row.language]?.favorite ?: false,
              downloads = downloads,
              catalog = catalog,
              downloadManager = downloadManager,
              onToggleExpanded = {
                val current = expandedLanguages[row.language.code] == true
                expandedLanguages[row.language.code] = !current
              },
              onFavorite = onFavorite,
              onRequestDeleteLanguage = { pendingModelDelete = PendingModelDelete.FullLanguage(row.language) },
              onRequestDeleteDirection = { toEnglish ->
                pendingModelDelete = PendingModelDelete.Direction(row.language, toEnglish)
              },
              onRequestDeleteFeatures = { features -> requestDelete(row.language, features) },
              onOpenVoicePicker = { pendingTtsVoicePicker = PendingTtsVoicePicker(row.language) },
            )
          }
        }

        if (availableRows.isNotEmpty()) {
          item(key = "section-available") {
            LanguageSectionHeader(
              title = stringResource(R.string.langmgr_section_available),
              summary = availableRows.size.toString(),
              accent = false,
            )
          }
          items(availableRows, key = { it.language.code }) { row ->
            LanguageAssetItem(
              row = row,
              isAdvanced = isAdvanced,
              expanded = expandedLanguages[row.language.code] == true,
              isFavorite = languageMetadata[row.language]?.favorite ?: false,
              downloads = downloads,
              catalog = catalog,
              downloadManager = downloadManager,
              onToggleExpanded = {
                val current = expandedLanguages[row.language.code] == true
                expandedLanguages[row.language.code] = !current
              },
              onFavorite = onFavorite,
              onRequestDeleteLanguage = { pendingModelDelete = PendingModelDelete.FullLanguage(row.language) },
              onRequestDeleteDirection = { toEnglish ->
                pendingModelDelete = PendingModelDelete.Direction(row.language, toEnglish)
              },
              onRequestDeleteFeatures = { features -> requestDelete(row.language, features) },
              onOpenVoicePicker = { pendingTtsVoicePicker = PendingTtsVoicePicker(row.language) },
            )
          }
        }
      }
    }
  }
  pendingModelDelete?.let { pending ->
    when (pending) {
      is PendingModelDelete.FullLanguage -> {
        val name = pending.language.localizedName()
        AlertDialog(
          onDismissRequest = { pendingModelDelete = null },
          title = { Text(stringResource(R.string.langmgr_remove_language_title, name)) },
          text = { Text(stringResource(R.string.langmgr_remove_language_body, name)) },
          confirmButton = {
            TextButton(
              onClick = {
                languageStateManager.deleteLanguage(pending.language)
                pendingModelDelete = null
              },
              colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
              Text(stringResource(R.string.langmgr_remove_language))
            }
          },
          dismissButton = {
            TextButton(onClick = { pendingModelDelete = null }) {
              Text(stringResource(R.string.common_cancel))
            }
          },
        )
      }

      is PendingModelDelete.Direction -> {
        val directionLabel =
          stringResource(
            if (pending.toEnglish) R.string.langmgr_direction_to_english else R.string.langmgr_direction_from_english,
            pending.language.localizedName(),
          )
        AlertDialog(
          onDismissRequest = { pendingModelDelete = null },
          title = { Text(stringResource(R.string.langmgr_remove_direction_title, directionLabel)) },
          text = { Text(stringResource(R.string.langmgr_remove_direction_body, directionLabel)) },
          confirmButton = {
            TextButton(
              onClick = {
                languageStateManager.deleteTranslationDirection(pending.language, pending.toEnglish)
                pendingModelDelete = null
              },
              colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
              Text(stringResource(R.string.langmgr_remove_language))
            }
          },
          dismissButton = {
            TextButton(onClick = { pendingModelDelete = null }) {
              Text(stringResource(R.string.common_cancel))
            }
          },
        )
      }
    }
  }

  pendingSharedDelete?.let { pending ->
    val dictionaryShared = pending.dictionarySharedWith.isNotEmpty()
    val asrShared = pending.asrSharedWith.isNotEmpty()
    AlertDialog(
      onDismissRequest = { pendingSharedDelete = null },
      title = {
        Text(
          stringResource(
            when {
              dictionaryShared && asrShared -> R.string.langmgr_delete_shared_files_title
              asrShared -> R.string.langmgr_delete_shared_asr_title
              else -> R.string.langmgr_delete_shared_title
            },
          ),
        )
      },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
          if (dictionaryShared) {
            Text(
              stringResource(
                R.string.langmgr_delete_shared_body,
                pending.dictionarySharedWith.joinToString(", ") { it.displayName },
              ),
            )
          }
          if (asrShared) {
            Text(
              stringResource(
                R.string.langmgr_delete_shared_asr_body,
                pending.asrSharedWith.joinToString(", ") { it.displayName },
              ),
            )
          }
        }
      },
      confirmButton = {
        TextButton(
          onClick = {
            deleteFeatures(pending.language, pending.features)
            pendingSharedDelete = null
          },
          colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) {
          Text(stringResource(R.string.langmgr_delete_confirm))
        }
      },
      dismissButton = {
        TextButton(
          onClick = { pendingSharedDelete = null },
        ) {
          Text(stringResource(R.string.common_cancel))
        }
      },
    )
  }

  pendingTtsVoicePicker?.let { pendingPicker ->
    VoicePickerDialog(
      context = context,
      language = pendingPicker.language,
      catalog = catalog,
      languageStateManager = languageStateManager,
      settingsManager = settingsManager,
      downloads = downloads,
      onDownloadVoice = { packId -> downloadManager.enqueue(DownloadRequest.Tts(pendingPicker.language, packId)) },
      onDismiss = { pendingTtsVoicePicker = null },
    )
  }
}

@Composable
private fun LanguageAssetItem(
  row: LanguageAssetRow,
  isAdvanced: Boolean,
  expanded: Boolean,
  isFavorite: Boolean,
  downloads: Map<DownloadId, DownloadStatus>,
  catalog: LanguageCatalog,
  downloadManager: DownloadManager,
  onToggleExpanded: () -> Unit,
  onFavorite: (FavoriteEvent) -> Unit,
  onRequestDeleteLanguage: () -> Unit,
  onRequestDeleteDirection: (Boolean) -> Unit,
  onRequestDeleteFeatures: (Set<Feature>) -> Unit,
  onOpenVoicePicker: () -> Unit,
) {
  val coreStatus = downloads[DownloadId.Core(row.language)]
  val toEnglishStatus = downloads[DownloadId.TranslationDirection(row.language, toEnglish = true)]
  val fromEnglishStatus = downloads[DownloadId.TranslationDirection(row.language, toEnglish = false)]
  val dictionaryStatus = downloads[DownloadId.Dictionary(row.language)]
  val ttsStatus = languageTtsStatus(downloads, row.language)
  val asrStatus = downloads[DownloadId.Asr(row.language)]

  LanguageAssetCard(
    row = row,
    isAdvanced = isAdvanced,
    expanded = expanded,
    isFavorite = isFavorite,
    coreDownloadStatus = coreStatus,
    toEnglishDownloadStatus = toEnglishStatus,
    fromEnglishDownloadStatus = fromEnglishStatus,
    dictionaryDownloadStatus = dictionaryStatus,
    ttsDownloadStatus = ttsStatus,
    asrDownloadStatus = asrStatus,
    onToggleExpanded = onToggleExpanded,
    onFavorite = onFavorite,
    onDownloadTranslation = { downloadManager.enqueue(DownloadRequest.Core(row.language)) },
    onDeleteTranslation = onRequestDeleteLanguage,
    onCancelTranslation = {
      downloadManager.cancel(DownloadId.Core(row.language))
      downloadManager.cancel(DownloadId.TranslationDirection(row.language, toEnglish = true))
      downloadManager.cancel(DownloadId.TranslationDirection(row.language, toEnglish = false))
    },
    onDownloadDirection = { toEnglish ->
      downloadManager.enqueue(DownloadRequest.TranslationDirection(row.language, toEnglish = toEnglish))
    },
    onDeleteDirection = onRequestDeleteDirection,
    onCancelDirection = { toEnglish ->
      downloadManager.cancel(DownloadId.TranslationDirection(row.language, toEnglish = toEnglish))
    },
    onDownloadDictionary = { downloadManager.enqueue(DownloadRequest.Dictionary(row.language)) },
    onDeleteDictionary = { onRequestDeleteFeatures(setOf(Feature.DICTIONARY)) },
    onCancelDictionary = { downloadManager.cancel(DownloadId.Dictionary(row.language)) },
    onOpenVoicePicker = onOpenVoicePicker,
    onCancelTts = { languageTtsDownloads(downloads, row.language).keys.forEach(downloadManager::cancel) },
    onDownloadAsr = { downloadManager.enqueue(DownloadRequest.Asr(row.language)) },
    onDeleteAsr = { onRequestDeleteFeatures(setOf(Feature.ASR)) },
    onCancelAsr = { downloadManager.cancel(DownloadId.Asr(row.language)) },
    onDownloadExtrasOnly = {
      if (row.dictionaryVisible && !row.dictionaryInstalled) {
        downloadManager.enqueue(DownloadRequest.Dictionary(row.language))
      }
      if (row.ttsVisible && !row.ttsInstalled) {
        val packId = catalog.defaultTtsPackIdForLanguage(row.language.code)
        if (packId != null) {
          downloadManager.enqueue(DownloadRequest.Tts(row.language, packId))
        }
      }
      if (row.asrVisible && !row.asrInstalled) {
        downloadManager.enqueue(DownloadRequest.Asr(row.language))
      }
    },
    onDeleteExtrasOnly = {
      val extras =
        setOfNotNull(
          Feature.DICTIONARY.takeIf { row.dictionaryInstalled },
          Feature.TTS.takeIf { row.ttsInstalled },
          Feature.ASR.takeIf { row.asrInstalled },
        )
      if (extras.isNotEmpty()) {
        onRequestDeleteFeatures(extras)
      }
    },
    onCancelExtrasOnly = {
      downloadManager.cancel(DownloadId.Dictionary(row.language))
      languageTtsDownloads(downloads, row.language).keys.forEach(downloadManager::cancel)
      downloadManager.cancel(DownloadId.Asr(row.language))
    },
  )
}

@Composable
private fun LanguageSectionHeader(
  title: String,
  summary: String,
  accent: Boolean,
) {
  Row(
    modifier =
      Modifier
        .fillMaxWidth()
        .padding(top = 12.dp, bottom = 2.dp, start = 4.dp, end = 4.dp),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      text = title,
      style = MaterialTheme.typography.titleSmall,
      fontWeight = FontWeight.SemiBold,
      color = if (accent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
      text = summary,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@Composable
private fun ManualImportActionCard(onClick: () -> Unit) {
  AppCard(modifier = Modifier.fillMaxWidth()) {
    Row(
      modifier =
        Modifier
          .fillMaxWidth()
          .heightIn(min = 64.dp)
          .clickable(onClick = onClick)
          .padding(horizontal = 16.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Icon(
        painter = painterResource(id = R.drawable.folder),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(22.dp),
      )
      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(2.dp),
      ) {
        Text(
          text = stringResource(R.string.langmgr_import_manual),
          style = MaterialTheme.typography.titleMedium,
          color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
          text = stringResource(R.string.langmgr_import_manual_desc),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Icon(
        painter = painterResource(id = R.drawable.chevron_right),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(20.dp),
      )
    }
  }
}

@Composable
private fun EmptySearchCard(
  query: String,
  onClearSearch: () -> Unit,
) {
  AppCard(modifier = Modifier.fillMaxWidth()) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 28.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        text = stringResource(R.string.langmgr_empty_search, query),
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
      )
      FilledTonalButton(
        onClick = onClearSearch,
        modifier = Modifier.heightIn(min = 48.dp),
      ) {
        Text(stringResource(R.string.langmgr_clear_search))
      }
    }
  }
}

// The regular outlined field's 56 dp minimum would eat a third of a tiny screen,
// so compact draws a sleek pill outline around a short single line instead.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LanguageFilterField(
  query: String,
  onQueryChange: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  val placeholderText = stringResource(R.string.langmgr_filter)
  val pillShape = RoundedCornerShape(28.dp)
  val fieldColors =
    OutlinedTextFieldDefaults.colors(
      focusedContainerColor = appCardColor(),
      unfocusedContainerColor = appCardColor(),
      focusedBorderColor = MaterialTheme.colorScheme.primary,
      unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
    )

  when (AppLayout.density) {
    LayoutDensity.Regular ->
      OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier.fillMaxWidth(),
        singleLine = true,
        shape = pillShape,
        colors = fieldColors,
        placeholder = {
          Text(
            text = placeholderText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        },
        leadingIcon = {
          Icon(
            imageVector = Icons.Filled.Search,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        },
        trailingIcon =
          if (query.isNotEmpty()) {
            {
              IconButton(
                onClick = { onQueryChange("") },
                modifier = Modifier.size(48.dp),
              ) {
                Icon(
                  painter = painterResource(id = R.drawable.cancel),
                  contentDescription = stringResource(R.string.a11y_clear_search),
                  modifier = Modifier.size(20.dp),
                )
              }
            }
          } else {
            null
          },
      )

    LayoutDensity.Compact -> {
      val interactionSource = remember { MutableInteractionSource() }
      val textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface)
      BasicTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier.fillMaxWidth(),
        singleLine = true,
        textStyle = textStyle,
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        interactionSource = interactionSource,
      ) { innerTextField ->
        OutlinedTextFieldDefaults.DecorationBox(
          value = query,
          innerTextField = innerTextField,
          enabled = true,
          singleLine = true,
          visualTransformation = VisualTransformation.None,
          interactionSource = interactionSource,
          colors = fieldColors,
          placeholder = { Text(placeholderText, style = textStyle, maxLines = 1, overflow = TextOverflow.Ellipsis) },
          contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
          container = {
            OutlinedTextFieldDefaults.Container(
              enabled = true,
              isError = false,
              interactionSource = interactionSource,
              colors = fieldColors,
              shape = RoundedCornerShape(20.dp),
            )
          },
        )
      }
    }
  }
}

@Composable
private fun LanguageAssetCard(
  row: LanguageAssetRow,
  isAdvanced: Boolean,
  expanded: Boolean,
  isFavorite: Boolean,
  coreDownloadStatus: DownloadStatus?,
  toEnglishDownloadStatus: DownloadStatus?,
  fromEnglishDownloadStatus: DownloadStatus?,
  dictionaryDownloadStatus: DownloadStatus?,
  ttsDownloadStatus: DownloadStatus?,
  asrDownloadStatus: DownloadStatus?,
  onToggleExpanded: () -> Unit,
  onFavorite: (FavoriteEvent) -> Unit,
  onDownloadTranslation: () -> Unit,
  onDeleteTranslation: () -> Unit,
  onCancelTranslation: () -> Unit,
  onDownloadDirection: (Boolean) -> Unit,
  onDeleteDirection: (Boolean) -> Unit,
  onCancelDirection: (Boolean) -> Unit,
  onDownloadDictionary: () -> Unit,
  onDeleteDictionary: () -> Unit,
  onCancelDictionary: () -> Unit,
  onOpenVoicePicker: () -> Unit,
  onCancelTts: () -> Unit,
  onDownloadAsr: () -> Unit,
  onDeleteAsr: () -> Unit,
  onCancelAsr: () -> Unit,
  onDownloadExtrasOnly: () -> Unit,
  onDeleteExtrasOnly: () -> Unit,
  onCancelExtrasOnly: () -> Unit,
) {
  val isRegular = AppLayout.density == LayoutDensity.Regular
  val expandLabel = stringResource(if (expanded) R.string.a11y_collapse else R.string.a11y_expand)
  val activeTranslationDownload =
    coreDownloadStatus ?: toEnglishDownloadStatus ?: fromEnglishDownloadStatus
  val headerDownloadStatus =
    if (row.translationVisible) {
      activeTranslationDownload
    } else {
      dictionaryDownloadStatus ?: ttsDownloadStatus ?: asrDownloadStatus
    }
  val inFlightProgress = headerDownloadStatus.inFlightProgress

  val subtitleText = buildHeaderSubtitle(row, activeTranslationDownload)
  val subtitleColor =
    when {
      activeTranslationDownload.inFlightProgress != null -> MaterialTheme.colorScheme.primary
      row.isTranslationPartiallyInstalled -> MaterialTheme.colorScheme.tertiary
      else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

  AppCard(modifier = Modifier.fillMaxWidth()) {
    Column(modifier = Modifier.fillMaxWidth()) {
      Row(
        modifier =
          Modifier
            .fillMaxWidth()
            .heightIn(min = if (isRegular) 64.dp else 44.dp)
            .clickable(onClickLabel = expandLabel, onClick = onToggleExpanded)
            .padding(
              start = if (isRegular) 16.dp else 8.dp,
              end = if (isRegular) 8.dp else 4.dp,
              top = if (isRegular) 10.dp else 6.dp,
              bottom = if (isRegular) 10.dp else 6.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(
          modifier = Modifier.weight(1f).padding(end = 8.dp),
          verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Text(
              text = row.language.localizedName(),
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colorScheme.onSurface,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.weight(1f, fill = false),
            )
            if (row.isTranslationFullyInstalled && row.isTranslationVerified) {
              StatusBadge(
                text = stringResource(R.string.langmgr_verified),
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                iconRes = R.drawable.check,
              )
            }
          }
          Text(
            text = subtitleText,
            style = MaterialTheme.typography.bodySmall,
            color = subtitleColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }

        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.End,
        ) {
          if (row.translationVisible) {
            TranslationHeaderActions(
              row = row,
              downloadStatus = activeTranslationDownload,
              onDownload = onDownloadTranslation,
              onDelete = onDeleteTranslation,
              onCancel = onCancelTranslation,
            )
          } else {
            AggregateActionButton(
              downloadStatus = headerDownloadStatus,
              isInstalled = row.fullyInstalled,
              onDownload = onDownloadExtrasOnly,
              onDelete = onDeleteExtrasOnly,
              onCancel = onCancelExtrasOnly,
            )
          }

          FavoriteButton(
            isFavorite = isFavorite,
            language = row.language,
            onEvent = onFavorite,
          )

          if (isRegular) {
            Icon(
              painter = painterResource(id = if (expanded) R.drawable.expandless else R.drawable.expandmore),
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(end = 4.dp).size(20.dp),
            )
          }
        }
      }

      if (inFlightProgress != null) {
        val animatedProgress by animateFloatAsState(
          targetValue = inFlightProgress,
          animationSpec = tween(durationMillis = 250),
          label = "card-download-progress",
        )
        LinearProgressIndicator(
          progress = { animatedProgress },
          modifier = Modifier.fillMaxWidth().height(3.dp),
          color = MaterialTheme.colorScheme.primary,
          trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        )
      }

      AnimatedVisibility(
        visible = expanded,
        enter = expandVertically(animationSpec = tween(ROW_EXPAND_ANIMATION_MS)) + fadeIn(animationSpec = tween(ROW_EXPAND_ANIMATION_MS)),
        exit = shrinkVertically(animationSpec = tween(ROW_EXPAND_ANIMATION_MS)) + fadeOut(animationSpec = tween(ROW_EXPAND_ANIMATION_MS / 2)),
      ) {
        Column(modifier = Modifier.fillMaxWidth()) {
          HorizontalDivider(
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
          )
          val extraRows =
            buildExtraRows(
              row = row,
              isAdvanced = isAdvanced,
              coreDownloadStatus = coreDownloadStatus,
              toEnglishDownloadStatus = toEnglishDownloadStatus,
              fromEnglishDownloadStatus = fromEnglishDownloadStatus,
              dictionaryDownloadStatus = dictionaryDownloadStatus,
              ttsDownloadStatus = ttsDownloadStatus,
              asrDownloadStatus = asrDownloadStatus,
              onDownloadTranslation = onDownloadTranslation,
              onDeleteTranslation = onDeleteTranslation,
              onCancelTranslation = onCancelTranslation,
              onDownloadDirection = onDownloadDirection,
              onDeleteDirection = onDeleteDirection,
              onCancelDirection = onCancelDirection,
              onDownloadDictionary = onDownloadDictionary,
              onDeleteDictionary = onDeleteDictionary,
              onCancelDictionary = onCancelDictionary,
              onOpenVoicePicker = onOpenVoicePicker,
              onCancelTts = onCancelTts,
              onDownloadAsr = onDownloadAsr,
              onDeleteAsr = onDeleteAsr,
              onCancelAsr = onCancelAsr,
            )
          extraRows.forEachIndexed { index, extraRow ->
            if (index > 0) {
              HorizontalDivider(
                thickness = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
                modifier = Modifier.padding(horizontal = 16.dp),
              )
            }
            ExtraFeatureRow(extraRow)
          }
          if (row.asrVisible) {
            (androidx.compose.ui.platform.LocalContext.current.applicationContext as? dev.davidv.translator.ui.components.VoiceInputUi)
              ?.LanguageAsrSpeechNote(asrInstalled = row.asrInstalled)
          }
        }
      }
    }
  }
}

@Composable
private fun buildHeaderSubtitle(
  row: LanguageAssetRow,
  activeTranslationDownload: DownloadStatus?,
): String =
  when {
    activeTranslationDownload.inFlightProgress != null ->
      if (activeTranslationDownload is DownloadStatus.Running && activeTranslationDownload.total > 0L) {
        val percent = (activeTranslationDownload.fraction * 100f).roundToInt()
        stringResource(
          R.string.langmgr_size_with_note,
          stringResource(R.string.langmgr_status_downloading),
          stringResource(R.string.translator_percent, percent),
        )
      } else {
        stringResource(R.string.langmgr_status_downloading)
      }

    !row.translationVisible -> {
      val extrasSize =
        (if (row.dictionaryVisible) row.dictionaryInfo?.size ?: 0L else 0L) +
          (if (row.ttsVisible) row.ttsSizeBytes else 0L)
      if (row.hasAnyInstalled) {
        stringResource(R.string.langmgr_status_ready_size, formatSizeText(row.installedTotalSizeBytes))
      } else {
        formatSizeText(extrasSize)
      }
    }

    row.isTranslationPartiallyInstalled ->
      stringResource(R.string.langmgr_partial_add_both, formatSizeText(row.missingDirectionSizeBytes))

    else -> {
      val baseSize =
        if (row.isTranslationFullyInstalled) {
          stringResource(R.string.langmgr_status_ready_size, formatSizeText(row.installedTotalSizeBytes))
        } else {
          formatSizeText(row.displayTranslationSizeBytes)
        }
      if (row.isOneWayOnly) {
        stringResource(R.string.langmgr_size_with_note, baseSize, stringResource(R.string.langmgr_one_way_only))
      } else {
        baseSize
      }
    }
  }

@Composable
private fun TranslationHeaderActions(
  row: LanguageAssetRow,
  downloadStatus: DownloadStatus?,
  onDownload: () -> Unit,
  onDelete: () -> Unit,
  onCancel: () -> Unit,
) {
  val inFlightProgress = downloadStatus.inFlightProgress
  if (inFlightProgress != null) {
    ProgressIconButton(
      progress = inFlightProgress,
      onClick = onCancel,
      contentDescription = stringResource(R.string.a11y_cancel_download),
    )
    return
  }

  if (row.isTranslationPartiallyInstalled) {
    IconButton(
      onClick = onDownload,
      modifier = Modifier.size(AppLayout.dimens.assetRowButtonSize),
    ) {
      Icon(
        painter = painterResource(id = R.drawable.download),
        contentDescription = stringResource(R.string.langmgr_complete_language),
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(20.dp),
      )
    }
    IconButton(
      onClick = onDelete,
      modifier = Modifier.size(AppLayout.dimens.assetRowButtonSize),
    ) {
      Icon(
        painter = painterResource(id = R.drawable.delete),
        contentDescription = stringResource(R.string.a11y_delete_language),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(20.dp),
      )
    }
    return
  }

  AggregateActionButton(
    downloadStatus = downloadStatus,
    isInstalled = row.isTranslationFullyInstalled,
    onDownload = onDownload,
    onDelete = onDelete,
    onCancel = onCancel,
  )
}

@Composable
private fun buildExtraRows(
  row: LanguageAssetRow,
  isAdvanced: Boolean,
  coreDownloadStatus: DownloadStatus?,
  toEnglishDownloadStatus: DownloadStatus?,
  fromEnglishDownloadStatus: DownloadStatus?,
  dictionaryDownloadStatus: DownloadStatus?,
  ttsDownloadStatus: DownloadStatus?,
  asrDownloadStatus: DownloadStatus?,
  onDownloadTranslation: () -> Unit,
  onDeleteTranslation: () -> Unit,
  onCancelTranslation: () -> Unit,
  onDownloadDirection: (Boolean) -> Unit,
  onDeleteDirection: (Boolean) -> Unit,
  onCancelDirection: (Boolean) -> Unit,
  onDownloadDictionary: () -> Unit,
  onDeleteDictionary: () -> Unit,
  onCancelDictionary: () -> Unit,
  onOpenVoicePicker: () -> Unit,
  onCancelTts: () -> Unit,
  onDownloadAsr: () -> Unit,
  onDeleteAsr: () -> Unit,
  onCancelAsr: () -> Unit,
): List<LanguageExtraRow> {
  val deleteLabel = stringResource(R.string.a11y_delete)
  val manageVoicesLabel = stringResource(R.string.a11y_manage_voices)
  val rows = mutableListOf<LanguageExtraRow>()

  if (row.translationVisible) {
    if (isAdvanced && (row.hasToEnglishDirection || row.hasFromEnglishDirection)) {
      val langName = row.language.localizedName()
      if (row.hasToEnglishDirection) {
        val directionLabel = stringResource(R.string.langmgr_direction_to_english, langName)
        rows +=
          LanguageExtraRow(
            label = directionLabel,
            secondaryLabel = formatSizeText(row.toEnglishSizeBytes),
            verified = row.isToEnglishVerified,
            installed = row.hasToEnglish,
            downloadStatus = toEnglishDownloadStatus ?: coreDownloadStatus,
            onDownload = { onDownloadDirection(true) },
            onInstalledAction = { onDeleteDirection(true) },
            onCancel = {
              onCancelDirection(true)
              if (coreDownloadStatus != null) onCancelTranslation()
            },
            installedDescription = deleteLabel,
            downloadDescription = stringResource(R.string.a11y_download_direction, directionLabel),
          )
      }
      if (row.hasFromEnglishDirection) {
        val directionLabel = stringResource(R.string.langmgr_direction_from_english, langName)
        rows +=
          LanguageExtraRow(
            label = directionLabel,
            secondaryLabel = formatSizeText(row.fromEnglishSizeBytes),
            verified = row.isFromEnglishVerified,
            installed = row.hasFromEnglish,
            downloadStatus = fromEnglishDownloadStatus ?: coreDownloadStatus,
            onDownload = { onDownloadDirection(false) },
            onInstalledAction = { onDeleteDirection(false) },
            onCancel = {
              onCancelDirection(false)
              if (coreDownloadStatus != null) onCancelTranslation()
            },
            installedDescription = deleteLabel,
            downloadDescription = stringResource(R.string.a11y_download_direction, directionLabel),
          )
      }
    } else {
      val sizeText = formatSizeText(row.displayTranslationSizeBytes)
      val secondary =
        when {
          row.isTranslationPartiallyInstalled ->
            stringResource(R.string.langmgr_partial_add_both, formatSizeText(row.missingDirectionSizeBytes))
          row.isOneWayOnly ->
            stringResource(R.string.langmgr_size_with_note, sizeText, stringResource(R.string.langmgr_one_way_only))
          else -> sizeText
        }
      rows +=
        LanguageExtraRow(
          label = stringResource(R.string.feature_translation),
          secondaryLabel = secondary,
          verified = row.isTranslationVerified && row.isTranslationFullyInstalled,
          installed = row.isTranslationFullyInstalled,
          downloadStatus = coreDownloadStatus ?: toEnglishDownloadStatus ?: fromEnglishDownloadStatus,
          onDownload = onDownloadTranslation,
          onInstalledAction = onDeleteTranslation,
          onCancel = onCancelTranslation,
          installedDescription = deleteLabel,
        )
    }
  }

  if (row.dictionaryVisible) {
    rows +=
      LanguageExtraRow(
        label = stringResource(R.string.feature_dictionary),
        secondaryLabel =
          buildDictionarySecondaryLabel(
            sizeBytes = row.dictionaryInfo?.size ?: 0L,
            type = row.dictionaryInfo?.type,
          ),
        installed = row.dictionaryInstalled,
        downloadStatus = dictionaryDownloadStatus,
        onDownload = onDownloadDictionary,
        onInstalledAction = onDeleteDictionary,
        onCancel = onCancelDictionary,
        installedDescription = deleteLabel,
      )
  }

  if (row.ttsVisible) {
    rows +=
      LanguageExtraRow(
        label = stringResource(R.string.feature_tts),
        secondaryLabel = formatSizeText(row.ttsSizeBytes),
        installed = row.ttsInstalled,
        downloadStatus = ttsDownloadStatus,
        onDownload = onOpenVoicePicker,
        onInstalledAction = onOpenVoicePicker,
        onCancel = onCancelTts,
        installedIconRes = R.drawable.settings,
        installedDescription = manageVoicesLabel,
        actionTag = "export-trigger:voice",
      )
  }

  if (row.asrVisible) {
    rows +=
      LanguageExtraRow(
        label = stringResource(R.string.feature_asr),
        secondaryLabel = formatSizeText(row.asrSizeBytes),
        installed = row.asrInstalled,
        downloadStatus = asrDownloadStatus,
        onDownload = onDownloadAsr,
        onInstalledAction = onDeleteAsr,
        onCancel = onCancelAsr,
        installedDescription = deleteLabel,
      )
  }

  return rows
}

@Composable
private fun ExtraFeatureRow(featureRow: LanguageExtraRow) {
  val isRegular = AppLayout.density == LayoutDensity.Regular
  Row(
    modifier =
      Modifier
        .fillMaxWidth()
        .heightIn(min = if (isRegular) 56.dp else 40.dp)
        .padding(
          start = if (isRegular) 16.dp else 10.dp,
          end = if (isRegular) 8.dp else 4.dp,
          top = 4.dp,
          bottom = 4.dp,
        ),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(
      modifier = Modifier.weight(1f).padding(end = 8.dp),
      verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          text = featureRow.label,
          style = MaterialTheme.typography.bodyMedium,
          fontWeight = FontWeight.Medium,
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f, fill = false),
        )
        if (featureRow.verified) {
          StatusBadge(
            text = stringResource(R.string.langmgr_verified),
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            iconRes = R.drawable.check,
          )
        }
      }
      featureRow.secondaryLabel?.let { secondaryLabel ->
        Text(
          text = secondaryLabel,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
    FeatureActionButton(
      downloadStatus = featureRow.downloadStatus,
      isInstalled = featureRow.installed,
      onDownload = featureRow.onDownload,
      onInstalledAction = featureRow.onInstalledAction,
      onCancel = featureRow.onCancel,
      installedIconRes = featureRow.installedIconRes,
      installedDescription = featureRow.installedDescription,
      downloadDescription = featureRow.downloadDescription,
      actionTag = featureRow.actionTag,
    )
  }
}

@Composable
private fun AggregateActionButton(
  downloadStatus: DownloadStatus?,
  isInstalled: Boolean,
  onDownload: () -> Unit,
  onDelete: () -> Unit,
  onCancel: () -> Unit,
) {
  val inFlightProgress = downloadStatus.inFlightProgress
  if (inFlightProgress != null) {
    ProgressIconButton(
      progress = inFlightProgress,
      onClick = onCancel,
      contentDescription = stringResource(R.string.a11y_cancel_download),
    )
    return
  }

  IconButton(
    onClick = if (isInstalled) onDelete else onDownload,
    modifier = Modifier.size(AppLayout.dimens.assetRowButtonSize),
  ) {
    Icon(
      painter =
        painterResource(
          id =
            when {
              isInstalled -> R.drawable.delete
              downloadStatus is DownloadStatus.Failed -> R.drawable.refresh
              else -> R.drawable.download
            },
        ),
      contentDescription =
        when {
          isInstalled -> stringResource(R.string.a11y_delete)
          downloadStatus is DownloadStatus.Failed -> stringResource(R.string.a11y_retry_download)
          else -> stringResource(R.string.a11y_download)
        },
      tint =
        when {
          isInstalled -> MaterialTheme.colorScheme.onSurfaceVariant
          downloadStatus is DownloadStatus.Failed -> MaterialTheme.colorScheme.error
          else -> MaterialTheme.colorScheme.primary
        },
      modifier = Modifier.size(20.dp),
    )
  }
}

@Composable
private fun FeatureActionButton(
  downloadStatus: DownloadStatus?,
  isInstalled: Boolean,
  onDownload: () -> Unit,
  onInstalledAction: () -> Unit,
  onCancel: () -> Unit,
  @DrawableRes installedIconRes: Int,
  installedDescription: String,
  downloadDescription: String? = null,
  actionTag: String? = null,
) {
  val inFlightProgress = downloadStatus.inFlightProgress
  if (inFlightProgress != null) {
    ProgressIconButton(
      progress = inFlightProgress,
      onClick = onCancel,
      contentDescription = stringResource(R.string.a11y_cancel_download),
    )
    return
  }

  IconButton(
    onClick = if (isInstalled) onInstalledAction else onDownload,
    modifier =
      Modifier
        .size(AppLayout.dimens.assetRowButtonSize)
        .then(if (actionTag != null) Modifier.testTag(actionTag) else Modifier),
  ) {
    Icon(
      painter =
        painterResource(
          id =
            when {
              isInstalled -> installedIconRes
              downloadStatus is DownloadStatus.Failed -> R.drawable.refresh
              else -> R.drawable.download
            },
        ),
      contentDescription =
        when {
          isInstalled -> installedDescription
          downloadStatus is DownloadStatus.Failed -> stringResource(R.string.a11y_retry_download)
          else -> downloadDescription ?: stringResource(R.string.a11y_download_feature)
        },
      tint =
        when {
          isInstalled -> MaterialTheme.colorScheme.onSurfaceVariant
          downloadStatus is DownloadStatus.Failed -> MaterialTheme.colorScheme.error
          else -> MaterialTheme.colorScheme.primary
        },
      modifier = Modifier.size(20.dp),
    )
  }
}

@Composable
private fun ProgressIconButton(
  progress: Float,
  onClick: () -> Unit,
  contentDescription: String,
) {
  val buttonSize = AppLayout.dimens.assetRowButtonSize
  Box(
    contentAlignment = Alignment.Center,
    modifier = Modifier.size(buttonSize),
  ) {
    val animatedProgress by animateFloatAsState(
      targetValue = progress,
      animationSpec = tween(durationMillis = 250),
      label = "progress",
    )

    CircularProgressIndicator(
      progress = { animatedProgress },
      modifier = Modifier.size(26.dp),
      strokeWidth = 2.5.dp,
      color = MaterialTheme.colorScheme.primary,
    )
    IconButton(
      onClick = onClick,
      modifier = Modifier.size(buttonSize),
    ) {
      Icon(
        painter = painterResource(id = R.drawable.cancel),
        contentDescription = contentDescription,
        modifier = Modifier.size(14.dp),
      )
    }
  }
}

@Composable
private fun RepairCard(
  totalBytes: Long,
  isDownloading: Boolean,
  onRepair: () -> Unit,
) {
  Surface(
    color = MaterialTheme.colorScheme.errorContainer,
    shape = RoundedCornerShape(16.dp),
    modifier = Modifier.fillMaxWidth(),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Text(
        text = stringResource(R.string.langmgr_repair_needed),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.weight(1f),
      )
      if (isDownloading) {
        CircularProgressIndicator(
          modifier = Modifier.size(20.dp),
          color = MaterialTheme.colorScheme.onErrorContainer,
        )
      } else {
        TextButton(
          onClick = onRepair,
          modifier = Modifier.heightIn(min = 48.dp),
          colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer),
        ) {
          Text(stringResource(R.string.langmgr_repair_size, formatSizeText(totalBytes)))
        }
      }
    }
  }
}

@Composable
private fun UpgradeCard(
  text: String,
  totalBytes: Long,
  isDownloading: Boolean,
  onDownload: () -> Unit,
) {
  Surface(
    color = MaterialTheme.colorScheme.secondaryContainer,
    shape = RoundedCornerShape(16.dp),
    modifier = Modifier.fillMaxWidth(),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.weight(1f),
      )
      if (isDownloading) {
        CircularProgressIndicator(
          modifier = Modifier.size(20.dp),
          color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
      } else {
        TextButton(
          onClick = onDownload,
          modifier = Modifier.heightIn(min = 48.dp),
          colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSecondaryContainer),
        ) {
          Text(stringResource(R.string.langmgr_download_size, formatSizeText(totalBytes)))
        }
      }
    }
  }
}

@Composable
private fun formatSizeText(sizeBytes: Long): String {
  val sizeMiB = sizeBytes / (1024f * 1024f)
  return if (sizeMiB < 1f) {
    stringResource(R.string.langmgr_size_lt_1_mb)
  } else {
    stringResource(R.string.langmgr_size_mb, sizeMiB.roundToInt())
  }
}

@Composable
private fun buildDictionarySecondaryLabel(
  sizeBytes: Long,
  type: String?,
): String? {
  val parts = mutableListOf(formatSizeText(sizeBytes))
  dictionaryTypeLabelText(type)?.let(parts::add)
  return parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
}

@Composable
private fun dictionaryTypeLabelText(type: String?): String? =
  when (type?.lowercase()) {
    null, "" -> null
    "english" -> stringResource(R.string.langmgr_dict_type_english)
    "bilingual" -> stringResource(R.string.langmgr_dict_type_bilingual)
    else -> type.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
  }

@Composable
private fun formatQualityLabelText(quality: String?): String =
  when (quality?.lowercase()) {
    "x_low" -> stringResource(R.string.langmgr_voice_quality_extra_low)
    null, "" -> stringResource(R.string.langmgr_voice_quality_unknown)
    else -> quality.replace('_', '-').replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
  }
