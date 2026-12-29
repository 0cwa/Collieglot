// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupUpdateSyncTest {
  @Test
  fun rapidEditRoundTripBeforeRecomposeEmitsBothAndSkipsMatchingSync() {
    val emitted = mutableListOf<String>()
    val view = FakeEditText("A")
    val sync = NativeTextSyncState("A")
    view.onAfterTextChanged = { editable ->
      sync.onNativeTextChanged(
        readNativeText = { editable.toString() },
        onValueChange = { emitted.add(it) },
      )
    }

    // Baseline bug contrast: comparing against stale Compose currentText ("A")
    // suppresses the second edit ("A") when A -> AB -> A occurs before recompose.
    val baselineEmitted = mutableListOf<String>()
    val staleComposeText = "A"
    for (edit in listOf("AB", "A")) {
      if (edit != staleComposeText) {
        baselineEmitted.add(edit)
      }
    }
    assertEquals(listOf("AB"), baselineEmitted)

    // Fixed behavior: rapid A -> AB -> A emits both "AB" and "A".
    view.simulateNativeEdit("AB")
    view.simulateNativeEdit("A")
    assertEquals(listOf("AB", "A"), emitted)
    assertEquals("A", sync.lastNativeText)
    assertEquals(2, view.editable.toStringCalls)

    // Subsequent composition with "A" skips setText and does not read editable.toString().
    val setTextBefore = view.editable.setTextCalls
    val toStringBefore = view.editable.toStringCalls
    assertFalse(sync.syncExternalText("A") { view.setText(it) })
    assertEquals(setTextBefore, view.editable.setTextCalls)
    assertEquals(toStringBefore, view.editable.toStringCalls)

    // Programmatic external update applies once and suppresses TextWatcher echo + toString().
    assertTrue(
      sync.syncExternalText("") { applied ->
        assertTrue(sync.isApplyingExternalValue)
        view.setText(applied)
      },
    )
    assertFalse(sync.isApplyingExternalValue)
    assertEquals(setTextBefore + 1, view.editable.setTextCalls)
    assertEquals(toStringBefore, view.editable.toStringCalls)
    assertEquals("", view.currentText())
    assertEquals("", sync.lastNativeText)
    assertEquals(listOf("AB", "A"), emitted)
  }

  @Test
  fun externalClearAfterNativeEmptyIntermediateAppliesCleanly() {
    val emitted = mutableListOf<String>()
    val view = FakeEditText("A")
    val sync = NativeTextSyncState("A")
    view.onAfterTextChanged = { editable ->
      sync.onNativeTextChanged(
        readNativeText = { editable.toString() },
        onValueChange = { emitted.add(it) },
      )
    }

    // Native edits: A -> "" -> B.
    view.simulateNativeEdit("")
    view.simulateNativeEdit("B")
    assertEquals(listOf("", "B"), emitted)
    assertEquals("B", sync.lastNativeText)

    // External Clear "" must apply cleanly instead of being dropped as a stale echo.
    val setTextBefore = view.editable.setTextCalls
    val toStringBefore = view.editable.toStringCalls
    assertTrue(sync.syncExternalText("") { view.setText(it) })
    assertEquals(setTextBefore + 1, view.editable.setTextCalls)
    assertEquals(toStringBefore, view.editable.toStringCalls)
    assertEquals("", view.currentText())
    assertEquals("", sync.lastNativeText)
    assertEquals(listOf("", "B"), emitted)
  }

  @Test
  fun externalRejectionRevertsNativeEditCleanly() {
    val emitted = mutableListOf<String>()
    val view = FakeEditText("AB")
    val sync = NativeTextSyncState("AB")
    view.onAfterTextChanged = { editable ->
      sync.onNativeTextChanged(
        readNativeText = { editable.toString() },
        onValueChange = { emitted.add(it) },
      )
    }

    // Native edits AB -> ABC, then Compose rejects "ABC" back to authoritative "AB".
    view.simulateNativeEdit("ABC")
    assertEquals(listOf("ABC"), emitted)
    assertEquals("ABC", sync.lastNativeText)

    val setTextBefore = view.editable.setTextCalls
    val toStringBefore = view.editable.toStringCalls
    assertTrue(sync.syncExternalText("AB") { view.setText(it) })
    assertEquals(setTextBefore + 1, view.editable.setTextCalls)
    assertEquals(toStringBefore, view.editable.toStringCalls)
    assertEquals("AB", view.currentText())
    assertEquals("AB", sync.lastNativeText)
    assertEquals(listOf("ABC"), emitted)
  }

  @Test
  fun throwingWriteDoesNotCommitCacheAndRetriesCleanly() {
    val sync = NativeTextSyncState("initial")
    var applyAttempts = 0
    var viewText = "initial"

    var threw = false
    try {
      sync.syncExternalText("updated") {
        assertTrue(sync.isApplyingExternalValue)
        applyAttempts++
        error("simulated applyText failure")
      }
    } catch (_: IllegalStateException) {
      threw = true
    }
    assertTrue(threw)
    assertFalse(sync.isApplyingExternalValue)
    assertEquals(1, applyAttempts)
    assertEquals("initial", sync.lastNativeText)

    // Subsequent retry with the same value must execute applyText and succeed.
    assertTrue(
      sync.syncExternalText("updated") { applied ->
        applyAttempts++
        viewText = applied
      },
    )
    assertFalse(sync.isApplyingExternalValue)
    assertEquals(2, applyAttempts)
    assertEquals("updated", viewText)
    assertEquals("updated", sync.lastNativeText)

    // Property setter failure in syncProperties also retries on the next sync.
    val callback = Any()
    var failColorOnce = true
    var colorWrites = 0
    var hintWrites = 0
    var propThrew = false
    try {
      sync.syncProperties(
        fontSize = 16f,
        textColor = 0xFF111111.toInt(),
        hintColor = 0xFF666666.toInt(),
        hint = "Hint",
        actionModeCallback = callback,
        setFontSize = {},
        setTextColor = {
          colorWrites++
          if (failColorOnce) {
            failColorOnce = false
            error("simulated color failure")
          }
        },
        setHintColor = {},
        setHint = { hintWrites++ },
        setActionModeCallback = {},
      )
    } catch (_: IllegalStateException) {
      propThrew = true
    }
    assertTrue(propThrew)
    assertEquals(1, colorWrites)
    assertEquals(0, hintWrites)

    sync.syncProperties(
      fontSize = 16f,
      textColor = 0xFF111111.toInt(),
      hintColor = 0xFF666666.toInt(),
      hint = "Hint",
      actionModeCallback = callback,
      setFontSize = {},
      setTextColor = { colorWrites++ },
      setHintColor = {},
      setHint = { hintWrites++ },
      setActionModeCallback = {},
    )
    assertEquals(2, colorWrites)
    assertEquals(1, hintWrites)

    // ResultViewSyncState setter failure (including actionModeCallback after wordTapMode toggle) retries cleanly.
    val resultSync = ResultViewSyncState()
    val resultView = FakeResultView()
    var failActionModeOnce = true
    var resultThrew = false
    try {
      resultSync.sync(
        text = "hello",
        fontSize = 16f,
        textColor = 0xFF111111.toInt(),
        wordTapMode = true,
        actionModeCallback = callback,
        underlineRanges = listOf(0..4),
        wordHighlightColor = 0x593366FF,
        highlightRange = 0..4,
        setText = { resultView.text = it },
        setFontSize = { resultView.fontSize = it },
        setTextColor = { resultView.textColor = it },
        refreshCallbacks = {},
        setWordTapMode = { resultView.wordTapMode = it },
        setActionModeCallback = {
          if (failActionModeOnce) {
            failActionModeOnce = false
            error("simulated callback failure")
          }
          resultView.setActionModeCallback(callback)
        },
        setUnderlineRanges = { resultView.underlineRanges = it },
        setWordHighlightColor = { resultView.wordHighlightColor = it },
        setHighlightRange = { resultView.highlightRange = it },
      )
    } catch (_: IllegalStateException) {
      resultThrew = true
    }
    assertTrue(resultThrew)
    assertEquals(null, resultView.actionModeCallback)

    resultSync.sync(
      text = "hello",
      fontSize = 16f,
      textColor = 0xFF111111.toInt(),
      wordTapMode = true,
      actionModeCallback = callback,
      underlineRanges = listOf(0..4),
      wordHighlightColor = 0x593366FF,
      highlightRange = 0..4,
      setText = { resultView.text = it },
      setFontSize = { resultView.fontSize = it },
      setTextColor = { resultView.textColor = it },
      refreshCallbacks = {},
      setWordTapMode = { resultView.wordTapMode = it },
      setActionModeCallback = { resultView.setActionModeCallback(callback) },
      setUnderlineRanges = { resultView.underlineRanges = it },
      setWordHighlightColor = { resultView.wordHighlightColor = it },
      setHighlightRange = { resultView.highlightRange = it },
    )
    assertSame(callback, resultView.actionModeCallback)
    assertEquals(listOf(0..4), resultView.underlineRanges)
    assertEquals(0..4, resultView.highlightRange)
  }

  @Test
  fun viewScopedSyncStateCreatesFreshStateWhenViewIsRecreated() {
    val holder = ViewScopedSyncState<Any, ResultViewSyncState>()
    val firstView = Any()
    val secondView = Any()

    val firstState = holder.forView(firstView) { ResultViewSyncState() }
    assertSame(firstState, holder.forView(firstView) { ResultViewSyncState() })

    val secondState = holder.forView(secondView) { ResultViewSyncState() }
    assertNotSame(firstState, secondState)
    assertSame(secondState, holder.forView(secondView) { ResultViewSyncState() })
  }

  @Test
  fun unchangedEditorUpdatesSkipBufferCopiesAndRedundantPropertyWrites() {
    val updates = 1_000
    val sizes = listOf(1_024, 16 * 1_024, 64 * 1_024)

    for (size in sizes) {
      val payload = buildSyntheticText(size)
      val baselineEditable = CountingEditable(payload)
      var baselinePropertyWrites = 0

      repeat(updates) {
        if (baselineEditable.toString() != payload) {
          baselineEditable.setText(payload)
        }
        baselinePropertyWrites += 5
      }
      assertEquals(updates, baselineEditable.toStringCalls)
      assertEquals(0, baselineEditable.setTextCalls)
      assertEquals(updates * 5, baselinePropertyWrites)

      val optimizedView = FakeEditText(payload)
      val sync = NativeTextSyncState(payload)
      optimizedView.onAfterTextChanged = { editable ->
        sync.onNativeTextChanged({ editable.toString() }, {})
      }
      val actionModeCallback = Any()
      var fontSizeWrites = 0
      var textColorWrites = 0
      var hintColorWrites = 0
      var hintWrites = 0
      var actionModeWrites = 0

      repeat(updates) {
        sync.syncExternalText(payload) { optimizedView.setText(it) }
        sync.syncProperties(
          fontSize = 16f,
          textColor = 0xFF111111.toInt(),
          hintColor = 0xFF666666.toInt(),
          hint = "Enter text",
          actionModeCallback = actionModeCallback,
          setFontSize = { fontSizeWrites++ },
          setTextColor = { textColorWrites++ },
          setHintColor = { hintColorWrites++ },
          setHint = { hintWrites++ },
          setActionModeCallback = { actionModeWrites++ },
        )
      }

      assertEquals(0, optimizedView.editable.toStringCalls)
      assertEquals(0, optimizedView.editable.setTextCalls)
      assertEquals(1, fontSizeWrites)
      assertEquals(1, textColorWrites)
      assertEquals(1, hintColorWrites)
      assertEquals(1, hintWrites)
      assertEquals(1, actionModeWrites)

      // Genuine changes still apply cleanly while unchanged properties stay skipped.
      sync.syncProperties(
        fontSize = 16f,
        textColor = 0xFF222222.toInt(),
        hintColor = 0xFF666666.toInt(),
        hint = "Listening...",
        actionModeCallback = actionModeCallback,
        setFontSize = { fontSizeWrites++ },
        setTextColor = { textColorWrites++ },
        setHintColor = { hintColorWrites++ },
        setHint = { hintWrites++ },
        setActionModeCallback = { actionModeWrites++ },
      )
      assertEquals(1, fontSizeWrites)
      assertEquals(2, textColorWrites)
      assertEquals(1, hintColorWrites)
      assertEquals(2, hintWrites)
      assertEquals(1, actionModeWrites)
    }
  }

  @Test
  fun resultViewSyncSkipsUnchangedTextAndDecorationsWhilePreservingOrder() {
    val updates = 1_000
    val payload = buildSyntheticText(64 * 1_024)
    val underlines = listOf(0..4, 6..12, 14..22)
    val highlightColor = 0x593366FF
    val callback1 = Any()

    // Baseline: every update unconditionally reassigns text and triggers 3 decoration invalidations.
    val baselineView = FakeResultView()
    repeat(updates) { index ->
      val highlight = if (index % 2 == 0) 0..4 else 6..12
      baselineView.text = payload
      baselineView.underlineRanges = underlines
      baselineView.wordHighlightColor = highlightColor
      baselineView.highlightRange = highlight
    }
    assertEquals(updates, baselineView.textAssignments)
    assertEquals(updates * 3, baselineView.invalidations)

    // Optimized: unguarded FakeResultView proves ResultViewSyncState itself suppresses redundant writes.
    val optimizedView = FakeResultView()
    val sync = ResultViewSyncState()
    var callbackRefreshes = 0

    repeat(updates) { index ->
      val highlight = if (index % 2 == 0) 0..4 else 6..12
      sync.sync(
        text = payload,
        fontSize = 16f,
        textColor = 0xFF111111.toInt(),
        wordTapMode = true,
        actionModeCallback = callback1,
        underlineRanges = underlines,
        wordHighlightColor = highlightColor,
        highlightRange = highlight,
        setText = { optimizedView.text = it },
        setFontSize = { optimizedView.fontSize = it },
        setTextColor = { optimizedView.textColor = it },
        refreshCallbacks = { callbackRefreshes++ },
        setWordTapMode = { optimizedView.wordTapMode = it },
        setActionModeCallback = { optimizedView.setActionModeCallback(callback1) },
        setUnderlineRanges = { optimizedView.underlineRanges = it },
        setWordHighlightColor = { optimizedView.wordHighlightColor = it },
        setHighlightRange = { optimizedView.highlightRange = it },
      )
    }

    assertEquals(1, optimizedView.textAssignments)
    assertEquals(1, optimizedView.underlineAssignments)
    assertEquals(1, optimizedView.highlightColorAssignments)
    assertEquals(1, optimizedView.wordTapModeAssignments)
    assertEquals(updates, optimizedView.highlightRangeAssignments)
    // Initial sync sets underlineRanges, wordHighlightColor, wordTapMode, and highlightRange (4),
    // then 999 highlight-only changes set highlightRange once each = 1,003 total.
    assertEquals(1 + 1 + 1 + updates, optimizedView.invalidations)
    assertEquals(updates, callbackRefreshes)

    // Unchanged recompositions produce 0 additional text writes or invalidations.
    val invalidationsBeforeUnchanged = optimizedView.invalidations
    repeat(updates) {
      sync.sync(
        text = payload,
        fontSize = 16f,
        textColor = 0xFF111111.toInt(),
        wordTapMode = true,
        actionModeCallback = callback1,
        underlineRanges = underlines,
        wordHighlightColor = highlightColor,
        highlightRange = 6..12,
        setText = { optimizedView.text = it },
        setFontSize = { optimizedView.fontSize = it },
        setTextColor = { optimizedView.textColor = it },
        refreshCallbacks = { callbackRefreshes++ },
        setWordTapMode = { optimizedView.wordTapMode = it },
        setActionModeCallback = { optimizedView.setActionModeCallback(callback1) },
        setUnderlineRanges = { optimizedView.underlineRanges = it },
        setWordHighlightColor = { optimizedView.wordHighlightColor = it },
        setHighlightRange = { optimizedView.highlightRange = it },
      )
    }
    assertEquals(1, optimizedView.textAssignments)
    assertEquals(invalidationsBeforeUnchanged, optimizedView.invalidations)
    assertEquals(updates * 2, callbackRefreshes)

    // Leaving wordTapMode must run setWordTapMode(false) strictly before re-applying actionModeCallback.
    optimizedView.events.clear()
    sync.sync(
      text = payload,
      fontSize = 16f,
      textColor = 0xFF111111.toInt(),
      wordTapMode = false,
      actionModeCallback = callback1,
      underlineRanges = underlines,
      wordHighlightColor = highlightColor,
      highlightRange = 6..12,
      setText = { optimizedView.text = it },
      setFontSize = { optimizedView.fontSize = it },
      setTextColor = { optimizedView.textColor = it },
      refreshCallbacks = { callbackRefreshes++ },
      setWordTapMode = { optimizedView.wordTapMode = it },
      setActionModeCallback = { optimizedView.setActionModeCallback(callback1) },
      setUnderlineRanges = { optimizedView.underlineRanges = it },
      setWordHighlightColor = { optimizedView.wordHighlightColor = it },
      setHighlightRange = { optimizedView.highlightRange = it },
    )
    assertEquals(listOf("wordTapMode=false", "actionModeCallback"), optimizedView.events)

    // Replacing actionModeCallback applies it without re-toggling wordTapMode.
    val callback2 = Any()
    optimizedView.events.clear()
    sync.sync(
      text = payload,
      fontSize = 16f,
      textColor = 0xFF111111.toInt(),
      wordTapMode = false,
      actionModeCallback = callback2,
      underlineRanges = underlines,
      wordHighlightColor = highlightColor,
      highlightRange = 6..12,
      setText = { optimizedView.text = it },
      setFontSize = { optimizedView.fontSize = it },
      setTextColor = { optimizedView.textColor = it },
      refreshCallbacks = { callbackRefreshes++ },
      setWordTapMode = { optimizedView.wordTapMode = it },
      setActionModeCallback = { optimizedView.setActionModeCallback(callback2) },
      setUnderlineRanges = { optimizedView.underlineRanges = it },
      setWordHighlightColor = { optimizedView.wordHighlightColor = it },
      setHighlightRange = { optimizedView.highlightRange = it },
    )
    assertEquals(listOf("actionModeCallback"), optimizedView.events)
  }

  @Test
  fun syntheticBenchmarkRecordsBeforeAndAfterOperationCountsAndTimings() {
    val updates = 1_000
    val warmup = 200
    val sizes = listOf(1_024, 16 * 1_024, 64 * 1_024)
    val underlines = listOf(0..4, 6..12, 14..22)
    val highlightColor = 0x593366FF
    val callback = Any()

    val report = StringBuilder()
    report.appendLine("POPUP_SYNC_BENCHMARK_BEGIN")

    for (size in sizes) {
      val payload = buildSyntheticText(size)
      val label = "${size / 1_024}KiB"

      // Warmup
      runEditorBaseline(payload, warmup)
      runEditorOptimized(payload, warmup, callback)
      runResultHighlightBaseline(payload, underlines, highlightColor, warmup)
      runResultHighlightOptimized(payload, underlines, highlightColor, callback, warmup)
      runResultUnchangedBaseline(payload, underlines, highlightColor, warmup)
      runResultUnchangedOptimized(payload, underlines, highlightColor, callback, warmup)

      val editorBase = runEditorBaseline(payload, updates)
      val editorOpt = runEditorOptimized(payload, updates, callback)
      assertEquals(updates, editorBase.primaryOps)
      assertEquals(0, editorBase.secondaryOps)
      assertEquals(0, editorOpt.primaryOps)
      assertEquals(0, editorOpt.secondaryOps)

      val resultHlBase = runResultHighlightBaseline(payload, underlines, highlightColor, updates)
      val resultHlOpt = runResultHighlightOptimized(payload, underlines, highlightColor, callback, updates)
      assertEquals(updates, resultHlBase.primaryOps)
      assertEquals(updates * 3, resultHlBase.secondaryOps)
      assertEquals(1, resultHlOpt.primaryOps)
      assertEquals(updates + 3, resultHlOpt.secondaryOps)

      val resultSameBase = runResultUnchangedBaseline(payload, underlines, highlightColor, updates)
      val resultSameOpt = runResultUnchangedOptimized(payload, underlines, highlightColor, callback, updates)
      assertEquals(updates, resultSameBase.primaryOps)
      assertEquals(updates * 3, resultSameBase.secondaryOps)
      assertEquals(1, resultSameOpt.primaryOps)
      assertEquals(4, resultSameOpt.secondaryOps)

      report.appendLine(
        "EDITOR_UNCHANGED size=$label updates=$updates " +
          "baseline_toString=${editorBase.primaryOps} baseline_us=${editorBase.elapsedNanos / 1_000} " +
          "optimized_toString=${editorOpt.primaryOps} optimized_us=${editorOpt.elapsedNanos / 1_000}",
      )
      report.appendLine(
        "RESULT_HIGHLIGHT size=$label updates=$updates " +
          "baseline_setText=${resultHlBase.primaryOps} baseline_invalidations=${resultHlBase.secondaryOps} baseline_us=${resultHlBase.elapsedNanos / 1_000} " +
          "optimized_setText=${resultHlOpt.primaryOps} optimized_invalidations=${resultHlOpt.secondaryOps} optimized_us=${resultHlOpt.elapsedNanos / 1_000}",
      )
      report.appendLine(
        "RESULT_UNCHANGED size=$label updates=$updates " +
          "baseline_setText=${resultSameBase.primaryOps} baseline_invalidations=${resultSameBase.secondaryOps} baseline_us=${resultSameBase.elapsedNanos / 1_000} " +
          "optimized_setText=${resultSameOpt.primaryOps} optimized_invalidations=${resultSameOpt.secondaryOps} optimized_us=${resultSameOpt.elapsedNanos / 1_000}",
      )
    }

    report.appendLine("POPUP_SYNC_BENCHMARK_END")
    println(report.toString())
  }

  private data class BenchSample(
    val primaryOps: Int,
    val secondaryOps: Int,
    val elapsedNanos: Long,
    val blackhole: Int,
  )

  private fun runEditorBaseline(
    payload: String,
    iterations: Int,
  ): BenchSample {
    val editable = CountingEditable(payload)
    var sink = 0
    val start = System.nanoTime()
    repeat(iterations) {
      val snapshot = editable.toString()
      sink += snapshot.length
      if (snapshot != payload) {
        editable.setText(payload)
      }
    }
    return BenchSample(editable.toStringCalls, editable.setTextCalls, System.nanoTime() - start, sink)
  }

  private fun runEditorOptimized(
    payload: String,
    iterations: Int,
    callback: Any,
  ): BenchSample {
    val view = FakeEditText(payload)
    val sync = NativeTextSyncState(payload)
    view.onAfterTextChanged = { editable ->
      sync.onNativeTextChanged({ editable.toString() }, {})
    }
    var sink = 0
    val start = System.nanoTime()
    repeat(iterations) {
      sync.syncExternalText(payload) { view.setText(it) }
      sync.syncProperties(
        fontSize = 16f,
        textColor = 0xFF111111.toInt(),
        hintColor = 0xFF666666.toInt(),
        hint = "Enter text",
        actionModeCallback = callback,
        setFontSize = { sink += it.toInt() },
        setTextColor = { sink += it },
        setHintColor = { sink += it },
        setHint = { sink += it?.length ?: 0 },
        setActionModeCallback = { sink++ },
      )
    }
    return BenchSample(view.editable.toStringCalls, view.editable.setTextCalls, System.nanoTime() - start, sink)
  }

  private fun runResultHighlightBaseline(
    payload: String,
    underlines: List<IntRange>,
    highlightColor: Int,
    iterations: Int,
  ): BenchSample {
    val view = FakeResultView(simulateTextCopy = true)
    val start = System.nanoTime()
    repeat(iterations) { index ->
      view.text = payload
      view.underlineRanges = underlines
      view.wordHighlightColor = highlightColor
      view.highlightRange = if (index % 2 == 0) 0..4 else 6..12
    }
    return BenchSample(view.textAssignments, view.invalidations, System.nanoTime() - start, view.textCopySink)
  }

  private fun runResultHighlightOptimized(
    payload: String,
    underlines: List<IntRange>,
    highlightColor: Int,
    callback: Any,
    iterations: Int,
  ): BenchSample {
    val view = FakeResultView(simulateTextCopy = true)
    val sync = ResultViewSyncState()
    var callbacks = 0
    val start = System.nanoTime()
    repeat(iterations) { index ->
      sync.sync(
        text = payload,
        fontSize = 16f,
        textColor = 0xFF111111.toInt(),
        wordTapMode = true,
        actionModeCallback = callback,
        underlineRanges = underlines,
        wordHighlightColor = highlightColor,
        highlightRange = if (index % 2 == 0) 0..4 else 6..12,
        setText = { view.text = it },
        setFontSize = { view.fontSize = it },
        setTextColor = { view.textColor = it },
        refreshCallbacks = { callbacks++ },
        setWordTapMode = { view.wordTapMode = it },
        setActionModeCallback = { view.setActionModeCallback(callback) },
        setUnderlineRanges = { view.underlineRanges = it },
        setWordHighlightColor = { view.wordHighlightColor = it },
        setHighlightRange = { view.highlightRange = it },
      )
    }
    return BenchSample(view.textAssignments, view.invalidations, System.nanoTime() - start, view.textCopySink + callbacks)
  }

  private fun runResultUnchangedBaseline(
    payload: String,
    underlines: List<IntRange>,
    highlightColor: Int,
    iterations: Int,
  ): BenchSample {
    val view = FakeResultView(simulateTextCopy = true)
    val start = System.nanoTime()
    repeat(iterations) {
      view.text = payload
      view.underlineRanges = underlines
      view.wordHighlightColor = highlightColor
      view.highlightRange = 0..4
    }
    return BenchSample(view.textAssignments, view.invalidations, System.nanoTime() - start, view.textCopySink)
  }

  private fun runResultUnchangedOptimized(
    payload: String,
    underlines: List<IntRange>,
    highlightColor: Int,
    callback: Any,
    iterations: Int,
  ): BenchSample {
    val view = FakeResultView(simulateTextCopy = true)
    val sync = ResultViewSyncState()
    var callbacks = 0
    val start = System.nanoTime()
    repeat(iterations) {
      sync.sync(
        text = payload,
        fontSize = 16f,
        textColor = 0xFF111111.toInt(),
        wordTapMode = false,
        actionModeCallback = callback,
        underlineRanges = underlines,
        wordHighlightColor = highlightColor,
        highlightRange = 0..4,
        setText = { view.text = it },
        setFontSize = { view.fontSize = it },
        setTextColor = { view.textColor = it },
        refreshCallbacks = { callbacks++ },
        setWordTapMode = { view.wordTapMode = it },
        setActionModeCallback = { view.setActionModeCallback(callback) },
        setUnderlineRanges = { view.underlineRanges = it },
        setWordHighlightColor = { view.wordHighlightColor = it },
        setHighlightRange = { view.highlightRange = it },
      )
    }
    return BenchSample(view.textAssignments, view.invalidations, System.nanoTime() - start, view.textCopySink + callbacks)
  }

  private fun buildSyntheticText(length: Int): String {
    val unit = "The quick brown fox jumps over the lazy dog. "
    val sb = StringBuilder(length)
    while (sb.length < length) {
      val remaining = length - sb.length
      if (remaining >= unit.length) {
        sb.append(unit)
      } else {
        sb.append(unit, 0, remaining)
      }
    }
    return sb.toString()
  }

  private class CountingEditable(
    initial: String,
  ) : CharSequence {
    private val buffer = StringBuilder(initial)
    var toStringCalls: Int = 0
      private set
    var setTextCalls: Int = 0
      private set

    override val length: Int
      get() = buffer.length

    override fun get(index: Int): Char = buffer[index]

    override fun subSequence(
      startIndex: Int,
      endIndex: Int,
    ): CharSequence = buffer.subSequence(startIndex, endIndex)

    override fun toString(): String {
      toStringCalls++
      return buffer.toString()
    }

    fun setText(value: String) {
      setTextCalls++
      buffer.setLength(0)
      buffer.append(value)
    }

    fun peekWithoutCounting(): String = buffer.toString()
  }

  private class FakeEditText(
    initial: String,
  ) {
    val editable = CountingEditable(initial)
    var onAfterTextChanged: ((CountingEditable) -> Unit)? = null

    fun setText(value: String) {
      editable.setText(value)
      onAfterTextChanged?.invoke(editable)
    }

    fun simulateNativeEdit(value: String) {
      editable.setText(value)
      onAfterTextChanged?.invoke(editable)
    }

    fun currentText(): String = editable.peekWithoutCounting()
  }

  private class FakeResultView(
    private val simulateTextCopy: Boolean = false,
  ) {
    var textAssignments: Int = 0
    var underlineAssignments: Int = 0
    var highlightColorAssignments: Int = 0
    var highlightRangeAssignments: Int = 0
    var wordTapModeAssignments: Int = 0
    var invalidations: Int = 0
    var textCopySink: Int = 0
    val events = mutableListOf<String>()

    var fontSize: Float = 0f
    var textColor: Int = 0

    var text: String = ""
      set(value) {
        textAssignments++
        field = value
        if (simulateTextCopy) {
          // Approximates TextView.setText copying into a SpannableStringBuilder buffer.
          textCopySink += StringBuilder(value).length
        }
      }

    var underlineRanges: List<IntRange> = emptyList()
      set(value) {
        underlineAssignments++
        field = value
        invalidations++
      }

    var highlightRange: IntRange? = null
      set(value) {
        highlightRangeAssignments++
        field = value
        invalidations++
      }

    var wordHighlightColor: Int = 0
      set(value) {
        highlightColorAssignments++
        field = value
        invalidations++
      }

    var wordTapMode: Boolean = false
      set(value) {
        wordTapModeAssignments++
        field = value
        events.add("wordTapMode=$value")
        invalidations++
      }

    var actionModeCallback: Any? = null
      private set

    fun setActionModeCallback(callback: Any) {
      actionModeCallback = callback
      events.add("actionModeCallback")
    }
  }
}
