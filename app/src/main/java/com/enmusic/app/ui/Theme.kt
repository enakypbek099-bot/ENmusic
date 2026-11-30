package com.enmusic.app.ui

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.em

object C {
    val Bg = Color.Black
    val Mut = Color(0xFFA29FAE)
    val Red = Color(0xFFFA233B)
    val Matte = Color(0xEB2C2C30)
    val Mini = Color(0xF2222028)
    val MiniLine = Color(0x17FFFFFF)
    val TabLine = Color(0x1AFFFFFF)
    val Btn = Color(0x38FFFFFF)
    val Pill = Color(0x33FFFFFF)
    val Sheet = Color(0xF21E1E24)
    val Line = Color(0x1AFFFFFF)
    val SheetLine = Color(0x1FFFFFFF)
    val TabText = Color(0xFFE6E4EC)
    val Toast = Color(0xEB141418)
    val Scrim = Color(0x99050308)
    val Card = Color(0xD91E1E22)
    val CardLine = Color(0x17FFFFFF)
    val Badge = Color(0xC734343C)
    val BadgeLine = Color(0x21FFFFFF)
    val Ex = Color(0x8CFFFFFF)
}

@Composable
fun ENTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            background = Color.Black,
            surface = Color.Black,
            onBackground = Color.White,
            onSurface = Color.White
        )
    ) {
        ProvideTextStyle(LocalTextStyle.current.merge(TextStyle(letterSpacing = (-0.01).em))) {
            content()
        }
    }
}
