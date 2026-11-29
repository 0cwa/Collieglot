/* Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later. */
package dev.davidv.translator.privacy

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.Build
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle

/** Owns only in-memory references. It does not promise erasure of JVM or native memory. */
internal class SensitiveSession : ViewModel() {
  var input: String? = null
  var output: String? = null
  private var expiresAt = 0L
  private val handler = Handler(Looper.getMainLooper())
  private val expire = Runnable { clear() }

  fun background() {
    expiresAt = SystemClock.elapsedRealtime() + 30_000
    handler.removeCallbacks(expire)
    handler.postDelayed(expire, 30_000)
  }

  fun foreground() {
    if (expiresAt != 0L && SystemClock.elapsedRealtime() >= expiresAt) clear()
    handler.removeCallbacks(expire)
    expiresAt = 0L
  }

  fun clear() {
    handler.removeCallbacks(expire)
    input = null
    output = null
    expiresAt = 0L
  }

  override fun onCleared() = clear()
}

/** Temporary protected shell; translation and the full intent contract arrive in later work. */
class HardenedActivity : ComponentActivity() {
  companion object { internal const val EXTRA_TOKEN = "dev.davidv.translator.privacy.TOKEN" }

  private lateinit var session: SensitiveSession
  private lateinit var content: TextView

  override fun onCreate(savedInstanceState: Bundle?) {
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    super.onCreate(null)
    session = ViewModelProvider(this)[SensitiveSession::class.java]
    if (savedInstanceState == null && session.input == null) receive(intent)
    setIntent(Intent(this, HardenedActivity::class.java))
    content = TextView(this).apply {
      isSaveEnabled = false
      if (Build.VERSION.SDK_INT >= 34) setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
    }
    val layout = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      addView(content)
      addView(TextView(context).apply { text = "Translation is not available in this development profile yet." })
    }
    setContentView(layout)
  }

  private fun receive(source: Intent?) {
    val token = try { source?.getStringExtra(EXTRA_TOKEN) } catch (_: RuntimeException) { null }
    session.input = PendingImport.take(token)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    session.clear()
    receive(intent)
    setIntent(Intent(this, HardenedActivity::class.java))
    if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) content.text = session.input.orEmpty()
  }

  override fun onStart() {
    super.onStart()
    session.foreground()
  }

  override fun onResume() {
    super.onResume()
    content.text = session.input.orEmpty()
  }

  override fun onPause() {
    content.text = ""
    super.onPause()
  }

  override fun onStop() {
    content.text = ""
    session.background()
    super.onStop()
  }

  override fun onDestroy() {
    if (isFinishing) session.clear()
    super.onDestroy()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    // A non-sensitive marker lets a recreated process reject the original launch intent.
    outState.putBoolean("session_discarded", true)
  }
}
