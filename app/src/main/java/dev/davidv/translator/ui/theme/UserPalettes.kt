/*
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

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import dev.davidv.translator.R

/**
 * A built-in fixed-seed Material Design 3 palette matching Collie Trailblazer's user theming roles.
 */
class UserPalette internal constructor(
  /** Stable ID stored in preferences. */
  val id: String,
  /** Translatable display name, named after the palette's rendered primary color. */
  @get:StringRes val nameRes: Int,
  val seed: Color,
  /** Material dynamic scheme variant the roles were generated with, such as "vibrant". */
  val scheme: String,
  val light: ColorScheme,
  val dark: ColorScheme,
  /** Primary, secondary container, tertiary and surface, for a palette preview. */
  val lightSwatch: List<Color>,
  val darkSwatch: List<Color>,
) {
  fun colorScheme(isDarkMode: Boolean): ColorScheme = if (isDarkMode) dark else light

  fun swatch(isDarkMode: Boolean): List<Color> = if (isDarkMode) darkSwatch else lightSwatch
}

object UserPalettes {
  /** Collieglot's own warm default palette. */
  const val COLLIE_ID = "collie"

  /** Android 12+ Material You wallpaper dynamic palette. */
  const val SYSTEM_ID = "system"

  val BLUE_TONAL_SPOT =
    UserPalette(
      id = "blue_tonal_spot",
      nameRes = R.string.user_palette_name_blue_tonal_spot,
      seed = Color(0xFF3D6FD8),
      scheme = "tonal_spot",
      light =
        lightColorScheme(
          primary = Color(0xFF485D92),
          onPrimary = Color(0xFFFFFFFF),
          primaryContainer = Color(0xFFDAE2FF),
          onPrimaryContainer = Color(0xFF001946),
          inversePrimary = Color(0xFFB1C5FF),
          secondary = Color(0xFF585E71),
          onSecondary = Color(0xFFFFFFFF),
          secondaryContainer = Color(0xFFDCE2F9),
          onSecondaryContainer = Color(0xFF151B2C),
          tertiary = Color(0xFF735572),
          onTertiary = Color(0xFFFFFFFF),
          tertiaryContainer = Color(0xFFFED7FA),
          onTertiaryContainer = Color(0xFF2A122C),
          error = Color(0xFFBA1A1A),
          onError = Color(0xFFFFFFFF),
          errorContainer = Color(0xFFFFDAD6),
          onErrorContainer = Color(0xFF410002),
          background = Color(0xFFFAF8FF),
          onBackground = Color(0xFF1A1B21),
          surface = Color(0xFFFAF8FF),
          onSurface = Color(0xFF1A1B21),
          surfaceVariant = Color(0xFFE1E2EC),
          onSurfaceVariant = Color(0xFF44464F),
          inverseSurface = Color(0xFF2F3036),
          inverseOnSurface = Color(0xFFF1F0F7),
          surfaceTint = Color(0xFF485D92),
          surfaceDim = Color(0xFFDAD9E0),
          surfaceBright = Color(0xFFFAF8FF),
          surfaceContainerLowest = Color(0xFFFFFFFF),
          surfaceContainerLow = Color(0xFFF4F3FA),
          surfaceContainer = Color(0xFFEEEDF4),
          surfaceContainerHigh = Color(0xFFE8E7EF),
          surfaceContainerHighest = Color(0xFFE2E2E9),
          outline = Color(0xFF757780),
          outlineVariant = Color(0xFFC5C6D0),
        ),
      dark =
        darkColorScheme(
          primary = Color(0xFFB1C5FF),
          onPrimary = Color(0xFF162E60),
          primaryContainer = Color(0xFF2F4578),
          onPrimaryContainer = Color(0xFFDAE2FF),
          inversePrimary = Color(0xFF485D92),
          secondary = Color(0xFFC0C6DC),
          onSecondary = Color(0xFF2A3042),
          secondaryContainer = Color(0xFF404659),
          onSecondaryContainer = Color(0xFFDCE2F9),
          tertiary = Color(0xFFE0BBDD),
          onTertiary = Color(0xFF412742),
          tertiaryContainer = Color(0xFF593D59),
          onTertiaryContainer = Color(0xFFFED7FA),
          error = Color(0xFFFFB4AB),
          onError = Color(0xFF690005),
          errorContainer = Color(0xFF93000A),
          onErrorContainer = Color(0xFFFFDAD6),
          background = Color(0xFF121318),
          onBackground = Color(0xFFE2E2E9),
          surface = Color(0xFF121318),
          onSurface = Color(0xFFE2E2E9),
          surfaceVariant = Color(0xFF44464F),
          onSurfaceVariant = Color(0xFFC5C6D0),
          inverseSurface = Color(0xFFE2E2E9),
          inverseOnSurface = Color(0xFF2F3036),
          surfaceTint = Color(0xFFB1C5FF),
          surfaceDim = Color(0xFF121318),
          surfaceBright = Color(0xFF38393F),
          surfaceContainerLowest = Color(0xFF0D0E13),
          surfaceContainerLow = Color(0xFF1A1B21),
          surfaceContainer = Color(0xFF1E1F25),
          surfaceContainerHigh = Color(0xFF282A2F),
          surfaceContainerHighest = Color(0xFF33343A),
          outline = Color(0xFF8F9099),
          outlineVariant = Color(0xFF44464F),
        ),
      lightSwatch = listOf(Color(0xFF485D92), Color(0xFFDCE2F9), Color(0xFF735572), Color(0xFFFAF8FF)),
      darkSwatch = listOf(Color(0xFFB1C5FF), Color(0xFF404659), Color(0xFFE0BBDD), Color(0xFF121318)),
    )

