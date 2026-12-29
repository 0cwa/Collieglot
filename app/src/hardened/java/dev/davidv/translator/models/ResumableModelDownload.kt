// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.models

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.CancellationException

private val CONTENT_RANGE_PATTERN = Regex("^bytes (\\d+)-(\\d+)/(\\d+)$")
private val SHA256_HEX_PATTERN = Regex("^[0-9a-f]{64}$")
private val STAGING_ENTRY_PATTERN = Regex("^wire-([0-9a-f]{64})\\.(part|meta)$")
private val DIGITS_PATTERN = Regex("^\\d+$")
private const val MAX_META_FILE_BYTES = 4096L
private const val STREAM_BUFFER_BYTES = 65536

internal data class ContentRange(
  val start: Long,
  val end: Long,
  val total: Long,
)

internal fun parseContentRange(header: String?): ContentRange? {
  val raw = header?.trim() ?: return null
  val match = CONTENT_RANGE_PATTERN.matchEntire(raw) ?: return null
  val start = match.groupValues[1].toLongOrNull() ?: return null
  val end = match.groupValues[2].toLongOrNull() ?: return null
  val total = match.groupValues[3].toLongOrNull() ?: return null
  return if (start >= 0L && end >= start && total > end) ContentRange(start, end, total) else null
}

internal fun parseDeclaredContentLength(header: String?): Long? {
  if (header == null) return null
  val trimmed = header.trim()
  if (!DIGITS_PATTERN.matches(trimmed)) throw IOException("invalid Content-Length header")
  return trimmed.toLongOrNull() ?: throw IOException("Content-Length overflow")
}

internal fun sanitizeStrongEtag(raw: String?): String? {
  val trimmed = raw?.trim() ?: return null
  val valid =
    trimmed.length in 2..512 &&
      !trimmed.startsWith("W/", ignoreCase = true) &&
      trimmed.startsWith("\"") &&
      trimmed.endsWith("\"") &&
      trimmed.all { it.code in 0x20..0x7E }
  return if (valid) trimmed else null
}

internal fun sanitizeLastModified(raw: String?): String? {
  val trimmed = raw?.trim() ?: return null
  val valid = trimmed.length in 1..128 && trimmed.all { it.code in 0x20..0x7E }
  return if (valid) trimmed else null
}

internal data class DownloadValidator(
  val url: String,
  val etag: String? = null,
  val lastModified: String? = null,
) {
  fun ifRangeHeader(): String? = sanitizeStrongEtag(etag) ?: sanitizeLastModified(lastModified)
}

internal class RangeNotSatisfiableException(message: String) : IOException(message)

internal class RangeResponse(
  val stream: InputStream,
  val offset: Long,
  val isPartial: Boolean,
  val etag: String? = null,
  val lastModified: String? = null,
) : Closeable {
  override fun close() {
    stream.close()
  }
}

internal interface ResumableModelSource : ModelSource {
  fun openRange(
    url: String,
    offset: Long,
    ifRange: String?,
    expectedTotalLength: Long,
    deadlineNanos: Long,
  ): RangeResponse
}

internal class StagedWireFile internal constructor(
  val file: File,
  private val metaFile: File,
) {
  fun deleteStaging() {
    var failure: Throwable? = null
    if (file.exists() && !file.delete()) {
      failure = IOException("cannot remove verified staging file")
    }
    if (metaFile.exists() && !metaFile.delete()) {
      val metaFailure = IOException("cannot remove staging metadata file")
      if (failure == null) failure = metaFailure else failure.addSuppressed(metaFailure)
    }
    if (failure != null) throw failure
  }
}

internal object ResumableWireDownloader {
  fun prepareStagingRoot(
    root: File,
    allowedWireHashes: Set<String>? = null,
  ) {
    if (root.absoluteFile != root.canonicalFile) throw IOException("unsafe download staging root")
    if (!root.isDirectory && !root.mkdirs()) throw IOException("cannot create download staging root")
    if (root.absoluteFile != root.canonicalFile || !root.isDirectory) throw IOException("unsafe download staging root")
    if (allowedWireHashes == null) return
    val children = root.listFiles() ?: throw IOException("cannot list download staging root")
    for (entry in children) {
      val match = STAGING_ENTRY_PATTERN.matchEntire(entry.name)
      if (match != null && match.groupValues[1] !in allowedWireHashes) {
        deletePrivateTree(entry)
      }
    }
  }

  fun existingValidBytes(
    stagingRoot: File,
    commitment: ModelCommitment,
    expectedUrl: String,
  ): Long {
    if (!SHA256_HEX_PATTERN.matches(commitment.sha256)) return 0L
    if (!stagingRoot.isDirectory || stagingRoot.absoluteFile != stagingRoot.canonicalFile) return 0L
    val partFile = File(stagingRoot, "wire-${commitment.sha256}.part")
    val metaFile = File(stagingRoot, "wire-${commitment.sha256}.meta")
    if (!partFile.exists() || !partFile.isFile || partFile.absoluteFile != partFile.canonicalFile) return 0L
    val meta = readValidator(metaFile)
    if (meta != null && meta.url != expectedUrl) return 0L
    val length = partFile.length()
    return if (length in 1L..commitment.length) length else 0L
  }

