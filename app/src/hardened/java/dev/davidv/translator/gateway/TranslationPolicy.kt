package dev.davidv.translator.gateway

/** Language directions supplied by a verified, immutable model snapshot. */
interface VerifiedLanguageSnapshot {
    fun supports(source: String?, target: String): Boolean
}

enum class TranslationError {
    INVALID_INPUT, INPUT_TOO_LARGE, MODEL_NOT_INSTALLED, UNSUPPORTED_LANGUAGE,
    BUSY, CANCELLED, TIMEOUT, OUTPUT_TOO_LARGE, ENGINE_UNAVAILABLE, INTERNAL_ERROR,
}

/** Checks text before it reaches the engine; language IDs never become paths. */
object TranslationPolicy {
    const val INPUT_UNITS = 8192
    const val INPUT_BYTES = 32 * 1024
    const val OUTPUT_UNITS = 32768
    const val OUTPUT_BYTES = 128 * 1024

    fun input(text: String, source: String?, target: String, snapshot: VerifiedLanguageSnapshot?): TranslationError? {
        if (text.isEmpty() || !validLanguage(target) || (source != null && !validLanguage(source))) {
            return TranslationError.INVALID_INPUT
        }
        if (!fitsInput(text)) return TranslationError.INPUT_TOO_LARGE
        if (snapshot == null) return TranslationError.MODEL_NOT_INSTALLED
        if (!snapshot.supports(source, target)) return TranslationError.UNSUPPORTED_LANGUAGE
        return null
    }

    internal fun fitsInput(text: String): Boolean = fits(text, INPUT_UNITS, INPUT_BYTES)

    fun output(text: String): TranslationError? =
        if (fits(text, OUTPUT_UNITS, OUTPUT_BYTES)) null else TranslationError.OUTPUT_TOO_LARGE

    private fun validLanguage(id: String): Boolean =
        id.length in 1..32 && id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }

    private fun fits(text: String, units: Int, bytes: Int): Boolean =
        text.length <= units && text.toByteArray(Charsets.UTF_8).size <= bytes
}
