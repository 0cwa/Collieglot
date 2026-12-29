// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.models

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.davidv.translator.CatalogRepository
import dev.davidv.translator.FilePathManager
import dev.davidv.translator.TranslationPackSpec
import dev.davidv.translator.VerifiedPackSpec
import dev.davidv.translator.VerifiedTranslationHook
import dev.davidv.translator.ipc.TranslationProviderService
import dev.davidv.translator.resolveSafeInstallFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

private const val TAG = "VerifiedCatalogBridge"

internal val POLICY_ROLE_TO_CATALOG_ROLE =
  mapOf(
    "model" to "model",
    "shortlist" to "lex",
    "vocabulary" to "vocab",
    "source-vocabulary" to "srcVocab",
    "target-vocabulary" to "tgtVocab",
  )

internal interface VerifiedFileLinker {
  fun sameUnderlyingFile(
    src: File,
    dst: File,
  ): Boolean

  fun isCrossDevice(
    src: File,
    dst: File,
  ): Boolean = false

  fun isRegularFile(file: File): Boolean = file.isFile

  fun linkOrCopy(
    src: File,
    dst: File,
    expected: ModelCommitment,
  ): Boolean
}

internal object AndroidVerifiedFileLinker : VerifiedFileLinker {
  override fun sameUnderlyingFile(
    src: File,
    dst: File,
  ): Boolean {
    if (!src.isFile || !dst.isFile || src.length() != dst.length()) return false
    return try {
      val srcStat = Os.lstat(src.absolutePath)
      val dstStat = Os.lstat(dst.absolutePath)
      OsConstants.S_ISREG(srcStat.st_mode) &&
        OsConstants.S_ISREG(dstStat.st_mode) &&
        srcStat.st_dev == dstStat.st_dev &&
        srcStat.st_ino == dstStat.st_ino
    } catch (_: ErrnoException) {
      false
    }
  }

  override fun isCrossDevice(
    src: File,
    dst: File,
  ): Boolean {
    if (!src.isFile || !dst.isFile) return false
    return try {
      val srcStat = Os.lstat(src.absolutePath)
      val dstStat = Os.lstat(dst.absolutePath)
      OsConstants.S_ISREG(srcStat.st_mode) &&
        OsConstants.S_ISREG(dstStat.st_mode) &&
        srcStat.st_dev != dstStat.st_dev
    } catch (_: ErrnoException) {
      false
    }
  }

  override fun isRegularFile(file: File): Boolean {
    if (!file.isFile) return false
    return try {
      OsConstants.S_ISREG(Os.lstat(file.absolutePath).st_mode)
    } catch (_: ErrnoException) {
      false
    }
  }

  override fun linkOrCopy(
    src: File,
    dst: File,
    expected: ModelCommitment,
  ): Boolean =
    linkOrCopyWithFallback(
      src = src,
      dst = dst,
      expected = expected,
      sameUnderlyingFile = ::sameUnderlyingFile,
      isRegularFile = ::isRegularFile,
      tryHardlink = { linkSrc, temp ->
        try {
          Os.link(linkSrc.absolutePath, temp.absolutePath)
          true
        } catch (e: ErrnoException) {
          if (e.errno != OsConstants.EXDEV &&
            e.errno != OsConstants.EPERM &&
            e.errno != OsConstants.EACCES &&
            e.errno != OsConstants.ENOTSUP &&
            e.errno != OsConstants.EOPNOTSUPP
          ) {
            throw IOException("Failed to hardlink ${linkSrc.absolutePath} to ${temp.absolutePath}", e)
          }
          false
        }
      },
      rename = { temp, target -> Os.rename(temp.absolutePath, target.absolutePath) },
    )
}

