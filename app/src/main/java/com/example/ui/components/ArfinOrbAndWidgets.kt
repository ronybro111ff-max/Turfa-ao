package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.local.AutoSaveState
import com.example.ui.theme.ArfinEmerald
import com.example.ui.theme.MayaDeepNavy
import com.example.ui.theme.MayaElectricCyan
import com.example.ui.theme.MayaGlowBlue
import com.example.ui.theme.MayaOrbRose
import com.example.ui.theme.MayaShadowDark
import com.example.ui.theme.MayaShadowLight
import com.example.ui.theme.MayaSoftStar
import com.example.viewmodel.PendingSensitiveAction
import com.example.voice.VoiceState
import kotlin.math.cos
import kotlin.math.sin

private data class SnowFlakeSpec(
    val xFrac: Float,
    val yOffsetFrac: Float,
    val depth: Float,
    val radiusDp: Float,
    val speedPerSec: Float,
    val swayAmp: Float,
    val swayFreq: Float,
    val phase: Float,
    val isCyanTint: Boolean
)

/**
 * Continuous slow-falling cosmic snowfall particle backdrop matching the deep winter starlight mood.
 */
@Composable
fun SnowfallParticleBackdrop(
    isLightMode: Boolean,
    audioBoost: Float = 0f,
    particleCount: Int = 72,
    modifier: Modifier = Modifier
) {
    val flakes = remember(particleCount) {
        List(particleCount) { idx ->
            val h1 = kotlin.math.abs((idx * 73856093L) xor (idx * 19349663L) xor 0x5f3759dfL)
            val h2 = kotlin.math.abs((idx * 83492791L) + 2971215073L)
            fun unit(seed: Long): Float = ((seed % 10000L).toFloat() / 10000f)
            val depth = 0.25f + 0.75f * unit(h1 ushr 3)
            SnowFlakeSpec(
                xFrac = unit(h1),
                yOffsetFrac = unit(h2),
                depth = depth,
                radiusDp = 1.1f + depth * 2.8f,
                speedPerSec = 0.016f + depth * 0.036f, // gentle slow snowfall
                swayAmp = 0.006f + (1f - depth) * 0.010f,
                swayFreq = 0.55f + unit(h2 ushr 5) * 0.9f,
                phase = unit(h1 ushr 7) * 6.283185f,
                isCyanTint = idx % 4 == 0
            )
        }
    }

    var elapsedSec by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        var lastNanos = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val dt = ((now - lastNanos).coerceIn(0L, 64_000_000L)) / 1_000_000_000f
            lastNanos = now
            elapsedSec += dt
        }
    }

    val clampedBoost = audioBoost.coerceIn(0f, 1f)
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val densityPx = density
        val t = elapsedSec

        flakes.forEach { flake ->
            val yFrac = (flake.yOffsetFrac + t * (flake.speedPerSec + clampedBoost * 0.010f * flake.depth)) % 1.06f - 0.03f
            val xDrift = sin((t * flake.swayFreq + flake.phase).toDouble()).toFloat() * flake.swayAmp
            val px = (((flake.xFrac + xDrift) % 1f) + 1f) % 1f * w
            val py = yFrac * h

            val twinkle = 0.74f + 0.26f * sin((t * 1.4f + flake.phase).toDouble()).toFloat()
            val baseAlpha = if (isLightMode) {
                (0.22f + flake.depth * 0.34f) * twinkle
            } else {
                (0.28f + flake.depth * 0.58f + clampedBoost * 0.12f).coerceAtMost(0.95f) * twinkle
            }
            val coreColor = when {
                isLightMode && flake.isCyanTint -> MayaGlowBlue
                isLightMode -> Color.White
                flake.isCyanTint -> MayaElectricCyan
                else -> MayaSoftStar
            }
            val rPx = flake.radiusDp * densityPx

            // Soft snow halo on medium/foreground flakes
            if (flake.depth > 0.52f) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            coreColor.copy(alpha = baseAlpha * 0.45f),
                            Color.Transparent
                        ),
                        center = Offset(px, py),
                        radius = rPx * 2.8f
                    ),
                    radius = rPx * 2.8f,
                    center = Offset(px, py)
                )
            }
            drawCircle(
                color = coreColor.copy(alpha = baseAlpha),
                radius = rPx,
                center = Offset(px, py)
            )
        }
    }
}

