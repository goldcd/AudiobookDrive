package com.goldcd.audiobookdrive.widget

import org.junit.Assert.assertEquals
import org.junit.Test

class AudiobookPlayerWidgetResponsiveTest {

    @Test
    fun `sanitizeSingleLine collapses embedded newlines and tabs so TextView autoSize never wraps falsely`() {
        assertEquals(
            "Broken - The Four, Book 3",
            AudiobookPlayerWidget.sanitizeSingleLine("  Broken -\n  The Four,\r\n\tBook 3  ")
        )
        assertEquals(
            "Untitled Audiobook",
            AudiobookPlayerWidget.sanitizeSingleLine(" \n\t ", fallback = "Untitled Audiobook")
        )
    }

    @Test
    fun `computeCappedWidgetSp preserves normal font scales and counter-scales extreme zoom so 1-row widgets never clip`() {
        // 1.0x normal font scale -> unchanged
        assertEquals(12.5f, AudiobookPlayerWidget.computeCappedWidgetSp(12.5f, 1.0f, 1.08f), 0.001f)

        // 1.08x mild scale -> unchanged
        assertEquals(12.5f, AudiobookPlayerWidget.computeCappedWidgetSp(12.5f, 1.08f, 1.08f), 0.001f)

        // 1.5x large font scale -> effective rendered dp = sp * 1.5 == 12.5 * 1.08 = 13.5dp
        val spAt150 = AudiobookPlayerWidget.computeCappedWidgetSp(12.5f, 1.5f, 1.08f)
        assertEquals(12.5f * 1.08f, spAt150 * 1.5f, 0.01f)

        // 2.0x Android 14+ maximum accessibility font scale -> effective rendered dp still capped at 13.5dp
        val spAt200 = AudiobookPlayerWidget.computeCappedWidgetSp(12.5f, 2.0f, 1.08f)
        assertEquals(12.5f * 1.08f, spAt200 * 2.0f, 0.01f)
    }
}
