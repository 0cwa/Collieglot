// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.models

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.file.Files
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

private class RecordingHttpsConnection(
  url: URL,
  private val responder: (Map<String, String>) -> MockHttpResponse,
) : HttpsURLConnection(url) {
  val sentHeaders = linkedMapOf<String, String>()
  var disconnected = false
  private var cachedResponse: MockHttpResponse? = null

  private fun resolve(): MockHttpResponse {
    if (cachedResponse == null) {
      cachedResponse = responder(sentHeaders.toMap())
    }
    return cachedResponse!!
  }

  override fun setRequestProperty(
    key: String?,
    value: String?,
  ) {
    if (key != null && value != null) {
      sentHeaders[key] = value
    }
    super.setRequestProperty(key, value)
  }

  override fun connect() {}

  override fun disconnect() {
    disconnected = true
  }

  override fun usingProxy(): Boolean = false

  override fun getResponseCode(): Int = resolve().code

  override fun getHeaderField(name: String?): String? {
    if (name == null) return null
    val headers = resolve().headers
    return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
  }

  override fun getInputStream(): InputStream = resolve().streamFactory()

  override fun getCipherSuite(): String = "TLS_AES_256_GCM_SHA384"

  override fun getLocalCertificates(): Array<Certificate>? = null

  override fun getServerCertificates(): Array<Certificate> = emptyArray()
}

private data class MockHttpResponse(
  val code: Int,
  val headers: Map<String, String> = emptyMap(),
  val streamFactory: () -> InputStream = { ByteArrayInputStream(byteArrayOf()) },
)

class ResumableModelDownloadTest {
  private val fixture = ModelQuarantineTest()