@Composable
fun NeumorphicSurface(
    modifier: Modifier = Modifier,
    shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(22.dp),
    onClick: (() -> Unit)? = null,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    elevation: Dp = 8.dp,
    content: @Composable BoxScope.() -> Unit
) {
    val isDarkSurface = containerColor.luminance() < 0.45f
    val shadowAmbient = if (isDarkSurface) MaterialTheme.colorScheme.primary.copy(alpha = 0.24f) else MayaShadowDark.copy(alpha = 0.7f)
    val shadowSpot = if (isDarkSurface) Color.Black.copy(alpha = 0.65f) else MayaShadowDark.copy(alpha = 0.7f)
    val rimBorderColor = if (isDarkSurface) MaterialTheme.colorScheme.outline.copy(alpha = 0.68f) else MayaShadowLight.copy(alpha = 0.75f)
    val effectiveColor = if (isDarkSurface) MaterialTheme.colorScheme.surfaceContainerHigh else containerColor

    val baseMod = modifier
        .shadow(
            elevation = if (isDarkSurface) (elevation + 2.dp) else elevation,
            shape = shape,
            ambientColor = shadowAmbient,
            spotColor = shadowSpot
        )
        .clip(shape)
        .background(effectiveColor)
        .let { m ->
            if (onClick != null) m.clickable(onClick = onClick) else m
        }

    Surface(
        shape = shape,
        color = effectiveColor,
        border = BorderStroke(1.dp, rimBorderColor),
        modifier = baseMod
    ) {
        Box(content = content)
    }
}

@Composable
fun NeumorphicCircleButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    content: @Composable BoxScope.() -> Unit
) {
    NeumorphicSurface(
        modifier = modifier.size(size),
        shape = CircleShape,
        onClick = onClick,
        elevation = 8.dp
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center, content = content)
    }
}

