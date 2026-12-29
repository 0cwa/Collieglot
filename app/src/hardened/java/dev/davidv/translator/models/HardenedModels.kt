package dev.davidv.translator.models

import android.content.Context
import dev.davidv.translator.ipc.TranslationProviderService
import java.io.File
import java.util.concurrent.CancellationException

// Linux UAPI asm-generic/fcntl.h uses 02000000 on every supported Android ABI.
// OsConstants exposes this flag only from API 27, but open(2) supports it on our minimum API.
internal const val O_CLOEXEC_COMPAT = 0x80000

/**
 * Construct only in the hardened application's default process, without initializing legacy networking.
 * SEC-02/MD-05 must verify the final merged manifest and all reachable entrypoints preserve this
 * single-process boundary; this process-local authority does not coordinate separate processes.
 */
internal class HardenedModels(context: Context) {
  private val app = context.applicationContext
  private val privateRoot = app.noBackupFilesDir.canonicalFile
  private val policy by lazy {
    app.assets.open("model-policy.json").bufferedReader().use { ModelPolicy.parseBundled(it.readText()) }
  }
  private val installed by lazy { InstalledModelPacks(privateRoot, policy) }

  internal fun modelPolicy(): ModelPolicy = policy

  internal fun privateRootDir(): File = privateRoot

  fun approvedPacks(): List<ModelPack> = policy.approvedPacks()

  fun bundles(): List<LanguageBundle> = LanguageBundle.groupApprovedPacks(approvedPacks())

  fun bundleForLanguage(languageTag: String): LanguageBundle? = LanguageBundle.forLanguage(approvedPacks(), languageTag)

  fun installedPacks(): List<ModelPack> {
    installed.initialize()
    return installed.installed()
  }

  internal fun activeGenerationDir(pack: ModelPack): File? {
    installed.initialize()
    return installed.activeGenerationDir(pack)
  }

  internal fun gatewaySelection(pack: ModelPack): ModelGenerationStore.Selection? =
    if (policy.resolve(pack.id) == pack) installed.selection(pack) else null

  internal fun pivotSelections(
    first: ModelPack,
    second: ModelPack,
  ): List<ModelGenerationStore.Selection>? =
    synchronized(ModelGenerationStore) {
      val firstSelection = gatewaySelection(first) ?: return@synchronized null
      val secondSelection = gatewaySelection(second) ?: return@synchronized null
      listOf(firstSelection, secondSelection)
    }

  internal fun gatewayLeases(
    selections: List<ModelGenerationStore.Selection>,
    cancelled: () -> Boolean,
  ): List<ModelGenerationStore.Lease>? = installed.leaseAll(selections, cancelled)

  fun activate(
    stage: QuarantinedPack,
    engine: String,
    commit: ((() -> Unit) -> Unit) = { it() },
    cancelled: () -> Boolean = { false },
  ) {
    installed.activate(stage, engine, commit, cancelled)
    notifyStoreChanged()
  }

  fun remove(packId: String) {
    installed.remove(policy.resolve(packId))
    notifyStoreChanged()
  }

  /** Downloads and activates [packs] sequentially, reporting combined wire progress. */
  fun downloadAndActivate(
    packs: List<ModelPack>,
    cancelled: () -> Boolean = { false },
    onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null,
  ) {
    if (packs.isEmpty()) return
    val totalWireBytes = packs.sumOf { pack -> pack.assets.sumOf { it.wire.length } }
    var completedWireBytes = 0L
    for (pack in packs) {
      if (cancelled() || Thread.currentThread().isInterrupted) {
        throw CancellationException("model acquisition cancelled")
      }
      val packWireBytes = pack.assets.sumOf { it.wire.length }
      download(pack.id, cancelled) { bytesRead, _ ->
        onProgress?.invoke(completedWireBytes + bytesRead, totalWireBytes)
      }.use { stage ->
        activate(stage, pack.engine, cancelled = cancelled)
      }
      completedWireBytes += packWireBytes
      onProgress?.invoke(completedWireBytes, totalWireBytes)
      TranslationProviderService.installedModelsChanged()
    }
  }

  /** Removes a single approved pack and notifies IPC listeners. */
  fun removePack(packId: String) {
    remove(packId)
    TranslationProviderService.installedModelsChanged()
  }

