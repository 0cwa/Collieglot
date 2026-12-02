package dev.davidv.translator.privacy

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.net.Uri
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

@RunWith(AndroidJUnit4::class)
class ModelSetupDeviceTest {
  private val app: Context = ApplicationProvider.getApplicationContext()
  private val pack = "mozilla-base-memory-es-en"
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private fun setupIntent() = Intent(app, ModelSetupActivity::class.java)
    .putExtra(ModelSetupActivity.EXTRA_PACK_ID, pack)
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
      ActivityScenario.launch<ModelSetupActivity>(setupIntent()).use { scenario ->
        scenario.onActivity { activity ->
          assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
          assertEquals(0, monitor.hits)
          assertTrue(views(activity.findViewById(android.R.id.content)).any { it is android.widget.ScrollView })
          assertTrue(status(activity, "Choose model.esen.intgemm.alphas.bin.gz."))
          choose(activity)
        }
        await("picker was not launched") { monitor.hits == 1 }
        scenario.recreate()
        scenario.onActivity { assertTrue(status(it, "Choose model.esen.intgemm.alphas.bin.gz.")) }
      }
    } finally { instrumentation.removeMonitor(monitor) }
  }

  @Test fun systemPickerCanBeDismissedAfterRecreation() {
    val monitor = instrumentation.addMonitor(pickerFilter(), null, false)
    try {
      ActivityScenario.launch<ModelSetupActivity>(setupIntent()).use { scenario ->
        lateinit var owner: ModelSetupActivity
        scenario.onActivity { owner = it; choose(it) }
        await("system picker did not launch") { monitor.hits == 1 }
        instrumentation.runOnMainSync { owner.recreate() }
        androidx.test.uiautomator.UiDevice.getInstance(instrumentation).pressBack()
        await("setup did not resume") {
          var resumed = false
          scenario.onActivity { resumed = !it.isFinishing }
          resumed
        }
      }
    } finally { instrumentation.removeMonitor(monitor) }
  }

  @Test fun downloadSetupIsPrivateAndCleartextIsDisabled() {
    val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
    assertTrue(info.requestedPermissions?.contains("android.permission.INTERNET") == true)
    assertFalse(android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted)
    assertFalse(app.packageManager.getActivityInfo(android.content.ComponentName(app, ModelSetupActivity::class.java), 0).exported)
  }

  @Test fun translationWithoutModelDoesNotOpenSetupOrPicker() {
    val models = HardenedModels(app)
    models.remove(pack)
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
        assertTrue(models.installedPacks().none { it.id == pack })
      }
    } finally { instrumentation.removeMonitor(monitor); instrumentation.removeMonitor(setupMonitor); models.remove(pack) }
  }

  @Suppress("DEPRECATION")
  @Test fun setupScrollsAtLargeFontScale() {
    ActivityScenario.launch<ModelSetupActivity>(setupIntent()).use { scenario ->
      var original: android.content.res.Configuration? = null
      var originalTextSize = 0f
      try {
        scenario.onActivity { activity ->
          val before = android.content.res.Configuration(activity.resources.configuration)
          original = before
          val textViews = views(activity.findViewById(android.R.id.content)).filterIsInstance<TextView>()
          val metrics = activity.resources.displayMetrics
          val sizesSp = textViews.associateWith {
            if (android.os.Build.VERSION.SDK_INT >= 34) {
              android.util.TypedValue.deriveDimension(android.util.TypedValue.COMPLEX_UNIT_SP, it.textSize, metrics)
            } else {
              it.textSize / metrics.scaledDensity
            }
          }
          originalTextSize = textViews.first().textSize
          val large = android.content.res.Configuration(before).apply { fontScale = 2f }
          activity.resources.updateConfiguration(large, activity.resources.displayMetrics)
          textViews.forEach { it.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sizesSp.getValue(it)) }
        }
        await("large-font layout did not settle") {
          var ready = false
          scenario.onActivity { activity ->
            val root = activity.findViewById<View>(android.R.id.content)
            ready = root.isLaidOut && !root.isLayoutRequested
          }
          ready
        }
        scenario.onActivity { activity ->
          assertTrue(activity.resources.configuration.fontScale >= 1.9f)
          val all = views(activity.findViewById(android.R.id.content))
          val headingTextSize = all.filterIsInstance<TextView>().first().textSize
          assertTrue("Heading should grow at 200% font scale ($originalTextSize to $headingTextSize px)", headingTextSize > originalTextSize)
          val scroll = all.filterIsInstance<android.widget.ScrollView>().single()
          val chooseId = activity.resources.getIdentifier("model_setup_choose", "string", activity.packageName)
          val choose = button(activity, activity.getString(chooseId))
          assertTrue(choose.text.isNotBlank())
          assertTrue(choose.isEnabled)
          val closeId = activity.resources.getIdentifier("model_setup_cancel", "string", activity.packageName)
          val close = button(activity, activity.getString(closeId))
          for (action in listOf(choose, close)) {
            val bounds = Rect(0, 0, action.width, action.height)
            scroll.offsetDescendantRectToMyCoords(action, bounds)
            // Align within the padded viewport so system bars do not cover the action.
            scroll.scrollTo(0, bounds.top - scroll.paddingTop)
            val visible = Rect()
            assertTrue("${action.text} should be reachable by scrolling", action.getLocalVisibleRect(visible))
            assertEquals("Visible width of ${action.text}", action.width, visible.width())
            assertEquals("Visible height of ${action.text}", action.height, visible.height())
          }
        }
      } finally {
        original?.let { saved -> scenario.onActivity { it.resources.updateConfiguration(saved, it.resources.displayMetrics) } }
      }
    }
  }

  @Test fun withdrawingNeverReadyProviderRemovesStagingAndCannotActivate() {
    val models = HardenedModels(app)
    models.remove(pack)
    val uri = Uri.parse("content://org.collieglot.translator.dev.test.stalled/file")
    val result = Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    val monitor = instrumentation.addMonitor(pickerFilter(), Instrumentation.ActivityResult(Activity.RESULT_OK, result), true)
    val root = File(app.noBackupFilesDir.canonicalFile, "model-imports")
    try {
      val scenario = ActivityScenario.launch<ModelSetupActivity>(setupIntent())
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
      assertTrue(models.installedPacks().none { it.id == pack })
      assertTrue(root.listFiles()?.none { it.name.startsWith("setup-") } != false)
    } finally { instrumentation.removeMonitor(monitor); models.remove(pack) }
  }

  @Test fun approvedWireFilesActivateAndRemovalIsExplicit() {
    val models = HardenedModels(app)
    models.remove(pack)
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
      ActivityScenario.launch<ModelSetupActivity>(setupIntent()).use { scenario ->
        listOf("model", "shortlist", "vocabulary").forEach { role ->
          val uri = Uri.parse("content://org.collieglot.translator.dev.test.stalled/$role")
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
          scenario.onActivity {
            assertFalse("Model setup rejected the verified test files", status(it, "Model setup failed"))
            installed = status(it, "Model installed and verified")
          }
          if (!installed) SystemClock.sleep(100)
        }
        assertTrue("approved wire setup did not complete", installed)
        assertTrue(models.installedPacks().any { it.id == pack })
        await("installed model actions are visible") {
          var visible = false
          scenario.onActivity { visible = button(it, "Remove installed model").visibility == View.VISIBLE }
          visible
        }
        scenario.onActivity { button(it, "Remove installed model").performClick() }
        val dialog = androidx.test.uiautomator.UiDevice.getInstance(instrumentation)
        val confirm = dialog.wait(androidx.test.uiautomator.Until.findObject(
          androidx.test.uiautomator.By.text(java.util.regex.Pattern.compile("(?i)remove"))), 5_000)
        assertNotNull("removal confirmation missing", confirm)
        confirm!!.click()
        await("model was not removed") { models.installedPacks().none { it.id == pack } }
      }
    } finally {
      models.remove(pack)
    }
  }
}
