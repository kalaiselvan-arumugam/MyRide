package com.kalaiselvan.ride.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kalaiselvan.ride.preferences.SpeedUnit
import com.kalaiselvan.ride.theme.TextMuted
import com.kalaiselvan.ride.utils.SpeedColorScale

/**
 * Shared Ride History legend for SPEED and LEAN modes.
 *
 * @param chipSpacing defaults to `8.dp` for inline cards; callers in tight overlays (e.g.
 * `FullscreenMapDialog`) pass `6.dp` to fit beside the mode toggle.
 */
@Composable
fun RideMapLegend(
    colorMode: RideMapColorMode,
    speedUnit: SpeedUnit,
    modifier: Modifier = Modifier,
    chipSpacing: Dp = 8.dp
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(chipSpacing),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (colorMode == RideMapColorMode.SPEED) {
            Text(
                text = "SPEED (${SpeedColorScale.unitSuffix(speedUnit)})",
                color = TextMuted,
                fontSize = 9.sp,
                fontWeight = FontWeight.Normal,
                fontFamily = FontFamily.Monospace
            )
            SpeedColorScale.bands(speedUnit).forEach { band ->
                SpeedLegendChip(
                    color = Color(band.argb),
                    label = band.label
                )
            }
        } else {
            SpeedLegendChip(color = Color(0xFF00E5FF), label = "<12°")
            SpeedLegendChip(color = Color(0xFF76FF03), label = "12–<22°")
            SpeedLegendChip(color = Color(0xFFFFD600), label = "22–<32°")
            SpeedLegendChip(color = Color(0xFFFF1744), label = "≥32°")
        }
    }
}

@Composable
fun SpeedLegendChip(
    color: Color,
    label: String
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(color)
        )
        Text(
            text = label,
            color = TextMuted,
            fontSize = 9.sp,
            fontWeight = FontWeight.Normal,
            fontFamily = FontFamily.Monospace
        )
    }
}
