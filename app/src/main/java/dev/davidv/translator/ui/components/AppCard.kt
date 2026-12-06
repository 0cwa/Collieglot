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

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.davidv.translator.ui.theme.LocalIsDarkTheme
import dev.davidv.translator.ui.theme.appCardColor

// Shared card surface across input/output, settings, and provider screens:
// crisp border separation on the warm paper light canvas, tonal separation in dark mode.
@Composable
fun AppCard(
  modifier: Modifier = Modifier,
  containerColor: Color = appCardColor(),
  content: @Composable () -> Unit,
) {
  val isDark = LocalIsDarkTheme.current
  Surface(
    modifier = modifier,
    shape = RoundedCornerShape(16.dp),
    color = containerColor,
    border =
      if (isDark) {
        null
      } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
      },
    shadowElevation = 0.dp,
  ) {
    content()
  }
}
