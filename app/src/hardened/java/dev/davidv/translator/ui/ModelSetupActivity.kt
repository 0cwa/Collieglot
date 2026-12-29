// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.ui

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.text.format.Formatter
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import dev.davidv.translator.R
import dev.davidv.translator.SettingsManager
import dev.davidv.translator.TranslatorApplication
import dev.davidv.translator.ipc.TranslationProviderService
import dev.davidv.translator.models.HardenedModels
import dev.davidv.translator.models.LanguageBundle
import dev.davidv.translator.models.LanguageInstallState
import dev.davidv.translator.models.ModelDownloadService
import dev.davidv.translator.models.ModelDownloadState
import dev.davidv.translator.models.ModelPack
import dev.davidv.translator.ui.components.AppCard
import dev.davidv.translator.ui.screens.AdvancedModeFilterChip
import dev.davidv.translator.ui.theme.TranslatorTheme
import dev.davidv.translator.ui.theme.appCanvasColor
import dev.davidv.translator.ui.theme.appCardColor
import dev.davidv.translator.ui.theme.resolveDarkTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

internal class SetupSelection : ViewModel() {
  val selected = mutableListOf<Uri>()
  var pickerPending = false
  var packId: String? = null
  var observedDownloadRequestId: Long? = null
}

private data class ActiveModelDownload(
  val key: String,
  val label: String,
  val bytesRead: Long,
  val totalBytes: Long,
) {
  val fraction: Float
    get() = if (totalBytes > 0L) (bytesRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

private sealed interface PendingRemoval {
  data class Language(
    val bundle: LanguageBundle,
    val displayName: String,
  ) : PendingRemoval

  data class Pack(
    val pack: ModelPack,
    val directionLabel: String,
  ) : PendingRemoval
}

private const val ENGLISH_TAG = "en"

/** Installs approved catalog models through explicit download or verified file import. */
class ModelSetupActivity : ComponentActivity() {
  companion object {
    internal const val EXTRA_PACK_ID = "dev.davidv.translator.model.PACK_ID"
    const val EXTRA_START_ADVANCED = "dev.davidv.translator.model.START_ADVANCED"
    private const val STATE_PACK_ID = "pack_id"
    private const val STATE_TARGETED_MODE = "targeted_mode"
    private const val STATE_MANUAL_IMPORT_PACK_ID = "manual_import_pack_id"
    private const val STATE_SELECTION_COUNT = "selection_count"
    private const val STATE_PICKER_PENDING = "picker_pending"

    private val cleanupFailure = AtomicBoolean(false)
    private val slot = SetupSlot()
    private val busy get() = slot.busy

    // A misbehaving provider may never return from cancel; never create unbounded helpers.
    private val cancellation =
      ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(1),
        { task -> Thread(task, "model-cancel").apply { isDaemon = true } },
      )

    private fun acquire(): Boolean = slot.acquire()

    private fun release() = slot.release()
  }

  private val selection get() = ViewModelProvider(this)[SetupSelection::class.java]
  private val selected get() = selection.selected
  private val models by lazy { HardenedModels(applicationContext) }
  private val packs by lazy { models.approvedPacks() }
  private val bundles by lazy { models.bundles() }
  private var discardResult = false
  private var waitingForInstall = false
  private var recoveredStaging = false
  private val openSignal = CancellationSignal()
  private val attempt = SetupAttempt()

  private var isTargetedMode by mutableStateOf(false)
  private var activePackId by mutableStateOf<String?>(null)
  private var manualImportPackId by mutableStateOf<String?>(null)
  private var installedPackIds by mutableStateOf<Set<String>>(emptySet())
  private var setupEnabled by mutableStateOf(false)
  private var statusMessage by mutableStateOf("")
  private var selectedFileCount by mutableIntStateOf(0)
  private var activeDownload by mutableStateOf<ActiveModelDownload?>(null)

  private val importTargetPack: ModelPack?
    get() {
      val id = if (isTargetedMode) activePackId else manualImportPackId
      return packs.firstOrNull { it.id == id } ?: if (isTargetedMode) packs.firstOrNull() else null
    }

  private val picker =
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      selection.pickerPending = false
      if (discardResult) {
        discardResult = false
        clearSelectedFiles()
        statusMessage = getString(R.string.model_setup_interrupted)
        return@registerForActivityResult
      }
      if (uri == null) {
        clearSelectedFiles()
        statusMessage = getString(R.string.model_setup_cancelled)
        return@registerForActivityResult
      }
      val target = importTargetPack ?: return@registerForActivityResult
      selected.add(uri)
      selectedFileCount = selected.size
      if (selected.size < target.assets.size) {
        renderNextImport(target)
      } else {
        install(target)
      }
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()

    val requestedFromIntent = intent.getStringExtra(EXTRA_PACK_ID)
    val startAdvanced = intent?.getBooleanExtra(EXTRA_START_ADVANCED, false) == true
    val targeted = savedInstanceState?.getBoolean(STATE_TARGETED_MODE) ?: (requestedFromIntent != null)
    isTargetedMode = targeted

    if (selection.packId == null) {
      val requested = savedInstanceState?.getString(STATE_PACK_ID) ?: requestedFromIntent
      selection.packId =
        packs.firstOrNull { it.id == requested }?.id
          ?: if (targeted) packs.firstOrNull()?.id else null
    }
    activePackId = selection.packId
    manualImportPackId = savedInstanceState?.getString(STATE_MANUAL_IMPORT_PACK_ID)
    selectedFileCount = selected.size

    discardResult =
      shouldDiscardRestoredResult(
        savedInstanceState?.getInt(STATE_SELECTION_COUNT, 0) ?: 0,
        selected.isNotEmpty(),
        savedInstanceState?.getBoolean(STATE_PICKER_PENDING) ?: false,
      )

    setupEnabled = packs.isNotEmpty()
    if (packs.isEmpty()) {
      statusMessage = getString(R.string.model_setup_no_packs)
    }

    setContent {
      val app = application as? TranslatorApplication
      val settingsManager = remember(app) { app?.settingsManager ?: SettingsManager(applicationContext) }
      val settings by settingsManager.settings.collectAsState()
      TranslatorTheme(
        darkTheme = resolveDarkTheme(settings.themeMode),
        themePalette = settings.themePalette,
        pureBlackDark = settings.pureBlackDark,
      ) {
        ModelSetupRoot(
          isTargetedMode = isTargetedMode,
          initialAdvancedMode = startAdvanced,
          targetPack = packs.firstOrNull { it.id == activePackId } ?: packs.firstOrNull(),
          manualImportPack = packs.firstOrNull { it.id == manualImportPackId },
          bundles = bundles,
          packs = packs,
          installedPackIds = installedPackIds,
          setupEnabled = setupEnabled,
          statusMessage = statusMessage,
          selectedFileCount = selectedFileCount,
          activeDownload = activeDownload,
          onBack = {
            if (!isTargetedMode && manualImportPackId != null) {
              manualImportPackId = null
              clearSelectedFiles()
              statusMessage = ""
            } else {
              finish()
            }
          },
          onBrowseAllLanguages = {
            isTargetedMode = false
            manualImportPackId = null
            clearSelectedFiles()
            statusMessage = ""
          },
          onDownloadBundle = { bundle ->
            val missing = bundle.allPacks.filterNot { it.id in installedPackIds }
            val toDownload = if (missing.isNotEmpty()) missing else bundle.allPacks
            downloadPacks(
              key = bundle.languageTag,
              label = bundle.languageTag.languageLabel(this),
              targetPacks = toDownload,
            )
          },
          onDownloadPack = { target ->
            downloadPacks(
              key = target.id,
              label = formatDirectionArrow(this, target),
              targetPacks = listOf(target),
            )
          },
          onCancelDownload = ::cancelDownload,
          onStartManualImportForPack = { target ->
            manualImportPackId = target.id
            selection.packId = target.id
            activePackId = target.id
            clearSelectedFiles()
            renderNextImport(target)
          },
          onChooseNextImportFile = { target ->
            selection.packId = target.id
            if (isTargetedMode) activePackId = target.id else manualImportPackId = target.id
            selection.pickerPending = true
            picker.launch(arrayOf("application/octet-stream", "application/gzip", "*/*"))
          },
          onRemoveLanguage = { bundle -> removeLanguage(bundle.languageTag) },
          onRemovePack = { target -> removePack(target) },
        )
      }
    }

    if (packs.isEmpty()) return
    refreshInstalled()

    if (acquire()) {
      try {
        cleanImports()
      } catch (_: Exception) {
        setupEnabled = false
        statusMessage = getString(R.string.model_setup_cleanup_failed)
        return
      } finally {
        release()
      }
      if (recoveredStaging) {
        statusMessage = getString(R.string.model_setup_recovered_staging)
      } else {
        importTargetPack?.let(::renderNextImport)
      }
    } else {
      waitingForInstall = true
      setupEnabled = false
      statusMessage = getString(R.string.model_setup_waiting_previous)
    }

    lifecycleScope.launch {
      ModelDownloadService.state.collect { state ->
        when (state) {
          is ModelDownloadState.Running -> {
            selection.observedDownloadRequestId = state.requestId
            activeDownload =
              ActiveModelDownload(
                key = state.key,
                label = state.label,
                bytesRead = state.bytesRead,
                totalBytes = state.totalBytes,
              )
            if (statusMessage.isBlank()) {
              statusMessage = getString(R.string.model_setup_downloading)
            }
          }
          is ModelDownloadState.Completed -> {
            activeDownload = null
            if (selection.observedDownloadRequestId == state.requestId) {
              selection.observedDownloadRequestId = null
              statusMessage = getString(R.string.model_setup_installed)
              refreshInstalled()
            }
          }
          is ModelDownloadState.Cancelled -> {
            activeDownload = null
            if (selection.observedDownloadRequestId == state.requestId) {
              selection.observedDownloadRequestId = null
              statusMessage =
                if (state.timedOut) {
                  getString(R.string.model_setup_retry)
                } else {
                  getString(R.string.model_setup_download_cancelled)
                }
              refreshInstalled()
            }
          }
          is ModelDownloadState.Failed -> {
            activeDownload = null
            if (selection.observedDownloadRequestId == state.requestId) {
              selection.observedDownloadRequestId = null
              statusMessage = getString(R.string.model_setup_retry)
              refreshInstalled()
            }
          }
          ModelDownloadState.Idle -> {
            activeDownload = null
          }
        }
      }
    }

    lifecycleScope.launch {
      busy.collect { active ->
        if (!active && waitingForInstall) {
          waitingForInstall = false
          try {
            if (!acquire()) {
              waitingForInstall = true
              return@collect
            }
            try {
              cleanImports()
            } finally {
              release()
            }
            setupEnabled = true
            if (recoveredStaging) {
              statusMessage = getString(R.string.model_setup_recovered_staging)
            } else {
              importTargetPack?.let(::renderNextImport)
            }
          } catch (_: Exception) {
            statusMessage = getString(R.string.model_setup_cleanup_failed)
          }
        }
      }
    }
  }

  override fun onSaveInstanceState(outState: Bundle) {
    outState.putInt(STATE_SELECTION_COUNT, selected.size)
    outState.putBoolean(STATE_PICKER_PENDING, selection.pickerPending)
    outState.putString(STATE_PACK_ID, selection.packId)
    outState.putBoolean(STATE_TARGETED_MODE, isTargetedMode)
    outState.putString(STATE_MANUAL_IMPORT_PACK_ID, manualImportPackId)
    super.onSaveInstanceState(outState)
  }

  override fun onDestroy() {
    if (!attempt.withdraw()) cleanupFailure.set(true)
    try {
      cancellation.execute { openSignal.cancel() }
    } catch (_: RejectedExecutionException) {
    }
    super.onDestroy()
  }

  private fun clearSelectedFiles() {
    selected.clear()
    selectedFileCount = 0
  }

  private fun cleanImports(): File {
    val root = File(noBackupFilesDir.canonicalFile, "model-imports")
    if (root.absoluteFile != root.canonicalFile || (!root.isDirectory && !root.mkdirs())) throw IOException()
    val old = root.listFiles() ?: throw IOException()
    var failed = false
    val stale = old.filter { it.name.matches(Regex("setup-[0-9a-f-]{36}")) }
    recoveredStaging = recoveredStaging || stale.isNotEmpty() || cleanupFailure.get()
    stale.forEach { if (!it.delete()) failed = true }
    if (failed) {
      cleanupFailure.set(true)
      throw IOException()
    }
    cleanupFailure.set(false)
    return root
  }

  private fun renderNextImport(target: ModelPack) {
    val next = target.assets.getOrNull(selected.size) ?: return
    val name = Uri.parse(next.url).lastPathSegment ?: next.id
    statusMessage = getString(R.string.model_setup_choose_named_file, name)
  }

  private fun refreshInstalled() {
    lifecycleScope.launch {
      installedPackIds =
        withContext(Dispatchers.IO) {
          models.installedPacks().map { it.id }.toSet()
        }
    }
  }

  private fun cancelDownload() {
    ModelDownloadService.cancelDownload()
  }

  private fun downloadPacks(
    key: String,
    label: String,
    targetPacks: List<ModelPack>,
  ) {
    if (targetPacks.isEmpty()) return
    if (busy.value || ModelDownloadService.isActive()) {
      statusMessage = getString(R.string.model_setup_busy)
      return
    }
    clearSelectedFiles()
    val totalBytes = targetPacks.sumOf { p -> p.assets.sumOf { it.wire.length } }
    val requestId =
      try {
        ModelDownloadService.startDownload(
          context = this,
          key = key,
          label = label,
          packIds = targetPacks.map { it.id },
          totalBytes = totalBytes,
        )
      } catch (_: RuntimeException) {
        statusMessage = getString(R.string.model_setup_retry)
        return
      }
    if (requestId == null) {
      statusMessage = getString(R.string.model_setup_busy)
      return
    }
    selection.observedDownloadRequestId = requestId
    activeDownload =
      ActiveModelDownload(
        key = key,
        label = label,
        bytesRead = 0L,
        totalBytes = totalBytes,
      )
    statusMessage = getString(R.string.model_setup_downloading)
  }

  private fun removeLanguage(languageTag: String) {
    if (ModelDownloadService.isActive() || !acquire()) {
      statusMessage = getString(R.string.model_setup_busy)
      return
    }
    setupEnabled = false
    lifecycleScope.launch {
      try {
        withContext(Dispatchers.IO) {
          models.removeLanguage(languageTag)
        }
        clearSelectedFiles()
        statusMessage = getString(R.string.model_setup_removed)
      } catch (_: CancellationException) {
        throw CancellationException()
      } catch (_: Exception) {
        statusMessage = getString(R.string.model_setup_remove_failed)
      } finally {
        release()
        setupEnabled = true
        refreshInstalled()
      }
    }
  }

  private fun removePack(target: ModelPack) {
    if (ModelDownloadService.isActive() || !acquire()) {
      statusMessage = getString(R.string.model_setup_busy)
      return
    }
    setupEnabled = false
    lifecycleScope.launch {
      try {
        withContext(Dispatchers.IO) {
          models.removePack(target.id)
        }
        clearSelectedFiles()
        statusMessage = getString(R.string.model_setup_removed)
      } catch (_: CancellationException) {
        throw CancellationException()
      } catch (_: Exception) {
        statusMessage = getString(R.string.model_setup_remove_failed)
      } finally {
        release()
        setupEnabled = true
        refreshInstalled()
      }
    }
  }

  private fun install(target: ModelPack) {
    if (ModelDownloadService.isActive() || !acquire()) {
      statusMessage = getString(R.string.model_setup_busy)
      return
    }
    setupEnabled = false
    statusMessage = getString(R.string.model_setup_verifying_import)
    val inputs = selected.toList()
    clearSelectedFiles()
    lifecycleScope.launch {
      try {
        withContext(Dispatchers.IO) {
          val root = cleanImports()
          // Open all picker documents before staging any bytes. A provider that stalls
          // while opening cannot strand a partially copied file.
          val handles = mutableListOf<ParcelFileDescriptor>()
          try {
            inputs.forEach { uri ->
              coroutineContext.ensureActive()
              handles.add(contentResolver.openFileDescriptor(uri, "r", openSignal) ?: throw IOException())
            }
          } catch (error: Throwable) {
            handles.forEach { it.close() }
            throw error
          }
          val files = mutableMapOf<String, File>()
          try {
            target.assets.forEachIndexed { index, asset ->
              coroutineContext.ensureActive()
              val role = asset.role
              val limit = asset.wire.length
              val (file, output) = attempt.create(root)
              files[role] = file
              val fd = handles[index].fileDescriptor
              val input = cancellableInput(fd) { coroutineContext.ensureActive() }
              output.use {
                copyBounded(input, output, limit, write = { bytes, count -> attempt.write(output, bytes, count) }) {
                  coroutineContext.ensureActive()
                  if (attempt.isWithdrawn()) throw CancellationException()
                }
              }
            }
            val job = coroutineContext[Job]!!
            models.importWire(target.id, files) { !job.isActive || attempt.isWithdrawn() }.use { stage ->
              models.activate(stage, target.engine, commit = attempt::commit) { !job.isActive || attempt.isWithdrawn() }
            }
            TranslationProviderService.installedModelsChanged()
          } finally {
            handles.forEach {
              try {
                it.close()
              } catch (_: IOException) {
              }
            }
            var failed = false
            files.values.forEach { if (it.exists() && !it.delete()) failed = true }
            if (failed) throw IOException()
          }
        }
        statusMessage = getString(R.string.model_setup_import_success)
      } catch (_: CancellationException) {
        throw CancellationException()
      } catch (_: Exception) {
        statusMessage = getString(R.string.model_setup_import_failed)
      } finally {
        release()
        setupEnabled = true
        refreshInstalled()
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelSetupRoot(
  isTargetedMode: Boolean,
  initialAdvancedMode: Boolean,
  targetPack: ModelPack?,
  manualImportPack: ModelPack?,
  bundles: List<LanguageBundle>,
  packs: List<ModelPack>,
  installedPackIds: Set<String>,
  setupEnabled: Boolean,
  statusMessage: String,
  selectedFileCount: Int,
  activeDownload: ActiveModelDownload?,
  onBack: () -> Unit,
  onBrowseAllLanguages: () -> Unit,
  onDownloadBundle: (LanguageBundle) -> Unit,
  onDownloadPack: (ModelPack) -> Unit,
  onCancelDownload: () -> Unit,
  onStartManualImportForPack: (ModelPack) -> Unit,
  onChooseNextImportFile: (ModelPack) -> Unit,
  onRemoveLanguage: (LanguageBundle) -> Unit,
  onRemovePack: (ModelPack) -> Unit,
) {
  var advancedMode by rememberSaveable { mutableStateOf(initialAdvancedMode) }
  var pendingRemoval by remember { mutableStateOf<PendingRemoval?>(null) }

  Scaffold(
    containerColor = appCanvasColor(),
    topBar = {
      TopAppBar(
        title = {
          Text(
            text = stringResource(R.string.model_setup_title),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        },
        colors =
          TopAppBarDefaults.topAppBarColors(
            containerColor = appCanvasColor(),
          ),
        navigationIcon = {
          IconButton(
            onClick = onBack,
            modifier = Modifier.size(48.dp),
          ) {
            Icon(
              painter = painterResource(id = R.drawable.arrow_back),
              contentDescription = stringResource(R.string.a11y_back),
            )
          }
        },
        actions = {
          if (manualImportPack == null || isTargetedMode) {
            AdvancedModeFilterChip(
              selected = advancedMode,
              onToggle = { advancedMode = !advancedMode },
              modifier = Modifier.padding(end = 12.dp),
            )
          }
        },
      )
    },
  ) { paddingValues ->
    val contentModifier = Modifier.fillMaxSize().padding(paddingValues).imePadding()
    when {
      packs.isEmpty() -> {
        EmptyCatalogCard(modifier = contentModifier)
      }

      isTargetedMode && targetPack != null -> {
        val targetTag = if (targetPack.source == ENGLISH_TAG) targetPack.target else targetPack.source
        val targetBundle = remember(bundles, targetTag) { bundles.firstOrNull { it.languageTag == targetTag } }
        TargetedModelSetupView(
          pack = targetPack,
          bundle = targetBundle,
          advancedMode = advancedMode,
          installedPackIds = installedPackIds,
          setupEnabled = setupEnabled,
          statusMessage = statusMessage,
          selectedFileCount = selectedFileCount,
          activeDownload = activeDownload,
          onDownloadBundle = onDownloadBundle,
          onDownloadPack = onDownloadPack,
          onCancelDownload = onCancelDownload,
          onChooseNextImportFile = { onChooseNextImportFile(targetPack) },
          onRequestRemove = { pendingRemoval = it },
          onBrowseAllLanguages = onBrowseAllLanguages,
          modifier = contentModifier,
        )
      }

      manualImportPack != null -> {
        ManualImportDetailView(
          pack = manualImportPack,
          isInstalled = manualImportPack.id in installedPackIds,
          setupEnabled = setupEnabled,
          activeDownloadActive = activeDownload != null,
          statusMessage = statusMessage,
          selectedFileCount = selectedFileCount,
          onChooseNextImportFile = { onChooseNextImportFile(manualImportPack) },
          onBackToList = onBack,
          modifier = contentModifier,
        )
      }

      else -> {
        LanguageCatalogSetupView(
          bundles = bundles,
          packs = packs,
          advancedMode = advancedMode,
          installedPackIds = installedPackIds,
          setupEnabled = setupEnabled,
          statusMessage = statusMessage,
          activeDownload = activeDownload,
          onDownloadBundle = onDownloadBundle,
          onDownloadPack = onDownloadPack,
          onCancelDownload = onCancelDownload,
          onStartManualImport = onStartManualImportForPack,
          onRequestRemove = { pendingRemoval = it },
          modifier = contentModifier,
        )
      }
    }
  }

  pendingRemoval?.let { pending ->
    when (pending) {
      is PendingRemoval.Language -> {
        AlertDialog(
          onDismissRequest = { pendingRemoval = null },
          title = { Text(stringResource(R.string.model_setup_confirm_remove_title, pending.displayName)) },
          text = { Text(stringResource(R.string.model_setup_confirm_remove_language, pending.displayName)) },
          confirmButton = {
            TextButton(
              onClick = {
                onRemoveLanguage(pending.bundle)
                pendingRemoval = null
              },
              colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
              Text(stringResource(R.string.model_setup_remove_confirmed))
            }
          },
          dismissButton = {
            TextButton(onClick = { pendingRemoval = null }) {
              Text(stringResource(R.string.common_cancel))
            }
          },
        )
      }

      is PendingRemoval.Pack -> {
        AlertDialog(
          onDismissRequest = { pendingRemoval = null },
          title = { Text(stringResource(R.string.model_setup_confirm_remove_title, pending.directionLabel)) },
          text = { Text(stringResource(R.string.model_setup_confirm_remove, pending.directionLabel)) },
          confirmButton = {
            TextButton(
              onClick = {
                onRemovePack(pending.pack)
                pendingRemoval = null
              },
              colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
              Text(stringResource(R.string.model_setup_remove_confirmed))
            }
          },
          dismissButton = {
            TextButton(onClick = { pendingRemoval = null }) {
              Text(stringResource(R.string.common_cancel))
            }
          },
        )
      }
    }
  }
}

@Composable
private fun EmptyCatalogCard(modifier: Modifier = Modifier) {
  Column(
    modifier = modifier.padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    AppCard(modifier = Modifier.fillMaxWidth()) {
      Text(
        text = stringResource(R.string.model_setup_no_packs),
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(20.dp),
      )
    }
  }
}

@Composable
private fun TargetedModelSetupView(
  pack: ModelPack,
  bundle: LanguageBundle?,
  advancedMode: Boolean,
  installedPackIds: Set<String>,
  setupEnabled: Boolean,
  statusMessage: String,
  selectedFileCount: Int,
  activeDownload: ActiveModelDownload?,
  onDownloadBundle: (LanguageBundle) -> Unit,
  onDownloadPack: (ModelPack) -> Unit,
  onCancelDownload: () -> Unit,
  onChooseNextImportFile: () -> Unit,
  onRequestRemove: (PendingRemoval) -> Unit,
  onBrowseAllLanguages: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val languageName =
    remember(bundle, pack) {
      (bundle?.languageTag ?: if (pack.source == ENGLISH_TAG) pack.target else pack.source).languageLabel(context)
    }
  val directionLabel = remember(pack) { formatDirectionArrow(context, pack) }
  val packInstalled = pack.id in installedPackIds
  val bundleState = remember(bundle, installedPackIds) { bundle?.installState(installedPackIds) }
  val showBundleScope = !advancedMode && bundle != null

  val heading = if (showBundleScope) languageName else directionLabel
  val subtitle =
    if (showBundleScope && bundle != null) {
      val sizeStr = Formatter.formatShortFileSize(context, bundle.totalWireBytes)
      if (bundle.isOneWayOnly) {
        stringResource(R.string.model_setup_target_one_way_subtitle, sizeStr)
      } else {
        stringResource(R.string.model_setup_target_bundle_subtitle, sizeStr)
      }
    } else {
      val packBytes = pack.assets.sumOf { it.wire.length }
      stringResource(
        R.string.model_setup_target_direction_subtitle,
        Formatter.formatShortFileSize(context, packBytes),
      )
    }

  val isScopeFullyInstalled =
    if (showBundleScope && bundleState != null) {
      bundleState is LanguageInstallState.Installed
    } else {
      packInstalled
    }
  val hasAnyScopeInstalled =
    if (showBundleScope && bundleState != null) {
      bundleState !is LanguageInstallState.NotInstalled
    } else {
      packInstalled
    }

  Column(
    modifier =
      modifier
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    AppCard(modifier = Modifier.fillMaxWidth()) {
      Column(
        modifier = Modifier.fillMaxWidth().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Text(
              text = heading,
              style = MaterialTheme.typography.headlineSmall,
              color = MaterialTheme.colorScheme.onSurface,
              modifier = Modifier.weight(1f, fill = false),
            )
            if (isScopeFullyInstalled) {
              VerifiedPill()
            }
          }
          Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }

        if (activeDownload != null) {
          DownloadProgressBlock(
            download = activeDownload,
            onCancel = onCancelDownload,
          )
        }

        if (statusMessage.isNotBlank()) {
          Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
          ) {
            Text(
              text = statusMessage,
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurface,
              modifier =
                Modifier
                  .padding(horizontal = 14.dp, vertical = 12.dp)
                  .semantics { liveRegion = LiveRegionMode.Polite },
            )
          }
        }

        if (!isScopeFullyInstalled) {
          val downloadLabel =
            if (showBundleScope && bundle != null) {
              val missingBytes =
                when (val s = bundleState) {
                  is LanguageInstallState.PartiallyInstalled ->
                    s.missing.sumOf { m -> m.assets.sumOf { it.wire.length } }
                  else -> bundle.totalWireBytes
                }
              val formattedSize = Formatter.formatShortFileSize(context, missingBytes)
              if (bundleState is LanguageInstallState.PartiallyInstalled) {
                stringResource(R.string.model_setup_complete_language, formattedSize)
              } else {
                stringResource(R.string.model_setup_download_language_size, languageName, formattedSize)
              }
            } else {
              val packBytes = pack.assets.sumOf { it.wire.length }
              stringResource(R.string.model_setup_download_size, Formatter.formatShortFileSize(context, packBytes))
            }

          Button(
            onClick = {
              if (showBundleScope && bundle != null) {
                onDownloadBundle(bundle)
              } else {
                onDownloadPack(pack)
              }
            },
            enabled = setupEnabled && activeDownload == null,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
          ) {
            Text(text = downloadLabel)
          }
        }

        HorizontalDivider(
          thickness = 1.dp,
          color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )

        ManualImportChecklist(
          pack = pack,
          selectedFileCount = selectedFileCount,
          isInstalled = packInstalled,
          setupEnabled = setupEnabled && activeDownload == null,
          onChooseFile = onChooseNextImportFile,
        )

        if (hasAnyScopeInstalled) {
          OutlinedButton(
            onClick = {
              if (showBundleScope && bundle != null) {
                onRequestRemove(PendingRemoval.Language(bundle = bundle, displayName = languageName))
              } else {
                onRequestRemove(PendingRemoval.Pack(pack = pack, directionLabel = directionLabel))
              }
            },
            enabled = setupEnabled && activeDownload == null,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            colors =
              ButtonDefaults.outlinedButtonColors(
                contentColor = MaterialTheme.colorScheme.error,
              ),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
          ) {
            Text(text = stringResource(R.string.model_setup_remove))
          }
        }
      }
    }

    TextButton(
      onClick = onBrowseAllLanguages,
      enabled = activeDownload == null,
      modifier = Modifier.align(Alignment.CenterHorizontally).heightIn(min = 48.dp),
    ) {
      Text(text = stringResource(R.string.model_setup_all_languages))
    }
  }
}

@Composable
private fun ManualImportDetailView(
  pack: ModelPack,
  isInstalled: Boolean,
  setupEnabled: Boolean,
  activeDownloadActive: Boolean,
  statusMessage: String,
  selectedFileCount: Int,
  onChooseNextImportFile: () -> Unit,
  onBackToList: () -> Unit,
  modifier: Modifier = Modifier,
) {
  BackHandler(enabled = !activeDownloadActive) {
    onBackToList()
  }
  val context = LocalContext.current
  val directionLabel = remember(pack) { formatDirectionArrow(context, pack) }
  Column(
    modifier =
      modifier
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    AppCard(modifier = Modifier.fillMaxWidth()) {
      Column(
        modifier = Modifier.fillMaxWidth().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(
            text = directionLabel,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text = stringResource(R.string.model_setup_import_step_title),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }

        if (statusMessage.isNotBlank()) {
          Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
          ) {
            Text(
              text = statusMessage,
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurface,
              modifier =
                Modifier
                  .padding(horizontal = 14.dp, vertical = 12.dp)
                  .semantics { liveRegion = LiveRegionMode.Polite },
            )
          }
        }

        ManualImportChecklist(
          pack = pack,
          selectedFileCount = selectedFileCount,
          isInstalled = isInstalled,
          setupEnabled = setupEnabled,
          onChooseFile = onChooseNextImportFile,
        )

        TextButton(
          onClick = onBackToList,
          modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
          Text(text = stringResource(R.string.common_back))
        }
      }
    }
  }
}

@Composable
private fun ManualImportChecklist(
  pack: ModelPack,
  selectedFileCount: Int,
  isInstalled: Boolean,
  setupEnabled: Boolean,
  onChooseFile: () -> Unit,
) {
  val fileNames =
    remember(pack) {
      pack.assets.map { Uri.parse(it.url).lastPathSegment ?: it.id }
    }
  val currentStep = selectedFileCount.coerceIn(0, (fileNames.size - 1).coerceAtLeast(0))

  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = stringResource(R.string.model_setup_import_step_title),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
      )
      if (fileNames.isNotEmpty()) {
        Text(
          text =
            stringResource(
              R.string.model_setup_import_step_progress,
              (selectedFileCount + 1).coerceAtMost(fileNames.size),
              fileNames.size,
            ),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }

    fileNames.forEachIndexed { index, name ->
      val done = index < selectedFileCount
      val current = index == currentStep && selectedFileCount < fileNames.size
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Surface(
          shape = RoundedCornerShape(12.dp),
          color =
            when {
              done -> MaterialTheme.colorScheme.secondaryContainer
              current -> MaterialTheme.colorScheme.primaryContainer
              else -> MaterialTheme.colorScheme.surfaceContainerHigh
            },
          modifier = Modifier.size(24.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
          ) {
            if (done) {
              Icon(
                painter = painterResource(id = R.drawable.check_plain),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(14.dp),
              )
            } else {
              Text(
                text = (index + 1).toString(),
                style = MaterialTheme.typography.labelSmall,
                color =
                  if (current) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                  } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                  },
              )
            }
          }
        }
        Text(
          text = name,
          style = MaterialTheme.typography.bodySmall,
          fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
          color =
            if (current) {
              MaterialTheme.colorScheme.onSurface
            } else {
              MaterialTheme.colorScheme.onSurfaceVariant
            },
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
      }
    }

    OutlinedButton(
      onClick = onChooseFile,
      enabled = setupEnabled,
      modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) {
      Text(
        text =
          stringResource(
            if (isInstalled) R.string.model_setup_replace else R.string.model_setup_choose,
          ),
      )
    }
  }
}

