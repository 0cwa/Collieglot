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

package dev.davidv.translator.ui.components

import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.davidv.translator.Language
import dev.davidv.translator.LanguageMetadata
import dev.davidv.translator.R
import dev.davidv.translator.Script
import dev.davidv.translator.languageNameComparator
import dev.davidv.translator.localizedName
import dev.davidv.translator.singleScript
import dev.davidv.translator.ui.theme.AppLayout
import dev.davidv.translator.ui.theme.LayoutDensity
import dev.davidv.translator.ui.theme.TranslatorTheme

@Composable
fun LanguageSelector(
  selectedLanguage: Language,
  availableLanguages: List<Language>,
  languageMetadata: Map<Language, LanguageMetadata>,
  onLanguageSelected: (Language) -> Unit,
  modifier: Modifier = Modifier,
  isAutoSource: Boolean = false,
  detectedInstalled: Language? = null,
  showAutoOption: Boolean = false,
  onAutoSelected: (() -> Unit)? = null,
  textColor: Color? = null,
  marquee: Boolean = true,
  centered: Boolean = true,
  textStyle: TextStyle = MaterialTheme.typography.titleMedium,
  tonalPill: Boolean = textColor == null,
  onManageLanguages: (() -> Unit)? = null,
  compactLabel: Boolean = false,
) {
  var expanded by remember { mutableStateOf(false) }
  val isRegular = AppLayout.density == LayoutDensity.Regular
  val minTouchHeight = if (isRegular) 48.dp else 32.dp
  val pillHorizontalPadding = if (isRegular && !compactLabel) 12.dp else 6.dp
  val resolvedTextColor = textColor ?: MaterialTheme.colorScheme.onSurface
  val chevronTint = textColor?.copy(alpha = 0.85f) ?: MaterialTheme.colorScheme.onSurfaceVariant

  val displayText =
    when {
      isAutoSource && detectedInstalled != null -> "✨ ${detectedInstalled.localizedName()}"
      isAutoSource -> stringResource(R.string.langsel_auto)
      else -> selectedLanguage.localizedName()
    }

  Box(
    modifier = modifier,
    contentAlignment = if (centered) Alignment.Center else Alignment.CenterStart,
  ) {
    val pillShape = RoundedCornerShape(12.dp)
    val triggerContent: @Composable () -> Unit = {
      Row(
        modifier =
          Modifier
            .then(if (centered) Modifier.fillMaxWidth() else Modifier)
            .heightIn(min = minTouchHeight)
            .clip(pillShape)
            .clickable(role = Role.DropdownList) {
              expanded = true
            }
            .padding(
              horizontal = pillHorizontalPadding,
              vertical = if (isRegular) 8.dp else 4.dp,
            ),
        horizontalArrangement = if (centered) Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally) else Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        val labelModifier = Modifier.weight(1f, fill = false)
        if (compactLabel) {
          PopupLanguageLabel(displayText, if (isAutoSource) detectedInstalled else selectedLanguage, labelModifier)
        } else {
          Text(
            modifier = labelModifier.then(if (marquee) Modifier.basicMarquee() else Modifier),
            text = displayText,
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
            maxLines = 1,
            overflow = if (marquee) TextOverflow.Clip else TextOverflow.Ellipsis,
            style = textStyle,
            color = resolvedTextColor,
          )
        }
        Icon(
          painter = painterResource(id = R.drawable.expandmore),
          contentDescription = null,
          tint = chevronTint,
          modifier = Modifier.size(18.dp),
        )
      }
    }

    if (tonalPill) {
      Surface(
        shape = pillShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
      ) {
        triggerContent()
      }
    } else {
      triggerContent()
    }

    DropdownMenu(
      expanded = expanded,
      onDismissRequest = { expanded = false },
    ) {
      if (showAutoOption && onAutoSelected != null) {
        DropdownMenuItem(
          text = {
            Text(
              text = stringResource(R.string.langsel_auto),
              color =
                if (isAutoSource) {
                  MaterialTheme.colorScheme.primary
                } else {
                  MaterialTheme.colorScheme.onSurface
                },
            )
          },
          onClick = {
            onAutoSelected()
            expanded = false
          },
        )
        HorizontalDivider()
      }
      availableLanguages
        .sortedWith(
          compareByDescending<Language> { languageMetadata[it]?.favorite ?: false }
            .thenBy(languageNameComparator()) { it.localizedName() },
        ).forEach { language ->
          val isFavorite = languageMetadata[language]?.favorite ?: false
          DropdownMenuItem(
            text = {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
              ) {
                Text(language.localizedName())
                if (isFavorite) {
                  Icon(
                    painter = painterResource(id = R.drawable.star_filled),
                    contentDescription = null,
                    tint = Color.Unspecified,
                    modifier = Modifier.width(10.dp),
                  )
                }
              }
            },
            onClick = {
              onLanguageSelected(language)
              expanded = false
            },
          )
        }
      if (onManageLanguages != null) {
        HorizontalDivider()
        DropdownMenuItem(
          leadingIcon = {
            Icon(
              painter = painterResource(id = R.drawable.download),
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(20.dp),
            )
          },
          text = {
            Text(
              text = stringResource(R.string.langsel_manage_languages),
              style = MaterialTheme.typography.labelLarge,
              color = MaterialTheme.colorScheme.primary,
            )
          },
          onClick = {
            expanded = false
            onManageLanguages()
          },
        )
      }
    }
  }
}