  /** Removes all packs for [languageTag] and notifies IPC listeners if any were removed. */
  fun removeLanguage(languageTag: String) {
    val bundle = bundleForLanguage(languageTag) ?: return
    val installedIds = installedPacks().map { it.id }.toSet()
    var removedAny = false
    for (pack in bundle.allPacks) {
      if (pack.id in installedIds || gatewaySelection(pack) != null) {
        remove(pack.id)
        removedAny = true
      }
    }
    if (removedAny) {
      TranslationProviderService.installedModelsChanged()
    }
  }

  companion object {
    private val gate = AcquisitionGate()

    @Volatile internal var onStoreChanged: (() -> Unit)? = null
    private val suppressNotifications = ThreadLocal<Boolean>()

    internal inline fun <T> withoutStoreChangedNotification(block: () -> T): T {
      val previous = suppressNotifications.get() == true
      suppressNotifications.set(true)
      return try {
        block()
      } finally {
        if (previous) suppressNotifications.set(true) else suppressNotifications.remove()
      }
    }

    private fun notifyStoreChanged() {
      if (suppressNotifications.get() != true) {
        onStoreChanged?.invoke()
      }
    }
  }

  private fun acquire(
    packId: String,
    source: ((() -> Boolean) -> ModelSource),
    representation: ModelRepresentation,
    cancelled: () -> Boolean,
    onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null,
    resumableStaging: Boolean = false,
  ): QuarantinedPack {
    val pack = policy.resolve(packId)
    val timeout = pack.assets.fold(0L) { total, asset -> total + deadlineMillis(asset.wire.length) }
    val stagingDir = if (resumableStaging) File(privateRoot, "model-download-staging") else null
    return gate.run(timeout, cancelled) { stopped ->
      ModelQuarantine(
        root = File(privateRoot, "model-quarantine"),
        cancelled = stopped,
        stagingRoot = stagingDir,
      ).acquire(policy, packId, source(stopped), representation, onProgress)
    }
  }

  fun download(
    packId: String,
    cancelled: () -> Boolean = { false },
    onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null,
  ): QuarantinedPack =
    acquire(
      packId = packId,
      source = { HttpsModelSource(it) },
      representation = ModelRepresentation.WIRE,
      cancelled = cancelled,
      onProgress = onProgress,
      resumableStaging = true,
    )

  /** Files must be locally owned, regular files. The bytes must match the approved wire representation. */
  fun importWire(
    packId: String,
    files: Map<String, File>,
    cancelled: () -> Boolean = { false },
  ): QuarantinedPack = acquire(packId, { localFiles(files) }, ModelRepresentation.WIRE, cancelled)

  /** A legacy file is accepted only as the exact approved decoded representation for its role. */
  fun copyLegacy(
    packId: String,
    files: Map<String, File>,
    cancelled: () -> Boolean = { false },
  ): QuarantinedPack = acquire(packId, { localFiles(files) }, ModelRepresentation.INSTALLED_LEGACY, cancelled)

  private fun localFiles(files: Map<String, File>) =
    ModelSource { asset, _ ->
      val file = files[asset.role] ?: throw java.io.IOException("missing source for approved role")
      val sourceRoot = File(privateRoot, "model-imports")
      if (sourceRoot.absoluteFile != sourceRoot.canonicalFile || file.absoluteFile.parentFile != sourceRoot || file.name == "." || file.name == "..") {
        throw java.io.IOException("source must be a direct child of private model-imports")
      }
      val fd =
        android.system.Os.open(
          file.absolutePath,
          android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_NOFOLLOW or android.system.OsConstants.O_NONBLOCK or O_CLOEXEC_COMPAT,
          0,
        )
      try {
        if (!android.system.OsConstants.S_ISREG(android.system.Os.fstat(fd).st_mode)) {
          throw java.io.IOException("source must be a regular file")
        }
        object : java.io.FilterInputStream(java.io.FileInputStream(fd)) {
          private var closed = false

          override fun close() {
            if (closed) return
            closed = true
            var failure: Throwable? = null
            try {
              super.close()
            } catch (error: Throwable) {
              failure = error
            }
            try {
              android.system.Os.close(fd)
            } catch (error: Throwable) {
              if (failure == null) failure = error else failure.addSuppressed(error)
            }
            if (failure != null) throw failure
          }
        }
      } catch (failure: Throwable) {
        try {
          android.system.Os.close(fd)
        } catch (closeFailure: Throwable) {
          failure.addSuppressed(closeFailure)
        }
        throw failure
      }
    }
}
