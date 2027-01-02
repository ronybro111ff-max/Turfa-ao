package com.example.ui.screens

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.credentials.CredentialManager
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.SecureCredentialStore
import com.example.data.local.ArfinSettings
import com.example.data.local.displayArfinModelName
import com.example.data.local.displayMayaVoiceName
import com.example.data.local.normalizeVoiceEngine
import com.example.firebase.signOutCloudAccount
import com.example.service.ArfinAccessibilityService
import com.example.service.ArfinNotificationListenerService
import com.example.service.ArfinOverlayService
import com.example.ads.ArfinAdManager
import com.example.ui.components.ArfinAdBanner
import android.app.Activity
import com.example.ui.components.AutoSaveIndicatorBadge
import com.example.viewmodel.ArfinMainViewModel
import com.example.viewmodel.ArfinWorkspaceViewModel
import com.example.voice.Maya1ConnectionStatus
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CompleteSettingsScreen(
    mainViewModel: ArfinMainViewModel,
    workspaceViewModel: ArfinWorkspaceViewModel,
    cloudUserEmail: String? = null,
    initialExpandedSection: String = "ORB",
    onNavigate: (String) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by mainViewModel.settings.collectAsStateWithLifecycle()
    val autoSaveState by mainViewModel.autoSaveState.collectAsStateWithLifecycle()
    val voiceProfiles by workspaceViewModel.voiceProfiles.collectAsStateWithLifecycle()
    val clonedVoices by mainViewModel.clonedVoices.collectAsStateWithLifecycle()
    val activeClonedVoice by mainViewModel.activeClonedVoice.collectAsStateWithLifecycle()
    val voiceCloneBusy by mainViewModel.voiceCloneBusy.collectAsStateWithLifecycle()
    val isRecordingClone by mainViewModel.isRecordingCloneSample.collectAsStateWithLifecycle()
    val voiceCloneStatus by mainViewModel.voiceCloneStatus.collectAsStateWithLifecycle()
    val errorLogs by workspaceViewModel.errorLogs.collectAsStateWithLifecycle()
    val isVoiceBgRunning by mainViewModel.isVoiceServiceRunning.collectAsStateWithLifecycle()
    val maya1Status by mainViewModel.maya1Status.collectAsStateWithLifecycle()
    val activeSpeechEngine by mainViewModel.activeSpeechEngineLabel.collectAsStateWithLifecycle()
    val liveVoiceState by mainViewModel.voiceState.collectAsStateWithLifecycle()
    val liveVoiceBanner by mainViewModel.voiceBannerMessage.collectAsStateWithLifecycle()
    val elevenLabsVoices by mainViewModel.elevenLabsVoices.collectAsStateWithLifecycle()
    val elevenLabsConnecting by mainViewModel.elevenLabsConnecting.collectAsStateWithLifecycle()
    val elevenLabsStatus by mainViewModel.elevenLabsStatus.collectAsStateWithLifecycle()
    val cartesiaVoices by mainViewModel.cartesiaVoices.collectAsStateWithLifecycle()
    val cartesiaConnecting by mainViewModel.cartesiaConnecting.collectAsStateWithLifecycle()
    val cartesiaStatus by mainViewModel.cartesiaStatus.collectAsStateWithLifecycle()

    val accConnected by ArfinAccessibilityService.isConnected.collectAsStateWithLifecycle()
    val notifConnected by ArfinNotificationListenerService.isConnected.collectAsStateWithLifecycle()

    var expandedSection by remember(initialExpandedSection) { mutableStateOf(initialExpandedSection) }

    // Credential fields (encrypted via Android Keystore)
    var githubToken by remember { mutableStateOf(workspaceViewModel.credentialStore.getSecret(SecureCredentialStore.KEY_GITHUB_TOKEN)) }
    var vercelToken by remember { mutableStateOf(workspaceViewModel.credentialStore.getSecret(SecureCredentialStore.KEY_VERCEL_TOKEN)) }
    var pcToken by remember { mutableStateOf(workspaceViewModel.credentialStore.getSecret(SecureCredentialStore.KEY_CUSTOM_BRIDGE_TOKEN)) }
    var smartToken by remember { mutableStateOf(workspaceViewModel.credentialStore.getSecret(SecureCredentialStore.KEY_SMART_HOME_TOKEN)) }
    var cartesiaKey by remember { mutableStateOf(workspaceViewModel.credentialStore.getSecret(SecureCredentialStore.KEY_CARTESIA_API_KEY)) }
    var elevenLabsKey by remember { mutableStateOf(workspaceViewModel.credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_API_KEY)) }
    var elevenLabsCloneKey by remember { mutableStateOf(workspaceViewModel.credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_CLONE_API_KEY)) }
    var customGeminiKey by remember { mutableStateOf(workspaceViewModel.credentialStore.getSecret(SecureCredentialStore.KEY_CUSTOM_GEMINI_API_KEY)) }
    var maya1BackendUrl by remember(settings.maya1BackendUrl) { mutableStateOf(settings.maya1BackendUrl) }
    var maya1Key by remember { mutableStateOf(workspaceViewModel.credentialStore.getSecret(SecureCredentialStore.KEY_MAYA1_API_KEY)) }
    var cloneVoiceName by remember { mutableStateOf("My Cloned Voice") }
    var guardianPin by remember { mutableStateOf("") }
    var enrollName by remember { mutableStateOf("Primary Owner") }
    var statusNotice by remember { mutableStateOf<String?>(null) }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        statusNotice = "Permissions updated."
    }

    val cloneAudioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            mainViewModel.importAndCloneVoice(uri, cloneVoiceName)
        }
    }

    val cloneMicLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            mainViewModel.startVoiceCloneRecording(cloneVoiceName)
        } else {
            statusNotice = "Microphone permission required to record voice clone sample."
        }
    }

    fun save(transform: (ArfinSettings) -> ArfinSettings) {
        scope.launch {
            mainViewModel.settingsStore.updateSettings(transform)
            mainViewModel.syncPreferencesToFirebaseIfSignedIn()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("${settings.assistantName} Settings")
                    AutoSaveIndicatorBadge(autoSaveState)
                }
            },
            navigationIcon = {
                IconButton(onClick = onBack, modifier = Modifier.testTag("settings_back_button")) {
                    Icon(Icons.Default.ArrowBackIosNew, contentDescription = "Back")
                }
            }
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(bottom = 32.dp)
        ) {
            statusNotice?.let { msg ->
                item {
                    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                        Text(msg, modifier = Modifier.padding(12.dp))
                    }
                }
            }

            // ORB. 3D HUMAN COMPANION & ORB SETTINGS (FIRST AT TOP)
            item {
                SettingsSectionCard(
                    "ORB",
                    "Orb (ওরব ও 3D মডেল)",
                    "Active: ${settings.orbStyle} • মানুষের মতো হাত নেড়ে কথা বলা 3D মডেল",
                    expandedSection == "ORB",
                    { expandedSection = if (expandedSection == "ORB") "" else "ORB" }
                ) {
                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = com.example.ui.theme.MayaDeepNavy,
                        border = BorderStroke(1.dp, com.example.ui.theme.MayaCardBorderBlue),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(292.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            com.example.ui.components.OrbAvatarStage(
                                orbStyle = settings.orbStyle,
                                voiceState = com.example.voice.VoiceState.SPEAKING,
                                rmsLevel = 0.45f,
                                animationsEnabled = settings.orbAnimationsEnabled,
                                particlesEnabled = settings.particleEffectsEnabled,
                                size = 196.dp
                            )
                        }
                    }
                    SettingsChoiceRow(
                        "Orb স্টাইল নির্বাচন করো",
                        listOf("3D Companion", "Energy Orb", "Constellation"),
                        settings.orbStyle
                    ) { chosen ->
                        save { it.copy(orbStyle = chosen) }
                    }
                    SettingsToggleRow("Particle Effects (পার্টিকেল ইফেক্ট)", settings.particleEffectsEnabled) { c ->
                        save { it.copy(particleEffectsEnabled = c) }
                    }
                    SettingsToggleRow("Orb Animation (অ্যানিমেশন চালু)", settings.orbAnimationsEnabled) { c ->
                        save { it.copy(orbAnimationsEnabled = c) }
                    }
                    SettingsToggleRow("Master Voice Output (ON/OFF)", settings.voiceOutputEnabled) { on ->
                        mainViewModel.setVoiceOutputEnabled(on)
                    }
                    Button(
                        onClick = {
                            val requested = mutableListOf(
                                Manifest.permission.RECORD_AUDIO,
                                Manifest.permission.CAMERA,
                                Manifest.permission.READ_CONTACTS,
                                Manifest.permission.CALL_PHONE,
                                Manifest.permission.ACCESS_COARSE_LOCATION
                            )
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                requested.add(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                requested.add(Manifest.permission.BLUETOOTH_CONNECT)
                            }
                            val missing = requested.filter {
                                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
                            }
                            if (missing.isNotEmpty()) {
                                permLauncher.launch(missing.toTypedArray())
                            } else {
                                statusNotice = "সব প্রয়োজনীয় পারমিশন আগেই চালু আছে ✓"
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("settings_orb_allow_all_permissions_button")
                    ) {
                        Icon(Icons.Default.DoneAll, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("সব পারমিশন এলাও করো", fontWeight = FontWeight.Bold)
                    }
                }
            }

            // A. GENERAL SETTINGS
            item {
                val credManager = remember(context) { CredentialManager.create(context) }
                SettingsSectionCard("A", "A. General & Google Cloud Account", "Account sync, language, theme & startup", expandedSection == "A", { expandedSection = if (expandedSection == "A") "" else "A" }) {
                    Text("Google Cloud Sync: ${cloudUserEmail ?: "Connected"}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    OutlinedButton(
                        onClick = {
                            signOutCloudAccount(credManager, scope) {
                                statusNotice = "Signed out of Google Cloud account."
                            }
                        },
                        modifier = Modifier.fillMaxWidth().testTag("settings_google_signout_button")
                    ) {
                        Icon(Icons.Default.Logout, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Sign out Google Account")
                    }
                    var assistantName by remember(settings.assistantName) { mutableStateOf(settings.assistantName) }
                    OutlinedTextField(
                        value = assistantName,
                        onValueChange = { assistantName = it; save { s -> s.copy(assistantName = it) } },
                        label = { Text("Assistant Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("settings_assistant_name_input")
                    )
                    SettingsChoiceRow("App Language", listOf("English", "Bengali", "Hindi"), settings.appLanguage) { v -> save { it.copy(appLanguage = v) } }
                    SettingsChoiceRow("Default Response Language", listOf("Auto-Detect", "English", "Bengali", "Hindi"), settings.defaultResponseLanguage) { v -> save { it.copy(defaultResponseLanguage = v) } }
                    SettingsChoiceRow("Theme Mode", listOf("Light", "Dark", "Black", "System"), settings.themeMode) { v -> save { it.copy(themeMode = v) } }
                    SettingsChoiceRow("Startup Behavior", listOf("Home Orb", "Voice Mode", "Chat"), settings.startupBehavior) { v -> save { it.copy(startupBehavior = v) } }
                }
            }

            // B. VOICE SETTINGS (GEMINI NATURAL, MAYA-1, CARTESIA & ELEVENLABS)
            item {
                SettingsSectionCard("B", "B. Voice Engine", "Gemini Natural (Permanent), Maya-1, Cartesia & ElevenLabs", expandedSection == "B", { expandedSection = if (expandedSection == "B") "" else "B" }) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Default.GraphicEq, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Active Voice Engine", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(activeSpeechEngine, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                    SettingsToggleRow("Master Voice Output (ON/OFF)", settings.voiceOutputEnabled) { on ->
                        mainViewModel.setVoiceOutputEnabled(on)
                    }
                    SettingsToggleRow("Startup Welcome Voice (আমি জেগে উঠেছি...)", settings.startupVoiceEnabled) { c ->
                        save { it.copy(startupVoiceEnabled = c) }
                    }
                    SettingsToggleRow("Startup Energy Animation", settings.startupAnimationEnabled) { c ->
                        save { it.copy(startupAnimationEnabled = c) }
                    }
                    SettingsToggleRow("Orb & Particle Effects", settings.particleEffectsEnabled) { c ->
                        save { it.copy(particleEffectsEnabled = c, orbAnimationsEnabled = c) }
                    }
                    val normalizedVoiceEngine = normalizeVoiceEngine(settings.voiceEngine)
                    SettingsChoiceRow(
                        "Speech Engine",
                        listOf("Gemini Natural", "Maya-1 Voice", "Cartesia", "ElevenLabs"),
                        normalizedVoiceEngine
                    ) { v ->
                        save { it.copy(voiceEngine = v, clonedVoiceEnabled = false) }
                    }

                    // Gemini Natural Voice Card (Zero API key required via Firebase AI Logic)
                    val isGeminiNaturalActive = normalizedVoiceEngine == "Gemini Natural"
                    val geminiNaturalTint = if (isGeminiNaturalActive) com.example.ui.theme.ArfinEmerald else MaterialTheme.colorScheme.primary
                    val geminiVoices = remember {
                        listOf("Kore", "Aoede", "Leda", "Zephyr")
                    }
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (isGeminiNaturalActive) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                        },
                        border = BorderStroke(1.dp, geminiNaturalTint.copy(alpha = if (isGeminiNaturalActive) 0.65f else 0.35f)),
                        modifier = Modifier.fillMaxWidth().testTag("settings_gemini_natural_card")
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    Icons.Default.GraphicEq,
                                    contentDescription = null,
                                    tint = geminiNaturalTint,
                                    modifier = Modifier.size(18.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        "Gemini Natural Voice",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        if (isGeminiNaturalActive) "✓ পার্মানেন্ট সক্রিয় — Gemini 3.1 Flash TTS (কোনো API Key নেই)"
                                        else "পার্মানেন্ট ডিফল্ট — Gemini 3.1 Flash TTS",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = geminiNaturalTint,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                            Text(
                                "পুরোনো রোবটিক ডিভাইস ভয়েস সরিয়ে সরাসরি Gemini 3.1 Flash TTS পার্মানেন্ট করা হয়েছে। ভয়েস ইনপুটও এখন সরাসরি Gemini-তে দ্রুত প্রসেস ও সেন্ড হয়।",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(geminiVoices) { voiceId ->
                                    FilterChip(
                                        selected = settings.geminiVoiceName == voiceId,
                                        onClick = {
                                            save {
                                                it.copy(
                                                    voiceEngine = "Gemini Natural",
                                                    geminiVoiceName = voiceId,
                                                    clonedVoiceEnabled = false
                                                )
                                            }
                                            statusNotice = "Gemini Natural ভয়েস সেট হয়েছে: ${displayMayaVoiceName(voiceId)}"
                                        },
                                        label = { Text(displayMayaVoiceName(voiceId)) },
                                        modifier = Modifier.testTag("settings_gemini_voice_${voiceId.lowercase()}")
                                    )
                                }
                            }
                            Button(
                                onClick = {
                                    if (!isGeminiNaturalActive) {
                                        save { it.copy(voiceEngine = "Gemini Natural", clonedVoiceEnabled = false) }
                                    }
                                    mainViewModel.clearVoiceBanner()
                                    mainViewModel.previewVoice()
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("settings_gemini_voice_test_button")
                            ) {
                                Icon(Icons.Default.VolumeUp, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    when (liveVoiceState) {
                                        com.example.voice.VoiceState.PROCESSING -> "ভয়েস তৈরি হচ্ছে..."
                                        com.example.voice.VoiceState.SPEAKING -> "কথা বলছে..."
                                        else -> "Gemini Natural Voice টেস্ট করুন"
                                    }
                                )
                            }
                            if (!liveVoiceBanner.isNullOrBlank()) {
                                val isErr = liveVoiceBanner?.contains("এরর") == true ||
                                    liveVoiceBanner?.contains("বন্ধ") == true ||
                                    liveVoiceBanner?.contains("ব্যর্থ") == true
                                Text(
                                    text = liveVoiceBanner.orEmpty(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isErr) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }

                    // Direct Maya-1 Neural Voice Connection Card
                    val maya1Tint = when (maya1Status) {
                        is Maya1ConnectionStatus.Connected -> com.example.ui.theme.ArfinEmerald
                        is Maya1ConnectionStatus.Checking -> MaterialTheme.colorScheme.primary
                        is Maya1ConnectionStatus.Unavailable -> MaterialTheme.colorScheme.error
                        is Maya1ConnectionStatus.NotConfigured -> MaterialTheme.colorScheme.outline
                    }
                    val maya1StatusText = when (val s = maya1Status) {
                        is Maya1ConnectionStatus.Connected -> "✓ ${s.detail}"
                        is Maya1ConnectionStatus.Checking -> "কানেকশন টেস্ট করা হচ্ছে..."
                        is Maya1ConnectionStatus.Unavailable -> "সংযোগ ব্যর্থ: ${s.reason}"
                        is Maya1ConnectionStatus.NotConfigured -> "মায়া-১ ব্যাকএন্ড URL কনফিগার করা হয়নি"
                    }
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, maya1Tint.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth().testTag("settings_maya1_card")
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(Icons.Default.RecordVoiceOver, contentDescription = null, tint = maya1Tint, modifier = Modifier.size(18.dp))
                                Text("Maya-1 Neural Voice (Cloud & Self-Hosted API)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            }
                            Text(maya1StatusText, style = MaterialTheme.typography.labelMedium, color = maya1Tint, fontWeight = FontWeight.SemiBold)
                            Text(
                                "আপনার নিজস্ব API এন্ডপয়েন্ট URL অথবা অফিশিয়াল ক্লাউড এন্ডপয়েন্ট দিন (ঐচ্ছিক)।",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            // Endpoint URL Input
                            OutlinedTextField(
                                value = maya1BackendUrl,
                                onValueChange = { maya1BackendUrl = it },
                                label = { Text("Maya-1 Endpoint URL (/tts বা /health)") },
                                placeholder = { Text("https://YOUR_DOMAIN/tts") },
                                trailingIcon = {
                                    IconButton(onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        val clip = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                                        if (clip.isNotBlank()) maya1BackendUrl = clip
                                    }) {
                                        Icon(Icons.Default.ContentPaste, contentDescription = "Paste Maya-1 URL")
                                    }
                                },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("settings_maya1_url_input")
                            )

                            // Preset Buttons Row
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                FilterChip(
                                    selected = maya1BackendUrl.contains("mayaresearch.ai"),
                                    onClick = { maya1BackendUrl = "https://tts.mayaresearch.ai/v1/tts" },
                                    label = { Text("Official Cloud", fontSize = 11.sp) }
                                )
                                FilterChip(
                                    selected = maya1BackendUrl.contains("10.0.2.2") || maya1BackendUrl.contains("localhost"),
                                    onClick = { maya1BackendUrl = "http://10.0.2.2:8000/tts" },
                                    label = { Text("Localhost:8000", fontSize = 11.sp) }
                                )
                            }

                            // API Key Input
                            OutlinedTextField(
                                value = maya1Key,
                                onValueChange = { maya1Key = it },
                                label = { Text("Maya API Key (Bearer Token)") },
                                placeholder = { Text("maya_live_...") },
                                visualTransformation = PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        val clip = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                                        if (clip.isNotBlank()) maya1Key = clip
                                    }) {
                                        Icon(Icons.Default.ContentPaste, contentDescription = "Paste Maya-1 Key")
                                    }
                                },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("settings_maya1_key_input")
                            )

                            if (maya1Status is Maya1ConnectionStatus.Checking) {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }

                            // Connect & Audition Buttons
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    onClick = { mainViewModel.testMaya1Backend(maya1BackendUrl, maya1Key) },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("settings_maya1_connect_button")
                                ) {
                                    Text("Connect & Test")
                                }
                                OutlinedButton(
                                    onClick = {
                                        mainViewModel.activateMaya1Voice(maya1BackendUrl, maya1Key)
                                        statusNotice = "মায়া-১ ভয়েস ইঞ্জিন সক্রিয় ও সেভ করা হয়েছে!"
                                    },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("settings_maya1_save_button")
                                ) {
                                    Text("Save & Activate")
                                }
                            }

                            OutlinedButton(
                                onClick = { mainViewModel.testMaya1Voice() },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("settings_maya1_test_voice_button")
                            ) {
                                Icon(Icons.Default.VolumeUp, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Audition Voice / টেস্ট শুনুন")
                            }
                        }
                    }

                    // Direct Cartesia Voice Connection Card
                    val carHasKey = com.example.voice.resolveCartesiaApiKey(cartesiaKey).isNotBlank()
                    val carTint = when {
                        cartesiaStatus.startsWith("✓") -> com.example.ui.theme.ArfinEmerald
                        cartesiaStatus.startsWith("সংযোগ ব্যর্থ") -> MaterialTheme.colorScheme.error
                        carHasKey -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.outline
                    }
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, carTint.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth().testTag("settings_cartesia_direct_card")
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(Icons.Default.GraphicEq, contentDescription = null, tint = carTint, modifier = Modifier.size(18.dp))
                                Text("Cartesia Direct Voice (Sonic-3)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            }
                            Text(cartesiaStatus, style = MaterialTheme.typography.labelMedium, color = carTint, fontWeight = FontWeight.SemiBold)
                            Text(
                                "AI Studio Secrets প্যানেলে CARTESIA_API_KEY যোগ করুন অথবা নিচে আপনার API Key বসিয়ে Connect চাপুন।",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedTextField(
                                value = cartesiaKey,
                                onValueChange = { cartesiaKey = it },
                                label = { Text("Cartesia API Key (X-API-Key)") },
                                visualTransformation = PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        val clip = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                                        if (clip.isNotBlank()) cartesiaKey = clip
                                    }) {
                                        Icon(Icons.Default.ContentPaste, contentDescription = "Paste Cartesia Key")
                                    }
                                },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("settings_cartesia_direct_input")
                            )
                            if (cartesiaConnecting) {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    onClick = { mainViewModel.connectAndTestCartesia(cartesiaKey) },
                                    enabled = !cartesiaConnecting,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("settings_cartesia_connect_button")
                                ) {
                                    Text(if (cartesiaConnecting) "Connecting..." else "Connect & Test")
                                }
                                OutlinedButton(
                                    onClick = {
                                        mainViewModel.saveCartesiaKey(cartesiaKey)
                                        statusNotice = "Cartesia সেভ ও চালু করা হয়েছে।"
                                    },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("settings_cartesia_save_button")
                                ) {
                                    Text("Save Key")
                                }
                            }
                            if (cartesiaVoices.isNotEmpty()) {
                                Text("Your Cartesia Voices", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(cartesiaVoices, key = { it.voiceId }) { voiceOpt ->
                                        FilterChip(
                                            selected = settings.cartesiaVoiceId == voiceOpt.voiceId,
                                            onClick = { mainViewModel.selectCartesiaVoice(voiceOpt.voiceId, voiceOpt.name) },
                                            label = { Text(voiceOpt.name) }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Direct ElevenLabs Voice Connection Card
                    val elHasKey = com.example.voice.resolveElevenLabsApiKey(elevenLabsKey).isNotBlank()
                    val elTint = when {
                        elevenLabsStatus.startsWith("✓") -> com.example.ui.theme.ArfinEmerald
                        elevenLabsStatus.startsWith("সংযোগ ব্যর্থ") -> MaterialTheme.colorScheme.error
                        elHasKey -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.outline
                    }
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, elTint.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth().testTag("settings_elevenlabs_direct_card")
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(Icons.Default.RecordVoiceOver, contentDescription = null, tint = elTint, modifier = Modifier.size(18.dp))
                                Text("ElevenLabs Direct Voice (Multilingual v2)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            }
                            Text(elevenLabsStatus, style = MaterialTheme.typography.labelMedium, color = elTint, fontWeight = FontWeight.SemiBold)
                            Text(
                                "AI Studio Secrets প্যানেলে ELEVENLABS_API_KEY যোগ করুন অথবা নিচে আপনার xi-api-key বসিয়ে Connect চাপুন।",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedTextField(
                                value = elevenLabsKey,
                                onValueChange = { elevenLabsKey = it },
                                label = { Text("ElevenLabs API Key (xi-api-key)") },
                                visualTransformation = PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        val clip = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                                        if (clip.isNotBlank()) elevenLabsKey = clip
                                    }) {
                                        Icon(Icons.Default.ContentPaste, contentDescription = "Paste ElevenLabs Key")
                                    }
                                },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("settings_elevenlabs_direct_input")
                            )
                            if (elevenLabsConnecting) {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    onClick = { mainViewModel.connectAndTestElevenLabs(elevenLabsKey) },
                                    enabled = !elevenLabsConnecting,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("settings_elevenlabs_connect_button")
                                ) {
                                    Text(if (elevenLabsConnecting) "Connecting..." else "Connect & Test")
                                }
                                OutlinedButton(
                                    onClick = {
                                        mainViewModel.saveElevenLabsKey(elevenLabsKey)
                                        statusNotice = "ElevenLabs সেভ ও চালু করা হয়েছে।"
                                    },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("settings_elevenlabs_save_button")
                                ) {
                                    Text("Save Key")
                                }
                            }
                            if (elevenLabsVoices.isNotEmpty()) {
                                Text("Your ElevenLabs Voices", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(elevenLabsVoices, key = { it.voiceId }) { voiceOpt ->
                                        FilterChip(
                                            selected = settings.elevenLabsVoiceId == voiceOpt.voiceId,
                                            onClick = { mainViewModel.selectElevenLabsVoice(voiceOpt.voiceId, voiceOpt.name) },
                                            label = { Text(voiceOpt.name) }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    SettingsChoiceRow("Voice Language", listOf("en-US", "bn-BD", "hi-IN"), settings.voiceLanguage) { v -> save { it.copy(voiceLanguage = v) } }
                    Text("Voice Speed: ${"%.2f".format(settings.voiceSpeed)}x", style = MaterialTheme.typography.labelMedium)
                    Slider(value = settings.voiceSpeed, onValueChange = { v -> save { it.copy(voiceSpeed = v) } }, valueRange = 0.5f..2.0f)
                    Text("Voice Pitch: ${"%.2f".format(settings.voicePitch)}x", style = MaterialTheme.typography.labelMedium)
                    Slider(value = settings.voicePitch, onValueChange = { v -> save { it.copy(voicePitch = v) } }, valueRange = 0.5f..2.0f)
                    Text("Voice Volume: ${(settings.voiceVolume * 100).toInt()}%", style = MaterialTheme.typography.labelMedium)
                    Slider(value = settings.voiceVolume, onValueChange = { v -> save { it.copy(voiceVolume = v) } }, valueRange = 0.1f..1.0f)
                    SettingsToggleRow("Auto-Speak Replies (চ্যাটেও মুখে উত্তর)", settings.autoSpeakReplies) { c -> save { it.copy(autoSpeakReplies = c) } }
                    SettingsToggleRow("Continuous Conversation", settings.continuousConversation) { c -> save { it.copy(continuousConversation = c) } }
                    SettingsToggleRow("Interruptible Speech", settings.interruptibleSpeech) { c -> save { it.copy(interruptibleSpeech = c) } }
                    SettingsToggleRow("Auto Voice Detection (ওর্ব ক্লিক ছাড়াই কথা শোনা)", settings.autoListening) { c -> mainViewModel.setAutoListening(c) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(onClick = { mainViewModel.playStartupWelcomeVoice() }, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("settings_welcome_voice_button")) {
                            Icon(Icons.Default.VolumeUp, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Welcome Voice")
                        }
                        OutlinedButton(onClick = { onNavigate("permissions_setup") }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                            Text("Permissions")
                        }
                    }
                    Button(onClick = { mainViewModel.previewVoice() }, modifier = Modifier.fillMaxWidth().testTag("settings_voice_preview")) {
                        Icon(Icons.Default.GraphicEq, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Preview TURFA Voice")
                    }
                }
            }

            // VC. VOICE ADD (ভয়েস স্টুডিও)
            item {
                SettingsSectionCard(
                    "VC",
                    "Voice Add • ভয়েস স্টুডিও",
                    if (settings.clonedVoiceEnabled && activeClonedVoice != null) "Active: ${activeClonedVoice?.name} (${activeClonedVoice?.engineType})"
                    else "Upload or record any voice so TURFA speaks in that voice",
                    expandedSection == "VC",
                    { expandedSection = if (expandedSection == "VC") "" else "VC" }
                ) {
                    SettingsToggleRow("Speak With Cloned Voice", settings.clonedVoiceEnabled) { c ->
                        mainViewModel.setClonedVoiceEnabled(c)
                    }
                    voiceCloneStatus?.let { msg ->
                        Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                            Text(msg, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(10.dp))
                        }
                    }
                    OutlinedTextField(
                        value = cloneVoiceName,
                        onValueChange = { cloneVoiceName = it },
                        label = { Text("Voice Profile Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("settings_clone_name_input")
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = { cloneAudioPicker.launch(arrayOf("audio/*")) },
                            enabled = !voiceCloneBusy && !isRecordingClone,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("settings_clone_upload_button")
                        ) {
                            Icon(Icons.Default.AudioFile, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Upload Voice")
                        }
                        OutlinedButton(
                            onClick = {
                                if (isRecordingClone) {
                                    mainViewModel.stopAndSaveVoiceCloneRecording(cloneVoiceName)
                                } else {
                                    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                                    if (granted) mainViewModel.startVoiceCloneRecording(cloneVoiceName)
                                    else cloneMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            },
                            enabled = !voiceCloneBusy,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("settings_clone_record_button")
                        ) {
                            Icon(if (isRecordingClone) Icons.Default.Stop else Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (isRecordingClone) "Stop & Save" else "Record")
                        }
                    }
                    if (voiceCloneBusy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    OutlinedTextField(
                        value = elevenLabsCloneKey,
                        onValueChange = { elevenLabsCloneKey = it },
                        label = { Text("ElevenLabs Clone API Key (ELEVENLABS_CLONE_API_KEY)") },
                        visualTransformation = PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val clip = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                                if (clip.isNotBlank()) {
                                    elevenLabsCloneKey = clip
                                }
                            }) {
                                Icon(Icons.Default.ContentPaste, contentDescription = "Paste ElevenLabs Clone Key")
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("settings_clone_elevenlabs_input")
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = { mainViewModel.saveElevenLabsCloneKey(elevenLabsCloneKey) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("settings_clone_save_key_button")
                        ) {
                            Text("Save Clone Key")
                        }
                        Button(
                            onClick = { onNavigate("voice_clone") },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("settings_open_voice_clone_studio")
                        ) {
                            Text("Voice Studio")
                        }
                    }
                    if (clonedVoices.isNotEmpty()) {
                        Text("Saved Cloned Voices", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        clonedVoices.forEach { cv ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(cv.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                    Text("${cv.engineType} • ${cv.estimatedPitchHz.toInt()} Hz", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Row {
                                    TextButton(onClick = { mainViewModel.activateClonedVoice(cv) }) {
                                        Text(if (cv.isActive) "Active" else "Use")
                                    }
                                    IconButton(onClick = { mainViewModel.testClonedVoicePhrase("", cv) }) {
                                        Icon(Icons.Default.VolumeUp, contentDescription = "Test Cloned Voice")
                                    }
                                    IconButton(onClick = { mainViewModel.deleteClonedVoice(cv) }) {
                                        Icon(Icons.Default.DeleteOutline, contentDescription = "Delete Cloned Voice")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // C. VOICE GUARDIAN & SECURITY
            item {
                SettingsSectionCard("C", "C. Voice Guardian & Security", "Authorized voice profiles, App Lock, Touch Guard, SOS & PIN", expandedSection == "C", { expandedSection = if (expandedSection == "C") "" else "C" }) {
                    SettingsToggleRow("Voice Recognition Check", settings.voiceRecognitionEnabled) { c -> save { it.copy(voiceRecognitionEnabled = c) } }
                    SettingsToggleRow("Require Confirmation for Sensitive Actions", settings.sensitiveActionConfirmation) { c -> save { it.copy(sensitiveActionConfirmation = c) } }
                    SettingsToggleRow("Touch Guard (Prevent Accidental Taps)", settings.touchGuardEnabled) { c -> save { it.copy(touchGuardEnabled = c) } }
                    SettingsToggleRow("Block Unknown Voice Actions", settings.blockUnknownVoiceActions) { c -> mainViewModel.updateBlockUnknownVoiceActions(c) }
                    Text("Note: Real SpeakerModel uses 32-dim on-device acoustic voiceprints (raw audio stays strictly on your phone).", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    Button(
                        onClick = { onNavigate("speaker_recognition") },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("settings_open_speaker_recognition")
                    ) {
                        Icon(Icons.Default.Fingerprint, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Open Speaker Recognition Studio (NUSU #3)")
                    }
                    voiceProfiles.forEach { prof ->
                        val roleLabel = if (prof.role.equals("OWNER", ignoreCase = true)) "Owner" else "Known"
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("${prof.name} [$roleLabel] • ${prof.sampleCount} নমুনা", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            IconButton(onClick = { mainViewModel.deleteSpeakerProfile(prof.id) }) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = "Delete Voice Profile")
                            }
                        }
                    }
                    OutlinedTextField(value = guardianPin, onValueChange = { guardianPin = it }, label = { Text("Set Guardian PIN (optional extra gate)") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(onClick = {
                            workspaceViewModel.credentialStore.setGuardianPin(guardianPin)
                            guardianPin = ""
                            statusNotice = "Guardian PIN encrypted & stored in Android Keystore."
                        }, modifier = Modifier.weight(1f)) { Text("Save PIN") }
                        Button(onClick = { onNavigate("security") }, modifier = Modifier.weight(1f).testTag("settings_open_security_suite")) {
                            Text("Security & SOS")
                        }
                    }
                }
            }

            // D. WAKE WORD SETTINGS
            item {
                SettingsSectionCard("D", "D. Wake Word & Sleep Command", "Custom wake/sleep phrases, sensitivity & standby service", expandedSection == "D", { expandedSection = if (expandedSection == "D") "" else "D" }) {
                    var wake by remember(settings.wakeWord) { mutableStateOf(settings.wakeWord) }
                    var sleepCmd by remember(settings.sleepCommand) { mutableStateOf(settings.sleepCommand) }
                    OutlinedTextField(value = wake, onValueChange = { wake = it; save { s -> s.copy(wakeWord = it) } }, label = { Text("Wake Word") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = sleepCmd, onValueChange = { sleepCmd = it; save { s -> s.copy(sleepCommand = it) } }, label = { Text("Sleep Command") }, modifier = Modifier.fillMaxWidth())
                    Text("Wake Sensitivity: ${(settings.wakeSensitivity * 100).toInt()}%", style = MaterialTheme.typography.labelMedium)
                    Slider(value = settings.wakeSensitivity, onValueChange = { v -> save { it.copy(wakeSensitivity = v) } }, valueRange = 0.1f..1.0f)
                    SettingsToggleRow("Background Voice Standby (Visible Notification)", isVoiceBgRunning) { enable ->
                        mainViewModel.toggleBackgroundVoiceService(enable)
                    }
                    SettingsToggleRow("Start Standby After Reboot", settings.startAfterReboot) { c -> save { it.copy(startAfterReboot = c) } }
                }
            }

            // E. CHARACTER & FEELINGS
            item {
                SettingsSectionCard("E", "E. Character, Feelings & Personality", "Live mood & avatar settings", expandedSection == "E", { expandedSection = if (expandedSection == "E") "" else "E" }) {
                    SettingsToggleRow("Dynamic Mood Updates", settings.autoFeelingServiceEnabled) { enable ->
                        mainViewModel.setAutoFeelingServiceEnabled(enable)
                    }
                    Text(
                        text = if (settings.autoFeelingServiceEnabled) {
                            "চালু আছে • কথাবার্তা, সময় ও ব্যাটারি অনুযায়ী TURFA-এর মুড ও ফিলিংস বদলাবে।"
                        } else {
                            "বন্ধ আছে • শুধু নিচের ম্যানুয়াল মুড ব্যবহার হবে।"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    SettingsChoiceRow("Current Feeling (Emotion)", listOf("Happy", "Loving", "Calm", "Annoyed", "Hurt", "Angry"), settings.emotionMood) { v -> mainViewModel.setEmotionMood(v) }
                    SettingsChoiceRow("Personality Mode", listOf("Friendly", "Professional", "Technical", "Energetic", "Calm"), settings.personalityMode) { v -> save { it.copy(personalityMode = v) } }
                    SettingsChoiceRow("Avatar Core Style", listOf("Hologram Core", "Cyber Prism", "Aurora Ring", "Minimal Pulse"), settings.avatarStyle) { v -> save { it.copy(avatarStyle = v) } }
                    SettingsChoiceRow("Response Style", listOf("Concise", "Balanced", "Detailed"), settings.responseStyle) { v -> save { it.copy(responseStyle = v) } }
                    SettingsToggleRow("Animated Character & Orb", settings.animatedCharacter) { c -> save { it.copy(animatedCharacter = c, orbAnimationsEnabled = c) } }
                }
            }

            // F. AI MODEL & API KEY SETTINGS
            item {
                SettingsSectionCard("F", "F. AI Model & Personal API Key", "Model selection, optional API key, temperature & streaming", expandedSection == "F", { expandedSection = if (expandedSection == "F") "" else "F" }) {
                    Text("Provider: ${settings.aiProvider}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    OutlinedTextField(
                        value = customGeminiKey,
                        onValueChange = { customGeminiKey = it },
                        label = { Text("Custom AI API Key (Optional)") },
                        visualTransformation = PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val clip = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                                if (clip.isNotBlank()) customGeminiKey = clip
                            }) {
                                Icon(Icons.Default.ContentPaste, contentDescription = "Paste API Key")
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("settings_gemini_key_input")
                    )
                    Button(
                        onClick = {
                            mainViewModel.saveCustomGeminiApiKey(customGeminiKey)
                            statusNotice = if (customGeminiKey.isNotBlank()) "Custom Gemini API key চালু! পুরোনো স্লট/Cloud বন্ধ করা হয়েছে।" else "Built-in TURFA AI Cloud চালু করা হয়েছে।"
                        },
                        modifier = Modifier.fillMaxWidth().testTag("settings_save_gemini_key_button")
                    ) {
                        Text(if (customGeminiKey.isNotBlank()) "Save API Key" else "Use Built-in Cloud (No Key)")
                    }
                    val modelIds = listOf("gemini-3.8-flash", "gemini-4-hydrogen", "gemini-3.5-flash-lite", "gemini-4-argon")
                    SettingsChoiceRow(
                        "Active Model",
                        modelIds.map { displayArfinModelName(it) },
                        displayArfinModelName(settings.selectedModel)
                    ) { chosenLabel ->
                        val matchedId = modelIds.firstOrNull { displayArfinModelName(it) == chosenLabel } ?: "gemini-3.8-flash"
                        save { it.copy(selectedModel = matchedId) }
                    }
                    SettingsChoiceRow("Response Length", listOf("Short", "Medium", "Long"), settings.responseLength) { v -> save { it.copy(responseLength = v) } }
                    Text("Temperature: ${"%.2f".format(settings.temperature)}", style = MaterialTheme.typography.labelMedium)
                    Slider(value = settings.temperature, onValueChange = { v -> save { it.copy(temperature = v) } }, valueRange = 0.0f..1.0f)
                    SettingsToggleRow("Streaming Responses", settings.streamingEnabled) { c -> save { it.copy(streamingEnabled = c) } }
                    SettingsToggleRow("Auto Web Search in Chat", settings.webSearchInChat) { c -> save { it.copy(webSearchInChat = c) } }

                    // ChatGPT (OpenAI) Direct Conversation Card
                    val existingChatGptSlot = remember(settings.activeApiSlotId) { mainViewModel.getSavedChatGptSlot() }
                    var chatGptKeyInput by remember(existingChatGptSlot?.apiKey) { mutableStateOf(existingChatGptSlot?.apiKey.orEmpty()) }
                    var chatGptModel by remember(existingChatGptSlot?.modelName) { mutableStateOf(existingChatGptSlot?.modelName?.ifBlank { "gpt-4o-mini" } ?: "gpt-4o-mini") }
                    val isChatGptActive = settings.activeApiSlotId == com.example.core.ApiSlotManager.SLOT_2 && existingChatGptSlot?.isConfigured() == true
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (isChatGptActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, if (isChatGptActive) com.example.ui.theme.ArfinEmerald else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
                        modifier = Modifier.fillMaxWidth().testTag("settings_chatgpt_card")
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = if (isChatGptActive) "ChatGPT চালু আছে ($chatGptModel)" else "ChatGPT দিয়ে কথা বলো (OpenAI)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "তোমার নিজের OpenAI API Key (sk-...) বসালেই তুরফা সরাসরি ChatGPT দিয়ে উত্তর ও কোডিং করবে।",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedTextField(
                                value = chatGptKeyInput,
                                onValueChange = { chatGptKeyInput = it },
                                label = { Text("OpenAI API Key (sk-...)") },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("settings_chatgpt_key_input")
                            )
                            SettingsChoiceRow("ChatGPT Model", listOf("gpt-4o-mini", "gpt-4o"), chatGptModel) { m -> chatGptModel = m }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    onClick = {
                                        if (chatGptKeyInput.isNotBlank()) {
                                            mainViewModel.activateChatGpt(chatGptKeyInput, chatGptModel)
                                            statusNotice = "ChatGPT ($chatGptModel) চালু হয়েছে — এখন সরাসরি কথা বলো!"
                                        } else {
                                            statusNotice = "আগে OpenAI API Key বসাও।"
                                        }
                                    },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("settings_chatgpt_activate_button")
                                ) {
                                    Text(if (isChatGptActive) "Update ChatGPT" else "ChatGPT চালু করো")
                                }
                                if (isChatGptActive) {
                                    OutlinedButton(
                                        onClick = {
                                            mainViewModel.deactivateChatGpt()
                                            statusNotice = "Gemini Flash-এ ফিরে আসা হয়েছে।"
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp).testTag("settings_chatgpt_disable_button")
                                    ) {
                                        Text("Gemini চালু")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // API FILE UPLOAD (ZIP / Unzipped API & Config Files)
            item {
                SettingsSectionCard(
                    "API",
                    "API File Upload (এপিআই ফাইল আপলোড)",
                    "যেকোনো ZIP বা আনজিপ API ফাইল আপলোড ও সেভ করে বট চালাও",
                    expandedSection == "API",
                    { expandedSection = if (expandedSection == "API") "" else "API" }
                ) {
                    ApiManagerSettingsContent(
                        mainViewModel = mainViewModel,
                        activeApiSlotId = settings.activeApiSlotId,
                        onStatus = { msg -> statusNotice = msg }
                    )
                }
            }

            // G. AGENT SETTINGS
            item {
                SettingsSectionCard("G", "G. Agent Settings", "Autonomous planning, background tasks & approval", expandedSection == "G", { expandedSection = if (expandedSection == "G") "" else "G" }) {
                    SettingsToggleRow("Enable Agent Mode", settings.agentModeEnabled) { c -> save { it.copy(agentModeEnabled = c) } }
                    SettingsToggleRow("Allow Background Agent Tasks", settings.agentBackgroundTasks) { c -> save { it.copy(agentBackgroundTasks = c) } }
                    SettingsToggleRow("Require Step Approval Before Execution", settings.agentRequireApproval) { c -> save { it.copy(agentRequireApproval = c) } }
                    OutlinedButton(onClick = { onNavigate("agent") }, modifier = Modifier.fillMaxWidth()) { Text("Open Agent Workspace") }
                }
            }

            // H. MEMORY SETTINGS
            item {
                SettingsSectionCard("H", "H. Memory Settings", "Long-term memory, conversation context & management", expandedSection == "H", { expandedSection = if (expandedSection == "H") "" else "H" }) {
                    SettingsToggleRow("Long-Term Memory", settings.longTermMemoryEnabled) { c -> save { it.copy(longTermMemoryEnabled = c) } }
                    SettingsToggleRow("Conversation Memory", settings.conversationMemoryEnabled) { c -> save { it.copy(conversationMemoryEnabled = c) } }
                    SettingsToggleRow("Auto-Extract Facts from Chat", settings.autoExtractFacts) { c -> save { it.copy(autoExtractFacts = c) } }
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    val autoReplyLog by ArfinNotificationListenerService.autoReplyHistory.collectAsStateWithLifecycle()
                    var autoReplyRuleDraft by remember(settings.autoReplyCustomInstruction) { mutableStateOf(settings.autoReplyCustomInstruction) }
                    Text(
                        text = "সব প্ল্যাটফর্মে অটো-রিপ্লাই (WhatsApp, Messenger, Instagram, Telegram, SMS, Discord, IMO)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    SettingsToggleRow("Auto-Reply চালু রাখো (সব অ্যাপ)", settings.autoReplyEnabled) { c ->
                        save { it.copy(autoReplyEnabled = c) }
                        statusNotice = if (c) "সব প্ল্যাটফর্মে অটো-রিপ্লাই চালু হয়েছে!" else "অটো-রিপ্লাই বন্ধ করা হয়েছে।"
                    }
                    Text(
                        text = "Notification Access: ${if (notifConnected) "চালু আছে" else "বন্ধ — নিচের বাটনে চালু করো"} • মোট অটো-রিপ্লাই পাঠানো: ${autoReplyLog.size}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (notifConnected) com.example.ui.theme.ArfinEmerald else MaterialTheme.colorScheme.error
                    )
                    OutlinedTextField(
                        value = autoReplyRuleDraft,
                        onValueChange = { autoReplyRuleDraft = it },
                        label = { Text("অটো-রিপ্লাই নির্দেশনা (তুমি যেভাবে বলবে)") },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth().testTag("settings_auto_reply_instruction_input")
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = {
                                save { it.copy(autoReplyCustomInstruction = autoReplyRuleDraft.trim()) }
                                statusNotice = "অটো-রিপ্লাই নির্দেশনা সেভ হয়েছে!"
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("settings_auto_reply_save_button")
                        ) {
                            Text("নির্দেশনা সেভ করো")
                        }
                        if (!notifConnected) {
                            OutlinedButton(
                                onClick = { mainViewModel.phoneControl.openNotificationListenerSettings() },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("settings_open_notif_access_button")
                            ) {
                                Text("Allow Access")
                            }
                        }
                    }
                    OutlinedButton(onClick = { onNavigate("memory") }, modifier = Modifier.fillMaxWidth()) { Text("Manage Memory Vault") }
                }
            }

            // I. PHONE CONTROL & OVERLAY SETTINGS
            item {
                SettingsSectionCard("I", "I. Display Overlay, Phone Control & Permissions", "Floating Overlay on exit, Accessibility, Mic & Camera", expandedSection == "I", { expandedSection = if (expandedSection == "I") "" else "I" }) {
                    val micOk = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    val camOk = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                    val contactsOk = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
                    val overlayOk = Settings.canDrawOverlays(context)
                    Text("Display Overlay: ${if (overlayOk) "Granted" else "Not Granted"}", style = MaterialTheme.typography.bodyMedium)
                    Text("Accessibility Screen Control: ${if (accConnected) "Enabled" else "Disabled"}", style = MaterialTheme.typography.bodyMedium)
                    Text("Microphone: ${if (micOk) "Granted" else "Not Granted"} • Camera: ${if (camOk) "Granted" else "Not Granted"}", style = MaterialTheme.typography.bodyMedium)
                    Text("Contacts: ${if (contactsOk) "Granted" else "Not Granted"} • Notifs: ${if (notifConnected) "Enabled" else "Disabled"}", style = MaterialTheme.typography.bodyMedium)
                    SettingsToggleRow("Exit App Display Overlay (অ্যাপ থেকে বের হলে ভাসবে)", settings.overlayOnExitEnabled) { c ->
                        mainViewModel.setOverlayOnExit(c)
                    }
                    Button(
                        onClick = {
                            if (overlayOk) ArfinOverlayService.show(context)
                            else mainViewModel.phoneControl.openOverlayPermissionSettings()
                        },
                        modifier = Modifier.fillMaxWidth().testTag("settings_overlay_launch_button")
                    ) {
                        Text(if (overlayOk) "Launch Floating Overlay Now" else "Allow Display Over Other Apps")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onNavigate("permissions_setup") }, modifier = Modifier.weight(1f)) { Text("Auto-Check Screen") }
                        OutlinedButton(onClick = { mainViewModel.reopenOnboarding() }, modifier = Modifier.weight(1f)) { Text("Run Setup Wizard") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            val list = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA, Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) list.add(Manifest.permission.POST_NOTIFICATIONS)
                            permLauncher.launch(list.toTypedArray())
                        }, modifier = Modifier.weight(1f)) { Text("Grant Runtime Perms") }
                        OutlinedButton(onClick = { workspaceViewModel.phoneControl.openAccessibilitySettings() }, modifier = Modifier.weight(1f)) { Text("Accessibility") }
                    }
                    OutlinedButton(onClick = { workspaceViewModel.phoneControl.openNotificationListenerSettings() }, modifier = Modifier.fillMaxWidth()) {
                        Text("Open Notification Listener Settings")
                    }
                }
            }

            // J & K. PC LINK & TASK MACROS
            item {
                SettingsSectionCard("JK", "J & K. PC Link & Task Macros", "Quick access to paired PCs and voice routines", expandedSection == "JK", { expandedSection = if (expandedSection == "JK") "" else "JK" }) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onNavigate("devices") }, modifier = Modifier.weight(1f)) { Text("PC Link & Smart Home") }
                        Button(onClick = { onNavigate("macros") }, modifier = Modifier.weight(1f)) { Text("Task Macros") }
                    }
                }
            }

            // L. APPEARANCE SETTINGS
            item {
                SettingsSectionCard("L", "L. Appearance & Live Wallpaper", "Colors, chat style, orb animations & home wallpaper", expandedSection == "L", { expandedSection = if (expandedSection == "L") "" else "L" }) {
                    SettingsChoiceRow("Theme Mode", listOf("Light", "Dark", "Black", "System"), settings.themeMode) { v -> save { it.copy(themeMode = v) } }
                    Button(
                        onClick = { onNavigate("themes") },
                        modifier = Modifier.fillMaxWidth().testTag("settings_open_themes_gallery_button")
                    ) {
                        Icon(Icons.Default.Palette, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Open 44 Themes Gallery")
                    }
                    SettingsChoiceRow("Chat Bubble Style", listOf("Glassmorphic", "Compact", "Editorial"), settings.chatBubbleStyle) { v -> save { it.copy(chatBubbleStyle = v) } }
                    SettingsToggleRow("Orb & Particle Animations", settings.orbAnimationsEnabled) { c -> save { it.copy(orbAnimationsEnabled = c) } }
                    Button(onClick = { workspaceViewModel.phoneControl.openLiveWallpaperPicker() }, modifier = Modifier.fillMaxWidth().testTag("settings_live_wallpaper_button")) {
                        Icon(Icons.Default.Wallpaper, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Apply TURFA Live Wallpaper")
                    }
                }
            }

            // M. PRIVACY SETTINGS
            item {
                SettingsSectionCard("M", "M. Privacy & Data Management", "Local storage, export data & delete history", expandedSection == "M", { expandedSection = if (expandedSection == "M") "" else "M" }) {
                    SettingsToggleRow("Local-First Storage (No Mandatory Cloud)", settings.localStorageOnly) { c -> save { it.copy(localStorageOnly = c) } }
                    SettingsToggleRow("Show Camera Privacy Indicator", settings.cameraPrivacyIndicator) { c -> save { it.copy(cameraPrivacyIndicator = c) } }
                    SettingsToggleRow("Show Mic Privacy Indicator", settings.micPrivacyIndicator) { c -> save { it.copy(micPrivacyIndicator = c) } }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { workspaceViewModel.exportAllDataAndShare() }, modifier = Modifier.weight(1f)) { Text("Export Data ZIP") }
                        OutlinedButton(onClick = { workspaceViewModel.clearAllHistoryAndLogs() }, modifier = Modifier.weight(1f)) { Text("Clear History") }
                    }
                }
            }

            // N. ADVANCED SETTINGS
            item {
                SettingsSectionCard("N", "N. Advanced, Credentials & Diagnostics", "Encrypted tokens, debug mode, error logs & reset", expandedSection == "N", { expandedSection = if (expandedSection == "N") "" else "N" }) {
                    OutlinedTextField(value = githubToken, onValueChange = { githubToken = it }, label = { Text("GitHub PAT (Encrypted)") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = vercelToken, onValueChange = { vercelToken = it }, label = { Text("Vercel API Token (Encrypted)") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = pcToken, onValueChange = { pcToken = it }, label = { Text("PC Bridge Token (Encrypted)") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = smartToken, onValueChange = { smartToken = it }, label = { Text("Smart Home Token (Encrypted)") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                    Button(onClick = {
                        workspaceViewModel.credentialStore.putSecret(SecureCredentialStore.KEY_GITHUB_TOKEN, githubToken)
                        workspaceViewModel.credentialStore.putSecret(SecureCredentialStore.KEY_VERCEL_TOKEN, vercelToken)
                        workspaceViewModel.credentialStore.putSecret(SecureCredentialStore.KEY_CUSTOM_BRIDGE_TOKEN, pcToken)
                        workspaceViewModel.credentialStore.putSecret(SecureCredentialStore.KEY_SMART_HOME_TOKEN, smartToken)
                        statusNotice = "API tokens encrypted in Android Keystore."
                    }, modifier = Modifier.fillMaxWidth().testTag("settings_apply_credentials_button")) {
                        Text("Apply & Encrypt Credentials")
                    }
                    SettingsToggleRow("Debug Diagnostics Mode", settings.debugMode) { c -> save { it.copy(debugMode = c) } }
                    if (errorLogs.isNotEmpty()) {
                        Text("Recent Error Logs (${errorLogs.size})", style = MaterialTheme.typography.titleMedium)
                        errorLogs.take(5).forEach { log ->
                            Text("• [${log.tag}] ${log.message}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                mainViewModel.settingsStore.resetAllSettings()
                                statusNotice = "All settings reset to defaults."
                            }
                        },
                        modifier = Modifier.fillMaxWidth().testTag("settings_reset_all_button")
                    ) {
                        Text("Reset All Settings")
                    }
                }
            }

            // Section O: Google Mobile Ads SDK & Monetization (OFF by default)
            item {
                SettingsSectionCard(
                    id = "ads_monetization",
                    title = "O. Ad SDK & Monetization (বিজ্ঞাপন বন্ধ)",
                    subtitle = if (settings.adsEnabled) "Ads ON" else "Ads OFF (বন্ধ আছে)",
                    expanded = expandedSection == "ads_monetization",
                    onToggle = {
                        expandedSection = if (expandedSection == "ads_monetization") "" else "ads_monetization"
                    }
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SettingsToggleRow("বিজ্ঞাপন চালু করো (Enable Ads)", settings.adsEnabled) { enable ->
                            ArfinAdManager.adsEnabled = enable
                            save { it.copy(adsEnabled = enable) }
                            if (enable) {
                                ArfinAdManager.initialize(context)
                                statusNotice = "Ads চালু করা হয়েছে।"
                            } else {
                                statusNotice = "সব বিজ্ঞাপন বন্ধ (OFF) রাখা হয়েছে।"
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = if (settings.adsEnabled) "• Status: Active" else "• Status: OFF (কোনো বিজ্ঞাপন দেখাবে না)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (settings.adsEnabled) MaterialTheme.colorScheme.primary else com.example.ui.theme.ArfinEmerald,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                        if (settings.adsEnabled) {
                            ArfinAdBanner(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSectionCard(
    id: String,
    title: String,
    subtitle: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Surface(
                onClick = onToggle,
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth().testTag("settings_section_$id")
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = "Expand $title")
                }
            }
            if (expanded) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
                content()
            }
        }
    }
}

@Composable
private fun SettingsChoiceRow(
    label: String,
    options: List<String>,
    selected: String,
    onSelect: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(options) { opt ->
                FilterChip(selected = selected == opt, onClick = { onSelect(opt) }, label = { Text(opt) })
            }
        }
    }
}

@Composable
private fun SettingsToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
