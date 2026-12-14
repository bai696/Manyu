package eu.kanade.presentation.more.settings.screen

import eu.kanade.presentation.more.settings.screen.about.AboutScreen
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.home.ManyuSourcesScreen
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ManyuSettingsRoutesTest {
    @Test
    fun `groups have real destinations and original data remains reachable`() {
        val items = SettingsMainScreen.items
        items.mapNotNull { it.groupTitle } shouldBe listOf(
            R.string.manyu_settings_reading_appearance,
            R.string.manyu_settings_manga_sources,
            R.string.manyu_settings_app_data,
        )
        items.count { it.screen === ManyuSourcesScreen } shouldBe 1
        items.count { it.screen === SettingsDataScreen } shouldBe 1
        items.count { it.screen === AboutScreen } shouldBe 1
    }

    @Test
    fun `existing upstream settings remain accessible without duplicate routes`() {
        val screens = SettingsMainScreen.items.map { it.screen }
        screens.toSet().size shouldBe screens.size
        screens.containsAll(listOf(
            SettingsAppearanceScreen, SettingsReaderScreen, SettingsDownloadScreen,
            SettingsBrowseScreen, SettingsLibraryScreen, SettingsTrackingScreen,
            SettingsSecurityScreen, SettingsAdvancedScreen,
        )) shouldBe true
    }
}
