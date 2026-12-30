package com.goldcd.audiobookdrive.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.util.LruCache
import android.widget.RemoteViews
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.AndroidRemoteViews
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.LinearProgressIndicator
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.goldcd.audiobookdrive.AudiobookDriveApp
import com.goldcd.audiobookdrive.MainActivity
import com.goldcd.audiobookdrive.R
import com.goldcd.audiobookdrive.data.LibraryRepository
import com.goldcd.audiobookdrive.model.AudiobookEntry
import com.goldcd.audiobookdrive.model.SyncedPlayerState
import com.goldcd.audiobookdrive.playback.LiveServicePlaybackSnapshot
import com.goldcd.audiobookdrive.playback.PlaybackLiveRegistry
import com.goldcd.audiobookdrive.playback.PlaybackService
import com.goldcd.audiobookdrive.ui.util.Formatters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

object AudiobookWidgetUpdater {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var pendingJob: Job? = null

    private fun hasAnyPlacedWidgets(context: Context): Boolean {
        val mgr = AppWidgetManager.getInstance(context) ?: return false
        val compactIds = mgr.getAppWidgetIds(ComponentName(context, CompactAudiobookWidgetReceiver::class.java))
        if (compactIds != null && compactIds.isNotEmpty()) return true
        val wideIds = mgr.getAppWidgetIds(ComponentName(context, WideAudiobookWidgetReceiver::class.java))
        return wideIds != null && wideIds.isNotEmpty()
    }

    fun requestUpdate(context: Context, forceEvenIfScreenOff: Boolean = false) {
        val appCtx = context.applicationContext
        // Skip Glance/WorkManager wakeup entirely if user has not placed any widgets on their home screen
        if (!hasAnyPlacedWidgets(appCtx)) return

        // Skip periodic progress updates when the phone screen is turned off in a pocket/car
        if (!forceEvenIfScreenOff) {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && !pm.isInteractive) return
        }

        pendingJob?.cancel()
        pendingJob = scope.launch {
            delay(80L)
            runCatching {
                AudiobookPlayerWidget().updateAll(appCtx)
            }
        }
    }
}

private data class WidgetDisplayData(
    val hasBook: Boolean,
    val title: String = "",
    val author: String = "",
    val chapterLine: String = "",
    val positionLineCompact: String = "",
    val positionLineExpanded: String = "",
    val isPlaying: Boolean = false,
    val progressFraction: Float = 0f,
    val progressPercent: Int = 0,
    val skipBackSec: Int = 30,
    val skipForwardSec: Int = 30,
    val coverBitmap: Bitmap? = null
)

/**
 * Single responsive Jetpack Glance widget backing both the 2x1 Compact and 4x1 Wide picker presets,
 * and seamlessly expanding into a 4x2 full transport card when dragged taller on the home screen.
 */
class AudiobookPlayerWidget : GlanceAppWidget() {

