package dev.davidv.translator.models

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LanguageBundleTest {
    private val bundledPolicy by lazy {
        ModelPolicy.parseBundled(File("app/src/hardened/assets/model-policy.json").readText())
    }

    @Test fun groupsAll61BundledLanguagesWithNnOneWayOnly() {
        val bundles = LanguageBundle.groupApprovedPacks(bundledPolicy.approvedPacks())
        assertEquals(61, bundles.size)
        assertTrue(bundles.none { it.languageTag == "en" })

        val nn = bundles.single { it.languageTag == "nn" }
        assertNotNull(nn.toEnglishPack)
        assertNull(nn.fromEnglishPack)
        assertTrue(nn.isOneWayOnly)
        assertEquals(1, nn.allPacks.size)

        val bidirectional = bundles.filter { it.languageTag != "nn" }
        assertEquals(60, bidirectional.size)
        bidirectional.forEach { bundle ->
            assertFalse("${bundle.languageTag} should be bidirectional", bundle.isOneWayOnly)
            assertNotNull("${bundle.languageTag} missing toEnglishPack", bundle.toEnglishPack)
            assertNotNull("${bundle.languageTag} missing fromEnglishPack", bundle.fromEnglishPack)
            assertEquals("en", bundle.toEnglishPack!!.target)
            assertEquals("en", bundle.fromEnglishPack!!.source)
            assertEquals(2, bundle.allPacks.size)
            assertEquals(
                bundle.toEnglishPack!!.assets.sumOf { it.wire.length } +
                    bundle.fromEnglishPack!!.assets.sumOf { it.wire.length },
                bundle.totalWireBytes,
            )
            assertEquals(
                bundle.toEnglishPack!!.assets.sumOf { it.installed.length } +
                    bundle.fromEnglishPack!!.assets.sumOf { it.installed.length },
                bundle.totalInstalledBytes,
            )
        }
    }

    @Test fun computesNotInstalledPartiallyInstalledAndInstalledStates() {
        val es = LanguageBundle.forLanguage(bundledPolicy.approvedPacks(), "es")!!
        val toEn = es.toEnglishPack!!
        val fromEn = es.fromEnglishPack!!

        assertEquals(LanguageInstallState.NotInstalled, es.installState(emptySet()))

        val partial = es.installState(setOf(toEn.id))
        assertTrue(partial is LanguageInstallState.PartiallyInstalled)
        partial as LanguageInstallState.PartiallyInstalled
        assertEquals(listOf(toEn), partial.installed)
        assertEquals(listOf(fromEn), partial.missing)

        assertEquals(LanguageInstallState.Installed, es.installState(setOf(toEn.id, fromEn.id)))

        val nn = LanguageBundle.forLanguage(bundledPolicy.approvedPacks(), "nn")!!
        assertEquals(LanguageInstallState.NotInstalled, nn.installState(emptySet()))
        assertEquals(LanguageInstallState.Installed, nn.installState(setOf(nn.toEnglishPack!!.id)))
    }

    @Test fun normalizesTraditionalChineseCatalogAndPolicyTags() {
        assertEquals("zh-Hant", catalogCodeToPolicyTag("zh_hant"))
        assertEquals("zh_hant", policyTagToCatalogCode("zh-Hant"))
        assertEquals("es", catalogCodeToPolicyTag("es"))
        assertEquals("es", policyTagToCatalogCode("es"))

        val zhHant = LanguageBundle.forLanguage(bundledPolicy.approvedPacks(), catalogCodeToPolicyTag("zh_hant"))
        assertNotNull(zhHant)
        assertFalse(zhHant!!.isOneWayOnly)
    }
}
