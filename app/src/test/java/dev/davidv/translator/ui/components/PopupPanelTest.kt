// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.ui.components

import androidx.compose.ui.unit.dp
import dev.davidv.translator.ui.theme.LayoutDensity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupPanelTest {
  @Test
  fun selectionOpensOnTheResultAndLetsTheReaderSwitchBack() {
    var original = false

    fun panel() = PopupPanel("Train", false, original, { original = !original }, null)

    assertFalse(panel().showInput)
    assertNull(panel().onReplace)
    panel().onSwitch!!()
    assertTrue(panel().showInput)
    panel().onSwitch!!()
    assertFalse(panel().showInput)
  }

  @Test
  fun pendingSelectionAndMissingTranslationAreDifferent() {
    val pending = PopupPanel(null, translating = true, inputRequested = false, toggle = {}, reply = {})
    assertTrue(pending.loading)
    assertFalse(pending.showInput)
    assertNull(pending.onReplace)
    for (result in listOf(null, "", "  ")) {
      val empty = PopupPanel(result, translating = false, inputRequested = false, toggle = {}, reply = {})
      assertTrue(empty.showInput)
      assertFalse(empty.loading)
      assertNull(empty.onSwitch)
      assertNull(empty.onReplace)
    }
  }

  @Test
  fun arrivingTranslationKeepsTheEditorAndOnlyOffersReplacementOnTheResult() {
    var reply: String? = null
    val text = "One\ntwo\nthree"
    val editing = PopupPanel(text, translating = false, inputRequested = true, toggle = {}) { reply = it }
    assertTrue(editing.showInput)
    assertNull(editing.onReplace)
    val reading = PopupPanel(text, translating = false, inputRequested = false, toggle = {}) { reply = it }
    reading.onReplace!!()
    assertEquals(text, reply)
  }

  @Test
  fun splitRequiresSpaceForTextBelowBothToolbarsAndTheDivider() {
    assertFalse(popupFitsBothCards(132.dp, LayoutDensity.Regular, 1f))
    assertTrue(popupFitsBothCards(273.dp, LayoutDensity.Regular, 1f))
    assertFalse(popupFitsBothCards(273.dp, LayoutDensity.Regular, 1.5f))
    assertTrue(popupFitsBothCards(160.dp, LayoutDensity.Compact, 1f))
  }
}
