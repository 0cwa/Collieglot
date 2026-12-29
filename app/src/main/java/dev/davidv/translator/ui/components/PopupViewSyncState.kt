// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.ui.components

/**
 * Binds a sync state object to a specific native view instance so recreating
 * the view always starts with a fresh state instead of reusing stale caches.
 */
internal class ViewScopedSyncState<V : Any, S : Any> {
  private var boundView: V? = null
  private var state: S? = null

  fun reset(
    view: V,
    newState: S,
  ): S {
    boundView = view
    state = newState
    return newState
  }

  fun forView(
    view: V,
    create: () -> S,
  ): S {
    val current = state
    if (boundView === view && current != null) return current
    return reset(view, create())
  }
}

/**
 * Tracks the last text observed on a native [android.widget.EditText] and guards
 * external Compose updates against redundant `toString()` / `setText()` calls
 * and TextWatcher echo loops.
 */
internal class NativeTextSyncState(
  initialText: String,
) {
  var lastNativeText: String = initialText
    private set

  var isApplyingExternalValue: Boolean = false
    private set

  private var propertiesInitialized: Boolean = false
  private var lastFontSize: Float = Float.NaN
  private var lastTextColor: Int = 0
  private var lastHintColor: Int = 0
  private var lastHint: String? = null
  private var lastActionModeCallback: Any? = null

  fun onNativeTextChanged(
    readNativeText: () -> String,
    onValueChange: (String) -> Unit,
  ): Boolean {
    if (isApplyingExternalValue) return false
    val newText = readNativeText()
    if (newText == lastNativeText) return false
    lastNativeText = newText
    onValueChange(newText)
    return true
  }

  fun syncExternalText(
    value: String,
    applyText: (String) -> Unit,
  ): Boolean {
    if (value == lastNativeText) return false
    isApplyingExternalValue = true
    try {
      applyText(value)
      lastNativeText = value
    } finally {
      isApplyingExternalValue = false
    }
    return true
  }

  fun syncProperties(
    fontSize: Float,
    textColor: Int,
    hintColor: Int,
    hint: String?,
    actionModeCallback: Any,
    setFontSize: (Float) -> Unit,
    setTextColor: (Int) -> Unit,
    setHintColor: (Int) -> Unit,
    setHint: (String?) -> Unit,
    setActionModeCallback: () -> Unit,
  ) {
    val firstSync = !propertiesInitialized

    if (firstSync || lastFontSize != fontSize) {
      setFontSize(fontSize)
      lastFontSize = fontSize
    }
    if (firstSync || lastTextColor != textColor) {
      setTextColor(textColor)
      lastTextColor = textColor
    }
    if (firstSync || lastHintColor != hintColor) {
      setHintColor(hintColor)
      lastHintColor = hintColor
    }
    if (firstSync || lastHint != hint) {
      setHint(hint)
      lastHint = hint
    }
    if (firstSync || lastActionModeCallback !== actionModeCallback) {
      setActionModeCallback()
      lastActionModeCallback = actionModeCallback
    }

    propertiesInitialized = true
  }
}

/**
 * Tracks the last applied state on a native result [DottedUnderlineTextView] so
 * Compose updates skip unchanged text and decoration writes while keeping
 * callback references fresh and preserving tap-mode / selection-callback order.
 */
internal class ResultViewSyncState {
  private var initialized: Boolean = false
  private var lastText: String? = null
  private var lastFontSize: Float = Float.NaN
  private var lastTextColor: Int = 0
  private var lastWordTapMode: Boolean = false
  private var lastActionModeCallback: Any? = null
  private var lastUnderlineRanges: List<IntRange>? = null
  private var lastWordHighlightColor: Int = 0
  private var lastHighlightRange: IntRange? = null

  fun sync(
    text: String,
    fontSize: Float,
    textColor: Int,
    wordTapMode: Boolean,
    actionModeCallback: Any,
    underlineRanges: List<IntRange>,
    wordHighlightColor: Int,
    highlightRange: IntRange?,
    setText: (String) -> Unit,
    setFontSize: (Float) -> Unit,
    setTextColor: (Int) -> Unit,
    refreshCallbacks: () -> Unit,
    setWordTapMode: (Boolean) -> Unit,
    setActionModeCallback: () -> Unit,
    setUnderlineRanges: (List<IntRange>) -> Unit,
    setWordHighlightColor: (Int) -> Unit,
    setHighlightRange: (IntRange?) -> Unit,
  ) {
    val firstSync = !initialized

    if (firstSync || lastText != text) {
      setText(text)
      lastText = text
    }
    if (firstSync || lastFontSize != fontSize) {
      setFontSize(fontSize)
      lastFontSize = fontSize
    }
    if (firstSync || lastTextColor != textColor) {
      setTextColor(textColor)
      lastTextColor = textColor
    }

    refreshCallbacks()

    val wordTapModeChanged = firstSync || lastWordTapMode != wordTapMode
    if (wordTapModeChanged) {
      setWordTapMode(wordTapMode)
      lastWordTapMode = wordTapMode
      // Toggling wordTapMode resets selection mode on the view, so the
      // selection action mode callback must be re-applied afterward.
      lastActionModeCallback = null
    }
    if (firstSync || lastActionModeCallback !== actionModeCallback) {
      setActionModeCallback()
      lastActionModeCallback = actionModeCallback
    }
    if (firstSync || lastUnderlineRanges != underlineRanges) {
      setUnderlineRanges(underlineRanges)
      lastUnderlineRanges = underlineRanges
    }
    if (firstSync || lastWordHighlightColor != wordHighlightColor) {
      setWordHighlightColor(wordHighlightColor)
      lastWordHighlightColor = wordHighlightColor
    }
    if (firstSync || lastHighlightRange != highlightRange) {
      setHighlightRange(highlightRange)
      lastHighlightRange = highlightRange
    }

    initialized = true
  }
}
