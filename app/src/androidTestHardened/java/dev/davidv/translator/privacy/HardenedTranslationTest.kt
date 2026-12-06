package dev.davidv.translator.privacy

import android.content.Context
import android.content.Intent
import android.widget.Button
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.davidv.translator.models.HardenedModels
import dev.davidv.translator.models.ModelGenerationStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Uses the bundled approved bytes and the application's verified private model importer. */
@RunWith(AndroidJUnit4::class)
class HardenedTranslationTest {
  private val app: Context = ApplicationProvider.getApplicationContext()
  private val pack = "mozilla-base-memory-es-en"
  private val engine = "slimt-intgemm-alpha-v1"
  private lateinit var models: HardenedModels

  @Before fun clearModel() {
    models = HardenedModels(app)
    models.remove(pack)
  }

  @After fun removeModel() {
    models.remove(pack)
  }

  private fun resourceId(
    name: String,
    type: String,
  ): Int {
    val id = app.resources.getIdentifier(name, type, app.packageName)
    check(id != 0) { "Required resource is missing from the optimized app: $type/$name" }
    return id
  }

  private fun installApprovedFixture() {
    val assets = InstrumentationRegistry.getInstrumentation().context.assets
    val root = File(app.noBackupFilesDir.canonicalFile, "model-imports").apply { mkdirs() }
    val names = mapOf("model" to "model.esen.intgemm.alphas.bin", "vocabulary" to "vocab.esen.spm", "shortlist" to "lex.50.50.esen.s2t.bin")
    val files =
      names.mapValues {
          (role, name) ->
        File(root, role).also { file -> assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } } }
      }
    try {
      models.activate(models.copyLegacy(pack, files) { false }, engine, { action -> action() }, { false })
    } finally {
      files.values.forEach { it.delete() }
    }
  }

  private fun launch(text: String): ActivityScenario<HardenedActivity> {
    val token = PendingImport.put(text)
    return ActivityScenario.launch(Intent(app, HardenedActivity::class.java).putExtra(HardenedActivity.EXTRA_TOKEN, token))
  }

  private fun awaitState(
    scenario: ActivityScenario<HardenedActivity>,
    retryAfterDrain: Boolean = false,
    condition: (HardenedActivity) -> Boolean,
  ) {
    val until = android.os.SystemClock.elapsedRealtime() + 35_000
    while (android.os.SystemClock.elapsedRealtime() < until) {
      var done = false
      scenario.onActivity {
        done = condition(it)
        if (retryAfterDrain && !done && it.findViewById<TextView>(resourceId("hardened_status", "id")).text.toString() == app.getString(resourceId("hardened_failed", "string"))) {
          it.findViewById<Button>(resourceId("hardened_translate", "id")).performClick()
        }
      }
      if (done) return
      Thread.sleep(100)
    }
    fail("translation state did not arrive before deadline")
  }

  private fun liveLeasePaths(): Set<String> =
    synchronized(ModelGenerationStore) {
      val field = ModelGenerationStore::class.java.getDeclaredField("leases").apply { isAccessible = true }
      @Suppress("UNCHECKED_CAST")
      (field.get(null) as Map<String, Int>).keys.toSet()
    }

  private fun clickTranslate(scenario: ActivityScenario<HardenedActivity>) {
    val translate = resourceId("hardened_translate", "id")
    awaitState(scenario) { it.findViewById<Button>(translate).isEnabled }
    scenario.onActivity { it.findViewById<Button>(translate).performClick() }
  }

  @Test fun missingModelDoesNotPresentAnAvailableDirection() {
    launch("Hola mundo.").use { scenario ->
      awaitState(scenario) {
        it.findViewById<TextView>(resourceId("hardened_status", "id")).text.toString() == app.getString(resourceId("hardened_missing_model", "string"))
      }
      scenario.onActivity {
        assertFalse(it.findViewById<Button>(resourceId("hardened_translate", "id")).isEnabled)
        assertEquals(android.view.View.GONE, it.findViewById<TextView>(resourceId("hardened_model_direction", "id")).visibility)
        assertEquals("", it.findViewById<TextView>(resourceId("hardened_output", "id")).text.toString())
      }
    }
  }

  @Test fun decliningPreviewDoesNotStartTranslation() {
    installApprovedFixture()
    launch("Hola mundo.").use { scenario ->
      Thread.sleep(1_000)
      scenario.onActivity { activity ->
        val session = ViewModelProvider(activity)[SensitiveSession::class.java]
        val field = SensitiveSession::class.java.getDeclaredField("request").apply { isAccessible = true }
        assertNull(field.get(session))
        assertFalse(session.busy)
        assertEquals("", activity.findViewById<TextView>(resourceId("hardened_output", "id")).text.toString())
      }
    }
  }

  @Test fun approvedModelTranslatesAfterActionAndRecreatesGateway() {
    installApprovedFixture()
    repeat(2) { attempt ->
      launch("Hola mundo.").use { scenario ->
        scenario.onActivity { activity ->
          assertEquals("", activity.findViewById<TextView>(resourceId("hardened_output", "id")).text.toString())
        }
        clickTranslate(scenario)
        awaitState(
          scenario,
          retryAfterDrain = attempt > 0,
        ) { it.findViewById<TextView>(resourceId("hardened_output", "id")).text.isNotEmpty() }
        scenario.onActivity { activity ->
          val output = activity.findViewById<TextView>(resourceId("hardened_output", "id")).text.toString()
          assertTrue(output.contains("hello", ignoreCase = true))
          assertNull(activity.intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT))
        }
      }
    }
  }

  @Test fun backgroundCancelsAndDoesNotDeliverStaleResult() {
    installApprovedFixture()
    launch("Hola mundo. ".repeat(400)).use { scenario ->
      clickTranslate(scenario)
      awaitState(scenario) { activity ->
        val session = ViewModelProvider(activity)[SensitiveSession::class.java]
        val field = SensitiveSession::class.java.getDeclaredField("request").apply { isAccessible = true }
        field.get(session) != null
      }
      val leaseDeadline = android.os.SystemClock.elapsedRealtime() + 30_000
      while (liveLeasePaths().isEmpty() && android.os.SystemClock.elapsedRealtime() < leaseDeadline) Thread.sleep(50)
      assertTrue("the real request did not acquire a model lease", liveLeasePaths().isNotEmpty())
      val leasedPath =
        synchronized(ModelGenerationStore) {
          val path = liveLeasePaths().singleOrNull() ?: throw AssertionError("lease drained before removal could be observed")
          models.remove(pack)
          assertTrue("removal deleted a live generation", File(path).isDirectory)
          path
        }
      scenario.moveToState(Lifecycle.State.CREATED)
      val drainDeadline = android.os.SystemClock.elapsedRealtime() + 60_000
      while (liveLeasePaths().isNotEmpty() && android.os.SystemClock.elapsedRealtime() < drainDeadline) Thread.sleep(50)
      assertTrue("native request did not drain", liveLeasePaths().isEmpty())
      assertFalse("drained generation was not collected", File(leasedPath).exists())
      Thread.sleep(2_000)
      scenario.moveToState(Lifecycle.State.RESUMED)
      // Observe beyond the scheduler's full deadline for a late result.
      Thread.sleep(31_000)
      scenario.onActivity {
          activity ->
        assertEquals("", activity.findViewById<TextView>(resourceId("hardened_output", "id")).text.toString())
      }
    }
  }

  @Test fun pauseWithoutStopCancelsAdmittedRequest() {
    installApprovedFixture()
    launch("Hola mundo. ".repeat(400)).use { scenario ->
      clickTranslate(scenario)
      awaitState(scenario) { activity ->
        val session = ViewModelProvider(activity)[SensitiveSession::class.java]
        val field = SensitiveSession::class.java.getDeclaredField("request").apply { isAccessible = true }
        field.get(session) != null
      }
      scenario.moveToState(Lifecycle.State.STARTED)
      scenario.moveToState(Lifecycle.State.RESUMED)
      Thread.sleep(31_000)
      scenario.onActivity { assertEquals("", it.findViewById<TextView>(resourceId("hardened_output", "id")).text.toString()) }
    }
  }

  @Test fun outputIsDisplayedAsLiteralTextWithoutLinks() {
    launch("Hola mundo.").use { scenario ->
      scenario.onActivity { activity ->
        val literal = "<a href='https://example.invalid'>hello</a>"
        val session = ViewModelProvider(activity)[SensitiveSession::class.java]
        session.output = literal
        session.changed?.invoke()
        val output = activity.findViewById<TextView>(resourceId("hardened_output", "id"))
        assertEquals(literal, output.text.toString())
        assertEquals(0, output.autoLinkMask)
        assertTrue(output.urls.isEmpty())
      }
    }
  }
}
