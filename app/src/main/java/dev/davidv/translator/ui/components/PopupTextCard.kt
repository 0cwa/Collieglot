// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.davidv.translator.AppSettings
import dev.davidv.translator.Language
import dev.davidv.translator.LaunchMode
import dev.davidv.translator.R
import dev.davidv.translator.ui.theme.AppLayout
import dev.davidv.translator.ui.theme.LayoutDensity
import dev.davidv.translator.ui.theme.appCardColor

// Only the active card uses the popup toolbar. The split view and full screen
// keep the ordinary card layout, including their separate language headings.
internal val LocalPopupPanel = compositionLocalOf<PopupPanel?> { null }

// An empty selection or a missing language needs an editor. While translating
// a selection, keep the result panel in place unless the user asks to edit.
internal class PopupPanel(
  result: String?,
  translating: Boolean,
  inputRequested: Boolean,
  toggle: () -> Unit,
  reply: ((String) -> Unit)?,
) {
  private val translation = result?.takeIf { it.isNotBlank() }
  val showInput = inputRequested || (translation == null && !translating)
  val loading = !showInput && translation == null
  val onSwitch = toggle.takeIf { translation != null || translating }
  val onReplace: (() -> Unit)? =
    if (!showInput && translation != null && reply != null) {
      { reply(translation) }
    } else {
      null
    }

  @Composable
  fun Content(
    input: @Composable (Modifier) -> Unit,
    output: @Composable (Modifier) -> Unit,
  ) {
    // Keep each text's scroll position when the reader checks the other one.
    val panes = rememberSaveableStateHolder()
    CompositionLocalProvider(LocalPopupPanel provides this) {
      panes.SaveableStateProvider(showInput) {
        if (showInput) input(Modifier.fillMaxSize()) else output(Modifier.fillMaxSize())
      }
    }
  }
}

@Composable
internal fun Modifier.translationScroll(): Modifier {
  val scroll = rememberScrollState()
  if (LocalPopupPanel.current == null) return verticalScroll(scroll)

  // Fade only at edges where there is more text to read. A short translation
  // and the last line of a long one stay at full contrast.
  val card = appCardColor()
  val clear = card.copy(alpha = 0f)
  return drawWithCache {
    val edge = minOf(12.dp.toPx(), size.height / 4f)
    val top = Brush.verticalGradient(listOf(card, clear), endY = edge)
    val bottom = Brush.verticalGradient(listOf(clear, card), startY = size.height - edge)
    onDrawWithContent {
      drawContent()
      if (scroll.canScrollBackward) drawRect(top)
      if (scroll.canScrollForward) drawRect(bottom)
    }
  }.verticalScroll(scroll)
}

private val regularPopupDimens =
  LayoutDensity.Regular.dimens.copy(screenHorizontalPadding = 8.dp, screenBottomPadding = 8.dp, sectionSpacing = 8.dp)

internal val LayoutDensity.popupDimens get() = if (this == LayoutDensity.Regular) regularPopupDimens else dimens

// Keep the full name for accessibility even when there is only room for a
// language code. Measuring the label also handles long names and large fonts.
@Composable
internal fun PopupLanguageLabel(
  name: String,
  language: Language?,
  modifier: Modifier,
) {
  val style = MaterialTheme.typography.titleSmall
  val measurer = rememberTextMeasurer()
  BoxWithConstraints(modifier.clearAndSetSemantics { text = AnnotatedString(name) }) {
    val fits = measurer.measure(name, style, maxLines = 1).size.width <= constraints.maxWidth
    Text(if (fits) name else language?.code?.uppercase() ?: "✨", style = style, maxLines = 1)
  }
}

// Budget for the picker, actions, their insets and two lines of text. The
// parent still caps this at the space available above the keyboard.
@Composable
internal fun minimumPopupHeight(settings: AppSettings): Dp {
  val dimens = AppLayout.dimens
  val typography = MaterialTheme.typography
  return with(LocalDensity.current) {
    val picker = maxOf(dimens.languageRowButtonSize, typography.titleSmall.lineHeight.toDp() + 16.dp)
    val actions = maxOf(48.dp, typography.labelLarge.lineHeight.toDp() + 16.dp)
    val tabs = if (settings.multiTargetEnabled) typography.labelMedium.lineHeight.toDp() + 8.dp else 0.dp
    val text = (typography.bodyLarge.lineHeight * settings.fontFactor).toDp() * 2
    picker + actions + tabs + text + 60.dp
  }
}

