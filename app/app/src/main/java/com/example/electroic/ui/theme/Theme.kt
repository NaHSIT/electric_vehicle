/**
 * 模块作用：根据系统明暗模式组装应用主题和 Material 3 颜色方案。
 * @date 2026.08.05
 * @author lql
 */
package com.example.electroic.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColorScheme = darkColorScheme(primary = BrandBlueDark, secondary = BrandBlueDark)
private val LightColorScheme = lightColorScheme(
    primary = BrandBlue,
    secondary = BrandBlue,
    background = AppBackground,
    surface = Color.White,
    onBackground = Ink,
    onSurface = Ink
)

@Composable
fun ElectroicTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme,
        typography = Typography,
        content = content
    )
}
