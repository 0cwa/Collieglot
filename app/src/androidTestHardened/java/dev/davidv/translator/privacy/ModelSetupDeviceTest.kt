package dev.davidv.translator.privacy

import android.app.Activity
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.SystemClock
import android.security.NetworkSecurityPolicy
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.davidv.translator.models.HardenedModels
import dev.davidv.translator.ui.ModelSetupActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class ModelSetupDeviceTest {
  @get:Rule
  val composeRule = createEmptyComposeRule()

  private val app: Context = ApplicationProvider.getApplicationContext()
  private val pack = "mozilla-base-memory-es-en"
  private val instrumentation = InstrumentationRegistry.getInstrumentation()

  private fun setupIntent() =
    Intent(app, ModelSetupActivity::class.java)
      .putExtra(ModelSetupActivity.EXTRA_PACK_ID, pack)

  private fun pickerFilter() =
    IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
      addCategory(Intent.CATEGORY_OPENABLE)
      addDataType("*/*")
    }

  private fun string(
    name: String,
    vararg args: Any,
  ): String {
    val id = app.resources.getIdentifier(name, "string", app.packageName)
    assertTrue("Missing string resource $name", id != 0)
    return if (args.isEmpty()) app.getString(id) else app.getString(id, *args)
  }

  private fun await(
    message: String,
    condition: () -> Boolean,
  ) {
    val deadline = SystemClock.elapsedRealtime() + 10_000
    while (SystemClock.elapsedRealtime() < deadline) {
      if (condition()) return
      SystemClock.sleep(50)
    }
    fail(message)
  }

  private fun choose() {
    composeRule.onNodeWithText(string("model_setup_choose")).performScrollTo().performClick()
  }

  @Test fun pickerIsExplicitAndCancellationSurvivesRecreation() {
    val monitor = instrumentation.addMonitor(pickerFilter(), Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true)
    val chooseFilePrompt = string("model_setup_choose_named_file", "model.esen.intgemm.alphas.bin.gz")
    try {
      ActivityScenario.launch<ModelSetupActivity>(setupIntent()).use { scenario ->
        composeRule.waitForIdle()
        scenario.onActivity { activity ->
          assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
          assertEquals(0, monitor.hits)
        }
        composeRule.onNodeWithContentDescription(string("a11y_back")).assertIsDisplayed()
        composeRule.onNodeWithText(chooseFilePrompt).performScrollTo().assertIsDisplayed()
        choose()
        await("picker was not launched") { monitor.hits == 1 }
        scenario.recreate()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(chooseFilePrompt).performScrollTo().assertIsDisplayed()
      }
    } finally {
      instrumentation.removeMonitor(monitor)
    }
  }

  @Test fun systemPickerCanBeDismissedAfterRecreation() {
    val monitor = instrumentation.addMonitor(pickerFilter(), null, false)
    try {
      ActivityScenario.launch<ModelSetupActivity>(setupIntent()).use { scenario ->
        lateinit var owner: ModelSetupActivity
        scenario.onActivity { owner = it }
        composeRule.waitForIdle()
        choose()
        await("system picker did not launch") { monitor.hits == 1 }
        instrumentation.runOnMainSync { owner.recreate() }
        UiDevice.getInstance(instrumentation).pressBack()
        await("setup did not resume") {
          var resumed = false
          scenario.onActivity { resumed = !it.isFinishing }
          resumed
        }
      }
    } finally {
      instrumentation.removeMonitor(monitor)
    }
  }

  @Test fun downloadSetupIsPrivateAndCleartextIsDisabled() {
    val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
    assertTrue(info.requestedPermissions?.contains("android.permission.INTERNET") == true)
    assertFalse(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted)
    assertFalse(app.packageManager.getActivityInfo(ComponentName(app, ModelSetupActivity::class.java), 0).exported)
  }

  @Test fun translationWithoutModelDoesNotOpenSetupOrPicker() {
    val models = HardenedModels(app)
    models.remove(pack)
    val monitor = instrumentation.addMonitor(pickerFilter(), null, false)
    val setupMonitor = instrumentation.addMonitor(ModelSetupActivity::class.java.name, null, false)
    val token = PendingImport.put("Hola mundo")
    try {
      ActivityScenario.launch<HardenedActivity>(
        Intent(app, HardenedActivity::class.java).putExtra(HardenedActivity.EXTRA_TOKEN, token),
      ).use { scenario ->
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
    } finally {
      instrumentation.removeMonitor(monitor)
      instrumentation.removeMonitor(setupMonitor)
      models.remove(pack)
    }
  }

  @Suppress("DEPRECATION")
  @Test
  fun setupScrollsAtLargeFontScale() {
    val chooseFilePrompt = string("model_setup_choose_named_file", "model.esen.intgemm.alphas.bin.gz")
    val chooseLabel = string("model_setup_choose")
    val browseAllLabel = string("model_setup_all_languages")
    val backLabel = string("a11y_back")
    ActivityScenario.launch<ModelSetupActivity>(setupIntent()).use { scenario ->
      var original: Configuration? = null
      try {
        composeRule.waitForIdle()
        val initialPromptHeight =
          composeRule.onNodeWithText(chooseFilePrompt).fetchSemanticsNode().size.height
        scenario.onActivity { activity ->
          val before = Configuration(activity.resources.configuration)
          original = before
          val large = Configuration(before).apply { fontScale = 2f }
          activity.resources.updateConfiguration(large, activity.resources.displayMetrics)
          activity.window.decorView.dispatchConfigurationChanged(large)
        }
        composeRule.waitUntil(5_000) {
          composeRule.onNodeWithText(chooseFilePrompt).fetchSemanticsNode().size.height > initialPromptHeight
        }
        scenario.onActivity { activity ->
          assertTrue(activity.resources.configuration.fontScale >= 1.9f)
        }
        val scaledPromptHeight =
          composeRule.onNodeWithText(chooseFilePrompt).fetchSemanticsNode().size.height
        assertTrue(
          "Status prompt should grow at 200% font scale ($initialPromptHeight to $scaledPromptHeight px)",
          scaledPromptHeight > initialPromptHeight,
        )
        composeRule.onNodeWithContentDescription(backLabel).assertIsDisplayed()
        composeRule.onNodeWithText(chooseLabel).performScrollTo().assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText(browseAllLabel).performScrollTo().assertIsDisplayed().assertIsEnabled()
      } finally {
        original?.let { saved ->
          scenario.onActivity { activity ->
            activity.resources.updateConfiguration(saved, activity.resources.displayMetrics)
            activity.window.decorView.dispatchConfigurationChanged(saved)
          }
        }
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
    val chooseLabel = string("model_setup_choose")
    try {
      val scenario = ActivityScenario.launch<ModelSetupActivity>(setupIntent())
      try {
        composeRule.waitForIdle()
        repeat(3) { index ->
          choose()
          await("picker result missing") { monitor.hits >= index + 1 }
          composeRule.waitForIdle()
        }
        await("provider was not reached") { root.listFiles()?.any { it.name.startsWith("setup-") } == true }
        scenario.recreate()
        await("withdrawal retained staged path") { root.listFiles()?.none { it.name.startsWith("setup-") } != false }
        composeRule.waitUntil(25_000) {
          composeRule.onAllNodes(hasText(chooseLabel) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(chooseLabel).performScrollTo().assertIsEnabled()
      } finally {
        scenario.close()
      }
      await("withdrawal retained staged path") { root.listFiles()?.none { it.name.startsWith("setup-") } != false }
      SystemClock.sleep(16_000) // Let the test-only provider close; late activation must remain impossible.
      assertTrue(models.installedPacks().none { it.id == pack })
      assertTrue(root.listFiles()?.none { it.name.startsWith("setup-") } != false)
    } finally {
      instrumentation.removeMonitor(monitor)
      models.remove(pack)
    }
  }

  @Test fun approvedWireFilesActivateAndRemovalIsExplicit() {
    val models = HardenedModels(app)
    models.remove(pack)
    try {
      val hashes =
        mapOf(
          "model" to "54247f1e057180bca1d404dfd5c12836f65bc96cef7af98e59e55acb8bd093b1",
          "shortlist" to "3d7856bfa3b12804bdc80f12fd828fd9062c462113ab73fbf87c5c3b68420813",
          "vocabulary" to "1658b529b8858cf2e1e8cef2c4e2d69654d77b5f714ac52205864b336dfeb3ee",
        )
      hashes.forEach { (role, expected) ->
        val digest = MessageDigest.getInstance("SHA-256")
        instrumentation.context.assets.open("setup-wire/$role.wire").use { input ->
          val buffer = ByteArray(65536)
          while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
          }
        }
        assertEquals("wire fixture $role", expected, digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
      }
      val failedText = string("model_setup_import_failed")
      val installedText = string("model_setup_import_success")
      val removeButtonText = string("model_setup_remove")
      val removeConfirmText = string("model_setup_remove_confirmed")
      ActivityScenario.launch<ModelSetupActivity>(setupIntent()).use {
        composeRule.waitForIdle()
        listOf("model", "shortlist", "vocabulary").forEach { role ->
          val uri = Uri.parse("content://org.collieglot.translator.dev.test.stalled/$role")
          val result = Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
          val monitor = instrumentation.addMonitor(pickerFilter(), Instrumentation.ActivityResult(Activity.RESULT_OK, result), true)
          try {
            choose()
            await("picker result missing for $role") { monitor.hits == 1 }
            composeRule.waitForIdle()
          } finally {
            instrumentation.removeMonitor(monitor)
          }
        }
        composeRule.waitUntil(120_000) {
          assertTrue(
            "Model setup rejected the verified test files",
            composeRule.onAllNodesWithText(failedText, substring = true).fetchSemanticsNodes().isEmpty(),
          )
          composeRule.onAllNodesWithText(installedText, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(models.installedPacks().any { it.id == pack })
        composeRule.waitUntil(10_000) {
          composeRule.onAllNodes(hasText(removeButtonText) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(removeButtonText).performScrollTo().performClick()
        composeRule.onNodeWithText(removeConfirmText).performClick()
        await("model was not removed") { models.installedPacks().none { it.id == pack } }
      }
    } finally {
      models.remove(pack)
    }
  }
}
