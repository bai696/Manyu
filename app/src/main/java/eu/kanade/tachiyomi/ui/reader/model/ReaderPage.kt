package eu.kanade.tachiyomi.ui.reader.model

import eu.kanade.tachiyomi.source.model.Page
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.InputStream

open class ReaderPage(
    index: Int,
    url: String = "",
    imageUrl: String? = null,
    var stream: (() -> InputStream)? = null,
) : Page(index, url, imageUrl, null) {

    open lateinit var chapter: ReaderChapter

    internal open val translatedImage = MutableStateFlow<File?>(null)

    /** Overlay layout for the original page; null falls back to the legacy translated JPEG. */
    internal val visionLayer = MutableStateFlow(VisionLayer())

    internal open val overlayPlan = MutableStateFlow<li.joye.manyu.overlay.DrawPlan?>(null)

    /**
     * Whether the overlay plan should be drawn. Toggling the reader's translation switch flips this
     * instead of nulling [overlayPlan]: the layout is expensive to rebuild and is not persisted
     * anywhere, so dropping it left already-translated pages showing the original art again.
     */
    internal open val overlayVisible = MutableStateFlow(true)
}

internal data class VisionLayer(
    val plan: li.joye.manyu.overlay.DrawPlan? = null,
    val original: Boolean = false,
) {
    val showing get() = !original && plan != null

    fun display(state: Page.State) = PageDisplay(state, null, plan.takeIf { showing }, showing)
}

/** Snapshot the page holders combine on; keeps the overlay switch in the same emission. */
internal data class PageDisplay(
    val state: Page.State,
    val translation: File?,
    val plan: li.joye.manyu.overlay.DrawPlan?,
    val overlayVisible: Boolean,
)
