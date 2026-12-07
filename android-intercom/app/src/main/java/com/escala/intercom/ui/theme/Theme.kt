package com.escala.intercom.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val IntercomGrey = Color(0xFF5F6368)
val IntercomGreen = Color(0xFF00A152)
val IntercomRed = Color(0xFFE53935)
val IntercomOrange = Color(0xFFFF6D00)

private val Scheme = darkColorScheme(
    primary = IntercomOrange,
    onPrimary = Color.White,
    secondary = IntercomGreen,
    onSecondary = Color.White,
    error = IntercomRed,
    background = Color(0xFF101418),
    onBackground = Color(0xFFE8EAED),
    surface = Color(0xFF1A1F24),
    onSurface = Color(0xFFE8EAED),
    surfaceVariant = Color(0xFF252B31),
    onSurfaceVariant = Color(0xFFBDC1C6)
)

/** Tema escuro de alto contraste: legível sob sol e sem ofuscar à noite. */
@Composable
fun IntercomTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Scheme, content = content)
}
