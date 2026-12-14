package eu.kanade.tachiyomi.ui.reader.setting

internal fun resolveReadingMode(mangaMode: Int?, globalMode: Int, resolveDefault: Boolean): Int =
    if (resolveDefault && ReadingMode.fromPreference(mangaMode) == ReadingMode.DEFAULT) {
        globalMode
    } else {
        mangaMode ?: globalMode
    }
