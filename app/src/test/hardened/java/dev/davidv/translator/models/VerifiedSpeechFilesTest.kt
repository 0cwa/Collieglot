// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

class VerifiedSpeechFilesTest {
  private class JvmSpeechFs : SpeechFs {
    private val inodes = mutableMapOf<String, Long>()
    private var nextIno = 1L

    override fun isRegularFile(file: File): Boolean =
      file.exists() && Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)

    override fun isRealDirectory(file: File): Boolean =
      file.exists() && Files.isDirectory(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)

    override fun stamp(file: File): VerifiedFileStamp? {
      if (!isRegularFile(file)) return null
      val key = file.canonicalPath
      val ino = inodes.getOrPut(key) { nextIno++ }
      val mtime = Files.getLastModifiedTime(file.toPath()).toMillis()
      return VerifiedFileStamp(dev = 1L, ino = ino, size = file.length(), mtimeSec = mtime / 1000L, mtimeNsec = (mtime % 1000L) * 1_000_000L)
    }

    override fun sameUnderlyingFile(
      src: File,
      dst: File,
    ): Boolean = isRegularFile(src) && isRegularFile(dst) && src.length() == dst.length() && sha256Hex(src) == sha256Hex(dst)

    override fun linkOrCopy(
      src: File,
      dst: File,
      expected: ModelCommitment,
    ): Boolean {
      dst.parentFile?.mkdirs()
      src.copyTo(dst, overwrite = true)
      return true
    }

