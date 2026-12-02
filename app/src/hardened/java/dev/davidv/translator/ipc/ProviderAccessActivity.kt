/* Copyright (C) 2026 Collieglot contributors. GPL-3.0-or-later. */
package dev.davidv.translator.ipc

import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import dev.davidv.translator.BuildConfig
import dev.davidv.translator.R
import dev.davidv.translator.ui.setCollieglotContent

/** Local provider settings surface with a visible revoke control. */
class ProviderAccessActivity : ComponentActivity() {
    private lateinit var status: TextView
    private lateinit var revoke: Button
    private var caller: ProviderCaller? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
        status = TextView(this)
        revoke = Button(this).apply {
            setText(R.string.provider_revoke)
            setOnClickListener {
                caller?.let { TranslationProviderService.revoke(this@ProviderAccessActivity, it) }
                refresh()
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            addView(TextView(context).apply { setText(R.string.provider_access_title); setTextAppearance(R.style.CollieglotHeading) })
            addView(status)
            addView(revoke)
        }
        setCollieglotContent(android.widget.ScrollView(this).apply { isFillViewport = true; addView(content) })
        refresh()
    }

    private fun refresh() {
        val identity = if (ProviderTrust.configured()) try {
            val uid = packageManager.getApplicationInfo(BuildConfig.TRANSLATION_CLIENT_PACKAGE, 0).uid
            ProviderTrust.resolvePackage(this, uid, BuildConfig.TRANSLATION_CLIENT_PACKAGE)
        } catch (_: Exception) { null } else null
        caller = identity
        val allowed = identity != null && TranslationProviderService.isGranted(this, identity)
        status.text = when {
            identity == null -> getString(R.string.provider_unconfigured)
            allowed -> getString(R.string.provider_access_granted, identity.packageName)
            else -> getString(R.string.provider_access_not_granted, identity.packageName)
        }
        revoke.isEnabled = allowed
    }
}