  fun downloadToVerifiedStaging(
    stagingRoot: File,
    url: String,
    commitment: ModelCommitment,
    source: ResumableModelSource,
    deadlineNanos: Long,
    cancelled: () -> Boolean,
    now: () -> Long = System::nanoTime,
    onBytes: ((Long) -> Unit)? = null,
  ): StagedWireFile {
    require(SHA256_HEX_PATTERN.matches(commitment.sha256)) { "invalid commitment hash" }
    require(commitment.length > 0L) { "invalid commitment length" }
    prepareStagingRoot(stagingRoot)

    val partFile = File(stagingRoot, "wire-${commitment.sha256}.part")
    val metaFile = File(stagingRoot, "wire-${commitment.sha256}.meta")
    ensureRegularOrMissing(partFile)
    ensureRegularOrMissing(metaFile)

    var meta = readValidator(metaFile)
    if (meta != null && meta.url != url) {
      purgeFiles(partFile, metaFile)
      meta = null
    }

    var existingBytes = if (partFile.exists()) partFile.length() else 0L
    if (existingBytes > commitment.length) {
      purgeFiles(partFile, metaFile)
      existingBytes = 0L
      meta = null
    } else if (existingBytes == commitment.length) {
      if (verifyFullFile(partFile, commitment, deadlineNanos, cancelled, now)) {
        onBytes?.invoke(commitment.length)
        return StagedWireFile(partFile, metaFile)
      }
      purgeFiles(partFile, metaFile)
      existingBytes = 0L
      meta = null
    }

    checkCancelledAndDeadline(deadlineNanos, cancelled, now)
    val ifRange = if (existingBytes > 0L) meta?.ifRangeHeader() else null
    val response =
      try {
        source.openRange(
          url = url,
          offset = existingBytes,
          ifRange = ifRange,
          expectedTotalLength = commitment.length,
          deadlineNanos = deadlineNanos,
        )
      } catch (e: RangeNotSatisfiableException) {
        purgeFilesBestEffort(partFile, metaFile, e)
        throw e
      }

    var purgeOnFailure = false
    try {
      response.use { open ->
        checkCancelledAndDeadline(deadlineNanos, cancelled, now)
        val startOffset =
          validateAndPrepareWriteOffset(
            open = open,
            existingBytes = existingBytes,
            priorMeta = meta,
            url = url,
            metaFile = metaFile,
          )
        streamIntoPart(
          stream = open.stream,
          partFile = partFile,
          startOffset = startOffset,
          expectedLength = commitment.length,
          deadlineNanos = deadlineNanos,
          cancelled = cancelled,
          now = now,
          onOversized = { purgeOnFailure = true },
          onBytes = onBytes,
        )
      }
    } catch (failure: Throwable) {
      if (purgeOnFailure) {
        purgeFilesBestEffort(partFile, metaFile, failure)
      }
      throw failure
    }

    checkCancelledAndDeadline(deadlineNanos, cancelled, now)
    if (!verifyFullFile(partFile, commitment, deadlineNanos, cancelled, now)) {
      val mismatch = IOException("model commitment mismatch")
      purgeFilesBestEffort(partFile, metaFile, mismatch)
      throw mismatch
    }
    return StagedWireFile(partFile, metaFile)
  }

  private fun validateAndPrepareWriteOffset(
    open: RangeResponse,
    existingBytes: Long,
    priorMeta: DownloadValidator?,
    url: String,
    metaFile: File,
  ): Long {
    if (open.isPartial) {
      if (existingBytes <= 0L || open.offset != existingBytes) {
        throw IOException("unexpected partial response offset")
      }
      if (priorMeta?.etag != null && open.etag != null && open.etag != priorMeta.etag) {
        throw IOException("mismatched ETag on partial response")
      }
      if (priorMeta == null && (open.etag != null || open.lastModified != null)) {
        writeValidator(metaFile, DownloadValidator(url, open.etag, open.lastModified))
      }
      return existingBytes
    }
    if (open.offset != 0L) throw IOException("non-zero offset on full response")
    writeValidator(metaFile, DownloadValidator(url, open.etag, open.lastModified))
    return 0L
  }

