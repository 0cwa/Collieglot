// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator

import java.io.File

/** Summary of an approved, SHA-256-pinned translation pack from the hardened model policy. */
data class VerifiedPackSpec(
  val packId: String,
  val sourceTag: String,
  val targetTag: String,
  val wireBytes: Long,
  val installedBytes: Long,
  val isInstalled: Boolean,
)

/**
 * Seam connecting upstream [CatalogRepository], [PackInstaller], and [DownloadManager]
 * to the hardened verified model store when running the hardened flavor.
 */
interface VerifiedTranslationHook {
  /** Returns true if `(fromCode, toCode)` has an approved policy pack. */
  fun hasApprovedPack(
    fromCode: String,
    toCode: String,
  ): Boolean

  /** Returns the approved policy pack ID for `(fromCode, toCode)`, or null if unapproved. */
  fun packIdForDirection(
    fromCode: String,
    toCode: String,
  ): String?

  /** Returns true if `(fromCode, toCode)` is installed and verified in the private generation store. */
  fun isDirectionVerified(
    fromCode: String,
    toCode: String,
  ): Boolean

  /** Returns the approved wire download size in bytes for `(fromCode, toCode)`, or null if unapproved. */
  fun wireSizeBytes(
    fromCode: String,
    toCode: String,
  ): Long?

  /** Returns metadata and current verification status for all approved packs. */
  fun approvedPackSpecs(): List<VerifiedPackSpec>

  /**
   * Downloads, SHA-256 verifies, activates in the private store, and projects into [baseDir]
   * using [installPathsByRole] (keys: `"model"`, `"lex"`, `"vocab"`, `"srcVocab"`, `"tgtVocab"`).
   */
  suspend fun installVerifiedDirection(
    fromCode: String,
    toCode: String,
    installPathsByRole: Map<String, String>,
    baseDir: File,
    isCancelled: () -> Boolean,
    onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
  )

  /** Removes verified generations whose projected catalog files appear in [deletedRelativePaths]. */
  fun onCatalogFilesDeleted(deletedRelativePaths: List<String>)

  /** Syncs verified generations into [filePathManager]'s base dir and refreshes [catalogRepository]. */
  fun syncCatalog(
    catalogRepository: CatalogRepository,
    filePathManager: FilePathManager,
  )

  /** Returns true when a download task targets an on-device speech asset or speech directory. */
  fun isSpeechTask(
    packId: String,
    installPath: String,
  ): Boolean = false

  /** Downloads, SHA-256 verifies, and projects a policy-pinned speech asset into [baseDir]. */
  suspend fun installVerifiedSpeech(
    packId: String,
    installPath: String,
    baseDir: File,
    isCancelled: () -> Boolean,
    onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
  ) {}

  /** Verifies that all speech assets under [baseDir] are pinned, regular, private files before loading. */
  fun verifySpeechBeforeLoad(
    baseDir: File,
    requireLanguageId: Boolean,
  ) {}

  /** Returns true if a cached on-disk catalog's ASR pack closure matches the pinned speech policy. */
  fun isDiskCatalogSpeechApproved(catalogJson: String): Boolean = true

  /** Starts the hook's own foreground service for active downloads; returns false if it has none. */
  fun startForegroundService(): Boolean = false
}

/** Runs [startDefaultService] only when no hook service covers downloads, so just one service is ever foreground. */
internal fun VerifiedTranslationHook?.startDownloadForeground(startDefaultService: () -> Unit) {
  if (this?.startForegroundService() != true) startDefaultService()
}
