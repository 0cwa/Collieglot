/* Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later. */
package dev.davidv.translator.ipc

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import dev.davidv.translator.R
import dev.davidv.translator.ui.ModelSetupActivity
import dev.davidv.translator.ui.setCollieglotContent

/** Explicit, result-based onboarding. The calling activity, package install and signer are rechecked. */
class ProviderOnboardingActivity : ComponentActivity() {
    private var caller: ProviderCaller? = null
    private var sourceTag: String? = null
    private var targetTag: String? = null
    private var hasGrant = false
    private lateinit var message: TextView
    private lateinit var approveButton: Button
    private lateinit var setupButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
        if (!runCatching { readRequest() }.getOrDefault(false)) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }
        message = TextView(this)
        approveButton = Button(this).apply { setText(R.string.provider_grant); setOnClickListener { approve() } }
        setupButton = Button(this).apply { setText(R.string.provider_setup); setOnClickListener { startSetup() } }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            addView(TextView(context).apply { setText(R.string.collieglot_name); setTextAppearance(R.style.CollieglotHeading) })
            addView(message)
            addView(approveButton)
            addView(setupButton)
            addView(Button(context).apply { setText(R.string.provider_cancel); setOnClickListener { setResult(Activity.RESULT_CANCELED); finish() } })
        }
        setCollieglotContent(android.widget.ScrollView(this).apply { isFillViewport = true; addView(content) })
        refreshView()
        if (hasGrant && routeReady()) finishWith(if (sourceTag == null) STATE_GRANTED else STATE_ROUTE_READY)
    }

    private fun readRequest(): Boolean {
        val source = intent ?: return false
        val component = callingActivity ?: return false
        val forbiddenFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_FORWARD_RESULT
        if (source.data != null || source.clipData != null || source.flags and forbiddenFlags != 0) return false
        val extras = source.extras ?: Bundle.EMPTY
        val allowed = setOf(EXTRA_SOURCE_TAG, EXTRA_TARGET_TAG, EXTRA_CLIENT_PROTOCOL_VERSION)
        if (extras.keySet().any { it !in allowed } || extras.containsKey(Intent.EXTRA_TEXT) ||
            extras.containsKey(Intent.EXTRA_PROCESS_TEXT) || extras.containsKey(Intent.EXTRA_STREAM) ||
            extras.containsKey(Intent.EXTRA_HTML_TEXT) || extras.containsKey(Intent.EXTRA_SUBJECT)) return false
        if (source.action != ONBOARD_OR_SETUP_ACTION) return false
        val hasSource = extras.containsKey(EXTRA_SOURCE_TAG)
        val hasTarget = extras.containsKey(EXTRA_TARGET_TAG)
        if (hasSource != hasTarget) return false
        if (extras.containsKey(EXTRA_CLIENT_PROTOCOL_VERSION) && extras.get(EXTRA_CLIENT_PROTOCOL_VERSION) !is Int) return false
        val version = extras.getInt(EXTRA_CLIENT_PROTOCOL_VERSION, 1)
        if (version < 1) return false
        val sourceValue = if (hasSource) extras.get(EXTRA_SOURCE_TAG) as? String ?: return false else null
        val targetValue = if (hasTarget) extras.get(EXTRA_TARGET_TAG) as? String ?: return false else null
        if (sourceValue != null && (!TranslationProviderService.validOnboardingTag(sourceValue) || !TranslationProviderService.validOnboardingTag(targetValue!!) || sourceValue == targetValue)) return false
        val uid = try { packageManager.getApplicationInfo(component.packageName, 0).uid } catch (_: Exception) { return false }
        val identity = ProviderTrust.resolvePackage(this, uid, component.packageName) ?: return false
        caller = identity
        sourceTag = sourceValue
        targetTag = targetValue
        hasGrant = TranslationProviderService.isGranted(this, identity)
        return true
    }

    private fun refreshView() {
        val identity = caller?.let { ProviderTrust.resolvePackage(this, it.uid, it.packageName) }
        if (identity == null) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }
        caller = identity
        hasGrant = TranslationProviderService.isGranted(this, identity)
        message.text = if (hasGrant) getString(R.string.provider_granted, identity.packageName)
        else getString(R.string.provider_request, identity.packageName)
        approveButton.visibility = if (hasGrant) android.view.View.GONE else android.view.View.VISIBLE
        setupButton.visibility = if (ProviderOnboardingPolicy.shouldOfferSetup(hasGrant, sourceTag, routeReady(), setupAvailable()))
            android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun approve() {
        val identity = caller?.let { ProviderTrust.resolvePackage(this, it.uid, it.packageName) } ?: return finish()
        TranslationProviderService.grant(this, identity)
        hasGrant = true
        finishWith(if (sourceTag == null) STATE_GRANTED else if (routeReady()) STATE_ROUTE_READY else STATE_NEEDS_SETUP)
    }

    private fun startSetup() {
        if (!hasGrant) {
            setupButton.isEnabled = false
            message.text = getString(R.string.provider_grant_first)
            return
        }
        val setup = Intent(this, ModelSetupActivity::class.java)
        sourceTag?.let { source ->
            val approvedId = TranslationProviderService.routeSetupPackId(this, source, targetTag!!) ?: return
            setup.putExtra(ModelSetupActivity.EXTRA_PACK_ID, approvedId)
        }
        startActivity(setup)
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
        if (caller != null && ::message.isInitialized) {
            refreshView()
            if (hasGrant && routeReady()) finishWith(if (sourceTag == null) STATE_GRANTED else STATE_ROUTE_READY)
        }
    }

    private companion object {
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

internal object ProviderOnboardingPolicy {
    fun shouldOfferSetup(hasGrant: Boolean, sourceTag: String?, routeReady: Boolean, setupAvailable: Boolean): Boolean =
        hasGrant && (sourceTag == null || (!routeReady && setupAvailable))
}