  val TEAL_VIBRANT =
    UserPalette(
      id = "teal_vibrant",
      nameRes = R.string.user_palette_name_teal_vibrant,
      seed = Color(0xFF00897B),
      scheme = "vibrant",
      light =
        lightColorScheme(
          primary = Color(0xFF006B5F),
          onPrimary = Color(0xFFFFFFFF),
          primaryContainer = Color(0xFF00FEE5),
          onPrimaryContainer = Color(0xFF00201C),
          inversePrimary = Color(0xFF00DEC9),
          secondary = Color(0xFF386569),
          onSecondary = Color(0xFFFFFFFF),
          secondaryContainer = Color(0xFFBCEBEE),
          onSecondaryContainer = Color(0xFF002022),
          tertiary = Color(0xFF216678),
          onTertiary = Color(0xFFFFFFFF),
          tertiaryContainer = Color(0xFFB1ECFF),
          onTertiaryContainer = Color(0xFF001F27),
          error = Color(0xFFBA1A1A),
          onError = Color(0xFFFFFFFF),
          errorContainer = Color(0xFFFFDAD6),
          onErrorContainer = Color(0xFF410002),
          background = Color(0xFFEEFDF8),
          onBackground = Color(0xFF111E1C),
          surface = Color(0xFFEEFDF8),
          onSurface = Color(0xFF111E1C),
          surfaceVariant = Color(0xFFD4E7E2),
          onSurfaceVariant = Color(0xFF394A47),
          inverseSurface = Color(0xFF263330),
          inverseOnSurface = Color(0xFFE5F4F0),
          surfaceTint = Color(0xFF006B5F),
          surfaceDim = Color(0xFFCFDDD9),
          surfaceBright = Color(0xFFEEFDF8),
          surfaceContainerLowest = Color(0xFFFFFFFF),
          surfaceContainerLow = Color(0xFFE8F7F2),
          surfaceContainer = Color(0xFFE2F1ED),
          surfaceContainerHigh = Color(0xFFDDEBE7),
          surfaceContainerHighest = Color(0xFFD7E6E1),
          outline = Color(0xFF697B77),
          outlineVariant = Color(0xFFB8CAC6),
        ),
      dark =
        darkColorScheme(
          primary = Color(0xFF00DEC9),
          onPrimary = Color(0xFF003731),
          primaryContainer = Color(0xFF005048),
          onPrimaryContainer = Color(0xFF00FEE5),
          inversePrimary = Color(0xFF006B5F),
          secondary = Color(0xFFA0CFD2),
          onSecondary = Color(0xFF00373A),
          secondaryContainer = Color(0xFF1E4D51),
          onSecondaryContainer = Color(0xFFBCEBEE),
          tertiary = Color(0xFF91D0E4),
          onTertiary = Color(0xFF003641),
          tertiaryContainer = Color(0xFF004E5E),
          onTertiaryContainer = Color(0xFFB1ECFF),
          error = Color(0xFFFFB4AB),
          onError = Color(0xFF690005),
          errorContainer = Color(0xFF93000A),
          onErrorContainer = Color(0xFFFFDAD6),
          background = Color(0xFF091613),
          onBackground = Color(0xFFD7E6E1),
          surface = Color(0xFF091613),
          onSurface = Color(0xFFD7E6E1),
          surfaceVariant = Color(0xFF394A47),
          onSurfaceVariant = Color(0xFFB8CAC6),
          inverseSurface = Color(0xFFD7E6E1),
          inverseOnSurface = Color(0xFF263330),
          surfaceTint = Color(0xFF00DEC9),
          surfaceDim = Color(0xFF091613),
          surfaceBright = Color(0xFF2F3C39),
          surfaceContainerLowest = Color(0xFF05100E),
          surfaceContainerLow = Color(0xFF111E1C),
          surfaceContainer = Color(0xFF152220),
          surfaceContainerHigh = Color(0xFF202C2A),
          surfaceContainerHighest = Color(0xFF2A3735),
          outline = Color(0xFF829490),
          outlineVariant = Color(0xFF394A47),
        ),
      lightSwatch = listOf(Color(0xFF006B5F), Color(0xFFBCEBEE), Color(0xFF216678), Color(0xFFEEFDF8)),
      darkSwatch = listOf(Color(0xFF00DEC9), Color(0xFF1E4D51), Color(0xFF91D0E4), Color(0xFF091613)),
    )

