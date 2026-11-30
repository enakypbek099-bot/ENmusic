package com.enmusic.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object C {
    val Bg = Color.Black
    val Mut = Color(0xFFA29FAE)
    val Red = Color(0xFFFA233B)
    val Matte = Color(0xEB2C2C30)
    val Mini = Color(0xF222202A)
    val Btn = Color(0x38FFFFFF)
    val Sheet = Color(0xF21E1E24)
    val Line = Color(0x1AFFFFFF)
}

@Composable
fun ENTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            background = Color.Black,
            surface = Color.Black,
            onBackground = Color.White,
            onSurface = Color.White
        ),
        content = content
    )
}
