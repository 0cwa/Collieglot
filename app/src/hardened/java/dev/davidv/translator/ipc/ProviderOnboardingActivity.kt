// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.ipc

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.davidv.translator.R
import dev.davidv.translator.SettingsManager
import dev.davidv.translator.TranslatorApplication
import dev.davidv.translator.ui.ModelSetupActivity
import dev.davidv.translator.ui.components.AppCard
import dev.davidv.translator.ui.languageLabel
import dev.davidv.translator.ui.theme.TranslatorTheme
import dev.davidv.translator.ui.theme.appCanvasColor
import dev.davidv.translator.ui.theme.resolveDarkTheme

private data class OnboardingUiState(
  val appName: String,
  val packageName: String,
  val hasGrant: Boolean,
  val showSetup: Boolean,
  val setupButtonLabel: String,
  val setupEnabled: Boolean = true,
  val grantFirstWarning: Boolean = false,
)

/** Explicit, result-based onboarding. The calling activity, package install and signer are rechecked. */
class ProviderOnboardingActivity : ComponentActivity() {
  private var caller: ProviderCaller? = null
  private var sourceTag: String? = null
  private var targetTag: String? = null
  private var hasGrant = false
  private var uiState by mutableStateOf<OnboardingUiState?>(null)

  override fun onCreate(savedInstanceState: Bundle?) {
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    if (!runCatching { readRequest() }.getOrDefault(false)) {
      setResult(Activity.RESULT_CANCELED)
      finish()
      return
    }
    refreshState()
    if (isFinishing) return
    if (hasGrant && routeReady()) {
      finishWith(if (sourceTag == null) STATE_GRANTED else STATE_ROUTE_READY)
      return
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
        uiState?.let { state ->
          ProviderOnboardingScreen(
            state = state,
            onApprove = ::approve,
            onSetup = ::startSetup,
            onDismiss = ::dismissOnboarding,
          )
        }
      }
    }
  }

  private fun readRequest(): Boolean {
    val source = intent ?: return false
    val component = callingActivity ?: return false
    val forbiddenFlags =
      Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or
        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_FORWARD_RESULT
    if (source.data != null || source.clipData != null || source.flags and forbiddenFlags != 0) return false
    val extras = source.extras ?: Bundle.EMPTY
    val allowed = setOf(EXTRA_SOURCE_TAG, EXTRA_TARGET_TAG, EXTRA_CLIENT_PROTOCOL_VERSION)
    if (extras.keySet().any { it !in allowed } || extras.containsKey(Intent.EXTRA_TEXT) ||
      extras.containsKey(Intent.EXTRA_PROCESS_TEXT) || extras.containsKey(Intent.EXTRA_STREAM) ||
      extras.containsKey(Intent.EXTRA_HTML_TEXT) || extras.containsKey(Intent.EXTRA_SUBJECT)
    ) {
      return false
    }
    if (source.action != ONBOARD_OR_SETUP_ACTION) return false
    val hasSource = extras.containsKey(EXTRA_SOURCE_TAG)
    val hasTarget = extras.containsKey(EXTRA_TARGET_TAG)
    if (hasSource != hasTarget) return false
    if (extras.containsKey(EXTRA_CLIENT_PROTOCOL_VERSION) && extras.get(EXTRA_CLIENT_PROTOCOL_VERSION) !is Int) return false
    val version = extras.getInt(EXTRA_CLIENT_PROTOCOL_VERSION, 1)
    if (version < 1) return false
    val sourceValue = if (hasSource) extras.get(EXTRA_SOURCE_TAG) as? String ?: return false else null
    val targetValue = if (hasTarget) extras.get(EXTRA_TARGET_TAG) as? String ?: return false else null
    if (sourceValue != null &&
      (!TranslationProviderService.validOnboardingTag(sourceValue) || !TranslationProviderService.validOnboardingTag(targetValue!!) || sourceValue == targetValue)
    ) {
      return false
    }
    val uid =
      try {
        packageManager.getApplicationInfo(component.packageName, 0).uid
      } catch (_: Exception) {
        return false
      }
    val identity = ProviderTrust.resolvePackage(this, uid, component.packageName) ?: return false
    caller = identity
    sourceTag = sourceValue
    targetTag = targetValue
    hasGrant = TranslationProviderService.isGranted(this, identity)
    return true
  }

  private fun refreshState() {
    val identity = caller?.let { ProviderTrust.resolvePackage(this, it.uid, it.packageName) }
    if (identity == null) {
      setResult(Activity.RESULT_CANCELED)
      finish()
      return
    }
    caller = identity
    hasGrant = TranslationProviderService.isGranted(this, identity)
    val showSetup = ProviderOnboardingPolicy.shouldOfferSetup(hasGrant, sourceTag, routeReady(), setupAvailable())
    uiState =
      OnboardingUiState(
        appName = resolveClientAppName(identity.packageName),
        packageName = identity.packageName,
        hasGrant = hasGrant,
        showSetup = showSetup,
        setupButtonLabel = buildSetupButtonLabel(),
      )
  }

  private fun resolveClientAppName(packageName: String): String =
    runCatching {
      val appInfo = packageManager.getApplicationInfo(packageName, 0)
      packageManager.getApplicationLabel(appInfo).toString().takeIf { it.isNotBlank() }
    }.getOrNull() ?: getString(R.string.provider_default_client_name)

  private fun buildSetupButtonLabel(): String {
    val source = sourceTag
    val target = targetTag
    if (source == null || target == null) {
      return getString(R.string.provider_setup)
    }
    return when {
      source == ENGLISH_TAG -> getString(R.string.provider_download_language, target.languageLabel(this))
      target == ENGLISH_TAG -> getString(R.string.provider_download_language, source.languageLabel(this))
      else -> getString(R.string.provider_download_direction, source.languageLabel(this), target.languageLabel(this))
    }
  }

  private fun approve() {
    val identity = caller?.let { ProviderTrust.resolvePackage(this, it.uid, it.packageName) } ?: return finish()
    TranslationProviderService.grant(this, identity)
    hasGrant = true
    val resultState =
      when {
        sourceTag == null -> STATE_GRANTED
        routeReady() -> STATE_ROUTE_READY
        else -> STATE_NEEDS_SETUP
      }
    finishWith(resultState)
  }

  private fun startSetup() {
    if (!hasGrant) {
      uiState = uiState?.copy(setupEnabled = false, grantFirstWarning = true)
      return
    }
    val setup = Intent(this, ModelSetupActivity::class.java)
    sourceTag?.let { source ->
      val approvedId = TranslationProviderService.routeSetupPackId(this, source, targetTag!!) ?: return
      setup.putExtra(ModelSetupActivity.EXTRA_PACK_ID, approvedId)
    }
    startActivity(setup)
  }

  private fun dismissOnboarding() {
    if (hasGrant) {
      val resultState =
        when {
          sourceTag == null -> STATE_GRANTED
          routeReady() -> STATE_ROUTE_READY
          else -> STATE_NEEDS_SETUP
        }
      finishWith(resultState)
    } else {
      setResult(Activity.RESULT_CANCELED)
      finish()
    }
  }

  private fun routeReady(): Boolean = sourceTag?.let { TranslationProviderService.routeReady(this, it, targetTag!!) } ?: false

  private fun setupAvailable(): Boolean =
    sourceTag?.let { TranslationProviderService.routeSetupPackId(this, it, targetTag!!) != null } ?: true

  private fun finishWith(state: String) {
    val result = Intent().putExtra(EXTRA_RESULT_STATE, state)
    setResult(Activity.RESULT_OK, result)
    finish()
  }

  override fun onResume() {
    super.onResume()
    if (caller != null && uiState != null) {
      refreshState()
      if (!isFinishing && hasGrant && routeReady()) {
        finishWith(if (sourceTag == null) STATE_GRANTED else STATE_ROUTE_READY)
      }
    }
  }

  private companion object {
    const val ENGLISH_TAG = "en"
    const val STATE_GRANTED = "GRANTED"
    const val STATE_ROUTE_READY = "ROUTE_READY"
    const val STATE_NEEDS_SETUP = "NEEDS_SETUP"
    const val ONBOARD_OR_SETUP_ACTION = TranslationProviderService.ONBOARD_OR_SETUP_ACTION
    const val EXTRA_SOURCE_TAG = TranslationProviderService.EXTRA_SOURCE_TAG
    const val EXTRA_TARGET_TAG = TranslationProviderService.EXTRA_TARGET_TAG
    const val EXTRA_CLIENT_PROTOCOL_VERSION = TranslationProviderService.EXTRA_CLIENT_PROTOCOL_VERSION
    const val EXTRA_RESULT_STATE = TranslationProviderService.EXTRA_RESULT_STATE
  }
}

