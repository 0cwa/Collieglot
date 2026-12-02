package dev.davidv.translator.ui

import android.content.Context
import androidx.core.os.ConfigurationCompat
import dev.davidv.translator.R
import dev.davidv.translator.models.ModelPack
import java.util.Locale

internal fun ModelPack.directionLabel(context: Context): String {
    val locale = ConfigurationCompat.getLocales(context.resources.configuration)[0] ?: Locale.getDefault()
    return context.getString(R.string.hardened_direction,
        Locale.forLanguageTag(source).getDisplayName(locale), Locale.forLanguageTag(target).getDisplayName(locale))
}