    companion object {
        // Responsive (width x height) matrix covering:
        // - 2x1 compact widgets on short/landscape (50dp+) and standard/tall (72dp+) rows
        // - 3x1 or heavily display-zoomed (<245dp wide) wide widgets without cramping text
        // - 4x1 standard wide widgets across ultra-short (50-73dp), medium 5x6 (74-95dp), and roomy 4x5 (96-144dp) grids
        // - 3x2 / 4x2 expanded multi-row transport cards (145dp+)
        private val SIZE_2X1_SHORT = DpSize(110.dp, 50.dp)
        private val SIZE_2X1_REGULAR = DpSize(110.dp, 72.dp)
        private val SIZE_NARROW_WIDE_SHORT = DpSize(195.dp, 50.dp)
        private val SIZE_NARROW_WIDE_MEDIUM = DpSize(195.dp, 74.dp)
        private val SIZE_NARROW_WIDE_EXPANDED = DpSize(195.dp, 145.dp)
        private val SIZE_WIDE_SHORT = DpSize(245.dp, 50.dp)
        private val SIZE_WIDE_MEDIUM = DpSize(245.dp, 74.dp)
        private val SIZE_WIDE_ROOMY = DpSize(245.dp, 96.dp)
        private val SIZE_WIDE_EXPANDED = DpSize(245.dp, 145.dp)

        internal fun sanitizeSingleLine(raw: String, fallback: String = ""): String {
            val cleaned = raw.replace(Regex("\\s+"), " ").trim()
            return cleaned.ifEmpty { fallback }
        }

        internal fun computeCappedWidgetSp(
            baseSp: Float,
            systemFontScale: Float,
            maxEffectiveScale: Float = 1.08f
        ): Float {
            val safeScale = systemFontScale.coerceAtLeast(0.85f)
            return if (safeScale <= maxEffectiveScale) {
                baseSp
            } else {
                (baseSp * maxEffectiveScale) / safeScale
            }
        }

        // Audiobook Drive Day/Night widget palette matching Theme.kt
        private val SurfaceBg = ColorProvider(day = Color(0xFFFAF8F5), night = Color(0xFF161D26))
        private val TitleText = ColorProvider(day = Color(0xFF181C20), night = Color(0xFFE3E7ED))
        private val SubText = ColorProvider(day = Color(0xFF374151), night = Color(0xFFC1C7D0))
        private val MutedText = ColorProvider(day = Color(0xFF5B626A), night = Color(0xFF98A2B3))
        private val PlayBtnBg = ColorProvider(day = Color(0xFF1E3A5F), night = Color(0xFF8CC0FF))
        private val PlayBtnFg = ColorProvider(day = Color(0xFFFFFFFF), night = Color(0xFF00315C))
        private val SecBtnBg = ColorProvider(day = Color(0xFFEDEAE4), night = Color(0xFF222B38))
        private val SecBtnFg = ColorProvider(day = Color(0xFF1E3A5F), night = Color(0xFFE3E7ED))
        private val CoverFallbackBg = ColorProvider(day = Color(0xFF1E3A5F), night = Color(0xFF19487A))
        private val CoverFallbackFg = ColorProvider(day = Color(0xFFFFFFFF), night = Color(0xFFD7E6FA))
        private val ProgressColor = ColorProvider(day = Color(0xFFD97706), night = Color(0xFFFBBF24))
        private val ProgressTrack = ColorProvider(day = Color(0xFFE2DDD5), night = Color(0xFF283241))

        private val coverBitmapCache = object : LruCache<String, Bitmap>(8) {}
    }

    override val sizeMode: SizeMode = SizeMode.Responsive(
        setOf(
            SIZE_2X1_SHORT,
            SIZE_2X1_REGULAR,
            SIZE_NARROW_WIDE_SHORT,
            SIZE_NARROW_WIDE_MEDIUM,
            SIZE_NARROW_WIDE_EXPANDED,
            SIZE_WIDE_SHORT,
            SIZE_WIDE_MEDIUM,
            SIZE_WIDE_ROOMY,
            SIZE_WIDE_EXPANDED
        )
    )

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val app = context.applicationContext as AudiobookDriveApp
        val repo = app.repository
        repo.awaitInitialLoad()