  val PLUM_EXPRESSIVE =
    UserPalette(
      id = "plum_expressive",
      nameRes = R.string.user_palette_name_plum_expressive,
      seed = Color(0xFFB8860B),
      scheme = "expressive",
      light =
        lightColorScheme(
          primary = Color(0xFF7B4D88),
          onPrimary = Color(0xFFFFFFFF),
          primaryContainer = Color(0xFFFAD7FF),
          onPrimaryContainer = Color(0xFF310540),
          inversePrimary = Color(0xFFEAB4F7),
          secondary = Color(0xFF56633B),
          onSecondary = Color(0xFFFFFFFF),
          secondaryContainer = Color(0xFFD9E9B6),
          onSecondaryContainer = Color(0xFF141F01),
          tertiary = Color(0xFF695F1E),
          onTertiary = Color(0xFFFFFFFF),
          tertiaryContainer = Color(0xFFF2E494),
          onTertiaryContainer = Color(0xFF201C00),
          error = Color(0xFFBA1A1A),
          onError = Color(0xFFFFFFFF),
          errorContainer = Color(0xFFFFDAD6),
          onErrorContainer = Color(0xFF410002),
          background = Color(0xFFFFF9EE),
          onBackground = Color(0xFF1F1B10),
          surface = Color(0xFFFFF9EE),
          onSurface = Color(0xFF1F1B10),
          surfaceVariant = Color(0xFFECE2C6),
          onSurfaceVariant = Color(0xFF4C4732),
          inverseSurface = Color(0xFF343024),
          inverseOnSurface = Color(0xFFF8F0DD),
          surfaceTint = Color(0xFF7B4D88),
          surfaceDim = Color(0xFFE1D9C7),
          surfaceBright = Color(0xFFFFF9EE),
          surfaceContainerLowest = Color(0xFFFFFFFF),
          surfaceContainerLow = Color(0xFFFBF3E0),
          surfaceContainer = Color(0xFFF5EDDB),
          surfaceContainerHigh = Color(0xFFF0E8D5),
          surfaceContainerHighest = Color(0xFFEAE2CF),
          outline = Color(0xFF7E775F),
          outlineVariant = Color(0xFFCFC6AB),
        ),
      dark =
        darkColorScheme(
          primary = Color(0xFFEAB4F7),
          onPrimary = Color(0xFF481E56),
          primaryContainer = Color(0xFF61356E),
          onPrimaryContainer = Color(0xFFFAD7FF),
          inversePrimary = Color(0xFF7B4D88),
          secondary = Color(0xFFBDCC9C),
          onSecondary = Color(0xFF293412),
          secondaryContainer = Color(0xFF3F4B26),
          onSecondaryContainer = Color(0xFFD9E9B6),
          tertiary = Color(0xFFD5C87B),
          onTertiary = Color(0xFF373100),
          tertiaryContainer = Color(0xFF504705),
          onTertiaryContainer = Color(0xFFF2E494),
          error = Color(0xFFFFB4AB),
          onError = Color(0xFF690005),
          errorContainer = Color(0xFF93000A),
          onErrorContainer = Color(0xFFFFDAD6),
          background = Color(0xFF161309),
          onBackground = Color(0xFFEAE2CF),
          surface = Color(0xFF161309),
          onSurface = Color(0xFFEAE2CF),
          surfaceVariant = Color(0xFF4C4732),
          onSurfaceVariant = Color(0xFFCFC6AB),
          inverseSurface = Color(0xFFEAE2CF),
          inverseOnSurface = Color(0xFF343024),
          surfaceTint = Color(0xFFEAB4F7),
          surfaceDim = Color(0xFF161309),
          surfaceBright = Color(0xFF3D392C),
          surfaceContainerLowest = Color(0xFF110E05),
          surfaceContainerLow = Color(0xFF1F1B10),
          surfaceContainer = Color(0xFF231F14),
          surfaceContainerHigh = Color(0xFF2D2A1E),
          surfaceContainerHighest = Color(0xFF383528),
          outline = Color(0xFF989078),
          outlineVariant = Color(0xFF4C4732),
        ),
      lightSwatch = listOf(Color(0xFF7B4D88), Color(0xFFD9E9B6), Color(0xFF695F1E), Color(0xFFFFF9EE)),
      darkSwatch = listOf(Color(0xFFEAB4F7), Color(0xFF3F4B26), Color(0xFFD5C87B), Color(0xFF161309)),
    )

