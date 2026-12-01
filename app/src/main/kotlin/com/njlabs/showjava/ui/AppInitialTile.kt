package com.njlabs.showjava.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val appInitialTileSize = 40.dp

private val appTileColors = listOf(
    Color(0xFF3E5BA9),
    Color(0xFFB4492F),
    Color(0xFF287298),
    Color(0xFF58722B),
    Color(0xFF7A4DA8),
    Color(0xFF8A5C21),
    Color(0xFF2B7466),
)

@Composable
internal fun AppInitialTile(label: String, key: String) {
    val color = appTileColors[key.hashCode().mod(appTileColors.size)]
    val initial = label.firstOrNull(Char::isLetterOrDigit)?.uppercase().orEmpty()
    Box(Modifier.size(appInitialTileSize).background(color, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
        Text(initial, color = Color.White, style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp))
    }
}