@Composable
private fun LanguageCatalogSetupView(
  bundles: List<LanguageBundle>,
  packs: List<ModelPack>,
  advancedMode: Boolean,
  installedPackIds: Set<String>,
  setupEnabled: Boolean,
  statusMessage: String,
  activeDownload: ActiveModelDownload?,
  onDownloadBundle: (LanguageBundle) -> Unit,
  onDownloadPack: (ModelPack) -> Unit,
  onCancelDownload: () -> Unit,
  onStartManualImport: (ModelPack) -> Unit,
  onRequestRemove: (PendingRemoval) -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val listState = rememberLazyListState()
  var query by rememberSaveable { mutableStateOf("") }
  val normalizedQuery = query.trim().lowercase()

  val sortedBundles =
    remember(bundles, normalizedQuery) {
      bundles
        .map { bundle -> bundle to bundle.languageTag.languageLabel(context) }
        .sortedBy { it.second.lowercase() }
        .filter { (bundle, label) ->
          normalizedQuery.isBlank() ||
            label.lowercase().contains(normalizedQuery) ||
            bundle.languageTag.lowercase().contains(normalizedQuery)
        }
    }

  val sortedPacks =
    remember(packs, normalizedQuery) {
      packs
        .map { pack -> pack to formatDirectionArrow(context, pack) }
        .sortedBy { it.second.lowercase() }
        .filter { (pack, label) ->
          normalizedQuery.isBlank() ||
            label.lowercase().contains(normalizedQuery) ||
            pack.source.lowercase().contains(normalizedQuery) ||
            pack.target.lowercase().contains(normalizedQuery)
        }
    }

  Column(
    modifier = modifier.padding(horizontal = 16.dp),
  ) {
    OutlinedTextField(
      value = query,
      onValueChange = { query = it },
      modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp),
      singleLine = true,
      shape = RoundedCornerShape(28.dp),
      colors =
        OutlinedTextFieldDefaults.colors(
          focusedContainerColor = appCardColor(),
          unfocusedContainerColor = appCardColor(),
          focusedBorderColor = MaterialTheme.colorScheme.primary,
          unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
        ),
      placeholder = {
        Text(
          text = stringResource(R.string.model_setup_search),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      },
      leadingIcon = {
        Icon(
          imageVector = Icons.Filled.Search,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      },
      trailingIcon =
        if (query.isNotEmpty()) {
          {
            IconButton(
              onClick = { query = "" },
              modifier = Modifier.size(48.dp),
            ) {
              Icon(
                painter = painterResource(id = R.drawable.cancel),
                contentDescription = stringResource(R.string.a11y_clear_search),
                modifier = Modifier.size(20.dp),
              )
            }
          }
        } else {
          null
        },
    )

    val showTopDownloadCard =
      activeDownload != null &&
        if (!advancedMode) {
          sortedBundles.none { (bundle, _) -> bundle.languageTag == activeDownload.key }
        } else {
          sortedPacks.none { (pack, _) -> pack.id == activeDownload.key }
        }
    if (showTopDownloadCard && activeDownload != null) {
      ActiveDownloadCard(
        download = activeDownload,
        onCancel = onCancelDownload,
        modifier = Modifier.padding(bottom = 8.dp),
      )
    }

    LazyColumn(
      state = listState,
      modifier = Modifier.fillMaxSize(),
      contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      if (statusMessage.isNotBlank()) {
        item(key = "status-banner") {
          Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(),
          ) {
            Text(
              text = statusMessage,
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurface,
              modifier =
                Modifier
                  .padding(horizontal = 16.dp, vertical = 12.dp)
                  .semantics { liveRegion = LiveRegionMode.Polite },
            )
          }
        }
      }

      if (!advancedMode) {
        val installedBundles =
          sortedBundles.filter { (bundle, _) ->
            bundle.installState(installedPackIds) !is LanguageInstallState.NotInstalled
          }
        val availableBundles =
          sortedBundles.filter { (bundle, _) ->
            bundle.installState(installedPackIds) is LanguageInstallState.NotInstalled
          }

        if (sortedBundles.isEmpty() && query.isNotBlank()) {
          item(key = "empty-search") {
            SetupEmptySearchCard(query = query.trim(), onClear = { query = "" })
          }
        }

        if (installedBundles.isNotEmpty()) {
          val installedBytes =
            installedBundles.sumOf { (bundle, _) ->
              bundle.allPacks
                .filter { it.id in installedPackIds }
                .sumOf { p -> p.assets.sumOf { it.wire.length } }
            }
          item(key = "header-installed-bundles") {
            val countText =
              pluralStringResource(
                R.plurals.langmgr_installed_language_count,
                installedBundles.size,
                installedBundles.size,
              )
            SetupSectionHeader(
              title = stringResource(R.string.langmgr_section_installed),
              summary =
                stringResource(
                  R.string.langmgr_installed_summary,
                  countText,
                  Formatter.formatShortFileSize(context, installedBytes),
                ),
              accent = true,
            )
          }
          items(installedBundles, key = { (bundle, _) -> "bundle-${bundle.languageTag}" }) { (bundle, label) ->
            BundleSetupCard(
              bundle = bundle,
              displayName = label,
              installState = bundle.installState(installedPackIds),
              activeDownload = activeDownload?.takeIf { it.key == bundle.languageTag },
              actionsEnabled = setupEnabled && activeDownload == null,
              onDownload = { onDownloadBundle(bundle) },
              onCancel = onCancelDownload,
              onRemove = { onRequestRemove(PendingRemoval.Language(bundle = bundle, displayName = label)) },
            )
          }
        }

        if (availableBundles.isNotEmpty()) {
          item(key = "header-available-bundles") {
            SetupSectionHeader(
              title = stringResource(R.string.langmgr_section_available),
              summary = availableBundles.size.toString(),
              accent = false,
            )
          }
          items(availableBundles, key = { (bundle, _) -> "bundle-${bundle.languageTag}" }) { (bundle, label) ->
            BundleSetupCard(
              bundle = bundle,
              displayName = label,
              installState = bundle.installState(installedPackIds),
              activeDownload = activeDownload?.takeIf { it.key == bundle.languageTag },
              actionsEnabled = setupEnabled && activeDownload == null,
              onDownload = { onDownloadBundle(bundle) },
              onCancel = onCancelDownload,
              onRemove = { onRequestRemove(PendingRemoval.Language(bundle = bundle, displayName = label)) },
            )
          }
        }
      } else {
        val installedPacks = sortedPacks.filter { (pack, _) -> pack.id in installedPackIds }
        val availablePacks = sortedPacks.filter { (pack, _) -> pack.id !in installedPackIds }

        if (sortedPacks.isEmpty() && query.isNotBlank()) {
          item(key = "empty-search-packs") {
            SetupEmptySearchCard(query = query.trim(), onClear = { query = "" })
          }
        }

        if (installedPacks.isNotEmpty()) {
          val installedBytes =
            installedPacks.sumOf { (pack, _) -> pack.assets.sumOf { it.wire.length } }
          item(key = "header-installed-packs") {
            SetupSectionHeader(
              title = stringResource(R.string.langmgr_section_installed),
              summary =
                stringResource(
                  R.string.langmgr_installed_summary,
                  installedPacks.size.toString(),
                  Formatter.formatShortFileSize(context, installedBytes),
                ),
              accent = true,
            )
          }
          items(installedPacks, key = { (pack, _) -> "pack-${pack.id}" }) { (pack, label) ->
            DirectionPackSetupCard(
              pack = pack,
              directionLabel = label,
              isInstalled = true,
              activeDownload = activeDownload?.takeIf { it.key == pack.id },
              actionsEnabled = setupEnabled && activeDownload == null,
              onDownload = { onDownloadPack(pack) },
              onCancel = onCancelDownload,
              onImportManual = { onStartManualImport(pack) },
              onRemove = { onRequestRemove(PendingRemoval.Pack(pack = pack, directionLabel = label)) },
            )
          }
        }

        if (availablePacks.isNotEmpty()) {
          item(key = "header-available-packs") {
            SetupSectionHeader(
              title = stringResource(R.string.langmgr_section_available),
              summary = availablePacks.size.toString(),
              accent = false,
            )
          }
          items(availablePacks, key = { (pack, _) -> "pack-${pack.id}" }) { (pack, label) ->
            DirectionPackSetupCard(
              pack = pack,
              directionLabel = label,
              isInstalled = false,
              activeDownload = activeDownload?.takeIf { it.key == pack.id },
              actionsEnabled = setupEnabled && activeDownload == null,
              onDownload = { onDownloadPack(pack) },
              onCancel = onCancelDownload,
              onImportManual = { onStartManualImport(pack) },
              onRemove = { onRequestRemove(PendingRemoval.Pack(pack = pack, directionLabel = label)) },
            )
          }
        }
      }
    }
  }
}

