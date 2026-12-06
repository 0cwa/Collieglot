// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.ui

import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

internal fun ComponentActivity.setCollieglotContent(view: ScrollView) {
  enableEdgeToEdge()
  ViewCompat.setOnApplyWindowInsetsListener(view) { root, windowInsets ->
    val insets =
      windowInsets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
      )
    root.updatePadding(left = insets.left, top = insets.top, right = insets.right, bottom = insets.bottom)
    windowInsets
  }
  setContentView(view)
}
