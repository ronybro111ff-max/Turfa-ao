package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.EffectiveApiRouting
import com.example.ui.theme.ArfinEmerald
import com.example.ui.theme.MayaOrbRose
import com.example.ui.theme.MayaSkyBlue
import com.example.viewmodel.ChatUiState
import com.example.voice.VoiceState
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

enum class IslandMascotMood {
    IDLE,
    SLEEPING,
    LISTENING,
    THINKING,
    SPEAKING,
    DANCING,
    HAPPY_JUMP
}

@Composable
fun TurfaDynamicIsland(
    assistantName: String,
    voiceState: VoiceState,
    voiceRmsLevel: Float,
    isFallbackRecording: Boolean,
    chatUiState: ChatUiState,
    activeTaskLabel: String?,
    pendingTaskCount: Int,
    isMusicPlaying: Boolean,
    activeMusicTitle: String,
    happyPulseTick: Int,
    lastCompletedTaskLabel: String,
    effectiveRouting: EffectiveApiRouting,
    ownerLocked: Boolean,
    onTapVoice: () -> Unit,
    onTapChat: () -> Unit,
    onStopMusic: () -> Unit,
    modifier: Modifier = Modifier
) {
    var isHappyWindow by remember { mutableStateOf(false) }
    LaunchedEffect(happyPulseTick) {
        if (happyPulseTick > 0) {
            isHappyWindow = true
            delay(2_600L)
            isHappyWindow = false
        }
    }

    var isBlinking by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(3_200L)
            isBlinking = true
            delay(140L)
            isBlinking = false
        }
    }

    var expanded by remember { mutableStateOf(false) }

    val isSleeping = voiceState == VoiceState.SLEEPING
    val isListening = voiceState == VoiceState.LISTENING || isFallbackRecording
    val isSpeaking = voiceState == VoiceState.SPEAKING
    val isBusyTask = !activeTaskLabel.isNullOrBlank() ||
        voiceState == VoiceState.PROCESSING ||
        chatUiState is ChatUiState.Loading ||
        chatUiState is ChatUiState.Streaming

    val mascotMood = when {
        isHappyWindow -> IslandMascotMood.HAPPY_JUMP
        isMusicPlaying -> IslandMascotMood.DANCING
        isListening -> IslandMascotMood.LISTENING
        isSpeaking -> IslandMascotMood.SPEAKING
        isBusyTask -> IslandMascotMood.THINKING
        isSleeping -> IslandMascotMood.SLEEPING
        else -> IslandMascotMood.IDLE
    }

    val compactLabel = when (mascotMood) {
        IslandMascotMood.HAPPY_JUMP -> "সম্পন্ন!"
        IslandMascotMood.DANCING -> "♪ গান বাজছে"
        IslandMascotMood.LISTENING -> "শুনছি..."
        IslandMascotMood.SPEAKING -> "বলছি..."
        IslandMascotMood.THINKING -> "ভাবছি..."
        IslandMascotMood.SLEEPING -> "স্লিপ • তুরফা"
        IslandMascotMood.IDLE -> assistantName
    }

    val statusText = when (mascotMood) {
        IslandMascotMood.HAPPY_JUMP -> lastCompletedTaskLabel.takeIf { it.isNotBlank() }?.let { "সম্পন্ন: $it" }
            ?: "কাজ শেষ! দারুণ"
        IslandMascotMood.DANCING -> activeMusicTitle.takeIf { it.isNotBlank() }?.let { "♪ $it" }
            ?: "গান বাজছে • নাচছে ♪"
        IslandMascotMood.LISTENING -> "শুনছি... কথা বলো"
        IslandMascotMood.SPEAKING -> "$assistantName কথা বলছে..."
        IslandMascotMood.THINKING -> activeTaskLabel?.takeIf { it.isNotBlank() } ?: "কাজ চলছে..."
        IslandMascotMood.SLEEPING -> "স্লিপ মোড — 'হেই তুরফা' বলো"
        IslandMascotMood.IDLE -> when {
            effectiveRouting.isGeminiPaused -> "${effectiveRouting.statusLabel} • Gemini বন্ধ"
            ownerLocked -> "$assistantName • মালিক ভয়েস লক"
            else -> "$assistantName • প্রস্তুত"
        }
    }

    val borderAccent by animateColorAsState(
        targetValue = when (mascotMood) {
            IslandMascotMood.HAPPY_JUMP -> ArfinEmerald
            IslandMascotMood.DANCING -> MayaOrbRose
            IslandMascotMood.LISTENING -> MayaSkyBlue
            IslandMascotMood.SPEAKING -> Color(0xFF38BDF8)
            IslandMascotMood.THINKING -> Color(0xFFF59E0B)
            IslandMascotMood.SLEEPING -> Color(0xFF64748B)
            IslandMascotMood.IDLE -> if (effectiveRouting.isGeminiPaused) {
                Color(0xFFF59E0B)
            } else {
                Color.White.copy(alpha = 0.22f)
            }
        },
        animationSpec = tween(260),
        label = "islandBorderAccent"
    )

    val islandSurfaceColor = Color(0xFF000000)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp),
        contentAlignment = Alignment.TopCenter
    ) {
        // Outer transparent 48.dp touch target wrapping the compact iPhone-style 34.dp black pill
        Box(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(if (expanded) 26.dp else 20.dp))
                .clickable { expanded = !expanded }
                .semantics { contentDescription = "TURFA Dynamic Island: $statusText" }
                .testTag("turfa_dynamic_island"),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(if (expanded) 26.dp else 20.dp),
                color = islandSurfaceColor,
                border = BorderStroke(
                    width = if (expanded || isListening || isSpeaking || isHappyWindow || isMusicPlaying) 1.dp else 0.75.dp,
                    color = borderAccent.copy(alpha = if (expanded) 0.7f else 0.55f)
                ),
                shadowElevation = if (expanded) 12.dp else 6.dp,
                modifier = Modifier
                    .widthIn(
                        min = if (expanded) 268.dp else 124.dp,
                        max = if (expanded) 340.dp else 168.dp
                    )
                    .animateContentSize(
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessMediumLow
                        )
                    )
            ) {
                if (!expanded) {
                    // Compact iPhone Dynamic Island Pill: Cute girl mascot (left) + Eyes & mouth face (center) + single up/down waveform (right), NO text
                    Row(
                        modifier = Modifier
                            .height(36.dp)
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        val isActiveWave = isListening || isSpeaking || isMusicPlaying
                        val waveIntensity = when {
                            isListening || isSpeaking -> voiceRmsLevel.coerceIn(0.38f, 1f)
                            isMusicPlaying -> 0.72f
                            else -> 0.16f
                        }

                        CuteGirlMascotCanvas(
                            mood = mascotMood,
                            voiceRmsLevel = voiceRmsLevel,
                            isBlinking = isBlinking,
                            sizeDp = 28.dp
                        )

                        DynamicIslandFace(
                            mood = mascotMood,
                            voiceRmsLevel = voiceRmsLevel,
                            isBlinking = isBlinking,
                            accentColor = borderAccent,
                            compact = true
                        )

                        if (isActiveWave) {
                            LiveIslandWaveform(
                                active = true,
                                intensity = waveIntensity,
                                color = borderAccent,
                                widthDp = 18.dp,
                                heightDp = 16.dp,
                                barCount = 3
                            )
                        } else if (isBusyTask && mascotMood == IslandMascotMood.THINKING) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(12.dp),
                                strokeWidth = 1.6.dp,
                                color = borderAccent
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when (mascotMood) {
                                            IslandMascotMood.SLEEPING -> Color(0xFF64748B)
                                            IslandMascotMood.HAPPY_JUMP -> ArfinEmerald
                                            else -> Color(0xFF38BDF8)
                                        }
                                    )
                            )
                        }
                    }
                } else {
                    // Expanded Apple-style Dynamic Island Card
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            CuteGirlMascotCanvas(
                                mood = mascotMood,
                                voiceRmsLevel = voiceRmsLevel,
                                isBlinking = isBlinking,
                                sizeDp = 42.dp
                            )

                            DynamicIslandFace(
                                mood = mascotMood,
                                voiceRmsLevel = voiceRmsLevel,
                                isBlinking = isBlinking,
                                accentColor = borderAccent
                            )

                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = statusText,
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (effectiveRouting.isGeminiPaused) {
                                    Text(
                                        text = "External API চালু • Gemini বন্ধ",
                                        color = Color(0xFFFBBF24),
                                        fontSize = 10.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                } else if (pendingTaskCount > 0) {
                                    Text(
                                        text = "$pendingTaskCount টি কাজ কিউতে আছে",
                                        color = Color(0xFF94A3B8),
                                        fontSize = 10.sp,
                                        maxLines = 1
                                    )
                                } else if (isSleeping) {
                                    Text(
                                        text = "জাগাতে 'হেই তুরফা' বলো",
                                        color = Color(0xFF94A3B8),
                                        fontSize = 10.sp,
                                        maxLines = 1
                                    )
                                }
                            }

                            if (isListening || isSpeaking || isMusicPlaying) {
                                LiveIslandWaveform(
                                    active = true,
                                    intensity = when {
                                        isListening || isSpeaking -> voiceRmsLevel.coerceIn(0.3f, 1f)
                                        isMusicPlaying -> 0.72f
                                        else -> 0.2f
                                    },
                                    color = borderAccent
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = Color(0xFF1A1A1E),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .clickable { onTapVoice() }
                                    .testTag("island_voice_action")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    Icon(
                                        if (isListening) Icons.Default.GraphicEq else Icons.Default.Mic,
                                        contentDescription = "Voice Input",
                                        tint = MayaSkyBlue,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = if (isListening) "শুনছে" else "ভয়েস",
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = Color(0xFF1A1A1E),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .clickable { onTapChat() }
                                    .testTag("island_chat_action")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.Chat,
                                        contentDescription = "Open Chat",
                                        tint = ArfinEmerald,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "চ্যাট",
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }

                            if (isMusicPlaying) {
                                FilledTonalIconButton(
                                    onClick = onStopMusic,
                                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                                        containerColor = MayaOrbRose.copy(alpha = 0.22f),
                                        contentColor = MayaOrbRose
                                    ),
                                    modifier = Modifier.testTag("island_stop_music")
                                ) {
                                    Icon(Icons.Default.Stop, contentDescription = "Stop music reaction")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DynamicIslandFace(
    mood: IslandMascotMood,
    voiceRmsLevel: Float,
    isBlinking: Boolean,
    accentColor: Color,
    compact: Boolean = false
) {
    val infinite = rememberInfiniteTransition(label = "faceAnim")
    val talkPhase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2f * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(420, easing = LinearEasing), RepeatMode.Restart),
        label = "talkPhase"
    )
    val eyeScaleY by animateFloatAsState(
        targetValue = if (isBlinking && mood == IslandMascotMood.IDLE) 0.14f else 1f,
        animationSpec = tween(90),
        label = "blinkScale"
    )
    val rms = voiceRmsLevel.coerceIn(0f, 1f)
    val verticalBouncePx = when (mood) {
        IslandMascotMood.LISTENING -> sin(talkPhase * 1.1f) * (3.5f + rms * 5.5f)
        IslandMascotMood.SPEAKING -> sin(talkPhase * 1.6f) * (4.0f + rms * 6.5f)
        IslandMascotMood.DANCING -> -abs(sin(talkPhase * 1.2f)) * 5f
        IslandMascotMood.HAPPY_JUMP -> -abs(sin(talkPhase * 1.5f)) * 6.5f
        else -> 0f
    }

    Canvas(
        modifier = Modifier
            .size(
                width = if (compact) 44.dp else 36.dp,
                height = if (compact) 26.dp else 22.dp
            )
            .graphicsLayer { translationY = verticalBouncePx }
            .semantics { contentDescription = "Dynamic Island expressive eyes and mouth" }
    ) {
        val w = size.width
        val h = size.height
        val leftX = w * 0.27f
        val rightX = w * 0.73f
        val eyeY = h * 0.36f
        val eyeR = w * 0.085f

        when (mood) {
            IslandMascotMood.HAPPY_JUMP -> {
                // Happy ^ ^ eyes
                listOf(leftX, rightX).forEach { cx ->
                    val arch = Path().apply {
                        moveTo(cx - eyeR * 1.4f, eyeY + eyeR * 0.4f)
                        quadraticTo(cx, eyeY - eyeR * 1.3f, cx + eyeR * 1.4f, eyeY + eyeR * 0.4f)
                    }
                    drawPath(arch, color = Color(0xFF34D399), style = Stroke(width = 2.6f, cap = StrokeCap.Round))
                }
                // Joyful big grin
                val mouth = Path().apply {
                    moveTo(w * 0.34f, h * 0.64f)
                    quadraticTo(w * 0.50f, h * 0.96f, w * 0.66f, h * 0.64f)
                    close()
                }
                drawPath(mouth, color = Color(0xFFFB7185))
            }

            IslandMascotMood.DANCING -> {
                // Expressive upbeat squint eyes
                listOf(leftX, rightX).forEach { cx ->
                    val arch = Path().apply {
                        moveTo(cx - eyeR * 1.3f, eyeY + eyeR * 0.2f)
                        quadraticTo(cx, eyeY - eyeR, cx + eyeR * 1.3f, eyeY + eyeR * 0.2f)
                    }
                    drawPath(arch, color = MayaOrbRose, style = Stroke(width = 2.4f, cap = StrokeCap.Round))
                }
                val openness = 0.22f + 0.14f * abs(sin(talkPhase))
                drawOval(
                    color = Color(0xFFFB7185),
                    topLeft = Offset(w * 0.40f, h * 0.60f),
                    size = Size(w * 0.20f, h * openness)
                )
            }

            IslandMascotMood.LISTENING -> {
                // Bright attentive wide eyes + animated mouth reacting up & down to user voice
                val eyePulse = 1.05f + 0.16f * rms + 0.08f * abs(sin(talkPhase))
                listOf(leftX, rightX).forEach { cx ->
                    drawOval(
                        color = accentColor,
                        topLeft = Offset(cx - eyeR * eyePulse, eyeY - eyeR * eyePulse),
                        size = Size(eyeR * 2f * eyePulse, eyeR * 2f * eyePulse)
                    )
                    drawCircle(
                        color = Color.White,
                        radius = eyeR * 0.42f,
                        center = Offset(cx + 1.2f, eyeY - 1.2f)
                    )
                }
                val mouthH = (0.14f + rms * 0.24f + 0.10f * abs(sin(talkPhase * 1.3f))).coerceIn(0.12f, 0.36f)
                val mouthW = 0.18f + 0.08f * abs(sin(talkPhase))
                drawOval(
                    color = Color.White.copy(alpha = 0.94f),
                    topLeft = Offset(w * (0.5f - mouthW / 2f), h * (0.74f - mouthH / 2f)),
                    size = Size(w * mouthW, h * mouthH)
                )
            }

            IslandMascotMood.SPEAKING -> {
                val eyeBounce = sin(talkPhase * 1.4f) * (h * 0.04f)
                listOf(leftX, rightX).forEach { cx ->
                    drawOval(
                        color = accentColor,
                        topLeft = Offset(cx - eyeR * 1.08f, eyeY + eyeBounce - eyeR * eyeScaleY),
                        size = Size(eyeR * 2.16f, eyeR * 2.08f * eyeScaleY)
                    )
                    drawCircle(
                        color = Color.White.copy(alpha = 0.9f),
                        radius = eyeR * 0.36f,
                        center = Offset(cx + 1f, eyeY + eyeBounce - eyeR * 0.28f)
                    )
                }
                val wave = (0.16f + rms * 0.24f + 0.10f * abs(sin(talkPhase * 1.6f))).coerceIn(0.14f, 0.38f)
                drawOval(
                    color = Color.White,
                    topLeft = Offset(w * 0.36f, h * (0.74f - wave / 2f)),
                    size = Size(w * 0.28f, h * wave)
                )
            }

            IslandMascotMood.THINKING -> {
                listOf(leftX, rightX).forEach { cx ->
                    drawOval(
                        color = Color(0xFFFBBF24),
                        topLeft = Offset(cx - eyeR, eyeY - eyeR * 0.75f),
                        size = Size(eyeR * 2f, eyeR * 1.5f)
                    )
                }
                val shift = sin(talkPhase) * 3f
                drawLine(
                    color = Color.White.copy(alpha = 0.85f),
                    start = Offset(w * 0.38f + shift, h * 0.75f),
                    end = Offset(w * 0.62f + shift, h * 0.75f),
                    strokeWidth = 2.2f,
                    cap = StrokeCap.Round
                )
            }

            IslandMascotMood.SLEEPING -> {
                listOf(leftX, rightX).forEach { cx ->
                    drawLine(
                        color = Color(0xFF94A3B8),
                        start = Offset(cx - eyeR, eyeY),
                        end = Offset(cx + eyeR, eyeY),
                        strokeWidth = 2.1f,
                        cap = StrokeCap.Round
                    )
                }
                drawCircle(
                    color = Color(0xFF64748B),
                    radius = w * 0.045f,
                    center = Offset(w * 0.50f, h * 0.72f)
                )
            }

            IslandMascotMood.IDLE -> {
                listOf(leftX, rightX).forEach { cx ->
                    drawOval(
                        color = Color(0xFF7DD3FC),
                        topLeft = Offset(cx - eyeR, eyeY - eyeR * eyeScaleY),
                        size = Size(eyeR * 2f, (eyeR * 2f * eyeScaleY).coerceAtLeast(1.8f))
                    )
                }
                val smile = Path().apply {
                    moveTo(w * 0.37f, h * 0.68f)
                    quadraticTo(w * 0.50f, h * 0.86f, w * 0.63f, h * 0.68f)
                }
                drawPath(smile, color = Color.White.copy(alpha = 0.9f), style = Stroke(width = 2.1f, cap = StrokeCap.Round))
            }
        }
    }
}

@Composable
private fun CuteGirlMascotCanvas(
    mood: IslandMascotMood,
    voiceRmsLevel: Float,
    isBlinking: Boolean,
    sizeDp: Dp
) {
    val infinite = rememberInfiniteTransition(label = "girlMascot")
    val animPhase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2f * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = when (mood) {
                    IslandMascotMood.DANCING -> 760
                    IslandMascotMood.HAPPY_JUMP -> 540
                    else -> 1_800
                },
                easing = LinearEasing
            ),
            repeatMode = RepeatMode.Restart
        ),
        label = "girlPhase"
    )

    Canvas(
        modifier = Modifier
            .size(sizeDp)
            .semantics { contentDescription = "Cute animated little girl mascot" }
    ) {
        val w = size.width
        val h = size.height
        val s = minOf(w, h)

        val jumpOffsetY = when (mood) {
            IslandMascotMood.HAPPY_JUMP -> -abs(sin(animPhase)) * s * 0.14f
            IslandMascotMood.DANCING -> -abs(sin(animPhase * 2f)) * s * 0.06f
            else -> sin(animPhase) * s * 0.025f
        }
        val bodyTiltDeg = when (mood) {
            IslandMascotMood.DANCING -> sin(animPhase) * 8f
            IslandMascotMood.LISTENING -> -8f
            IslandMascotMood.THINKING -> 5f
            else -> 0f
        }

        // Glow aura behind cute girl mascot
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    when (mood) {
                        IslandMascotMood.DANCING -> MayaOrbRose.copy(alpha = 0.35f)
                        IslandMascotMood.HAPPY_JUMP -> ArfinEmerald.copy(alpha = 0.38f)
                        else -> MayaSkyBlue.copy(alpha = 0.25f)
                    },
                    Color.Transparent
                )
            ),
            radius = s * 0.50f,
            center = Offset(w * 0.5f, h * 0.54f)
        )

        // Sparkles on HAPPY_JUMP or music notes on DANCING
        if (mood == IslandMascotMood.HAPPY_JUMP) {
            val sp = abs(sin(animPhase))
            drawSparkle(Offset(w * 0.14f, h * (0.20f - 0.06f * sp)), s * 0.08f, Color(0xFFFDE047))
            drawSparkle(Offset(w * 0.86f, h * (0.18f - 0.06f * sp)), s * 0.07f, Color(0xFF34D399))
        } else if (mood == IslandMascotMood.DANCING) {
            val drift = abs(sin(animPhase)) * s * 0.09f
            drawMusicNote(Offset(w * 0.13f, h * 0.26f - drift), s * 0.11f, Color(0xFFF472B6))
            drawMusicNote(Offset(w * 0.86f, h * 0.22f - drift * 0.7f), s * 0.10f, Color(0xFF38BDF8))
        }

        translate(left = 0f, top = jumpOffsetY) {
            rotate(degrees = bodyTiltDeg, pivot = Offset(w * 0.5f, h * 0.65f)) {
                val hairColor = Color(0xFF3B2446)
                val skinColor = Color(0xFFFFDFC4)
                val blushColor = Color(0xFFFB7185).copy(alpha = 0.48f)
                val dressColor = Color(0xFF38BDF8)
                val ribbonColor = Color(0xFFF43F5E)

                // Twin pigtails (bounce with movement)
                val tailLift = if (mood == IslandMascotMood.HAPPY_JUMP || mood == IslandMascotMood.DANCING) {
                    sin(animPhase * 2f) * s * 0.05f
                } else 0f

                drawOval(
                    color = hairColor,
                    topLeft = Offset(w * 0.13f, h * 0.30f + tailLift),
                    size = Size(s * 0.19f, s * 0.26f)
                )
                drawOval(
                    color = hairColor,
                    topLeft = Offset(w * 0.68f, h * 0.30f - tailLift),
                    size = Size(s * 0.19f, s * 0.26f)
                )
                // Hair ribbons
                drawCircle(ribbonColor, radius = s * 0.05f, center = Offset(w * 0.26f, h * 0.31f))
                drawCircle(ribbonColor, radius = s * 0.05f, center = Offset(w * 0.74f, h * 0.31f))

                // Dress / skirt
                val dressPath = Path().apply {
                    moveTo(w * 0.40f, h * 0.58f)
                    lineTo(w * 0.60f, h * 0.58f)
                    lineTo(w * 0.69f, h * 0.84f)
                    lineTo(w * 0.31f, h * 0.84f)
                    close()
                }
                drawPath(dressPath, color = dressColor)
                // Cute white collar
                drawArc(
                    color = Color.White,
                    startAngle = 0f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(w * 0.42f, h * 0.55f),
                    size = Size(s * 0.16f, s * 0.08f),
                    style = Stroke(width = s * 0.03f)
                )

                // Little legs / shoes (tap when dancing)
                val footStep = if (mood == IslandMascotMood.DANCING) sin(animPhase * 2f) * s * 0.04f else 0f
                drawLine(
                    color = skinColor,
                    start = Offset(w * 0.43f, h * 0.84f),
                    end = Offset(w * 0.42f, h * 0.93f + footStep),
                    strokeWidth = s * 0.055f,
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = skinColor,
                    start = Offset(w * 0.57f, h * 0.84f),
                    end = Offset(w * 0.58f, h * 0.93f - footStep),
                    strokeWidth = s * 0.055f,
                    cap = StrokeCap.Round
                )

                // Arms (dance, wave, celebrate, or listen by ear)
                val armSwing = if (mood == IslandMascotMood.DANCING) sin(animPhase) * s * 0.12f else 0f
                val leftArmEnd = when (mood) {
                    IslandMascotMood.HAPPY_JUMP -> Offset(w * 0.24f, h * 0.42f)
                    IslandMascotMood.DANCING -> Offset(w * 0.23f, h * 0.54f - armSwing)
                    else -> Offset(w * 0.29f, h * 0.71f)
                }
                val rightArmEnd = when (mood) {
                    IslandMascotMood.HAPPY_JUMP -> Offset(w * 0.76f, h * 0.42f)
                    IslandMascotMood.DANCING -> Offset(w * 0.77f, h * 0.54f + armSwing)
                    IslandMascotMood.LISTENING -> Offset(w * 0.74f, h * 0.42f) // hand cupped near ear
                    else -> Offset(w * 0.71f, h * 0.71f)
                }
                drawLine(
                    color = skinColor,
                    start = Offset(w * 0.40f, h * 0.62f),
                    end = leftArmEnd,
                    strokeWidth = s * 0.055f,
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = skinColor,
                    start = Offset(w * 0.60f, h * 0.62f),
                    end = rightArmEnd,
                    strokeWidth = s * 0.055f,
                    cap = StrokeCap.Round
                )

                // Head & Hair Crown
                val headCenter = Offset(w * 0.5f, h * 0.37f)
                val headRadius = s * 0.22f
                drawCircle(color = hairColor, radius = headRadius * 1.12f, center = Offset(w * 0.5f, h * 0.34f))
                drawCircle(color = skinColor, radius = headRadius, center = headCenter)

                // Cute bangs
                val bangs = Path().apply {
                    moveTo(w * 0.28f, h * 0.34f)
                    quadraticTo(w * 0.39f, h * 0.24f, w * 0.50f, h * 0.32f)
                    quadraticTo(w * 0.61f, h * 0.24f, w * 0.72f, h * 0.34f)
                    lineTo(w * 0.70f, h * 0.20f)
                    quadraticTo(w * 0.50f, h * 0.13f, w * 0.30f, h * 0.20f)
                    close()
                }
                drawPath(bangs, color = hairColor)

                // Rosy cheeks
                drawCircle(blushColor, radius = s * 0.042f, center = Offset(w * 0.38f, h * 0.43f))
                drawCircle(blushColor, radius = s * 0.042f, center = Offset(w * 0.62f, h * 0.43f))

                // Eyes on mascot face
                val eyeY = h * 0.38f
                if (mood == IslandMascotMood.HAPPY_JUMP || mood == IslandMascotMood.DANCING) {
                    listOf(w * 0.42f, w * 0.58f).forEach { ex ->
                        val arc = Path().apply {
                            moveTo(ex - s * 0.036f, eyeY + s * 0.01f)
                            quadraticTo(ex, eyeY - s * 0.035f, ex + s * 0.036f, eyeY + s * 0.01f)
                        }
                        drawPath(arc, color = Color(0xFF1E1B4B), style = Stroke(width = s * 0.025f, cap = StrokeCap.Round))
                    }
                } else if (isBlinking) {
                    listOf(w * 0.42f, w * 0.58f).forEach { ex ->
                        drawLine(
                            color = Color(0xFF1E1B4B),
                            start = Offset(ex - s * 0.035f, eyeY),
                            end = Offset(ex + s * 0.035f, eyeY),
                            strokeWidth = s * 0.024f,
                            cap = StrokeCap.Round
                        )
                    }
                } else {
                    listOf(w * 0.42f, w * 0.58f).forEach { ex ->
                        drawCircle(Color(0xFF1E1B4B), radius = s * 0.034f, center = Offset(ex, eyeY))
                        drawCircle(Color.White, radius = s * 0.012f, center = Offset(ex + s * 0.01f, eyeY - s * 0.01f))
                    }
                }

                // Mascot mouth
                if (mood == IslandMascotMood.SPEAKING || (mood == IslandMascotMood.DANCING && voiceRmsLevel > 0.1f)) {
                    drawCircle(
                        color = Color(0xFFE11D48),
                        radius = s * 0.026f,
                        center = Offset(w * 0.50f, h * 0.47f)
                    )
                } else {
                    val mPath = Path().apply {
                        moveTo(w * 0.45f, h * 0.46f)
                        quadraticTo(w * 0.50f, h * 0.51f, w * 0.55f, h * 0.46f)
                    }
                    drawPath(
                        mPath,
                        color = Color(0xFFBE123C),
                        style = Stroke(width = s * 0.022f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }
            }
        }
    }
}