  private fun streamIntoPart(
    stream: InputStream,
    partFile: File,
    startOffset: Long,
    expectedLength: Long,
    deadlineNanos: Long,
    cancelled: () -> Boolean,
    now: () -> Long,
    onOversized: () -> Unit,
    onBytes: ((Long) -> Unit)?,
  ) {
    val buffer = ByteArray(STREAM_BUFFER_BYTES)
    var written = startOffset
    RandomAccessFile(partFile, "rw").use { raf ->
      raf.setLength(startOffset)
      raf.seek(startOffset)
      onBytes?.invoke(written)
      var finished = false
      while (!finished) {
        if (cancelled() || Thread.currentThread().isInterrupted) {
          raf.fd.sync()
          throw CancellationException("model acquisition cancelled")
        }
        if (now() >= deadlineNanos) {
          raf.fd.sync()
          throw IOException("model acquisition deadline exceeded")
        }
        val limit = minOf(buffer.size.toLong(), expectedLength - written + 1L).toInt()
        val read = stream.read(buffer, 0, limit)
        when {
          read < 0 -> finished = true
          read == 0 -> Unit
          written + read > expectedLength -> {
            onOversized()
            throw IOException("model length exceeded")
          }
          else -> {
            raf.write(buffer, 0, read)
            written += read
            onBytes?.invoke(written)
          }
        }
      }
      raf.fd.sync()
    }
    checkCancelledAndDeadline(deadlineNanos, cancelled, now)
    if (written < expectedLength) {
      throw IOException("model download truncated: $written/$expectedLength")
    }
  }

  internal fun verifyFullFile(
    file: File,
    commitment: ModelCommitment,
    deadlineNanos: Long,
    cancelled: () -> Boolean,
    now: () -> Long = System::nanoTime,
  ): Boolean {
    if (!file.exists() || !file.isFile || file.absoluteFile != file.canonicalFile) return false
    if (file.length() != commitment.length) return false
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(STREAM_BUFFER_BYTES)
    var count = 0L
    file.inputStream().use { input ->
      while (true) {
        checkCancelledAndDeadline(deadlineNanos, cancelled, now)
        val n = input.read(buffer)
        if (n < 0) break
        if (n == 0) continue
        count += n
        if (count > commitment.length) return false
        digest.update(buffer, 0, n)
      }
    }
    checkCancelledAndDeadline(deadlineNanos, cancelled, now)
    val computed = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    return count == commitment.length && computed == commitment.sha256
  }

  private fun checkCancelledAndDeadline(
    deadlineNanos: Long,
    cancelled: () -> Boolean,
    now: () -> Long,
  ) {
    if (cancelled() || Thread.currentThread().isInterrupted) {
      throw CancellationException("model acquisition cancelled")
    }
    if (now() >= deadlineNanos) {
      throw IOException("model acquisition deadline exceeded")
    }
  }

  private fun ensureRegularOrMissing(file: File) {
    if (!file.exists()) {
      if (file.absoluteFile != file.canonicalFile) {
        throw IOException("unsafe download staging symlink")
      }
      return
    }
    if (!file.isFile || file.absoluteFile != file.canonicalFile) {
      throw IOException("unsafe download staging entry")
    }
  }

  private fun purgeFiles(
    partFile: File,
    metaFile: File,
  ) {
    if (partFile.exists() && !partFile.delete()) throw IOException("cannot remove staging file")
    if (metaFile.exists() && !metaFile.delete()) throw IOException("cannot remove staging metadata")
  }

  private fun purgeFilesBestEffort(
    partFile: File,
    metaFile: File,
    primary: Throwable,
  ) {
    try {
      purgeFiles(partFile, metaFile)
    } catch (cleanup: Throwable) {
      primary.addSuppressed(cleanup)
    }
  }

  private fun readValidator(metaFile: File): DownloadValidator? {
    if (!metaFile.exists() || !metaFile.isFile || metaFile.length() > MAX_META_FILE_BYTES) return null
    val lines =
      try {
        metaFile.readLines(Charsets.UTF_8)
      } catch (_: IOException) {
        return null
      }
    var url: String? = null
    var etag: String? = null
    var lastModified: String? = null
    for (line in lines) {
      val idx = line.indexOf('=')
      if (idx <= 0) continue
      val key = line.substring(0, idx)
      val value = line.substring(idx + 1)
      when (key) {
        "url" -> url = value
        "etag" -> etag = sanitizeStrongEtag(value)
        "last-modified" -> lastModified = sanitizeLastModified(value)
      }
    }
    return url?.takeIf { it.isNotEmpty() }?.let { DownloadValidator(it, etag, lastModified) }
  }

  private fun writeValidator(
    metaFile: File,
    validator: DownloadValidator,
  ) {
    val lines =
      buildList {
        add("url=${validator.url}")
        sanitizeStrongEtag(validator.etag)?.let { add("etag=$it") }
        sanitizeLastModified(validator.lastModified)?.let { add("last-modified=$it") }
      }
    val temp = File(metaFile.parentFile, ".${metaFile.name}.tmp")
    try {
      temp.outputStream().use { out ->
        out.write(lines.joinToString("\n").toByteArray(Charsets.UTF_8))
        out.fd.sync()
      }
      if (!temp.renameTo(metaFile)) {
        metaFile.outputStream().use { out ->
          out.write(lines.joinToString("\n").toByteArray(Charsets.UTF_8))
          out.fd.sync()
        }
        temp.delete()
      }
    } catch (error: Throwable) {
      temp.delete()
      throw error
    }
  }
}
