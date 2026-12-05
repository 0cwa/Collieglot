package dev.davidv.translator.engine

import dev.davidv.translator.models.ModelGenerationStore
import dev.davidv.translator.models.ModelPolicy
import dev.davidv.translator.models.ModelQuarantine
import dev.davidv.translator.models.ModelSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream

class VerifiedEngineTest {
  internal fun fixture(block: (File, ModelGenerationStore.Lease, File) -> Unit) {
    val root = kotlin.io.path.createTempDirectory("verified-engine").toFile()
    val bytes = "fixture".toByteArray()
    val wire = ByteArrayOutputStream().also { GZIPOutputStream(it).use { gz -> gz.write(bytes) } }.toByteArray()

    fun hash(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it.toInt() and 255) }
    val original = File("docs/models/prototype-candidate.json").readText()
    val item =
      Regex(
        "\\{\\s*\"id\": \"mozilla-esen-model\".*?\"provenance\": \"mozilla-archive-e7957fc\"\\s*}",
        RegexOption.DOT_MATCHES_ALL,
      ).find(original)!!.value

    fun asset(
      id: String,
      role: String,
    ) = item.replace("mozilla-esen-model", id).replace("\"role\": \"model\"", "\"role\": \"$role\"")
      .replace(
        "54247f1e057180bca1d404dfd5c12836f65bc96cef7af98e59e55acb8bd093b1",
        hash(wire),
      ).replace("23288494", wire.size.toString())
      .replace(
        "4aed7734152ae0045d1a69ae49c86cfda18f53c61f90e95e1d1de1c7c7c3b033",
        hash(bytes),
      ).replace("31561787", bytes.size.toString())
    val start = original.indexOf("      \"assets\": [")
    val end = original.indexOf("\n      ]", start)
    val policy =
      ModelPolicy.parseBundled(
        original.substring(0, start) + "      \"assets\": [" + listOf(asset("one", "model"), asset("two", "vocabulary"), asset("three", "shortlist")).joinToString(",") + original.substring(end),
      )
    val id = "mozilla-base-memory-es-en"
    val digest = "a".repeat(64)
    val store = File(root, "store")
    try {
      val stage =
        ModelQuarantine(File(root, "quarantine"), usableSpace = { Long.MAX_VALUE }).acquire(
          policy,
          id,
          ModelSource {
              _,
              _,
            ->
            ByteArrayInputStream(wire)
          },
        )
      ModelGenerationStore.activate(store, stage, policy, digest, policy.resolve(id).engine)
      val lease = ModelGenerationStore.lease(store, id, policy, digest, policy.resolve(id).engine)!!
      block(store, lease, lease.file("model"))
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun closeWaitsForActiveAndRestoresInterrupt() =
    fixture { store, lease, model ->
      val entered = CountDownLatch(1)
      val release = CountDownLatch(1)
      val cancelled = AtomicBoolean()
      val destroyed = AtomicBoolean()
      val fake =
        object : VerifiedNativeEngine {
          override fun cancellation() =
            object : NativeCancellation {
              override fun cancel() {
                cancelled.set(true)
              }

              override fun close() {}
            }

          override fun translate(
            text: String,
            cancellation: NativeCancellation,
          ): String? {
            entered.countDown()
            release.await()
            assertTrue(model.exists())
            return text
          }

          override fun destroy() {
            assertTrue(model.exists())
            destroyed.set(true)
          }
        }
      val engine =
        VerifiedEngine.load(
          lease,
          VerifiedNativeLoader { directory ->
            assertEquals(model.parent, directory)
            fake
          },
        )
      val worker = Thread { engine.translate(engine.request(), "hello") }
      worker.start()
      assertTrue(entered.await(2, TimeUnit.SECONDS))
      ModelGenerationStore.remove(store)
      val interrupted = AtomicBoolean()
      val closer =
        Thread {
          Thread.currentThread().interrupt()
          engine.close()
          interrupted.set(Thread.currentThread().isInterrupted)
        }
      closer.start()
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
      while (!cancelled.get() && System.nanoTime() < deadline) Thread.yield()
      assertTrue(cancelled.get())
      assertTrue(model.exists())
      assertFalse(destroyed.get())
      release.countDown()
      worker.join()
      closer.join()
      assertTrue(interrupted.get())
      assertTrue(destroyed.get())
      assertFalse(model.exists())
    }

  @Test fun provenLoadFailureReleasesButUnknownFailureRetains() {
    fixture { store, lease, model ->
      ModelGenerationStore.remove(store)
      val failure =
        runCatching {
          VerifiedEngine.load(
            lease,
            VerifiedNativeLoader {
                _ ->
              throw NativeLoadRejected()
            },
          )
        }.exceptionOrNull() as EngineException
      assertEquals(EngineFailure.LOAD, failure.failure)
      assertFalse(failure.ownershipUncertain)
      assertFalse(model.exists())
    }
    fixture { store, lease, model ->
      ModelGenerationStore.remove(store)
      val failure =
        runCatching {
          VerifiedEngine.load(
            lease,
            VerifiedNativeLoader {
                _ ->
              error("private path")
            },
          )
        }.exceptionOrNull() as EngineException
      assertEquals(EngineFailure.LOAD, failure.failure)
      assertTrue(failure.ownershipUncertain)
      assertTrue(model.exists())
      lease.close()
    }
  }

  @Test fun cancellationBeforeNativeEntryDoesNotAffectNextRequest() =
    fixture { _, lease, _ ->
      val entered = CountDownLatch(1)
      val proceed = CountDownLatch(1)

      class Token : NativeCancellation {
        val cancelled = AtomicBoolean()

        override fun cancel() {
          cancelled.set(true)
        }

        override fun close() {}
      }
      val fake =
        object : VerifiedNativeEngine {
          override fun cancellation() = Token()

          override fun translate(
            text: String,
            cancellation: NativeCancellation,
          ): String? {
            if (text == "first") {
              entered.countDown()
              proceed.await()
            }
            return if ((cancellation as Token).cancelled.get()) null else text
          }

          override fun destroy() {}
        }
      val engine = VerifiedEngine.load(lease, VerifiedNativeLoader { _ -> fake })
      var result: String? = "unset"
      val first = engine.request()
      val worker = Thread { result = engine.translate(first, "first") }
      worker.start()
      assertTrue(entered.await(2, TimeUnit.SECONDS))
      first.cancel()
      proceed.countDown()
      worker.join()
      val second = engine.request()
      first.cancel()
      assertNull(result)
      assertEquals("second", engine.translate(second, "second"))
      val early = engine.request()
      early.cancel()
      assertNull(engine.translate(early, "early"))
      engine.close()
    }

  @Test fun uncertainDestroyRetainsLeaseAndReturnsSafeError() =
    fixture { store, lease, model ->
      val engine =
        VerifiedEngine.load(
          lease,
          VerifiedNativeLoader { _ ->
            object : VerifiedNativeEngine {
              override fun cancellation() =
                object : NativeCancellation {
                  override fun cancel() {}

                  override fun close() {}
                }

              override fun translate(
                text: String,
                cancellation: NativeCancellation,
              ) = text

              override fun destroy() {
                error("secret path")
              }
            }
          },
        )
      ModelGenerationStore.remove(store)
      val error = runCatching { engine.close() }.exceptionOrNull() as EngineException
      assertEquals(EngineFailure.SHUTDOWN, error.failure)
      assertNull(error.message)
      assertNull(error.cause)
      assertTrue(model.exists())
      assertEquals(EngineFailure.SHUTDOWN, (runCatching { engine.close() }.exceptionOrNull() as EngineException).failure)
      lease.close()
    }

  @Test fun closeDrainsAndDestroysWhenCancelThrows() =
    fixture { store, lease, model ->
      val entered = CountDownLatch(1)
      val release = CountDownLatch(1)
      val cancelAttempted = CountDownLatch(1)
      val destroyed = AtomicBoolean()
      val engine =
        VerifiedEngine.load(
          lease,
          VerifiedNativeLoader { _ ->
            object : VerifiedNativeEngine {
              override fun cancellation() =
                object : NativeCancellation {
                  override fun cancel() {
                    cancelAttempted.countDown()
                    error("private")
                  }

                  override fun close() {}
                }

              override fun translate(
                text: String,
                cancellation: NativeCancellation,
              ): String {
                entered.countDown()
                release.await()
                return text
              }

              override fun destroy() {
                destroyed.set(true)
              }
            }
          },
        )
      val worker = Thread { engine.translate(engine.request(), "text") }
      worker.start()
      assertTrue(entered.await(2, TimeUnit.SECONDS))
      ModelGenerationStore.remove(store)
      val closer = Thread { engine.close() }
      closer.start()
      assertTrue(cancelAttempted.await(2, TimeUnit.SECONDS))
      assertTrue(model.exists())
      release.countDown()
      worker.join()
      closer.join()
      assertTrue(destroyed.get())
      assertFalse(model.exists())
    }

  @Test fun tokenReleaseFailureDoesNotPreventEngineShutdown() =
    fixture { store, lease, model ->
      val destroyed = AtomicBoolean()
      val engine =
        VerifiedEngine.load(
          lease,
          VerifiedNativeLoader { _ ->
            object : VerifiedNativeEngine {
              override fun cancellation() =
                object : NativeCancellation {
                  override fun cancel() {}

                  override fun close() {
                    error("private")
                  }
                }

              override fun translate(
                text: String,
                cancellation: NativeCancellation,
              ): String = throw IllegalStateException("private")

              override fun destroy() {
                destroyed.set(true)
              }
            }
          },
        )
      val error = runCatching { engine.translate(engine.request(), "text") }.exceptionOrNull() as EngineException
      assertEquals(EngineFailure.TRANSLATE, error.failure)
      assertNull(error.message)
      assertNull(error.cause)
      ModelGenerationStore.remove(store)
      engine.close()
      assertTrue(destroyed.get())
      assertFalse(model.exists())
    }
}
