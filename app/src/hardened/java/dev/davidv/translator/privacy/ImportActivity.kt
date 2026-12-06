// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.privacy

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import java.util.UUID

/** One bounded handoff; the task manager receives only its opaque, short-lived token. */
internal object PendingImport {
  private val handler = Handler(Looper.getMainLooper())
  private var token: String? = null
  private var value: String? = null
  private var expiresAt = 0L
  private val expiry = Runnable { clear() }

  @Synchronized fun put(text: String): String {
    clear()
    val next = UUID.randomUUID().toString()
    token = next
    value = text
    expiresAt = SystemClock.elapsedRealtime() + 30_000
    handler.postDelayed(expiry, 30_000)
    return next
  }

  @Synchronized fun take(key: String?): String? {
    if (token != null && SystemClock.elapsedRealtime() >= expiresAt) clear()
    if (key == null || key != token) return null
    val result = value
    clear()
    return result
  }

  @Synchronized fun clear() {
    handler.removeCallbacks(expiry)
    token = null
    value = null
    expiresAt = 0L
  }
}

/** Transient external entry point; no imported text is put into the destination intent. */
class ImportActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    super.onCreate(null)
    val text = if (savedInstanceState == null) parse(intent) else null
    setIntent(Intent(this, ImportActivity::class.java))
    // Remove our own root task, but never remove an existing caller's task.
    // Request finish before making the handoff token available to the display.
    if (isTaskRoot) finishAndRemoveTask() else finish()
    if (text != null) {
      val token = PendingImport.put(text)
      try {
        startActivity(
          Intent(this, HardenedActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(HardenedActivity.EXTRA_TOKEN, token),
        )
      } catch (_: RuntimeException) {
        PendingImport.clear()
      }
    }
  }

  internal fun parse(source: Intent?): String? {
    return try {
      if (source?.action != Intent.ACTION_PROCESS_TEXT || source.type != "text/plain" ||
        source.data != null || source.clipData != null || source.hasExtra(Intent.EXTRA_STREAM) ||
        source.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0
      ) {
        return null
      }
      val text = source.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT) ?: return null
      if (text.length > 8192) return null
      val plain = text.toString()
      if (plain.toByteArray(Charsets.UTF_8).size > 32768) null else plain
    } catch (_: RuntimeException) {
      null
    }
  }
}
