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

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class UserPalettesTest {
  @Test
  fun byIdResolvesAllBuiltInPalettes() {
    assertSame(UserPalettes.BLUE_TONAL_SPOT, UserPalettes.byId("blue_tonal_spot"))
    assertSame(UserPalettes.TEAL_VIBRANT, UserPalettes.byId("teal_vibrant"))
    assertSame(UserPalettes.PLUM_EXPRESSIVE, UserPalettes.byId("plum_expressive"))
    assertSame(UserPalettes.SLATE_NEUTRAL, UserPalettes.byId("slate_neutral"))
    assertEquals(4, UserPalettes.all.size)
  }

  @Test
  fun byIdReturnsNullForCollieSystemAndUnknownIds() {
    assertNull(UserPalettes.byId(UserPalettes.COLLIE_ID))
    assertNull(UserPalettes.byId(UserPalettes.SYSTEM_ID))
    assertNull(UserPalettes.byId("unknown_palette"))
    assertNull(UserPalettes.byId(""))
    assertNull(UserPalettes.byId(null))
  }

  @Test
  fun swatchesMatchSchemeRoles() {
    UserPalettes.all.forEach { palette ->
      assertEquals(
        listOf(
          palette.light.primary,
          palette.light.secondaryContainer,
          palette.light.tertiary,
          palette.light.surface,
        ),
        palette.swatch(isDarkMode = false),
      )
      assertEquals(
        listOf(
          palette.dark.primary,
          palette.dark.secondaryContainer,
          palette.dark.tertiary,
          palette.dark.surface,
        ),
        palette.swatch(isDarkMode = true),
      )
    }
  }

  @Test
  fun availableIdsRespectDisplayOrderAndSystemFlag() {
    assertEquals(
      listOf("collie", "system", "blue_tonal_spot", "teal_vibrant", "plum_expressive", "slate_neutral"),
      UserPalettes.availableIds(includeSystem = true),
    )
    assertEquals(
      listOf("collie", "blue_tonal_spot", "teal_vibrant", "plum_expressive", "slate_neutral"),
      UserPalettes.availableIds(includeSystem = false),
    )
  }

  @Test
  fun withPureBlackReplacesBaseRolesAndKeepsElevatedContainersAndAccents() {
    val darkSchemes = listOf(CollieDarkColorScheme) + UserPalettes.all.map { it.dark }

    darkSchemes.forEach { scheme ->
      val pureBlack = scheme.withPureBlack()
      assertEquals(Color.Black, pureBlack.background)
      assertEquals(Color.Black, pureBlack.surface)
      assertEquals(Color.Black, pureBlack.surfaceDim)
      assertEquals(Color.Black, pureBlack.surfaceContainerLowest)
      assertEquals(scheme.primary, pureBlack.primary)
      assertEquals(scheme.surfaceContainer, pureBlack.surfaceContainer)
      assertEquals(scheme.surfaceContainerLow, pureBlack.surfaceContainerLow)
      assertEquals(scheme.surfaceContainerHigh, pureBlack.surfaceContainerHigh)
      assertEquals(scheme.onSurface, pureBlack.onSurface)
      assertTrue(pureBlack.surfaceContainer.luminance() > pureBlack.background.luminance())
    }
  }

  @Test
  fun darkPalettesFollowMaterial3TonalSurfaceHierarchy() {
    val darkSchemes = listOf(CollieDarkColorScheme) + UserPalettes.all.map { it.dark }

    assertEquals(CollieDarkBackground, CollieDarkColorScheme.surface)
    darkSchemes.forEach { scheme ->
      assertEquals(scheme.background, scheme.surface)
      assertTrue(scheme.surfaceContainerLowest.luminance() < scheme.background.luminance())
      assertTrue(scheme.background.luminance() < scheme.surfaceContainerLow.luminance())
      assertTrue(scheme.surfaceContainerLow.luminance() < scheme.surfaceContainer.luminance())
      assertTrue(scheme.surfaceContainer.luminance() < scheme.surfaceContainerHigh.luminance())
      assertTrue(scheme.surfaceContainerHigh.luminance() < scheme.surfaceContainerHighest.luminance())
    }
  }
}
