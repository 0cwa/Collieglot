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

package dev.davidv.translator

import android.content.SharedPreferences
import dev.davidv.translator.ui.theme.UserPalettes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsManagerThemeTest {
  @Test
  fun defaultsUseColliePaletteAndStandardDarkMode() {
    val prefs = InMemorySharedPreferences()
    val manager = SettingsManager(prefs)

    assertEquals(UserPalettes.COLLIE_ID, manager.settings.value.themePalette)
    assertFalse(manager.settings.value.useDynamicColor)
    assertFalse(manager.settings.value.pureBlackDark)
  }

  @Test
  fun legacyUseDynamicColorMigratesToSystemPalette() {
    val prefs = InMemorySharedPreferences(mutableMapOf("use_dynamic_color" to true))
    val manager = SettingsManager(prefs)

    assertEquals(UserPalettes.SYSTEM_ID, manager.settings.value.themePalette)
    assertTrue(manager.settings.value.useDynamicColor)
  }

  @Test
  fun explicitPaletteAndPureBlackRoundTripCleanly() {
    val prefs = InMemorySharedPreferences()
    val manager = SettingsManager(prefs)

    manager.update {
      it.copy(
        themePalette = UserPalettes.PLUM_EXPRESSIVE.id,
        pureBlackDark = true,
      )
    }

    assertEquals(UserPalettes.PLUM_EXPRESSIVE.id, prefs.getString("theme_palette", null))
    assertFalse(prefs.getBoolean("use_dynamic_color", true))
    assertTrue(prefs.getBoolean("pure_black_dark", false))

    val reloaded = SettingsManager(prefs)
    assertEquals(UserPalettes.PLUM_EXPRESSIVE.id, reloaded.settings.value.themePalette)
    assertFalse(reloaded.settings.value.useDynamicColor)
    assertTrue(reloaded.settings.value.pureBlackDark)
  }

  @Test
  fun switchingBetweenSystemAndBuiltInKeepsLegacyFlagInSync() {
    val prefs = InMemorySharedPreferences()
    val manager = SettingsManager(prefs)

    manager.update { it.copy(themePalette = UserPalettes.SYSTEM_ID) }
    assertEquals(UserPalettes.SYSTEM_ID, manager.settings.value.themePalette)
    assertTrue(manager.settings.value.useDynamicColor)
    assertEquals(UserPalettes.SYSTEM_ID, prefs.getString("theme_palette", null))
    assertTrue(prefs.getBoolean("use_dynamic_color", false))

    manager.update { it.copy(themePalette = UserPalettes.TEAL_VIBRANT.id) }
    assertEquals(UserPalettes.TEAL_VIBRANT.id, manager.settings.value.themePalette)
    assertFalse(manager.settings.value.useDynamicColor)
    assertEquals(UserPalettes.TEAL_VIBRANT.id, prefs.getString("theme_palette", null))
    assertFalse(prefs.getBoolean("use_dynamic_color", true))

    val reloaded = SettingsManager(prefs)
    assertEquals(UserPalettes.TEAL_VIBRANT.id, reloaded.settings.value.themePalette)
    assertFalse(reloaded.settings.value.useDynamicColor)
  }

  @Test
  fun unknownStoredPaletteFallsBackToCollie() {
    val prefs =
      InMemorySharedPreferences(
        mutableMapOf(
          "theme_palette" to "removed_palette",
          "use_dynamic_color" to true,
        ),
      )
    val manager = SettingsManager(prefs)

    assertEquals(UserPalettes.COLLIE_ID, manager.settings.value.themePalette)
    assertFalse(manager.settings.value.useDynamicColor)
  }
}

private class InMemorySharedPreferences(
  private val values: MutableMap<String, Any?> = mutableMapOf(),
) : SharedPreferences {
  override fun getAll(): MutableMap<String, *> = values.toMutableMap()

  override fun getString(
    key: String?,
    defValue: String?,
  ): String? = values[key] as? String ?: defValue

  @Suppress("UNCHECKED_CAST")
  override fun getStringSet(
    key: String?,
    defValues: MutableSet<String>?,
  ): MutableSet<String>? = values[key] as? MutableSet<String> ?: defValues

  override fun getInt(
    key: String?,
    defValue: Int,
  ): Int = values[key] as? Int ?: defValue

  override fun getLong(
    key: String?,
    defValue: Long,
  ): Long = values[key] as? Long ?: defValue

  override fun getFloat(
    key: String?,
    defValue: Float,
  ): Float = values[key] as? Float ?: defValue

  override fun getBoolean(
    key: String?,
    defValue: Boolean,
  ): Boolean = values[key] as? Boolean ?: defValue

  override fun contains(key: String?): Boolean = values.containsKey(key)

  override fun edit(): SharedPreferences.Editor = InMemoryEditor(values)

  override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

  override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

  private class InMemoryEditor(
    private val target: MutableMap<String, Any?>,
  ) : SharedPreferences.Editor {
    private val pending = mutableMapOf<String, Any?>()
    private val removals = mutableSetOf<String>()
    private var clearRequested = false

    override fun putString(
      key: String?,
      value: String?,
    ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

    override fun putStringSet(
      key: String?,
      values: MutableSet<String>?,
    ): SharedPreferences.Editor = apply { if (key != null) pending[key] = values }

    override fun putInt(
      key: String?,
      value: Int,
    ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

    override fun putLong(
      key: String?,
      value: Long,
    ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

    override fun putFloat(
      key: String?,
      value: Float,
    ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

    override fun putBoolean(
      key: String?,
      value: Boolean,
    ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

    override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) removals.add(key) }

    override fun clear(): SharedPreferences.Editor = apply { clearRequested = true }

    override fun commit(): Boolean {
      apply()
      return true
    }

    override fun apply() {
      if (clearRequested) target.clear()
      removals.forEach { target.remove(it) }
      target.putAll(pending)
    }
  }
}
