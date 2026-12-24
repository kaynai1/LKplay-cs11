package com.shilapi.xcertplay.settings

import android.content.Context
import android.graphics.Color

/**
 * The visual tokens every DiPlay surface is drawn with.
 *
 * Palette: "极光玻璃" (Aurora Glass). A violet-to-navy page with translucent glass cards and a violet /
 * periwinkle signal colour; the daylight variant is the same structure on a pale lavender page. Day and
 * night are two value sets of the same structure, so switching the cabin theme never moves a control.
 *
 * ## Boundaries without shadows
 *
 * A drop shadow on a `View` requires `setLayerType(LAYER_TYPE_SOFTWARE)`, which on the CS11's i.MX6Q
 * software-rasterises the whole subtree every frame; the picture pipeline is already the bottleneck, so no
 * surface in this app draws one. A surface reads as a surface through a background-luminance step and a
 * 1 dp outline instead, and three outline tiers carry the boundary:
 *
 * | token | job |
 * |---|---|
 * | [divider] | separates rows inside one card. Deliberately quiet. |
 * | [cardBorder] | outlines a card against the page. |
 * | [controlBorder] | outlines anything the driver can operate. |
 *
 * The card fill ([surface]) and the raised fill ([surfaceElevated]) are translucent, so the page's aurora
 * gradient shows through them as glass. That only works if the page itself paints the gradient — see
 * `DiPlayActivity.pageBackground()`.
 */
