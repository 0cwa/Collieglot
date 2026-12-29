// Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later.
package dev.davidv.translator.ipc

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.davidv.translator.R
import dev.davidv.translator.SettingsManager
import dev.davidv.translator.TranslatorApplication
import dev.davidv.translator.ui.components.AppCard
import dev.davidv.translator.ui.theme.TranslatorTheme
import dev.davidv.translator.ui.theme.appCanvasColor
import dev.davidv.translator.ui.theme.resolveDarkTheme

private data class ProviderAccessAppState(
  val caller: ProviderCaller,
  val appName: String,
  val packageName: String,
  val allowed: Boolean,
  val canRevoke: Boolean,
)

/** Local provider settings surface showing connected apps and any revocable grants. */
class ProviderAccessActivity : ComponentActivity() {
  private var uiState by mutableStateOf<List<ProviderAccessAppState>>(emptyList())

  override fun onCreate(savedInstanceState: Bundle?) {
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    refresh()
    setContent {
      val app = application as? TranslatorApplication
      val settingsManager = remember(app) { app?.settingsManager ?: SettingsManager(applicationContext) }
      val settings by settingsManager.settings.collectAsState()
      TranslatorTheme(
        darkTheme = resolveDarkTheme(settings.themeMode),
        themePalette = settings.themePalette,
        pureBlackDark = settings.pureBlackDark,
      ) {
        ProviderAccessScreen(
          apps = uiState,
          onBack = ::finish,
          onRevoke = { target ->
            TranslationProviderService.revoke(this@ProviderAccessActivity, target)
            refresh()
          },
        )
      }
    }
  }

  override fun onResume() {
    super.onResume()
    refresh()
  }

  private fun refresh() {
    val apps =
      if (ProviderTrust.configured()) {
        ProviderTrust.trustedPackages().mapNotNull { pkg ->
          val identity =
            try {
              val uid = packageManager.getApplicationInfo(pkg, 0).uid
              ProviderTrust.resolvePackage(this, uid, pkg)
            } catch (_: Exception) {
              null
            } ?: return@mapNotNull null
          ProviderAccessAppState(
            caller = identity,
            appName = resolveClientAppName(identity.packageName),
            packageName = identity.packageName,
            allowed = TranslationProviderService.isGranted(this, identity),
            canRevoke = ProviderAuthorizationPolicy.canRevoke(identity),
          )
        }
      } else {
        emptyList()
      }
    uiState = apps
  }

  private fun resolveClientAppName(packageName: String): String =
    runCatching {
      val appInfo = packageManager.getApplicationInfo(packageName, 0)
      packageManager.getApplicationLabel(appInfo).toString().takeIf { it.isNotBlank() }
    }.getOrNull() ?: getString(R.string.provider_default_client_name)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProviderAccessScreen(
  apps: List<ProviderAccessAppState>,
  onBack: () -> Unit,
  onRevoke: (ProviderCaller) -> Unit,
) {
  Scaffold(
    containerColor = appCanvasColor(),
    topBar = {
      TopAppBar(
        title = { Text(stringResource(R.string.provider_access_title)) },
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
      )
    },
  ) { paddingValues ->
    Column(
      modifier =
        Modifier
          .fillMaxSize()
          .padding(paddingValues)
          .navigationBarsPadding()
          .imePadding()
          .verticalScroll(rememberScrollState())
          .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      if (apps.isNotEmpty()) {
        apps.forEach { state ->
          AppCard(modifier = Modifier.fillMaxWidth()) {
            Column(
              modifier = Modifier.padding(16.dp),
              verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Text(
                  text = state.appName,
                  style = MaterialTheme.typography.titleMedium,
                  fontWeight = FontWeight.SemiBold,
                  color = MaterialTheme.colorScheme.onSurface,
                  modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                Surface(
                  shape = RoundedCornerShape(8.dp),
                  color =
                    if (state.allowed) {
                      MaterialTheme.colorScheme.secondaryContainer
                    } else {
                      MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                ) {
                  Text(
                    text =
                      stringResource(
                        if (state.allowed) R.string.provider_status_allowed else R.string.provider_status_not_allowed,
                      ),
                    style = MaterialTheme.typography.labelMedium,
                    color =
                      if (state.allowed) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                      } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                      },
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                  )
                }
              }

              Text(
                text = stringResource(R.string.provider_verified_package, state.packageName),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )

              Text(
                text =
                  stringResource(
                    if (state.allowed) R.string.provider_access_granted else R.string.provider_access_not_granted,
                    state.appName,
                  ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )

              Text(
                text = stringResource(R.string.provider_access_privacy_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )

              if (state.allowed) {
                if (state.canRevoke) {
                  OutlinedButton(
                    onClick = { onRevoke(state.caller) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    colors =
                      ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                      ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
                  ) {
                    Text(text = stringResource(R.string.provider_revoke))
                  }
                }
              } else {
                Text(
                  text = stringResource(R.string.provider_access_revoke_hint, state.appName),
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
        }
      } else {
        AppCard(modifier = Modifier.fillMaxWidth()) {
          Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Text(
              text = stringResource(R.string.provider_access_no_apps_title),
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
              text = stringResource(R.string.provider_unconfigured),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }
    }
  }
}