@Composable
private fun BundleSetupCard(
  bundle: LanguageBundle,
  displayName: String,
  installState: LanguageInstallState,
  activeDownload: ActiveModelDownload?,
  actionsEnabled: Boolean,
  onDownload: () -> Unit,
  onCancel: () -> Unit,
  onRemove: () -> Unit,
) {
  val context = LocalContext.current
  val sizeText = Formatter.formatShortFileSize(context, bundle.totalWireBytes)
  val subtitle =
    when (installState) {
      LanguageInstallState.Installed -> {
        val ready = stringResource(R.string.langmgr_status_ready_size, sizeText)
        if (bundle.isOneWayOnly) {
          stringResource(R.string.langmgr_size_with_note, ready, stringResource(R.string.langmgr_one_way_only))
        } else {
          ready
        }
      }

      is LanguageInstallState.PartiallyInstalled -> {
        val missingBytes = installState.missing.sumOf { p -> p.assets.sumOf { it.wire.length } }
        stringResource(R.string.langmgr_partial_add_both, Formatter.formatShortFileSize(context, missingBytes))
      }

      LanguageInstallState.NotInstalled ->
        if (bundle.isOneWayOnly) {
          stringResource(R.string.langmgr_size_with_note, sizeText, stringResource(R.string.langmgr_one_way_only))
        } else {
          sizeText
        }
    }

  AppCard(modifier = Modifier.fillMaxWidth()) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(
          modifier = Modifier.weight(1f).padding(end = 8.dp),
          verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Text(
              text = displayName,
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colorScheme.onSurface,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.weight(1f, fill = false),
            )
            if (installState is LanguageInstallState.Installed) {
              VerifiedPill()
            }
          }
          Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color =
              if (installState is LanguageInstallState.PartiallyInstalled) {
                MaterialTheme.colorScheme.tertiary
              } else {
                MaterialTheme.colorScheme.onSurfaceVariant
              },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }

        if (activeDownload == null) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End,
          ) {
            if (installState !is LanguageInstallState.Installed) {
              IconButton(
                onClick = onDownload,
                enabled = actionsEnabled,
                modifier = Modifier.size(48.dp),
              ) {
                Icon(
                  painter = painterResource(id = R.drawable.download),
                  contentDescription =
                    stringResource(
                      if (installState is LanguageInstallState.PartiallyInstalled) {
                        R.string.langmgr_complete_language
                      } else {
                        R.string.a11y_download
                      },
                    ),
                  tint = MaterialTheme.colorScheme.primary,
                  modifier = Modifier.size(22.dp),
                )
              }
            }
            if (installState !is LanguageInstallState.NotInstalled) {
              IconButton(
                onClick = onRemove,
                enabled = actionsEnabled,
                modifier = Modifier.size(48.dp),
              ) {
                Icon(
                  painter = painterResource(id = R.drawable.delete),
                  contentDescription = stringResource(R.string.a11y_delete_language),
                  tint = MaterialTheme.colorScheme.onSurfaceVariant,
                  modifier = Modifier.size(20.dp),
                )
              }
            }
          }
        }
      }

      if (activeDownload != null) {
        DownloadProgressBlock(
          download = activeDownload,
          onCancel = onCancel,
        )
      }
    }
  }
}

