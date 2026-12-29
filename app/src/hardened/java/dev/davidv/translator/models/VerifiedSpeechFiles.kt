// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.models

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.davidv.translator.resolveSafeInstallFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

internal data class VerifiedFileStamp(
  val dev: Long,
  val ino: Long,
  val size: Long,
  val mtimeSec: Long,
  val mtimeNsec: Long,
)

internal interface SpeechFs {
  fun isRegularFile(file: File): Boolean

  fun isRealDirectory(file: File): Boolean

  fun stamp(file: File): VerifiedFileStamp?

  fun sameUnderlyingFile(
    src: File,
    dst: File,
  ): Boolean

  fun linkOrCopy(
    src: File,
    dst: File,
    expected: ModelCommitment,
  ): Boolean

  fun atomicMove(
    src: File,
    dst: File,
  )
}

internal object AndroidSpeechFs : SpeechFs {
  override fun isRegularFile(file: File): Boolean = AndroidVerifiedFileLinker.isRegularFile(file)

  override fun isRealDirectory(file: File): Boolean {
    if (!file.isDirectory) return false
    return try {
      OsConstants.S_ISDIR(Os.lstat(file.absolutePath).st_mode)
    } catch (_: ErrnoException) {
      false
    }
  }

  override fun stamp(file: File): VerifiedFileStamp? =
    try {
      val st = Os.lstat(file.absolutePath)
      if (!OsConstants.S_ISREG(st.st_mode)) {
        null
      } else {
        val mtimeSec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) st.st_mtim.tv_sec else st.st_mtime
        val mtimeNsec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) st.st_mtim.tv_nsec else 0L
        VerifiedFileStamp(
          dev = st.st_dev,
          ino = st.st_ino,
          size = st.st_size,
          mtimeSec = mtimeSec,
          mtimeNsec = mtimeNsec,
        )
      }
    } catch (_: ErrnoException) {
      null
    }

  override fun sameUnderlyingFile(
    src: File,
    dst: File,
  ): Boolean = AndroidVerifiedFileLinker.sameUnderlyingFile(src, dst)

  override fun linkOrCopy(
    src: File,
    dst: File,
    expected: ModelCommitment,
  ): Boolean = AndroidVerifiedFileLinker.linkOrCopy(src, dst, expected)

  override fun atomicMove(
    src: File,
    dst: File,
  ) {
    dst.parentFile?.let(::ensureSpeechDir)
    try {
      Os.rename(src.absolutePath, dst.absolutePath)
    } catch (e: ErrnoException) {
      throw IOException("Failed to move verified speech file into place", e)
    }
  }
}

internal fun interface SpeechByteSource {
  fun open(
    asset: SpeechAsset,
    deadlineNanos: Long,
  ): InputStream
}

private class ResumableHttpsSpeechSource(
  private val https: HttpsModelSource,
) : SpeechByteSource, ResumableModelSource by https {
  override fun open(
    asset: SpeechAsset,
    deadlineNanos: Long,
  ): InputStream = https.openUrl(asset.url, deadlineNanos)
}

/**
 * Enforces pinned SHA-256 verification and private-storage confinement for on-device speech
 * models (`tinyasr`, Silero VAD, `tinylid`) on both download and load.
 */