private fun previewLanguage(
  code: String,
  name: String,
) = Language(
  code = code,
  displayName = name,
  shortDisplayName = name,
  script = Script.LATIN,
  writingSystem = singleScript(Script.LATIN),
  dictionaryCode = code,
)

@Preview(showBackground = true)
@Composable
fun LanguageSelectorAzerbaijaniPreview() {
  TranslatorTheme {
    Surface(
      color = MaterialTheme.colorScheme.surface,
    ) {
      LanguageSelector(
        selectedLanguage = previewLanguage("az", "Azerbaijani"),
        availableLanguages =
          listOf(
            previewLanguage("en", "English"),
            previewLanguage("es", "Spanish"),
            previewLanguage("fr", "French"),
            previewLanguage("az", "Azerbaijani"),
            previewLanguage("de", "German"),
          ),
        languageMetadata = mapOf(previewLanguage("es", "Spanish") to LanguageMetadata(favorite = true)),
        onLanguageSelected = { },
        onManageLanguages = { },
      )
    }
  }
}

@Preview(showBackground = true)
@Composable
fun LanguageSelectorSpanishPreview() {
  TranslatorTheme {
    Surface(
      color = MaterialTheme.colorScheme.surface,
    ) {
      LanguageSelector(
        selectedLanguage = previewLanguage("es", "Spanish"),
        availableLanguages =
          listOf(
            previewLanguage("en", "English"),
            previewLanguage("es", "Spanish"),
            previewLanguage("fr", "French"),
            previewLanguage("az", "Azerbaijani"),
            previewLanguage("de", "German"),
          ),
        languageMetadata = mapOf(previewLanguage("es", "Spanish") to LanguageMetadata(favorite = true)),
        onLanguageSelected = { },
      )
    }
  }
}

@Preview(showBackground = true)
@Composable
fun LanguageSelectorAutoNoDetectionPreview() {
  TranslatorTheme {
    Surface(
      color = MaterialTheme.colorScheme.surface,
    ) {
      LanguageSelector(
        selectedLanguage = previewLanguage("en", "English"),
        availableLanguages =
          listOf(
            previewLanguage("en", "English"),
            previewLanguage("es", "Spanish"),
          ),
        languageMetadata = emptyMap(),
        onLanguageSelected = { },
        isAutoSource = true,
        detectedInstalled = null,
        showAutoOption = true,
        onAutoSelected = {},
      )
    }
  }
}

@Preview(showBackground = true)
@Composable
fun LanguageSelectorAutoSpanishPreview() {
  TranslatorTheme {
    Surface(
      color = MaterialTheme.colorScheme.surface,
    ) {
      LanguageSelector(
        selectedLanguage = previewLanguage("es", "Spanish"),
        availableLanguages =
          listOf(
            previewLanguage("en", "English"),
            previewLanguage("es", "Spanish"),
          ),
        languageMetadata = emptyMap(),
        onLanguageSelected = { },
        isAutoSource = true,
        detectedInstalled = previewLanguage("es", "Spanish"),
        showAutoOption = true,
        onAutoSelected = {},
      )
    }
  }
}