internal fun linkOrCopyWithFallback(
  src: File,
  dst: File,
  expected: ModelCommitment,
  sameUnderlyingFile: (File, File) -> Boolean,
  isRegularFile: (File) -> Boolean,
  tryHardlink: (src: File, temp: File) -> Boolean,
  rename: (temp: File, dst: File) -> Unit,
  copy: (src: File, temp: File) -> Unit = ::copyFile,
): Boolean {
  if (sameUnderlyingFile(src, dst)) return false
  ensureDirectory(dst.parentFile ?: throw IOException("Missing parent directory for $dst"))
  val temp = File(dst.parentFile, ".${dst.name}.${UUID.randomUUID()}.tmp")
  try {
    val linked = tryHardlink(src, temp)
    if (!linked) {
      if (matchesCommitment(dst, expected, isRegularFile)) {
        return false
      }
      copy(src, temp)
    }
    rename(temp, dst)
    return true
  } finally {
    temp.delete()
  }
}

internal fun matchesCommitment(
  file: File,
  expected: ModelCommitment,
  isRegularFile: (File) -> Boolean = { it.isFile },
): Boolean {
  if (!isRegularFile(file) || file.length() != expected.length) return false
  return sha256Hex(file) == expected.sha256
}

internal fun sha256Hex(file: File): String {
  val digest = MessageDigest.getInstance("SHA-256")
  file.inputStream().use { input ->
    val buffer = ByteArray(65536)
    while (true) {
      val read = input.read(buffer)
      if (read < 0) break
      if (read > 0) digest.update(buffer, 0, read)
    }
  }
  return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

private fun ensureDirectory(dir: File) {
  if (dir.isDirectory) return
  dir.parentFile?.let(::ensureDirectory)
  if (!dir.mkdir() && !dir.isDirectory) {
    throw IOException("Failed to create directory $dir")
  }
}

internal fun copyFile(
  src: File,
  dst: File,
) {
  src.inputStream().use { input ->
    dst.outputStream().use { output ->
      input.copyTo(output, bufferSize = 65536)
      output.fd.sync()
    }
  }
}

internal interface VerifiedStoreBackend {
  fun approvedPacks(): List<ModelPack>

  fun installedPacks(): List<ModelPack>

  fun activeGenerationDir(pack: ModelPack): File?

  fun downloadAndActivate(
    pack: ModelPack,
    isCancelled: () -> Boolean,
    onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
  )

  fun withVerifiedLease(
    pack: ModelPack,
    isCancelled: () -> Boolean,
    block: (roleFileProvider: (String) -> File) -> Unit,
  )

  fun removePack(packId: String)

  fun notifyModelsChanged()
}

private class AndroidVerifiedStoreBackend(
  private val models: HardenedModels,
) : VerifiedStoreBackend {
  override fun approvedPacks(): List<ModelPack> = models.approvedPacks()

  override fun installedPacks(): List<ModelPack> = models.installedPacks()

  override fun activeGenerationDir(pack: ModelPack): File? = models.activeGenerationDir(pack)

  override fun downloadAndActivate(
    pack: ModelPack,
    isCancelled: () -> Boolean,
    onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
  ) {
    HardenedModels.withoutStoreChangedNotification {
      models.download(pack.id, isCancelled, onProgress).use { stage ->
        models.activate(stage, pack.engine, cancelled = isCancelled)
      }
    }
  }

  override fun withVerifiedLease(
    pack: ModelPack,
    isCancelled: () -> Boolean,
    block: ((String) -> File) -> Unit,
  ) {
    val selection =
      models.gatewaySelection(pack)
        ?: throw IOException("No active verified selection for ${pack.id}")
    val leases =
      models.gatewayLeases(listOf(selection), isCancelled)
        ?: throw IOException("Failed to lease verified generation for ${pack.id}")
    leases.single().use { lease ->
      block { role -> lease.file(role) }
    }
  }

  override fun removePack(packId: String) {
    HardenedModels.withoutStoreChangedNotification {
      models.remove(packId)
    }
  }

  override fun notifyModelsChanged() {
    TranslationProviderService.installedModelsChanged()
  }
}

internal fun interface VerifiedDownloadRunner {
  suspend fun run(
    key: String,
    label: String,
    packIds: List<String>,
    totalBytes: Long,
    isCancelled: () -> Boolean,
    onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
    work: ModelDownloadWork,
  )

  /** Starts a foreground service covering every active download; returns false if this runner has none. */
  fun startForegroundService(): Boolean = false
}

private object DirectVerifiedDownloadRunner : VerifiedDownloadRunner {
  override suspend fun run(
    key: String,
    label: String,
    packIds: List<String>,
    totalBytes: Long,
    isCancelled: () -> Boolean,
    onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
    work: ModelDownloadWork,
  ) {
    withContext(Dispatchers.IO) {
      work(isCancelled, onProgress)
    }
  }
}

private class ModelDownloadServiceRunner(
  private val context: Context,
) : VerifiedDownloadRunner {
  override suspend fun run(
    key: String,
    label: String,
    packIds: List<String>,
    totalBytes: Long,
    isCancelled: () -> Boolean,
    onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
    work: ModelDownloadWork,
  ) {
    ModelDownloadService.runDownload(
      context = context,
      key = key,
      label = label,
      packIds = packIds,
      totalBytes = totalBytes,
      isCancelled = isCancelled,
      onProgress = onProgress,
      work = work,
    )
  }

  override fun startForegroundService(): Boolean {
    ModelDownloadService.startForDownloads(context)
    return true
  }
}

/**
 * Unifies the verified [ModelGenerationStore] in `noBackupFilesDir` with [CatalogRepository]'s
 * `filesDir` layout using POSIX hardlinks (zero duplicate disk space) and atomic projection/removal.
 */
internal class VerifiedCatalogBridge(
  private val backend: VerifiedStoreBackend,
  private val specsProvider: () -> Map<Pair<String, String>, TranslationPackSpec>,
  private val linker: VerifiedFileLinker = AndroidVerifiedFileLinker,
  private val onSyncWarning: (String, Throwable) -> Unit = { _, _ -> },
  private val speechFiles: VerifiedSpeechFiles? = null,
  private val downloadRunner: VerifiedDownloadRunner = DirectVerifiedDownloadRunner,
) : VerifiedTranslationHook {
  private val installMutex = Mutex()
  private val syncLock = Any()

  private val packsByPair: Map<Pair<String, String>, ModelPack> by lazy {
    backend.approvedPacks().associateBy { it.source to it.target }
  }

  private fun resolveApprovedPack(
    fromCode: String,
    toCode: String,
  ): ModelPack? = packsByPair[catalogCodeToPolicyTag(fromCode) to catalogCodeToPolicyTag(toCode)]

  override fun hasApprovedPack(
    fromCode: String,
    toCode: String,
  ): Boolean = resolveApprovedPack(fromCode, toCode) != null

  override fun packIdForDirection(
    fromCode: String,
    toCode: String,
  ): String? = resolveApprovedPack(fromCode, toCode)?.id

  override fun isDirectionVerified(
    fromCode: String,
    toCode: String,
  ): Boolean {
    val pack = resolveApprovedPack(fromCode, toCode) ?: return false
    return backend.activeGenerationDir(pack) != null
  }

  override fun wireSizeBytes(
    fromCode: String,
    toCode: String,
  ): Long? = resolveApprovedPack(fromCode, toCode)?.assets?.sumOf { it.wire.length }

  override fun approvedPackSpecs(): List<VerifiedPackSpec> {
    val installedIds = backend.installedPacks().map { it.id }.toSet()
    return backend.approvedPacks().map { pack ->
      VerifiedPackSpec(
        packId = pack.id,
        sourceTag = pack.source,
        targetTag = pack.target,
        wireBytes = pack.assets.sumOf { it.wire.length },
        installedBytes = pack.assets.sumOf { it.installed.length },
        isInstalled = pack.id in installedIds,
      )
    }
  }

  override suspend fun installVerifiedDirection(
    fromCode: String,
    toCode: String,
    installPathsByRole: Map<String, String>,
    baseDir: File,
    isCancelled: () -> Boolean,
    onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
  ) {
    val pack =
      resolveApprovedPack(fromCode, toCode)
        ?: throw IllegalArgumentException("Unapproved translation direction $fromCode->$toCode")
    installMutex.withLock {
      downloadRunner.run(
        key = pack.id,
        label = "${pack.source} → ${pack.target}",
        packIds = listOf(pack.id),
        totalBytes = pack.assets.sumOf { it.wire.length },
        isCancelled = isCancelled,
        onProgress = onProgress,
      ) { cancelled, reportProgress ->
        backend.downloadAndActivate(pack, cancelled, reportProgress)
        synchronized(syncLock) {
          backend.withVerifiedLease(pack, cancelled) { roleFile ->
            projectPack(pack, roleFile, installPathsByRole, baseDir)
          }
        }
        backend.notifyModelsChanged()
      }
    }
  }

  override fun onCatalogFilesDeleted(deletedRelativePaths: List<String>) {
    if (deletedRelativePaths.isEmpty()) return
    speechFiles?.onCatalogFilesDeleted(deletedRelativePaths)
    val deletedSet = deletedRelativePaths.toSet()
    val specs = specsProvider()
    var removedAny = false
    synchronized(syncLock) {
      for ((pair, spec) in specs) {
        if (spec.files.none { it.installPath in deletedSet }) continue
        val pack = resolveApprovedPack(pair.first, pair.second) ?: continue
        if (backend.activeGenerationDir(pack) != null) {
          backend.removePack(pack.id)
          removedAny = true
        }
      }
    }
    if (removedAny) {
      backend.notifyModelsChanged()
    }
  }

  override fun isSpeechTask(
    packId: String,
    installPath: String,
  ): Boolean = speechFiles?.isSpeechTask(packId, installPath) == true

  override suspend fun installVerifiedSpeech(
    packId: String,
    installPath: String,
    baseDir: File,
    isCancelled: () -> Boolean,
    onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
  ) {
    val speech = speechFiles ?: throw IOException("Verified speech store is not configured")
    val totalBytes = speech.wireSizeBytes(packId) ?: 0L
    installMutex.withLock {
      downloadRunner.run(
        key = packId,
        label = packId,
        packIds = listOf(packId),
        totalBytes = totalBytes,
        isCancelled = isCancelled,
        onProgress = onProgress,
      ) { cancelled, reportProgress ->
        speech.install(packId, installPath, baseDir, cancelled, reportProgress)
      }
    }
  }

  override fun verifySpeechBeforeLoad(
    baseDir: File,
    requireLanguageId: Boolean,
  ) {
    val speech = speechFiles ?: throw IOException("Verified speech store is not configured")
    speech.verifyBeforeLoad(baseDir, requireLanguageId)
  }

  override fun isDiskCatalogSpeechApproved(catalogJson: String): Boolean {
    val speech = speechFiles ?: return false
    return speech.isDiskCatalogSpeechApproved(catalogJson)
  }

  override fun startForegroundService(): Boolean = downloadRunner.startForegroundService()

  override fun syncCatalog(
    catalogRepository: CatalogRepository,
    filePathManager: FilePathManager,
  ) {
    val baseDir = filePathManager.currentBaseDir()
    val changed =
      syncDirectories(
        baseDir = baseDir,
        translationSpecs = specsProvider(),
      ) or (speechFiles?.syncDirectory(baseDir) == true)
    if (changed) {
      catalogRepository.refresh()
    }
  }

  /**
   * Ensures [baseDir] mirrors the verified active generations in the store:
   * hardlinks any missing or out-of-date files from installed packs, and deletes
   * projected files for packs absent from the verified store.
   *
   * Returns `true` if any file on disk changed.
   */
  internal fun syncDirectories(
    baseDir: File,
    translationSpecs: Map<Pair<String, String>, TranslationPackSpec>,
  ): Boolean =
    synchronized(syncLock) {
      val installedIds = backend.installedPacks().map { it.id }.toSet()
      var changed = false
      for ((pair, spec) in translationSpecs) {
        val pack = resolveApprovedPack(pair.first, pair.second) ?: continue
        if (pack.id in installedIds) {
          val genDir = backend.activeGenerationDir(pack) ?: continue
          val needsSync =
            pack.assets.any { asset ->
              val catalogRole = POLICY_ROLE_TO_CATALOG_ROLE[asset.role] ?: return@any false
              val installPath = spec.installPathsByRole[catalogRole] ?: return@any false
              val dst = resolveSafeInstallFile(baseDir, installPath)
              if (dst == null) {
                onSyncWarning("Unsafe installPath $installPath for ${pack.id}", IOException("Unsafe installPath"))
                return@any false
              }
              val src = File(genDir, asset.role)
              if (linker.sameUnderlyingFile(src, dst)) return@any false
              !(linker.isCrossDevice(src, dst) && matchesCommitment(dst, asset.installed, linker::isRegularFile))
            }
          if (needsSync) {
            try {
              backend.withVerifiedLease(pack, { false }) { roleFile ->
                if (projectPack(pack, roleFile, spec.installPathsByRole, baseDir)) {
                  changed = true
                }
              }
            } catch (e: IOException) {
              onSyncWarning("Failed to sync verified pack ${pack.id}", e)
            }
          }
        } else {
          for (fileSpec in spec.files) {
            val dst = resolveSafeInstallFile(baseDir, fileSpec.installPath)
            if (dst == null) {
              onSyncWarning("Unsafe installPath ${fileSpec.installPath} for ${pack.id}", IOException("Unsafe installPath"))
              continue
            }
            if (dst.exists() && dst.delete()) {
              changed = true
            }
          }
        }
      }
      changed
    }

  private fun projectPack(
    pack: ModelPack,
    roleFile: (String) -> File,
    installPathsByRole: Map<String, String>,
    baseDir: File,
  ): Boolean {
    var changed = false
    for (asset in pack.assets) {
      val catalogRole =
        POLICY_ROLE_TO_CATALOG_ROLE[asset.role]
          ?: throw IOException("Unsupported policy role ${asset.role}")
      val installPath =
        installPathsByRole[catalogRole]
          ?: throw IOException("Missing catalog installPath for role $catalogRole in ${pack.id}")
      val dst =
        resolveSafeInstallFile(baseDir, installPath)
          ?: throw IOException("Unsafe installPath $installPath for ${pack.id}")
      val src = roleFile(asset.role)
      if (!linker.sameUnderlyingFile(src, dst) && linker.linkOrCopy(src, dst, asset.installed)) {
        changed = true
      }
    }
    return changed
  }

  companion object {
    fun create(
      context: Context,
      specsProvider: () -> Map<Pair<String, String>, TranslationPackSpec>,
    ): VerifiedCatalogBridge {
      val models = HardenedModels(context)
      return VerifiedCatalogBridge(
        backend = AndroidVerifiedStoreBackend(models),
        specsProvider = specsProvider,
        linker = AndroidVerifiedFileLinker,
        onSyncWarning = { msg, err -> Log.w(TAG, msg, err) },
        speechFiles =
          VerifiedSpeechFiles(
            privateRoot = models.privateRootDir(),
            privateFilesDir = context.applicationContext.filesDir.canonicalFile,
            policy = models.modelPolicy(),
            onSyncWarning = { msg, err -> Log.w(TAG, msg, err) },
          ),
        downloadRunner = ModelDownloadServiceRunner(context.applicationContext),
      )
    }
  }
}
