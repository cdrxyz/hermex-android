package com.uzairansar.hermex.data.preferences

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily

/**
 * Complete iOS v1.6–v2.6 Appearance, Typography, Thinking Slider Look, Prompt Cache,
 * and App Lock preference models.
 */
enum class HermexColorTheme(
    val storageValue: String,
    val displayName: String,
    val lightBackground: Long,
    val lightSurface: Long,
    val lightSurfaceVariant: Long,
    val darkBackground: Long,
    val darkSurface: Long,
    val darkSurfaceVariant: Long,
) {
    DEFAULT(
        "default", "Default",
        0xFFF4F7FA, 0xFFF8FAFC, 0xFFF2F2F7,
        0xFF000000, 0xFF111214, 0xFF1C1C1E,
    ),
    PAPER(
        "paper", "Paper",
        0xFFFAF7F2, 0xFFFFFDF9, 0xFFF2ECE1,
        0xFF161412, 0xFF1F1C18, 0xFF2B2620,
    ),
    MIDNIGHT(
        "midnight", "Midnight",
        0xFFEEF2F9, 0xFFF6F8FD, 0xFFE3EAF6,
        0xFF070B14, 0xFF0F172A, 0xFF1E293B,
    ),
    GROVE(
        "grove", "Grove",
        0xFFF2F7F3, 0xFFF8FCF9, 0xFFE6EFE8,
        0xFF08140E, 0xFF0F2118, 0xFF1A3327,
    ),
    OCEAN(
        "ocean", "Ocean",
        0xFFF0F8FA, 0xFFF7FCFD, 0xFFE0F1F5,
        0xFF06131A, 0xFF0C222E, 0xFF153445,
    ),
    EMBER(
        "ember", "Ember",
        0xFFFBF4F0, 0xFFFFFAF7, 0xFFF4E6DE,
        0xFF180C08, 0xFF26140E, 0xFF381E15,
    ),
    IRIS(
        "iris", "Iris",
        0xFFF5F3FC, 0xFFFAF9FF, 0xFFEAE5FA,
        0xFF0E0A1A, 0xFF18112B, 0xFF271D42,
    );

    companion object {
        fun fromStorageValue(value: String?): HermexColorTheme =
            entries.firstOrNull { it.storageValue.equals(value, ignoreCase = true) } ?: DEFAULT
    }
}

enum class HermexAccentSwatch(
    val storageValue: String,
    val displayName: String,
    val lightColor: Long,
    val darkColor: Long,
) {
    BLUE("blue", "Blue", 0xFF007AFF, 0xFF0A84FF),
    VIOLET("violet", "Violet", 0xFF7C3AED, 0xFFA78BFA),
    EMERALD("emerald", "Emerald", 0xFF059669, 0xFF34D399),
    AMBER("amber", "Amber", 0xFFD97706, 0xFFFBBF24),
    ROSE("rose", "Rose", 0xFFE11D48, 0xFFFB7185),
    CYAN("cyan", "Cyan", 0xFF0891B2, 0xFF22D3EE),
    INDIGO("indigo", "Indigo", 0xFF4F46E5, 0xFF818CF8),
    SLATE("slate", "Slate", 0xFF475569, 0xFF94A3B8);

    fun color(isDark: Boolean): Color = Color(if (isDark) darkColor else lightColor)

    companion object {
        fun fromStorageValue(value: String?): HermexAccentSwatch =
            entries.firstOrNull { it.storageValue.equals(value, ignoreCase = true) } ?: BLUE
    }
}

enum class HermexFontChoice(
    val storageValue: String,
    val displayName: String,
) {
    SYSTEM("system", "System"),
    SANS("sans", "Clean Sans"),
    SERIF("serif", "Editorial Serif"),
    MONO("mono", "Monospace");

    fun composeFontFamily(): FontFamily = when (this) {
        SYSTEM -> FontFamily.Default
        SANS -> FontFamily.SansSerif
        SERIF -> FontFamily.Serif
        MONO -> FontFamily.Monospace
    }

    companion object {
        fun fromStorageValue(value: String?): HermexFontChoice =
            entries.firstOrNull { it.storageValue.equals(value, ignoreCase = true) } ?: SYSTEM
    }
}

enum class ThinkingSliderLook(
    val storageValue: String,
    val displayName: String,
) {
    SPARK("spark", "Spark"),
    PULSE("pulse", "Pulse"),
    ORBIT("orbit", "Orbit"),
    WAVE("wave", "Wave"),
    PRISM("prism", "Prism"),
    EMBER("ember", "Ember"),
    FROST("frost", "Frost"),
    MOSS("moss", "Moss"),
    DUSK("dusk", "Dusk"),
    AURORA("aurora", "Aurora"),
    MONO("mono", "Mono"),
    NEON("neon", "Neon"),
    QUARTZ("quartz", "Quartz"),
    SOL("sol", "Sol"),
    TIDE("tide", "Tide");

    companion object {
        fun fromStorageValue(value: String?): ThinkingSliderLook =
            entries.firstOrNull { it.storageValue.equals(value, ignoreCase = true) } ?: SPARK
    }
}

data class AppearancePreferences(
    val lightTheme: HermexColorTheme = HermexColorTheme.DEFAULT,
    val darkTheme: HermexColorTheme = HermexColorTheme.DEFAULT,
    val accent: HermexAccentSwatch = HermexAccentSwatch.BLUE,
    val fontChoice: HermexFontChoice = HermexFontChoice.SYSTEM,
    val textScale: Float = 1.0f,
    val codeFontSizeSp: Int = 13,
    val thinkingSliderLook: ThinkingSliderLook = ThinkingSliderLook.SPARK,
    val showPromptCacheTimer: Boolean = false,
    val appLockEnabled: Boolean = false,
    val appLockTimeoutSeconds: Int = 60,
) {
    fun clampedTextScale(): Float = textScale.coerceIn(0.85f, 1.35f)
    fun clampedCodeFontSizeSp(): Int = codeFontSizeSp.coerceIn(10, 20)
}
