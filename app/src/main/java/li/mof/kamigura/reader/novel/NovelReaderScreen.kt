package li.mof.kamigura.reader.novel

import android.view.ViewConfiguration
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import li.mof.kamigura.KavitaApi
import li.mof.kamigura.KavitaSession
import li.mof.kamigura.ProgressDto
import li.mof.kamigura.PageBackground
import li.mof.kamigura.NovelReadingMode
import li.mof.kamigura.NovelSettings
import li.mof.kamigura.PersonalToCDto
import li.mof.kamigura.ReaderReadingDirection
import li.mof.kamigura.UserReadingProfileDto
import li.mof.kamigura.download.OfflineNovelBook
import li.mof.kamigura.download.OfflineNovelBookmarksStore
import li.mof.kamigura.download.OfflineNovelResourceProvider
import li.mof.kamigura.reader.ReaderJumpBackState
import li.mof.kamigura.reader.ReaderJumpLocation
import li.mof.kamigura.reader.ReaderJumpOpening
import li.mof.kamigura.reader.ReaderJumpTextPosition
import li.mof.kamigura.reader.ReaderProgressTarget
import li.mof.kamigura.reader.ReaderProgressWriter
import li.mof.kamigura.reader.ReaderSessionPreferenceCache
import li.mof.kamigura.reader.ReaderTurnDirection
import li.mof.kamigura.reader.shouldCommitReaderTurn
import li.mof.kamigura.reader.internal.ReaderChapterBoundary
import li.mof.kamigura.reader.internal.ReaderChapterBoundaryScreen
import li.mof.kamigura.reader.internal.ReaderChapterEntry
import li.mof.kamigura.reader.internal.ReaderChapterNeighbors
import li.mof.kamigura.reader.internal.ReaderKeyEffect
import li.mof.kamigura.reader.internal.ReaderGestureConfig
import li.mof.kamigura.reader.internal.ReaderTapLayer
import li.mof.kamigura.reader.internal.ReaderBookmarkState
import li.mof.kamigura.reader.internal.readerCanManageBookmarks
import coil.ImageLoader
import coil.imageLoader
import li.mof.kamigura.reader.internal.ReaderIllustrationViewer
import li.mof.kamigura.reader.internal.ReaderZoomPanState
import li.mof.kamigura.reader.internal.withTransform
import kotlin.coroutines.resume
import org.json.JSONObject

private val NovelPreferenceWriteScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

private sealed interface NovelJumpLanding {
    data class Turn(val from: ReaderJumpLocation) : NovelJumpLanding
    data object Jump : NovelJumpLanding
    data class Return(val from: ReaderJumpLocation) : NovelJumpLanding
}

private fun NovelPosition.jumpLocation(spine: Int): ReaderJumpLocation {
    val precise = location?.let { value -> runCatching {
        val json = JSONObject(value)
        ReaderJumpTextPosition(json.getInt("text"), json.getInt("offset"))
    }.getOrNull() }
    return ReaderJumpLocation(spine, screen, anchor, precise, lastScreen = screen == count - 1 && screen > 0)
}