        provideContent {
            // Observe StateFlows directly inside provideContent so Glance's active
            // AppWidgetSession recomposes immediately when Play/Pause, seek, or book state changes!
            val live by PlaybackLiveRegistry.snapshot.collectAsState()
            val state by repo.playerState.collectAsState()
            val books by repo.books.collectAsState()

            val data = remember(live, state, books) {
                buildWidgetDisplayData(repo, live, state, books)
            }
            GlanceTheme {
                WidgetRootContent(data)
            }
        }
    }

    private fun buildWidgetDisplayData(
        repo: LibraryRepository,
        live: LiveServicePlaybackSnapshot,
        state: SyncedPlayerState,
        allBooks: List<AudiobookEntry>
    ): WidgetDisplayData {
        val settings = state.settings
        val downloaded = allBooks.filter {
            it.isDownloaded && !it.localFilePath.isNullOrBlank() && File(it.localFilePath).exists()
        }

        val activeBook = when {
            live.isServiceActive && !live.activeBookId.isNullOrBlank() ->
                downloaded.firstOrNull { it.id == live.activeBookId }
            else -> null
        } ?: downloaded.firstOrNull { it.id == settings.lastActiveBookId }
            ?: downloaded.maxByOrNull { state.bookStates[it.id]?.lastPlayedEpochMs ?: it.dateAddedEpochMs }

        if (activeBook == null) {
            return WidgetDisplayData(
                hasBook = false,
                skipBackSec = settings.skipBackSec,
                skipForwardSec = settings.skipForwardSec
            )
        }

        val savedBookState = state.bookStates[activeBook.id]
        val isCurrentInLiveService = live.isServiceActive && live.activeBookId == activeBook.id
        val posMs = if (isCurrentInLiveService) live.positionMs else (savedBookState?.positionMs ?: 0L)
        val durMs = (if (isCurrentInLiveService && live.durationMs > 0) live.durationMs else null)
            ?: savedBookState?.durationMs?.takeIf { it > 0 }
            ?: activeBook.durationMs
        val isPlaying = isCurrentInLiveService && live.isPlaying
        val frac = if (durMs > 0) (posMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f) else 0f
        val pct = (frac * 100f).roundToInt().coerceIn(0, 100)

        val cleanTitle = sanitizeSingleLine(activeBook.title, "Untitled Audiobook")
        val cleanAuthor = sanitizeSingleLine(activeBook.author, "Unknown Author")
        val chapter = activeBook.chapterAt(posMs)
        val chapterText = if (chapter != null && activeBook.chapters.size > 1) {
            sanitizeSingleLine(chapter.title, "Chapter ${chapter.index + 1}")
        } else {
            cleanAuthor
        }
        val posCompact = if (durMs > 0) {
            "${Formatters.formatHumanDurationShort(posMs)} / ${Formatters.formatHumanDurationShort(durMs)} • $pct%"
        } else {
            "$pct%"
        }
        val posExpanded = if (durMs > 0) {
            "${Formatters.formatHumanDurationShort(posMs)} / ${Formatters.formatHumanDurationShort(durMs)} ($pct%)"
        } else {
            "$pct%"
        }

        val coverFile = repo.getCoverFile(activeBook)
        // Center-cropped 128x128 RGB_565 bitmap (~32 KB) keeps multi-bucket RemoteViews IPC tiny and undistorted
        val coverBmp = getOrDecodeCachedCoverBitmap(coverFile, targetPx = 128)

        return WidgetDisplayData(
            hasBook = true,
            title = cleanTitle,
            author = cleanAuthor,
            chapterLine = chapterText,
            positionLineCompact = posCompact,
            positionLineExpanded = posExpanded,
            isPlaying = isPlaying,
            progressFraction = frac,
            progressPercent = pct,
            skipBackSec = settings.skipBackSec,
            skipForwardSec = settings.skipForwardSec,
            coverBitmap = coverBmp
        )
    }

    private fun getOrDecodeCachedCoverBitmap(file: File?, targetPx: Int): Bitmap? {
        if (file == null || !file.exists() || file.length() <= 0L) return null
        val cacheKey = "${file.absolutePath}:${file.lastModified()}:$targetPx:565"
        synchronized(coverBitmapCache) {
            coverBitmapCache.get(cacheKey)?.let { if (!it.isRecycled) return it }
        }
        val decoded = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sampleSize = 1
            val minSide = minOf(bounds.outWidth, bounds.outHeight)
            while (minSide / (sampleSize * 2) >= targetPx) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val raw = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null

            // Center-crop rectangular covers (e.g. tall MP3 sidecar jackets) onto an opaque RGB_565 square
            val cropSide = minOf(raw.width, raw.height)
            val srcLeft = (raw.width - cropSide) / 2
            val srcTop = (raw.height - cropSide) / 2
            val out = Bitmap.createBitmap(targetPx, targetPx, Bitmap.Config.RGB_565)
            val canvas = Canvas(out)
            canvas.drawColor(0xFF1E3A5F.toInt())
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(
                raw,
                Rect(srcLeft, srcTop, srcLeft + cropSide, srcTop + cropSide),
                Rect(0, 0, targetPx, targetPx),
                paint
            )
            raw.recycle()
            out
        }.getOrNull() ?: return null

        synchronized(coverBitmapCache) {
            coverBitmapCache.put(cacheKey, decoded)
        }
        return decoded
    }

    @Composable
    private fun widgetCappedSp(baseSp: Float, maxEffectiveScale: Float = 1.08f): TextUnit {
        val rawScale = LocalContext.current.resources.configuration.fontScale
        return computeCappedWidgetSp(baseSp, rawScale, maxEffectiveScale).sp
    }

    @Composable
    private fun WidgetRootContent(data: WidgetDisplayData) {
        val size = LocalSize.current
        val isWide = size.width >= 195.dp
        val isFullWide = size.width >= 245.dp
        val isTall = size.height >= 140.dp
        val isShort = size.height < 72.dp
        val isRoomySingleRow = size.height >= 95.dp

        Box(
            modifier = GlanceModifier
                .fillMaxSize()
                .cornerRadius(22.dp)
                .background(SurfaceBg)
                .clickable(actionStartActivity<MainActivity>())
        ) {
            if (!data.hasBook) {
                EmptyWidgetView(isWide = isWide, isShort = isShort)
            } else {
                when {
                    isWide && isTall -> Expanded4x2View(data = data, showChapterButtons = isFullWide)
                    isWide -> Wide4x1View(
                        data = data,
                        isShort = isShort,
                        isRoomy = isRoomySingleRow,
                        showRewind = isFullWide
                    )
                    else -> Compact2x1View(data = data, isShort = isShort)
                }
            }
        }
    }

    @Composable
    private fun EmptyWidgetView(isWide: Boolean, isShort: Boolean) {
        val iconBoxDp = if (isShort) 36 else 44
        val iconDp = if (isShort) 20 else 24
        Row(
            modifier = GlanceModifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = if (isShort) 4.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = GlanceModifier
                    .size(iconBoxDp.dp)
                    .cornerRadius(if (isShort) 11.dp else 14.dp)
                    .background(CoverFallbackBg),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    provider = ImageProvider(R.drawable.ic_widget_headphones),
                    contentDescription = "Audiobook Drive",
                    colorFilter = ColorFilter.tint(CoverFallbackFg),
                    modifier = GlanceModifier.size(iconDp.dp)
                )
            }
            Spacer(modifier = GlanceModifier.width(10.dp))
            Column(modifier = GlanceModifier.defaultWeight()) {
                Text(
                    text = if (isWide) "Audiobook Drive" else "Open App",
                    maxLines = 1,
                    style = TextStyle(
                        color = TitleText,
                        fontSize = widgetCappedSp(13f),
                        fontWeight = FontWeight.Bold
                    )
                )
                if (isWide) {
                    Text(
                        text = "Tap to download a book for offline play",
                        maxLines = 1,
                        style = TextStyle(color = SubText, fontSize = widgetCappedSp(11f))
                    )
                }
            }
        }
    }

    @Composable
    private fun Compact2x1View(data: WidgetDisplayData, isShort: Boolean) {
        val coverDp = if (isShort) 42 else 52
        val btnWidthDp = if (isShort) 44 else 50
        val btnHeightDp = if (isShort) 42 else 52
        val cornerDp = if (isShort) 13 else 15
        val iconDp = if (isShort) 22 else 25
        val hPad = if (isShort) 8.dp else 10.dp
        val vPad = if (isShort) 4.dp else 6.dp

        Row(
            modifier = GlanceModifier
                .fillMaxSize()
                .padding(horizontal = hPad, vertical = vPad),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CoverThumbnailBox(bitmap = data.coverBitmap, sizeDp = coverDp, cornerDp = cornerDp)
            Spacer(modifier = GlanceModifier.defaultWeight())
            PlayPauseButton(
                isPlaying = data.isPlaying,
                widthDp = btnWidthDp,
                heightDp = btnHeightDp,
                cornerDp = cornerDp,
                iconSizeDp = iconDp
            )
        }
    }

    @Composable
    private fun Wide4x1View(
        data: WidgetDisplayData,
        isShort: Boolean,
        isRoomy: Boolean,
        showRewind: Boolean
    ) {
        val startPad = when {
            isRoomy -> 14.dp
            isShort -> 10.dp
            else -> 12.dp
        }
        val endPad = when {
            isRoomy -> 12.dp
            isShort -> 8.dp
            else -> 10.dp
        }
        val vertPad = when {
            isRoomy -> 6.dp
            isShort -> 3.dp
            else -> 4.dp
        }
        val titleLayoutRes = when {
            isRoomy -> R.layout.widget_autosize_title
            isShort -> R.layout.widget_autosize_title_compact
            else -> R.layout.widget_autosize_title_medium
        }
        val titleHeightDp = when {
            isRoomy -> 24
            isShort -> 16
            else -> 20
        }
        val titleGapDp = when {
            isRoomy -> 4.dp
            isShort -> 1.dp
            else -> 3.dp
        }
        val coverDp = when {
            isRoomy -> 44
            isShort -> 30
            else -> 38
        }
        val coverCornerDp = when {
            isRoomy -> 13
            isShort -> 9
            else -> 11
        }
        val chapterSp = when {
            isRoomy -> 12.5f
            isShort -> 10.5f
            else -> 11.5f
        }
        val posSp = when {
            isRoomy -> 11.5f
            isShort -> 9.5f
            else -> 10.5f
        }
        val fontCap = if (isShort) 1.04f else 1.08f
        val rewindDp = when {
            isRoomy -> 40
            isShort -> 30
            else -> 36
        }
        val rewindCornerDp = when {
            isRoomy -> 13
            isShort -> 10
            else -> 11
        }
        val rewindIconDp = if (isShort) 15 else 18
        val playWidthDp = when {
            isRoomy -> 54
            isShort -> 44
            else -> 50
        }
        val playHeightDp = when {
            isRoomy -> 72
            isShort -> 44
            else -> 58
        }
        val playCornerDp = when {
            isRoomy -> 18
            isShort -> 14
            else -> 16
        }
        val playIconDp = when {
            isRoomy -> 25
            isShort -> 21
            else -> 23
        }

        Row(
            modifier = GlanceModifier
                .fillMaxSize()
                .padding(start = startPad, end = endPad, top = vertPad, bottom = vertPad),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = GlanceModifier.defaultWeight()
            ) {
                AutoSizeTitleText(
                    title = data.title,
                    heightDp = titleHeightDp,
                    layoutRes = titleLayoutRes
                )
                Spacer(modifier = GlanceModifier.height(titleGapDp))
                Row(
                    modifier = GlanceModifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CoverThumbnailBox(
                        bitmap = data.coverBitmap,
                        sizeDp = coverDp,
                        cornerDp = coverCornerDp
                    )
                    Spacer(modifier = GlanceModifier.width(if (isShort) 8.dp else 10.dp))
                    Column(modifier = GlanceModifier.defaultWeight()) {
                        Text(
                            text = data.chapterLine,
                            maxLines = 1,
                            style = TextStyle(
                                color = SubText,
                                fontSize = widgetCappedSp(chapterSp, fontCap),
                                fontWeight = FontWeight.Medium
                            )
                        )
                        Text(
                            text = data.positionLineCompact,
                            maxLines = 1,
                            style = TextStyle(
                                color = MutedText,
                                fontSize = widgetCappedSp(posSp, fontCap)
                            )
                        )
                    }
                    if (showRewind) {
                        Spacer(modifier = GlanceModifier.width(if (isShort) 6.dp else 8.dp))
                        SecondaryCommandButton(
                            iconRes = R.drawable.ic_widget_replay,
                            contentDesc = "Rewind ${data.skipBackSec}s",
                            command = PlaybackService.CMD_SKIP_BACK,
                            widthDp = rewindDp,
                            heightDp = rewindDp,
                            cornerDp = rewindCornerDp,
                            iconSizeDp = rewindIconDp
                        )
                    }
                }
            }
            Spacer(modifier = GlanceModifier.width(if (isRoomy) 10.dp else 8.dp))
            PlayPauseButton(
                isPlaying = data.isPlaying,
                widthDp = playWidthDp,
                heightDp = playHeightDp,
                cornerDp = playCornerDp,
                iconSizeDp = playIconDp
            )
        }
    }

    @Composable
    private fun Expanded4x2View(data: WidgetDisplayData, showChapterButtons: Boolean) {
        Column(
            modifier = GlanceModifier
                .fillMaxSize()
                .padding(12.dp)
        ) {
            AutoSizeTitleText(
                title = data.title,
                heightDp = 24,
                layoutRes = R.layout.widget_autosize_title
            )
            Spacer(modifier = GlanceModifier.height(5.dp))

            Row(
                modifier = GlanceModifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CoverThumbnailBox(bitmap = data.coverBitmap, sizeDp = 46, cornerDp = 14)
                Spacer(modifier = GlanceModifier.width(12.dp))
                Column(modifier = GlanceModifier.defaultWeight()) {
                    Text(
                        text = data.chapterLine,
                        maxLines = 1,
                        style = TextStyle(
                            color = SubText,
                            fontSize = widgetCappedSp(12f),
                            fontWeight = FontWeight.Medium
                        )
                    )
                    Spacer(modifier = GlanceModifier.height(1.dp))
                    Text(
                        text = data.positionLineExpanded,
                        maxLines = 1,
                        style = TextStyle(
                            color = MutedText,
                            fontSize = widgetCappedSp(11.5f)
                        )
                    )
                    Spacer(modifier = GlanceModifier.height(5.dp))
                    LinearProgressIndicator(
                        progress = data.progressFraction,
                        color = ProgressColor,
                        backgroundColor = ProgressTrack,
                        modifier = GlanceModifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .cornerRadius(3.dp)
                    )
                }
            }

            Spacer(modifier = GlanceModifier.defaultWeight())

            Row(
                modifier = GlanceModifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (showChapterButtons) {
                    SecondaryCommandButton(
                        iconRes = R.drawable.ic_widget_skip_prev,
                        contentDesc = "Previous Chapter",
                        command = PlaybackService.CMD_PREV_CHAPTER,
                        modifier = GlanceModifier.defaultWeight(),
                        heightDp = 38,
                        cornerDp = 13
                    )
                    Spacer(modifier = GlanceModifier.width(6.dp))
                }
                SecondaryCommandButton(
                    iconRes = R.drawable.ic_widget_replay,
                    contentDesc = "Rewind ${data.skipBackSec}s",
                    command = PlaybackService.CMD_SKIP_BACK,
                    modifier = GlanceModifier.defaultWeight(),
                    heightDp = 38,
                    cornerDp = 13
                )
                Spacer(modifier = GlanceModifier.width(6.dp))
                PlayPauseButton(
                    isPlaying = data.isPlaying,
                    widthDp = 64,
                    heightDp = 40,
                    cornerDp = 15
                )
                Spacer(modifier = GlanceModifier.width(6.dp))
                SecondaryCommandButton(
                    iconRes = R.drawable.ic_widget_forward,
                    contentDesc = "Forward ${data.skipForwardSec}s",
                    command = PlaybackService.CMD_SKIP_FORWARD,
                    modifier = GlanceModifier.defaultWeight(),
                    heightDp = 38,
                    cornerDp = 13
                )
                if (showChapterButtons) {
                    Spacer(modifier = GlanceModifier.width(6.dp))
                    SecondaryCommandButton(
                        iconRes = R.drawable.ic_widget_skip_next,
                        contentDesc = "Next Chapter",
                        command = PlaybackService.CMD_NEXT_CHAPTER,
                        modifier = GlanceModifier.defaultWeight(),
                        heightDp = 38,
                        cornerDp = 13
                    )
                }
            }
        }
    }

    @Composable
    private fun AutoSizeTitleText(
        title: String,
        heightDp: Int,
        layoutRes: Int = R.layout.widget_autosize_title
    ) {
        val context = LocalContext.current
        val rv = RemoteViews(context.packageName, layoutRes).apply {
            setTextViewText(R.id.widget_title_text, title)
        }
        Box(
            modifier = GlanceModifier
                .fillMaxWidth()
                .height(heightDp.dp)
                .clickable(actionStartActivity<MainActivity>())
        ) {
            AndroidRemoteViews(
                remoteViews = rv,
                modifier = GlanceModifier.fillMaxSize()
            )
        }
    }

    @Composable
    private fun CoverThumbnailBox(bitmap: Bitmap?, sizeDp: Int, cornerDp: Int = 14) {
        if (bitmap != null) {
            Image(
                provider = ImageProvider(bitmap),
                contentDescription = "Book cover",
                contentScale = ContentScale.Crop,
                modifier = GlanceModifier
                    .size(sizeDp.dp)
                    .cornerRadius(cornerDp.dp)
                    .clickable(actionStartActivity<MainActivity>())
            )
        } else {
            Box(
                modifier = GlanceModifier
                    .size(sizeDp.dp)
                    .cornerRadius(cornerDp.dp)
                    .background(CoverFallbackBg)
                    .clickable(actionStartActivity<MainActivity>()),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    provider = ImageProvider(R.drawable.ic_widget_headphones),
                    contentDescription = "Book cover",
                    colorFilter = ColorFilter.tint(CoverFallbackFg),
                    modifier = GlanceModifier.size((sizeDp * 0.5f).dp)
                )
            }
        }
    }

    @Composable
    private fun PlayPauseButton(
        isPlaying: Boolean,
        widthDp: Int,
        heightDp: Int = 42,
        fillHeight: Boolean = false,
        verticalInsetDp: Int = 0,
        cornerDp: Int = 16,
        iconSizeDp: Int = 24
    ) {
        if (fillHeight && verticalInsetDp > 0) {
            Box(
                modifier = GlanceModifier
                    .width(widthDp.dp)
                    .fillMaxHeight()
                    .padding(vertical = verticalInsetDp.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = GlanceModifier
                        .fillMaxSize()
                        .cornerRadius(cornerDp.dp)
                        .background(PlayBtnBg)
                        .clickable(
                            actionRunCallback<WidgetPlaybackCommandAction>(
                                actionParametersOf(
                                    WidgetPlaybackCommandAction.KEY_COMMAND to PlaybackService.CMD_WIDGET_TOGGLE_PLAY
                                )
                            )
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        provider = ImageProvider(
                            if (isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play
                        ),
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        colorFilter = ColorFilter.tint(PlayBtnFg),
                        modifier = GlanceModifier.size(iconSizeDp.dp)
                    )
                }
            }
            return
        }

        val sizeModifier = if (fillHeight) {
            GlanceModifier.width(widthDp.dp).fillMaxHeight()
        } else {
            GlanceModifier.width(widthDp.dp).height(heightDp.dp)
        }
        Box(
            modifier = sizeModifier
                .cornerRadius(cornerDp.dp)
                .background(PlayBtnBg)
                .clickable(
                    actionRunCallback<WidgetPlaybackCommandAction>(
                        actionParametersOf(
                            WidgetPlaybackCommandAction.KEY_COMMAND to PlaybackService.CMD_WIDGET_TOGGLE_PLAY
                        )
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            Image(
                provider = ImageProvider(
                    if (isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play
                ),
                contentDescription = if (isPlaying) "Pause" else "Play",
                colorFilter = ColorFilter.tint(PlayBtnFg),
                modifier = GlanceModifier.size(iconSizeDp.dp)
            )
        }
    }

    @Composable
    private fun SecondaryCommandButton(
        iconRes: Int,
        contentDesc: String,
        command: String,
        widthDp: Int = 42,
        heightDp: Int = 42,
        cornerDp: Int = 14,
        iconSizeDp: Int = 20,
        modifier: GlanceModifier? = null
    ) {
        val sizedMod = (modifier ?: GlanceModifier.width(widthDp.dp))
            .height(heightDp.dp)
            .cornerRadius(cornerDp.dp)
            .background(SecBtnBg)
            .clickable(
                actionRunCallback<WidgetPlaybackCommandAction>(
                    actionParametersOf(WidgetPlaybackCommandAction.KEY_COMMAND to command)
                )
            )

        Box(
            modifier = sizedMod,
            contentAlignment = Alignment.Center
        ) {
            Image(
                provider = ImageProvider(iconRes),
                contentDescription = contentDesc,
                colorFilter = ColorFilter.tint(SecBtnFg),
                modifier = GlanceModifier.size(iconSizeDp.dp)
            )
        }
    }
}

class WidgetPlaybackCommandAction : ActionCallback {
    companion object {
        private const val TAG = "AudiobookWidget"
        val KEY_COMMAND = ActionParameters.Key<String>("playback_command")
    }

    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        val cmd = parameters[KEY_COMMAND] ?: return
        val appCtx = context.applicationContext

        // Ensure PlaybackService is in a started state so unbinding the temporary controller
        // never tears down the service while ExoPlayer transitions from BUFFERING to READY.
        runCatching {
            appCtx.startService(Intent(appCtx, PlaybackService::class.java))
        }

        // Media3 MediaController methods MUST execute on the Main Looper thread!
        withContext(Dispatchers.Main) {
            val token = SessionToken(appCtx, ComponentName(appCtx, PlaybackService::class.java))
            val controller = try {
                MediaController.Builder(appCtx, token).buildAsync().await()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to connect MediaController from widget", e)
                return@withContext
            }

            try {
                controller.sendCustomCommand(SessionCommand(cmd, Bundle.EMPTY), Bundle.EMPTY).await()
            } catch (e: Exception) {
                Log.e(TAG, "Widget command $cmd failed", e)
            } finally {
                runCatching { controller.release() }
            }
        }

        delay(100L)
        AudiobookPlayerWidget().updateAll(appCtx)
    }
}

/**
 * 2×1 Compact picker preset receiver (still freely resizable to 4×1 / 4×2+).
 */
class CompactAudiobookWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = AudiobookPlayerWidget()
}

/**
 * 4×1 Wide picker preset receiver (still freely resizable to 2×1 / 4×2+).
 */
class WideAudiobookWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = AudiobookPlayerWidget()
}
