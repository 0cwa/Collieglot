package dev.davidv.translator.models

import dev.davidv.translator.gateway.TranslationError
import dev.davidv.translator.gateway.VerifiedLanguageSnapshot
import dev.davidv.translator.scheduler.Admission
import dev.davidv.translator.scheduler.BoundedTranslationScheduler
import dev.davidv.translator.scheduler.Outcome
import dev.davidv.translator.scheduler.SelectedModelUnavailable
import dev.davidv.translator.scheduler.SessionOpening
import dev.davidv.translator.scheduler.TranslationEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class GatewayGenerationTest {
  private class Snapshot(val selection: ModelGenerationStore.Selection) : VerifiedLanguageSnapshot {
    override fun supports(
      source: String?,
      target: String,
    ) = source == "es" && target == "en"
  }

  @Test fun queuedSelectionDoesNotUseReplacementGeneration() {
    val root = kotlin.io.path.createTempDirectory("gateway-queued-generation").toFile()
    val store = File(root, "store")
    val data = "fixture".toByteArray()
    val fixture = ModelQuarantineTest()
    val wire = fixture.gzip(data)
    val policy = fixture.policy(wire, data)
    val id = "mozilla-base-memory-es-en"
    val digest = "a".repeat(64)
    val engine = policy.resolve(id).engine

    fun stage() =
      ModelQuarantine(File(root, "quarantine"), usableSpace = { Long.MAX_VALUE })
        .acquire(policy, id, ModelSource { _, _ -> ByteArrayInputStream(wire) })
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val finished = CountDownLatch(1)
    val result = AtomicReference<Outcome>()
    val scheduler =
      BoundedTranslationScheduler(
        TranslationEngine { text, _, _, snapshot ->
          if (text == "hold") {
            entered.countDown()
            release.await()
            "done"
          } else {
            val selected = (snapshot as Snapshot).selection
            val lease =
              ModelGenerationStore.leaseExpected(store, id, policy, digest, engine, selected) { false }
                ?: throw SelectedModelUnavailable()
            lease.use { "unexpected" }
          }
        },
      )
    try {
      ModelGenerationStore.activate(store, stage(), policy, digest, engine)
      val selection = Snapshot(ModelGenerationStore.selection(store)!!)
      val session = (scheduler.openSession() as SessionOpening.Opened).session
      assertTrue(scheduler.submit(session, "hold", "es", "en", selection) {} is Admission.Accepted)
      assertTrue(entered.await(5, TimeUnit.SECONDS))
      assertTrue(
        scheduler.submit(session, "queued", "es", "en", selection) {
          result.set(it)
          finished.countDown()
        } is Admission.Accepted,
      )
      ModelGenerationStore.activate(store, stage(), policy, digest, engine)
      release.countDown()
      assertTrue(finished.await(5, TimeUnit.SECONDS))
      assertEquals(TranslationError.MODEL_NOT_INSTALLED, (result.get() as Outcome.Failure).error)
    } finally {
      release.countDown()
      scheduler.close()
      root.deleteRecursively()
    }
  }
}