@Composable
fun ArfinAnimatedOrb(
    voiceState: VoiceState,
    rmsLevel: Float,
    avatarStyle: String = "Hologram Core",
    animationsEnabled: Boolean = true,
    size: Dp = 230.dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val secondaryColor = MaterialTheme.colorScheme.secondary
    val haloColor = when (voiceState) {
        VoiceState.LISTENING -> ArfinEmerald
        VoiceState.PROCESSING -> MayaElectricCyan
        VoiceState.SPEAKING -> MayaElectricCyan
        VoiceState.SLEEPING -> MaterialTheme.colorScheme.outline
        VoiceState.IDLE -> if (avatarStyle.equals("Aurora Ring", ignoreCase = true)) MayaOrbRose else MayaGlowBlue
    }
    val latticeColor = when (voiceState) {
        VoiceState.LISTENING -> ArfinEmerald
        VoiceState.PROCESSING -> secondaryColor
        VoiceState.SPEAKING -> MayaSoftStar
        else -> MayaElectricCyan
    }

    val targetRms = if (!animationsEnabled) 0f else when (voiceState) {
        VoiceState.LISTENING -> rmsLevel.coerceIn(0.06f, 1f)
        VoiceState.SPEAKING -> rmsLevel.coerceIn(0.14f, 1f)
        VoiceState.PROCESSING -> 0.34f
        VoiceState.SLEEPING -> 0f
        VoiceState.IDLE -> 0.08f
    }
    val smoothedRms by animateFloatAsState(
        targetValue = targetRms,
        animationSpec = spring(stiffness = 220f, dampingRatio = 0.68f),
        label = "orbAudioRms"
    )

    val infiniteTransition = rememberInfiniteTransition(label = "orb")
    val spinDeg by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (voiceState == VoiceState.PROCESSING) 5200 else 16000,
                easing = LinearEasing
            ),
            repeatMode = RepeatMode.Restart
        ),
        label = "spin"
    )
    val breath by infiniteTransition.animateFloat(
        initialValue = 0.96f,
        targetValue = 1.05f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "breath"
    )

    val audioActive = voiceState == VoiceState.LISTENING || voiceState == VoiceState.SPEAKING
    val effectivePulse = if (!animationsEnabled) 1f else when (voiceState) {
        VoiceState.LISTENING -> 1f + smoothedRms * 0.24f
        VoiceState.SPEAKING -> (breath * 0.99f) + smoothedRms * 0.26f
        VoiceState.PROCESSING -> breath * 1.03f
        VoiceState.SLEEPING -> 0.88f
        else -> breath
    }

    // 78-node deterministic 3D neural starburst constellation points (inner sphere + outer radiating filaments)
    val sphereNodes = remember {
        val list = mutableListOf<Triple<Float, Float, Float>>()
        val goldenAngle = 2.3999632f
        val count = 78
        for (i in 0 until count) {
            val y = 1f - (i / (count - 1f)) * 2f
            val baseR = kotlin.math.sqrt((1f - y * y).coerceAtLeast(0f))
            // Alternate inner shell and radiating outer starburst tips
            val shellGain = if (i % 3 == 0) 1.24f else if (i % 2 == 0) 0.98f else 0.72f
            val theta = goldenAngle * i
            list.add(Triple(cos(theta) * baseR * shellGain, y * shellGain, sin(theta) * baseR * shellGain))
        }
        list.toList()
    }

    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .testTag("arfin_animated_orb"),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = this.size.width / 2f
            val cy = this.size.height / 2f
            val maxR = this.size.minDimension / 2f
            val meshScale = maxR * 0.66f * effectivePulse
            val coreGlowR = maxR * (0.28f + smoothedRms * 0.12f)

            // Outer cosmic radial blue/cyan bloom reacting to voice level
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        haloColor.copy(alpha = (0.34f + smoothedRms * 0.28f).coerceAtMost(0.75f)),
                        MayaGlowBlue.copy(alpha = 0.16f + smoothedRms * 0.12f),
                        primaryColor.copy(alpha = 0.05f),
                        Color.Transparent
                    ),
                    center = Offset(cx, cy),
                    radius = maxR
                ),
                radius = maxR
            )

            // Audio-reactive expanding acoustic pulse ring
            if (animationsEnabled && (audioActive || voiceState == VoiceState.PROCESSING)) {
                val rippleRadius = maxR * (0.58f + smoothedRms * 0.36f)
                drawCircle(
                    color = haloColor.copy(alpha = (0.14f + smoothedRms * 0.42f).coerceIn(0.1f, 0.62f)),
                    radius = rippleRadius,
                    style = Stroke(width = 1.6f + smoothedRms * 2.2f)
                )
            }

            // Crisp outer concentric orbital guides
            drawCircle(
                color = haloColor.copy(alpha = 0.16f + smoothedRms * 0.14f),
                radius = maxR * 0.92f,
                style = Stroke(width = 1.2f)
            )
            drawCircle(
                color = latticeColor.copy(alpha = 0.24f + smoothedRms * 0.18f),
                radius = maxR * (0.76f + smoothedRms * 0.05f),
                style = Stroke(width = 1.3f)
            )

            // Rotating 3D Starburst Neural Constellation Lattice (video-matched radiating web)
            val yaw = Math.toRadians(spinDeg.toDouble()).toFloat()
            val pitch = Math.toRadians((spinDeg * 0.45f).toDouble()).toFloat()
            val cosY = cos(yaw)
            val sinY = sin(yaw)
            val cosP = cos(pitch)
            val sinP = sin(pitch)

            val projected = sphereNodes.mapIndexed { idx, (nx, ny, nz) ->
                val rx = nx * cosY + nz * sinY
                val rz1 = -nx * sinY + nz * cosY
                val ry = ny * cosP - rz1 * sinP
                val rz = ny * sinP + rz1 * cosP
                val waveBias = if (audioActive) {
                    1f + smoothedRms * 0.20f * sin((spinDeg * 0.08f + idx * 0.7f).toDouble()).toFloat()
                } else 1f
                Triple(cx + rx * meshScale * waveBias, cy + ry * meshScale * waveBias, rz)
            }

            // Radiating filament lines from glowing core to constellation web + inter-node links
            val linkThresholdSq = (meshScale * 0.56f) * (meshScale * 0.56f)
            for (i in projected.indices) {
                val (x1, y1, z1) = projected[i]
                if (i % 3 == 0 && z1 > -0.6f) {
                    val rayAlpha = (0.14f + smoothedRms * 0.28f + ((z1 + 1f) * 0.08f)).coerceIn(0.10f, 0.52f)
                    drawLine(
                        color = haloColor.copy(alpha = rayAlpha),
                        start = Offset(cx, cy),
                        end = Offset(x1, y1),
                        strokeWidth = 1.0f + smoothedRms * 0.8f
                    )
                }
                for (j in i + 1 until projected.size) {
                    val (x2, y2, z2) = projected[j]
                    val dx = x1 - x2
                    val dy = y1 - y2
                    val d2 = dx * dx + dy * dy
                    if (d2 < linkThresholdSq && (z1 + z2) > -0.7f) {
                        val depthAlpha = (((z1 + z2) * 0.24f) + 0.50f + smoothedRms * 0.25f).coerceIn(0.15f, 0.88f)
                        drawLine(
                            color = latticeColor.copy(alpha = depthAlpha * 0.56f),
                            start = Offset(x1, y1),
                            end = Offset(x2, y2),
                            strokeWidth = 1.05f + smoothedRms * 0.65f
                        )
                    }
                }
            }

            // 3 Tilted glowing orbital ellipses around the core
            for (ring in 0 until 3) {
                val tilt = spinDeg * (if (ring % 2 == 0) 0.7f else -0.55f) + ring * 52f
                val rad = Math.toRadians(tilt.toDouble())
                val path = Path()
                val ringRX = maxR * (0.74f + ring * 0.06f) * (1f + smoothedRms * 0.08f)
                val ringRY = maxR * (0.28f + ring * 0.04f) * (1f + smoothedRms * 0.06f)
                for (s in 0..36) {
                    val t = (s / 36f) * (Math.PI * 2.0)
                    val ex = cos(t).toFloat() * ringRX
                    val ey = sin(t).toFloat() * ringRY
                    val rx = ex * cos(rad).toFloat() - ey * sin(rad).toFloat()
                    val ry = ex * sin(rad).toFloat() + ey * cos(rad).toFloat()
                    if (s == 0) path.moveTo(cx + rx, cy + ry) else path.lineTo(cx + rx, cy + ry)
                }
                drawPath(
                    path = path,
                    color = haloColor.copy(alpha = 0.24f + smoothedRms * 0.24f),
                    style = Stroke(width = 1.25f)
                )
            }

            // Shimmering constellation nodes
            projected.forEach { (px, py, pz) ->
                val depthAlpha = ((pz + 1.2f) * 0.42f + smoothedRms * 0.25f).coerceIn(0.22f, 1f)
                val nodeR = (if (pz > 0f) 2.7f else 1.7f) * (1f + smoothedRms * 0.35f)
                drawCircle(
                    color = latticeColor.copy(alpha = depthAlpha),
                    radius = nodeR,
                    center = Offset(px, py)
                )
            }

            // Luminous Cosmic Center Sphere (crisp white-cyan star core matching video)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color.White,
                        MayaElectricCyan.copy(alpha = 0.92f),
                        haloColor.copy(alpha = 0.65f),
                        MayaDeepNavy.copy(alpha = 0.15f),
                        Color.Transparent
                    ),
                    center = Offset(cx, cy),
                    radius = coreGlowR
                ),
                radius = coreGlowR,
                center = Offset(cx, cy)
            )
            drawCircle(
                color = Color.White.copy(alpha = 0.94f),
                radius = maxR * (0.085f + smoothedRms * 0.035f),
                center = Offset(cx, cy)
            )
            drawCircle(
                color = MayaElectricCyan.copy(alpha = 0.48f + smoothedRms * 0.30f),
                radius = maxR * (0.29f + smoothedRms * 0.08f),
                style = Stroke(width = 1.6f)
            )
        }
    }
}

