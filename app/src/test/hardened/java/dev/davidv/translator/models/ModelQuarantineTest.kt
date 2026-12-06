package dev.davidv.translator.models

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

class ModelQuarantineTest {
  @Test fun selectedLeaseStopsDuringChunkedVerification() {
    val root = kotlin.io.path.createTempDirectory("generation-hash-cancel").toFile()
    val store = File(root, "store")
    val data = ByteArray(200_000) { (it % 251).toByte() }
    val wire = gzip(data)
    val p = policy(wire, data)
    val id = "mozilla-base-memory-es-en"
    val digest = "a".repeat(64)
    val engine = p.resolve(id).engine
    try {
      val stage =
        ModelQuarantine(File(root, "quarantine"), usableSpace = { Long.MAX_VALUE })
          .acquire(p, id, ModelSource { _, _ -> ByteArrayInputStream(wire) })
      ModelGenerationStore.activate(store, stage, p, digest, engine)
      val selected = ModelGenerationStore.selection(store)!!
      var checks = 0
      val failure =
        runCatching {
          ModelGenerationStore.leaseExpected(
            store,
            id,
            p,
            digest,
            engine,
            selected,
          ) { ++checks >= 4 }
        }.exceptionOrNull()
      assertTrue(failure is java.util.concurrent.CancellationException)
      assertEquals(4, checks)
      ModelGenerationStore.remove(store)
      assertFalse(File(store, selected.generation).exists())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun selectionDoesNotWaitForInstallerAndCancelledLeaseStopsAfterLock() {
    val root = kotlin.io.path.createTempDirectory("generation-lock").toFile()
    val store = File(root, "store")
    val data = "fixture".toByteArray()
    val wire = gzip(data)
    val p = policy(wire, data)
    val id = "mozilla-base-memory-es-en"
    val digest = "a".repeat(64)
    val engine = p.resolve(id).engine

    fun stage() =
      ModelQuarantine(File(root, "quarantine"), usableSpace = { Long.MAX_VALUE })
        .acquire(p, id, ModelSource { _, _ -> ByteArrayInputStream(wire) })
    val entered = java.util.concurrent.CountDownLatch(1)
    val release = java.util.concurrent.CountDownLatch(1)
    val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
    try {
      ModelGenerationStore.activate(store, stage(), p, digest, engine)
      val first = ModelGenerationStore.selection(store)!!
      val next = stage()
      ModelGenerationStore.publishFault = {
        if (it == "record") {
          entered.countDown()
          release.await()
        }
      }
      val installing = executor.submit { ModelGenerationStore.activate(store, next, p, digest, engine) }
      assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
      assertEquals(
        first,
        executor.submit<ModelGenerationStore.Selection?> {
          ModelGenerationStore.selection(store)
        }.get(5, java.util.concurrent.TimeUnit.SECONDS),
      )
      val waiting =
        executor.submit<Boolean> {
          runCatching { ModelGenerationStore.leaseExpected(store, id, p, digest, engine, first) { true } }
            .exceptionOrNull() is java.util.concurrent.CancellationException
        }
      release.countDown()
      installing.get(5, java.util.concurrent.TimeUnit.SECONDS)
      assertTrue(waiting.get(5, java.util.concurrent.TimeUnit.SECONDS))
    } finally {
      release.countDown()
      executor.shutdownNow()
      ModelGenerationStore.publishFault = {}
      root.deleteRecursively()
    }
  }

  @Test fun selectedGenerationCannotChangeBeforeLeaseAndOldLeaseSurvives() {
    val root = kotlin.io.path.createTempDirectory("generation-selection").toFile()
    val store = File(root, "store")
    val data = "fixture".toByteArray()
    val wire = gzip(data)
    val p = policy(wire, data)
    val id = "mozilla-base-memory-es-en"
    val digest = "a".repeat(64)
    val engine = p.resolve(id).engine

    fun stage() =
      ModelQuarantine(File(root, "quarantine"), usableSpace = { Long.MAX_VALUE })
        .acquire(p, id, ModelSource { _, _ -> ByteArrayInputStream(wire) })
    try {
      ModelGenerationStore.activate(store, stage(), p, digest, engine)
      val first = ModelGenerationStore.selection(store)!!
      val old = ModelGenerationStore.leaseExpected(store, id, p, digest, engine, first) { false }!!
      ModelGenerationStore.activate(store, stage(), p, digest, engine)
      val second = ModelGenerationStore.selection(store)!!
      assertNotEquals(first, second)
      assertNull(ModelGenerationStore.leaseExpected(store, id, p, digest, engine, first) { false })
      assertArrayEquals(data, old.file("model").readBytes())
      assertTrue(ModelGenerationStore.rollback(store, id, p, digest, engine))
      assertEquals(first, ModelGenerationStore.selection(store))
      ModelGenerationStore.remove(store)
      assertNull(ModelGenerationStore.selection(store))
      assertArrayEquals(data, old.file("model").readBytes())
      old.close()
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun startupSeedsSelectionFromExistingRecord() {
    val root = kotlin.io.path.createTempDirectory("generation-restart").toFile()
    val firstRoot = File(root, "first")
    val restartedRoot = File(root, "restarted")
    val data = "fixture".toByteArray()
    val wire = gzip(data)
    val p = policy(wire, data)
    val id = "mozilla-base-memory-es-en"
    val digest = "a".repeat(64)
    val engine = p.resolve(id).engine
    try {
      val stage =
        ModelQuarantine(File(root, "quarantine"), usableSpace = { Long.MAX_VALUE })
          .acquire(p, id, ModelSource { _, _ -> ByteArrayInputStream(wire) })
      ModelGenerationStore.activate(firstRoot, stage, p, digest, engine)
      val before = ModelGenerationStore.selection(firstRoot)!!
      assertTrue(firstRoot.renameTo(restartedRoot))
      assertNull(ModelGenerationStore.selection(restartedRoot))
      ModelGenerationStore.startup(restartedRoot)
      assertEquals(before, ModelGenerationStore.selection(restartedRoot))
      ModelGenerationStore.leaseExpected(restartedRoot, id, p, digest, engine, before) { false }!!.close()
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun automaticCollectionAndCleanupFailureAreSeparateFromCommit() {
    val root = kotlin.io.path.createTempDirectory("generation-gc").toFile()
    val store = File(root, "store").apply { mkdir() }
    val orphan = File(store, "pending-abandoned").apply { mkdir() }
    val data = "fixture".toByteArray()
    val wire = gzip(data)
    val p = policy(wire, data)
    val id = "mozilla-base-memory-es-en"
    val digest = "a".repeat(64)
    val engine = p.resolve(id).engine

    fun stage() =
      ModelQuarantine(File(root, "quarantine"), usableSpace = { Long.MAX_VALUE })
        .acquire(p, id, ModelSource { _, _ -> ByteArrayInputStream(wire) })
    try {
      ModelGenerationStore.startup(store)
      assertFalse(orphan.exists())
      ModelGenerationStore.activate(store, stage(), p, digest, engine)
      val lease = ModelGenerationStore.lease(store, id, p, digest, engine)!!
      val path = lease.file("model")
      ModelGenerationStore.listDirectory = { null }
      ModelGenerationStore.remove(store)
      assertNotNull(ModelGenerationStore.takeCleanupError(store))
      assertTrue(path.exists())
      lease.close()
      assertNotNull(ModelGenerationStore.takeCleanupError(store))
      ModelGenerationStore.listDirectory = { it.listFiles() }
      ModelGenerationStore.collect(store)
      assertFalse(path.exists())
      ModelGenerationStore.listDirectory = { null }
      assertTrue(runCatching { ModelGenerationStore.collect(store) }.exceptionOrNull() is java.io.IOException)
    } finally {
      ModelGenerationStore.listDirectory = { it.listFiles() }
      root.deleteRecursively()
    }
  }

  @Test fun repairKeepsIntactRetainedAndCancellationKeepsSelection() {
    val root = kotlin.io.path.createTempDirectory("generation-repair").toFile()
    val store = File(root, "store")
    val data = "fixture".toByteArray()
    val wire = gzip(data)
    val p = policy(wire, data)
    val id = "mozilla-base-memory-es-en"
    val digest = "a".repeat(64)
    val engine = p.resolve(id).engine

    fun stage() =
      ModelQuarantine(File(root, "quarantine"), usableSpace = { Long.MAX_VALUE })
        .acquire(p, id, ModelSource { _, _ -> ByteArrayInputStream(wire) })
    try {
      ModelGenerationStore.activate(store, stage(), p, digest, engine)
      val first = ModelGenerationStore.lease(store, id, p, digest, engine)!!
      val firstPath = first.file("model").parent
      ModelGenerationStore.activate(store, stage(), p, digest, engine)
      val damaged = ModelGenerationStore.lease(store, id, p, digest, engine)!!
      damaged.file("model").writeText("broken!")
      ModelGenerationStore.activate(store, stage(), p, digest, engine)
      val selected = ModelGenerationStore.lease(store, id, p, digest, engine)!!
      val selectedPath = selected.file("model").parent
      var cancel = false
      ModelGenerationStore.publishFault = { if (it == "record") cancel = true }
      assertTrue(
        runCatching {
          ModelGenerationStore.activate(store, stage(), p, digest, engine) {
            cancel
          }
        }.exceptionOrNull() is java.util.concurrent.CancellationException,
      )
      ModelGenerationStore.publishFault = {}
      assertEquals(selectedPath, ModelGenerationStore.lease(store, id, p, digest, engine)!!.use { it.file("model").parent })
      val attempt = dev.davidv.translator.ui.SetupAttempt()
      ModelGenerationStore.publishFault = { if (it == "record") attempt.withdraw() }
      assertTrue(
        runCatching {
          ModelGenerationStore.activate(store, stage(), p, digest, engine, commit = attempt::commit) { attempt.isWithdrawn() }
        }.exceptionOrNull() is java.util.concurrent.CancellationException,
      )
      ModelGenerationStore.publishFault = {}
      assertEquals(selectedPath, ModelGenerationStore.lease(store, id, p, digest, engine)!!.use { it.file("model").parent })
      assertTrue(ModelGenerationStore.rollback(store, id, p, digest, engine))
      assertEquals(firstPath, ModelGenerationStore.lease(store, id, p, digest, engine)!!.use { it.file("model").parent })
      assertTrue(first.file("model").exists())
      first.close()
      damaged.close()
      selected.close()
    } finally {
      ModelGenerationStore.publishFault = {}
      root.deleteRecursively()
    }
  }

  @Test fun startupDoesNotFollowLinkedSubtree() {
    val root = kotlin.io.path.createTempDirectory("quarantine-link").toFile()
    try {
      val outside = File(root, "outside").apply { mkdir() }
      val sentinel = File(outside, "sentinel").apply { writeText("kept") }
      val quarantine = File(root, "quarantine").apply { mkdir() }
      val abandoned = File(quarantine, "pack-00000000-0000-0000-0000-000000000000").apply { mkdir() }
      java.nio.file.Files.createSymbolicLink(File(abandoned, "link").toPath(), outside.toPath())
      QuarantineStartup.prepare(quarantine)
      assertEquals("kept", sentinel.readText())
      assertFalse(abandoned.exists())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun failedUpdatePreservesSelectedAndRetainedChoices() {
    val data = "fixture".toByteArray()
    val wire = gzip(data)
    val root = kotlin.io.path.createTempDirectory("generation-atomic").toFile()
    val store = File(root, "store")
    val p = policy(wire, data)
    val id = "mozilla-base-memory-es-en"
    val digest = "a".repeat(64)
    val engine = p.resolve(id).engine

    fun stage() =
      ModelQuarantine(File(root, "quarantine"), usableSpace = { Long.MAX_VALUE })
        .acquire(p, id, ModelSource { _, _ -> ByteArrayInputStream(wire) })
    try {
      ModelGenerationStore.activate(store, stage(), p, digest, engine)
      val first = ModelGenerationStore.lease(store, id, p, digest, engine)!!.use { it.file("model").parent }
      ModelGenerationStore.activate(store, stage(), p, digest, engine)
      val second = ModelGenerationStore.lease(store, id, p, digest, engine)!!.use { it.file("model").parent }
      ModelGenerationStore.publishFault = { if (it == "record") throw java.io.IOException("injected") }
      assertTrue(runCatching { ModelGenerationStore.activate(store, stage(), p, digest, engine) }.isFailure)
      ModelGenerationStore.publishFault = {}
      ModelGenerationStore.collect(store)
      assertEquals(second, ModelGenerationStore.lease(store, id, p, digest, engine)!!.use { it.file("model").parent })
      val revoked = ModelPolicy.parseBundled("{\"version\":1,\"packs\":[]}")
      assertFalse(ModelGenerationStore.rollback(store, id, revoked, digest, engine))
      assertFalse(ModelGenerationStore.rollback(store, id, p, digest, "incompatible"))
      assertTrue(ModelGenerationStore.rollback(store, id, p, digest, engine))
      assertEquals(first, ModelGenerationStore.lease(store, id, p, digest, engine)!!.use { it.file("model").parent })
    } finally {
      ModelGenerationStore.publishFault = {}
      root.deleteRecursively()
    }
  }

  @Test fun startupCleansAbandonedButPreservesLiveStage() {
    val root = kotlin.io.path.createTempDirectory("quarantine-startup").toFile()
    val quarantine = File(root, "quarantine").apply { mkdir() }
    val abandoned = File(quarantine, "pack-00000000-0000-0000-0000-000000000000").apply { mkdir() }
    val data = "fixture".toByteArray()
    val wire = gzip(data)
    val p = policy(wire, data)
    try {
      val q = ModelQuarantine(quarantine, usableSpace = { Long.MAX_VALUE })
      val live = q.acquire(p, "mozilla-base-memory-es-en", ModelSource { _, _ -> ByteArrayInputStream(wire) })
      assertFalse(abandoned.exists())
      q.acquire(p, "mozilla-base-memory-es-en", ModelSource { _, _ -> ByteArrayInputStream(wire) }).close()
      assertArrayEquals(data, live.file("model").readBytes())
      live.close()
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun retainedRecordCanRestoreApprovedGenerationAfterRestartStyleReopen() {
    val data = "fixture".toByteArray()
    val wire = gzip(data)
    val root = kotlin.io.path.createTempDirectory("generation-restart").toFile()
    val store = File(root, "store")
    val p = policy(wire, data)
    val id = "mozilla-base-memory-es-en"
    val digest = "a".repeat(64)
    val engine = p.resolve(id).engine

    fun stage() =
      ModelQuarantine(File(root, "quarantine"), usableSpace = { Long.MAX_VALUE })
        .acquire(p, id, ModelSource { _, _ -> ByteArrayInputStream(wire) })
    try {
      ModelGenerationStore.activate(store, stage(), p, digest, engine)
      val first = ModelGenerationStore.lease(store, id, p, digest, engine)!!
      val path = first.file("model").parent
      first.close()
      ModelGenerationStore.activate(store, stage(), p, digest, engine)
      assertTrue(ModelGenerationStore.rollback(File(store.path), id, p, digest, engine))
      ModelGenerationStore.lease(File(store.path), id, p, digest, engine)!!.use {
        assertEquals(path, it.file("model").parent)
      }
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun repairRollbackAndPublishFailure() {
    val data = "fixture".toByteArray()
    val wire = gzip(data)
    val root = kotlin.io.path.createTempDirectory("generation-recovery").toFile()
    val store = File(root, "store")
    val p = policy(wire, data)
    val id = "mozilla-base-memory-es-en"
    val digest = "a".repeat(64)
    val engine = p.resolve(id).engine

    fun stage() =
      ModelQuarantine(File(root, "quarantine"), usableSpace = { Long.MAX_VALUE })
        .acquire(p, id, ModelSource { _, _ -> ByteArrayInputStream(wire) })
    try {
      ModelGenerationStore.activate(store, stage(), p, digest, engine)
      val old = ModelGenerationStore.lease(store, id, p, digest, engine)!!
      val oldPath = old.file("model")
      oldPath.writeText("broken!")
      ModelGenerationStore.activate(store, stage(), p, digest, engine)
      val repaired = ModelGenerationStore.lease(store, id, p, digest, engine)!!
      assertNotEquals(oldPath.parent, repaired.file("model").parent)
      assertArrayEquals(data, repaired.file("model").readBytes())
      assertFalse(ModelGenerationStore.rollback(store, id, p, digest, engine))
      for (point in listOf("generation", "record")) {
        ModelGenerationStore.publishFault = { if (it == point) throw java.io.IOException(point) }
        assertTrue(runCatching { ModelGenerationStore.activate(store, stage(), p, digest, engine) }.isFailure)
        ModelGenerationStore.publishFault = {}
        ModelGenerationStore.lease(store, id, p, digest, engine)!!.close()
      }
      assertFalse(ModelGenerationStore.rollback(store, id, p, "b".repeat(64), engine))
      assertFalse(ModelGenerationStore.rollback(store, id, p, digest, "incompatible"))
      old.close()
      repaired.close()
    } finally {
      ModelGenerationStore.publishFault = {}
      root.deleteRecursively()
    }
  }

  @Test fun activationRetainsLeaseUntilClosed() {
    val data = "fixture".toByteArray()
    val wire = gzip(data)
    val root = kotlin.io.path.createTempDirectory("generation-test").toFile()
    try {
      val p = policy(wire, data)
      val stage =
        ModelQuarantine(File(root, "quarantine"), usableSpace = { Long.MAX_VALUE })
          .acquire(p, "mozilla-base-memory-es-en", ModelSource { _, _ -> ByteArrayInputStream(wire) })
      val store = File(root, "store")
      val digest = "a".repeat(64)
      val engine = p.resolve(stage.pack.id).engine
      ModelGenerationStore.activate(store, stage, p, digest, engine)
      stage.close()
      val lease = ModelGenerationStore.lease(store, stage.pack.id, p, digest, engine)!!
      val model = lease.file("model")
      assertArrayEquals(data, model.readBytes())
      assertNull(ModelGenerationStore.lease(store, stage.pack.id, p, "b".repeat(64), engine))
      assertNull(ModelGenerationStore.lease(store, "wrong-pack", p, digest, engine))
      ModelGenerationStore.remove(store)
      ModelGenerationStore.collect(store)
      assertTrue(model.exists())
      lease.close()
      ModelGenerationStore.collect(store)
      assertFalse(model.exists())
    } finally {
      root.deleteRecursively()
    }
  }

  private fun hash(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it.toInt() and 255) }

  internal fun gzip(b: ByteArray) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(b) } }.toByteArray()

  internal fun policy(
    wire: ByteArray,
    installed: ByteArray,
    encoding: String = "gzip",
    twoPacks: Boolean = false,
  ): ModelPolicy {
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
      .replace("\"encoding\": \"gzip\"", "\"encoding\": \"$encoding\"")
      .replace(
        "54247f1e057180bca1d404dfd5c12836f65bc96cef7af98e59e55acb8bd093b1",
        hash(wire),
      ).replace("23288494", wire.size.toString())
      .replace(
        "4aed7734152ae0045d1a69ae49c86cfda18f53c61f90e95e1d1de1c7c7c3b033",
        hash(installed),
      ).replace("31561787", installed.size.toString())
    val start = original.indexOf("      \"assets\": [")
    val end = original.indexOf("\n      ]", start)
    val first =
      original.substring(original.indexOf("    {"), start) + "      \"assets\": [" +
        listOf(asset("model-one", "model"), asset("model-two", "shortlist"), asset("model-three", "vocabulary")).joinToString(",") + original.substring(end, original.indexOf("\n    }", end) + 6)
    val packs =
      if (twoPacks) {
        "$first,${first.replace("base-memory-es-en", "base-memory-fr-en")
          .replace("\"source\": \"es\"", "\"source\": \"fr\"").replace("\"id\": \"model-", "\"id\": \"fr-model-")}"
      } else {
        first
      }
    return ModelPolicy.parseBundled("{\"version\":1,\"packs\":[$packs]}")
  }

  private fun runCase(
    expectedWire: ByteArray,
    installed: ByteArray,
    supplied: ByteArray,
    encoding: String = "gzip",
    space: Long = Long.MAX_VALUE,
    cancel: Boolean = false,
    success: Boolean = false,
  ) {
    val root = kotlin.io.path.createTempDirectory("quarantine-test").toFile()
    try {
      val active = File(root, "active").apply { mkdir() }
      File(active, "sentinel").writeText("good")
      val policy = policy(expectedWire, installed, encoding)
      val result =
        runCatching {
          ModelQuarantine(root, { cancel }, { space }).acquire(
            policy,
            "mozilla-base-memory-es-en",
            ModelSource {
                _,
                _,
              ->
              ByteArrayInputStream(supplied)
            },
          )
        }
      assertEquals(success, result.isSuccess)
      if (success) {
        result.getOrThrow().use { pack -> assertArrayEquals(installed, pack.file("model").readBytes()) }
      }
      assertEquals("good", File(active, "sentinel").readText())
      assertEquals(listOf("active"), root.list()!!.sorted())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun sourceClosePastDeadlineRejectsAndCleansAttempt() {
    val data = "fixture".toByteArray()
    val wire = gzip(data)
    val root = kotlin.io.path.createTempDirectory("close-deadline").toFile()
    var clock = 0L
    try {
      val active = File(root, "active").apply { mkdir() }
      File(active, "sentinel").writeText("good")
      val source =
        ModelSource { _, deadline ->
          object : ByteArrayInputStream(wire) {
            override fun close() {
              clock = deadline
            }
          }
        }
      val outcome =
        runCatching {
          ModelQuarantine(
            root,
            usableSpace = { Long.MAX_VALUE },
            now = { clock },
          ).acquire(policy(wire, data), "mozilla-base-memory-es-en", source)
        }
      assertTrue(outcome.exceptionOrNull() is java.io.IOException)
      assertEquals("good", File(active, "sentinel").readText())
      assertEquals(listOf("active"), root.list()!!.sorted())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun failedCleanupIsSuppressedOnOriginalFailure() {
    val data = "fixture".toByteArray()
    val wire = gzip(data)
    val root = kotlin.io.path.createTempDirectory("failed-cleanup").toFile()
    try {
      val original = java.io.IOException("source failure")
      val q = ModelQuarantine(root, usableSpace = { Long.MAX_VALUE }, remove = { false })
      val error =
        runCatching {
          q.acquire(
            policy(wire, data),
            "mozilla-base-memory-es-en",
            ModelSource {
                _,
                _,
              ->
              throw original
            },
          )
        }.exceptionOrNull()
      assertSame(original, error)
      assertEquals(1, error!!.suppressed.size)
      assertTrue(error.suppressed[0] is java.io.IOException)
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun transportAbortCleansAttemptAndPreservesActive() {
    val data = "fixture".toByteArray()
    val wire = gzip(data)
    val root = kotlin.io.path.createTempDirectory("transport-abort").toFile()
    var disconnected = false
    try {
      val active = File(root, "active").apply { mkdir() }
      File(active, "sentinel").writeText("good")
      val source =
        HttpsModelSource(connect = { uri ->
          object : FakeHttps(uri.toURL(), 200) {
            override fun disconnect() {
              disconnected = true
            }

            override fun getInputStream(): java.io.InputStream =
              object : java.io.InputStream() {
                var first = true

                override fun read(): Int = throw java.net.SocketTimeoutException("stalled")

                override fun read(
                  b: ByteArray,
                  off: Int,
                  len: Int,
                ): Int {
                  if (!first) throw java.net.SocketTimeoutException("stalled")
                  first = false
                  val n = minOf(3, len, wire.size)
                  wire.copyInto(b, off, 0, n)
                  return n
                }
              }
          }
        })
      val outcome =
        runCatching {
          ModelQuarantine(
            root,
            usableSpace = { Long.MAX_VALUE },
          ).acquire(policy(wire, data), "mozilla-base-memory-es-en", source)
        }
      assertTrue(outcome.exceptionOrNull() is java.net.SocketTimeoutException)
      assertTrue(disconnected)
      assertEquals("good", File(active, "sentinel").readText())
      assertEquals(listOf("active"), root.list()!!.sorted())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun representationsAndCleanup() {
    val data = "small fixture".toByteArray()
    val gz = gzip(data)
    runCase(gz, data, gz, success = true)
    runCase(data, data, data, encoding = "raw", success = true)
  }

  @Test fun rejectsCorruptionAndLengthsBeforeDecoding() {
    val data = "fixture".toByteArray()
    val gz = gzip(data)
    runCase(gz, data, ByteArray(gz.size) { 42 })
    runCase(gz, data, gz.copyOf(gz.size - 1))
    runCase(gz, data, gz + byteArrayOf(0))
    runCase(ByteArray(20) { 42 }, data, ByteArray(20) { 42 })
  }

  @Test fun rejectsDecodedMismatchAndExpansion() {
    val data = "fixture".toByteArray()
    val gz = gzip(data)
    runCase(gz, "wrong!!".toByteArray(), gz)
    runCase(gz, byteArrayOf(1), gz)
  }

  @Test fun legacyRequiresExactInstalledBytes() {
    val data = "fixture".toByteArray()
    val gz = gzip(data)
    val root = kotlin.io.path.createTempDirectory("legacy-test").toFile()
    try {
      val q = ModelQuarantine(root, usableSpace = { Long.MAX_VALUE })
      val p = policy(gz, data)
      q.acquire(
        p,
        "mozilla-base-memory-es-en",
        ModelSource {
            _,
            _,
          ->
          ByteArrayInputStream(data)
        },
        ModelRepresentation.INSTALLED_LEGACY,
      ).use {
        assertArrayEquals(data, it.file("model").readBytes())
      }
      assertTrue(
        runCatching {
          q.acquire(
            p,
            "mozilla-base-memory-es-en",
            ModelSource {
                _,
                _,
              ->
              ByteArrayInputStream(gz)
            },
            ModelRepresentation.INSTALLED_LEGACY,
          )
        }.isFailure,
      )
      assertTrue(root.list()!!.isEmpty())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun cancellationAfterReadCannotReturnVerifiedPack() {
    val data = "fixture".toByteArray()
    val gz = gzip(data)
    val root = kotlin.io.path.createTempDirectory("cancel-test").toFile()
    try {
      var cancelled = false
      val q = ModelQuarantine(root, { cancelled }, { Long.MAX_VALUE })
      val source =
        ModelSource { _, _ ->
          object : ByteArrayInputStream(gz) {
            override fun read(
              b: ByteArray,
              off: Int,
              len: Int,
            ): Int {
              val n = super.read(b, off, len)
              cancelled = true
              return n
            }
          }
        }
      assertTrue(runCatching { q.acquire(policy(gz, data), "mozilla-base-memory-es-en", source) }.isFailure)
      assertTrue(root.list()!!.isEmpty())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun rejectsLowSpaceAndCancellation() {
    val data = "fixture".toByteArray()
    val gz = gzip(data)
    runCase(gz, data, gz, space = 0)
    runCase(gz, data, gz, cancel = true)
  }
}

private open class FakeHttps(url: java.net.URL, private val code: Int, private val location: String? = null, private val body: ByteArray = byteArrayOf()) : javax.net.ssl.HttpsURLConnection(
  url,
) {
  override fun connect() {}

  override fun disconnect() {}

  override fun usingProxy() = false

  override fun getResponseCode() = code

  override fun getHeaderField(name: String?) = if (name == "Location") location else null

  override fun getInputStream(): java.io.InputStream = ByteArrayInputStream(body)

  override fun getCipherSuite() = "test"

  override fun getLocalCertificates(): Array<java.security.cert.Certificate>? = null

  override fun getServerCertificates(): Array<java.security.cert.Certificate> = emptyArray()
}

class ModelTransportTest {
  private val asset =
    ModelAsset(
      "asset",
      "model",
      "raw",
      "https://storage.googleapis.com/moz-fx-translations-data--303e-prod-translations-data/models/test?generation=1",
      ModelCommitment("0".repeat(64), 1),
      ModelCommitment("0".repeat(64), 1),
    )

  @Test fun rejectsDowngradeAndForeignRedirects() {
    for (target in listOf(
      "http://storage.googleapis.com/moz-fx-translations-data--303e-prod-translations-data/models/test",
      "https://evil.example/test",
      "bad%2fsegment/../approved.bin",
      "https://storage.googleapis.com/moz-fx-translations-data--303e-prod-translations-data/models/%2e%2e/test",
    )) {
      var calls = 0
      val source =
        HttpsModelSource(connect = { uri ->
          calls++
          FakeHttps(uri.toURL(), 302, target)
        })
      assertTrue(runCatching { source.open(asset, System.nanoTime() + 1_000_000_000L) }.isFailure)
      assertEquals(1, calls)
    }
  }

  @Test fun malformedRedirectIsRecoverable() {
    val source = HttpsModelSource(connect = { uri -> FakeHttps(uri.toURL(), 302, "http://[invalid") })
    assertTrue(runCatching { source.open(asset, System.nanoTime() + 1_000_000_000L) }.exceptionOrNull() is java.io.IOException)
  }

  @Test fun rejectsRedirectLoopAndExpiredDeadline() {
    var calls = 0
    val source =
      HttpsModelSource(connect = { uri ->
        calls++
        FakeHttps(uri.toURL(), 302, asset.url)
      })
    assertTrue(runCatching { source.open(asset, System.nanoTime() + 1_000_000_000L) }.isFailure)
    assertEquals(4, calls)
    assertTrue(runCatching { source.open(asset, System.nanoTime() - 1) }.isFailure)
    assertEquals(4, calls)
  }

  @Test fun readTimeoutPropagatesAndStreamCloses() {
    var closed = false
    val source =
      HttpsModelSource(connect = { uri ->
        object : FakeHttps(uri.toURL(), 200) {
          override fun getInputStream(): java.io.InputStream =
            object : java.io.InputStream() {
              override fun read(): Int = throw java.net.SocketTimeoutException("stalled")

              override fun read(
                b: ByteArray,
                off: Int,
                len: Int,
              ): Int = throw java.net.SocketTimeoutException("stalled")

              override fun close() {
                closed = true
              }
            }
        }
      })
    val stream = source.open(asset, System.nanoTime() + 5_000_000_000L)
    assertTrue(runCatching { stream.use { it.read() } }.exceptionOrNull() is java.net.SocketTimeoutException)
    assertTrue(closed)
  }
}

class AcquisitionGateTest {
  @Test fun lateCleanupFailureIsReportedAndSlotReleased() {
    val root = kotlin.io.path.createTempDirectory("late-cleanup").toFile()
    val release = java.util.concurrent.CountDownLatch(1)
    val reported = java.util.concurrent.CountDownLatch(1)
    val gate = AcquisitionGate { reported.countDown() }
    val pack = ModelPack("pack", "es", "en", "engine", emptyList())
    try {
      assertTrue(
        runCatching {
          gate.run(50, { false }) {
            while (release.count > 0) {
              try {
                release.await()
              } catch (_: InterruptedException) {
              }
            }
            QuarantinedPack(root, pack) { false }
          }
        }.exceptionOrNull() is java.io.IOException,
      )
      release.countDown()
      assertTrue(reported.await(2, java.util.concurrent.TimeUnit.SECONDS))
    } finally {
      release.countDown()
      root.deleteRecursively()
    }
  }

  @Test fun cancellationIsSampledOncePerWait() {
    val release = java.util.concurrent.CountDownLatch(1)
    val calls = java.util.concurrent.atomic.AtomicInteger()
    try {
      val error =
        runCatching {
          AcquisitionGate().run(2000, { calls.incrementAndGet() == 1 }) {
            while (release.count > 0) {
              try {
                release.await()
              } catch (_: InterruptedException) {
              }
            }
            throw java.io.IOException("stopped")
          }
        }.exceptionOrNull()
      assertTrue(error is java.util.concurrent.CancellationException)
    } finally {
      release.countDown()
    }
  }

  @Test fun cancellationPreservesPrimaryWhenResultCleanupFails() {
    val root = kotlin.io.path.createTempDirectory("cleanup-error").toFile()
    val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    val pack = ModelPack("pack", "es", "en", "engine", emptyList())
    try {
      val failure =
        runCatching {
          AcquisitionGate().run(2000, { cancelled.get() }) {
            cancelled.set(true)
            QuarantinedPack(root, pack) { false }
          }
        }.exceptionOrNull()
      assertTrue(failure is java.util.concurrent.CancellationException)
      assertEquals(1, failure!!.suppressed.size)
      assertTrue(failure.suppressed[0] is java.io.IOException)
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun throwingCancellationCallbackAbandonsWorker() {
    val root = kotlin.io.path.createTempDirectory("throwing-cancel").toFile()
    val release = java.util.concurrent.CountDownLatch(1)
    val started = java.util.concurrent.CountDownLatch(1)
    val finished = java.util.concurrent.CountDownLatch(1)
    val gate = AcquisitionGate()
    val pack = ModelPack("pack", "es", "en", "engine", emptyList())
    try {
      val error =
        runCatching {
          gate.run(1000, {
            started.await()
            throw IllegalStateException("callback")
          }) {
            started.countDown()
            while (release.count > 0) {
              try {
                release.await()
              } catch (_: InterruptedException) {
              }
            }
            QuarantinedPack(
              File(root, "late").apply {
                mkdir()
                finished.countDown()
              },
              pack,
            )
          }
        }.exceptionOrNull()
      assertTrue(error is IllegalStateException)
      assertTrue(runCatching { gate.run(50, { false }) { error("slot reused") } }.isFailure)
      release.countDown()
      assertTrue(finished.await(2, java.util.concurrent.TimeUnit.SECONDS))
      val deadline = System.nanoTime() + 2_000_000_000L
      while (File(root, "late").exists() && System.nanoTime() < deadline) Thread.yield()
      assertFalse(File(root, "late").exists())
    } finally {
      release.countDown()
      root.deleteRecursively()
    }
  }

  @Test fun cancellationAtCompletionDisposesUnclaimedResult() {
    val root = kotlin.io.path.createTempDirectory("handoff-test").toFile()
    val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    val pack = ModelPack("pack", "es", "en", "engine", emptyList())
    try {
      val outcome =
        runCatching {
          AcquisitionGate().run(2000, { cancelled.get() }) {
            val dir = File(root, "result").apply { mkdir() }
            cancelled.set(true)
            QuarantinedPack(dir, pack)
          }
        }
      assertTrue(outcome.isFailure)
      assertFalse(File(root, "result").exists())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun timeoutKeepsSlotUntilWorkerExitsAndDisposesLateResult() {
    val root = kotlin.io.path.createTempDirectory("gate-test").toFile()
    val entered = java.util.concurrent.CountDownLatch(1)
    val release = java.util.concurrent.CountDownLatch(1)
    val done = java.util.concurrent.CountDownLatch(1)
    val gate = AcquisitionGate()
    val pack = ModelPack("pack", "es", "en", "engine", emptyList())
    try {
      val outcome =
        runCatching {
          gate.run(50, { false }) {
            entered.countDown()
            while (release.count > 0) {
              try {
                release.await()
              } catch (_: InterruptedException) {
              }
            }
            val dir = File(root, "late").apply { mkdir() }
            done.countDown()
            QuarantinedPack(dir, pack)
          }
        }
      assertTrue(outcome.isFailure)
      assertEquals(0, entered.count)
      assertTrue(runCatching { gate.run(50, { false }) { error("must not start") } }.isFailure)
      release.countDown()
      assertTrue(done.await(2, java.util.concurrent.TimeUnit.SECONDS))
      val deadline = System.nanoTime() + 2_000_000_000L
      while (File(root, "late").exists() && System.nanoTime() < deadline) Thread.yield()
      assertFalse(File(root, "late").exists())
    } finally {
      release.countDown()
      root.deleteRecursively()
    }
  }
}
