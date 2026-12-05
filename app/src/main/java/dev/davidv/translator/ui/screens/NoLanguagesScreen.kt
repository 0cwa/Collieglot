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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.davidv.translator.AppSettings
import dev.davidv.translator.CatalogRepository
import dev.davidv.translator.DownloadManager
import dev.davidv.translator.FilePathManager
import dev.davidv.translator.Language
import dev.davidv.translator.LanguageMetadataManager
import dev.davidv.translator.LanguageStateManager
import dev.davidv.translator.R
import dev.davidv.translator.SettingsManager
import dev.davidv.translator.adblock.AdblockManager
import dev.davidv.translator.ui.theme.AppLayout
import dev.davidv.translator.ui.theme.LayoutDensity
import dev.davidv.translator.ui.theme.TranslatorTheme
import kotlinx.coroutines.flow.MutableStateFlow

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NoLanguagesScreen(
  settingsManager: SettingsManager,
  onDone: () -> Unit,
  onSettings: () -> Unit,
  languageStateManager: LanguageStateManager,
  languageMetadataManager: LanguageMetadataManager,
  downloadManager: DownloadManager,
) {
  val state by languageStateManager.languageState.collectAsState()
  val context = LocalContext.current
  val dimens = AppLayout.dimens
  var advancedMode by rememberSaveable { mutableStateOf(false) }

  val settingsButton: @Composable () -> Unit = {
    IconButton(
      onClick = onSettings,
      modifier = Modifier.size(if (AppLayout.density == LayoutDensity.Regular) 48.dp else 36.dp),
    ) {
      Icon(
        painter = painterResource(id = R.drawable.settings),
        contentDescription = stringResource(R.string.a11y_settings),
      )
    }
  }

  // A tiny screen can't afford a 64 dp bar, a bottom button and a welcome header
  // above the list, so Continue joins the short top bar and the welcome text
  // scrolls away as the list's first item.
  when (AppLayout.density) {
    LayoutDensity.Regular ->
      Scaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
          TopAppBar(
            title = {
              Text(
                text = stringResource(R.string.nolang_title),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            },
            colors =
              TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
              ),
            actions = {
              AdvancedModeFilterChip(
                selected = advancedMode,
                onToggle = { advancedMode = !advancedMode },
              )
              settingsButton()
            },
          )
        },
        bottomBar = {
          Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 0.dp,
          ) {
            Column(modifier = Modifier.fillMaxWidth()) {
              HorizontalDivider(
                thickness = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
              )
              Button(
                onClick = onDone,
                enabled = state.hasLanguages,
                modifier =
                  Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = dimens.setupHorizontalPadding, vertical = 12.dp)
                    .heightIn(min = 48.dp),
              ) {
                Text(stringResource(R.string.nolang_continue))
              }
            }
          }
        },
      ) { paddingValues ->
        Column(
          modifier =
            Modifier
              .fillMaxSize()
              .padding(paddingValues),
        ) {
          WelcomeHeader(
            compact = false,
            modifier =
              Modifier
                .fillMaxWidth()
                .padding(
                  start = dimens.setupHorizontalPadding,
                  end = dimens.setupHorizontalPadding,
                  top = 4.dp,
                  bottom = 8.dp,
                ),
          )

          LanguageAssetManagerScreen(
            context = context,
            languageStateManager = languageStateManager,
            languageMetadataManager = languageMetadataManager,
            settingsManager = settingsManager,
            downloadManager = downloadManager,
            showTopBar = false,
            advancedMode = advancedMode,
            onAdvancedModeChange = { advancedMode = it },
          )
        }
      }

    LayoutDensity.Compact ->
      Scaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
          TopAppBar(
            title = {
              Text(
                text = stringResource(R.string.nolang_title),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            },
            colors =
              TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
              ),
            actions = {
              TextButton(onClick = onDone, enabled = state.hasLanguages) {
                Text(stringResource(R.string.nolang_continue))
              }
              settingsButton()
            },
            expandedHeight = 40.dp,
          )
        },
      ) { paddingValues ->
        Column(
          modifier =
            Modifier
              .fillMaxSize()
              .padding(paddingValues),
        ) {
          LanguageAssetManagerScreen(
            context = context,
            languageStateManager = languageStateManager,
            languageMetadataManager = languageMetadataManager,
            settingsManager = settingsManager,
            downloadManager = downloadManager,
            showTopBar = false,
            advancedMode = advancedMode,
            onAdvancedModeChange = { advancedMode = it },
            listHeader = {
              Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
              ) {
                WelcomeHeader(compact = true, modifier = Modifier.fillMaxWidth())
                Row(
                  modifier = Modifier.fillMaxWidth(),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.End,
                ) {
                  AdvancedModeFilterChip(
                    selected = advancedMode,
                    onToggle = { advancedMode = !advancedMode },
                  )
                }
              }
            },
          )
        }
      }
  }
}

@Composable
private fun WelcomeHeader(
  compact: Boolean,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier = modifier,
    verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 6.dp),
  ) {
    Text(
      text = stringResource(R.string.nolang_welcome_title),
      style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineSmall,
      color = MaterialTheme.colorScheme.onSurface,
    )
    Text(
      text = stringResource(R.string.nolang_welcome_subtitle),
      style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@Composable
private fun NoLanguagesScreenPreviewContent() {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val appSettingsFlow = MutableStateFlow(AppSettings())
  val settingsManager = SettingsManager(context)
  val filePathManager = FilePathManager(context, appSettingsFlow)
  val catalogRepository = CatalogRepository.open(context, filePathManager)
  val downloadManager =
    DownloadManager(context, scope, catalogRepository, filePathManager, settingsManager, AdblockManager(filePathManager))
  val languagesFlow = MutableStateFlow<List<Language>>(emptyList())
  TranslatorTheme {
    NoLanguagesScreen(
      settingsManager = settingsManager,
      onDone = {},
      onSettings = {},
      downloadManager = downloadManager,
      languageStateManager = LanguageStateManager(scope, catalogRepository),
      languageMetadataManager = LanguageMetadataManager(context, languagesFlow),
    )
  }
}

@Preview(showBackground = true)
@Composable
fun NoLanguagesScreenPreview() {
  NoLanguagesScreenPreviewContent()
}

@Preview(showBackground = true, widthDp = 240, heightDp = 296)
@Composable
fun NoLanguagesScreenCompactPreview() {
  NoLanguagesScreenPreviewContent()
}