  @Test fun resumesPartialStagingWithRange206AndPassesFullIntegrityVerification() {
    val root = Files.createTempDirectory("resumable-206").toFile()
    val quarantineDir = File(root, "quarantine")
    val stagingDir = File(root, "staging")
    val storeDir = File(root, "store")
    val payload = ByteArray(140_000) { ((it * 17 + 3) % 251).toByte() }
    val wire = fixture.gzip(payload)
    val policy = fixture.policy(wire, payload)
    val packId = "mozilla-base-memory-es-en"
    val firstChunk = wire.size / 3
    val observedRanges = mutableListOf<String?>()
    val observedIfRanges = mutableListOf<String?>()
    val observedAcceptEncoding = mutableListOf<String?>()
    var firstAssetAttempt = 0

    try {
      val source =
        HttpsModelSource(connect = { uri ->
          RecordingHttpsConnection(uri.toURL()) { headers ->
            val range = headers["Range"]
            observedRanges.add(range)
            observedIfRanges.add(headers["If-Range"])
            observedAcceptEncoding.add(headers["Accept-Encoding"])
            if (range == null) {
              firstAssetAttempt++
              if (firstAssetAttempt == 1) {
                // First attempt delivers partial prefix then stalls with SocketTimeoutException.
                MockHttpResponse(
                  code = 200,
                  headers =
                    mapOf(
                      "ETag" to "\"etag-v1\"",
                      "Content-Length" to wire.size.toString(),
                    ),
                  streamFactory = {
                    object : InputStream() {
                      private var delivered = false

                      override fun read(): Int = throw SocketTimeoutException("stalled")

                      override fun read(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                      ): Int {
                        if (delivered) throw SocketTimeoutException("stalled")
                        delivered = true
                        val count = minOf(len, firstChunk)
                        wire.copyInto(b, off, 0, count)
                        return count
                      }
                    }
                  },
                )
              } else {
                MockHttpResponse(
                  code = 200,
                  headers =
                    mapOf(
                      "ETag" to "\"etag-v1\"",
                      "Content-Length" to wire.size.toString(),
                    ),
                  streamFactory = { ByteArrayInputStream(wire) },
                )
              }
            } else {
              assertEquals("bytes=$firstChunk-", range)
              assertEquals("\"etag-v1\"", headers["If-Range"])
              val tail = wire.copyOfRange(firstChunk, wire.size)
              MockHttpResponse(
                code = 206,
                headers =
                  mapOf(
                    "ETag" to "\"etag-v1\"",
                    "Content-Range" to "bytes $firstChunk-${wire.size - 1}/${wire.size}",
                    "Content-Length" to tail.size.toString(),
                  ),
                streamFactory = { ByteArrayInputStream(tail) },
              )
            }
          }
        })

      // First attempt fails mid-transfer; quarantine stays empty and partial staging file is preserved.
      val firstFailure =
        runCatching {
          ModelQuarantine(quarantineDir, usableSpace = { Long.MAX_VALUE }, stagingRoot = stagingDir)
            .acquire(policy, packId, source)
        }.exceptionOrNull()
      assertTrue(firstFailure is SocketTimeoutException)
      assertTrue(quarantineDir.list().orEmpty().isEmpty())
      assertNull(ModelGenerationStore.selection(storeDir))

      val firstAssetHash = policy.resolve(packId).assets.first().wire.sha256
      val partFile = File(stagingDir, "wire-$firstAssetHash.part")
      assertTrue(partFile.isFile)
      assertEquals(firstChunk.toLong(), partFile.length())

      // Second attempt resumes from firstChunk via Range + If-Range, completes, verifies, and cleans staging.
      val progressEvents = mutableListOf<Pair<Long, Long>>()
      val stage =
        ModelQuarantine(quarantineDir, usableSpace = { Long.MAX_VALUE }, stagingRoot = stagingDir)
          .acquire(policy, packId, source) { done, total -> progressEvents.add(done to total) }

      stage.use { verified ->
        assertArrayEquals(payload, verified.file("model").readBytes())
        assertArrayEquals(payload, verified.file("shortlist").readBytes())
        assertArrayEquals(payload, verified.file("vocabulary").readBytes())
        ModelGenerationStore.activate(storeDir, verified, policy, "a".repeat(64), verified.pack.engine)
      }

      assertNotNull(ModelGenerationStore.selection(storeDir))
      assertFalse(partFile.exists())
      assertTrue(stagingDir.list().orEmpty().isEmpty())
      assertTrue(observedRanges.contains("bytes=$firstChunk-"))
      assertTrue(observedIfRanges.contains("\"etag-v1\""))
      assertTrue(observedAcceptEncoding.all { it == "identity" })
      assertTrue(progressEvents.any { it.first == firstChunk.toLong() })
      assertEquals(policy.resolve(packId).assets.sumOf { it.wire.length }, progressEvents.last().first)
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun serverReturning200InsteadOf206ResetsStagingFromByteZeroWithoutCorruption() {
    val root = Files.createTempDirectory("resumable-200-reset").toFile()
    val quarantineDir = File(root, "quarantine")
    val stagingDir = File(root, "staging").apply { mkdirs() }
    val payload = "fresh-full-payload-data".repeat(1000).toByteArray()
    val wire = fixture.gzip(payload)
    val policy = fixture.policy(wire, payload)
    val packId = "mozilla-base-memory-es-en"
    val asset = policy.resolve(packId).assets.first()

    try {
      // Seed stale partial bytes (would corrupt if 200 OK were appended instead of truncating from byte 0).
      val staleLen = wire.size / 2
      val partFile = File(stagingDir, "wire-${asset.wire.sha256}.part")
      partFile.writeBytes(ByteArray(staleLen) { 0x7A })
      File(stagingDir, "wire-${asset.wire.sha256}.meta").writeText(
        "url=${asset.url}\netag=\"old-etag\"\n",
      )

      var sawRangeRequest = false
      var sawIfRange = false
      val source =
        HttpsModelSource(connect = { uri ->
          RecordingHttpsConnection(uri.toURL()) { headers ->
            if (headers["Range"] == "bytes=$staleLen-") {
              sawRangeRequest = true
              sawIfRange = headers["If-Range"] == "\"old-etag\""
            }
            // Server ignores Range / sees changed ETag and returns full 200 OK body.
            MockHttpResponse(
              code = 200,
              headers =
                mapOf(
                  "ETag" to "\"new-etag\"",
                  "Content-Length" to wire.size.toString(),
                ),
              streamFactory = { ByteArrayInputStream(wire) },
            )
          }
        })

      val storeDir = File(root, "store")
      ModelQuarantine(quarantineDir, usableSpace = { Long.MAX_VALUE }, stagingRoot = stagingDir)
        .acquire(policy, packId, source)
        .use { stage ->
          assertArrayEquals(payload, stage.file("model").readBytes())
          // Staged wire remains until activation succeeds (S2).
          assertTrue(partFile.exists())
          ModelGenerationStore.activate(storeDir, stage, policy, "a".repeat(64), stage.pack.engine)
        }

      assertTrue(sawRangeRequest)
      assertTrue(sawIfRange)
      assertFalse(partFile.exists())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun mismatchedContentRangeFailsClosedWithoutPromotingPartialFile() {
    val root = Files.createTempDirectory("resumable-bad-range").toFile()
    val quarantineDir = File(root, "quarantine")
    val stagingDir = File(root, "staging").apply { mkdirs() }
    val payload = "range-validation-payload".repeat(200).toByteArray()
    val wire = fixture.gzip(payload)
    val policy = fixture.policy(wire, payload)
    val packId = "mozilla-base-memory-es-en"
    val asset = policy.resolve(packId).assets.first()
    val offset = wire.size / 4

    val badContentRanges =
      listOf(
        // Missing Content-Range header.
        null,
        // Wrong start offset.
        "bytes 0-${wire.size - 1}/${wire.size}",
        // Wrong end offset.
        "bytes $offset-${wire.size - 2}/${wire.size}",
        // Wrong total length.
        "bytes $offset-${wire.size - 1}/${wire.size + 1}",
        // Wildcard total length.
        "bytes $offset-${wire.size - 1}/*",
        // Unsupported unit.
        "items $offset-${wire.size - 1}/${wire.size}",
      )

    try {
      for (badHeader in badContentRanges) {
        val partFile = File(stagingDir, "wire-${asset.wire.sha256}.part")
        partFile.writeBytes(wire.copyOfRange(0, offset))
        val tail = wire.copyOfRange(offset, wire.size)
        val headers =
          buildMap {
            if (badHeader != null) put("Content-Range", badHeader)
            put("Content-Length", tail.size.toString())
          }
        val source =
          HttpsModelSource(connect = { uri ->
            RecordingHttpsConnection(uri.toURL()) {
              MockHttpResponse(
                code = 206,
                headers = headers,
                streamFactory = { ByteArrayInputStream(tail) },
              )
            }
          })

        val error =
          runCatching {
            ModelQuarantine(quarantineDir, usableSpace = { Long.MAX_VALUE }, stagingRoot = stagingDir)
              .acquire(policy, packId, source)
          }.exceptionOrNull()
        assertTrue("Expected IOException for Content-Range=$badHeader, got $error", error is IOException)
        assertTrue(quarantineDir.list().orEmpty().isEmpty())
        // Existing partial bytes were not mutated by the rejected 206 response.
        assertEquals(offset.toLong(), partFile.length())
      }
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun corruptAssembledHashFailsClosedAndPurgesStaging() {
    val root = Files.createTempDirectory("resumable-corrupt-hash").toFile()
    val quarantineDir = File(root, "quarantine")
    val stagingDir = File(root, "staging").apply { mkdirs() }
    val payload = "integrity-protected-model".repeat(250).toByteArray()
    val wire = fixture.gzip(payload)
    val policy = fixture.policy(wire, payload)
    val packId = "mozilla-base-memory-es-en"
    val asset = policy.resolve(packId).assets.first()
    val offset = wire.size / 3

    try {
      // Corrupt 1 byte inside the already-staged prefix; server sends valid tail.
      val badPrefix = wire.copyOfRange(0, offset).also { it[0] = (it[0].toInt() xor 0xff).toByte() }
      val partFile = File(stagingDir, "wire-${asset.wire.sha256}.part")
      val metaFile = File(stagingDir, "wire-${asset.wire.sha256}.meta")
      partFile.writeBytes(badPrefix)
      metaFile.writeText("url=${asset.url}\netag=\"etag-corrupt\"\n")

      val tail = wire.copyOfRange(offset, wire.size)
      val source =
        HttpsModelSource(connect = { uri ->
          RecordingHttpsConnection(uri.toURL()) {
            MockHttpResponse(
              code = 206,
              headers =
                mapOf(
                  "Content-Range" to "bytes $offset-${wire.size - 1}/${wire.size}",
                  "Content-Length" to tail.size.toString(),
                  "ETag" to "\"etag-corrupt\"",
                ),
              streamFactory = { ByteArrayInputStream(tail) },
            )
          }
        })

      val error =
        runCatching {
          ModelQuarantine(quarantineDir, usableSpace = { Long.MAX_VALUE }, stagingRoot = stagingDir)
            .acquire(policy, packId, source)
        }.exceptionOrNull()
      assertTrue(error is IOException)
      assertFalse(partFile.exists())
      assertFalse(metaFile.exists())
      assertTrue(quarantineDir.list().orEmpty().isEmpty())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun http416FailsClosedAndPurgesStaleStagingForCleanRetry() {
    val root = Files.createTempDirectory("resumable-416").toFile()
    val quarantineDir = File(root, "quarantine")
    val stagingDir = File(root, "staging").apply { mkdirs() }
    val payload = "range-not-satisfiable-test".repeat(150).toByteArray()
    val wire = fixture.gzip(payload)
    val policy = fixture.policy(wire, payload)
    val packId = "mozilla-base-memory-es-en"
    val asset = policy.resolve(packId).assets.first()

    try {
      val partFile = File(stagingDir, "wire-${asset.wire.sha256}.part")
      val metaFile = File(stagingDir, "wire-${asset.wire.sha256}.meta")
      partFile.writeBytes(wire.copyOfRange(0, wire.size / 2))
      metaFile.writeText("url=${asset.url}\n")

      val source416 =
        HttpsModelSource(connect = { uri ->
          RecordingHttpsConnection(uri.toURL()) {
            MockHttpResponse(code = 416)
          }
        })

      val error =
        runCatching {
          ModelQuarantine(quarantineDir, usableSpace = { Long.MAX_VALUE }, stagingRoot = stagingDir)
            .acquire(policy, packId, source416)
        }.exceptionOrNull()
      assertTrue(error is RangeNotSatisfiableException)
      assertFalse(partFile.exists())
      assertFalse(metaFile.exists())
      assertTrue(quarantineDir.list().orEmpty().isEmpty())

      // Subsequent retry starts cleanly from byte 0 (no Range header) and succeeds.
      val sentRanges = mutableListOf<String?>()
      val cleanSource =
        HttpsModelSource(connect = { uri ->
          RecordingHttpsConnection(uri.toURL()) { headers ->
            sentRanges.add(headers["Range"])
            MockHttpResponse(
              code = 200,
              headers = mapOf("Content-Length" to wire.size.toString()),
              streamFactory = { ByteArrayInputStream(wire) },
            )
          }
        })
      ModelQuarantine(quarantineDir, usableSpace = { Long.MAX_VALUE }, stagingRoot = stagingDir)
        .acquire(policy, packId, cleanSource)
        .use { stage ->
          assertArrayEquals(payload, stage.file("model").readBytes())
        }
      assertTrue(sentRanges.all { it == null })
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun oversizedPayloadFailsClosedOnHeaderAndStreamWithoutPromoting() {
    val root = Files.createTempDirectory("resumable-oversized").toFile()
    val quarantineDir = File(root, "quarantine")
    val stagingDir = File(root, "staging").apply { mkdirs() }
    val payload = "bounded-payload".repeat(120).toByteArray()
    val wire = fixture.gzip(payload)
    val policy = fixture.policy(wire, payload)
    val packId = "mozilla-base-memory-es-en"
    val asset = policy.resolve(packId).assets.first()
    val offset = wire.size / 2

    try {
      val partFile = File(stagingDir, "wire-${asset.wire.sha256}.part")

      // Case 1: Declared Content-Length exceeds expected wire length on 200 OK.
      val oversizedHeaderSource =
        HttpsModelSource(connect = { uri ->
          RecordingHttpsConnection(uri.toURL()) {
            MockHttpResponse(
              code = 200,
              headers = mapOf("Content-Length" to (wire.size + 1).toString()),
              streamFactory = { ByteArrayInputStream(wire + byteArrayOf(0)) },
            )
          }
        })
      val headerError =
        runCatching {
          ModelQuarantine(quarantineDir, usableSpace = { Long.MAX_VALUE }, stagingRoot = stagingDir)
            .acquire(policy, packId, oversizedHeaderSource)
        }.exceptionOrNull()
      assertTrue(headerError is IOException)
      assertFalse(partFile.exists())
      assertTrue(quarantineDir.list().orEmpty().isEmpty())

      // Case 2: Chunked/no-Content-Length 206 stream delivers 1 extra byte past expected length.
      partFile.writeBytes(wire.copyOfRange(0, offset))
      val oversizedTail = wire.copyOfRange(offset, wire.size) + byteArrayOf(0x42)
      val oversizedStreamSource =
        HttpsModelSource(connect = { uri ->
          RecordingHttpsConnection(uri.toURL()) {
            MockHttpResponse(
              code = 206,
              headers = mapOf("Content-Range" to "bytes $offset-${wire.size - 1}/${wire.size}"),
              streamFactory = { ByteArrayInputStream(oversizedTail) },
            )
          }
        })
      val streamError =
        runCatching {
          ModelQuarantine(quarantineDir, usableSpace = { Long.MAX_VALUE }, stagingRoot = stagingDir)
            .acquire(policy, packId, oversizedStreamSource)
        }.exceptionOrNull()
      assertTrue(streamError is IOException)
      assertFalse(partFile.exists())
      assertTrue(quarantineDir.list().orEmpty().isEmpty())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun preservesRedirectAndOriginSecurityAcrossRangeRequests() {
    val root = Files.createTempDirectory("resumable-redirect-sec").toFile()
    val quarantineDir = File(root, "quarantine")
    val stagingDir = File(root, "staging").apply { mkdirs() }
    val payload = "redirect-sec".repeat(80).toByteArray()
    val wire = fixture.gzip(payload)
    val policy = fixture.policy(wire, payload)
    val packId = "mozilla-base-memory-es-en"
    val asset = policy.resolve(packId).assets.first()
    val offset = wire.size / 2

    try {
      File(stagingDir, "wire-${asset.wire.sha256}.part").writeBytes(wire.copyOfRange(0, offset))
      val foreignRedirect =
        HttpsModelSource(connect = { uri ->
          RecordingHttpsConnection(uri.toURL()) {
            MockHttpResponse(
              code = 302,
              headers = mapOf("Location" to "https://evil.example/model.gz"),
            )
          }
        })
      val error =
        runCatching {
          ModelQuarantine(quarantineDir, usableSpace = { Long.MAX_VALUE }, stagingRoot = stagingDir)
            .acquire(policy, packId, foreignRedirect)
        }.exceptionOrNull()
      assertTrue(error is IOException)
      assertTrue(quarantineDir.list().orEmpty().isEmpty())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun rejectsSymlinkInStagingDirectory() {
    val root = Files.createTempDirectory("resumable-symlink").toFile()
    val quarantineDir = File(root, "quarantine")
    val stagingDir = File(root, "staging").apply { mkdirs() }
    val outside = File(root, "outside.bin").apply { writeText("sentinel") }
    val payload = "symlink-test".repeat(80).toByteArray()
    val wire = fixture.gzip(payload)
    val policy = fixture.policy(wire, payload)
    val packId = "mozilla-base-memory-es-en"
    val asset = policy.resolve(packId).assets.first()

    try {
      Files.createSymbolicLink(File(stagingDir, "wire-${asset.wire.sha256}.part").toPath(), outside.toPath())
      val source =
        HttpsModelSource(connect = { uri ->
          RecordingHttpsConnection(uri.toURL()) {
            MockHttpResponse(code = 200, streamFactory = { ByteArrayInputStream(wire) })
          }
        })
      val error =
        runCatching {
          ModelQuarantine(quarantineDir, usableSpace = { Long.MAX_VALUE }, stagingRoot = stagingDir)
            .acquire(policy, packId, source)
        }.exceptionOrNull()
      assertTrue(error is IOException)
      assertEquals("sentinel", outside.readText())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun symlinkedMetadataIsNeverFollowedByExistingBytesOrDownload() {
    val root = Files.createTempDirectory("resumable-meta-symlink").toFile()
    val stagingDir = File(root, "staging").apply { mkdirs() }
    val payload = "meta-symlink".repeat(80).toByteArray()
    val wire = fixture.gzip(payload)
    val asset = fixture.policy(wire, payload).resolve("mozilla-base-memory-es-en").assets.first()
    val partial = wire.copyOf(wire.size / 2)
    val part = File(stagingDir, "wire-${asset.wire.sha256}.part").apply { writeBytes(partial) }
    val meta = File(stagingDir, "wire-${asset.wire.sha256}.meta")
    // The target holds metadata that would be accepted if it were read through the link.
    val outside = File(root, "outside.meta")
    val outsideText = "url=${asset.url}\netag=\"outside\""

    try {
      meta.writeText(outsideText)
      assertEquals(
        partial.size.toLong(),
        ResumableWireDownloader.existingValidBytes(stagingDir, asset.wire, asset.url),
      )
      assertTrue(meta.delete())
      outside.writeText(outsideText)

      for (target in listOf(outside, File(root, "missing.meta"))) {
        Files.createSymbolicLink(meta.toPath(), target.toPath())
        assertEquals(0L, ResumableWireDownloader.existingValidBytes(stagingDir, asset.wire, asset.url))

        var requests = 0
        val source =
          HttpsModelSource(connect = { uri ->
            requests++
            RecordingHttpsConnection(uri.toURL()) { MockHttpResponse(code = 200) }
          })
        val error =
          runCatching {
            ResumableWireDownloader.downloadToVerifiedStaging(
              stagingRoot = stagingDir,
              url = asset.url,
              commitment = asset.wire,
              source = source,
              deadlineNanos = Long.MAX_VALUE,
              cancelled = { false },
              now = { 0L },
            )
          }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(0, requests)
        assertArrayEquals(partial, part.readBytes())
        Files.delete(meta.toPath())
      }
      assertEquals(outsideText, outside.readText())

      // A dangling .part link must not create its target either.
      assertTrue(part.delete())
      val missingPart = File(root, "missing.part")
      Files.createSymbolicLink(part.toPath(), missingPart.toPath())
      val source =
        HttpsModelSource(connect = { uri ->
          RecordingHttpsConnection(uri.toURL()) {
            MockHttpResponse(code = 200, streamFactory = { ByteArrayInputStream(wire) })
          }
        })
      val error =
        runCatching {
          ResumableWireDownloader.downloadToVerifiedStaging(stagingDir, asset.url, asset.wire, source, Long.MAX_VALUE, { false }, { 0L })
        }.exceptionOrNull()
      assertTrue(error is IOException)
      assertFalse(missingPart.exists())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun parserRejectsWeakEtagsAndMalformedContentRanges() {
    assertNull(sanitizeStrongEtag("W/\"weak-tag\""))
    assertNull(sanitizeStrongEtag("unquoted"))
    assertNull(sanitizeStrongEtag("\"bad\r\nheader\""))
    assertEquals("\"strong-tag\"", sanitizeStrongEtag("  \"strong-tag\"  "))
    assertNull(sanitizeLastModified("Thu, 01 Jan 1970 00:00:00 GMT\r\nX-Injected: 1"))
    assertEquals(ContentRange(10L, 19L, 20L), parseContentRange("bytes 10-19/20"))
    assertNull(parseContentRange("bytes 20-19/20"))
    assertNull(parseContentRange("bytes 10-20/20"))
    assertNull(parseContentRange("bytes */20"))
    assertNull(parseContentRange("bytes 0-99999999999999999999999999999/1000"))
  }

  @Test fun verifiedSpeechFilesResumesPartialDownloadViaRange206() {
    val root = Files.createTempDirectory("resumable-speech").toFile()
    val privateRoot = File(root, "no_backup").apply { mkdirs() }
    val filesDir = File(root, "files").apply { mkdirs() }
    val vadRaw = "speech-vad-resumable-payload".repeat(300).toByteArray()
    val vadWire = fixture.gzip(vadRaw)
    val sha =
      java.security.MessageDigest.getInstance("SHA-256").digest(vadWire)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    val installedSha =
      java.security.MessageDigest.getInstance("SHA-256").digest(vadRaw)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    val policy =
      ModelPolicy.parseBundled(
        """
        {
          "version": 1,
          "packs": [],
          "speech": [
            {
              "id": "support-asr-silero-vad",
              "role": "vad",
              "installPath": "bin/asr/silero_vad.onnx",
              "encoding": "gzip",
              "url": "https://offline-translator.davidv.dev/support/1/silero_vad.onnx.gz",
              "wire": { "sha256": "$sha", "length": ${vadWire.size} },
              "installed": { "sha256": "$installedSha", "length": ${vadRaw.size} },
              "license": "MIT",
              "provenance": "dkaraush-tinyasr-39021c5"
            }
          ]
        }
        """.trimIndent(),
      )

    val offset = vadWire.size / 3
    var sawRange = false
    val speechStaging = File(privateRoot, "speech-download-staging").apply { mkdirs() }
    File(speechStaging, "wire-$sha.part").writeBytes(vadWire.copyOfRange(0, offset))

    val httpsSource =
      HttpsModelSource(
        isApprovedOrigin = ::approvedSpeechUrl,
        connect = { uri ->
          RecordingHttpsConnection(uri.toURL()) { headers ->
            sawRange = headers["Range"] == "bytes=$offset-"
            val tail = vadWire.copyOfRange(offset, vadWire.size)
            MockHttpResponse(
              code = 206,
              headers =
                mapOf(
                  "Content-Range" to "bytes $offset-${vadWire.size - 1}/${vadWire.size}",
                  "Content-Length" to tail.size.toString(),
                ),
              streamFactory = { ByteArrayInputStream(tail) },
            )
          }
        },
      )

    val resumableSpeechSource =
      object : SpeechByteSource, ResumableModelSource by httpsSource {
        override fun open(
          asset: SpeechAsset,
          deadlineNanos: Long,
        ): InputStream = httpsSource.openUrl(asset.url, deadlineNanos)
      }

    val jvmFs =
      object : SpeechFs {
        override fun isRegularFile(file: File): Boolean = file.isFile

        override fun isRealDirectory(file: File): Boolean = file.isDirectory

        override fun stamp(file: File): VerifiedFileStamp? = if (file.isFile) VerifiedFileStamp(1L, 1L, file.length(), 0L, 0L) else null

        override fun sameUnderlyingFile(
          src: File,
          dst: File,
        ): Boolean = false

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

    try {
      val speech =
        VerifiedSpeechFiles(
          privateRoot = privateRoot,
          privateFilesDir = filesDir,
          policy = policy,
          fs = jvmFs,
          sourceFactory = { resumableSpeechSource },
          usableSpace = { Long.MAX_VALUE / 4 },
        )
      speech.install("support-asr-silero-vad", "bin/asr/silero_vad.onnx", filesDir, { false }) { _, _ -> }
      assertTrue(sawRange)
      assertArrayEquals(vadRaw, File(filesDir, "bin/asr/silero_vad.onnx").readBytes())
      assertFalse(File(speechStaging, "wire-$sha.part").exists())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun metadataWriterUsesUniqueExclusiveTempFileAndIgnoresPredictableTmpSymlink() {
    val root = Files.createTempDirectory("resumable-meta-symlink").toFile()
    val stagingDir = File(root, "staging").apply { mkdirs() }
    val outside = File(root, "outside.txt").apply { writeText("do-not-truncate") }
    val sha = "b".repeat(64)
    val metaFile = File(stagingDir, "wire-$sha.meta")
    val predictableTmp = File(stagingDir, ".${metaFile.name}.tmp")

    try {
      Files.createSymbolicLink(predictableTmp.toPath(), outside.toPath())
      ResumableWireDownloader.writeValidator(
        metaFile,
        DownloadValidator("https://storage.googleapis.com/model.gz", "\"etag-1\"", null),
      )

      assertEquals("do-not-truncate", outside.readText())
      assertTrue(metaFile.isFile)
      assertTrue(metaFile.readText().contains("etag=\"etag-1\""))
      assertEquals(
        listOf(predictableTmp.name, metaFile.name).sorted(),
        stagingDir.list().orEmpty().sorted(),
      )
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun metadataWriterFailsClosedWithoutDirectFallbackAndCleansTempFile() {
    val root = Files.createTempDirectory("resumable-meta-fail").toFile()
    val stagingDir = File(root, "staging").apply { mkdirs() }
    val sha = "c".repeat(64)
    val metaAsDir = File(stagingDir, "wire-$sha.meta").apply { mkdirs() }

    try {
      val error =
        runCatching {
          ResumableWireDownloader.writeValidator(
            metaAsDir,
            DownloadValidator("https://storage.googleapis.com/model.gz", "\"etag-2\"", null),
          )
        }.exceptionOrNull()
      assertTrue(error is IOException)
      assertTrue(metaAsDir.isDirectory)
      assertEquals(listOf(metaAsDir.name), stagingDir.list().orEmpty().toList())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun stagedWireBytesSurviveActivationCancellationAndReuseWithoutRedownload() {
    val root = Files.createTempDirectory("resumable-activate-retry").toFile()
    val quarantineDir = File(root, "quarantine")
    val stagingDir = File(root, "staging")
    val storeDir = File(root, "store")
    val payload = "activation-retry-payload".repeat(400).toByteArray()
    val wire = fixture.gzip(payload)
    val policy = fixture.policy(wire, payload)
    val packId = "mozilla-base-memory-es-en"
    val firstAssetHash = policy.resolve(packId).assets.first().wire.sha256
    val partFile = File(stagingDir, "wire-$firstAssetHash.part")
    val metaFile = File(stagingDir, "wire-$firstAssetHash.meta")
    var networkCalls = 0

    try {
      val initialSource =
        HttpsModelSource(connect = { uri ->
          networkCalls++
          RecordingHttpsConnection(uri.toURL()) {
            MockHttpResponse(
              code = 200,
              headers = mapOf("ETag" to "\"etag-act\"", "Content-Length" to wire.size.toString()),
              streamFactory = { ByteArrayInputStream(wire) },
            )
          }
        })

      // First attempt downloads and verifies, then activation is cancelled before commit.
      val activationError =
        runCatching {
          ModelQuarantine(quarantineDir, usableSpace = { Long.MAX_VALUE }, stagingRoot = stagingDir)
            .acquire(policy, packId, initialSource)
            .use { stage ->
              assertTrue(partFile.isFile)
              ModelGenerationStore.activate(
                storeDir,
                stage,
                policy,
                "a".repeat(64),
                stage.pack.engine,
                cancelled = { true },
              )
            }
        }.exceptionOrNull()
      assertTrue(activationError is java.util.concurrent.CancellationException)
      assertNull(ModelGenerationStore.selection(storeDir))
      assertTrue(partFile.isFile)
      assertTrue(metaFile.isFile)
      assertTrue(networkCalls > 0)

      // Retry with a source that fails if any network call is attempted.
      val callsBeforeRetry = networkCalls
      val forbiddenSource =
        HttpsModelSource(connect = { _ ->
          networkCalls++
          throw AssertionError("expected retry to reuse complete staged wire without network calls")
        })
      ModelQuarantine(quarantineDir, usableSpace = { Long.MAX_VALUE }, stagingRoot = stagingDir)
        .acquire(policy, packId, forbiddenSource)
        .use { stage ->
          ModelGenerationStore.activate(storeDir, stage, policy, "a".repeat(64), stage.pack.engine)
        }

      assertEquals(callsBeforeRetry, networkCalls)
      assertNotNull(ModelGenerationStore.selection(storeDir))
      assertFalse(partFile.exists())
      assertFalse(metaFile.exists())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun speechStagedWireBytesSurviveAtomicMoveFailureAndReuseWithoutRedownload() {
    val root = Files.createTempDirectory("resumable-speech-promote-retry").toFile()
    val privateRoot = File(root, "no_backup").apply { mkdirs() }
    val filesDir = File(root, "files").apply { mkdirs() }
    val vadRaw = "speech-promote-retry".repeat(300).toByteArray()
    val vadWire = fixture.gzip(vadRaw)
    val sha =
      java.security.MessageDigest.getInstance("SHA-256").digest(vadWire)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    val installedSha =
      java.security.MessageDigest.getInstance("SHA-256").digest(vadRaw)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    val policy =
      ModelPolicy.parseBundled(
        """
        {
          "version": 1,
          "packs": [],
          "speech": [
            {
              "id": "support-asr-silero-vad",
              "role": "vad",
              "installPath": "bin/asr/silero_vad.onnx",
              "encoding": "gzip",
              "url": "https://offline-translator.davidv.dev/support/1/silero_vad.onnx.gz",
              "wire": { "sha256": "$sha", "length": ${vadWire.size} },
              "installed": { "sha256": "$installedSha", "length": ${vadRaw.size} },
              "license": "MIT",
              "provenance": "dkaraush-tinyasr-39021c5"
            }
          ]
        }
        """.trimIndent(),
      )

    var failMove = true
    var networkCalls = 0
    val httpsSource =
      HttpsModelSource(
        isApprovedOrigin = ::approvedSpeechUrl,
        connect = { uri ->
          networkCalls++
          RecordingHttpsConnection(uri.toURL()) {
            MockHttpResponse(
              code = 200,
              headers = mapOf("Content-Length" to vadWire.size.toString()),
              streamFactory = { ByteArrayInputStream(vadWire) },
            )
          }
        },
      )
    val resumableSpeechSource =
      object : SpeechByteSource, ResumableModelSource by httpsSource {
        override fun open(
          asset: SpeechAsset,
          deadlineNanos: Long,
        ): InputStream = httpsSource.openUrl(asset.url, deadlineNanos)
      }
    val flakyFs =
      object : SpeechFs {
        override fun isRegularFile(file: File): Boolean = file.isFile

        override fun isRealDirectory(file: File): Boolean = file.isDirectory

        override fun stamp(file: File): VerifiedFileStamp? = if (file.isFile) VerifiedFileStamp(1L, 1L, file.length(), 0L, 0L) else null

        override fun sameUnderlyingFile(
          src: File,
          dst: File,
        ): Boolean = false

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
          if (failMove) throw IOException("simulated atomic move failure")
          dst.parentFile?.mkdirs()
          if (dst.exists()) dst.delete()
          if (!src.renameTo(dst)) throw IOException("rename failed")
        }
      }

    try {
      val speech =
        VerifiedSpeechFiles(
          privateRoot = privateRoot,
          privateFilesDir = filesDir,
          policy = policy,
          fs = flakyFs,
          sourceFactory = { resumableSpeechSource },
          usableSpace = { Long.MAX_VALUE / 4 },
        )
      val partFile = File(privateRoot, "speech-download-staging/wire-$sha.part")
      val firstError =
        runCatching {
          speech.install("support-asr-silero-vad", "bin/asr/silero_vad.onnx", filesDir, { false }) { _, _ -> }
        }.exceptionOrNull()
      assertTrue(firstError is IOException)
      assertEquals(1, networkCalls)
      assertTrue(partFile.isFile)

      // Retry succeeds from verified staged wire with zero additional network requests, then cleans staging.
      failMove = false
      speech.install("support-asr-silero-vad", "bin/asr/silero_vad.onnx", filesDir, { false }) { _, _ -> }
      assertEquals(1, networkCalls)
      assertArrayEquals(vadRaw, File(filesDir, "bin/asr/silero_vad.onnx").readBytes())
      assertFalse(partFile.exists())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test fun speechStorageCheckAccountsForExistingPartialBytesOnRetry() {
    val root = Files.createTempDirectory("resumable-speech-budget").toFile()
    val privateRoot = File(root, "no_backup").apply { mkdirs() }
    val filesDir = File(root, "files").apply { mkdirs() }
    val vadRaw = ByteArray(120_000) { ((it * 31 + 7) % 251).toByte() }
    val vadWire = fixture.gzip(vadRaw)
    val sha =
      java.security.MessageDigest.getInstance("SHA-256").digest(vadWire)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    val installedSha =
      java.security.MessageDigest.getInstance("SHA-256").digest(vadRaw)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    val policy =
      ModelPolicy.parseBundled(
        """
        {
          "version": 1,
          "packs": [],
          "speech": [
            {
              "id": "support-asr-silero-vad",
              "role": "vad",
              "installPath": "bin/asr/silero_vad.onnx",
              "encoding": "gzip",
              "url": "https://offline-translator.davidv.dev/support/1/silero_vad.onnx.gz",
              "wire": { "sha256": "$sha", "length": ${vadWire.size} },
              "installed": { "sha256": "$installedSha", "length": ${vadRaw.size} },
              "license": "MIT",
              "provenance": "dkaraush-tinyasr-39021c5"
            }
          ]
        }
        """.trimIndent(),
      )

    val partialLen = (vadWire.size * 3) / 4
    val remainingWire = vadWire.size.toLong() - partialLen.toLong()
    val total = vadWire.size.toLong() + vadRaw.size.toLong()
    val margin = maxOf(16L * 1024 * 1024, total / 5 + if (total % 5 == 0L) 0 else 1)
    // Tight budget: enough for remainingWire + installed + margin, NOT enough for full wire + installed + margin.
    val tightUsableSpace = remainingWire + vadRaw.size.toLong() + margin
    assertTrue(tightUsableSpace < total + margin)

    val httpsSource =
      HttpsModelSource(
        isApprovedOrigin = ::approvedSpeechUrl,
        connect = { uri ->
          RecordingHttpsConnection(uri.toURL()) { headers ->
            assertEquals("bytes=$partialLen-", headers["Range"])
            val tail = vadWire.copyOfRange(partialLen, vadWire.size)
            MockHttpResponse(
              code = 206,
              headers =
                mapOf(
                  "Content-Range" to "bytes $partialLen-${vadWire.size - 1}/${vadWire.size}",
                  "Content-Length" to tail.size.toString(),
                ),
              streamFactory = { ByteArrayInputStream(tail) },
            )
          }
        },
      )
    val resumableSpeechSource =
      object : SpeechByteSource, ResumableModelSource by httpsSource {
        override fun open(
          asset: SpeechAsset,
          deadlineNanos: Long,
        ): InputStream = httpsSource.openUrl(asset.url, deadlineNanos)
      }
    val jvmFs =
      object : SpeechFs {
        override fun isRegularFile(file: File): Boolean = file.isFile

        override fun isRealDirectory(file: File): Boolean = file.isDirectory

        override fun stamp(file: File): VerifiedFileStamp? = if (file.isFile) VerifiedFileStamp(1L, 1L, file.length(), 0L, 0L) else null

        override fun sameUnderlyingFile(
          src: File,
          dst: File,
        ): Boolean = false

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

    try {
      val speech =
        VerifiedSpeechFiles(
          privateRoot = privateRoot,
          privateFilesDir = filesDir,
          policy = policy,
          fs = jvmFs,
          sourceFactory = { resumableSpeechSource },
          usableSpace = { tightUsableSpace },
        )

      // Without partial staged bytes, tight budget is rejected.
      val withoutPartialError =
        runCatching {
          speech.install("support-asr-silero-vad", "bin/asr/silero_vad.onnx", filesDir, { false }) { _, _ -> }
        }.exceptionOrNull()
      assertTrue(withoutPartialError is IOException)

      // With partial staged bytes already occupying disk, retry succeeds under the same tight budget.
      val speechStaging = File(privateRoot, "speech-download-staging").apply { mkdirs() }
      File(speechStaging, "wire-$sha.part").writeBytes(vadWire.copyOfRange(0, partialLen))
      speech.install("support-asr-silero-vad", "bin/asr/silero_vad.onnx", filesDir, { false }) { _, _ -> }
      assertArrayEquals(vadRaw, File(filesDir, "bin/asr/silero_vad.onnx").readBytes())
      assertFalse(File(speechStaging, "wire-$sha.part").exists())
    } finally {
      root.deleteRecursively()
    }
  }
}
