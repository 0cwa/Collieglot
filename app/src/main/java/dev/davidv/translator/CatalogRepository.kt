/*
 * Copyright (C) 2024 David V
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package dev.davidv.translator

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import uniffi.bindings.CatalogHandle
import uniffi.bindings.MigrationJobRecord
import uniffi.bindings.PackInstallation
import java.io.File

private const val BUNDLED_INDEX_ASSET = "index_v7.json"

private class CatalogIndex(
  val bundledJson: String,
  val diskJson: String?,
  val baseDir: String,
)

// The one session per process. Every install-state change goes through here so the published
// catalog always follows it; the session's warm engines live as long as the process does.
class CatalogRepository private constructor(
  private val context: Context,
  private val filePathManager: FilePathManager,
  private val handle: CatalogHandle,
  private var translationPacksByPair: Map<Pair<String, String>, TranslationPackSpec>,
  private val verifiedHook: VerifiedTranslationHook?,
) {
  // Serializes change+publish so a slower concurrent refresh can't publish rows older than
  // the ones already out.
  private val lock = Any()
  private val published =
    MutableStateFlow(LanguageCatalog.of(handle, translationPacksByPair, verifiedHook))
  val catalog: StateFlow<LanguageCatalog> = published.asStateFlow()

  companion object {
    fun open(
      context: Context,
      filePathManager: FilePathManager,
      verifiedHook: VerifiedTranslationHook? = null,
    ): CatalogRepository {
      val index = readIndex(context, filePathManager, verifiedHook)
      val handle = CatalogHandle.open(index.bundledJson, index.diskJson, index.baseDir)
      val specs = parseTranslationSpecs(index.bundledJson, index.diskJson, File(index.baseDir))
      return CatalogRepository(context, filePathManager, handle, specs, verifiedHook)
    }

    private fun parseTranslationSpecs(
      bundledJson: String,
      diskJson: String?,
      baseDir: File,
    ): Map<Pair<String, String>, TranslationPackSpec> {
      if (diskJson != null) {
        val parsedDisk = runCatching { parseTranslationPackSpecs(diskJson, baseDir) }.getOrNull()
        if (!parsedDisk.isNullOrEmpty()) return parsedDisk
      }
      return runCatching { parseTranslationPackSpecs(bundledJson, baseDir) }.getOrElse { emptyMap() }
    }

    private fun readIndex(
      context: Context,
      filePathManager: FilePathManager,
      verifiedHook: VerifiedTranslationHook?,
    ): CatalogIndex {
      val baseDir = filePathManager.currentBaseDir()
      // Older catalog formats served under earlier filenames stay served for old
      // app versions, but their on-disk copies are stale once this build moves to
      // a newer one. Delete every superseded index_v*.json, keeping only the one
      // this build reads.
      val currentCatalogName = filePathManager.getCatalogFile().name
      baseDir
        .listFiles { file -> file.name.matches(Regex("index_v\\d+\\.json")) && file.name != currentCatalogName }
        ?.forEach { it.delete() }
      // The kokoro ONNX engine is gone (dropped from v5, unloadable under MNN). Its
      // 92 MB core blob is no longer in any pack, so reclaim it directly here.
      File(baseDir, "bin/kokoro/kokoro-v1.0.int8.onnx").delete()
      val bundledJson = context.assets.open(BUNDLED_INDEX_ASSET).bufferedReader().use { it.readText() }
      val rawDiskJson =
        try {
          filePathManager.getCatalogFile().takeIf(File::exists)?.readText()
        } catch (e: Exception) {
          Log.w("CatalogRepository", "Error reading cached catalog index", e)
          null
        }
      val diskJson =
        if (rawDiskJson != null && verifiedHook != null && !verifiedHook.isDiskCatalogSpeechApproved(rawDiskJson)) {
          Log.w("CatalogRepository", "Ignoring cached catalog index with unapproved speech pack entries")
          null
        } else {
          rawDiskJson
        }
      return CatalogIndex(bundledJson, diskJson, baseDir.absolutePath)
    }
  }

  internal fun translationPackSpecs(): Map<Pair<String, String>, TranslationPackSpec> = synchronized(lock) { translationPacksByPair }

  internal fun currentBaseDir(): File = File(catalog.value.baseDir)

  fun reloadIndex() {
    val index = readIndex(context, filePathManager, verifiedHook)
    val specs = parseTranslationSpecs(index.bundledJson, index.diskJson, File(index.baseDir))
    synchronized(lock) {
      handle.replaceCatalog(index.bundledJson, index.diskJson, index.baseDir)
      translationPacksByPair = specs
      published.value = LanguageCatalog.of(handle, translationPacksByPair, verifiedHook)
    }
    verifiedHook?.syncCatalog(this, filePathManager)
  }

  fun refresh() = publishAfter { handle.refresh() }

  fun setInferenceThreads(threads: InferenceThreads) =
    handle.setInferenceThreads(
      when (threads) {
        InferenceThreads.Auto -> null
        is InferenceThreads.Fixed -> threads.threads.toUInt()
      },
    )

  fun applyDeletePlan(plan: DeletePlan) {
    publishAfter { handle.applyDeletePlan(plan) }
    verifiedHook?.onCatalogFilesDeleted(plan.filePaths)
  }

  fun prepareDeleteDirection(
    language: Language,
    toEnglish: Boolean,
  ): DeletePlan = catalog.value.prepareDeleteDirection(language, toEnglish)

  fun deleteTranslationDirection(
    language: Language,
    toEnglish: Boolean,
  ) {
    val plan = prepareDeleteDirection(language, toEnglish)
    if (plan.filePaths.isEmpty() && plan.directoryPaths.isEmpty()) return
    publishAfter {
      handle.applyDeletePlan(plan)
    }
    verifiedHook?.onCatalogFilesDeleted(plan.filePaths)
  }

  fun discardAbandonedInstalls() = handle.discardAbandonedInstalls()

  fun beginInstall(plan: DownloadPlan): PackInstallation = handle.beginInstall(plan)

  fun commitInstall(installation: PackInstallation) = publishAfter { handle.commitInstall(installation) }

  fun discardMigration(jobs: List<MigrationJobRecord>) = publishAfter { handle.discardMigration(jobs) }

  private inline fun publishAfter(change: () -> Unit) {
    synchronized(lock) {
      change()
      published.value = LanguageCatalog.of(handle, translationPacksByPair, verifiedHook)
    }
  }
}
