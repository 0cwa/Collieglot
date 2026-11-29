package dev.davidv.translator.privacy

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.content.pm.PackageManager
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.davidv.translator.models.HardenedModels
import dev.davidv.translator.ui.ModelSetupActivity
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Test-only provider: a pipe which never becomes readable until its writer closes. */
class StalledDocumentProvider : ContentProvider() {
  override fun onCreate() = true
  override fun getType(uri: Uri): String = "application/octet-stream"
  override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
  override fun insert(uri: Uri, values: ContentValues?): Uri? = null
  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
  override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
  override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
    val (read, write) = ParcelFileDescriptor.createPipe()
    Thread({
      try {
        if (uri.lastPathSegment == "file") Thread.sleep(15_000)
        else context!!.assets.open("setup-wire/${uri.lastPathSegment}.wire").use { input ->
          ParcelFileDescriptor.AutoCloseOutputStream(write).use { output -> input.copyTo(output) }
        }
      } finally { try { write.close() } catch (_: java.io.IOException) {} }
    }, "test-document").apply { isDaemon = true; start() }
    return read
  }
}

@RunWith(AndroidJUnit4::class)
class ModelSetupDeviceTest {
  private val app: Context = ApplicationProvider.getApplicationContext()
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private fun pickerFilter() = IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); addDataType("*/*") }
  private fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
  private fun button(activity: Activity, text: String): Button = views(activity.findViewById(android.R.id.content)).filterIsInstance<Button>().single { it.text.toString() == text }
  private fun status(activity: Activity, text: String) = views(activity.findViewById(android.R.id.content)).filterIsInstance<TextView>().any { it.text.toString().contains(text) }
  private fun await(message: String, condition: () -> Boolean) {
    val deadline = SystemClock.elapsedRealtime() + 10_000
    while (SystemClock.elapsedRealtime() < deadline) { if (condition()) return; SystemClock.sleep(50) }
    fail(message)
  }
  private fun choose(activity: Activity) {
    val id = app.resources.getIdentifier("model_setup_choose", "string", app.packageName)
    button(activity, app.getString(id)).performClick()
  }

  @Test fun pickerIsExplicitAndCancellationSurvivesRecreation() {
    val monitor = instrumentation.addMonitor(pickerFilter(), Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true)
    try {
      ActivityScenario.launch<ModelSetupActivity>(Intent(app, ModelSetupActivity::class.java)).use { scenario ->
        scenario.onActivity { activity ->
          assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
          assertEquals(0, monitor.hits)
          assertTrue(views(activity.findViewById(android.R.id.content)).any { it is android.widget.ScrollView })
          assertTrue(status(activity, "Choose the model file"))
          choose(activity)
        }
        await("picker was not launched") { monitor.hits == 1 }
        scenario.recreate()
        scenario.onActivity { assertTrue(status(it, "Choose the model file")) }
      }
    } finally { instrumentation.removeMonitor(monitor) }
  }

  @Test fun systemPickerCanBeDismissedAfterRecreation() {
    val monitor = instrumentation.addMonitor(pickerFilter(), null, false)
    try {
      ActivityScenario.launch<ModelSetupActivity>(Intent(app, ModelSetupActivity::class.java)).use { scenario ->
        scenario.onActivity { choose(it) }
        await("system picker did not launch") { monitor.hits == 1 }
        scenario.recreate()
        androidx.test.uiautomator.UiDevice.getInstance(instrumentation).pressBack()
        await("setup did not resume") {
          var resumed = false
          scenario.onActivity { resumed = !it.isFinishing }
          resumed
        }
      }
    } finally { instrumentation.removeMonitor(monitor) }
  }

  @Test fun setupIsPrivateAndProfileHasNoInternetPermission() {
    val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
    assertFalse(info.requestedPermissions?.contains("android.permission.INTERNET") == true)
    assertFalse(app.packageManager.getActivityInfo(android.content.ComponentName(app, ModelSetupActivity::class.java), 0).exported)
  }

  @Test fun translationWithoutModelDoesNotOpenSetupOrPicker() {
    val models = HardenedModels(app)
    models.remove()
    val monitor = instrumentation.addMonitor(pickerFilter(), null, false)
    val setupMonitor = instrumentation.addMonitor(ModelSetupActivity::class.java.name, null, false)
    val token = PendingImport.put("Hola mundo")
    try {
      ActivityScenario.launch<HardenedActivity>(Intent(app, HardenedActivity::class.java).putExtra(HardenedActivity.EXTRA_TOKEN, token)).use { scenario ->
        scenario.onActivity { activity ->
          val id = app.resources.getIdentifier("hardened_translate", "id", app.packageName)
          activity.findViewById<Button>(id).performClick()
        }
        val deadline = SystemClock.elapsedRealtime() + 35_000
        var missing = false
        while (!missing && SystemClock.elapsedRealtime() < deadline) {
          scenario.onActivity { activity ->
            val statusId = app.resources.getIdentifier("hardened_status", "id", app.packageName)
            val missingId = app.resources.getIdentifier("hardened_missing_model", "string", app.packageName)
            missing = activity.findViewById<TextView>(statusId).text.toString() == app.getString(missingId)
          }
          if (!missing) SystemClock.sleep(100)
        }
        assertTrue("missing-model result not shown", missing)
        assertEquals(0, monitor.hits)
        assertEquals(0, setupMonitor.hits)
        assertNull(models.gatewaySelection())
      }
    } finally { instrumentation.removeMonitor(monitor); instrumentation.removeMonitor(setupMonitor); models.remove() }
  }

  @Suppress("DEPRECATION")
  @Test fun setupScrollsAtLargeFontScale() {
    val original = android.content.res.Configuration(app.resources.configuration)
    try {
      val large = android.content.res.Configuration(original).apply { fontScale = 2f }
      app.resources.updateConfiguration(large, app.resources.displayMetrics)
      ActivityScenario.launch<ModelSetupActivity>(Intent(app, ModelSetupActivity::class.java)).use { scenario ->
        scenario.onActivity { activity ->
          assertTrue(activity.resources.configuration.fontScale >= 1.9f)
          val all = views(activity.findViewById(android.R.id.content))
          val scroll = all.filterIsInstance<android.widget.ScrollView>().single()
          scroll.isSmoothScrollingEnabled = false
          val id = app.resources.getIdentifier("model_setup_choose", "string", app.packageName)
          val choose = button(activity, app.getString(id))
          assertTrue(choose.text.isNotBlank())
          assertTrue(choose.isEnabled)
          assertTrue(scroll.getChildAt(0).height > 0)
          assertTrue(scroll.requestChildRectangleOnScreen(choose, android.graphics.Rect(0, 0, choose.width, choose.height), true) || choose.getLocalVisibleRect(android.graphics.Rect()))
          val visible = android.graphics.Rect()
          assertTrue(choose.getLocalVisibleRect(visible))
          assertEquals(choose.width, visible.width())
          assertEquals(choose.height, visible.height())
          scroll.fullScroll(View.FOCUS_DOWN)
          val close = all.filterIsInstance<Button>().last()
          val closeRect = android.graphics.Rect()
          assertTrue(close.getLocalVisibleRect(closeRect))
          assertEquals(close.width, closeRect.width())
          assertEquals(close.height, closeRect.height())
        }
      }
    } finally { app.resources.updateConfiguration(original, app.resources.displayMetrics) }
  }

  @Test fun withdrawingNeverReadyProviderRemovesStagingAndCannotActivate() {
    val models = HardenedModels(app)
    models.remove()
    val uri = Uri.parse("content://org.collieglot.translator.dev.test.stalled/file")
    instrumentation.context.grantUriPermission(app.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    val result = Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    val monitor = instrumentation.addMonitor(pickerFilter(), Instrumentation.ActivityResult(Activity.RESULT_OK, result), true)
    val root = File(app.noBackupFilesDir.canonicalFile, "model-imports")
    try {
      val scenario = ActivityScenario.launch<ModelSetupActivity>(Intent(app, ModelSetupActivity::class.java))
      try {
        repeat(3) { index ->
          scenario.onActivity { choose(it) }
          await("picker result missing") { monitor.hits >= index + 1 }
          instrumentation.waitForIdleSync()
        }
        await("provider was not reached") { root.listFiles()?.any { it.name.startsWith("setup-") } == true }
        scenario.recreate()
        await("withdrawal retained staged path") { root.listFiles()?.none { it.name.startsWith("setup-") } != false }
        val deadline = SystemClock.elapsedRealtime() + 25_000
        var ready = false
        while (!ready && SystemClock.elapsedRealtime() < deadline) {
          scenario.onActivity { activity ->
            val id = app.resources.getIdentifier("model_setup_choose", "string", app.packageName)
            ready = button(activity, app.getString(id)).isEnabled
          }
          if (!ready) SystemClock.sleep(100)
        }
        assertTrue("setup did not recover after stalled provider drained", ready)
      } finally { scenario.close() }
      await("withdrawal retained staged path") { root.listFiles()?.none { it.name.startsWith("setup-") } != false }
      SystemClock.sleep(16_000) // Let the test-only provider close; late activation must remain impossible.
      assertNull(models.gatewaySelection())
      assertTrue(root.listFiles()?.none { it.name.startsWith("setup-") } != false)
    } finally { instrumentation.removeMonitor(monitor); instrumentation.context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); models.remove() }
  }

  @Test fun approvedWireFilesActivateAndRemovalIsExplicit() {
    val models = HardenedModels(app)
    models.remove()
    try {
      val hashes = mapOf(
        "model" to "54247f1e057180bca1d404dfd5c12836f65bc96cef7af98e59e55acb8bd093b1",
        "shortlist" to "3d7856bfa3b12804bdc80f12fd828fd9062c462113ab73fbf87c5c3b68420813",
        "vocabulary" to "1658b529b8858cf2e1e8cef2c4e2d69654d77b5f714ac52205864b336dfeb3ee",
      )
      hashes.forEach { (role, expected) ->
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        instrumentation.context.assets.open("setup-wire/$role.wire").use { input ->
          val buffer = ByteArray(65536)
          while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        assertEquals("wire fixture $role", expected, digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
      }
      ActivityScenario.launch<ModelSetupActivity>(Intent(app, ModelSetupActivity::class.java)).use { scenario ->
        listOf("model", "shortlist", "vocabulary").forEach { role ->
          val uri = Uri.parse("content://org.collieglot.translator.dev.test.stalled/$role")
          instrumentation.context.grantUriPermission(app.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
          val result = Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
          val monitor = instrumentation.addMonitor(pickerFilter(), Instrumentation.ActivityResult(Activity.RESULT_OK, result), true)
          try {
            scenario.onActivity { choose(it) }
            await("picker result missing for $role") { monitor.hits == 1 }
            instrumentation.waitForIdleSync()
          } finally { instrumentation.removeMonitor(monitor) }
        }
        val deadline = SystemClock.elapsedRealtime() + 120_000
        var installed = false
        while (!installed && SystemClock.elapsedRealtime() < deadline) {
          scenario.onActivity { installed = status(it, "Model installed and verified") }
          if (!installed) SystemClock.sleep(100)
        }
        assertTrue("approved wire setup did not complete", installed)
        assertNotNull(models.gatewaySelection())
        scenario.onActivity { button(it, "Remove installed model").performClick() }
        val dialog = androidx.test.uiautomator.UiDevice.getInstance(instrumentation)
        val confirm = dialog.wait(androidx.test.uiautomator.Until.findObject(androidx.test.uiautomator.By.text("Remove")), 5_000)
        assertNotNull("removal confirmation missing", confirm)
        confirm!!.click()
        await("model was not removed") { models.gatewaySelection() == null }
      }
    } finally {
      listOf("model", "shortlist", "vocabulary").forEach { role ->
        instrumentation.context.revokeUriPermission(Uri.parse("content://org.collieglot.translator.dev.test.stalled/$role"), Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
      models.remove()
    }
  }
}
