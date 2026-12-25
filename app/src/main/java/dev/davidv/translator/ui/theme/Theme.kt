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

package dev.davidv.translator.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowInsetsControllerCompat
import dev.davidv.translator.ThemeMode

internal val CollieDarkColorScheme =
  darkColorScheme(
    primary = CollieDarkPrimary,
    onPrimary = CollieDarkOnPrimary,
    primaryContainer = CollieDarkPrimaryContainer,
    onPrimaryContainer = CollieDarkOnPrimaryContainer,
    secondary = CollieDarkSecondary,
    onSecondary = CollieDarkOnSecondary,
    secondaryContainer = CollieDarkSecondaryContainer,
    onSecondaryContainer = CollieDarkOnSecondaryContainer,
    tertiary = CollieDarkTertiary,
    onTertiary = CollieDarkOnTertiary,
    tertiaryContainer = CollieDarkTertiaryContainer,
    onTertiaryContainer = CollieDarkOnTertiaryContainer,
    background = CollieDarkBackground,
    onBackground = CollieDarkOnBackground,
    surface = CollieDarkSurface,
    onSurface = CollieDarkOnSurface,
    surfaceVariant = CollieDarkSurfaceVariant,
    onSurfaceVariant = CollieDarkOnSurfaceVariant,
    surfaceContainerLowest = CollieDarkSurfaceContainerLowest,
    surfaceContainerLow = CollieDarkSurfaceContainerLow,
    surfaceContainer = CollieDarkSurfaceContainer,
    surfaceContainerHigh = CollieDarkSurfaceContainerHigh,
    surfaceContainerHighest = CollieDarkSurfaceContainerHighest,
    outline = CollieDarkOutline,
    outlineVariant = CollieDarkOutlineVariant,
    error = CollieDarkError,
    onError = CollieDarkOnError,
    errorContainer = CollieDarkErrorContainer,
    onErrorContainer = CollieDarkOnErrorContainer,
    inverseSurface = CollieDarkInverseSurface,
    inverseOnSurface = CollieDarkInverseOnSurface,
    inversePrimary = CollieDarkInversePrimary,
  )

internal val CollieLightColorScheme =
  lightColorScheme(
    primary = CollieLightPrimary,
    onPrimary = CollieLightOnPrimary,
    primaryContainer = CollieLightPrimaryContainer,
    onPrimaryContainer = CollieLightOnPrimaryContainer,
    secondary = CollieLightSecondary,
    onSecondary = CollieLightOnSecondary,
    secondaryContainer = CollieLightSecondaryContainer,
    onSecondaryContainer = CollieLightOnSecondaryContainer,
    tertiary = CollieLightTertiary,
    onTertiary = CollieLightOnTertiary,
    tertiaryContainer = CollieLightTertiaryContainer,
    onTertiaryContainer = CollieLightOnTertiaryContainer,
    background = CollieLightBackground,
    onBackground = CollieLightOnBackground,
    surface = CollieLightSurface,
    onSurface = CollieLightOnSurface,
    surfaceVariant = CollieLightSurfaceVariant,
    onSurfaceVariant = CollieLightOnSurfaceVariant,
    surfaceContainerLowest = CollieLightSurfaceContainerLowest,
    surfaceContainerLow = CollieLightSurfaceContainerLow,
    surfaceContainer = CollieLightSurfaceContainer,
    surfaceContainerHigh = CollieLightSurfaceContainerHigh,
    surfaceContainerHighest = CollieLightSurfaceContainerHighest,
    outline = CollieLightOutline,
    outlineVariant = CollieLightOutlineVariant,
    error = CollieLightError,
    onError = CollieLightOnError,
    errorContainer = CollieLightErrorContainer,
    onErrorContainer = CollieLightOnErrorContainer,
    inverseSurface = CollieLightInverseSurface,
    inverseOnSurface = CollieLightInverseOnSurface,
    inversePrimary = CollieLightInversePrimary,
  )

val LocalIsDarkTheme = staticCompositionLocalOf { false }

@Composable
@ReadOnlyComposable
fun appCanvasColor(): Color =
  if (LocalIsDarkTheme.current) {
    MaterialTheme.colorScheme.background
  } else {
    MaterialTheme.colorScheme.surfaceContainer
  }

@Composable
@ReadOnlyComposable
fun appCardColor(): Color =
  if (LocalIsDarkTheme.current) {
    MaterialTheme.colorScheme.surfaceContainer
  } else {
    MaterialTheme.colorScheme.surfaceContainerLowest
  }

@Composable
fun resolveDarkTheme(themeMode: ThemeMode): Boolean =
  when (themeMode) {
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
  }

@Immutable
data class AppSurfaces(
  val screen: Color,
  val card: Color,
)

val LocalAppSurfaces = staticCompositionLocalOf<AppSurfaces> { error("AppSurfaces read outside TranslatorTheme") }

// Cards must read as raised above the screen: in light that means whiter, in dark it means lighter than a near-black screen.
private const val DARK_CARD_LIFT = 0.06f

private fun appSurfacesFor(
  colorScheme: ColorScheme,
  darkTheme: Boolean,
): AppSurfaces =
  if (darkTheme) {
    // Derived from the background rather than taken from surfaceContainer: ROM "pure black" modes (LineageOS) blacken
    // only some container roles, which put black cards on a grey screen.
    AppSurfaces(
      screen = colorScheme.background,
      card = colorScheme.onSurface.copy(alpha = DARK_CARD_LIFT).compositeOver(colorScheme.background),
    )
  } else {
    AppSurfaces(screen = colorScheme.surfaceContainer, card = colorScheme.surfaceContainerLowest)
  }

@Composable
fun TranslatorTheme(
  darkTheme: Boolean = isSystemInDarkTheme(),
  // Collieglot's warm brand palette is the default; selectable palettes and Android 12+ dynamic color are opt-in.
  themePalette: String = UserPalettes.COLLIE_ID,
  pureBlackDark: Boolean = false,
  dynamicColor: Boolean = false,
  content: @Composable () -> Unit,
) {
  val baseColorScheme =
    when {
      (themePalette == UserPalettes.SYSTEM_ID || dynamicColor) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
        val context = LocalContext.current
        if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
      }

      else -> {
        val selectedPalette = UserPalettes.byId(themePalette)
        when {
          selectedPalette != null -> selectedPalette.colorScheme(darkTheme)
          darkTheme -> CollieDarkColorScheme
          else -> CollieLightColorScheme
        }
      }
    }
  val colorScheme = if (darkTheme && pureBlackDark) baseColorScheme.withPureBlack() else baseColorScheme

  val view = LocalView.current
  if (!view.isInEditMode) {
    SideEffect {
      val window = view.context.findActivity()?.window ?: return@SideEffect
      val controller = WindowInsetsControllerCompat(window, view)
      controller.isAppearanceLightStatusBars = !darkTheme
      controller.isAppearanceLightNavigationBars = !darkTheme
    }
  }

  val configuration = LocalConfiguration.current
  val layoutDensity = layoutDensityFor(configuration.screenWidthDp)

  CompositionLocalProvider(
    LocalLayoutDensity provides layoutDensity,
    LocalIsDarkTheme provides darkTheme,
    LocalAppSurfaces provides appSurfacesFor(colorScheme, darkTheme),
  ) {
    MaterialTheme(
      colorScheme = colorScheme,
      typography = Typography,
      content = content,
    )
  }
}

private tailrec fun Context.findActivity(): Activity? =
  when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
  }
