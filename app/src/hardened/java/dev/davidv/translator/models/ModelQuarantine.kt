package dev.davidv.translator.models

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext

/** A source supplies bytes only. All commitments, names and URLs come from the policy. */
internal fun interface ModelSource {
  fun open(
    asset: ModelAsset,
    deadlineNanos: Long,
  ): InputStream
}

internal enum class ModelRepresentation { WIRE, INSTALLED_LEGACY }

internal class QuarantinedPack internal constructor(
  val directory: File,
  val pack: ModelPack,
  private val stagedFiles: List<StagedWireFile> = emptyList(),
  private val remove: (File) -> Boolean = {
    deletePrivateTree(it)
    true
  },
) : Closeable {
  @Synchronized fun file(role: String): File {
    check(!closed) { "quarantine already consumed" }
    require(pack.assets.any { it.role == role })
    return File(directory, role)
  }

  private var closed = false
  private var stagingReleased = false

  @Synchronized internal fun moveTo(destination: File) {
    check(!closed) { "quarantine already consumed" }
    if (destination.exists() || !directory.renameTo(destination)) throw IOException("cannot transfer quarantine")
    closed = true
  }

  /** Releases resumable wire staging only after activation durably publishes the pack. */
  @Synchronized internal fun releaseStagedWireFiles() {
    if (stagingReleased) return
    var failure: Throwable? = null
    for (staged in stagedFiles) {
      try {
        staged.deleteStaging()
      } catch (error: Throwable) {
        if (failure == null) failure = error else failure.addSuppressed(error)
      }
    }
    stagingReleased = true
    if (failure != null) throw failure
  }

  @Synchronized override fun close() {
    if (closed) return
    if (!remove(directory)) throw IOException("cannot remove quarantine")
    closed = true
  }
}

