package dev.davidv.translator.models

internal data class TranslationDirection(val first: ModelPack, val second: ModelPack? = null) {
    val source get() = first.source
    val target get() = second?.target ?: first.target

    fun isInstalled(packs: List<ModelPack>): Boolean = first in packs && (second == null || second in packs)
}

internal fun directionsFrom(source: String, installed: List<ModelPack>): List<TranslationDirection> {
    val direct = installed.filter { it.source == source }
    val first = direct.firstOrNull { it.target == "en" }
    val choices = direct.map { TranslationDirection(it) }
    if (first == null || source == "en") return choices
    return choices + installed.filter { it.source == "en" && it.target != source }
        .map { TranslationDirection(first, it) }
}
