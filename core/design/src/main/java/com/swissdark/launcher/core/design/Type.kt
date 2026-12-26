package com.swissdark.launcher.core.design

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.isUnspecified
import androidx.compose.ui.unit.sp

/** Anek Latin by Ek Type (OFL). One variable file: narrow and heavy for posters, normal for reading. */
@OptIn(ExperimentalTextApi::class)
private fun anek(weight: Int, width: Float) = Font(
    R.font.anek_latin,
    FontWeight(weight),
    variationSettings = FontVariation.Settings(FontVariation.weight(weight), FontVariation.width(width)),
)

private val Narrow = FontFamily(anek(800, 78f))
private val Normal = FontFamily(anek(450, 100f), anek(650, 100f))

private fun style(family: FontFamily, size: Int, weight: Int, line: Float, tracking: TextUnit = 0.sp, features: String? = null) = TextStyle(
    fontFamily = family,
    fontSize = size.sp,
    fontWeight = FontWeight(weight),
    lineHeight = (size * line).sp,
    letterSpacing = tracking,
    fontFeatureSettings = features,
    color = Swiss.Ink,
    platformStyle = PlatformTextStyle(includeFontPadding = false),
    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
)

object SwissType {
    /** One per screen: what you are looking at. [PosterTitle] picks the size. */
    val Poster = style(Narrow, 176, 800, 0.86f, (-0.015).em)
    val Saver = style(Narrow, 520, 800, 0.8f, (-0.02).em, "tnum")
    val Clock = style(Narrow, 112, 800, 0.9f, (-0.01).em, "tnum")
    val Heading = style(Narrow, 60, 800, 1f)
    val Row = style(Normal, 34, 650, 1.15f)
    val Name = style(Normal, 30, 650, 1.15f)
    val Text = style(Normal, 30, 450, 1.35f)
    val Small = style(Normal, 26, 450, 1.25f)
}

/** Settings, Text size: reading text grows by this. Type of 100 sp and up stays as drawn. */
val LocalTypeScale = staticCompositionLocalOf { 1f }

fun TextStyle.atTypeScale(scale: Float): TextStyle = when {
    scale == 1f || fontSize.value >= 100f || fontSize.isUnspecified -> this
    else -> copy(
        fontSize = (fontSize.value * scale).sp,
        lineHeight = if (lineHeight.isUnspecified) lineHeight else (lineHeight.value * scale).sp,
    )
}
