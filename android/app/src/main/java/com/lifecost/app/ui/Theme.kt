package com.lifecost.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.graphics.toColorInt

// ==================== 品牌常量 ====================
// 樱落设计体系：色彩 token 角色固定、明暗同构，取值参考设计规范
// 日间：accent 樱色 #b84d66；夜间：浅樱 #ef9aab

// 品牌渐变（樱→紫罗兰），对应网页端 .brand-panel，仅用于品牌装饰
val BrandSakura = Color(0xFFB84D66)
val BrandViolet = Color(0xFF7C3AED)
val BrandBrush = Brush.linearGradient(listOf(BrandSakura, BrandViolet))

fun categoryColor(value: String?): Color =
    runCatching { Color((value ?: "#64748B").toColorInt()) }.getOrDefault(Color(0xFF64748B))

// 扩展语义色：临期警示（琥珀），明暗同构
private val WarnLight = Color(0xFFB45309)
private val WarnDark = Color(0xFFFBBF24)

/** 明暗主题随动的语义色 */
@Composable
fun warningColor(): Color = if (isSystemInDarkTheme()) WarnDark else WarnLight

private val LightColors = lightColorScheme(
    primary = BrandSakura,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFBE3EA),
    onPrimaryContainer = Color(0xFF4E0D21),
    secondary = Color(0xFF7C3AED),          // 紫罗兰辅色（渐变另一端）
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE9DCF9),
    onSecondaryContainer = Color(0xFF2B1166),
    tertiary = Color(0xFF16A34A),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFBFF0D0),
    onTertiaryContainer = Color(0xFF0A3314),
    background = Color(0xFFFFFFFF),         // --page
    onBackground = Color(0xFF1A1A1E),
    surface = Color(0xFFF7F7F8),            // --surface
    onSurface = Color(0xFF1A1A1E),
    surfaceVariant = Color(0xFFEFF0F3),    // --surface-soft
    onSurfaceVariant = Color(0xFF4A4A52),
    surfaceContainer = Color(0xFFFFFFFF),  // --surface-high（面板）
    outline = Color(0xFFD8D8DE),
    outlineVariant = Color(0xFFE2E2E8),    // --border 极弱
    error = Color(0xFFDC2626),
    onError = Color.White,
    errorContainer = Color(0xFFF8E1E1),
    onErrorContainer = Color(0xFF5C0D0D),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFEF9AAB),           // 浅樱（防眩光）
    onPrimary = Color(0xFF4E0D21),
    primaryContainer = Color(0xFF7A2B44),
    onPrimaryContainer = Color(0xFFFBE3EA),
    secondary = Color(0xFFB387E8),
    onSecondary = Color(0xFF2B1166),
    secondaryContainer = Color(0xFF472A8F),
    onSecondaryContainer = Color(0xFFE9DCF9),
    tertiary = Color(0xFF5DDA8A),
    onTertiary = Color(0xFF0A3314),
    tertiaryContainer = Color(0xFF0A4A23),
    onTertiaryContainer = Color(0xFFBFF0D0),
    background = Color(0xFF1B1B1F),        // --page
    onBackground = Color(0xFFE8E8EE),
    surface = Color(0xFF171719),           // --surface
    onSurface = Color(0xFFE8E8EE),
    surfaceVariant = Color(0xFF1F1F23),   // --surface-soft
    onSurfaceVariant = Color(0xFFB0B0B8),
    surfaceContainer = Color(0xFF242428),  // --surface-high（面板）
    outline = Color(0xFF54545E),
    outlineVariant = Color(0xFF2E2E36),
    error = Color(0xFFF87171),
    onError = Color(0xFF5C0D0D),
    errorContainer = Color(0xFF5C0D0D),
    onErrorContainer = Color(0xFFF87171),
)

@Composable
fun LifeCostTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    // 圆角对齐设计规范：面板 12dp、控件 8dp
    val appShapes = Shapes(
        extraSmall = RoundedCornerShape(4.dp),
        small = RoundedCornerShape(8.dp),
        medium = RoundedCornerShape(12.dp),
        large = RoundedCornerShape(16.dp),
        extraLarge = RoundedCornerShape(24.dp),
    )
    MaterialTheme(
        colorScheme = if (dark) DarkColors else LightColors,
        typography = MaterialTheme.typography,
        shapes = appShapes,
        content = content,
    )
}
