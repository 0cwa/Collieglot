package dev.davidv.translator.models

/** Installation state of a language's direction packs in the verified model store. */
internal sealed interface LanguageInstallState {
    data object NotInstalled : LanguageInstallState

    data class PartiallyInstalled(
        val installed: List<ModelPack>,
        val missing: List<ModelPack>,
    ) : LanguageInstallState

    data object Installed : LanguageInstallState
}

/** Language-first view of approved translation packs grouped by non-English language tag. */
internal data class LanguageBundle(
    val languageTag: String,
    val toEnglishPack: ModelPack?,
    val fromEnglishPack: ModelPack?,
) {
    val allPacks: List<ModelPack> = listOfNotNull(toEnglishPack, fromEnglishPack)
    val totalWireBytes: Long = allPacks.sumOf { pack -> pack.assets.sumOf { it.wire.length } }
    val totalInstalledBytes: Long = allPacks.sumOf { pack -> pack.assets.sumOf { it.installed.length } }
    val isOneWayOnly: Boolean = toEnglishPack == null || fromEnglishPack == null

    fun installState(installedPackIds: Set<String>): LanguageInstallState {
        val installed = allPacks.filter { it.id in installedPackIds }
        val missing = allPacks.filter { it.id !in installedPackIds }
        return when {
            installed.isEmpty() -> LanguageInstallState.NotInstalled
            missing.isEmpty() -> LanguageInstallState.Installed
            else -> LanguageInstallState.PartiallyInstalled(installed = installed, missing = missing)
        }
    }

    companion object {
        private const val ENGLISH = "en"

        fun groupApprovedPacks(packs: List<ModelPack>): List<LanguageBundle> {
            val grouped = linkedMapOf<String, Pair<ModelPack?, ModelPack?>>()
            for (pack in packs) {
                when {
                    pack.source != ENGLISH && pack.target == ENGLISH -> {
                        val existing = grouped[pack.source]
                        grouped[pack.source] = pack to existing?.second
                    }
                    pack.source == ENGLISH && pack.target != ENGLISH -> {
                        val existing = grouped[pack.target]
                        grouped[pack.target] = existing?.first to pack
                    }
                }
            }
            return grouped.entries
                .sortedBy { it.key }
                .map { (tag, pair) ->
                    LanguageBundle(
                        languageTag = tag,
                        toEnglishPack = pair.first,
                        fromEnglishPack = pair.second,
                    )
                }
        }

        fun forLanguage(
            packs: List<ModelPack>,
            languageTag: String,
        ): LanguageBundle? = groupApprovedPacks(packs).firstOrNull { it.languageTag == languageTag }
    }
}

internal fun catalogCodeToPolicyTag(code: String): String =
    if (code == "zh_hant") "zh-Hant" else code

internal fun policyTagToCatalogCode(tag: String): String =
    if (tag == "zh-Hant") "zh_hant" else tag
