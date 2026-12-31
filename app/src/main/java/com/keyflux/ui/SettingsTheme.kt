package com.keyflux.ui

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.util.TypedValue

// Pure Android framework Material-style design tokens for SettingsActivity.
// Uses Android 12+ Monet dynamic system colors when available, with balanced
// dark/light fallbacks on Android 8-11 — zero external dependencies.
internal object SettingsTheme {

    data class Palette(
        val isDark: Boolean,
        val background: Int,
        val surface: Int,
        val surfaceElevated: Int,
        val outline: Int,
        val accent: Int,
        val accentContainer: Int,
        val onAccentContainer: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val okBg: Int,
        val okFg: Int,
        val warnBg: Int,
        val warnFg: Int,
        val errBg: Int,
        val errFg: Int
    )

    fun palette(context: Context): Palette {
        val isDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

        val accent: Int
        val accentContainer: Int
        val onAccentContainer: Int
        val bg: Int
        val surface: Int
        val surfaceElevated: Int

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (isDark) {
                accent = colorRes(context, android.R.color.system_accent1_200, 0xFF8AB4F8.toInt())
                accentContainer = colorRes(context, android.R.color.system_accent1_800, 0xFF1A3A5C.toInt())
                onAccentContainer = colorRes(context, android.R.color.system_accent1_100, 0xFFD2E3FC.toInt())
                bg = colorRes(context, android.R.color.system_neutral1_900, 0xFF111318.toInt())
                surface = colorRes(context, android.R.color.system_neutral1_800, 0xFF1C2026.toInt())
                surfaceElevated = colorRes(context, android.R.color.system_neutral1_700, 0xFF262B33.toInt())
            } else {
                accent = colorRes(context, android.R.color.system_accent1_600, 0xFF1A73E8.toInt())
                accentContainer = colorRes(context, android.R.color.system_accent1_100, 0xFFD2E3FC.toInt())
                onAccentContainer = colorRes(context, android.R.color.system_accent1_900, 0xFF041E49.toInt())
                bg = colorRes(context, android.R.color.system_neutral1_50, 0xFFF3F5F8.toInt())
                surface = 0xFFFFFFFF.toInt()
                surfaceElevated = colorRes(context, android.R.color.system_neutral1_100, 0xFFE8ECF2.toInt())
            }
        } else {
            if (isDark) {
                accent = 0xFF8AB4F8.toInt()
                accentContainer = 0xFF1A3A5C.toInt()
                onAccentContainer = 0xFFD2E3FC.toInt()
                bg = 0xFF111318.toInt()
                surface = 0xFF1C2026.toInt()
                surfaceElevated = 0xFF262B33.toInt()
            } else {
                accent = 0xFF1A73E8.toInt()
                accentContainer = 0xFFD2E3FC.toInt()
                onAccentContainer = 0xFF041E49.toInt()
                bg = 0xFFF3F5F8.toInt()
                surface = 0xFFFFFFFF.toInt()
                surfaceElevated = 0xFFE8ECF2.toInt()
            }
        }

        return if (isDark) {
            Palette(
                isDark = true,
                background = bg,
                surface = surface,
                surfaceElevated = surfaceElevated,
                outline = 0x22FFFFFF,
                accent = accent,
                accentContainer = accentContainer,
                onAccentContainer = onAccentContainer,
                textPrimary = 0xFFE6E9EF.toInt(),
                textSecondary = 0xFF9AA3B2.toInt(),
                okBg = 0xFF163526.toInt(),
                okFg = 0xFF7BE3A8.toInt(),
                warnBg = 0xFF3A2D12.toInt(),
                warnFg = 0xFFFFD166.toInt(),
                errBg = 0xFF3D1A1E.toInt(),
                errFg = 0xFFFF8A95.toInt()
            )
        } else {
            Palette(
                isDark = false,
                background = bg,
                surface = surface,
                surfaceElevated = surfaceElevated,
                outline = 0x18000000,
                accent = accent,
                accentContainer = accentContainer,
                onAccentContainer = onAccentContainer,
                textPrimary = 0xFF181C24.toInt(),
                textSecondary = 0xFF5A6475.toInt(),
                okBg = 0xFFE1F6EA.toInt(),
                okFg = 0xFF137333.toInt(),
                warnBg = 0xFFFEF3C7.toInt(),
                warnFg = 0xFF92400E.toInt(),
                errBg = 0xFFFEE2E2.toInt(),
                errFg = 0xFFB91C1C.toInt()
            )
        }
    }

    private fun colorRes(context: Context, resId: Int, fallback: Int): Int = try {
        context.getColor(resId)
    } catch (_: Throwable) {
        fallback
    }

    fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()

    fun rounded(fill: Int, radiusPx: Float, strokeColor: Int = Color.TRANSPARENT, strokePx: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fill)
            if (strokePx > 0) setStroke(strokePx, strokeColor)
        }

    fun ripple(context: Context, p: Palette, fill: Int, radiusDp: Int): Drawable {
        val r = dp(context, radiusDp).toFloat()
        val content = rounded(fill, r)
        val mask = rounded(Color.WHITE, r)
        val rippleColor = if (p.isDark) 0x26FFFFFF else 0x18000000
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }
}