    override fun atomicMove(
      src: File,
      dst: File,
    ) {
      dst.parentFile?.mkdirs()
      if (dst.exists()) dst.delete()
      if (!src.renameTo(dst)) throw IOException("rename failed")
    }
  }

  private fun gzipBytes(raw: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(raw) }
    return out.toByteArray()
  }

  private fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

  private fun buildPolicy(
    modelRaw: ByteArray,
    vadRaw: ByteArray,
    lidRaw: ByteArray,
  ): Pair<ModelPolicy, Map<String, ByteArray>> {
    val modelGz = gzipBytes(modelRaw)
    val vadGz = gzipBytes(vadRaw)
    val lidGz = gzipBytes(lidRaw)
    val json =
      """
      {
        "version": 1,
        "packs": [],
        "speech": [
          {
            "id": "asr-tinyasr-fr-de",
            "role": "model",
            "installPath": "bin/asr/tinyasr/fr-de.tzf",
            "encoding": "gzip",
            "url": "https://offline-translator.davidv.dev/asr/1/tinyasr/fr-de.tzf.gz",
            "wire": { "sha256": "${sha256(modelGz)}", "length": ${modelGz.size} },
            "installed": { "sha256": "${sha256(modelRaw)}", "length": ${modelRaw.size} },
            "license": "GPL-3.0-or-later",
            "provenance": "dkaraush-tinyasr-39021c5"
          },
          {
            "id": "support-asr-silero-vad",
            "role": "vad",
            "installPath": "bin/asr/silero_vad.onnx",
            "encoding": "gzip",
            "url": "https://offline-translator.davidv.dev/support/1/silero_vad.onnx.gz",
            "wire": { "sha256": "${sha256(vadGz)}", "length": ${vadGz.size} },
            "installed": { "sha256": "${sha256(vadRaw)}", "length": ${vadRaw.size} },
            "license": "MIT",
            "provenance": "dkaraush-tinyasr-39021c5"
          },
          {
            "id": "support-asr-tinylid",
            "role": "languageIdentifier",
            "installPath": "bin/asr/tinylid.bin",
            "encoding": "gzip",
            "url": "https://offline-translator.davidv.dev/support/1/tinylid.bin.gz",
            "wire": { "sha256": "${sha256(lidGz)}", "length": ${lidGz.size} },
            "installed": { "sha256": "${sha256(lidRaw)}", "length": ${lidRaw.size} },
            "license": "GPL-3.0-or-later",
            "provenance": "dkaraush-tinyasr-39021c5"
          }
        ]
      }
      """.trimIndent()
    val policy = ModelPolicy.parseBundled(json)
    return policy to
      mapOf(
        "asr-tinyasr-fr-de" to modelGz,
        "support-asr-silero-vad" to vadGz,
        "support-asr-tinylid" to lidGz,
      )
  }

  @Test fun bundledPolicyParsesAll28SpeechAssets() {
    val policyFile = File("app/src/hardened/assets/model-policy.json")
    val policy = ModelPolicy.parseBundled(policyFile.readText())
    assertEquals(28, policy.approvedSpeech().size)
    assertTrue(policy.resolveSpeech("support-asr-silero-vad") != null)
    assertTrue(policy.resolveSpeech("support-asr-tinylid") != null)
    assertTrue(policy.resolveSpeech("asr-tinyasr-fr-de") != null)
  }

  @Test fun installVerifySyncAndDeleteLifecycle() {
    val root = Files.createTempDirectory("speech-test").toFile()
    try {
      val privateRoot = File(root, "no_backup").apply { mkdirs() }
      val filesDir = File(root, "files").apply { mkdirs() }
      val externalDir = File(root, "external").apply { mkdirs() }

      val modelRaw = "fake-tinyasr-fr-de-payload".repeat(128).toByteArray()
      val vadRaw = "fake-silero-vad-payload".repeat(64).toByteArray()
      val lidRaw = "fake-tinylid-payload".repeat(64).toByteArray()
      val (policy, wireBlobs) = buildPolicy(modelRaw, vadRaw, lidRaw)

      val speech =
        VerifiedSpeechFiles(
          privateRoot = privateRoot,
          privateFilesDir = filesDir,
          policy = policy,
          fs = JvmSpeechFs(),
          sourceFactory = {
            SpeechByteSource { asset, _ -> ByteArrayInputStream(wireBlobs.getValue(asset.id)) }
          },
          usableSpace = { Long.MAX_VALUE / 4 },
        )

      assertTrue(speech.isSpeechTask("asr-tinyasr-fr-de", "bin/asr/tinyasr/fr-de.tzf"))
      assertTrue(speech.isSpeechTask("renamed-pack", "bin/asr/tinyasr/evil.tzf"))
      assertFalse(speech.isSpeechTask("dict-de", "dictionaries/de.dict"))

      // Unapproved packId and path mismatches fail closed.
      try {
        speech.install("asr-unknown", "bin/asr/tinyasr/evil.tzf", filesDir, { false }) { _, _ -> }
        fail("expected unapproved pack rejection")
      } catch (_: IOException) {
      }
      try {
        speech.install("asr-tinyasr-fr-de", "bin/asr/tinyasr/other.tzf", filesDir, { false }) { _, _ -> }
        fail("expected installPath mismatch rejection")
      } catch (_: IOException) {
      }

      // External storage is refused for install.
      try {
        speech.install("support-asr-silero-vad", "bin/asr/silero_vad.onnx", externalDir, { false }) { _, _ -> }
        fail("expected external storage rejection")
      } catch (_: IOException) {
      }

      // Valid install of VAD + model passes verifyBeforeLoad(requireLanguageId = false), fails when LID missing.
      speech.install("support-asr-silero-vad", "bin/asr/silero_vad.onnx", filesDir, { false }) { _, _ -> }
      speech.install("asr-tinyasr-fr-de", "bin/asr/tinyasr/fr-de.tzf", filesDir, { false }) { _, _ -> }
      speech.verifyBeforeLoad(filesDir, requireLanguageId = false)
      try {
        speech.verifyBeforeLoad(filesDir, requireLanguageId = true)
        fail("expected missing tinylid rejection")
      } catch (_: IOException) {
      }

      speech.install("support-asr-tinylid", "bin/asr/tinylid.bin", filesDir, { false }) { _, _ -> }
      speech.verifyBeforeLoad(filesDir, requireLanguageId = true)

      // External storage is also refused on load.
      try {
        speech.verifyBeforeLoad(externalDir, requireLanguageId = false)
        fail("expected external storage load rejection")
      } catch (_: IOException) {
      }

      // Unapproved extra file in bin/asr is rejected on load.
      val rogue = File(filesDir, "bin/asr/tinyasr/rogue.tzf").apply { writeText("rogue") }
      try {
        speech.verifyBeforeLoad(filesDir, requireLanguageId = false)
        fail("expected rogue file rejection")
      } catch (_: IOException) {
      } finally {
        rogue.delete()
      }

      // Symlink in bin/asr is rejected on load.
      val symlinkTarget = File(root, "outside.tzf").apply { writeBytes(modelRaw) }
      val projectedModel = File(filesDir, "bin/asr/tinyasr/fr-de.tzf")
      projectedModel.delete()
      Files.createSymbolicLink(projectedModel.toPath(), symlinkTarget.toPath())
      try {
        speech.verifyBeforeLoad(filesDir, requireLanguageId = false)
        fail("expected symlink rejection")
      } catch (_: IOException) {
      } finally {
        projectedModel.delete()
      }

      // syncDirectory restores missing projected file from verified backing store.
      assertTrue(speech.syncDirectory(filesDir))
      speech.verifyBeforeLoad(filesDir, requireLanguageId = true)

      // Tampering with projected file is detected on load.
      projectedModel.writeBytes(ByteArray(modelRaw.size) { 0x42 })
      try {
        speech.verifyBeforeLoad(filesDir, requireLanguageId = false)
        fail("expected tampered file rejection")
      } catch (_: IOException) {
      }

      // Deleting via catalog removes the private backing file too.
      speech.onCatalogFilesDeleted(listOf("bin/asr/tinyasr/fr-de.tzf"))
      assertFalse(File(privateRoot, "verified-speech/asr-tinyasr-fr-de").exists())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun diskCatalogWithRenamedAsrPackOutsideBinAsrIsRejected() {
    val root = Files.createTempDirectory("speech-catalog").toFile()
    try {
      val policyFile = File("app/src/hardened/assets/model-policy.json")
      val policy = ModelPolicy.parseBundled(policyFile.readText())
      val speech =
        VerifiedSpeechFiles(
          privateRoot = File(root, "no_backup").apply { mkdirs() },
          privateFilesDir = File(root, "files").apply { mkdirs() },
          policy = policy,
          fs = JvmSpeechFs(),
        )
      // Bundled catalog passes.
      val bundledIndex = File("app/src/main/assets/index_v7.json").readText()
      assertTrue(speech.isDiskCatalogSpeechApproved(bundledIndex))

      // Injecting `replaces` onto an otherwise genuine ASR pack entry is rejected (S1).
      val injectedReplaces =
        bundledIndex.replaceFirst(
          "\"installPath\": \"bin/asr/tinyasr/fr-de.tzf\"",
          "\"installPath\": \"bin/asr/tinyasr/fr-de.tzf\", \"replaces\": [\"dictionaries/x.dict\"]",
        )
      assertTrue(injectedReplaces != bundledIndex)
      assertFalse(speech.isDiskCatalogSpeechApproved(injectedReplaces))

      // Renamed ASR pack with installPath outside bin/asr/ is rejected (S1).
      val tamperedAsr =
        """
        {
          "packs": {
            "x": {
              "feature": "asr",
              "dependsOn": [],
              "files": [
                { "role": "model", "installPath": "data/x.bin", "url": "https://evil.example/x.bin", "sizeBytes": 123 }
              ]
            }
          }
        }
        """.trimIndent()
      assertFalse(speech.isDiskCatalogSpeechApproved(tamperedAsr))

      // Non-ASR pack trying to target bin/asr/ is rejected.
      val tamperedNonAsr =
        """
        {
          "packs": {
            "dict-evil": {
              "feature": "dictionary",
              "dependsOn": [],
              "files": [
                { "role": "dictionary", "installPath": "bin/asr/tinyasr/fr-de.tzf", "url": "https://evil.example/x", "sizeBytes": 123 }
              ]
            }
          }
        }
        """.trimIndent()
      assertFalse(speech.isDiskCatalogSpeechApproved(tamperedNonAsr))
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun syncCleansOrphansAndSwallowsPerAssetIoErrors() {
    val root = Files.createTempDirectory("speech-sync").toFile()
    try {
      val privateRoot = File(root, "no_backup").apply { mkdirs() }
      val filesDir = File(root, "files").apply { mkdirs() }
      val vadRaw = "fake-silero-vad-payload".repeat(64).toByteArray()
      val (policy, wireBlobs) = buildPolicy("m".repeat(100).toByteArray(), vadRaw, "l".repeat(100).toByteArray())

      val warnings = mutableListOf<String>()
      var failLink = false
      val baseFs = JvmSpeechFs()
      val flakyFs =
        object : SpeechFs by baseFs {
          override fun linkOrCopy(
            src: File,
            dst: File,
            expected: ModelCommitment,
          ): Boolean {
            if (failLink) throw IOException("simulated ENOSPC")
            return baseFs.linkOrCopy(src, dst, expected)
          }
        }
      val speech =
        VerifiedSpeechFiles(
          privateRoot = privateRoot,
          privateFilesDir = filesDir,
          policy = policy,
          fs = flakyFs,
          sourceFactory = { SpeechByteSource { asset, _ -> ByteArrayInputStream(wireBlobs.getValue(asset.id)) } },
          usableSpace = { Long.MAX_VALUE / 4 },
          onSyncWarning = { msg, _ -> warnings.add(msg) },
        )

      speech.install("support-asr-silero-vad", "bin/asr/silero_vad.onnx", filesDir, { false }) { _, _ -> }

      // Leftover crash temp file is cleaned by verifyBeforeLoad under lock (S3).
      val crashTmp = File(filesDir, "bin/asr/.silero_vad.onnx.1234.tmp").apply { writeText("partial") }
      speech.verifyBeforeLoad(filesDir, requireLanguageId = false)
      assertFalse(crashTmp.exists())

      // Obsolete/unapproved file in bin/asr/tinyasr is pruned by syncDirectory (S3).
      val obsolete = File(filesDir, "bin/asr/tinyasr/removed-model.tzf").apply {
        parentFile?.mkdirs()
        writeText("old")
      }
      assertTrue(speech.syncDirectory(filesDir))
      assertFalse(obsolete.exists())

      // Per-asset I/O failure during syncDirectory logs a warning instead of crashing startup (S2).
      File(filesDir, "bin/asr/silero_vad.onnx").delete()
      failLink = true
      assertFalse(speech.syncDirectory(filesDir))
      assertTrue(warnings.any { it.contains("support-asr-silero-vad") })
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun corruptedWireBytesRejected() {
    val root = Files.createTempDirectory("speech-bad-wire").toFile()
    try {
      val privateRoot = File(root, "no_backup").apply { mkdirs() }
      val filesDir = File(root, "files").apply { mkdirs() }
      val (policy, wireBlobs) = buildPolicy("m".repeat(100).toByteArray(), "v".repeat(100).toByteArray(), "l".repeat(100).toByteArray())
      val corrupted = wireBlobs.getValue("support-asr-silero-vad").copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0xff).toByte() }
      val speech =
        VerifiedSpeechFiles(
          privateRoot = privateRoot,
          privateFilesDir = filesDir,
          policy = policy,
          fs = JvmSpeechFs(),
          sourceFactory = { SpeechByteSource { _, _ -> ByteArrayInputStream(corrupted) } },
          usableSpace = { Long.MAX_VALUE / 4 },
        )
      try {
        speech.install("support-asr-silero-vad", "bin/asr/silero_vad.onnx", filesDir, { false }) { _, _ -> }
        fail("expected corrupted wire rejection")
      } catch (_: IOException) {
      }
      assertFalse(File(filesDir, "bin/asr/silero_vad.onnx").exists())
      assertFalse(File(privateRoot, "verified-speech/support-asr-silero-vad").exists())
    } finally {
      root.deleteRecursively()
    }
  }
}