internal class VerifiedSpeechFiles(
  private val privateRoot: File,
  private val privateFilesDir: File,
  private val policy: ModelPolicy,
  private val fs: SpeechFs = AndroidSpeechFs,
  private val sourceFactory: ((() -> Boolean) -> SpeechByteSource) = { cancelled ->
    ResumableHttpsSpeechSource(HttpsModelSource(cancelled = cancelled, isApprovedOrigin = ::approvedSpeechUrl))
  },
  private val usableSpace: (File) -> Long = { it.usableSpace },
  private val now: () -> Long = System::nanoTime,
  private val onSyncWarning: (String, Throwable) -> Unit = { _, _ -> },
) {
  private val verifiedDir = File(privateRoot, "verified-speech")
  private val quarantineDir = File(privateRoot, "speech-quarantine")
  private val downloadStagingDir = File(privateRoot, "speech-download-staging")
  private val lock = Any()
  private val verifiedCache = ConcurrentHashMap<String, VerifiedFileStamp>()

  @Volatile private var quarantinePrepared = false

  fun wireSizeBytes(packId: String): Long? = policy.resolveSpeech(packId)?.wire?.length

  fun isSpeechTask(
    packId: String,
    installPath: String,
  ): Boolean {
    if (policy.resolveSpeech(packId) != null) return true
    if (packId.startsWith("asr-") || packId.startsWith("support-asr")) return true
    val normalized = installPath.replace('\\', '/').trimStart('/')
    return normalized == "bin/asr" ||
      normalized.startsWith("bin/asr/") ||
      normalized.contains("/asr/") ||
      normalized.endsWith(".tzf")
  }

  /**
   * Validates that an untrusted on-disk catalog's ASR pack closure (every `feature == "asr"` pack,
   * every `support-asr*` pack, and their transitive `dependsOn` dependencies) maps strictly 1-to-1
   * to pinned [ModelPolicy] speech entries, and that no non-ASR pack targets `bin/asr/` or `.tzf`.
   */
  fun isDiskCatalogSpeechApproved(catalogJson: String): Boolean {
    return try {
      val root = Json.parseToJsonElement(catalogJson).jsonObject
      val packs = root["packs"]?.jsonObject ?: return false
      val speechClosure = linkedSetOf<String>()
      val queue = ArrayDeque<String>()
      for ((packId, rawPack) in packs) {
        val pack = rawPack.jsonObject
        val feature = pack["feature"]?.jsonPrimitive?.contentOrNull
        if (feature == "asr" || packId.startsWith("support-asr")) {
          if (speechClosure.add(packId)) queue.addLast(packId)
        }
      }
      while (queue.isNotEmpty()) {
        val currentId = queue.removeFirst()
        val pack = packs[currentId]?.jsonObject ?: return false
        val deps = pack["dependsOn"]?.jsonArray ?: continue
        for (dep in deps) {
          val depId = dep.jsonPrimitive.contentOrNull ?: return false
          if (depId !in packs) return false
          if (speechClosure.add(depId)) queue.addLast(depId)
        }
      }
      val allowedFileKeys = setOf("name", "sizeBytes", "installPath", "url", "role", "priority")
      for (packId in speechClosure) {
        val expected = policy.resolveSpeech(packId) ?: return false
        val files = packs[packId]?.jsonObject?.get("files")?.jsonArray ?: return false
        if (files.size != 1) return false
        val fileObj = files[0].jsonObject
        if (!fileObj.keys.all { it in allowedFileKeys }) return false
        val role = fileObj["role"]?.jsonPrimitive?.contentOrNull ?: return false
        val installPath = fileObj["installPath"]?.jsonPrimitive?.contentOrNull ?: return false
        if (role != expected.role || installPath != expected.installPath) return false
      }
      for ((packId, rawPack) in packs) {
        if (packId in speechClosure) continue
        val files = rawPack.jsonObject["files"]?.jsonArray ?: continue
        for (file in files) {
          val installPath = file.jsonObject["installPath"]?.jsonPrimitive?.contentOrNull ?: return false
          if (isSpeechTask(packId, installPath)) return false
        }
      }
      true
    } catch (_: Exception) {
      false
    }
  }

  fun install(
    packId: String,
    installPath: String,
    baseDir: File,
    isCancelled: () -> Boolean,
    onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
  ) {
    val asset =
      policy.resolveSpeech(packId)
        ?: throw IOException("Unapproved speech asset: $packId")
    if (asset.installPath != installPath) {
      throw IOException("Speech installPath mismatch for $packId: $installPath")
    }
    requirePrivateBaseDir(baseDir)
    val dst =
      resolveSafeInstallFile(baseDir, asset.installPath)
        ?: throw IOException("Unsafe speech installPath: ${asset.installPath}")
    val backing = File(verifiedDir, asset.id)

    synchronized(lock) {
      preparePrivateDirs()
      if (isVerifiedBacking(backing, asset)) {
        fs.linkOrCopy(backing, dst, asset.installed)
        recordVerified(asset.installPath, dst)
        cleanStagedBestEffort(asset.wire.sha256)
        onProgress(asset.wire.length, asset.wire.length)
        return
      }
    }

    preparePrivateDirs()
    val source = sourceFactory(isCancelled)
    val remainingWireBytes =
      if (source is ResumableModelSource) {
        val allowedHashes = policy.approvedSpeech().map { it.wire.sha256 }.toSet()
        ResumableWireDownloader.prepareStagingRoot(downloadStagingDir, allowedHashes)
        val existingPartialBytes = ResumableWireDownloader.existingValidBytes(downloadStagingDir, asset.wire, asset.url)
        (asset.wire.length - existingPartialBytes).coerceAtLeast(0L)
      } else {
        asset.wire.length
      }
    val totalSpace = checkedSpeechAdd(asset.wire.length, asset.installed.length)
    val requiredSpace = checkedSpeechAdd(remainingWireBytes, asset.installed.length)
    val margin = maxOf(16L * 1024 * 1024, totalSpace / 5 + if (totalSpace % 5 == 0L) 0 else 1)
    if (usableSpace(privateRoot) < checkedSpeechAdd(requiredSpace, margin)) {
      throw IOException("Insufficient private storage for speech asset ${asset.id}")
    }

    val stage = File(quarantineDir, "speech-${UUID.randomUUID()}")
    if (!stage.mkdir()) throw IOException("Cannot create speech quarantine directory")
    try {
      val deadline = now() + deadlineMillis(asset.wire.length) * 1_000_000L
      val installedFile = File(stage, "installed")
      var stagedToCleanup: StagedWireFile? = null
      if (source is ResumableModelSource) {
        val staged =
          ResumableWireDownloader.downloadToVerifiedStaging(
            stagingRoot = downloadStagingDir,
            url = asset.url,
            commitment = asset.wire,
            source = source,
            deadlineNanos = deadline,
            cancelled = { isCancelled() || Thread.currentThread().isInterrupted },
            now = now,
            onBytes = { count -> onProgress(count, asset.wire.length) },
          )
        staged.file.inputStream().use { raw ->
          GZIPInputStream(raw, 65536).use { decoded ->
            installedFile.outputStream().use { output ->
              copyChecked(decoded, output, asset.installed, deadline, isCancelled)
              output.fd.sync()
            }
          }
        }
        stagedToCleanup = staged
      } else {
        val wireFile = File(stage, "wire")
        source.open(asset, deadline).use { input ->
          wireFile.outputStream().use { output ->
            copyChecked(input, output, asset.wire, deadline, isCancelled) { count ->
              onProgress(count, asset.wire.length)
            }
            output.fd.sync()
          }
        }
        wireFile.inputStream().use { raw ->
          GZIPInputStream(raw, 65536).use { decoded ->
            installedFile.outputStream().use { output ->
              copyChecked(decoded, output, asset.installed, deadline, isCancelled)
              output.fd.sync()
            }
          }
        }
        if (!wireFile.delete()) throw IOException("Cannot remove verified speech wire file")
      }
      if (isCancelled() || Thread.currentThread().isInterrupted) {
        throw CancellationException("speech asset acquisition cancelled")
      }
      synchronized(lock) {
        ensureSpeechDir(verifiedDir)
        fs.atomicMove(installedFile, backing)
        fs.linkOrCopy(backing, dst, asset.installed)
        recordVerified(asset.installPath, dst)
      }
      if (stagedToCleanup != null) {
        try {
          stagedToCleanup.deleteStaging()
        } catch (error: IOException) {
          onSyncWarning("Failed to clean up speech staging for ${asset.id}", error)
        }
      }
      onProgress(asset.wire.length, asset.wire.length)
    } finally {
      if (stage.exists()) deletePrivateTree(stage)
    }
  }

  fun verifyBeforeLoad(
    baseDir: File,
    requireLanguageId: Boolean,
  ) {
    requirePrivateBaseDir(baseDir)
    synchronized(lock) {
      val asrDir = File(baseDir, "bin/asr")
      if (!fs.isRealDirectory(asrDir)) {
        throw IOException("Speech model directory is missing or unsafe")
      }
      // Holding `lock` guarantees no linkOrCopy temp file is active; clean any crashed-copy `.tmp`.
      purgeCrashTempFiles(asrDir, depth = 0)
      val discovered = linkedMapOf<String, File>()
      collectSpeechFiles(asrDir, "bin/asr", depth = 0, out = discovered)

      val vadPath = "bin/asr/silero_vad.onnx"
      if (vadPath !in discovered) {
        throw IOException("Required verified speech VAD model is missing")
      }
      if (requireLanguageId && "bin/asr/tinylid.bin" !in discovered) {
        throw IOException("Required verified speech language-ID model is missing")
      }

      for ((relativePath, file) in discovered) {
        val asset =
          policy.resolveSpeechByPath(relativePath)
            ?: throw IOException("Unapproved file in speech directory: $relativePath")
        verifyProjectedFile(relativePath, file, asset)
      }
    }
  }

  fun onCatalogFilesDeleted(deletedRelativePaths: List<String>) {
    if (deletedRelativePaths.isEmpty()) return
    synchronized(lock) {
      for (path in deletedRelativePaths) {
        val asset = policy.resolveSpeechByPath(path) ?: continue
        verifiedCache.remove(path)
        val backing = File(verifiedDir, asset.id)
        if (backing.exists()) {
          backing.delete()
        }
      }
    }
  }

  fun syncDirectory(baseDir: File): Boolean {
    if (!isPrivateBaseDir(baseDir)) return false
    var changed = false
    synchronized(lock) {
      try {
        preparePrivateDirs()
      } catch (e: Exception) {
        onSyncWarning("Failed to prepare private speech directories", e)
        return false
      }
      val approvedPaths = policy.approvedSpeech().map { it.installPath }.toSet()
      val asrDir = File(baseDir, "bin/asr")
      if (fs.isRealDirectory(asrDir)) {
        try {
          if (pruneUnapprovedEntries(asrDir, "bin/asr", approvedPaths, depth = 0)) {
            changed = true
          }
        } catch (e: Exception) {
          onSyncWarning("Failed to prune unapproved files in bin/asr", e)
        }
      }
      for (asset in policy.approvedSpeech()) {
        val backing = File(verifiedDir, asset.id)
        try {
          val dst = resolveSafeInstallFile(baseDir, asset.installPath) ?: continue
          if (backing.exists() && isVerifiedBacking(backing, asset)) {
            if (!fs.sameUnderlyingFile(backing, dst) && fs.linkOrCopy(backing, dst, asset.installed)) {
              changed = true
            }
            recordVerified(asset.installPath, dst)
          } else if (dst.exists()) {
            if (dst.delete()) changed = true
            verifiedCache.remove(asset.installPath)
          }
        } catch (e: Exception) {
          onSyncWarning("Failed to sync verified speech asset ${asset.id}", e)
        }
      }
    }
    return changed
  }

  private fun purgeCrashTempFiles(
    dir: File,
    depth: Int,
  ) {
    if (depth > 2) return
    val entries = dir.listFiles() ?: return
    for (entry in entries) {
      when {
        fs.isRegularFile(entry) && entry.name.startsWith(".") && entry.name.endsWith(".tmp") -> entry.delete()
        fs.isRealDirectory(entry) -> purgeCrashTempFiles(entry, depth + 1)
      }
    }
  }

  private fun pruneUnapprovedEntries(
    dir: File,
    prefix: String,
    approvedPaths: Set<String>,
    depth: Int,
  ): Boolean {
    if (depth > 2) return false
    val entries = dir.listFiles() ?: return false
    var changed = false
    for (entry in entries) {
      val rel = "$prefix/${entry.name}"
      when {
        fs.isRealDirectory(entry) -> {
          if (rel == "bin/asr/tinyasr") {
            if (pruneUnapprovedEntries(entry, rel, approvedPaths, depth + 1)) changed = true
          } else {
            deletePrivateTree(entry)
            changed = true
          }
        }
        rel !in approvedPaths -> {
          if (entry.delete()) changed = true
          verifiedCache.remove(rel)
        }
      }
    }
    return changed
  }

  private fun collectSpeechFiles(
    dir: File,
    prefix: String,
    depth: Int,
    out: MutableMap<String, File>,
  ) {
    if (depth > 2) throw IOException("Unexpected nesting in speech directory: $prefix")
    val entries = dir.listFiles() ?: throw IOException("Cannot list speech directory: $prefix")
    for (entry in entries) {
      val rel = "$prefix/${entry.name}"
      when {
        fs.isRegularFile(entry) -> out[rel] = entry
        fs.isRealDirectory(entry) -> collectSpeechFiles(entry, rel, depth + 1, out)
        else -> throw IOException("Unsafe non-regular entry in speech directory: $rel")
      }
    }
  }

  private fun verifyProjectedFile(
    relativePath: String,
    file: File,
    asset: SpeechAsset,
  ) {
    val stamp = fs.stamp(file) ?: throw IOException("Speech file is not a regular file: $relativePath")
    if (stamp.size != asset.installed.length) {
      verifiedCache.remove(relativePath)
      throw IOException("Speech file size mismatch for $relativePath")
    }
    val cached = verifiedCache[relativePath]
    if (cached == stamp) return
    val digest = sha256Hex(file)
    if (digest != asset.installed.sha256) {
      verifiedCache.remove(relativePath)
      throw IOException("Speech file digest mismatch for $relativePath")
    }
    verifiedCache[relativePath] = stamp
  }

  private fun isVerifiedBacking(
    backing: File,
    asset: SpeechAsset,
  ): Boolean = matchesCommitment(backing, asset.installed, fs::isRegularFile)

  private fun recordVerified(
    relativePath: String,
    file: File,
  ) {
    fs.stamp(file)?.let { verifiedCache[relativePath] = it }
  }

  private fun isPrivateBaseDir(baseDir: File): Boolean =
    try {
      baseDir.canonicalFile == privateFilesDir.canonicalFile
    } catch (_: IOException) {
      false
    }

  private fun requirePrivateBaseDir(baseDir: File) {
    if (!isPrivateBaseDir(baseDir)) {
      throw IOException("Offline speech recognition requires private app storage")
    }
  }

  private fun cleanStagedBestEffort(wireSha256: String) {
    if (!downloadStagingDir.isDirectory || downloadStagingDir.absoluteFile != downloadStagingDir.canonicalFile) return
    val part = File(downloadStagingDir, "wire-$wireSha256.part")
    val meta = File(downloadStagingDir, "wire-$wireSha256.meta")
    try {
      if (part.exists() && part.absoluteFile == part.canonicalFile) part.delete()
      if (meta.exists() && meta.absoluteFile == meta.canonicalFile) meta.delete()
    } catch (error: IOException) {
      onSyncWarning("Failed to clean leftover speech staging for $wireSha256", error)
    }
  }

  private fun preparePrivateDirs() {
    ensureSpeechDir(verifiedDir)
    if (quarantinePrepared) return
    synchronized(lock) {
      if (quarantinePrepared) return
      ensureSpeechDir(quarantineDir)
      if (quarantineDir.absoluteFile != quarantineDir.canonicalFile) {
        throw IOException("Unsafe speech quarantine root")
      }
      quarantineDir
        .listFiles()
        ?.filter { it.name.matches(Regex("speech-[0-9a-f-]{36}")) }
        ?.forEach { deletePrivateTree(it) }
      quarantinePrepared = true
    }
  }

  private fun copyChecked(
    input: InputStream,
    output: OutputStream,
    commitment: ModelCommitment,
    deadline: Long,
    isCancelled: () -> Boolean,
    onBytes: ((Long) -> Unit)? = null,
  ) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    var count = 0L
    while (true) {
      if (isCancelled() || Thread.currentThread().isInterrupted) {
        throw CancellationException("speech asset acquisition cancelled")
      }
      if (now() >= deadline) throw IOException("speech asset acquisition deadline exceeded")
      val limit = minOf(buffer.size.toLong(), commitment.length - count + 1).toInt()
      val n = input.read(buffer, 0, limit)
      if (n < 0) break
      if (n == 0) continue
      count += n
      if (count > commitment.length) throw IOException("speech asset length exceeded")
      digest.update(buffer, 0, n)
      output.write(buffer, 0, n)
      onBytes?.invoke(count)
    }
    if (isCancelled() || Thread.currentThread().isInterrupted) {
      throw CancellationException("speech asset acquisition cancelled")
    }
    if (now() >= deadline || count != commitment.length ||
      digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } != commitment.sha256
    ) {
      throw IOException("speech asset commitment mismatch or deadline exceeded")
    }
  }
}

private fun ensureSpeechDir(dir: File) {
  if (dir.isDirectory) return
  dir.parentFile?.let(::ensureSpeechDir)
  if (!dir.mkdir() && !dir.isDirectory) {
    throw IOException("Failed to create speech directory $dir")
  }
}

private fun checkedSpeechAdd(
  a: Long,
  b: Long,
): Long {
  if (a > Long.MAX_VALUE - b) throw IOException("speech storage budget overflow")
  return a + b
}
