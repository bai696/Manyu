package eu.kanade.presentation.theme.colorscheme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/** Manyu neutral surfaces and restrained purple accents from the V0.1 handoff. */
internal object ManyuColorScheme : BaseColorScheme() {

    override val lightScheme = lightColorScheme(
        primary = Color(0xFF7652B8),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFEADFF8),
        onPrimaryContainer = Color(0xFF302044),
        secondary = Color(0xFF7652B8),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFEADFF8),
        onSecondaryContainer = Color(0xFF302044),
        tertiary = Color(0xFF366A50),
        onTertiary = Color(0xFFFFFFFF),
        background = Color(0xFFF8F7FB),
        onBackground = Color(0xFF20202A),
        surface = Color(0xFFFFFFFF),
        onSurface = Color(0xFF20202A),
        surfaceVariant = Color(0xFFF0EDF5),
        onSurfaceVariant = Color(0xFF646477),
        surfaceTint = Color(0xFF7652B8),
        outline = Color(0xFF797386),
        outlineVariant = Color(0xFFE7E4ED),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFF8F7FB),
        surfaceContainer = Color(0xFFF0EDF5),
        surfaceContainerHigh = Color(0xFFEDE9F3),
        surfaceContainerHighest = Color(0xFFE7E4ED),
    )

    override val darkScheme = darkColorScheme(
        primary = Color(0xFFB99AEF),
        onPrimary = Color(0xFF281445),
        primaryContainer = Color(0xFF493064),
        onPrimaryContainer = Color(0xFFEADFF8),
        secondary = Color(0xFFB99AEF),
        onSecondary = Color(0xFF281445),
        secondaryContainer = Color(0xFF493064),
        onSecondaryContainer = Color(0xFFEADFF8),
        tertiary = Color(0xFF9ACFAE),
        onTertiary = Color(0xFF163925),
        background = Color(0xFF14141C),
        onBackground = Color(0xFFF3F1F8),
        surface = Color(0xFF22222E),
        onSurface = Color(0xFFF3F1F8),
        surfaceVariant = Color(0xFF292735),
        onSurfaceVariant = Color(0xFFB5B1C4),
        surfaceTint = Color(0xFFB99AEF),
        outline = Color(0xFF938A9F),
        outlineVariant = Color(0xFF363542),
        surfaceContainerLowest = Color(0xFF14141C),
        surfaceContainerLow = Color(0xFF1B1B25),
        surfaceContainer = Color(0xFF22222E),
        surfaceContainerHigh = Color(0xFF2C2B39),
        surfaceContainerHighest = Color(0xFF363542),
    )
}
