package com.goldcd.audiobookdrive.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.zIndex
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.goldcd.audiobookdrive.model.ChapterInfo
import com.goldcd.audiobookdrive.ui.util.Formatters
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow

/**
 * "Elastic" Variable-Speed Timeline Scrubber.
 *
 * - Dragging horizontally directly on the bar (|Δy| <= 24dp): 1.0x direct 1:1 scrubbing.
 * - Dragging horizontally while holding your finger vertically away from the bar (|Δy| > 24dp):
 *   Applies a smooth inverse-distance ratio (1.0x -> 0.5x -> 0.25x -> 0.10x -> 0.02x), just like
 *   an elastic tether connecting your finger to the scrubber thumb. The further your finger moves
 *   away from the timeline, the gentler the pull on the scrubber for effortless second-by-second
 *   precision even on 40-hour audiobooks.
 */
@Composable
fun ElasticScrubber(
    positionMs: Long,
    durationMs: Long,
    chapters: List<ChapterInfo> = emptyList(),
    baseOffsetMs: Long = 0L,
    compact: Boolean = false,
    onScrubPreview: ((Long) -> Unit)? = null,
    onScrubCommit: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val safeDuration = durationMs.coerceAtLeast(1L)
    val density = LocalDensity.current

    var widthPx by remember { mutableFloatStateOf(1f) }
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubOriginMs by remember { mutableLongStateOf(0L) }
    var scrubCurrentMs by remember { mutableLongStateOf(0L) }
    var lockedDurationMs by remember { mutableLongStateOf(safeDuration) }
    var currentSpeedRatio by remember { mutableFloatStateOf(1.0f) }
    var fingerOffset by remember { mutableStateOf(Offset.Zero) }

    val latestPositionMs by rememberUpdatedState(positionMs)
    val latestDurationMs by rememberUpdatedState(safeDuration)
    val latestBaseOffsetMs by rememberUpdatedState(baseOffsetMs)
    val latestOnCommit by rememberUpdatedState(onScrubCommit)
    val latestOnPreview by rememberUpdatedState(onScrubPreview)

    val thumbPaddingPx = with(density) { 12.dp.toPx() }
    val directZonePx = with(density) { 24.dp.toPx() }
    val scaleStepPx = with(density) { 40.dp.toPx() }
    val trackHeightPx = with(density) { 6.dp.toPx() }
    val trackTouchBoxHeight = if (compact) 40.dp else 52.dp
    val trackCenterYPx = with(density) { (trackTouchBoxHeight / 2).toPx() }

    val activeDuration = if (isScrubbing) lockedDurationMs.coerceAtLeast(1L) else safeDuration
    val displayedMs = if (isScrubbing) scrubCurrentMs else positionMs.coerceIn(0L, safeDuration)
    val fraction = (displayedMs.toFloat() / activeDuration.toFloat()).coerceIn(0f, 1f)

    val primaryColor = MaterialTheme.colorScheme.primary
    val secondaryColor = MaterialTheme.colorScheme.secondary
    val trackBgColor = MaterialTheme.colorScheme.surfaceVariant
    val tickColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)

    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        // Live floating precision badge rendered as a zero-layout-shift overlay above the track
        AnimatedVisibility(
            visible = isScrubbing,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .offset(y = (-38).dp)
                .zIndex(2f)
        ) {
            val modeLabel = when {
                currentSpeedRatio >= 0.95f -> "Direct Scrub"
                currentSpeedRatio >= 0.45f -> "Half-Speed Elastic"
                currentSpeedRatio >= 0.20f -> "Quarter-Speed Elastic"
                currentSpeedRatio >= 0.07f -> "Fine Elastic"
                else -> "Ultra-Fine Elastic"
            }
            val ratioText = String.format(Locale.US, "%.2f×", currentSpeedRatio)
            val deltaMs = scrubCurrentMs - scrubOriginMs

            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                tonalElevation = 4.dp,
                shadowElevation = 2.dp
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "$modeLabel ($ratioText)",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    Text(
                        text = "•",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.6f)
                    )
                    Text(
                        text = "${Formatters.formatDuration(scrubCurrentMs)} (${Formatters.formatSignedDelta(deltaMs)})",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(trackTouchBoxHeight)
                .onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }
                .graphicsLayer {
                    // Allow drawing the stretched elastic tether outside the 52dp track bounds!
                    clip = false
                }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()

                        val usableWidth = (widthPx - 2f * thumbPaddingPx).coerceAtLeast(1f)
                        val dur = latestDurationMs
                        val lockedBaseOffset = latestBaseOffsetMs
                        lockedDurationMs = dur

                        // Initial touch on the track snaps directly to touched X; then subsequent movement
                        // integrates dx * elasticRatio(|Δy|) so moving off-track transitions seamlessly!
                        val tappedFraction = ((down.position.x - thumbPaddingPx) / usableWidth).coerceIn(0f, 1f)
                        val startPosMs = (tappedFraction * dur.toDouble()).toLong().coerceIn(0L, dur)

                        scrubOriginMs = latestPositionMs.coerceIn(0L, dur)
                        scrubCurrentMs = startPosMs
                        var preciseScrubMs = startPosMs.toDouble()
                        currentSpeedRatio = 1.0f
                        fingerOffset = down.position
                        isScrubbing = true
                        latestOnPreview?.invoke(lockedBaseOffset + scrubCurrentMs)

                        var activePointerId = down.id
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == activePointerId }
                                ?: event.changes.firstOrNull()
                                ?: break

                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            activePointerId = change.id
                            val pos = change.position
                            val dx = change.positionChange().x
                            change.consume()

                            fingerOffset = pos
                            val verticalDist = abs(pos.y - trackCenterYPx)
                            val excessPx = (verticalDist - directZonePx).coerceAtLeast(0f)
                            val ratio = if (excessPx <= 0f) {
                                1.0f
                            } else {
                                (1.0f / (1.0f + (excessPx / scaleStepPx).pow(1.45f))).coerceIn(0.015f, 1.0f)
                            }
                            currentSpeedRatio = ratio

                            val deltaFraction = dx / usableWidth
                            val deltaMs = deltaFraction.toDouble() * dur.toDouble() * ratio.toDouble()
                            preciseScrubMs = (preciseScrubMs + deltaMs).coerceIn(0.0, dur.toDouble())
                            scrubCurrentMs = preciseScrubMs.toLong()
                            latestOnPreview?.invoke(lockedBaseOffset + scrubCurrentMs)
                        }

                        val committed = lockedBaseOffset + scrubCurrentMs
                        isScrubbing = false
                        latestOnCommit(committed)
                    }
                }
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { clip = false }
            ) {
                val left = thumbPaddingPx
                val right = (size.width - thumbPaddingPx).coerceAtLeast(left + 1f)
                val usable = right - left
                val centerY = size.height / 2f
                val thumbX = left + usable * fraction

                // 1. Background track
                drawRoundRect(
                    color = trackBgColor,
                    topLeft = Offset(left, centerY - trackHeightPx / 2f),
                    size = Size(usable, trackHeightPx),
                    cornerRadius = CornerRadius(trackHeightPx / 2f, trackHeightPx / 2f)
                )

                // 2. Active elapsed progress fill
                val activeWidth = (thumbX - left).coerceAtLeast(0f)
                if (activeWidth > 0f) {
                    drawRoundRect(
                        color = if (isScrubbing && currentSpeedRatio < 0.95f) secondaryColor else primaryColor,
                        topLeft = Offset(left, centerY - trackHeightPx / 2f),
                        size = Size(activeWidth, trackHeightPx),
                        cornerRadius = CornerRadius(trackHeightPx / 2f, trackHeightPx / 2f)
                    )
                }

                // 3. Chapter boundary tick marks
                if (chapters.size > 1 && safeDuration > 0L) {
                    for (chap in chapters) {
                        if (chap.startMs <= 0L || chap.startMs >= safeDuration) continue
                        val chapFrac = (chap.startMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
                        val tickX = left + usable * chapFrac
                        drawLine(
                            color = tickColor,
                            start = Offset(tickX, centerY - trackHeightPx * 1.15f),
                            end = Offset(tickX, centerY + trackHeightPx * 1.15f),
                            strokeWidth = 1.5.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                    }
                }

                // 4. Stretched "Elastic Tether" visualization when finger pulls away from the scrubber!
                if (isScrubbing && abs(fingerOffset.y - centerY) > directZonePx * 0.75f) {
                    val stretchFactor = currentSpeedRatio.coerceIn(0.08f, 1.0f)
                    val tetherWidth = (1.5.dp.toPx() + 3.5.dp.toPx() * stretchFactor)
                    val path = Path().apply {
                        moveTo(thumbX, centerY)
                        val midY = (centerY + fingerOffset.y) / 2f
                        cubicTo(
                            thumbX, midY,
                            fingerOffset.x, midY,
                            fingerOffset.x, fingerOffset.y
                        )
                    }
                    drawPath(
                        path = path,
                        color = secondaryColor.copy(alpha = 0.75f),
                        style = Stroke(
                            width = tetherWidth,
                            cap = StrokeCap.Round,
                            pathEffect = PathEffect.dashPathEffect(
                                floatArrayOf(12f, 8f),
                                phase = 0f
                            )
                        )
                    )
                    // Finger anchor halo
                    drawCircle(
                        color = secondaryColor.copy(alpha = 0.28f),
                        radius = 16.dp.toPx(),
                        center = fingerOffset
                    )
                    drawCircle(
                        color = secondaryColor,
                        radius = 5.dp.toPx(),
                        center = fingerOffset
                    )
                }

                // 5. Scrubber thumb
                val thumbColor = if (isScrubbing && currentSpeedRatio < 0.95f) secondaryColor else primaryColor
                if (isScrubbing) {
                    drawCircle(
                        color = thumbColor.copy(alpha = 0.24f),
                        radius = 16.dp.toPx(),
                        center = Offset(thumbX, centerY)
                    )
                }
                drawCircle(
                    color = thumbColor,
                    radius = if (isScrubbing) 10.dp.toPx() else 8.dp.toPx(),
                    center = Offset(thumbX, centerY)
                )
                drawCircle(
                    color = Color.White,
                    radius = 3.dp.toPx(),
                    center = Offset(thumbX, centerY)
                )
            }
        }
    }
}