internal class ModelQuarantine(
  private val root: File,
  private val cancelled: () -> Boolean = { false },
  private val usableSpace: (File) -> Long = { it.usableSpace },
  private val now: () -> Long = System::nanoTime,
  private val remove: (File) -> Boolean = {
    deletePrivateTree(it)
    true
  },
  private val stagingRoot: File? = null,
) {
  fun acquire(
    policy: ModelPolicy,
    packId: String,
    source: ModelSource,
    representation: ModelRepresentation = ModelRepresentation.WIRE,
    onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null,
  ): QuarantinedPack {
    val pack = policy.resolve(packId)
    QuarantineStartup.prepare(root)
    val resumableStaging =
      if (stagingRoot != null && representation == ModelRepresentation.WIRE && source is ResumableModelSource) {
        val allowedHashes =
          policy.approvedPacks().flatMap { approved -> approved.assets.map { it.wire.sha256 } }.toSet()
        ResumableWireDownloader.prepareStagingRoot(stagingRoot, allowedHashes)
        stagingRoot
      } else {
        null
      }
    val total = pack.assets.fold(0L) { sum, asset -> checkedAdd(sum, checkedAdd(asset.wire.length, asset.installed.length)) }
    val requiredForTransfer =
      if (resumableStaging != null) {
        pack.assets.fold(0L) { sum, asset ->
          val existing = ResumableWireDownloader.existingValidBytes(resumableStaging, asset.wire, asset.url)
          val remainingWire = maxOf(0L, asset.wire.length - existing)
          checkedAdd(sum, checkedAdd(remainingWire, asset.installed.length))
        }
      } else {
        total
      }
    val totalProgressBytes =
      pack.assets.fold(0L) { sum, asset ->
        checkedAdd(sum, if (representation == ModelRepresentation.INSTALLED_LEGACY) asset.installed.length else asset.wire.length)
      }
    var completedProgressBytes = 0L
    val margin = maxOf(16L * 1024 * 1024, total / 5 + if (total % 5 == 0L) 0 else 1)
    if (usableSpace(root) < checkedAdd(requiredForTransfer, margin)) throw IOException("insufficient private storage")
    var marker: File
    do {
      marker = File(root, "pack-" + java.util.UUID.randomUUID().toString())
    } while (!marker.mkdir() && marker.exists())
    if (!marker.isDirectory) throw IOException("cannot create quarantine")
    val stagedFiles = mutableListOf<StagedWireFile>()
    try {
      for (asset in pack.assets) {
        checkCancelled()
        val deadline = now() + deadlineMillis(asset.wire.length) * 1_000_000L
        if (representation == ModelRepresentation.INSTALLED_LEGACY) {
          source.open(asset, deadline).use { input ->
            File(marker, asset.role).outputStream().use { output ->
              copyChecked(input, output, asset.installed, deadline) { count ->
                onProgress?.invoke(completedProgressBytes + count, totalProgressBytes)
              }
            }
          }
          completedProgressBytes += asset.installed.length
          checkDeadline(deadline)
          continue
        }
        if (resumableStaging != null && source is ResumableModelSource) {
          val staged =
            ResumableWireDownloader.downloadToVerifiedStaging(
              stagingRoot = resumableStaging,
              url = asset.url,
              commitment = asset.wire,
              source = source,
              deadlineNanos = deadline,
              cancelled = { cancelled() || Thread.currentThread().isInterrupted },
              now = now,
              onBytes = { count -> onProgress?.invoke(completedProgressBytes + count, totalProgressBytes) },
            )
          completedProgressBytes += asset.wire.length
          checkDeadline(deadline)
          decodeVerifiedWire(staged.file, File(marker, asset.role), asset, deadline)
          checkDeadline(deadline)
          stagedFiles.add(staged)
          continue
        }
        val wire = File(marker, asset.role + ".wire")
        source.open(asset, deadline).use { input ->
          wire.outputStream().use { output ->
            copyChecked(input, output, asset.wire, deadline) { count ->
              onProgress?.invoke(completedProgressBytes + count, totalProgressBytes)
            }
          }
        }
        completedProgressBytes += asset.wire.length
        checkDeadline(deadline)
        decodeVerifiedWire(wire, File(marker, asset.role), asset, deadline)
        checkDeadline(deadline)
        if (!wire.delete()) throw IOException("cannot remove verified wire")
      }
      checkCancelled()
      return QuarantinedPack(marker, pack, stagedFiles = stagedFiles.toList())
    } catch (failure: Throwable) {
      try {
        if (!remove(marker)) throw IOException("cannot remove failed quarantine")
      } catch (
        cleanup: Throwable,
      ) {
        failure.addSuppressed(cleanup)
      }
      throw failure
    }
  }

  private fun decodeVerifiedWire(
    wire: File,
    output: File,
    asset: ModelAsset,
    deadline: Long,
  ) {
    wire.inputStream().use { input ->
      val decoded =
        when (asset.encoding) {
          "raw" -> input
          "gzip" -> GZIPInputStream(input, 65536)
          else -> throw IOException("unsupported encoding")
        }
      decoded.use { data -> output.outputStream().use { copyChecked(data, it, asset.installed, deadline) } }
    }
  }

  private fun checkDeadline(deadline: Long) {
    checkCancelled()
    if (now() >= deadline) throw IOException("model acquisition deadline exceeded")
  }

  private fun checkCancelled() {
    if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("model acquisition cancelled")
  }

  private fun copyChecked(
    input: InputStream,
    output: java.io.OutputStream,
    commitment: ModelCommitment,
    deadline: Long,
    onBytes: ((Long) -> Unit)? = null,
  ) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    var count = 0L
    while (true) {
      checkCancelled()
      if (now() >= deadline) throw IOException("model acquisition deadline exceeded")
      val limit = minOf(buffer.size.toLong(), commitment.length - count + 1).toInt()
      val n = input.read(buffer, 0, limit)
      if (n < 0) break
      if (n == 0) continue
      count += n
      if (count > commitment.length) throw IOException("model length exceeded")
      digest.update(buffer, 0, n)
      output.write(buffer, 0, n)
      onBytes?.invoke(count)
    }
    checkCancelled()
    if (now() >= deadline || count != commitment.length || digest.digest().joinToString("") {
        "%02x".format(it.toInt() and 255)
      } != commitment.sha256
    ) {
      throw IOException("model commitment mismatch or deadline exceeded")
    }
  }
}

// Initialize once per private root before any acquisition can create a live stage.
internal object QuarantineStartup {
  private val initialized = mutableSetOf<String>()

