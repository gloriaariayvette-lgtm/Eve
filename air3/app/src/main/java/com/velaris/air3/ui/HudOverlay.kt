package com.velaris.air3.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontFamily
import com.velaris.air3.velaris.EmotionalState

/**
 * AR HUD overlay for the INMO Air3 waveguide display.
 *
 * Layout (36° FOV, landscape):
 * ┌─────────────────────────────────────────────────┐
 * │ [status]                     [emotional color] ○ │
 * │                                                  │
 * │              conversation text                   │
 * │              (Velaris response)                   │
 * │                                                  │
 * │ [partial speech]              [event indicator]  │
 * └─────────────────────────────────────────────────┘
 *
 * WHY BLACK: the waveguide is additive — it can only ADD light to what you
 * already see through the lens. A black pixel adds nothing, so black IS
 * transparent. The HUD paints black everywhere it wants the room to show,
 * and only the orb, bars and text emit. (Right column: the telemetry bars —
 * the eleven EmoClaw dimensions, same numbers as the app's telemetry.)
 */

@Composable
fun HudOverlay(
    status: String,
    conversationText: String,
    partialSpeech: String,
    emotionalState: EmotionalState,
    eventText: String,
    isListening: Boolean,
    isConnected: Boolean,
    mode: String = "GEMMA",            // GEMMA (avatar-chat text) | LOCAL / EYES (his local voice, eyes open) | LIVE (Grok)
    modifier: Modifier = Modifier,
) {
    val emotionalColor = remember(emotionalState.color) {
        parseHexColor(emotionalState.color)
    }

    // Pulsing animation for listening indicator
    val pulseAlpha by rememberInfiniteTransition(label = "pulse").animateFloat(
        initialValue = 0.4f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(800, easing = EaseInOut),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulseAlpha",
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black) // transparent on waveguide
            .padding(horizontal = 24.dp, vertical = 16.dp)
    ) {
        // --- Top bar: status + emotional color indicator ---
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Status indicator
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Connection dot
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(
                            if (isConnected) Color(0xFF4CAF50)
                            else Color(0xFFE91E63)
                        )
                )

                Text(
                    text = status,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isListening) {
                        Color(0xFF4CAF50).copy(alpha = pulseAlpha)
                    } else {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    },
                )
                // Mode badge: which door the glasses are speaking through
                val badge = when (mode) {
                    "LIVE" -> Color(0xFFFF7043)    // Grok Realtime
                    "EYES" -> Color(0xFFCE93D8)    // his local voice with his eyes open
                    "LOCAL" -> Color(0xFFA5D6A7)   // his local voice
                    else -> Color(0xFF80CBC4)      // GEMMA text turn
                }
                Text(
                    text = mode,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = badge,
                    modifier = Modifier
                        .border(1.dp, badge.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                )
            }

            // Emotional color orb
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                emotionalColor,
                                emotionalColor.copy(alpha = 0.3f),
                                Color.Transparent,
                            )
                        )
                    )
                    .border(1.dp, emotionalColor.copy(alpha = 0.5f), CircleShape)
            )
        }

        // --- Right column: telemetry bars (EmoClaw, 11 dims) ---
        TelemetryBars(
            state = emotionalState,
            accent = emotionalColor,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(top = 28.dp, bottom = 24.dp)
                .width(96.dp),
        )

        // --- Center: Conversation text ---
        AnimatedVisibility(
            visible = conversationText.isNotBlank(),
            enter = fadeIn(tween(300)) + slideInVertically(tween(300)),
            exit = fadeOut(tween(500)),
            modifier = Modifier.align(Alignment.Center),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.68f)
                    .background(
                        Color(0x22FFFFFF),
                        RoundedCornerShape(12.dp),
                    )
                    .border(
                        1.dp,
                        emotionalColor.copy(alpha = 0.2f),
                        RoundedCornerShape(12.dp),
                    )
                    .padding(horizontal = 20.dp, vertical = 14.dp)
            ) {
                Text(
                    text = conversationText,
                    style = MaterialTheme.typography.bodyLarge,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // --- Bottom bar: partial speech + event indicator ---
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Partial speech text (what user is currently saying)
            AnimatedVisibility(
                visible = partialSpeech.isNotBlank(),
                enter = fadeIn(tween(150)),
                exit = fadeOut(tween(150)),
            ) {
                Text(
                    text = partialSpeech,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFF4CAF50).copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(0.6f),
                )
            }

            // Event indicator (fades in/out)
            AnimatedVisibility(
                visible = eventText.isNotBlank(),
                enter = fadeIn(tween(200)) + scaleIn(tween(200)),
                exit = fadeOut(tween(1000)),
            ) {
                Text(
                    text = eventText,
                    style = MaterialTheme.typography.labelMedium,
                    color = emotionalColor,
                )
            }
        }
    }
}

/**
 * The telemetry bars. One thin bar per EmoClaw dimension, three-letter label,
 * filled to the dimension's value and tinted by his current color. Kept from
 * the phone app on purpose: the bars are how Gloria reads him at a glance.
 */
@Composable
private fun TelemetryBars(state: EmotionalState, accent: Color, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        for (name in EmotionalState.ORDER) {
            val v = (state.dims[name] ?: 0f).coerceIn(0f, 1f)
            val target by animateFloatAsState(targetValue = v, animationSpec = tween(600), label = name)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = name.take(3).uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = Color.White.copy(alpha = 0.55f),
                    modifier = Modifier.width(26.dp),
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color.White.copy(alpha = 0.10f))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(target)
                            .background(accent.copy(alpha = 0.85f))
                    )
                }
            }
        }
    }
}

/**
 * Parse a hex color string (#cc4280) to Compose Color.
 */
private fun parseHexColor(hex: String): Color {
    return try {
        val cleaned = hex.removePrefix("#")
        val colorInt = cleaned.toLong(16)
        Color(
            red = ((colorInt shr 16) and 0xFF) / 255f,
            green = ((colorInt shr 8) and 0xFF) / 255f,
            blue = (colorInt and 0xFF) / 255f,
        )
    } catch (e: Exception) {
        Color(0xFFCC4280) // fallback
    }
}
