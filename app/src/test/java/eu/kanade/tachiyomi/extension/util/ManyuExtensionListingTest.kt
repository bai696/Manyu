package eu.kanade.tachiyomi.extension.util

import eu.kanade.tachiyomi.extension.model.Extension
import mihon.domain.extension.model.ContentWarning
import mihon.domain.extension.model.ExtensionStore
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ManyuExtensionListingTest {

    @Test
    fun `store downloads must match the listed extension and publisher`() {
        val listing = Extension.Available(
            name = "Sample",
            pkgName = "example.extension.zh.sample",
            versionName = "1.6.7",
            versionCode = 106007L,
            libVersion = 1.6,
            lang = "zh",
            contentWarning = ContentWarning.SAFE,
            sources = emptyList(),
            apkUrl = "https://example.org/sample.apk",
            iconUrl = "https://example.org/sample.png",
            store = ExtensionStore(
                indexUrl = "https://example.org/index.pb",
                name = "Example",
                badgeLabel = "Example",
                signingKey = "publisher",
                contact = ExtensionStore.Contact("https://example.org", null),
                isLegacy = false,
                extensionListUrl = null,
            ),
        )

        assertTrue(matchesExtensionListing(listing, listing.pkgName, "1.6.7", 106007L, listOf("publisher")))
        assertFalse(matchesExtensionListing(listing, "example.extension.zh.other", "1.6.7", 106007L, listOf("publisher")))
        assertFalse(matchesExtensionListing(listing, listing.pkgName, "1.6.8", 106007L, listOf("publisher")))
        assertFalse(matchesExtensionListing(listing, listing.pkgName, "1.6.7", 106006L, listOf("publisher")))
        assertFalse(matchesExtensionListing(listing, listing.pkgName, "1.6.7", 106007L, listOf("other")))
        assertFalse(matchesExtensionListing(listing, listing.pkgName, "1.6.7", 106007L, emptyList()))
    }
}