  @Synchronized fun prepare(root: File) {
    if (root.absoluteFile != root.canonicalFile) throw IOException("unsafe quarantine root")
    if (!root.isDirectory && !root.mkdirs()) throw IOException("cannot create quarantine root")
    if (root.absoluteFile != root.canonicalFile || !root.isDirectory) throw IOException("unsafe quarantine root")
    val key = root.absolutePath
    if (key in initialized) return
    val children = root.listFiles() ?: throw IOException("cannot list quarantine")
    children.filter { it.name.matches(Regex("pack-[0-9a-f-]{36}")) }.forEach { deletePrivateTree(it) }
    initialized.add(key)
  }
}

internal fun deletePrivateTree(file: File) {
  if (file.absoluteFile == file.canonicalFile && file.isDirectory) {
    val children = file.listFiles() ?: throw IOException("cannot list private directory")
    children.forEach { deletePrivateTree(it) }
  }
  if (!file.delete()) throw IOException("cannot remove private entry")
}

// 16 KiB/s plus two minutes, capped at one hour; applies to transfer and verification.
internal fun deadlineMillis(length: Long): Long = minOf(3_600_000L, 120_000L + (length / 16384L + 1) * 1000L)

internal class HttpsModelSource(
  private val cancelled: () -> Boolean = { false },
  private val connect: (URI) -> HttpsURLConnection = { it.toURL().openConnection() as HttpsURLConnection },
  private val isApprovedOrigin: (URI) -> Boolean = ::approvedModelOrigin,
) : ResumableModelSource {
  // An instance-local context ignores changes to HttpsURLConnection's global default socket factory.
  private val ssl = SSLContext.getInstance("TLS").apply { init(null, null, null) }.socketFactory

  override fun open(
    asset: ModelAsset,
    deadlineNanos: Long,
  ): InputStream = openUrl(asset.url, deadlineNanos)

  internal fun openUrl(
    rawUrl: String,
    deadlineNanos: Long,
  ): InputStream =
    openConnection(
      rawUrl = rawUrl,
      offset = 0L,
      ifRange = null,
      expectedTotalLength = null,
      deadlineNanos = deadlineNanos,
    ).stream

  override fun openRange(
    url: String,
    offset: Long,
    ifRange: String?,
    expectedTotalLength: Long,
    deadlineNanos: Long,
  ): RangeResponse {
    require(offset >= 0L && expectedTotalLength > 0L && offset < expectedTotalLength) {
      "invalid range request parameters"
    }
    return openConnection(
      rawUrl = url,
      offset = offset,
      ifRange = ifRange,
      expectedTotalLength = expectedTotalLength,
      deadlineNanos = deadlineNanos,
    )
  }

  private fun openConnection(
    rawUrl: String,
    offset: Long,
    ifRange: String?,
    expectedTotalLength: Long?,
    deadlineNanos: Long,
  ): RangeResponse {
    var uri = URI(rawUrl)
    val origin = uri.rawAuthority
    repeat(4) { redirect ->
      if (cancelled()) throw CancellationException("model download cancelled")
      if (uri.rawAuthority != origin || !isApprovedOrigin(uri)) throw IOException("unapproved download origin")
      val remaining = remainingMillis(deadlineNanos)
      val connection = connect(uri)
      try {
        connection.sslSocketFactory = ssl
        connection.instanceFollowRedirects = false
        connection.connectTimeout = minOf(30_000, remaining)
        connection.readTimeout = minOf(60_000, remaining)
        connection.setRequestProperty("Accept-Encoding", "identity")
        if (offset > 0L) {
          connection.setRequestProperty("Range", "bytes=$offset-")
          if (!ifRange.isNullOrEmpty()) {
            connection.setRequestProperty("If-Range", ifRange)
          }
        }
        val code = connection.responseCode
        remainingMillis(deadlineNanos)
        if (code in 300..399) {
          uri = resolveApprovedRedirect(uri, origin, redirect, connection)
          connection.disconnect()
        } else {
          return buildRangeResponse(connection, code, offset, expectedTotalLength, deadlineNanos)
        }
      } catch (failure: Throwable) {
        try {
          connection.disconnect()
        } catch (cleanup: Throwable) {
          failure.addSuppressed(cleanup)
        }
        throw failure
      }
    }
    throw IOException("too many redirects")
  }

  private fun resolveApprovedRedirect(
    uri: URI,
    origin: String?,
    redirect: Int,
    connection: HttpsURLConnection,
  ): URI {
    if (origin != "storage.googleapis.com") throw IOException("unexpected model mirror redirect")
    if (redirect == 3) throw IOException("too many redirects")
    val location = connection.getHeaderField("Location") ?: throw IOException("missing redirect")
    val target =
      try {
        URI(location)
      } catch (error: java.net.URISyntaxException) {
        throw IOException("invalid redirect", error)
      }
    val targetPath = target.rawPath ?: ""
    if (targetPath.contains('%') || targetPath.split('/').any { it == "." || it == ".." }) {
      throw IOException("unapproved redirect path")
    }
    return uri.resolve(target)
  }

  private fun buildRangeResponse(
    connection: HttpsURLConnection,
    code: Int,
    offset: Long,
    expectedTotalLength: Long?,
    deadlineNanos: Long,
  ): RangeResponse {
    if (code == HTTP_RANGE_NOT_SATISFIABLE) {
      throw RangeNotSatisfiableException("HTTP 416")
    }
    val isPartial =
      when (code) {
        HttpURLConnection.HTTP_OK -> false
        HttpURLConnection.HTTP_PARTIAL -> {
          if (offset <= 0L || expectedTotalLength == null) {
            throw IOException("unexpected HTTP 206")
          }
          true
        }
        else -> throw IOException("HTTP $code")
      }
    val encoding = connection.getHeaderField("Content-Encoding")
    if (encoding != null && !encoding.equals("identity", true)) throw IOException("unexpected content encoding")

    val declaredLength = parseDeclaredContentLength(connection.getHeaderField("Content-Length"))
    if (isPartial) {
      val expectedTotal = expectedTotalLength!!
      val contentRange =
        parseContentRange(connection.getHeaderField("Content-Range"))
          ?: throw IOException("missing or invalid Content-Range")
      if (contentRange.start != offset || contentRange.end != expectedTotal - 1L || contentRange.total != expectedTotal) {
        throw IOException("mismatched Content-Range: ${contentRange.start}-${contentRange.end}/${contentRange.total}")
      }
      val expectedRemaining = expectedTotal - offset
      if (declaredLength != null && declaredLength != expectedRemaining) {
        throw IOException("mismatched Content-Length for partial content")
      }
    } else if (expectedTotalLength != null && declaredLength != null && declaredLength != expectedTotalLength) {
      throw IOException("mismatched Content-Length: $declaredLength != $expectedTotalLength")
    }

    val wrapped = wrapBoundedStream(connection, connection.inputStream, deadlineNanos)
    return RangeResponse(
      stream = wrapped,
      offset = if (isPartial) offset else 0L,
      isPartial = isPartial,
      etag = sanitizeStrongEtag(connection.getHeaderField("ETag")),
      lastModified = sanitizeLastModified(connection.getHeaderField("Last-Modified")),
    )
  }

  private fun wrapBoundedStream(
    connection: HttpsURLConnection,
    stream: InputStream,
    deadlineNanos: Long,
  ): InputStream =
    object : InputStream() {
      override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n < 0) -1 else one[0].toInt() and 255
      }

      override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
      ): Int {
        if (cancelled()) throw CancellationException("model download cancelled")
        connection.readTimeout = minOf(60_000, remainingMillis(deadlineNanos))
        val n = stream.read(b, off, len)
        remainingMillis(deadlineNanos)
        return n
      }

      override fun close() {
        var failure: Throwable? = null
        try {
          stream.close()
        } catch (error: Throwable) {
          failure = error
        }
        try {
          connection.disconnect()
        } catch (error: Throwable) {
          if (failure == null) failure = error else failure.addSuppressed(error)
        }
        if (failure != null) throw failure
      }
    }

  companion object {
    private const val HTTP_RANGE_NOT_SATISFIABLE = 416
  }
}

private fun remainingMillis(deadline: Long): Int {
  val remaining = (deadline - System.nanoTime()) / 1_000_000L
  if (remaining <= 0) throw IOException("model download deadline exceeded")
  return minOf(remaining, Int.MAX_VALUE.toLong()).toInt()
}

private fun checkedAdd(
  a: Long,
  b: Long,
): Long {
  if (a > Long.MAX_VALUE - b) throw IOException("storage budget overflow")
  return a + b
}
