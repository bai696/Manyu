package eu.kanade.tachiyomi.ui.home

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import eu.kanade.domain.ui.model.ThemeMode

// Uses the exact production composable with genuine empty-library state, not a UI facsimile.
@PreviewTest
@Preview(name = "day", widthDp = 393, heightDp = 750, showBackground = true)
@Composable
fun ManyuProfileDayScreenshot() {
    MaterialTheme { ManyuProfileContent(false, ThemeMode.LIGHT, {}, {}, {}, {}, {}, {}, {}) }
}

@PreviewTest
@Preview(name = "night", widthDp = 393, heightDp = 750, showBackground = true)
@Composable
fun ManyuProfileNightScreenshot() {
    MaterialTheme { ManyuProfileContent(true, ThemeMode.DARK, {}, {}, {}, {}, {}, {}, {}) }
}

@PreviewTest
@Preview(name = "narrow_large_text", widthDp = 320, heightDp = 750, fontScale = 1.3f, showBackground = true)
@Composable
fun ManyuProfileNarrowScreenshot() {
    MaterialTheme { ManyuProfileContent(false, ThemeMode.SYSTEM, {}, {}, {}, {}, {}, {}, {}) }
}
