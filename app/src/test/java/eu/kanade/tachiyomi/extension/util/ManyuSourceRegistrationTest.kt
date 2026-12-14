package eu.kanade.tachiyomi.extension.util

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.source.AndroidSourceManager
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mihon.domain.extension.model.ContentWarning
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import tachiyomi.domain.source.repository.StubSourceRepository

@OptIn(ExperimentalCoroutinesApi::class)
class ManyuSourceRegistrationTest {
    @Test
    fun `ambiguous IDs cannot replace a source used by saved works`() = runTest {
        val original = source(4222375517460530289L, "ja")
        val conflicting = source(original.id, "ja")
        val other = source(3133590428988410706L, "ko")
        val preferences = mockk<SourcePreferences>(relaxUnitFun = true)
        val extensions = MutableStateFlow(listOf(extension("first", original, other)))
        val local = mockk<tachiyomi.source.local.LocalSource>()
        val registry = AndroidSourceManager(
            backgroundScope,
            mockk<ExtensionManager> { every { loadedExtensionsFlow } returns extensions },
            mockk<StubSourceRepository> {
                every { subscribeAll() } returns emptyFlow()
                coEvery { getStubSource(any()) } returns null
                coEvery { upsertStubSource(any(), any(), any()) } returns Unit
            },
            local,
            preferences,
            lazy { error("A blocked source must not rename saved downloads") },
        )

        runCurrent()
        assertSame(original, registry.get(original.id))
        verify { preferences.enableRegisteredLanguages(setOf("ja", "ko")) }
        assertSame(other, registry.get(other.id))

        extensions.value += extension("collision", conflicting)
        runCurrent()
        assertNull(registry.get(original.id))
        verify { preferences.enableRegisteredLanguages(setOf("ko")) }
        assertSame(other, registry.get(other.id))

        extensions.value = extensions.value.take(1)
        runCurrent()
        assertSame(original, registry.get(original.id))

        extensions.value = emptyList()
        runCurrent()
        assertSame(local, registry.getAll().single())
        org.junit.jupiter.api.Assertions.assertTrue(registry.getOnlineSources().isEmpty())
        assertNull(registry.get(original.id))
    }

    private fun source(sourceId: Long, language: String = "zh"): HttpSource = mockk<HttpSource> {
        every { id } returns sourceId
        every { name } returns "Sample"
        every { lang } returns language
    }

    private fun extension(name: String, vararg sources: HttpSource) = Extension.Loaded(
        name = name,
        pkgName = "example.extension.$name",
        versionName = "1.6.1",
        versionCode = 106001L,
        libVersion = 1.6,
        lang = "zh",
        contentWarning = ContentWarning.SAFE,
        isShared = false,
        signatures = listOf("publisher"),
        pkgFactory = null,
        sources = sources.toList(),
    )
}