@Composable
private fun DirectionPackSetupCard(
  pack: ModelPack,
  directionLabel: String,
  isInstalled: Boolean,
  activeDownload: ActiveModelDownload?,
  actionsEnabled: Boolean,
  onDownload: () -> Unit,
  onCancel: () -> Unit,
  onImportManual: () -> Unit,
  onRemove: () -> Unit,
) {
  val context = LocalContext.current
  val sizeText = Formatter.formatShortFileSize(context, pack.assets.sumOf { it.wire.length })
  val subtitle =
    if (isInstalled) {
      stringResource(R.string.langmgr_status_ready_size, sizeText)
    } else {
      sizeText
    }

  AppCard(modifier = Modifier.fillMaxWidth()) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(
          modifier = Modifier.weight(1f).padding(end = 8.dp),
          verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Text(
              text = directionLabel,
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colorScheme.onSurface,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.weight(1f, fill = false),
            )
            if (isInstalled) {
              VerifiedPill()
            }
          }
          Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }

        if (activeDownload == null) {
          if (isInstalled) {
            IconButton(
              onClick = onRemove,
              enabled = actionsEnabled,
              modifier = Modifier.size(48.dp),
            ) {
              Icon(
                painter = painterResource(id = R.drawable.delete),
                contentDescription = stringResource(R.string.a11y_delete),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
              )
            }
          } else {
            IconButton(
              onClick = onDownload,
              enabled = actionsEnabled,
              modifier = Modifier.size(48.dp),
            ) {
              Icon(
                painter = painterResource(id = R.drawable.download),
                contentDescription = stringResource(R.string.a11y_download),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
              )
            }
          }
        }
      }

      if (activeDownload != null) {
        DownloadProgressBlock(
          download = activeDownload,
          onCancel = onCancel,
        )
      } else {
        TextButton(
          onClick = onImportManual,
          enabled = actionsEnabled,
          modifier = Modifier.heightIn(min = 48.dp),
          contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        ) {
          Icon(
            painter = painterResource(id = R.drawable.folder),
            contentDescription = null,
            modifier = Modifier.padding(end = 8.dp).size(18.dp),
          )
          Text(text = stringResource(R.string.model_setup_import_manual))
        }
      }
    }
  }
}