private fun DrawScope.drawSparkle(center: Offset, radius: Float, color: Color) {
    drawLine(color, Offset(center.x - radius, center.y), Offset(center.x + radius, center.y), strokeWidth = 2f, cap = StrokeCap.Round)
    drawLine(color, Offset(center.x, center.y - radius), Offset(center.x, center.y + radius), strokeWidth = 2f, cap = StrokeCap.Round)
}

private fun DrawScope.drawMusicNote(center: Offset, size: Float, color: Color) {
    drawCircle(color = color, radius = size * 0.32f, center = Offset(center.x - size * 0.2f, center.y + size * 0.35f))
    drawLine(
        color = color,
        start = Offset(center.x + size * 0.05f, center.y + size * 0.32f),
        end = Offset(center.x + size * 0.05f, center.y - size * 0.45f),
        strokeWidth = 2.2f,
        cap = StrokeCap.Round
    )
    drawLine(
        color = color,
        start = Offset(center.x + size * 0.05f, center.y - size * 0.45f),
        end = Offset(center.x + size * 0.45f, center.y - size * 0.25f),
        strokeWidth = 2.2f,
        cap = StrokeCap.Round
    )
}

@Composable
private fun LiveIslandWaveform(
    active: Boolean,
    intensity: Float,
    color: Color,
    widthDp: Dp = 28.dp,
    heightDp: Dp = 20.dp,
    barCount: Int = 5,
    phaseOffset: Float = 0f
) {
    val infinite = rememberInfiniteTransition(label = "islandWave")
    val phase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2f * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(640, easing = LinearEasing), RepeatMode.Restart),
        label = "wavePhase"
    )
    Canvas(modifier = Modifier.size(width = widthDp, height = heightDp)) {
        val gap = 2.dp.toPx()
        val barW = ((size.width - gap * (barCount - 1)) / barCount).coerceAtLeast(2.dp.toPx())
        for (i in 0 until barCount) {
            val wave = if (active) {
                0.24f + 0.76f * abs(sin(phase + phaseOffset + i * 0.95f)) * intensity.coerceIn(0.40f, 1f)
            } else 0.18f
            val h = (size.height * wave).coerceAtLeast(3.dp.toPx())
            val top = (size.height - h) / 2f
            drawRoundRect(
                color = color,
                topLeft = Offset(i * (barW + gap), top),
                size = Size(barW, h),
                cornerRadius = CornerRadius(barW / 2f, barW / 2f)
            )
        }
    }
}