  val SLATE_NEUTRAL =
    UserPalette(
      id = "slate_neutral",
      nameRes = R.string.user_palette_name_slate_neutral,
      seed = Color(0xFF5B6B7A),
      scheme = "neutral",
      light =
        lightColorScheme(
          primary = Color(0xFF55606A),
          onPrimary = Color(0xFFFFFFFF),
          primaryContainer = Color(0xFFD9E4F0),
          onPrimaryContainer = Color(0xFF121D25),
          inversePrimary = Color(0xFFBDC8D4),
          secondary = Color(0xFF595F65),
          onSecondary = Color(0xFFFFFFFF),
          secondaryContainer = Color(0xFFDEE3EA),
          onSecondaryContainer = Color(0xFF161C22),
          tertiary = Color(0xFF50606F),
          onTertiary = Color(0xFFFFFFFF),
          tertiaryContainer = Color(0xFFD4E4F6),
          onTertiaryContainer = Color(0xFF0D1D2A),
          error = Color(0xFFBA1A1A),
          onError = Color(0xFFFFFFFF),
          errorContainer = Color(0xFFFFDAD6),
          onErrorContainer = Color(0xFF410002),
          background = Color(0xFFFBF9FA),
          onBackground = Color(0xFF1B1C1D),
          surface = Color(0xFFFBF9FA),
          onSurface = Color(0xFF1B1C1D),
          surfaceVariant = Color(0xFFE4E2E3),
          onSurfaceVariant = Color(0xFF464748),
          inverseSurface = Color(0xFF303031),
          inverseOnSurface = Color(0xFFF2F0F1),
          surfaceTint = Color(0xFF55606A),
          surfaceDim = Color(0xFFDBD9DA),
          surfaceBright = Color(0xFFFBF9FA),
          surfaceContainerLowest = Color(0xFFFFFFFF),
          surfaceContainerLow = Color(0xFFF5F3F4),
          surfaceContainer = Color(0xFFEFEDEE),
          surfaceContainerHigh = Color(0xFFEAE7E9),
          surfaceContainerHighest = Color(0xFFE4E2E3),
          outline = Color(0xFF777778),
          outlineVariant = Color(0xFFC8C6C7),
        ),
      dark =
        darkColorScheme(
          primary = Color(0xFFBDC8D4),
          onPrimary = Color(0xFF27323B),
          primaryContainer = Color(0xFF3D4852),
          onPrimaryContainer = Color(0xFFD9E4F0),
          inversePrimary = Color(0xFF55606A),
          secondary = Color(0xFFC1C7CE),
          onSecondary = Color(0xFF2B3137),
          secondaryContainer = Color(0xFF42474D),
          onSecondaryContainer = Color(0xFFDEE3EA),
          tertiary = Color(0xFFB8C8D9),
          onTertiary = Color(0xFF22323F),
          tertiaryContainer = Color(0xFF394856),
          onTertiaryContainer = Color(0xFFD4E4F6),
          error = Color(0xFFFFB4AB),
          onError = Color(0xFF690005),
          errorContainer = Color(0xFF93000A),
          onErrorContainer = Color(0xFFFFDAD6),
          background = Color(0xFF131314),
          onBackground = Color(0xFFE4E2E3),
          surface = Color(0xFF131314),
          onSurface = Color(0xFFE4E2E3),
          surfaceVariant = Color(0xFF464748),
          onSurfaceVariant = Color(0xFFC8C6C7),
          inverseSurface = Color(0xFFE4E2E3),
          inverseOnSurface = Color(0xFF303031),
          surfaceTint = Color(0xFFBDC8D4),
          surfaceDim = Color(0xFF131314),
          surfaceBright = Color(0xFF39393A),
          surfaceContainerLowest = Color(0xFF0D0E0F),
          surfaceContainerLow = Color(0xFF1B1C1D),
          surfaceContainer = Color(0xFF1F2021),
          surfaceContainerHigh = Color(0xFF292A2B),
          surfaceContainerHighest = Color(0xFF343536),
          outline = Color(0xFF919091),
          outlineVariant = Color(0xFF464748),
        ),
      lightSwatch = listOf(Color(0xFF55606A), Color(0xFFDEE3EA), Color(0xFF50606F), Color(0xFFFBF9FA)),
      darkSwatch = listOf(Color(0xFFBDC8D4), Color(0xFF42474D), Color(0xFFB8C8D9), Color(0xFF131314)),
    )