@Composable
private fun ActiveDownloadCard(
  download: ActiveModelDownload,
  onCancel: () -> Unit,
  modifier: Modifier = Modifier,
) {
  AppCard(modifier = modifier.fillMaxWidth()) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Text(
        text = download.label,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      DownloadProgressBlock(
        download = download,
        onCancel = onCancel,
      )
    }
  }
}

@Composable
private fun DownloadProgressBlock(
  download: ActiveModelDownload,
  onCancel: () -> Unit,
) {
  val percent = (download.fraction * 100f).roundToInt()
  Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = stringResource(R.string.model_setup_downloading_percent, percent),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.primary,
      )
      TextButton(
        onClick = onCancel,
        modifier = Modifier.heightIn(min = 40.dp),
      ) {
        Text(text = stringResource(R.string.model_setup_cancel_download))
      }
    }
    LinearProgressIndicator(
      progress = { download.fraction },
      modifier = Modifier.fillMaxWidth().height(4.dp),
      color = MaterialTheme.colorScheme.primary,
      trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    )
  }
}

@Composable
private fun VerifiedPill() {
  Surface(
    shape = RoundedCornerShape(8.dp),
    color = MaterialTheme.colorScheme.secondaryContainer,
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Icon(
        painter = painterResource(id = R.drawable.check),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.size(12.dp),
      )
      Text(
        text = stringResource(R.string.langmgr_verified),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
      )
    }
  }
}

