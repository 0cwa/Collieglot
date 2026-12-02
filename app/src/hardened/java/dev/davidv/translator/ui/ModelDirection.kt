package dev.davidv.translator.ui

import android.content.Context
import androidx.core.os.ConfigurationCompat
import dev.davidv.translator.R
import dev.davidv.translator.models.ModelPack
import java.util.Locale

internal fun String.languageLabel(context: Context): String {
    val locale = ConfigurationCompat.getLocales(context.resources.configuration)[0] ?: Locale.getDefault()
    return Locale.forLanguageTag(this).getDisplayName(locale)
}

internal fun ModelPack.directionLabel(context: Context): String =
    context.getString(R.string.hardened_direction, source.languageLabel(context), target.languageLabel(context))
