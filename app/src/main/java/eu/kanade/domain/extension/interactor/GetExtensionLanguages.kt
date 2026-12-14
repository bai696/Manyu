package eu.kanade.domain.extension.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.util.system.LocaleHelper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

@Inject
class GetExtensionLanguages(
    private val preferences: SourcePreferences,
    private val extensionManager: ExtensionManager,
) {
    fun subscribe(): Flow<List<String>> {
        return combine(
            preferences.enabledLanguages.changes(),
            extensionManager.availableExtensionsFlow,
            extensionManager.loadedExtensionsFlow,
        ) { enabledLanguage, availableExtensions, loadedExtensions ->
            val availableLanguages = availableExtensions.flatMap { ext -> ext.sources.map { it.lang } }
            val installedLanguages = loadedExtensions.flatMap { ext -> ext.sourceMetadata.map { it.lang } }
            (availableLanguages + installedLanguages)
                .filter(String::isNotBlank)
                .distinct()
                .sortedWith(
                    compareBy<String> { it !in enabledLanguage }.then(LocaleHelper.comparator),
                )
        }
    }
}
