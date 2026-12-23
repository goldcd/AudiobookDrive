package com.goldcd.audiobookdrive.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isSpecified

private val BaseTypography = Typography()

private fun TextUnit.scaled(factor: Float): TextUnit =
    if (isSpecified) this * factor else this

private fun TextStyle.scaled(factor: Float): TextStyle =
    copy(
        fontSize = fontSize.scaled(factor),
        lineHeight = lineHeight.scaled(factor)
    )

fun buildAppTypography(scale: Float = 1f): Typography {
    if (scale == 1f) return BaseTypography
    return Typography(
        displayLarge = BaseTypography.displayLarge.scaled(scale),
        displayMedium = BaseTypography.displayMedium.scaled(scale),
        displaySmall = BaseTypography.displaySmall.scaled(scale),
        headlineLarge = BaseTypography.headlineLarge.scaled(scale),
        headlineMedium = BaseTypography.headlineMedium.scaled(scale),
        headlineSmall = BaseTypography.headlineSmall.scaled(scale),
        titleLarge = BaseTypography.titleLarge.scaled(scale),
        titleMedium = BaseTypography.titleMedium.scaled(scale),
        titleSmall = BaseTypography.titleSmall.scaled(scale),
        bodyLarge = BaseTypography.bodyLarge.scaled(scale),
        bodyMedium = BaseTypography.bodyMedium.scaled(scale),
        bodySmall = BaseTypography.bodySmall.scaled(scale),
        labelLarge = BaseTypography.labelLarge.scaled(scale),
        labelMedium = BaseTypography.labelMedium.scaled(scale),
        labelSmall = BaseTypography.labelSmall.scaled(scale)
    )
}