@Composable
private fun ProviderOnboardingScreen(
  state: OnboardingUiState,
  onApprove: () -> Unit,
  onSetup: () -> Unit,
  onDismiss: () -> Unit,
) {
  Scaffold(
    containerColor = appCanvasColor(),
  ) { paddingValues ->
    Box(
      modifier =
        Modifier
          .fillMaxSize()
          .padding(paddingValues)
          .statusBarsPadding()
          .navigationBarsPadding()
          .imePadding()
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 24.dp, vertical = 24.dp),
      contentAlignment = Alignment.Center,
    ) {
      Column(
        modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        Image(
          painter = painterResource(id = R.drawable.collieglot_icon),
          contentDescription = null,
          modifier =
            Modifier
              .size(72.dp)
              .clip(RoundedCornerShape(18.dp)),
        )

        Text(
          text = stringResource(R.string.provider_onboarding_title, state.appName),
          style = MaterialTheme.typography.headlineSmall,
          color = MaterialTheme.colorScheme.onSurface,
          textAlign = TextAlign.Center,
        )

        AppCard(modifier = Modifier.fillMaxWidth()) {
          Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            Text(
              text =
                when {
                  state.grantFirstWarning -> stringResource(R.string.provider_grant_first)
                  state.hasGrant -> stringResource(R.string.provider_granted, state.appName)
                  else -> stringResource(R.string.provider_request, state.appName)
                },
              style = MaterialTheme.typography.bodyLarge,
              color = MaterialTheme.colorScheme.onSurface,
            )

            Text(
              text = stringResource(R.string.provider_access_privacy_note),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Text(
              text = stringResource(R.string.provider_verified_package, state.packageName),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }

        Spacer(modifier = Modifier.height(4.dp))

        if (!state.hasGrant) {
          Button(
            onClick = onApprove,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
          ) {
            Text(text = stringResource(R.string.provider_grant))
          }
        }

        if (state.showSetup) {
          Button(
            onClick = onSetup,
            enabled = state.setupEnabled,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
          ) {
            Text(text = state.setupButtonLabel)
          }
        }

        OutlinedButton(
          onClick = onDismiss,
          modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
          Text(
            text =
              stringResource(
                if (state.hasGrant) R.string.provider_done else R.string.provider_cancel,
              ),
          )
        }
      }
    }
  }
}

internal object ProviderOnboardingPolicy {
  fun shouldOfferSetup(
    hasGrant: Boolean,
    sourceTag: String?,
    routeReady: Boolean,
    setupAvailable: Boolean,
  ): Boolean = hasGrant && (sourceTag == null || (!routeReady && setupAvailable))
}