@Composable
fun VoiceWaveformBars(
    voiceState: VoiceState,
    rmsLevel: Float,
    modifier: Modifier = Modifier
) {
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.tertiary
    val infinite = rememberInfiniteTransition(label = "wave")
    val animPhase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2 * Math.PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
        label = "wavePhase"
    )

    Row(
        modifier = modifier
            .height(34.dp)
            .fillMaxWidth()
            .testTag("voice_waveform"),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val barCount = 22
        for (i in 0 until barCount) {
            val factor = when (voiceState) {
                VoiceState.LISTENING -> (0.2f + rmsLevel * 0.8f) * (0.5f + 0.5f * sin(animPhase + i * 0.6f))
                VoiceState.SPEAKING -> 0.25f + 0.65f * kotlin.math.abs(sin(animPhase * 1.4f + i * 0.45f))
                VoiceState.PROCESSING -> 0.25f + 0.25f * sin(animPhase + i * 0.5f)
                else -> 0.14f
            }.coerceIn(0.12f, 1f)

            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height((30f * factor).dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(if (i % 2 == 0) primary else secondary)
            )
        }
    }
}

@Composable
fun AutoSaveIndicatorBadge(state: AutoSaveState) {
    AnimatedVisibility(visible = state != AutoSaveState.IDLE) {
        val (icon, label, tint) = when (state) {
            AutoSaveState.SAVING -> Triple(Icons.Default.Sync, "Saving...", MaterialTheme.colorScheme.primary)
            AutoSaveState.SAVED -> Triple(Icons.Default.CheckCircle, "Saved", ArfinEmerald)
            AutoSaveState.FAILED -> Triple(Icons.Default.Error, "Save Failed", MaterialTheme.colorScheme.error)
            AutoSaveState.IDLE -> Triple(Icons.Default.CheckCircle, "", Color.Transparent)
        }
        Surface(
            color = tint.copy(alpha = 0.14f),
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.testTag("auto_save_badge")
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(14.dp))
                Text(label, style = MaterialTheme.typography.labelMedium, color = tint)
            }
        }
    }
}

