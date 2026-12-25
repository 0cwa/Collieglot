package dev.davidv.translator.privacy

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.view.WindowManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.davidv.translator.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class HardenedProfileTest {
  private val context: Context = ApplicationProvider.getApplicationContext()

  @Test fun closeOnExecFlagMatchesPlatform() {
    if (android.os.Build.VERSION.SDK_INT >= 27) {
      assertEquals(android.system.OsConstants.O_CLOEXEC, dev.davidv.translator.models.O_CLOEXEC_COMPAT)
    }
  }

  private fun launch(): ActivityScenario<HardenedActivity> {
    val token = PendingImport.put("synthetic-input-canary-391")
    val intent = Intent(context, HardenedActivity::class.java).putExtra(HardenedActivity.EXTRA_TOKEN, token)
    return ActivityScenario.launch(intent)
  }

  @Test fun sessionIsSecureAndExpires() {
    launch().use { scenario ->
      scenario.onActivity { activity ->
        assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        val session = ViewModelProvider(activity)[SensitiveSession::class.java]
        assertEquals("synthetic-input-canary-391", session.input)
        if (android.os.Build.VERSION.SDK_INT >= 34) {
          val id = context.resources.getIdentifier("hardened_input", "id", context.packageName)
          assertTrue(activity.findViewById<android.widget.TextView>(id).isAccessibilityDataSensitive)
        }
        session.output = "synthetic-output-canary-592"
        assertNull(activity.intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT))
        val state = android.os.Bundle()
        InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(activity, state)
        assertFalse(state.toString().contains("synthetic-input-canary-391"))
        assertFalse(state.toString().contains("synthetic-output-canary-592"))
      }
      scenario.moveToState(Lifecycle.State.STARTED)
      scenario.onActivity { activity ->
        val id = context.resources.getIdentifier("hardened_input", "id", context.packageName)
        assertEquals("", activity.findViewById<android.widget.TextView>(id).text.toString())
      }
      scenario.moveToState(Lifecycle.State.RESUMED)
      scenario.recreate()
      scenario.onActivity { assertEquals("synthetic-output-canary-592", ViewModelProvider(it)[SensitiveSession::class.java].output) }
      scenario.moveToState(Lifecycle.State.CREATED)
      Thread.sleep(31_000)
      scenario.moveToState(Lifecycle.State.RESUMED)
      scenario.onActivity {
        val session = ViewModelProvider(it)[SensitiveSession::class.java]
        assertNull(session.input)
        assertNull(session.output)
      }
      val root = File(context.applicationInfo.dataDir)
      listOf("files", "cache", "shared_prefs", "databases", "no_backup").map { File(root, it) }
        .flatMap { it.walkTopDown().filter { file -> file.isFile && file.length() < 1_000_000 }.toList() }.forEach { file ->
          val bytes = file.readBytes().toString(Charsets.ISO_8859_1)
          assertFalse("input persisted in ${file.name}", bytes.contains("synthetic-input-canary-391"))
          assertFalse("output persisted in ${file.name}", bytes.contains("synthetic-output-canary-592"))
        }
    }
  }

  @Test fun excludedComponentsAndBackupAreDisabled() {
    val pm = context.packageManager
    val legacyAidl = ComponentName(context.packageName, "dev.davidv.translator.AidlTranslationService")
    assertNull("AidlTranslationService remains bindable", pm.resolveService(Intent().setComponent(legacyAidl), 0))
    assertEquals(0, context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_ALLOW_BACKUP)
    assertTrue(context.applicationContext is dev.davidv.translator.HardenedTranslatorApplication)
    assertNotNull((context.applicationContext as dev.davidv.translator.TranslatorApplication).verifiedTranslationHook)

    listOf(HardenedActivity::class.java, ImportActivity::class.java).forEach { activity ->
      val info = pm.getActivityInfo(ComponentName(context, activity), 0)
      assertEquals(android.content.pm.ActivityInfo.PERSIST_NEVER, info.persistableMode)
      assertFalse("${activity.simpleName} must not be exported", info.exported)
    }
    assertFalse(pm.getActivityInfo(ComponentName(context, dev.davidv.translator.ui.ModelSetupActivity::class.java), 0).exported)
    assertFalse(pm.getActivityInfo(ComponentName(context, dev.davidv.translator.BubbleActivity::class.java), 0).exported)
    assertTrue("Offline ASR must be enabled in hardened builds with pinned speech models", BuildConfig.HAS_OFFLINE_ASR)

    val permissions =
      pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toSet()
    assertTrue("RECORD_AUDIO must be declared for verified on-device speech recognition", android.Manifest.permission.RECORD_AUDIO in permissions)
    val micFeatures =
      pm.getPackageInfo(context.packageName, PackageManager.GET_CONFIGURATIONS).reqFeatures.orEmpty()
        .filter { it.name == "android.hardware.microphone" }
    assertTrue(
      "android.hardware.microphone must remain optional",
      micFeatures.all { (it.flags and android.content.pm.FeatureInfo.FLAG_REQUIRED) == 0 },
    )

    val a11yComponent = ComponentName(context.packageName, "dev.davidv.translator.accessibilityOverlay.TranslatorAccessibilityService")
    val a11yInfo = pm.getServiceInfo(a11yComponent, PackageManager.MATCH_DISABLED_COMPONENTS)
    assertTrue("TranslatorAccessibilityService must be exported", a11yInfo.exported)
    if (Build.VERSION.SDK_INT >= 30) {
      assertNotNull("TranslatorAccessibilityService must be enabled on API 30+", pm.resolveService(Intent().setComponent(a11yComponent), 0))
    }

    val restoredActivities = listOf("MainActivity", "ProcessTextActivity", "browser.BrowserActivity")
    restoredActivities.forEach { name ->
      val component = ComponentName(context.packageName, "dev.davidv.translator.$name")
      assertNotNull("$name is missing", pm.resolveActivity(Intent().setComponent(component), 0))
    }
    val restoredServices =
      listOf(
        "DownloadService",
        "DocumentTranslationService",
        "TranslationApiService",
        "TranslatorTtsService",
        "screenTranslate.ScreenTranslateService",
      )
    restoredServices.forEach { name ->
      val component = ComponentName(context.packageName, "dev.davidv.translator.$name")
      assertNotNull("$name is missing", pm.resolveService(Intent().setComponent(component), 0))
    }

    val excluded = Intent().setComponent(legacyAidl)
    val connection =
      object : ServiceConnection {
        override fun onServiceConnected(
          name: ComponentName?,
          service: IBinder?,
        ) = Unit

        override fun onServiceDisconnected(name: ComponentName?) = Unit
      }
    assertFalse(context.bindService(excluded, connection, Context.BIND_AUTO_CREATE))
  }

  @Test fun uriAndOversizedInputsAreRejected() {
    val intents =
      listOf(
        Intent(context, HardenedActivity::class.java).setAction(Intent.ACTION_PROCESS_TEXT)
          .setType("text/plain").putExtra(Intent.EXTRA_PROCESS_TEXT, "x".repeat(8193)),
        Intent(context, HardenedActivity::class.java).setAction(Intent.ACTION_PROCESS_TEXT)
          .setType("text/plain").putExtra(Intent.EXTRA_PROCESS_TEXT, "synthetic-input-canary-391")
          .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
        Intent(context, HardenedActivity::class.java).setAction(Intent.ACTION_VIEW),
      )
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      val importer = ImportActivity()
      intents.forEach { intent -> assertNull(importer.parse(intent)) }
    }
  }

  @Test fun closeClearsSession() {
    lateinit var session: SensitiveSession
    val scenario = launch()
    scenario.onActivity {
      session = ViewModelProvider(it)[SensitiveSession::class.java]
      session.output = "synthetic-output-canary-592"
    }
    scenario.close()
    assertNull(session.input)
    assertNull(session.output)
  }

  @Test fun handoffIsOneUseAndNewIntentReplacesSession() {
    val token = PendingImport.put("synthetic-input-canary-391")
    assertNull(PendingImport.take(null))
    assertNull(PendingImport.take("stale-token"))
    assertEquals("synthetic-input-canary-391", PendingImport.take(token))
    assertNull(PendingImport.take(token))
    launch().use { scenario ->
      scenario.onActivity { activity ->
        val session = ViewModelProvider(activity)[SensitiveSession::class.java]
        session.output = "synthetic-output-canary-592"
        val replacement = PendingImport.put("replacement-canary-481")
        InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(
          activity,
          Intent(context, HardenedActivity::class.java).putExtra(HardenedActivity.EXTRA_TOKEN, replacement),
        )
        assertEquals("replacement-canary-481", session.input)
        assertNull(session.output)
        assertNull(PendingImport.take(replacement))
        assertNull(activity.intent.getStringExtra(HardenedActivity.EXTRA_TOKEN))
      }
    }
  }

  @Test fun coldImportKeepsTextOutOfDisplayTaskIntent() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val monitor = instrumentation.addMonitor(HardenedActivity::class.java.name, null, false)
    val input =
      Intent(context, ImportActivity::class.java)
        .setAction(Intent.ACTION_PROCESS_TEXT)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_PROCESS_TEXT, "synthetic-input-canary-391")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(input)
    val activity = instrumentation.waitForMonitorWithTimeout(monitor, 15_000) as HardenedActivity?
    try {
      assertTrue("display activity did not launch", activity != null)
      instrumentation.runOnMainSync {
        val target = activity!!
        assertEquals("synthetic-input-canary-391", ViewModelProvider(target)[SensitiveSession::class.java].input)
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val task = manager.appTasks.firstOrNull { it.taskInfo.id == target.taskId }
        assertTrue("display task not found", task != null)
        val base = task!!.taskInfo.baseIntent
        assertNull(base.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT))
        assertFalse(
          "importer-owned task remains",
          manager.appTasks.any { it.taskInfo.baseIntent.component?.className == ImportActivity::class.java.name },
        )
      }
    } finally {
      activity?.let { instrumentation.runOnMainSync { it.finish() } }
      instrumentation.removeMonitor(monitor)
    }
  }

  @Test fun importFromVisibleActivityPreservesCallerTask() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val selectedText = "synthetic-caller-canary-618"
    launch().use { caller ->
      var callerActivity: HardenedActivity? = null
      var callerTaskId = -1
      caller.onActivity { activity ->
        callerActivity = activity
        callerTaskId = activity.taskId
        activity.startActivity(
          Intent(activity, ImportActivity::class.java)
            .setAction(Intent.ACTION_PROCESS_TEXT)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_PROCESS_TEXT, selectedText),
        )
      }

      // A class-based monitor can report the already visible caller before import completes.
      var display: HardenedActivity? = null
      val deadline = SystemClock.elapsedRealtime() + 15_000
      try {
        while (display == null && SystemClock.elapsedRealtime() < deadline) {
          instrumentation.runOnMainSync {
            display =
              ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<HardenedActivity>()
                .firstOrNull { ViewModelProvider(it)[SensitiveSession::class.java].input == selectedText }
          }
          if (display == null) SystemClock.sleep(50)
        }
        assertTrue("the selected text did not reach the resumed display", display != null)
        instrumentation.runOnMainSync {
          val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
          assertTrue("caller activity was finished", callerActivity?.isFinishing == false)
          assertTrue("caller task was removed", manager.appTasks.any { it.taskInfo.id == callerTaskId })
        }
      } finally {
        display?.takeIf { it !== callerActivity }?.let { instrumentation.runOnMainSync { it.finish() } }
      }
    }
  }
}