  /** The built-in palettes, in display order. */
  val all: List<UserPalette> = listOf(BLUE_TONAL_SPOT, TEAL_VIBRANT, PLUM_EXPRESSIVE, SLATE_NEUTRAL)

  /** The palette with [id], or null for Collieglot, System, and unknown IDs. */
  fun byId(id: String?): UserPalette? = all.firstOrNull { it.id == id }

  /** Display-ordered palette IDs for the Appearance palette picker. */
  fun availableIds(includeSystem: Boolean): List<String> =
    buildList {
      add(COLLIE_ID)
      if (includeSystem) add(SYSTEM_ID)
      all.forEach { add(it.id) }
    }
}

/**
 * Pure black replaces base background/surface roles with black in an effectively dark theme.
 * Elevated containers, accents and foregrounds keep their palette values so cards, sheets and
 * dialogs still stand out from the background.
 */
fun ColorScheme.withPureBlack(): ColorScheme =
  copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black,
  )

/**
 * Preview swatch colors for [id] in the same order as [UserPalette.swatch]:
 * primary, secondaryContainer, tertiary, and surface.
 */
@Composable
fun paletteSwatch(
  id: String,
  darkTheme: Boolean,
): List<Color> {
  val builtIn = UserPalettes.byId(id)
  return if (builtIn != null) {
    builtIn.swatch(darkTheme)
  } else {
    val scheme =
      when {
        id == UserPalettes.SYSTEM_ID && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
          val context = LocalContext.current
          if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> CollieDarkColorScheme
        else -> CollieLightColorScheme
      }
    listOf(scheme.primary, scheme.secondaryContainer, scheme.tertiary, scheme.surface)
  }
}