// On a short phone the keyboard can leave less than our minimum even with
// the popup fully expanded. Reclaim the picker row until the keyboard closes.
@Composable
internal fun hidePopupLanguages(
  height: Dp,
  settings: AppSettings,
): Boolean = WindowInsets.ime.getBottom(LocalDensity.current) > 0 && height < minimumPopupHeight(settings) - 16.dp

internal fun popupFitsBothCards(
  height: Dp,
  density: LayoutDensity,
  fontScale: Float,
): Boolean {
  val dims = density.dimens
  val header = dims.cardPaddingTop + dims.cardHeaderMinHeight + dims.cardBodyPaddingTop + dims.cardPaddingBottom
  val divider = if (density == LayoutDensity.Compact) dims.sectionSpacing else SplitHandleHeight
  return height >= divider + (header + 40.dp * fontScale) * 2
}

internal enum class PopupLayout { Single, Split, EditingSplit }

// Changing from split cards to a single panel recreates the native EditText
// and drops focus. Keep the same editor while the keyboard borrows space.
@Composable
internal fun popupLayout(
  mode: LaunchMode,
  settings: AppSettings,
  height: Dp,
): PopupLayout {
  if (mode != LaunchMode.ReadonlyModal || settings.onlyShowOutputOnReadonlyModal) return PopupLayout.Single
  val density = LocalDensity.current
  val fits = popupFitsBothCards(height, AppLayout.density, settings.fontFactor * density.fontScale)
  val splitBeforeKeyboard = remember { mutableStateOf(fits) }
  val keyboardOpen = WindowInsets.ime.getBottom(density) > 0
  if (!keyboardOpen) SideEffect { splitBeforeKeyboard.value = fits }
  return when {
    keyboardOpen && !splitBeforeKeyboard.value -> PopupLayout.Single
    fits -> PopupLayout.Split
    keyboardOpen -> PopupLayout.EditingSplit
    else -> PopupLayout.Single
  }
}

// The language picker already identifies both languages. In a short popup, give
// the first line to the text and share one bottom row between all its actions.
@Composable
internal fun PopupTextCard(
  panel: PopupPanel,
  modifier: Modifier,
  tabs: (@Composable () -> Unit)?,
  tools: @Composable RowScope.() -> Unit,
  body: @Composable () -> Unit,
) {
  val dimens = AppLayout.dimens
  AppCard(modifier = modifier) {
    Column(Modifier.fillMaxSize().padding(horizontal = 8.dp)) {
      if (tabs != null) {
        Box(Modifier.fillMaxWidth().padding(start = 8.dp, top = 8.dp)) { tabs() }
      }
      Box(
        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
      ) {
        if (panel.loading) {
          Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            Text(stringResource(R.string.doc_progress_translating), style = MaterialTheme.typography.bodyMedium)
          }
        } else {
          body()
        }
      }
      HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
      Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        if (panel.onSwitch != null) {
          val keyboard = LocalSoftwareKeyboardController.current
          val switchPane = {
            if (panel.showInput) keyboard?.hide()
            panel.onSwitch.invoke()
          }
          BoxWithConstraints(Modifier.weight(1f)) {
            val label = stringResource(if (panel.showInput) R.string.feature_translation else R.string.a11y_show_original)
            if (maxWidth >= 112.dp * LocalDensity.current.fontScale) {
              TextButton(onClick = switchPane) {
                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
              }
            } else {
              val icon = painterResource(if (panel.showInput) R.drawable.ic_translate_button else R.drawable.flip)
              IconButton(onClick = switchPane, modifier = Modifier.size(dimens.toolButtonSize)) {
                Icon(icon, contentDescription = label, modifier = Modifier.size(dimens.toolIconSize))
              }
            }
          }
        }
        tools()
        if (panel.onReplace != null) {
          FilledIconButton(onClick = panel.onReplace, modifier = Modifier.size(dimens.toolButtonSize)) {
            Icon(painterResource(R.drawable.check_plain), contentDescription = stringResource(R.string.a11y_replace_text))
          }
        }
      }
    }
  }
}