@Composable
private fun SetupSectionHeader(
  title: String,
  summary: String,
  accent: Boolean,
) {
  Row(
    modifier =
      Modifier
        .fillMaxWidth()
        .padding(top = 12.dp, bottom = 2.dp, start = 4.dp, end = 4.dp),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      text = title,
      style = MaterialTheme.typography.titleSmall,
      fontWeight = FontWeight.SemiBold,
      color = if (accent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
      text = summary,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@Composable
private fun SetupEmptySearchCard(
  query: String,
  onClear: () -> Unit,
) {
  AppCard(modifier = Modifier.fillMaxWidth()) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 28.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        text = stringResource(R.string.langmgr_empty_search, query),
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
      )
      FilledTonalButton(
        onClick = onClear,
        modifier = Modifier.heightIn(min = 48.dp),
      ) {
        Text(stringResource(R.string.langmgr_clear_search))
      }
    }
  }
}

private fun formatDirectionArrow(
  context: Context,
  pack: ModelPack,
): String =
  context.getString(
    R.string.model_setup_direction_arrow,
    pack.source.languageLabel(context),
    pack.target.languageLabel(context),
  )

internal fun cancellableInput(
  fd: FileDescriptor,
  check: () -> Unit,
): InputStream =
  object : InputStream() {
    override fun read(): Int {
      val one = ByteArray(1)
      return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
    }

    override fun read(
      buffer: ByteArray,
      offset: Int,
      length: Int,
    ): Int {
      val event =
        StructPollfd().apply {
          this.fd = fd
          events = OsConstants.POLLIN.toShort()
        }
      while (true) {
        check()
        if (Os.poll(arrayOf(event), 250) == 0) continue
        try {
          val count = Os.read(fd, buffer, offset, length)
          return if (count == 0) -1 else count
        } catch (error: ErrnoException) {
          if (error.errno != OsConstants.EAGAIN) throw IOException("Cannot read model file", error)
        }
      }
    }
  }

internal fun copyBounded(
  input: InputStream,
  output: OutputStream,
  limit: Long,
  write: (ByteArray, Int) -> Unit = { bytes, count -> output.write(bytes, 0, count) },
  check: () -> Unit,
) {
  val buffer = ByteArray(65536)
  var count = 0L
  while (true) {
    check()
    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - count + 1).toInt())
    if (n < 0) break
    if (n == 0) continue
    check()
    count += n
    if (count > limit) throw IOException()
    write(buffer, n)
  }
  if (count != limit) throw IOException()
}

internal fun shouldDiscardRestoredResult(
  savedCount: Int,
  hasSelection: Boolean,
  pending: Boolean,
): Boolean = savedCount > 0 && !hasSelection && pending