@Composable
internal fun NovelReaderScreen(
    api: KavitaApi?, baseUrl: String, libraryId: Int, seriesId: Int, volumeId: Int,
    chapterId: Int, spineCount: Int, seriesName: String,
    initialProgress: ProgressDto, incognito: Boolean, volumeKeys: Boolean,
    onMenuChanged: (Boolean) -> Unit, onBack: () -> Unit,
    profile: UserReadingProfileDto?, preferenceKey: String,
    defaultBackground: PageBackground, usePureColors: Boolean,
    currentChapter: ReaderChapterEntry, neighbors: ReaderChapterNeighbors,
    initialLastScreen: Boolean, chapterEntered: Boolean,
    chapterSwitching: Boolean, switchError: String?,
    onSwitchChapter: (ReaderChapterEntry, Boolean) -> Unit,
    offline: Boolean = false,
    novelSettings: NovelSettings = NovelSettings(),
    imageLoader: ImageLoader = LocalContext.current.imageLoader,
    jumpBack: ReaderJumpBackState = remember { ReaderJumpBackState() },
    jumpOpening: ReaderJumpOpening = ReaderJumpOpening.Resume,
    writer: ReaderProgressWriter = remember(incognito) { ReaderProgressWriter(incognito) },
    offlineBook: OfflineNovelBook? = null,
    offlineSession: KavitaSession? = null,
    allowRemoteSync: Boolean = true,
    offlineBookmarksStore: OfflineNovelBookmarksStore? = null
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val initialOverrides = remember(preferenceKey) {
        ReaderSessionPreferenceCache.getNovel(preferenceKey, System.currentTimeMillis())
            ?: NovelReaderOverrides()
    }
    val initialPreferences = resolveNovelReaderPreferences(profile, initialOverrides, defaultBackground, usePureColors, novelSettings)
    LaunchedEffect(preferenceKey) {
        if (initialOverrides.writingStyle != null || initialOverrides.fontSize != null ||
            initialOverrides.background != null || initialOverrides.readingMode != null) {
            NovelPreferenceWriteScope.launch { ReaderSessionPreferenceCache.persist(context.cacheDir) }
        }
    }
    var writingStyle by rememberSaveable { mutableIntStateOf(if (initialPreferences.automaticWritingStyle) -1 else initialPreferences.writingStyle) }
    var fontSizeOverride by rememberSaveable { mutableStateOf(initialOverrides.fontSize?.takeIf { it in 1..1000 }) }
    val fontSize = fontSizeOverride ?: initialPreferences.fontSize
    var backgroundOverride by rememberSaveable { mutableStateOf(initialOverrides.background?.name) }
    var readingModeOverride by rememberSaveable { mutableStateOf(initialOverrides.readingMode?.name) }
    val readingMode = readingModeOverride?.let { runCatching { NovelReadingMode.valueOf(it) }.getOrNull() }
        ?: initialPreferences.readingMode
    val preferences = initialPreferences.copy(
        writingStyle = writingStyle.takeIf { it >= 0 } ?: initialPreferences.writingStyle,
        automaticWritingStyle = writingStyle < 0,
        fontSize = fontSize,
        background = backgroundOverride?.let { PageBackground.valueOf(it) } ?: initialPreferences.background,
        readingMode = readingMode
    )
    val colors = novelReaderColors(preferences.background, preferences.usePureColors)
    var spine by rememberSaveable { mutableIntStateOf(initialProgress.pageNum.coerceIn(0, spineCount - 1)) }
    var savedAnchor by rememberSaveable { mutableStateOf(initialProgress.bookScrollId) }
    var savedLocation by rememberSaveable { mutableStateOf<String?>(null) }
    var reachedAnchor by rememberSaveable { mutableStateOf(initialProgress.bookScrollId) }
    var openLast by rememberSaveable { mutableStateOf(initialLastScreen) }
    var menu by remember { mutableStateOf(false) }
    var illustration by rememberSaveable(chapterId) { mutableStateOf<String?>(null) }
    var illustrationZoom by remember { mutableStateOf(ReaderZoomPanState()) }
    var illustrationLookup by remember { mutableStateOf(false) }
    var pendingIllustrationZoom by remember { mutableStateOf(ReaderZoomPanState()) }
    var contentsList by remember { mutableStateOf(false) }
    var contentsTab by rememberSaveable { mutableIntStateOf(0) }
    var currentContentsEntry by remember { mutableStateOf<Int?>(null) }
    var bookmarkContext by remember { mutableStateOf<NovelBookmarkContext?>(null) }
    var bookmarkPositionError by remember { mutableStateOf<String?>(null) }
    var checkingBookmark by remember { mutableStateOf(false) }
    var pendingBookmarkAnchor by rememberSaveable { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var previousFrame by remember { mutableStateOf<ImageBitmap?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var position by remember { mutableStateOf<NovelPosition?>(null) }
    var positionGeneration by remember { mutableIntStateOf(0) }
    var scrollMotionState by remember { mutableStateOf(ScrollMotionState.Idle) }
    var overscrollState by remember { mutableStateOf(NovelOverscrollState()) }
    var historyOpened by rememberSaveable { mutableStateOf(false) }
    var pendingLanding by remember { mutableStateOf<NovelJumpLanding?>(null) }
    val rightToLeft = (position?.vertical ?: preferences.vertical) || preferences.readingDirection == 1
    var reachedSpine by rememberSaveable { mutableIntStateOf(spine) }
    var hasReachedPage by rememberSaveable { mutableStateOf(false) }
    var renderedSpine by remember { mutableIntStateOf(-1) }
    var renderedFonts by remember { mutableStateOf<String?>(null) }
    var moved by rememberSaveable { mutableStateOf(chapterEntered) }
    var turning by remember { mutableStateOf(false) }
    var queuedTurns by remember { mutableStateOf<List<Int>>(emptyList()) }
    var closing by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var dragDirection by remember { mutableStateOf<ReaderTurnDirection?>(null) }
    var dragProgress by remember { mutableFloatStateOf(0f) }
    var reload by remember { mutableIntStateOf(0) }
    var boundaryDirection by rememberSaveable { mutableStateOf<Int?>(null) }
    val boundary = boundaryDirection?.let { delta ->
        (if (delta > 0) neighbors.next else neighbors.previous)?.let {
            ReaderChapterBoundary(if (delta > 0) ReaderTurnDirection.Next else ReaderTurnDirection.Previous, currentChapter, it)
        }
    }
    fun pageSettled() = !loading && !turning
    fun leavingChapter() = chapterSwitching || closing
    fun currentSpineRendered() = renderedSpine == spine
    fun sectionUnavailable() = loading || failure != null

    // Retrofit proxies need identity keys; their Object.equals implementation is not reflexive.
    val apiIdentity = api?.let(System::identityHashCode) ?: 0
    val view = remember { NovelPageView(context).apply { setColors(colors) } }
    val scope = rememberCoroutineScope()
    val offlineProvider = remember(offlineBook) { offlineBook?.let(::OfflineNovelResourceProvider) }
    val illustrations = remember(apiIdentity, chapterId, baseUrl, offlineProvider) {
        NovelIllustrationCache(scope, baseUrl, chapterId, offlineProvider = offlineProvider)
    }
    val sections = remember(illustrations, offlineProvider, apiIdentity, chapterId) {
        if (offlineProvider == null && api != null) {
            NovelSectionCache(scope, onPrefetched = { page, html ->
                withContext(Dispatchers.Default) { illustrations.prepare(page, html, speculative = true) }
            }) { page -> withContext(Dispatchers.IO) { api.bookPage(chapterId, page).use { it.string() } } }
        } else null
    }
    DisposableEffect(illustrations, sections) { onDispose { sections?.close(); illustrations.close() } }
    val bookmarks = remember(apiIdentity, chapterId, incognito, offlineBookmarksStore, offlineSession, allowRemoteSync, spineCount, scope) {
        val canUseOffline = offlineBookmarksStore != null && offlineSession != null
        val canUseOnline = api != null && readerCanManageBookmarks(incognito, offline)
        if (!incognito && (canUseOffline || canUseOnline)) {
            NovelBookmarks(
                api = api,
                chapterId = chapterId,
                volumeId = volumeId,
                seriesId = seriesId,
                libraryId = libraryId,
                pages = spineCount,
                offlineStore = offlineBookmarksStore,
                offlineSession = offlineSession,
                allowRemoteSync = allowRemoteSync,
                syncScope = scope
            )
        } else null
    }
    val contents = remember(apiIdentity, chapterId, offlineBook, spineCount) {
        when {
            offlineBook != null -> NovelContents(spineCount) { offlineBook.tocEntries }
            api != null && !offline -> NovelContents(api, chapterId, spineCount)
            else -> null
        }
    }
    LaunchedEffect(colors) { view.setColors(colors) }
    LaunchedEffect(loading, novelSettings.margins) { view.setMargins(novelSettings.margins) }
    LaunchedEffect(loading, fontSize, preferences.lineSpacing) {
        if (!loading && currentSpineRendered()) view.setTypography(fontSize, preferences.lineSpacing)
    }
    val fontConfig = novelFontsJson(novelSettings)
    LaunchedEffect(loading, fontConfig) {
        if (!loading && currentSpineRendered() && renderedFonts != fontConfig) {
            renderedFonts = fontConfig
            turning = true
            view.setFonts(novelSettings)
        }
    }
    val minimumFlingVelocity = remember(context) { ViewConfiguration.get(context).scaledMinimumFlingVelocity.toFloat() }

    fun progress(anchor: String?) = ReaderProgressTarget(
        accountKey = preferenceKey,
        progress = ProgressDto(libraryId, seriesId, volumeId, chapterId, reachedSpine, anchor),
        api = api,
        offlineSession = offlineSession,
        allowRemoteSync = allowRemoteSync
    )
    fun persistOverrides(
        style: Int? = null,
        font: Int? = null,
        background: PageBackground? = null,
        mode: NovelReadingMode? = null
    ) {
        ReaderSessionPreferenceCache.updateNovel(preferenceKey, System.currentTimeMillis()) { old ->
            old.copy(
                writingStyle = style ?: old.writingStyle,
                fontSize = font ?: old.fontSize,
                background = background ?: old.background,
                readingMode = mode ?: old.readingMode
            )
        }
        NovelPreferenceWriteScope.launch { ReaderSessionPreferenceCache.persist(context.cacheDir) }
    }
    fun close() {
        if (illustration != null) { illustration = null; return }
        if (closing) return
        closing = true
        queuedTurns = emptyList()
        fun finishClose(anchor: String?) {
            if (moved && hasReachedPage && boundaryDirection == null) {
                writer.close(progress(anchor))
            }
            onMenuChanged(false)
            onBack()
        }
        if (sectionUnavailable() || boundaryDirection != null || chapterSwitching) finishClose(reachedAnchor)
        else view.position { latest -> finishClose(latest?.anchor ?: reachedAnchor) }
    }
    fun loadSpine(target: Int, last: Boolean = false, anchor: String? = null,
                  precise: String? = null, navigation: NovelJumpLanding? = null) {
        if (!loading && renderedSpine >= 0) previousFrame = view.captureFrame()?.asImageBitmap()
        renderedSpine = -1
        view.beginSectionLoad()
        spine = target
        savedAnchor = anchor
        savedLocation = precise
        pendingLanding = navigation
        openLast = last
        loading = true
        turning = false
        moved = true
    }
    fun openLocation(page: Int, anchor: String?) {
        if (!pageSettled() || leavingChapter() || bookmarks?.state?.busy == true) return
        if (page !in 0 until spineCount) return
        bookmarkPositionError = null
        moved = true
        if (page != spine) {
            pendingBookmarkAnchor = anchor.orEmpty()
            loadSpine(page, anchor = anchor)
        } else {
            turning = true
            view.jumpToBookmark(anchor) { error ->
                turning = false
                bookmarkPositionError = error
                if (error != null && !menu) Toast.makeText(context, error, Toast.LENGTH_SHORT).show()
                if (error == null) {
                    position?.let { jumpBack.jumped(it.jumpLocation(reachedSpine)) }
                    contentsList = false; menu = false
                }
            }
        }
    }
    fun continueChapter() {
        boundary?.let { onSwitchChapter(it.neighbor, it.direction == ReaderTurnDirection.Previous) }
    }
    fun sectionBoundary(delta: Int, from: ReaderJumpLocation) {
        if (closing) return
        val target = spine + delta
        if (target in 0 until spineCount) {
            loadSpine(target, delta < 0, navigation = NovelJumpLanding.Turn(from))
            return
        }
        turning = false
        menu = false
        queuedTurns = emptyList()
        if (delta > 0) jumpBack.reset()
        if (delta > 0) writer.complete(progress(reachedAnchor)) else writer.reset(progress(null))
        if ((if (delta > 0) neighbors.next else neighbors.previous) == null) {
            closing = true
            onMenuChanged(false)
            onBack()
        } else boundaryDirection = delta
    }
    fun turn(delta: Int) {
        if (illustration != null) return
        if (menu || failure != null || leavingChapter()) return
        if (!pageSettled()) { queuedTurns = queuedTurns + delta; return }
        boundaryDirection?.let {
            if (it == delta) continueChapter() else boundaryDirection = null
            return
        }
        val from = position?.jumpLocation(reachedSpine) ?: ReaderJumpLocation(reachedSpine)
        turning = true
        moved = true
        view.turn(delta, onLanded = { current ->
            if (currentSpineRendered() && !closing) jumpBack.turned(from, current.jumpLocation(spine))
        }, onBoundary = { sectionBoundary(it, from) })
    }
    LaunchedEffect(loading, turning, dragging, queuedTurns, menu, failure, chapterSwitching, closing, boundaryDirection, pendingBookmarkAnchor) {
        if (menu || failure != null || closing || boundaryDirection != null) queuedTurns = emptyList()
        else if (pageSettled() && !dragging && !chapterSwitching && pendingBookmarkAnchor == null && queuedTurns.isNotEmpty()) {
            val next = queuedTurns.first()
            queuedTurns = queuedTurns.drop(1)
            turn(next)
        }
    }
    var appliedInitialSpine by rememberSaveable(chapterId) { mutableIntStateOf(initialProgress.pageNum.coerceIn(0, spineCount - 1)) }
    var appliedInitialAnchor by rememberSaveable(chapterId) { mutableStateOf(initialProgress.bookScrollId) }
    LaunchedEffect(initialProgress) {
        val targetSpine = initialProgress.pageNum.coerceIn(0, spineCount - 1)
        val targetAnchor = initialProgress.bookScrollId
        if (targetSpine != appliedInitialSpine || targetAnchor != appliedInitialAnchor) {
            appliedInitialSpine = targetSpine
            appliedInitialAnchor = targetAnchor
            if (!moved && !closing && boundaryDirection == null && !chapterSwitching &&
                (targetSpine != spine || targetAnchor != savedAnchor)
            ) {
                renderedSpine = -1
                view.beginSectionLoad()
                spine = targetSpine
                reachedSpine = targetSpine
                savedAnchor = targetAnchor
                reachedAnchor = targetAnchor
                savedLocation = null
                openLast = false
                loading = true
                turning = false
                reload++
            }
        }
    }
    val latestPosition by rememberUpdatedState<(NovelPosition) -> Unit>({ current ->
        if (currentSpineRendered() && !closing) {
            position = current
            positionGeneration = view.currentGeneration
            savedAnchor = current.anchor
            savedLocation = current.location
            reachedAnchor = current.anchor
            reachedSpine = renderedSpine
            hasReachedPage = true
            openLast = false
            loading = false
            previousFrame = null
            turning = false
            val location = current.jumpLocation(reachedSpine)
            if (!historyOpened) {
                jumpBack.opened(location, jumpOpening)
                historyOpened = true
            }
            when (val landing = pendingLanding) {
                is NovelJumpLanding.Turn -> jumpBack.turned(landing.from, location)
                NovelJumpLanding.Jump -> jumpBack.jumped(location)
                is NovelJumpLanding.Return -> jumpBack.returned(landing.from, location)
                null -> Unit
            }
            pendingLanding = null
            if (moved && boundaryDirection == null) writer.submit(progress(current.anchor), timerScope = scope)
        }
    })
    val latestUserScrollPosition by rememberUpdatedState<(NovelPosition) -> Unit>({ current ->
        if (novelScrollPositionMarksDirty(preferences.readingMode, userInitiated = true, currentSpineRendered(), closing)) {
            position = current
            positionGeneration = view.currentGeneration
            savedAnchor = current.anchor
            savedLocation = current.location
            reachedAnchor = current.anchor
            reachedSpine = renderedSpine
            hasReachedPage = true
            moved = true
            if (boundaryDirection == null) writer.submit(progress(current.anchor), timerScope = scope)
        }
    })
    val latestFailure by rememberUpdatedState<(String) -> Unit>({ failure = it; loading = false; turning = false })
    DisposableEffect(view) {
        view.onPosition = { latestPosition(it) }
        view.onUserScrollPosition = { latestUserScrollPosition(it) }
        view.onFailure = { latestFailure(it) }
        onDispose { if (!closing) writer.detach(flushMatured = false, chapterId = chapterId); view.dispose() }
    }
    LaunchedEffect(spine, reload) {
        val targetSpine = spine
        renderedSpine = -1
        view.beginSectionLoad()
        loading = true
        failure = null
        sections?.retainAround(targetSpine, spineCount)
        illustrations.retainAround(targetSpine, spineCount)
        try {
            if (offlineProvider != null) {
                val token = UUID.randomUUID().toString()
                val section = withContext(Dispatchers.IO) {
                    offlineProvider.section(
                        index = targetSpine,
                        resourceUrl = { entry -> offlineNovelResourceUrl(token, entry) },
                        ensureActive = { coroutineContext.ensureActive() }
                    )
                }
                withContext(Dispatchers.Main.immediate) {
                    illustrations.setOfflineToken(token)
                    renderedSpine = targetSpine
                    view.open(
                        fragment = section.html,
                        baseUrl = baseUrl,
                        chapterId = chapterId,
                        anchor = savedAnchor,
                        last = openLast,
                        vertical = if (preferences.automaticWritingStyle) null else preferences.vertical,
                        location = savedLocation,
                        preferences = preferences,
                        illustrations = illustrations,
                        spine = targetSpine,
                        offlineProvider = offlineProvider,
                        offlineCss = section.css,
                        offlineSessionToken = token
                    )
                    renderedFonts = novelFontsJson(preferences.fonts)
                }
            } else {
                val sectionCache = sections ?: throw IllegalStateException("Offline book or API required.")
                val html = sectionCache.get(targetSpine)
                withContext(Dispatchers.Default) { illustrations.prepare(targetSpine, html, speculative = false) }
                withContext(Dispatchers.Main.immediate) {
                    renderedSpine = targetSpine
                    view.open(html, baseUrl, chapterId, savedAnchor, openLast,
                        if (preferences.automaticWritingStyle) null else preferences.vertical, savedLocation, preferences,
                        illustrations, targetSpine)
                    renderedFonts = novelFontsJson(preferences.fonts)
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Throwable) { failure = "Could not load this EPUB section."; loading = false }
    }
    LaunchedEffect(loading, failure, renderedSpine) {
        if (!sectionUnavailable() && currentSpineRendered()) sections?.prefetchAround(spine, spineCount)
    }
    LaunchedEffect(menu) { onMenuChanged(menu); if (!menu) contentsList = false }
    LaunchedEffect(menu, bookmarks) { if (menu) bookmarks?.refresh() }
    LaunchedEffect(contentsList, contentsTab, contents) {
        if (contentsList && (bookmarks == null || contentsTab == 0) && contents?.state?.loaded == false) contents.refresh()
    }
    LaunchedEffect(position, spine, loading, writingStyle, fontSize, contents?.state?.entries) {
        currentContentsEntry = null
        if (!loading && contents?.state?.loaded == true) {
            val entries = contents.state.entries
            val parts = entries.filter { it.page == spine && it.part.isNotBlank() }.map { it.part }.distinct()
            val reached = suspendCancellableCoroutine<Set<String>?> { continuation ->
                view.contentsParts(parts) { if (continuation.isActive) continuation.resume(it) }
            }
            currentContentsEntry = currentNovelContentsEntry(entries, spine, reached.orEmpty())
        }
    }
    LaunchedEffect(menu, position, spine, loading, turning, writingStyle, fontSize,
        bookmarks?.state?.items, bookmarks?.state?.loaded, bookmarks?.state?.loading) {
        bookmarkContext = null
        if (menu && pageSettled() && bookmarks?.state?.loaded == true) {
            val items = bookmarks.state.items.filter { it.pageNumber == spine }
            bookmarkContext = suspendCancellableCoroutine { continuation ->
                view.bookmarkContext(items) { if (continuation.isActive) continuation.resume(it) }
            }
            if (bookmarkContext == null) bookmarkPositionError = "Could not locate this page. Reopen the menu to retry."
        }
    }
    LaunchedEffect(pendingBookmarkAnchor, loading) {
        val anchor = pendingBookmarkAnchor ?: return@LaunchedEffect
        if (loading || closing || failure != null) return@LaunchedEffect
        pendingBookmarkAnchor = null
        turning = true
        view.jumpToBookmark(anchor) { error ->
            turning = false
            bookmarkPositionError = error
            if (error != null && !menu) Toast.makeText(context, error, Toast.LENGTH_SHORT).show()
            if (error == null) {
                position?.let { jumpBack.jumped(it.jumpLocation(reachedSpine)) }
                contentsList = false; menu = false
            }
        }
    }
    BackHandler { when { illustration != null -> illustration = null; contentsList && menu -> contentsList = false; menu -> menu = false; else -> close() } }
    ReaderKeyEffect(
        if (rightToLeft) ReaderReadingDirection.RightToLeft else ReaderReadingDirection.LeftToRight,
        volumeKeys, isBlocked = { illustration != null || menu || dragging || leavingChapter() || failure != null },
        onTurn = { turn(if (it == ReaderTurnDirection.Next) 1 else -1) }
    )

    BoxWithConstraints(Modifier.fillMaxSize().background(Color(colors.background))) {
        fun openIllustration(
            point: androidx.compose.ui.geometry.Offset,
            isStillValid: () -> Boolean = { true },
            onResult: (Boolean) -> Unit = {}
        ) {
            if (illustrationLookup || menu || !pageSettled() || leavingChapter() || boundary != null || failure != null || !isStillValid()) {
                onResult(false)
                return
            }
            val targetSpine = spine
            val targetScreen = position?.screen
            val targetGeneration = view.currentGeneration
            val activeToken = view.activeOfflineSessionToken
            illustrationLookup = true
            // Geometry is queried at the gesture: an image can finish after the last position report.
            view.illustrationAt(point) { rawUrl ->
                val valid = rawUrl != null && isStillValid() && targetSpine == spine &&
                    (preferences.isScrollMode || targetScreen == position?.screen) &&
                    targetGeneration == view.currentGeneration &&
                    !menu && pageSettled() && !closing && !chapterSwitching && failure == null && boundary == null &&
                    if (offlineBook != null) view.isOfflineResourceAllowed(rawUrl)
                    else novelResourceAllowed(rawUrl, baseUrl, chapterId)
                if (!valid || rawUrl == null) {
                    illustrationLookup = false
                    onResult(false)
                    return@illustrationAt
                }
                if (offlineBook != null) {
                    scope.launch {
                        try {
                            val resolved = illustrations.resolveOfflineViewerUrl(context.cacheDir, rawUrl, activeToken)
                            if (resolved != null && isStillValid() && targetSpine == spine && targetGeneration == view.currentGeneration &&
                                !menu && pageSettled() && !closing && !chapterSwitching && failure == null && boundary == null) {
                                queuedTurns = emptyList()
                                illustrationZoom = pendingIllustrationZoom
                                illustration = resolved
                                onResult(true)
                            } else {
                                onResult(false)
                            }
                        } finally {
                            illustrationLookup = false
                        }
                    }
                } else {
                    illustrationLookup = false
                    queuedTurns = emptyList()
                    illustrationZoom = pendingIllustrationZoom
                    illustration = rawUrl
                    onResult(true)
                }
            }
        }
        fun handleLink(link: NovelLink) {
            when (link) {
                is NovelLink.Internal -> openLocation(link.page, link.anchor)
                is NovelLink.External -> {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link.url)).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE)
                    }) }.onFailure { Toast.makeText(context, "Could not open this link in a browser.", Toast.LENGTH_SHORT).show() }
                }
                NovelLink.None, NovelLink.Ignored -> Unit
            }
        }
        fun scrollTransition(edge: OverscrollEdge) {
            if (illustration != null || menu || !pageSettled() || failure != null || leavingChapter() || boundary != null) return
            if (edge == OverscrollEdge.Previous && spine <= 0 && neighbors.previous == null) return
            if (edge == OverscrollEdge.Next && spine >= spineCount - 1 && neighbors.next == null) return
            val delta = if (edge == OverscrollEdge.Next) 1 else -1
            val from = position?.jumpLocation(reachedSpine) ?: ReaderJumpLocation(reachedSpine)
            sectionBoundary(delta, from)
        }
        val latestScrollIsVertical by rememberUpdatedState(position?.vertical ?: preferences.vertical)
        val latestScrollMenu by rememberUpdatedState(menu)
        val latestScrollBlocked by rememberUpdatedState(
            illustration != null || !pageSettled() || leavingChapter() || boundary != null || failure != null || !currentSpineRendered()
        )
        val latestBoundarySnapshot by rememberUpdatedState<() -> OverscrollBoundarySnapshot>({
            val isVert = position?.vertical ?: preferences.vertical
            val currentPos = position
            OverscrollBoundarySnapshot(
                vertical = isVert,
                jsGeneration = positionGeneration,
                currentGeneration = view.currentGeneration,
                jsAtStart = currentPos?.scrollAtStart == true,
                jsAtEnd = currentPos?.scrollAtEnd == true,
                nativeCanScrollTowardStart = if (isVert) view.canScrollHorizontally(1) else view.canScrollVertically(-1),
                nativeCanScrollTowardEnd = if (isVert) view.canScrollHorizontally(-1) else view.canScrollVertically(1),
                canNavigatePrevious = spine > 0 || neighbors.previous != null,
                canNavigateNext = spine < spineCount - 1 || neighbors.next != null
            )
        })
        val latestFindLink by rememberUpdatedState<(Float, Float) -> NovelLink>({ x, y ->
            val snapshot = position
            if (pageSettled() && failure == null && boundary == null && currentSpineRendered() &&
                snapshot?.viewportWidthPx == view.width && snapshot.viewportHeightPx == view.height
            ) {
                novelLinkAt(snapshot.links, x, y, view.width, view.height, spine, spineCount)
            } else NovelLink.None
        })
        val latestHandleLink by rememberUpdatedState(::handleLink)
        val latestToggleMenu by rememberUpdatedState<() -> Unit>({
            if (illustration == null && boundary == null && !leavingChapter()) menu = !menu
        })
        val latestDoubleTapIllustration by rememberUpdatedState<(androidx.compose.ui.geometry.Offset, () -> Boolean, (Boolean) -> Unit) -> Unit>({ point, isStillValid, onResult ->
            pendingIllustrationZoom = ReaderZoomPanState()
            openIllustration(point, isStillValid = isStillValid, onResult = onResult)
        })
        val latestScrollTransition by rememberUpdatedState(::scrollTransition)
        val overscrollThresholdPx = with(density) { 72.dp.toPx() }
        val scrollBridge = remember(view, overscrollThresholdPx) {
            NovelScrollTouchBridge(
                context = context,
                view = view,
                thresholdPx = overscrollThresholdPx,
                isVertical = { latestScrollIsVertical },
                isMenuOpen = { latestScrollMenu },
                isBlocked = { latestScrollBlocked },
                boundarySnapshot = { latestBoundarySnapshot() },
                findLink = { x, y -> latestFindLink(x, y) },
                onLink = { latestHandleLink(it) },
                onToggleMenu = { latestToggleMenu() },
                onDoubleTapIllustration = { point, isStillValid, onResult -> latestDoubleTapIllustration(point, isStillValid, onResult) },
                onTransition = { latestScrollTransition(it) },
                onMotionStateChanged = { scrollMotionState = it },
                onOverscrollChanged = { overscrollState = it }
            )
        }
        DisposableEffect(view, preferences.isScrollMode, scrollBridge) {
            if (preferences.isScrollMode) {
                view.scrollTouchDelegate = scrollBridge::onTouchEvent
                view.onRootScrollChanged = scrollBridge::onRootScrollChanged
            } else {
                view.scrollTouchDelegate = null
                view.onRootScrollChanged = null
                scrollBridge.reset()
            }
            onDispose {
                view.scrollTouchDelegate = null
                view.onRootScrollChanged = null
                scrollBridge.reset()
            }
        }
        LaunchedEffect(spine, preferences.readingMode, writingStyle, menu, loading) {
            scrollBridge.reset()
        }

        AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
        previousFrame?.let { Image(it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
        if (!preferences.isScrollMode) {
            ReaderTapLayer(
                ReaderGestureConfig(
                    rightToLeft = rightToLeft,
                    onNextSpread = { turn(1) }, onPreviousSpread = { turn(-1) },
                    onNextSingle = { turn(1) }, onPreviousSingle = { turn(-1) },
                    onCenterTap = { if (illustration == null && boundary == null && !leavingChapter()) menu = !menu },
                    onDoubleTap = { point -> pendingIllustrationZoom = ReaderZoomPanState(); openIllustration(point) },
                    onTransform = { scale, pan, focal ->
                        if (illustration != null) {
                            illustrationZoom = illustrationZoom.withTransform(scale, pan, focal, 1f,
                                constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
                        } else {
                            if (!illustrationLookup) pendingIllustrationZoom = ReaderZoomPanState()
                            pendingIllustrationZoom = pendingIllustrationZoom.withTransform(scale, pan, focal, 1f,
                                constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
                            openIllustration(focal)
                        }
                    },
                    interceptTap = intercept@ { tap, fallback ->
                        // With the menu open, the centre closes it; side taps reach turn(), which ignores them.
                        if (menu) return@intercept fallback()
                        if (illustration != null || leavingChapter() || dragging) return@intercept
                        val snapshot = position
                        val link = if (pageSettled() && failure == null && boundary == null && currentSpineRendered() &&
                            snapshot?.viewportWidthPx == view.width && snapshot.viewportHeightPx == view.height)
                            novelLinkAt(snapshot.links, tap.x, tap.y, view.width, view.height, spine, spineCount) else NovelLink.None
                        if (link == NovelLink.None) fallback() else handleLink(link)
                    },
                    turnVisualDistancePx = constraints.maxWidth.toFloat(),
                    onTurnDragStart = { direction, _ -> dragging = true; dragDirection = direction; dragProgress = 0f },
                    onTurnDrag = { direction, progress, _ -> dragDirection = direction; dragProgress = progress },
                    onTurnDragEnd = { velocity ->
                        dragging = false
                        if (shouldCommitReaderTurn(dragProgress, velocity, dragDirection, preferences.rightToLeft, minimumFlingVelocity)) dragDirection?.let {
                            turn(if (it == ReaderTurnDirection.Next) 1 else -1)
                        }
                        dragDirection = null
                    }, onTurnDragCancel = { dragging = false; dragDirection = null },
                    closeSwipeEnabled = !menu && pageSettled() && !chapterSwitching,
                    closeVisualDistancePx = constraints.maxHeight.toFloat(),
                    onCloseDrag = { dragging = true }, onCloseDragCancel = { dragging = false },
                    onCloseDragEnd = { committed -> dragging = false; if (committed) close() }
                )
            )
        } else {
            val isVert = position?.vertical ?: preferences.vertical
            val showEdgeControls = scrollMotionState == ScrollMotionState.Idle && !menu && pageSettled() &&
                failure == null && boundary == null && illustration == null && !leavingChapter() && currentSpineRendered()
            val canPrev = spine > 0 || neighbors.previous != null
            val canNext = spine < spineCount - 1 || neighbors.next != null
            val prevAlignment = if (isVert) Alignment.CenterEnd else Alignment.TopCenter
            val nextAlignment = if (isVert) Alignment.CenterStart else Alignment.BottomCenter
            if (showEdgeControls && position?.scrollAtStart == true && canPrev && overscrollState.edge == null) {
                Surface(
                    onClick = { scrollTransition(OverscrollEdge.Previous) },
                    shape = RoundedCornerShape(999.dp),
                    color = Color(colors.background).copy(alpha = 0.88f),
                    border = BorderStroke(1.dp, Color(colors.text).copy(alpha = 0.22f)),
                    modifier = Modifier
                        .align(prevAlignment)
                        .safeDrawingPadding()
                        .padding(12.dp)
                        .semantics { contentDescription = "Previous section" }
                ) {
                    Text(
                        text = if (spine > 0) "Previous" else "Previous chapter",
                        color = Color(colors.text).copy(alpha = 0.85f),
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                    )
                }
            }
            if (showEdgeControls && position?.scrollAtEnd == true && canNext && overscrollState.edge == null) {
                Surface(
                    onClick = { scrollTransition(OverscrollEdge.Next) },
                    shape = RoundedCornerShape(999.dp),
                    color = Color(colors.background).copy(alpha = 0.88f),
                    border = BorderStroke(1.dp, Color(colors.text).copy(alpha = 0.22f)),
                    modifier = Modifier
                        .align(nextAlignment)
                        .safeDrawingPadding()
                        .padding(12.dp)
                        .semantics { contentDescription = "Next section" }
                ) {
                    Text(
                        text = if (spine < spineCount - 1) "Next" else "Next chapter",
                        color = Color(colors.text).copy(alpha = 0.85f),
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                    )
                }
            }
            val pullEdge = overscrollState.edge
            if (pullEdge != null && overscrollState.progress > 0.05f && !menu && !loading &&
                failure == null && boundary == null && illustration == null
            ) {
                val ready = overscrollState.progress >= 1f
                val label = when (pullEdge) {
                    OverscrollEdge.Previous -> if (ready) "Release for previous" else "Pull for previous"
                    OverscrollEdge.Next -> if (ready) "Release for next" else "Pull for next"
                }
                val pullAlignment = if (pullEdge == OverscrollEdge.Previous) prevAlignment else nextAlignment
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = Color(colors.text).copy(alpha = if (ready) 0.20f else 0.12f),
                    border = BorderStroke(1.dp, Color(colors.text).copy(alpha = if (ready) 0.50f else 0.25f)),
                    modifier = Modifier
                        .align(pullAlignment)
                        .safeDrawingPadding()
                        .padding(16.dp)
                        .graphicsLayer {
                            alpha = (0.4f + 0.6f * overscrollState.progress).coerceIn(0f, 1f)
                        }
                ) {
                    Text(
                        text = label,
                        color = Color(colors.text),
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                    )
                }
            }
        }
        Box(Modifier.fillMaxSize().semantics {
            contentDescription = when {
                sectionUnavailable() -> "Loading EPUB"
                boundary != null -> "EPUB chapter boundary"
                else -> "EPUB page"
            }
            stateDescription = "Page ${spine + 1} / $spineCount • Screen ${(position?.screen ?: 0) + 1} / ${position?.count ?: 1}"
        })
        if (loading && previousFrame != null) {
            Text("...", color = Color(colors.text).copy(alpha = .45f),
                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp).semantics { contentDescription = "Loading EPUB section" })
        } else if (sectionUnavailable()) {
            Column(Modifier.align(Alignment.Center).background(Color(colors.background)).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(failure ?: "Opening EPUB...", color = Color(colors.text))
                if (failure != null) TextButton(onClick = { reload++ }) { Text("Retry") }
                TextButton(onClick = ::close) { Text("Back to series") }
            }
        }
        boundary?.let {
            ReaderChapterBoundaryScreen(seriesName, it, chapterSwitching, switchError != null,
                onContinue = ::continueChapter, onBackToSeries = ::close)
        }
        if (menu && contentsList && contents != null) {
            NovelContentsScreen(seriesName, contents.state, bookmarks?.state, contentsTab, currentContentsEntry,
                enabled = pageSettled() && !leavingChapter(),
                feedback = bookmarkPositionError,
                onBack = { contentsList = false }, onDismiss = { contentsList = false; menu = false },
                onRefresh = { bookmarkPositionError = null; scope.launch {
                    if (bookmarks == null || contentsTab == 0) contents.refresh() else bookmarks.refresh()
                } },
                onTab = { bookmarkPositionError = null; contentsTab = it },
                onOpenContents = { openLocation(it.page, novelContentsAnchor(it.part)) },
                onOpenBookmark = { openLocation(it.pageNumber, it.bookScrollId) },
                onRemove = { scope.launch { bookmarks?.remove(it) } })
        } else if (menu) {
            val currentLocation = position?.takeIf { pageSettled() && failure == null }
                ?.jumpLocation(reachedSpine)
            val returnTarget = currentLocation?.let(jumpBack::target)?.takeIf {
                it.page in 0 until spineCount && (it.page != spine || it.anchor != null || it.textPosition != null)
            }
            val bookmarkState = bookmarks?.state?.let { state -> ReaderBookmarkState(
                pages = if (bookmarkContext?.visible?.isNotEmpty() == true) setOf(spine) else emptySet(),
                loaded = state.loaded && bookmarkContext != null,
                loading = state.loading || checkingBookmark || !pageSettled() ||
                    (state.loaded && bookmarkContext == null && bookmarkPositionError == null),
                savingPage = spine.takeIf { state.saving }, message = state.message,
                error = bookmarkPositionError ?: state.error)
            }
            NovelReaderMenu(seriesName, currentChapter.menuIssueLabel, spine, spineCount, position,
                preferences.copy(writingStyle = if (position?.vertical ?: preferences.vertical) 1 else 0),
                enabled = !loading && failure == null && !turning,
                onBack = ::close, onDismiss = { menu = false },
                onWritingStyle = { writingStyle = it; persistOverrides(style = it); view.setVertical(it == 1) },
                onReadingMode = { mode ->
                    readingModeOverride = mode.name
                    persistOverrides(mode = mode)
                    scrollBridge.reset()
                    view.setReadingMode(mode)
                },
                onFontSize = { fontSizeOverride = it; persistOverrides(font = it) },
                onJumpToPage = { loadSpine(it, navigation = NovelJumpLanding.Jump) },
                jumpBackPage = returnTarget?.page,
                onJumpBack = {
                    if (returnTarget != null && currentLocation != null) {
                        val precise = returnTarget.textPosition?.let { "{\"text\":${it.text},\"offset\":${it.offset}}" }
                        val last = precise == null && returnTarget.lastScreen
                        if (returnTarget.page == spine) {
                            turning = true
                            moved = true
                            view.restoreReadingPosition(returnTarget.anchor, precise, last) { landed ->
                                if (currentSpineRendered() && !closing) {
                                    jumpBack.returned(currentLocation, landed.jumpLocation(spine))
                                }
                            }
                        } else {
                            loadSpine(returnTarget.page, last = last, anchor = returnTarget.anchor, precise = precise,
                                navigation = NovelJumpLanding.Return(currentLocation))
                        }
                    }
                },
                onBackground = { backgroundOverride = it.name; persistOverrides(background = it) },
                bookmarkState = bookmarkState,
                onOpenContents = { bookmarkPositionError = null; contentsList = true },
                showContents = contents != null,
                onBookmark = {
                    if (bookmarks != null && !checkingBookmark && !bookmarks.state.busy && pageSettled()) {
                        checkingBookmark = true
                        val targetSpine = spine
                        scope.launch {
                            try {
                                if (!bookmarks.state.loaded) { bookmarkPositionError = null; bookmarks.refresh() }
                                else {
                                    val target = suspendCancellableCoroutine<NovelBookmarkContext?> { continuation ->
                                        view.bookmarkContext(bookmarks.state.items.filter { it.pageNumber == targetSpine }) {
                                            if (continuation.isActive) continuation.resume(it)
                                        }
                                    }
                                    if (target == null) bookmarkPositionError = "Could not locate this page. Reopen the menu to retry."
                                    else if (targetSpine == spine && menu && !closing && !loading) {
                                        bookmarks.toggle(targetSpine, target)
                                    }
                                }
                            } finally { checkingBookmark = false }
                        }
                    }
                })
        }
        illustration?.let { url ->
            ReaderIllustrationViewer(url, imageLoader, Color(colors.background), Color(colors.text),
                illustrationZoom, { illustrationZoom = it }, { illustration = null })
        }
    }
}