enum class SettingsTheme(
    val isOverlay: Boolean,
    val textPrimary: Int,
    val textSecondary: Int,
    val textDisabled: Int,
    /** Fill of the primary action, the switch track when on, and the gauge's live segments. */
    val accent: Int,
    /** Far end of the primary action's gradient; [accent] is the near end. */
    val accentEnd: Int,
    /** The switch track when on: [accent] held against the surface. */
    val accentTrack: Int,
    val trackOff: Int,
    /** The label that sits on [accent], and the switch thumb when on. */
    val buttonText: Int,
    /** Page background behind every card. */
    val background: Int,
    /** Card and list surface (translucent on the page's gradient). */
    val surface: Int,
    /** Raised surface: switches, chips, pressed rows. */
    val surfaceElevated: Int,
    /** A soft wash of [accent] for a selected tab, a pill, a highlighted row. */
    val accentSoft: Int,
    /** Row separator inside a card. Kept quiet on purpose. */
    val divider: Int,
    /** The outline of a card against the page. */
    val cardBorder: Int,
    /** The outline of anything operable: buttons, switches, inputs. */
    val controlBorder: Int,
    val warning: Int,
    val danger: Int,
    val success: Int,
) {
    /** The page and the home screen at night: the midnight aurora. */
    NIGHT(
        isOverlay = false,
        textPrimary = Color.rgb(0xF6, 0xF2, 0xFF),
        textSecondary = Color.rgb(0xB8, 0xAE, 0xD8),
        textDisabled = Color.rgb(0x7E, 0x75, 0xA2),
        accent = Color.rgb(0xB9, 0xA0, 0xFF),
        accentEnd = Color.rgb(0x7F, 0x8C, 0xFF),
        accentTrack = Color.rgb(0x8E, 0x7C, 0xF0),
        trackOff = Color.rgb(0x6A, 0x61, 0x90),
        buttonText = Color.rgb(0x16, 0x0C, 0x33),
        background = Color.rgb(0x12, 0x0C, 0x24),
        surface = Color.argb(0x14, 0xFF, 0xFF, 0xFF),
        surfaceElevated = Color.argb(0x2E, 0xC9, 0xBC, 0xEA),
        accentSoft = Color.argb(0x33, 0xB9, 0xA0, 0xFF),
        divider = Color.argb(0x17, 0xFF, 0xFF, 0xFF),
        cardBorder = Color.argb(0x33, 0xFF, 0xFF, 0xFF),
        controlBorder = Color.rgb(0x8B, 0x7F, 0xC4),
        warning = Color.rgb(0xFF, 0xC4, 0x6B),
        danger = Color.rgb(0xFF, 0x7A, 0x7A),
        success = Color.rgb(0x5E, 0xE6, 0xB8),
    ),

    /** The same page in daylight: pale lavender, white glass cards, violet signal. */
    DAY(
        isOverlay = false,
        textPrimary = Color.rgb(0x20, 0x1A, 0x33),
        textSecondary = Color.rgb(0x6E, 0x64, 0x86),
        textDisabled = Color.rgb(0xA7, 0x9E, 0xBB),
        accent = Color.rgb(0x6C, 0x4D, 0xE6),
        accentEnd = Color.rgb(0x7F, 0x6C, 0xFF),
        accentTrack = Color.rgb(0x6C, 0x4D, 0xE6),
        trackOff = Color.rgb(0x9D, 0x93, 0xB8),
        buttonText = Color.rgb(0xFF, 0xFF, 0xFF),
        background = Color.rgb(0xF4, 0xF1, 0xFB),
        surface = Color.argb(0xD9, 0xFF, 0xFF, 0xFF),
        surfaceElevated = Color.rgb(0xF1, 0xEC, 0xFA),
        accentSoft = Color.rgb(0xEA, 0xE3, 0xFF),
        divider = Color.rgb(0xE6, 0xE0, 0xF2),
        cardBorder = Color.rgb(0xD6, 0xCE, 0xEA),
        controlBorder = Color.rgb(0x7B, 0x70, 0xA3),
        warning = Color.rgb(0x8A, 0x5A, 0x00),
        danger = Color.rgb(0xB3, 0x26, 0x1E),
        success = Color.rgb(0x2C, 0x7A, 0x4E),
    ),

    /**
     * The three-finger overlay, which is drawn **on top of live CarPlay video** rather than on a page.
     *
     * It does not follow day/night: its background is a dark scrim over moving picture, so a light variant
     * would flash the cabin at night and wash out the video underneath. Same violet signal family as the page.
     */
    OVERLAY(
        isOverlay = true,
        textPrimary = Color.rgb(0xF6, 0xF2, 0xFF),
        textSecondary = Color.rgb(0xB8, 0xAE, 0xD8),
        textDisabled = Color.rgb(0x7E, 0x75, 0xA2),
        accent = Color.rgb(0xB9, 0xA0, 0xFF),
        accentEnd = Color.rgb(0x7F, 0x8C, 0xFF),
        accentTrack = Color.rgb(0x8E, 0x7C, 0xF0),
        trackOff = Color.rgb(0x5E, 0x56, 0x80),
        buttonText = Color.rgb(0x16, 0x0C, 0x33),
        background = Color.rgb(0x0B, 0x0D, 0x10),
        surface = Color.argb(0xF2, 0x16, 0x10, 0x28),
        surfaceElevated = Color.argb(0xE6, 0x2A, 0x22, 0x45),
        accentSoft = Color.argb(0x40, 0xB9, 0xA0, 0xFF),
        divider = Color.rgb(0x2E, 0x26, 0x48),
        cardBorder = Color.rgb(0x4A, 0x3E, 0x78),
        controlBorder = Color.rgb(0x8B, 0x7F, 0xC4),
        warning = Color.rgb(0xFF, 0xC4, 0x6B),
        danger = Color.rgb(0xFF, 0x7A, 0x7A),
        success = Color.rgb(0x5E, 0xE6, 0xB8),
    );

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    /** The 16 dp corner used by controls: buttons, chips, tab cells. */
    fun corner(context: Context): Float = dp(context, 16).toFloat()

    /** The 26 dp corner used by cards, the largest surface on a page. */
    fun cardCorner(context: Context): Float = dp(context, 26).toFloat()

    companion object {
        /** The page theme for a cabin that is currently in night mode. */
        fun page(night: Boolean): SettingsTheme = if (night) NIGHT else DAY
    }
}
