package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.SpeakerSampleEntity
import com.example.data.local.VoiceProfileEntity
import com.example.ui.components.VoiceWaveformBars
import com.example.ui.theme.ArfinEmerald
import com.example.viewmodel.ArfinMainViewModel
import com.example.voice.SPEAKER_EMBEDDING_DIM
import com.example.voice.SpeakerVerificationStatus
import com.example.voice.VoiceState
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val GUIDED_ENROLLMENT_PHRASES = listOf(
    "হ্যালো তুরফা, আমি তোমার মালিক বলছি, আমার কণ্ঠ চিনে রাখো।",
    "তুরফা, আজকে আমার কাজগুলো মনে করিয়ে দিও।",
    "Hey TURFA, recognize my voice and keep my phone safe.",
    "আসসালামু আলাইকুম তুরফা, তুমি কেমন আছো?"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpeakerRecognitionScreen(
    mainViewModel: ArfinMainViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val settings by mainViewModel.settings.collectAsStateWithLifecycle()
    val profiles by mainViewModel.voiceProfiles.collectAsStateWithLifecycle()
    val samples by mainViewModel.speakerSamples.collectAsStateWithLifecycle()
    val lastVerification by mainViewModel.lastSpeakerVerification.collectAsStateWithLifecycle()
    val isRecording by mainViewModel.isSpeakerRecording.collectAsStateWithLifecycle()
    val isBusy by mainViewModel.speakerBusy.collectAsStateWithLifecycle()
    val rmsLevel by mainViewModel.speakerRmsLevel.collectAsStateWithLifecycle()
    val statusNotice by mainViewModel.speakerStatusNotice.collectAsStateWithLifecycle()
    val cloudSyncBusy by mainViewModel.cloudSpeakerSyncBusy.collectAsStateWithLifecycle()

    var speakerName by remember { mutableStateOf("Owner") }
    var selectedRole by remember { mutableStateOf("OWNER") }
    var selectedPhrase by remember { mutableStateOf(GUIDED_ENROLLMENT_PHRASES.first()) }
    var selectedProfileIdForEnroll by remember { mutableStateOf<Long?>(null) }
    var sampleFilterProfileId by remember { mutableStateOf<Long?>(null) }
    var pendingMicAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var sliderThreshold by remember(settings.speakerVerifyThreshold) {
        mutableFloatStateOf(settings.speakerVerifyThreshold)
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            pendingMicAction?.invoke()
        }
        pendingMicAction = null
    }

    val wavImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            mainViewModel.importSpeakerSampleFromUri(
                uri = uri,
                profileId = selectedProfileIdForEnroll,
                speakerName = speakerName,
                role = selectedRole,
                phrase = selectedPhrase
            )
        }
    }

    fun runWithMicPermission(action: () -> Unit) {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            action()
        } else {
            pendingMicAction = action
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val filteredSamples = remember(samples, sampleFilterProfileId) {
        val f = sampleFilterProfileId
        if (f == null) samples else samples.filter { it.profileId == f }
    }
    val profileNameById = remember(profiles) {
        profiles.associate { it.id to it.name }
    }
    val avgQuality = remember(samples) {
        if (samples.isEmpty()) 0 else samples.map { it.qualityScore }.average().toInt()
    }
    val ownerCount = remember(profiles) {
        profiles.count { it.role.equals("OWNER", ignoreCase = true) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            "Speaker Recognition",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "NUSU #3 • মালিক ও পরিচিত কণ্ঠ শনাক্তকরণ",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("speaker_back_button")
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = { mainViewModel.rebuildAllSpeakerModels() },
                        enabled = !isBusy && !isRecording,
                        modifier = Modifier.testTag("speaker_rebuild_icon_button")
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = "Rebuild SpeakerModel")
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .widthIn(max = 720.dp)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = PaddingValues(top = 8.dp, bottom = 104.dp)
        ) {
            // Live Status / Recording Banner
            item {
                AnimatedVisibility(visible = !statusNotice.isNullOrBlank() || isRecording || isBusy) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (isRecording) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                        },
                        border = BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (isBusy) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    Icon(
                                        if (isRecording) Icons.Default.Mic else Icons.Default.GraphicEq,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                                Text(
                                    statusNotice ?: if (isBusy) "SpeakerModel প্রসেস হচ্ছে..." else "রেকর্ড হচ্ছে...",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f)
                                )
                                if (!isRecording && !isBusy && statusNotice != null) {
                                    IconButton(
                                        onClick = { mainViewModel.clearSpeakerStatusNotice() },
                                        modifier = Modifier.testTag("speaker_clear_notice_button")
                                    ) {
                                        Icon(Icons.Default.Close, contentDescription = "Dismiss notice")
                                    }
                                }
                            }
                            if (isRecording) {
                                VoiceWaveformBars(
                                    voiceState = VoiceState.LISTENING,
                                    rmsLevel = rmsLevel.coerceIn(0.08f, 1f),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(34.dp)
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = { mainViewModel.cancelSpeakerRecording() },
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                            .testTag("speaker_cancel_record_button")
                                    ) {
                                        Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("বাতিল")
                                    }
                                    Button(
                                        onClick = { mainViewModel.finishSpeakerRecording() },
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                            .testTag("speaker_finish_record_button")
                                    ) {
                                        Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("সম্পন্ন")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 1. Live Owner Voice Recognition & Verification Card
            item {
                val badgeColor = when (lastVerification?.status) {
                    SpeakerVerificationStatus.OWNER_VERIFIED -> ArfinEmerald
                    SpeakerVerificationStatus.KNOWN_SPEAKER -> MaterialTheme.colorScheme.primary
                    SpeakerVerificationStatus.UNKNOWN_SPEAKER -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.outline
                }
                val badgeText = when (lastVerification?.status) {
                    SpeakerVerificationStatus.OWNER_VERIFIED -> "মালিক শনাক্ত (Owner)"
                    SpeakerVerificationStatus.KNOWN_SPEAKER -> "পরিচিত কণ্ঠ (Known)"
                    SpeakerVerificationStatus.UNKNOWN_SPEAKER -> "অপরিচিত কণ্ঠ (Unknown)"
                    SpeakerVerificationStatus.INSUFFICIENT_AUDIO -> "অস্পষ্ট শব্দ"
                    SpeakerVerificationStatus.NO_PROFILE_ENROLLED -> "প্রোফাইল নেই"
                    null -> "যাচাইয়ের জন্য প্রস্তুত"
                }

                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp,
                    border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(CircleShape)
                                        .background(badgeColor.copy(alpha = 0.16f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        when (lastVerification?.status) {
                                            SpeakerVerificationStatus.OWNER_VERIFIED -> Icons.Default.VerifiedUser
                                            SpeakerVerificationStatus.KNOWN_SPEAKER -> Icons.Default.RecordVoiceOver
                                            SpeakerVerificationStatus.UNKNOWN_SPEAKER -> Icons.Default.Warning
                                            else -> Icons.Default.Fingerprint
                                        },
                                        contentDescription = badgeText,
                                        tint = badgeColor
                                    )
                                }
                                Column {
                                    Text(
                                        "Voice Verification",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        badgeText,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = badgeColor,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                            Text(
                                "${lastVerification?.confidencePercent ?: 0}%",
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = badgeColor
                            )
                        }

                        LinearProgressIndicator(
                            progress = { (lastVerification?.similarity ?: 0f).coerceIn(0f, 1f) },
                            color = badgeColor,
                            trackColor = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(10.dp)
                                .clip(RoundedCornerShape(6.dp))
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                "থ্রেশহোল্ড: ${(settings.speakerVerifyThreshold * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                lastVerification?.let {
                                    "Pitch ${it.samplePitchHz.toInt()} Hz • ${"%.1f".format(it.sampleEnergyDb)} dB"
                                } ?: "মালিক বা পরিচিত কণ্ঠ পরীক্ষা করো",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Button(
                            onClick = {
                                if (isRecording) {
                                    mainViewModel.finishSpeakerRecording()
                                } else {
                                    runWithMicPermission { mainViewModel.verifySpeakerFromMic() }
                                }
                            },
                            enabled = !isBusy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 50.dp)
                                .testTag("speaker_verify_now_button")
                        ) {
                            Icon(
                                if (isRecording) Icons.Default.Stop else Icons.Default.Mic,
                                contentDescription = null
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                if (isRecording) "রেকর্ড থামিয়ে যাচাই করো" else "এখনই কণ্ঠ যাচাই করো (Verify)",
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            // 2. Voice Enrollment Card
            item {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.38f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Default.PersonAdd, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text(
                                "Voice Enrollment (নমুনা সংরক্ষণ)",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Text(
                            "সঠিক শনাক্তের জন্য মালিকের কমপক্ষে ২–৩টি পরিষ্কার নমুনা রেকর্ড করো। অডিও ফাইল সম্পূর্ণ তোমার ফোনেই নিরাপদ থাকে।",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        OutlinedTextField(
                            value = speakerName,
                            onValueChange = {
                                speakerName = it
                                selectedProfileIdForEnroll = null
                            },
                            label = { Text("স্পিকারের নাম (যেমন: রনি / Owner)") },
                            singleLine = true,
                            leadingIcon = { Icon(Icons.Default.Badge, contentDescription = null) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("speaker_enroll_name_input")
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = selectedRole == "OWNER",
                                onClick = { selectedRole = "OWNER" },
                                label = { Text("মালিক (Owner)") },
                                leadingIcon = {
                                    if (selectedRole == "OWNER") {
                                        Icon(Icons.Default.Star, contentDescription = null, modifier = Modifier.size(16.dp))
                                    }
                                },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("speaker_role_owner_chip")
                            )
                            FilterChip(
                                selected = selectedRole == "KNOWN",
                                onClick = { selectedRole = "KNOWN" },
                                label = { Text("পরিচিত কণ্ঠ (Known)") },
                                leadingIcon = {
                                    if (selectedRole == "KNOWN") {
                                        Icon(Icons.Default.Group, contentDescription = null, modifier = Modifier.size(16.dp))
                                    }
                                },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("speaker_role_known_chip")
                            )
                        }

                        if (selectedProfileIdForEnroll != null) {
                            val targetName = profileNameById[selectedProfileIdForEnroll] ?: "Profile"
                            AssistChip(
                                onClick = { selectedProfileIdForEnroll = null },
                                label = { Text("নমুনা যোগ হচ্ছে: $targetName (সরাতে ট্যাপ)") },
                                trailingIcon = { Icon(Icons.Default.Close, contentDescription = "Clear", modifier = Modifier.size(16.dp)) },
                                modifier = Modifier.heightIn(min = 48.dp)
                            )
                        }

                        Text(
                            "পড়ে বলার বাক্য (Phrase):",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(GUIDED_ENROLLMENT_PHRASES) { phrase ->
                                val selected = phrase == selectedPhrase
                                SuggestionChip(
                                    onClick = { selectedPhrase = phrase },
                                    label = {
                                        Text(
                                            phrase,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.widthIn(max = 220.dp)
                                        )
                                    },
                                    colors = SuggestionChipDefaults.suggestionChipColors(
                                        containerColor = if (selected) {
                                            MaterialTheme.colorScheme.primaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                                        }
                                    ),
                                    modifier = Modifier.heightIn(min = 48.dp)
                                )
                            }
                        }

                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                "\"$selectedPhrase\"",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(12.dp)
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = {
                                    runWithMicPermission {
                                        mainViewModel.enrollSpeakerSampleFromMic(
                                            profileId = selectedProfileIdForEnroll,
                                            speakerName = speakerName,
                                            role = selectedRole,
                                            phrase = selectedPhrase
                                        )
                                    }
                                },
                                enabled = !isRecording && !isBusy,
                                modifier = Modifier
                                    .weight(1.35f)
                                    .heightIn(min = 50.dp)
                                    .testTag("speaker_record_enroll_button")
                            ) {
                                Icon(Icons.Default.Mic, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("কণ্ঠ রেকর্ড করো")
                            }
                            OutlinedButton(
                                onClick = { wavImportLauncher.launch(arrayOf("audio/wav", "audio/x-wav", "audio/*")) },
                                enabled = !isRecording && !isBusy,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 50.dp)
                                    .testTag("speaker_import_wav_button")
                            ) {
                                Icon(Icons.Default.UploadFile, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("WAV আনো")
                            }
                        }
                    }
                }
            }

            // 3. SpeakerModel Engine Controls
            item {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.38f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Default.Memory, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text(
                                "SpeakerModel ও সিকিউরিটি সেটিংস",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            SpeakerMetricBox(
                                label = "Embedding",
                                value = "${SPEAKER_EMBEDDING_DIM}D",
                                modifier = Modifier.weight(1f)
                            )
                            SpeakerMetricBox(
                                label = "মালিক / মোট",
                                value = "$ownerCount / ${profiles.size}",
                                modifier = Modifier.weight(1f)
                            )
                            SpeakerMetricBox(
                                label = "নমুনা / মান",
                                value = "${samples.size} (${avgQuality}%)",
                                modifier = Modifier.weight(1f)
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("অটো কণ্ঠ শনাক্তকরণ", fontWeight = FontWeight.Medium)
                                Text(
                                    "লাইভ কথা বলার সময় মালিক/অপরিচিত কণ্ঠ আলাদা করবে",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = settings.voiceRecognitionEnabled,
                                onCheckedChange = { enabled ->
                                    scope.launch {
                                        mainViewModel.settingsStore.updateSettings {
                                            it.copy(voiceRecognitionEnabled = enabled)
                                        }
                                    }
                                },
                                modifier = Modifier.testTag("speaker_auto_recognition_switch")
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("অপরিচিত কণ্ঠে কমান্ড ব্লক", fontWeight = FontWeight.Medium)
                                Text(
                                    "অপরিচিত কণ্ঠে কল/অ্যাপ খোলার মতো কাজ আটকে রাখবে",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = settings.blockUnknownVoiceActions,
                                onCheckedChange = { mainViewModel.updateBlockUnknownVoiceActions(it) },
                                modifier = Modifier.testTag("speaker_block_unknown_switch")
                            )
                        }

                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    "ম্যাচিং থ্রেশহোল্ড (Strictness)",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    "${(sliderThreshold * 100).toInt()}%",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Slider(
                                value = sliderThreshold,
                                onValueChange = { sliderThreshold = it },
                                onValueChangeFinished = { mainViewModel.updateSpeakerThreshold(sliderThreshold) },
                                valueRange = 0.60f..0.92f,
                                modifier = Modifier.testTag("speaker_threshold_slider")
                            )
                            Text(
                                "কম হলে সহজে চিনবে; বেশি হলে অপরিচিত কণ্ঠ আরও কড়াভাবে আটকাবে।",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = { mainViewModel.rebuildAllSpeakerModels() },
                                enabled = !isBusy && !isRecording,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("speaker_rebuild_model_button")
                            ) {
                                Icon(Icons.Default.AutoFixHigh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Model রিবিল্ড")
                            }
                            OutlinedButton(
                                onClick = { mainViewModel.syncAllSpeakerProfilesToCloud() },
                                enabled = !cloudSyncBusy && profiles.isNotEmpty(),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("speaker_cloud_sync_button")
                            ) {
                                if (cloudSyncBusy) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                                Spacer(Modifier.width(6.dp))
                                Text("মেটাডেটা সিঙ্ক")
                            }
                        }
                    }
                }
            }

            // 4. Enrolled Speaker Profiles Section
            item {
                Text(
                    "সংরক্ষিত স্পিকার প্রোফাইল (${profiles.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            if (profiles.isEmpty()) {
                item {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            "এখনো কোনো মালিক বা পরিচিত কণ্ঠ এনরোল করা হয়নি। উপরের 'কণ্ঠ রেকর্ড করো' বাটনে চাপ দিয়ে প্রথম নমুনা যোগ করো।",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            } else {
                items(profiles, key = { "profile_${it.id}" }) { profile ->
                    SpeakerProfileCard(
                        profile = profile,
                        onToggleAuthorized = { mainViewModel.toggleSpeakerProfileAuthorized(profile) },
                        onToggleRole = { mainViewModel.toggleSpeakerProfileRole(profile) },
                        onAddSample = {
                            selectedProfileIdForEnroll = profile.id
                            speakerName = profile.name
                            selectedRole = profile.role
                        },
                        onFilterSamples = {
                            sampleFilterProfileId = if (sampleFilterProfileId == profile.id) null else profile.id
                        },
                        onDelete = { mainViewModel.deleteSpeakerProfile(profile.id) }
                    )
                }
            }

            // 5. Voice Sample Management Section
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "ভয়েস নমুনা ব্যবস্থাপনা (${filteredSamples.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    if (sampleFilterProfileId != null) {
                        TextButton(
                            onClick = { sampleFilterProfileId = null },
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text("সব দেখাও")
                        }
                    }
                }
            }
            if (filteredSamples.isEmpty()) {
                item {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            "কোনো অডিও নমুনা পাওয়া যায়নি।",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            } else {
                items(filteredSamples, key = { "sample_${it.id}" }) { sample ->
                    SpeakerSampleRow(
                        sample = sample,
                        speakerLabel = profileNameById[sample.profileId] ?: "Unknown",
                        onPlay = { mainViewModel.playSpeakerSample(sample) },
                        onDelete = { mainViewModel.deleteSpeakerSample(sample.id) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SpeakerMetricBox(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                value,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SpeakerProfileCard(
    profile: VoiceProfileEntity,
    onToggleAuthorized: () -> Unit,
    onToggleRole: () -> Unit,
    onAddSample: () -> Unit,
    onFilterSamples: () -> Unit,
    onDelete: () -> Unit
) {
    val isOwner = profile.role.equals("OWNER", ignoreCase = true)
    val roleColor = if (isOwner) ArfinEmerald else MaterialTheme.colorScheme.primary
    val hasRealModel = profile.embeddingCsv.isNotBlank()
    val confidenceText = if (profile.lastVerifiedAt > 0L) {
        "শেষ মিল: ${(profile.lastConfidence.coerceIn(0f, 1f) * 100).toInt()}%"
    } else {
        "এখনো যাচাই হয়নি"
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, roleColor.copy(alpha = if (profile.isAuthorized) 0.4f else 0.18f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("speaker_profile_card_${profile.id}")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(roleColor.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        if (isOwner) Icons.Default.AdminPanelSettings else Icons.Default.Person,
                        contentDescription = null,
                        tint = roleColor
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            profile.name,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = roleColor.copy(alpha = 0.15f)
                        ) {
                            Text(
                                if (isOwner) "মালিক" else "পরিচিত",
                                style = MaterialTheme.typography.labelSmall,
                                color = roleColor,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        "${profile.sampleCount} নমুনা • ${profile.pitchMeanHz.toInt()} Hz • ${"%.1f".format(profile.energyDb)} dB • $confidenceText",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!hasRealModel) {
                        Text(
                            "⚠ পুরোনো প্রোফাইল — ভালো শনাক্তের জন্য নতুন ভয়েস নমুনা রেকর্ড করো",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                Switch(
                    checked = profile.isAuthorized,
                    onCheckedChange = { onToggleAuthorized() }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onAddSample,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("নমুনা যোগ")
                }
                TextButton(
                    onClick = onToggleRole,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(if (isOwner) "Known করো" else "Owner করো")
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onFilterSamples) {
                    Icon(Icons.Default.List, contentDescription = "View samples")
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Default.DeleteOutline,
                        contentDescription = "Delete speaker profile",
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

@Composable
private fun SpeakerSampleRow(
    sample: SpeakerSampleEntity,
    speakerLabel: String,
    onPlay: () -> Unit,
    onDelete: () -> Unit
) {
    val dateLabel = remember(sample.createdAt) {
        SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault()).format(Date(sample.createdAt))
    }
    val qualityColor = when {
        sample.qualityScore >= 70 -> ArfinEmerald
        sample.qualityScore >= 45 -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.error
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.28f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("speaker_sample_row_${sample.id}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            IconButton(
                onClick = onPlay,
                modifier = Modifier.testTag("speaker_sample_play_${sample.id}")
            ) {
                Icon(
                    Icons.Default.PlayCircleFilled,
                    contentDescription = "Play voice sample",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(30.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "$speakerLabel • ${"%.1f".format(sample.durationSec)}s",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    sample.label.ifBlank { "Voice sample" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "মান ${sample.qualityScore}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = qualityColor,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "${sample.pitchHz.toInt()} Hz • $dateLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            IconButton(
                onClick = onDelete,
                modifier = Modifier.testTag("speaker_sample_delete_${sample.id}")
            ) {
                Icon(
                    Icons.Default.DeleteOutline,
                    contentDescription = "Delete voice sample",
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}