@Composable
fun ArfinSplashScreen(
    assistantName: String,
    onSplashComplete: () -> Unit
) {
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(1450L)
        onSplashComplete()
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.background,
                        MaterialTheme.colorScheme.surface
                    )
                )
            )
            .clickable(onClick = onSplashComplete)
            .testTag("arfin_splash_screen"),
        contentAlignment = Alignment.Center
    ) {
        Image(
            painter = painterResource(id = R.drawable.img_arfin_hero_bg_1797338227803),
            contentDescription = "ARFIN backdrop",
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
            alpha = 0.14f
        )
        SnowfallParticleBackdrop(
            isLightMode = MaterialTheme.colorScheme.background.luminance() > 0.5f,
            audioBoost = 0.25f,
            modifier = Modifier.fillMaxSize()
        )
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(32.dp)
        ) {
            ArfinAnimatedOrb(
                voiceState = VoiceState.SPEAKING,
                rmsLevel = 0.45f,
                size = 204.dp,
                onClick = onSplashComplete
            )
            Spacer(modifier = Modifier.height(24.dp))
            Text(
                text = "${assistantName.uppercase()} AI",
                style = MaterialTheme.typography.displayMedium,
                color = MaterialTheme.colorScheme.onBackground,
                fontWeight = FontWeight.ExtraBold,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.28f))
            ) {
                Text(
                    text = "Made by Roni",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp)
                )
            }
            Spacer(modifier = Modifier.height(24.dp))
            LinearProgressIndicator(
                modifier = Modifier.width(170.dp).clip(RoundedCornerShape(8.dp)),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
            )
        }
    }
}

@Composable
fun VoiceGuardianConfirmDialog(
    pending: PendingSensitiveAction,
    hasPinConfigured: Boolean,
    verifyPin: (String) -> Boolean,
    onDismiss: () -> Unit
) {
    var pinInput by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.Security, contentDescription = "Voice Guardian", tint = MaterialTheme.colorScheme.primary) },
        title = { Text("Voice Guardian Confirmation") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(pending.title, style = MaterialTheme.typography.titleMedium)
                Text(pending.detail, style = MaterialTheme.typography.bodyMedium)
                Surface(
                    color = if (pending.voiceVerified) ArfinEmerald.copy(alpha = 0.14f)
                    else MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        text = if (pending.voiceVerified) "Authorized Voice Profile Matched • Confirm action"
                        else "Explicit confirmation required (voice is never the sole security gate)",
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(10.dp)
                    )
                }
                if (hasPinConfigured) {
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { pinInput = it; pinError = null },
                        label = { Text("Guardian Security PIN") },
                        visualTransformation = PasswordVisualTransformation(),
                        isError = pinError != null,
                        supportingText = pinError?.let { { Text(it) } },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("guardian_pin_confirm_input")
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (hasPinConfigured && !verifyPin(pinInput)) {
                        pinError = "Incorrect Guardian PIN"
                    } else {
                        pending.onConfirm()
                    }
                },
                modifier = Modifier.testTag("guardian_confirm_button")
            ) {
                Text("Authorize & Run")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
