package com.example.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.ArfinEmotionEngine
import com.example.ai.formatAiErrorMessage
import com.example.core.ArfinRuntimeContainer
import com.example.core.SecureCredentialStore
import com.example.data.local.*
import com.example.research.ResearchSource
import com.example.research.WeatherSnapshot
import com.example.service.ArfinAccessibilityService
import com.example.service.ArfinVoiceService
import com.example.voice.PcmCaptureResult
import com.example.voice.SpeakerModel
import com.example.voice.SpeakerVerificationResult
import com.example.voice.SpeakerVerificationStatus
import com.example.voice.VoiceState
import com.example.firebase.ArfinCloudRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

private const val TAG = "ArfinMainViewModel"

sealed interface ChatUiState {
    data object Idle : ChatUiState
    data object Loading : ChatUiState
    data class Streaming(val text: String) : ChatUiState
    data class Error(val message: String) : ChatUiState
}

sealed interface VisionUiState {
    data object Idle : VisionUiState
    data object Loading : VisionUiState
    data class Success(val analysis: String) : VisionUiState
    data class Error(val message: String) : VisionUiState
}

sealed interface ResearchUiState {
    data object Idle : ResearchUiState
    data object Loading : ResearchUiState
    data class Success(
        val query: String,
        val synthesis: String,
        val sources: List<ResearchSource>,
        val weatherSummary: String? = null
    ) : ResearchUiState
    data class Error(val message: String) : ResearchUiState
}

sealed interface ImageGenUiState {
    data object Idle : ImageGenUiState
    data object Loading : ImageGenUiState
    data class Success(val bitmap: Bitmap, val filePath: String, val prompt: String) : ImageGenUiState
    data class Error(val message: String) : ImageGenUiState
}

data class PendingSensitiveAction(
    val title: String,
    val detail: String,
    val voiceVerified: Boolean,
    val onConfirm: () -> Unit
)

class ArfinMainViewModel(application: Application) : AndroidViewModel(application) {

    private val runtime = ArfinRuntimeContainer.getInstance(application)
    val settingsStore = runtime.settingsStore
    val credentialStore = runtime.credentialStore
    val apiSlotManager = runtime.apiSlotManager
    val botFileManager = runtime.botFileManager
    val repository = runtime.repository

    val aiEngine = runtime.aiEngine
    val voiceCloneEngine = runtime.voiceCloneEngine
    val voiceManager = runtime.voiceManager
    val researchEngine = runtime.researchEngine
    val documentEngine = runtime.documentEngine
    val phoneControl = runtime.phoneControl
    val screenActionEngine = runtime.screenActionEngine

    val settings: StateFlow<ArfinSettings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, ArfinSettings())

    val autoSaveState: StateFlow<AutoSaveState> = settingsStore.autoSaveState
    val hasCustomGeminiKey: StateFlow<Boolean> = runtime.hasCustomGeminiKey

    val conversations: StateFlow<List<ConversationEntity>> = repository.conversations
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _activeConversationId = MutableStateFlow<Long?>(null)
    val activeConversationId: StateFlow<Long?> = _activeConversationId.asStateFlow()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val activeMessages: StateFlow<List<MessageEntity>> = _activeConversationId
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList())
            else repository.observeMessages(id)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val generatedImages: StateFlow<List<GeneratedImageEntity>> = repository.generatedImages
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val clonedVoices: StateFlow<List<ClonedVoiceEntity>> = repository.clonedVoices
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeClonedVoice: StateFlow<ClonedVoiceEntity?> = clonedVoices
        .map { list -> list.firstOrNull { it.isActive } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val voiceProfiles: StateFlow<List<VoiceProfileEntity>> = repository.voiceProfiles
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val speakerSamples: StateFlow<List<SpeakerSampleEntity>> = repository.speakerSamples
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val lastSpeakerVerification: StateFlow<SpeakerVerificationResult?> = voiceManager.lastSpeakerVerification

    private val _isSpeakerRecording = MutableStateFlow(false)
    val isSpeakerRecording: StateFlow<Boolean> = _isSpeakerRecording.asStateFlow()

    private val _speakerBusy = MutableStateFlow(false)
    val speakerBusy: StateFlow<Boolean> = _speakerBusy.asStateFlow()

    private val _speakerRmsLevel = MutableStateFlow(0f)
    val speakerRmsLevel: StateFlow<Float> = _speakerRmsLevel.asStateFlow()

    private val _speakerStatusNotice = MutableStateFlow<String?>(null)
    val speakerStatusNotice: StateFlow<String?> = _speakerStatusNotice.asStateFlow()

    private val _cloudSpeakerSyncBusy = MutableStateFlow(false)
    val cloudSpeakerSyncBusy: StateFlow<Boolean> = _cloudSpeakerSyncBusy.asStateFlow()

    private var speakerRecordJob: Job? = null
    private var liveSpeakerVerifyJob: Job? = null

    val voiceState: StateFlow<VoiceState> = voiceManager.voiceState
    val voiceRmsLevel: StateFlow<Float> = voiceManager.rmsLevel
    val partialTranscript: StateFlow<String> = voiceManager.partialTranscript
    val activeSpeechEngineLabel: StateFlow<String> = voiceManager.activeEngineUsed
    val isFallbackRecording: StateFlow<Boolean> = voiceManager.isFallbackRecording
    val handsFreeEnabled: StateFlow<Boolean> = voiceManager.handsFreeEnabled
    val isVoiceServiceRunning: StateFlow<Boolean> = ArfinVoiceService.isRunning
    val maya1Status: StateFlow<com.example.voice.Maya1ConnectionStatus> = voiceManager.maya1Client.status

    private val _voiceCloneBusy = MutableStateFlow(false)
    val voiceCloneBusy: StateFlow<Boolean> = _voiceCloneBusy.asStateFlow()

    private val _isRecordingCloneSample = MutableStateFlow(false)
    val isRecordingCloneSample: StateFlow<Boolean> = _isRecordingCloneSample.asStateFlow()

    private val _voiceCloneStatus = MutableStateFlow<String?>(null)
    val voiceCloneStatus: StateFlow<String?> = _voiceCloneStatus.asStateFlow()

    private val _elevenLabsVoices = MutableStateFlow<List<com.example.voice.ElevenLabsVoiceOption>>(emptyList())
    val elevenLabsVoices: StateFlow<List<com.example.voice.ElevenLabsVoiceOption>> = _elevenLabsVoices.asStateFlow()

    private val _elevenLabsConnecting = MutableStateFlow(false)
    val elevenLabsConnecting: StateFlow<Boolean> = _elevenLabsConnecting.asStateFlow()

    private val _elevenLabsStatus = MutableStateFlow(
        if (com.example.voice.resolveElevenLabsApiKey(credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_API_KEY)).isNotBlank()) {
            "ElevenLabs API Key পাওয়া গেছে — কানেক্ট করতে Test চাপুন।"
        } else {
            "ElevenLabs API Key সেট করা হয়নি (ঐচ্ছিক)।"
        }
    )
    val elevenLabsStatus: StateFlow<String> = _elevenLabsStatus.asStateFlow()

    private val _cartesiaVoices = MutableStateFlow<List<com.example.voice.CartesiaVoiceOption>>(emptyList())
    val cartesiaVoices: StateFlow<List<com.example.voice.CartesiaVoiceOption>> = _cartesiaVoices.asStateFlow()

    private val _cartesiaConnecting = MutableStateFlow(false)
    val cartesiaConnecting: StateFlow<Boolean> = _cartesiaConnecting.asStateFlow()

    private val _cartesiaStatus = MutableStateFlow(
        if (com.example.voice.resolveCartesiaApiKey(credentialStore.getSecret(SecureCredentialStore.KEY_CARTESIA_API_KEY)).isNotBlank()) {
            "Cartesia API Key পাওয়া গেছে — কানেক্ট করতে Test চাপুন।"
        } else {
            "Cartesia API Key সেট করা হয়নি (ঐচ্ছিক)।"
        }
    )
    val cartesiaStatus: StateFlow<String> = _cartesiaStatus.asStateFlow()

    private val _chatUiState = MutableStateFlow<ChatUiState>(ChatUiState.Idle)
    val chatUiState: StateFlow<ChatUiState> = _chatUiState.asStateFlow()

    private val _visionUiState = MutableStateFlow<VisionUiState>(VisionUiState.Idle)
    val visionUiState: StateFlow<VisionUiState> = _visionUiState.asStateFlow()

    private val _researchUiState = MutableStateFlow<ResearchUiState>(ResearchUiState.Idle)
    val researchUiState: StateFlow<ResearchUiState> = _researchUiState.asStateFlow()

    private val _imageGenUiState = MutableStateFlow<ImageGenUiState>(ImageGenUiState.Idle)
    val imageGenUiState: StateFlow<ImageGenUiState> = _imageGenUiState.asStateFlow()

    private val _voiceBannerMessage = MutableStateFlow<String?>(null)
    val voiceBannerMessage: StateFlow<String?> = _voiceBannerMessage.asStateFlow()

    private val _pendingSensitiveAction = MutableStateFlow<PendingSensitiveAction?>(null)
    val pendingSensitiveAction: StateFlow<PendingSensitiveAction?> = _pendingSensitiveAction.asStateFlow()

    private val _navigateRequest = MutableStateFlow<String?>(null)
    val navigateRequest: StateFlow<String?> = _navigateRequest.asStateFlow()

    private val _weatherSnapshot = MutableStateFlow<WeatherSnapshot?>(null)
    val weatherSnapshot: StateFlow<WeatherSnapshot?> = _weatherSnapshot.asStateFlow()

    private data class QueuedChatTurn(
        val convId: Long?,
        val cleanedPrompt: String,
        val shouldSpeak: Boolean,
        val voiceRmsDb: Float?,
        val userMessageAlreadySaved: Boolean
    )

    private val pendingTurnQueue = ArrayDeque<QueuedChatTurn>()
    private val _pendingTasks = MutableStateFlow<List<String>>(emptyList())
    val pendingTasks: StateFlow<List<String>> = _pendingTasks.asStateFlow()

    private val _activeTaskLabel = MutableStateFlow<String?>(null)
    val activeTaskLabel: StateFlow<String?> = _activeTaskLabel.asStateFlow()

    val effectiveApiRouting: StateFlow<com.example.core.EffectiveApiRouting> = runtime.effectiveApiRouting
    val isMusicPlaying: StateFlow<Boolean> = runtime.isMusicPlaying
    val activeMusicTitle: StateFlow<String> = runtime.activeMusicTitle
    val happyPulseTick: StateFlow<Int> = runtime.happyPulseTick
    val lastCompletedTaskLabel: StateFlow<String> = runtime.lastCompletedTaskLabel

    private val _sessionOwnerLocked = MutableStateFlow(false)
    val sessionOwnerLocked: StateFlow<Boolean> = _sessionOwnerLocked.asStateFlow()

    @Volatile
    private var introDelivered: Boolean = false

    private var chatJob: Job? = null

    init {
        viewModelScope.launch {
            repository.seedDefaultsIfNeeded()
        }
        viewModelScope.launch {
            voiceManager.lastError.collect { err ->
                if (!err.isNullOrBlank()) {
                    _voiceBannerMessage.value = err
                }
            }
        }
        refreshLiveWeather()
    }

    fun clearVoiceBanner() {
        _voiceBannerMessage.value = null
    }

    fun setAutoSpeakReplies(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.updateSettings {
                if (enabled) it.copy(autoSpeakReplies = true, voiceOutputEnabled = true)
                else it.copy(autoSpeakReplies = false)
            }
        }
    }

    fun clearPendingTasks() {
        synchronized(pendingTurnQueue) {
            pendingTurnQueue.clear()
            _pendingTasks.value = emptyList()
        }
        _activeTaskLabel.value = null
        chatJob?.cancel()
        chatJob = null
        _chatUiState.value = ChatUiState.Idle
    }

    fun setAutoListening(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.updateSettings { it.copy(autoListening = enabled) }
            if (enabled) ensureHandsFreeActive()
            else voiceManager.disableHandsFreeLoop("activity")
        }
    }

    fun setOverlayOnExit(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.updateSettings { it.copy(overlayOnExitEnabled = enabled) }
        }
    }

    fun ensureHandsFreeActive() {
        val cur = settings.value
        if (!cur.autoListening) return
        val customGeminiKey = credentialStore.getSecret(SecureCredentialStore.KEY_CUSTOM_GEMINI_API_KEY)
        voiceManager.enableHandsFreeLoop(
            ownerTag = "activity",
            settings = cur,
            customGeminiApiKey = customGeminiKey,
            onResult = { transcript, avgRms ->
                _voiceBannerMessage.value = "শুনেছি: \"$transcript\""
                sendChatMessage(transcript, speakReply = true, voiceRmsDb = avgRms)
            },
            onError = { err ->
                _voiceBannerMessage.value = err
            },
            onWavCaptured = { wavBytes ->
                verifyCapturedUtteranceAsync(wavBytes)
            }
        )
    }

    fun pauseHandsFreeForBackground() {
        voiceManager.disableHandsFreeLoop("activity")
    }

    fun consumeNavigationRequest() {
        _navigateRequest.value = null
    }

    fun dismissSensitiveAction() {
        _pendingSensitiveAction.value = null
    }

    fun selectConversation(id: Long) {
        _activeConversationId.value = id
        viewModelScope.launch {
            introDelivered = repository.getMessagesOnce(id).any { it.role == "assistant" }
        }
    }

    fun startNewConversation() {
        _activeConversationId.value = null
        introDelivered = false
        _chatUiState.value = ChatUiState.Idle
    }

    fun deleteConversation(id: Long) {
        viewModelScope.launch {
            repository.deleteConversation(id)
            if (_activeConversationId.value == id) {
                _activeConversationId.value = null
            }
        }
    }

    fun sendChatMessage(rawPrompt: String, speakReply: Boolean? = null, voiceRmsDb: Float? = null) {
        val prompt = rawPrompt.trim()
        if (prompt.isBlank()) return
        voiceManager.markVoiceActivity()

        val curSettings = settings.value
        val shouldSpeak = (speakReply ?: curSettings.autoSpeakReplies) && curSettings.voiceOutputEnabled
        if (voiceManager.matchesSleepCommand(prompt, curSettings.sleepCommand)) {
            voiceManager.setSleeping()
            _voiceBannerMessage.value = "TURFA স্লিপ মোডে গেছে। জাগাতে \"হেই তুরফা\" বলো বা Orb-এ ট্যাপ করো।"
            return
        }

        val cleanedPrompt = if (voiceManager.matchesWakeWord(prompt, curSettings.wakeWord)) {
            voiceManager.wakeUp()
            prompt.replace(
                Regex("(?i)${Regex.escape(curSettings.wakeWord)}|hey turfa|hi turfa|hello turfa|hey torfa|hey arfin|হেই তুরফা|হে তুরফা|হাই তুরফা|হ্যালো তুরফা|তুরফা"),
                ""
            ).trim().ifBlank { "হ্যালো ${curSettings.assistantName}, আমি শুনছি।" }
        } else prompt

        if (chatJob?.isActive == true) {
            // Do NOT cancel the in-flight task/command — persist the new prompt immediately and queue it FIFO
            // so delayed replies and device actions ALWAYS complete!
            viewModelScope.launch {
                val convId = _activeConversationId.value ?: repository.createConversation(
                    title = cleanedPrompt.take(36),
                    model = curSettings.selectedModel,
                    personality = curSettings.emotionMood
                ).also { _activeConversationId.value = it }
                repository.addMessage(convId, "user", cleanedPrompt)
                val queued = QueuedChatTurn(
                    convId = convId,
                    cleanedPrompt = cleanedPrompt,
                    shouldSpeak = shouldSpeak,
                    voiceRmsDb = voiceRmsDb,
                    userMessageAlreadySaved = true
                )
                val queueSize = synchronized(pendingTurnQueue) {
                    pendingTurnQueue.addLast(queued)
                    _pendingTasks.value = pendingTurnQueue.map { it.cleanedPrompt }
                    pendingTurnQueue.size
                }
                _voiceBannerMessage.value = "আগের কাজটা শেষ করেই পরের কাজটা করবো ($queueSize টি অপেক্ষায় আছে)..."
                if (chatJob?.isActive != true) {
                    startQueuedTurnWorker()
                }
            }
            return
        }

        val initialTurn = QueuedChatTurn(
            convId = _activeConversationId.value,
            cleanedPrompt = cleanedPrompt,
            shouldSpeak = shouldSpeak,
            voiceRmsDb = voiceRmsDb,
            userMessageAlreadySaved = false
        )
        synchronized(pendingTurnQueue) {
            pendingTurnQueue.addLast(initialTurn)
            _pendingTasks.value = pendingTurnQueue.map { it.cleanedPrompt }
        }
        startQueuedTurnWorker()
    }

    private fun startQueuedTurnWorker() {
        if (chatJob?.isActive == true) return
        chatJob = viewModelScope.launch {
            while (true) {
                val nextTurn = synchronized(pendingTurnQueue) {
                    if (pendingTurnQueue.isEmpty()) {
                        _pendingTasks.value = emptyList()
                        null
                    } else {
                        val item = pendingTurnQueue.removeFirst()
                        _pendingTasks.value = pendingTurnQueue.map { it.cleanedPrompt }
                        item
                    }
                } ?: break

                _activeTaskLabel.value = nextTurn.cleanedPrompt.take(42)
                try {
                    processSingleChatTurn(nextTurn)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val formatted = formatAiErrorMessage(e)
                    Log.e(TAG, "Queued turn failed: $formatted", e)
                    repository.logError("QueuedTurnError", formatted)
                    _chatUiState.value = ChatUiState.Error(formatted)
                }
            }
            _activeTaskLabel.value = null
        }
    }

    private suspend fun processSingleChatTurn(turn: QueuedChatTurn) {
        val cleanedPrompt = turn.cleanedPrompt
        val shouldSpeak = turn.shouldSpeak
        val voiceRmsDb = turn.voiceRmsDb
        val curSettings = settings.value
        var pipelineStarted = false
        try {
            // Wait for end-of-speech speaker verification job when utterance came from microphone
            if (voiceRmsDb != null && liveSpeakerVerifyJob?.isActive == true) {
                kotlinx.coroutines.withTimeoutOrNull(1_200L) {
                    liveSpeakerVerifyJob?.join()
                }
            }
            val liveVerification = if (voiceRmsDb != null) lastSpeakerVerification.value else null
            val enrolledProfiles = repository.getAuthorizedVoiceProfiles()
            val hasEnrolledOwnerProfile = enrolledProfiles.any { it.role.equals("OWNER", ignoreCase = true) }

            val gate = com.example.voice.evaluateSpeakerGate(
                voiceRmsDb = voiceRmsDb,
                verification = liveVerification,
                voiceRecognitionEnabled = curSettings.voiceRecognitionEnabled,
                hasEnrolledOwnerProfile = hasEnrolledOwnerProfile,
                blockUnknownVoiceActions = curSettings.blockUnknownVoiceActions,
                isDeviceCommand = looksLikeDeviceActionCommand(cleanedPrompt),
                sessionOwnerLocked = _sessionOwnerLocked.value
            )
            if (gate.verifiedOwner) {
                _sessionOwnerLocked.value = true
            }
            if (!gate.allowed) {
                voiceManager.stopSpeaking()
                val warn = gate.denialMessageBn.ifBlank {
                    "🔒 ভয়েস গার্ডিয়ান লক: শুধু অ্যাডমিনের কথা শোনা হবে।"
                }
                _voiceBannerMessage.value = warn
                _speakerStatusNotice.value = warn
                if (settings.value.autoListening) {
                    voiceManager.scheduleHandsFreeRearm(450L)
                }
                return
            }

            // Check Voice-Triggered Macros first
            val matchedMacro = repository.getAllMacrosOnce().firstOrNull { macro ->
                macro.isEnabled && macro.voiceTrigger.isNotBlank() &&
                    (cleanedPrompt.equals(macro.voiceTrigger, ignoreCase = true) ||
                        cleanedPrompt.contains(macro.name, ignoreCase = true) && cleanedPrompt.contains("start", ignoreCase = true))
            }
            if (matchedMacro != null) {
                handleVoiceTriggeredMacro(matchedMacro, shouldSpeak)
                runtime.triggerHappyJump("Macro: ${matchedMacro.name}")
                return
            }

            // Check if the user is telling TURFA what name to call them
            com.example.ai.detectAndExtractUserCallName(cleanedPrompt)?.let { newCallName ->
                settingsStore.updateSettings { it.copy(userCallName = newCallName) }
                repository.saveMemory(
                    MemoryFactEntity(
                        category = "User Profile",
                        title = "Call Name",
                        content = "Always address the user as \"$newCallName\".",
                        source = "User Taught",
                        isPinned = true
                    )
                )
                val confirmMsg = "ঠিক আছে $newCallName! এখন থেকে আমি তোমাকে $newCallName বলেই ডাকবো।"
                _voiceBannerMessage.value = confirmMsg
                runtime.triggerHappyJump("নাম সেট: $newCallName")
                recordCommandTurn(cleanedPrompt, confirmMsg, speakReply = shouldSpeak)
                return
            }

            // Check if the user is teaching TURFA a persistent custom rule/behavior
            com.example.ai.detectAndExtractTeachRule(cleanedPrompt)?.let { (ruleTitle, ruleContent) ->
                repository.saveMemory(
                    MemoryFactEntity(
                        category = "User Rule",
                        title = ruleTitle,
                        content = ruleContent,
                        source = "User Taught",
                        isPinned = true
                    )
                )
                val confirmMsg = "ঠিক আছে! আমি এটা মনে রেখেছি ও সেভ করে নিয়েছি: \"$ruleContent\"। এখন থেকে সবসময় এভাবেই কাজ ও রিপ্লাই করবো!"
                _voiceBannerMessage.value = confirmMsg
                runtime.triggerHappyJump("Rule Saved")
                recordCommandTurn(cleanedPrompt, confirmMsg, speakReply = shouldSpeak)
                return
            }

            // Check single, two-step, or multi-step screen/device commands (guarding against unknown voice when enabled)
            if (tryHandleQuickDeviceCommand(cleanedPrompt, shouldSpeak, liveVerification)) {
                runtime.triggerHappyJump(cleanedPrompt.take(28))
                return
            }

            // Real-time Emotion / Feeling Update (Maya style)
            runtime.markUserInteraction()
            val nextEmotion = ArfinEmotionEngine.evaluateUserMessage(
                userMessage = cleanedPrompt,
                currentMood = curSettings.emotionMood,
                currentScore = curSettings.emotionScore
            )
            if (nextEmotion.score > curSettings.emotionScore || nextEmotion.mood.equals("Loving", ignoreCase = true)) {
                runtime.triggerHappyJump("তোমার কথা ভালো লেগেছে!")
            }
            if (curSettings.autoFeelingServiceEnabled) {
                settingsStore.updateSettings {
                    it.copy(
                        emotionMood = nextEmotion.mood,
                        emotionScore = nextEmotion.score,
                        emotionReason = nextEmotion.reason
                    )
                }
            }
            val emotionalSettings = curSettings.copy(
                emotionMood = nextEmotion.mood,
                emotionScore = nextEmotion.score,
                emotionReason = nextEmotion.reason
            )

            val convId = turn.convId ?: _activeConversationId.value ?: repository.createConversation(
                title = cleanedPrompt.take(36),
                model = emotionalSettings.selectedModel,
                personality = emotionalSettings.emotionMood
            ).also { _activeConversationId.value = it }

            val priorMessages = repository.getMessagesOnce(convId)
            if (!turn.userMessageAlreadySaved) {
                repository.addMessage(convId, "user", cleanedPrompt)
            }
            _chatUiState.value = ChatUiState.Loading

            // Optional Web Search augmentation when enabled & query seems live-info oriented
            var liveSearchContext = ""
            var citations = ""
            if (emotionalSettings.webSearchInChat && shouldAugmentWithWebSearch(cleanedPrompt)) {
                val fetch = if (shouldSpeak) {
                    kotlinx.coroutines.withTimeoutOrNull(1_800L) {
                        researchEngine.searchMultiSource(cleanedPrompt, deepMode = false)
                    }
                } else {
                    researchEngine.searchMultiSource(cleanedPrompt, deepMode = false)
                }
                if (fetch != null && (fetch.weatherSummary != null || fetch.sources.isNotEmpty())) {
                    val sb = StringBuilder("Live Web Search Context (verified retrieved snippets):\n")
                    fetch.weatherSummary?.let { sb.appendLine(it) }
                    fetch.sources.take(3).forEach { src ->
                        sb.appendLine("- [${src.provider}] ${src.title} (${src.url}): ${src.snippet}")
                    }
                    liveSearchContext = sb.toString()
                    citations = fetch.sources.take(3).joinToString("\n") { "${it.title} • ${it.url}" }
                }
            }

            val memories = if (emotionalSettings.longTermMemoryEnabled) repository.getTopMemories(15) else emptyList()
            val routing = runtime.resolveEffectiveRouting(emotionalSettings)
            val customGeminiKey = routing.customGeminiKey
            val activeApiSlot = routing.externalOverrideSlot ?: routing.customGeminiSlot
            val botFileCtx = if (routing.isGeminiPaused && botFileManager.getActiveFile()?.isExternalApiConfig() == true) {
                ""
            } else {
                botFileManager.getActiveKnowledgeContext()
            }
            val combinedContext = listOf(liveSearchContext, botFileCtx).filter { it.isNotBlank() }.joinToString("\n\n")
            val finalReply = StringBuilder()

            // Instant pipelined voice: start speaking first opening phrase immediately while later text streams!
            val cartesiaKey = com.example.voice.resolveCartesiaApiKey(
                credentialStore.getSecret(SecureCredentialStore.KEY_CARTESIA_API_KEY)
            )
            val elevenLabsKey = com.example.voice.resolveElevenLabsApiKey(
                credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_API_KEY)
            )
            val elevenLabsBackupKey = credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_CLONE_API_KEY).trim()
            val elevenLabsExtraKeys = savedExtraElevenLabsKeys()
            val maya1Key = credentialStore.getSecret(SecureCredentialStore.KEY_MAYA1_API_KEY)
            voiceManager.updateVoiceApiKeys(
                elevenLabsApiKey = elevenLabsKey,
                elevenLabsBackupApiKey = elevenLabsBackupKey,
                elevenLabsExtraKeys = elevenLabsExtraKeys,
                cartesiaApiKey = cartesiaKey,
                maya1ApiKey = maya1Key,
                customGeminiApiKey = customGeminiKey
            )
            val activeClone = activeClonedVoice.value
            val usePipelinedGeminiSpeech = shouldSpeak && settings.value.voiceOutputEnabled && !routing.isGeminiPaused
            val sentenceStreamer = if (usePipelinedGeminiSpeech) com.example.voice.VoiceSentenceStreamer() else null
            val hasMoreQueuedTurns = synchronized(pendingTurnQueue) { pendingTurnQueue.isNotEmpty() }

            fun ensurePipelineStarted() {
                if (!pipelineStarted && usePipelinedGeminiSpeech) {
                    pipelineStarted = true
                    voiceManager.beginStreamedReply(
                        settings = emotionalSettings,
                        activeClonedVoice = activeClone,
                        customGeminiApiKey = customGeminiKey,
                        interruptCurrent = !turn.userMessageAlreadySaved && !voiceManager.isActivelySpeakingOrQueued(),
                        onDone = {
                            val stillQueued = synchronized(pendingTurnQueue) { pendingTurnQueue.isNotEmpty() }
                            if (!stillQueued && settings.value.continuousConversation && settings.value.autoListening) {
                                ensureHandsFreeActive()
                            }
                        }
                    )
                }
            }

            val speakerContext = buildString {
                if (emotionalSettings.voiceRecognitionEnabled) {
                    (liveVerification ?: lastSpeakerVerification.value)?.toAiContextNote()
                        ?.takeIf { it.isNotBlank() }
                        ?.let { appendLine(it) }
                }
                if (gate.contextNote.isNotBlank()) {
                    appendLine(gate.contextNote)
                }
            }.trim()
            val turnIntroDelivered = introDelivered || priorMessages.any { it.role == "assistant" }

            aiEngine.streamChat(
                userMessage = cleanedPrompt,
                history = priorMessages,
                settings = emotionalSettings,
                memories = memories,
                extraContext = combinedContext,
                customApiKey = customGeminiKey,
                activeApiSlot = activeApiSlot,
                voiceFastMode = shouldSpeak,
                speakerContext = speakerContext,
                introDelivered = turnIntroDelivered
            ).collect { accumulated ->
                finalReply.clear()
                finalReply.append(accumulated)
                _chatUiState.value = ChatUiState.Streaming(accumulated)
                if (sentenceStreamer != null) {
                    val readySentences = sentenceStreamer.extractReadySentences(accumulated)
                    if (readySentences.isNotEmpty()) {
                        ensurePipelineStarted()
                        readySentences.forEach { voiceManager.enqueueStreamedSentence(it) }
                    }
                }
            }

            val fullText = finalReply.toString()
            if (fullText.isNotBlank()) {
                introDelivered = true
                runtime.triggerHappyJump(cleanedPrompt.take(28))
                repository.addMessage(
                    conversationId = convId,
                    role = "assistant",
                    content = fullText,
                    modelName = activeApiSlot?.effectiveLabel() ?: routing.statusLabel,
                    citations = citations
                )
                _chatUiState.value = ChatUiState.Idle

                if (!routing.isGeminiPaused && curSettings.longTermMemoryEnabled && curSettings.autoExtractFacts) {
                    viewModelScope.launch {
                        runCatching {
                            aiEngine.extractMemoryFactIfPresent(cleanedPrompt, curSettings)?.let { (cat, title, content) ->
                                repository.saveMemory(
                                    MemoryFactEntity(category = cat, title = title, content = content, source = "Auto-Memory")
                                )
                            }
                        }
                    }
                }

                if (sentenceStreamer != null && shouldSpeak && settings.value.voiceOutputEnabled) {
                    val tail = sentenceStreamer.flushRemaining(fullText)
                    if (tail != null) {
                        ensurePipelineStarted()
                        voiceManager.enqueueStreamedSentence(tail)
                    }
                    if (pipelineStarted) {
                        voiceManager.finishStreamedReply()
                    } else {
                        speakText(fullText) {
                            if (!hasMoreQueuedTurns && settings.value.continuousConversation && settings.value.autoListening) {
                                ensureHandsFreeActive()
                            }
                        }
                    }
                } else if (shouldSpeak && settings.value.voiceOutputEnabled) {
                    speakText(fullText) {
                        if (!hasMoreQueuedTurns && settings.value.continuousConversation && settings.value.autoListening) {
                            ensureHandsFreeActive()
                        }
                    }
                } else if (!hasMoreQueuedTurns && settings.value.autoListening) {
                    voiceManager.scheduleHandsFreeRearm(260L)
                }
            } else {
                if (pipelineStarted) voiceManager.finishStreamedReply()
                _chatUiState.value = ChatUiState.Error("TURFA received an empty response.")
                if (!hasMoreQueuedTurns && settings.value.autoListening) voiceManager.scheduleHandsFreeRearm(700L)
            }
        } catch (e: TimeoutCancellationException) {
            Log.e(TAG, "Chat timed out", e)
            if (pipelineStarted) voiceManager.finishStreamedReply()
            repository.logError("ChatTimeout", e.message ?: "Timed out")
            _chatUiState.value = ChatUiState.Error("Response timed out. Please retry.")
            if (settings.value.autoListening) voiceManager.scheduleHandsFreeRearm(800L)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (pipelineStarted) voiceManager.finishStreamedReply()
            val formatted = formatAiErrorMessage(e)
            Log.e(TAG, "Chat failed: $formatted", e)
            repository.logError("ChatError", formatted)
            _chatUiState.value = ChatUiState.Error(formatted)
            if (settings.value.autoListening) voiceManager.scheduleHandsFreeRearm(800L)
        }
    }

    private suspend fun handleVoiceTriggeredMacro(macro: MacroEntity, speakReply: Boolean) {
        val convId = _activeConversationId.value ?: repository.createConversation(
            title = "Macro: ${macro.name}",
            model = settings.value.selectedModel,
            personality = settings.value.personalityMode
        ).also { _activeConversationId.value = it }

        repository.addMessage(convId, "user", macro.voiceTrigger)
        if (macro.name.contains("Study", ignoreCase = true)) {
            settingsStore.updateSettings { it.copy(personalityMode = "Calm") }
            _navigateRequest.value = "study"
        }
        repository.recordMacroRun(macro, "Completed", "Triggered via voice/chat command")
        val reply = "ঠিক হয়ে গেছে! \"${macro.name}\" ম্যাক্রো চালু করে দিয়েছি।"
        _voiceBannerMessage.value = reply
        repository.addMessage(convId, "assistant", reply, modelName = "ARFIN Macro Engine")
        if (speakReply) speakText(reply)
    }

    private suspend fun tryHandleQuickDeviceCommand(
        prompt: String,
        speakReply: Boolean,
        verification: SpeakerVerificationResult? = null
    ): Boolean {
        val cur = settings.value
        val activeVer = verification ?: lastSpeakerVerification.value
        if (cur.voiceRecognitionEnabled &&
            cur.blockUnknownVoiceActions &&
            activeVer != null &&
            activeVer.status == SpeakerVerificationStatus.UNKNOWN_SPEAKER &&
            looksLikeDeviceActionCommand(prompt)
        ) {
            val warn = "⚠ অপরিচিত কণ্ঠ শনাক্ত হয়েছে (${activeVer.confidencePercent}% মিল)। নিরাপত্তার জন্য ফোনের কমান্ডটি ব্লক করা হলো — মালিকের কণ্ঠ দিয়ে আবার বলো।"
            _voiceBannerMessage.value = warn
            recordCommandTurn(prompt, warn, speakReply)
            return true
        }
        val (handled, reply) = screenActionEngine.tryExecuteCommand(
            rawCommand = prompt,
            settings = cur,
            forceCheckPlanner = false,
            onStepProgress = { stepMsg ->
                _voiceBannerMessage.value = stepMsg
            }
        )
        if (!handled) return false
        val rawReply = reply.trim()
        val finalMsg = when {
            rawReply.isBlank() -> "ঠিক হয়ে গেছে, কাজটি করে দিয়েছি!"
            rawReply.contains("ঠিক") || rawReply.contains("হয়ে গেছে") || rawReply.contains("করে দিয়েছি") || rawReply.contains("done", ignoreCase = true) -> rawReply
            else -> "ঠিক হয়ে গেছে! $rawReply"
        }
        _voiceBannerMessage.value = finalMsg
        recordCommandTurn(prompt, finalMsg, speakReply)
        return true
    }

    private fun looksLikeDeviceActionCommand(prompt: String): Boolean {
        val lower = prompt.lowercase()
        return listOf(
            "open ", "launch ", "call", "dial", "sms", "message", "whatsapp",
            "torch", "flashlight", "wifi", "bluetooth", "volume", "brightness",
            "alarm", "timer", "settings", "youtube", "খোল", "কল", "মেসেজ",
            "লাইট", "টর্চ", "অ্যালার্ম", "টাইমার", "সাউন্ড", "ভলিউম", "ব্রাইটনেস"
        ).any { it in lower }
    }

    private suspend fun recordCommandTurn(userPrompt: String, assistantReply: String, speakReply: Boolean) {
        val convId = _activeConversationId.value ?: repository.createConversation(
            title = userPrompt.take(32),
            model = settings.value.selectedModel,
            personality = settings.value.personalityMode
        ).also { _activeConversationId.value = it }
        repository.addMessage(convId, "user", userPrompt)
        repository.addMessage(convId, "assistant", assistantReply, modelName = "ARFIN Device Control")
        if (speakReply) speakText(assistantReply)
    }

    private fun shouldAugmentWithWebSearch(prompt: String): Boolean {
        val lower = prompt.lowercase()
        return listOf("weather", "news", "latest", "today", "score", "price", "current", "2025", "2026", "who won")
            .any { it in lower }
    }

    fun startVoiceInteraction(forceVoiceNoteRecorder: Boolean = false) {
        val cur = settings.value
        val customGeminiKey = credentialStore.getSecret(SecureCredentialStore.KEY_CUSTOM_GEMINI_API_KEY)
        _voiceBannerMessage.value = null
        if (voiceManager.voiceState.value == com.example.voice.VoiceState.SLEEPING) {
            voiceManager.wakeUp(speakGreeting = false)
        }
        // If already recording speech, tapping mic immediately stops & sends it to Gemini!
        if (voiceManager.isFallbackRecording.value) {
            submitCurrentVoiceInput()
            return
        }
        if (!forceVoiceNoteRecorder && cur.autoListening && !voiceManager.handsFreeEnabled.value) {
            ensureHandsFreeActive()
            return
        }
        voiceManager.startListening(
            settings = cur,
            forceAudioRecorderFallback = forceVoiceNoteRecorder,
            customGeminiApiKey = customGeminiKey,
            onResult = { transcript, avgRms ->
                _voiceBannerMessage.value = "শুনেছি: \"$transcript\""
                sendChatMessage(transcript, speakReply = true, voiceRmsDb = avgRms)
            },
            onError = { err ->
                _voiceBannerMessage.value = err
            },
            onWavCaptured = { wavBytes ->
                verifyCapturedUtteranceAsync(wavBytes)
            }
        )
    }

    fun submitCurrentVoiceInput() {
        _voiceBannerMessage.value = null
        voiceManager.stopListening(cancelRecording = false)
    }

    fun resumeAutoVoice() {
        viewModelScope.launch {
            settingsStore.updateSettings { it.copy(autoListening = true) }
        }
        ensureHandsFreeActive()
    }

    fun stopVoiceInteraction() {
        viewModelScope.launch {
            settingsStore.updateSettings { it.copy(autoListening = false) }
        }
        voiceManager.disableHandsFreeLoop("activity")
        voiceManager.disableHandsFreeLoop("overlay")
        voiceManager.stopListening(cancelRecording = true)
        voiceManager.stopSpeaking()
        _voiceBannerMessage.value = "ভয়েস সিস্টেম বন্ধ করা হয়েছে।"
    }

    fun toggleBackgroundVoiceService(enable: Boolean) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            if (enable) {
                val started = ArfinVoiceService.start(app, settings.value.wakeWord)
                if (started) {
                    settingsStore.updateSettings { it.copy(backgroundListening = true) }
                } else {
                    settingsStore.updateSettings { it.copy(backgroundListening = false) }
                    _voiceBannerMessage.value = "ব্যাকগ্রাউন্ড ভয়েস চালু করতে মাইক্রোফোন পারমিশন (RECORD_AUDIO) Allow করো।"
                }
            } else {
                settingsStore.updateSettings { it.copy(backgroundListening = false) }
                ArfinVoiceService.stop(app)
            }
        }
    }

    @Volatile private var cachedVoiceSettingsOverride: com.example.data.local.ArfinSettings? = null

    private fun savedExtraElevenLabsKeys(): List<String> =
        credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_EXTRA_KEYS)
            .split('\n', ',')
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

    fun hasAnySavedVoiceoverApiKey(): Boolean {
        val keys = listOf(
            credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_API_KEY),
            credentialStore.getSecret(SecureCredentialStore.KEY_CARTESIA_API_KEY),
            credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_CLONE_API_KEY),
            credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_EXTRA_KEYS),
            credentialStore.getSecret(SecureCredentialStore.KEY_MAYA1_API_KEY),
            settings.value.maya1BackendUrl
        )
        return keys.any { it.isNotBlank() }
    }

    fun getSavedVoiceoverApiKeySlots(count: Int = 5): List<String> {
        val saved = buildList {
            add(credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_API_KEY))
            add(credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_CLONE_API_KEY))
            addAll(savedExtraElevenLabsKeys())
            add(credentialStore.getSecret(SecureCredentialStore.KEY_CARTESIA_API_KEY))
            add(settings.value.maya1BackendUrl)
            add(credentialStore.getSecret(SecureCredentialStore.KEY_MAYA1_API_KEY))
        }.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        return List(count) { idx -> saved.getOrElse(idx) { "" } }
    }

    fun saveVoiceoverApiKeys(rawInputs: List<String>): com.example.core.RoutedApiKeys {
        val routed = com.example.core.SmartApiKeyRouter.routeVoiceoverApiKeys(rawInputs)
        if (routed.hasAnyVoiceoverConfigured) {
            saveOnboardingApiKeys(
                geminiKey = "", // Never overwrite Gemini key from the voiceover setup screen
                elevenLabsKey = routed.elevenLabsPrimaryKey,
                cartesiaKey = routed.cartesiaKey,
                elevenLabsBackupKey = routed.elevenLabsBackupKey,
                elevenLabsExtraKeys = routed.elevenLabsExtraKeys,
                maya1Url = routed.maya1Url,
                maya1Key = routed.maya1BearerToken
            )
        }
        return routed
    }

    fun hasAnySavedApiKey(): Boolean =
        hasAnySavedVoiceoverApiKey() ||
            credentialStore.getSecret(SecureCredentialStore.KEY_CUSTOM_GEMINI_API_KEY).isNotBlank()

    fun getSavedApiKeySlots(count: Int = 5): List<String> =
        getSavedVoiceoverApiKeySlots(count)

    fun saveAutoDetectedApiKeys(rawInputs: List<String>): com.example.core.RoutedApiKeys {
        val routed = com.example.core.SmartApiKeyRouter.routeApiKeys(rawInputs)
        if (routed.hasAnyConfigured) {
            saveOnboardingApiKeys(
                geminiKey = routed.geminiKey,
                elevenLabsKey = routed.elevenLabsPrimaryKey,
                cartesiaKey = routed.cartesiaKey,
                elevenLabsBackupKey = routed.elevenLabsBackupKey,
                elevenLabsExtraKeys = routed.elevenLabsExtraKeys,
                maya1Url = routed.maya1Url,
                maya1Key = routed.maya1BearerToken
            )
        }
        return routed
    }

    fun speakText(text: String, onDone: (() -> Unit)? = null) {
        val cur = cachedVoiceSettingsOverride ?: settings.value
        val activeClone = activeClonedVoice.value
        val cartesiaKey = com.example.voice.resolveCartesiaApiKey(
            credentialStore.getSecret(SecureCredentialStore.KEY_CARTESIA_API_KEY)
        )
        val elevenLabsKey = com.example.voice.resolveElevenLabsApiKey(
            credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_API_KEY)
        )
        val elevenLabsBackupKey = credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_CLONE_API_KEY).trim()
        val elevenLabsExtraKeys = savedExtraElevenLabsKeys()
        val customGeminiKey = credentialStore.getSecret(SecureCredentialStore.KEY_CUSTOM_GEMINI_API_KEY)
        val maya1Key = credentialStore.getSecret(SecureCredentialStore.KEY_MAYA1_API_KEY)
        voiceManager.speak(
            text = text,
            settings = cur,
            activeClonedVoice = activeClone,
            elevenLabsApiKey = elevenLabsKey,
            elevenLabsBackupApiKey = elevenLabsBackupKey,
            elevenLabsExtraKeys = elevenLabsExtraKeys,
            customGeminiApiKey = customGeminiKey,
            maya1ApiKey = maya1Key,
            cartesiaApiKey = cartesiaKey,
            onDone = onDone
        )
    }

    suspend fun speakTextAndWait(text: String, timeoutMs: Long = 12_000L) {
        val cur = settings.value
        if (!cur.voiceOutputEnabled || text.isBlank()) return
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
                speakText(text) {
                    if (cont.isActive) cont.resume(Unit) {}
                }
            }
        }
    }

    fun getSavedChatGptSlot(): com.example.core.ApiSlotConfig? =
        apiSlotManager.getSlot(com.example.core.ApiSlotManager.SLOT_2)
            ?.takeIf { it.type == com.example.core.ApiSlotType.OPENAI_COMPAT }

    fun activateChatGpt(apiKey: String, modelName: String = "gpt-4o-mini") {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) return
        val slot = com.example.core.ApiSlotConfig(
            id = com.example.core.ApiSlotManager.SLOT_2,
            displayTitle = "ChatGPT (OpenAI)",
            name = "ChatGPT",
            type = com.example.core.ApiSlotType.OPENAI_COMPAT,
            endpointUrl = "https://api.openai.com/v1",
            apiKey = cleanKey,
            modelName = modelName.trim().ifBlank { "gpt-4o-mini" }
        )
        apiSlotManager.saveSlot(slot)
        selectActiveApiSlot(com.example.core.ApiSlotManager.SLOT_2)
    }

    fun deactivateChatGpt() {
        activateDefaultCloud()
    }

    fun saveOnboardingApiKeys(
        geminiKey: String,
        elevenLabsKey: String,
        cartesiaKey: String,
        elevenLabsBackupKey: String,
        maya1Url: String,
        maya1Key: String,
        elevenLabsExtraKeys: List<String> = emptyList()
    ) {
        val g = geminiKey.trim()
        val el1 = elevenLabsKey.trim()
        val car = cartesiaKey.trim()
        val el2 = elevenLabsBackupKey.trim()
        val extras = elevenLabsExtraKeys.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val mUrl = maya1Url.trim()
        val mKey = maya1Key.trim()

        if (g.isNotBlank()) credentialStore.putSecret(SecureCredentialStore.KEY_CUSTOM_GEMINI_API_KEY, g)
        if (el1.isNotBlank()) credentialStore.putSecret(SecureCredentialStore.KEY_ELEVENLABS_API_KEY, el1)
        if (car.isNotBlank()) credentialStore.putSecret(SecureCredentialStore.KEY_CARTESIA_API_KEY, car)
        if (el2.isNotBlank()) credentialStore.putSecret(SecureCredentialStore.KEY_ELEVENLABS_CLONE_API_KEY, el2)
        if (extras.isNotEmpty()) {
            credentialStore.putSecret(SecureCredentialStore.KEY_ELEVENLABS_EXTRA_KEYS, extras.joinToString("\n"))
        }
        if (mKey.isNotBlank()) credentialStore.putSecret(SecureCredentialStore.KEY_MAYA1_API_KEY, mKey)
        if (mUrl.isNotBlank()) voiceManager.maya1Client.syncConfiguredState(mUrl)

        voiceManager.resetProviderCooldowns()
        voiceManager.updateVoiceApiKeys(
            elevenLabsApiKey = el1.ifBlank { credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_API_KEY) },
            elevenLabsBackupApiKey = el2.ifBlank { credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_CLONE_API_KEY) },
            elevenLabsExtraKeys = extras.ifEmpty { savedExtraElevenLabsKeys() },
            cartesiaApiKey = car.ifBlank { credentialStore.getSecret(SecureCredentialStore.KEY_CARTESIA_API_KEY) },
            maya1ApiKey = mKey.ifBlank { credentialStore.getSecret(SecureCredentialStore.KEY_MAYA1_API_KEY) },
            customGeminiApiKey = g.ifBlank { credentialStore.getSecret(SecureCredentialStore.KEY_CUSTOM_GEMINI_API_KEY) }
        )

        val preferredEngine = when {
            el1.isNotBlank() || el2.isNotBlank() || extras.isNotEmpty() -> "ElevenLabs"
            car.isNotBlank() -> "Cartesia"
            mUrl.isNotBlank() -> "Maya-1 Voice"
            else -> "Gemini Natural"
        }

        val immediateSettings = settings.value.copy(
            voiceEngine = preferredEngine,
            voiceOutputEnabled = true,
            autoSpeakReplies = true,
            clonedVoiceEnabled = false,
            maya1BackendUrl = if (mUrl.isNotBlank()) mUrl else settings.value.maya1BackendUrl
        )
        cachedVoiceSettingsOverride = immediateSettings
        voiceManager.applyVoiceSettings(immediateSettings)

        viewModelScope.launch {
            settingsStore.updateSettings { cur ->
                cur.copy(
                    voiceEngine = preferredEngine,
                    voiceOutputEnabled = true,
                    autoSpeakReplies = true,
                    clonedVoiceEnabled = false,
                    maya1BackendUrl = if (mUrl.isNotBlank()) mUrl else cur.maya1BackendUrl
                )
            }
            cachedVoiceSettingsOverride = null
        }
    }

    fun previewVoice() {
        val cur = settings.value
        val sample = when (cur.voiceLanguage) {
            "bn-BD" -> "হ্যালো বন্ধু! আমি ${cur.assistantName}। বলো, তোমার কী খবর? আমি এখন তোমার সাথে বাংলায় কথা বলতে পুরোপুরি প্রস্তুত!"
            "hi-IN" -> "नमस्ते! मैं ${cur.assistantName} हूँ, आपका व्यक्तिगत बुद्धिमान एआई सहायक।"
            else -> "Hello! I am ${cur.assistantName}, your personal intelligent AI assistant. All systems are online."
        }
        speakText(sample)
    }

    fun importAndCloneVoice(uri: Uri, voiceName: String) {
        val cleanName = voiceName.trim().ifBlank { "Custom Cloned Voice" }
        viewModelScope.launch {
            _voiceCloneBusy.value = true
            _voiceCloneStatus.value = "Importing audio & analyzing voice characteristics..."
            try {
                val sampleFile = voiceCloneEngine.copyAudioUriToPrivateFile(uri, cleanName)
                finalizeClonedVoiceFromFile(sampleFile, cleanName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Voice clone import failed", e)
                _voiceCloneStatus.value = "Voice import failed: ${e.message}"
            } finally {
                _voiceCloneBusy.value = false
            }
        }
    }

    fun startVoiceCloneRecording(voiceName: String) {
        val cleanName = voiceName.trim().ifBlank { "My Recorded Voice" }
        try {
            voiceManager.stopSpeaking()
            voiceCloneEngine.startRecordingSample(cleanName)
            _isRecordingCloneSample.value = true
            _voiceCloneStatus.value = "Recording sample... Speak naturally for 5–15 seconds, then tap Stop."
        } catch (e: Exception) {
            _isRecordingCloneSample.value = false
            _voiceCloneStatus.value = "Could not start recording: ${e.message}"
        }
    }

    fun stopAndSaveVoiceCloneRecording(voiceName: String) {
        val cleanName = voiceName.trim().ifBlank { "My Recorded Voice" }
        val file = voiceCloneEngine.stopRecordingSample()
        _isRecordingCloneSample.value = false
        if (file == null) {
            _voiceCloneStatus.value = "No audio captured. Please record for at least 3 seconds."
            return
        }
        viewModelScope.launch {
            _voiceCloneBusy.value = true
            _voiceCloneStatus.value = "Analyzing recorded vocal pitch & timbre..."
            try {
                finalizeClonedVoiceFromFile(file, cleanName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Voice clone recording save failed", e)
                _voiceCloneStatus.value = "Failed to save recorded voice: ${e.message}"
            } finally {
                _voiceCloneBusy.value = false
            }
        }
    }

    private suspend fun finalizeClonedVoiceFromFile(sampleFile: File, cleanName: String) {
        val analysis = voiceCloneEngine.analyzeAudioSample(sampleFile)
        val cartesiaKey = com.example.voice.resolveCartesiaApiKey(
            credentialStore.getSecret(SecureCredentialStore.KEY_CARTESIA_API_KEY)
        )
        val elKey = com.example.voice.resolveElevenLabsCloneApiKey(
            storedCloneKey = credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_CLONE_API_KEY),
            storedPrimaryKey = credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_API_KEY)
        )
        var remoteVoiceId = ""
        var engineType = "Local Acoustic Profile"
        var note = "Acoustic profile calibrated (${analysis.estimatedPitchHz.toInt()} Hz). Add Cartesia or ElevenLabs API Key in Settings for neural timbre cloning."

        // 1. Try Cartesia Neural Cloning first if Cartesia key is present
        if (cartesiaKey.isNotBlank()) {
            _voiceCloneStatus.value = "Uploading sample to Cartesia Sonic-3 Voice Cloning..."
            val cloneRes = runCatching {
                voiceCloneEngine.cloneVoiceWithCartesia(cartesiaKey, cleanName, sampleFile)
            }
            if (cloneRes.isSuccess) {
                remoteVoiceId = cloneRes.getOrThrow()
                engineType = "Cartesia Neural Clone"
                note = "Neural voice \"$cleanName\" cloned successfully via Cartesia Sonic-3 (ID: ${remoteVoiceId.take(8)}...)."
            } else {
                Log.w(TAG, "Cartesia clone failed, checking ElevenLabs", cloneRes.exceptionOrNull())
            }
        }

        // 2. Fall back to or try ElevenLabs if Cartesia wasn't used or failed
        if (remoteVoiceId.isBlank() && elKey.isNotBlank()) {
            _voiceCloneStatus.value = "Uploading sample to ElevenLabs Neural Voice Cloning..."
            val cloneRes = runCatching {
                voiceCloneEngine.cloneVoiceWithElevenLabs(elKey, cleanName, sampleFile)
            }
            if (cloneRes.isSuccess) {
                remoteVoiceId = cloneRes.getOrThrow()
                engineType = "ElevenLabs Neural Clone"
                note = "Neural voice \"$cleanName\" cloned successfully via ElevenLabs (ID: ${remoteVoiceId.take(8)}...)."
            } else {
                note = "Neural voice upload failed (${cloneRes.exceptionOrNull()?.message}); saved as Local Acoustic Profile (${analysis.estimatedPitchHz.toInt()} Hz)."
            }
        }

        val entity = ClonedVoiceEntity(
            name = cleanName,
            sampleFilePath = sampleFile.absolutePath,
            remoteVoiceId = remoteVoiceId,
            engineType = engineType,
            estimatedPitchHz = analysis.estimatedPitchHz,
            pitchMultiplier = analysis.pitchMultiplier,
            rateMultiplier = analysis.rateMultiplier,
            recommendedGeminiVoice = analysis.recommendedGeminiVoice,
            durationSec = analysis.durationSec,
            isActive = true
        )
        val id = repository.saveAndActivateClonedVoice(entity)
        settingsStore.updateSettings {
            it.copy(
                clonedVoiceEnabled = true,
                activeClonedVoiceId = id,
                voiceEngine = if (engineType.contains("Cartesia")) "Cartesia" else "ElevenLabs"
            )
        }
        _voiceCloneStatus.value = note
    }

    fun activateClonedVoice(voice: ClonedVoiceEntity) {
        viewModelScope.launch {
            repository.activateClonedVoice(voice.id)
            settingsStore.updateSettings {
                it.copy(
                    clonedVoiceEnabled = true,
                    activeClonedVoiceId = voice.id,
                    voiceEngine = if (voice.engineType.contains("Cartesia")) "Cartesia" else "ElevenLabs"
                )
            }
            _voiceCloneStatus.value = "Activated cloned voice: ${voice.name} (${voice.engineType})"
        }
    }

    fun setClonedVoiceEnabled(enabled: Boolean) {
        viewModelScope.launch {
            if (!enabled) {
                repository.deactivateAllClonedVoices()
            } else if (activeClonedVoice.value == null) {
                clonedVoices.value.firstOrNull()?.let { repository.activateClonedVoice(it.id) }
            }
            settingsStore.updateSettings {
                it.copy(
                    clonedVoiceEnabled = enabled,
                    voiceEngine = if (enabled) "ElevenLabs" else "Cartesia"
                )
            }
        }
    }

    fun playClonedVoiceSample(voice: ClonedVoiceEntity) {
        voiceManager.playSampleFile(File(voice.sampleFilePath))
    }

    fun testClonedVoicePhrase(phrase: String, voice: ClonedVoiceEntity? = activeClonedVoice.value) {
        val text = phrase.trim().ifBlank {
            when (settings.value.voiceLanguage) {
                "bn-BD" -> "হ্যালো! আমি তুরফা। এখন আমি আপনার দেওয়া ক্লোন করা ভয়েসে কথা বলছি।"
                "hi-IN" -> "नमस्ते! मैं तुर्फा हूँ और अब मैं आपकी क्लोन की गई आवाज़ में बात कर रहा हूँ।"
                else -> "Hello! I am TURFA, speaking now with your selected voice clone profile."
            }
        }
        val cartesiaKey = com.example.voice.resolveCartesiaApiKey(
            credentialStore.getSecret(SecureCredentialStore.KEY_CARTESIA_API_KEY)
        )
        val elKey = com.example.voice.resolveElevenLabsApiKey(
            credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_API_KEY)
        )
        val customGeminiKey = credentialStore.getSecret(SecureCredentialStore.KEY_CUSTOM_GEMINI_API_KEY)
        val forcedSettings = settings.value.copy(
            clonedVoiceEnabled = true,
            voiceEngine = if (voice?.engineType?.contains("Cartesia") == true || (cartesiaKey.isNotBlank() && elKey.isBlank())) "Cartesia" else "ElevenLabs"
        )
        voiceManager.speak(
            text = text,
            settings = forcedSettings,
            activeClonedVoice = voice,
            elevenLabsApiKey = elKey,
            customGeminiApiKey = customGeminiKey,
            cartesiaApiKey = cartesiaKey
        )
    }

    fun deleteClonedVoice(voice: ClonedVoiceEntity) {
        viewModelScope.launch {
            runCatching { File(voice.sampleFilePath).delete() }
            repository.deleteClonedVoice(voice.id)
            if (settings.value.activeClonedVoiceId == voice.id) {
                settingsStore.updateSettings {
                    it.copy(
                        clonedVoiceEnabled = false,
                        activeClonedVoiceId = -1L,
                        voiceEngine = "Cartesia"
                    )
                }
            }
            _voiceCloneStatus.value = "Deleted voice profile \"${voice.name}\"."
        }
    }

    fun saveElevenLabsKey(key: String) {
        val clean = key.trim()
        credentialStore.putSecret(SecureCredentialStore.KEY_ELEVENLABS_API_KEY, clean)
        val effective = com.example.voice.resolveElevenLabsApiKey(clean)
        if (effective.isNotBlank()) {
            viewModelScope.launch {
                settingsStore.updateSettings { it.copy(voiceEngine = "ElevenLabs", clonedVoiceEnabled = false) }
            }
            _voiceCloneStatus.value = "ElevenLabs API Key সেভ হয়েছে এবং সরাসরি চালু করা হয়েছে।"
            _elevenLabsStatus.value = "API Key সেভ হয়েছে — কানেক্ট টেস্ট করতে পারেন।"
        } else {
            _voiceCloneStatus.value = "ElevenLabs API Key cleared."
            _elevenLabsStatus.value = "ElevenLabs API Key সেট করা হয়নি।"
        }
    }

    fun saveElevenLabsCloneKey(key: String) {
        val clean = key.trim()
        credentialStore.putSecret(SecureCredentialStore.KEY_ELEVENLABS_CLONE_API_KEY, clean)
        _voiceCloneStatus.value = if (clean.isNotBlank()) {
            "ElevenLabs Clone API Key এনক্রিপ্ট করে সেভ করা হয়েছে।"
        } else {
            "ElevenLabs Clone API Key cleared (primary key fallback active)."
        }
    }

    fun saveCartesiaCloneKey(key: String) {
        val clean = key.trim()
        credentialStore.putSecret(SecureCredentialStore.KEY_CARTESIA_API_KEY, clean)
        _voiceCloneStatus.value = if (clean.isNotBlank()) {
            "Cartesia API Key এনক্রিপ্ট করে সেভ করা হয়েছে (Sonic-3 Voice Cloning Active)।"
        } else {
            "Cartesia API Key মুছে ফেলা হয়েছে।"
        }
    }

    fun connectAndTestElevenLabs(apiKeyInput: String = "") {
        val cleanInput = apiKeyInput.trim()
        if (cleanInput.isNotBlank()) {
            credentialStore.putSecret(SecureCredentialStore.KEY_ELEVENLABS_API_KEY, cleanInput)
        }
        val effectiveKey = com.example.voice.resolveElevenLabsApiKey(
            cleanInput.ifBlank { credentialStore.getSecret(SecureCredentialStore.KEY_ELEVENLABS_API_KEY) }
        )
        if (effectiveKey.isBlank()) {
            _elevenLabsStatus.value = "প্রথমে ElevenLabs API Key দিন (বা AI Studio Secrets প্যানেলে ELEVENLABS_API_KEY যোগ করুন)।"
            return
        }
        viewModelScope.launch {
            _elevenLabsConnecting.value = true
            _elevenLabsStatus.value = "ElevenLabs সার্ভারে কানেক্ট করা হচ্ছে..."
            try {
                val voices = voiceCloneEngine.verifyAndFetchElevenLabsVoices(effectiveKey)
                _elevenLabsVoices.value = voices
                val currentVoiceId = settings.value.elevenLabsVoiceId
                val isFemaleEl: (com.example.voice.ElevenLabsVoiceOption) -> Boolean = { v ->
                    v.gender.equals("female", ignoreCase = true) ||
                        v.name.lowercase().let { n ->
                            listOf("rachel", "sarah", "aria", "bella", "charlotte", "lily", "emily", "jessica", "laura", "alice", "female", "woman", "lady").any { it in n }
                        }
                }
                val chosenVoice = voices.firstOrNull { it.voiceId == currentVoiceId && isFemaleEl(it) }
                    ?: voices.firstOrNull { isFemaleEl(it) }
                    ?: voices.firstOrNull { it.voiceId == currentVoiceId }
                    ?: voices.firstOrNull()
                settingsStore.updateSettings {
                    it.copy(
                        voiceEngine = "ElevenLabs",
                        clonedVoiceEnabled = false,
                        elevenLabsVoiceId = chosenVoice?.voiceId ?: it.elevenLabsVoiceId
                    )
                }
                val chosenLabel = chosenVoice?.name ?: "Default Voice"
                _elevenLabsStatus.value = "✓ Connected • ${voices.size}টি ভয়েস পাওয়া গেছে ($chosenLabel)"
                speakText("হ্যালো! আমি এখন সরাসরি ইলেভেনল্যাবসের সাথে যুক্ত হয়ে কথা বলছি।")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _elevenLabsStatus.value = "সংযোগ ব্যর্থ: ${e.message}"
            } finally {
                _elevenLabsConnecting.value = false
            }
        }
    }

    fun selectElevenLabsVoice(voiceId: String, voiceName: String) {
        viewModelScope.launch {
            settingsStore.updateSettings {
                it.copy(
                    voiceEngine = "ElevenLabs",
                    clonedVoiceEnabled = false,
                    elevenLabsVoiceId = voiceId
                )
            }
            _elevenLabsStatus.value = "✓ Selected ElevenLabs Voice: $voiceName"
        }
    }

    fun saveCartesiaKey(key: String) {
        val clean = key.trim()
        credentialStore.putSecret(SecureCredentialStore.KEY_CARTESIA_API_KEY, clean)
        val effective = com.example.voice.resolveCartesiaApiKey(clean)
        if (effective.isNotBlank()) {
            viewModelScope.launch {
                settingsStore.updateSettings { it.copy(voiceEngine = "Cartesia", clonedVoiceEnabled = false) }
            }
            _cartesiaStatus.value = "API Key সেভ হয়েছে — কানেক্ট টেস্ট করতে পারেন।"
        } else {
            _cartesiaStatus.value = "Cartesia API Key সেট করা হয়নি।"
        }
    }

    fun connectAndTestCartesia(apiKeyInput: String = "") {
        val cleanInput = apiKeyInput.trim()
        if (cleanInput.isNotBlank()) {
            credentialStore.putSecret(SecureCredentialStore.KEY_CARTESIA_API_KEY, cleanInput)
        }
        val effectiveKey = com.example.voice.resolveCartesiaApiKey(
            cleanInput.ifBlank { credentialStore.getSecret(SecureCredentialStore.KEY_CARTESIA_API_KEY) }
        )
        if (effectiveKey.isBlank()) {
            _cartesiaStatus.value = "প্রথমে Cartesia API Key দিন (বা AI Studio Secrets প্যানেলে CARTESIA_API_KEY যোগ করুন)।"
            return
        }
        viewModelScope.launch {
            _cartesiaConnecting.value = true
            _cartesiaStatus.value = "Cartesia সার্ভারে কানেক্ট করা হচ্ছে..."
            try {
                val voices = voiceCloneEngine.verifyAndFetchCartesiaVoices(effectiveKey)
                _cartesiaVoices.value = voices
                val currentVoiceId = settings.value.cartesiaVoiceId
                val isFemaleCar: (com.example.voice.CartesiaVoiceOption) -> Boolean = { v ->
                    v.gender.equals("feminine", ignoreCase = true) ||
                        v.gender.equals("female", ignoreCase = true) ||
                        v.name.lowercase().let { n ->
                            listOf("lady", "woman", "female", "girl", "jacqueline", "skylar", "maya", "sarah", "priya", "ananya", "kavya", "isha", "rachel", "maria", "claire").any { it in n }
                        }
                }
                val chosenVoice = voices.firstOrNull { it.voiceId == currentVoiceId && isFemaleCar(it) }
                    ?: voices.firstOrNull { v -> isFemaleCar(v) && v.language.startsWith("bn", ignoreCase = true) }
                    ?: voices.firstOrNull { v -> isFemaleCar(v) && (v.language.startsWith("hi", ignoreCase = true) || v.name.contains("indian", ignoreCase = true)) }
                    ?: voices.firstOrNull { isFemaleCar(it) }
                    ?: voices.firstOrNull { it.voiceId == currentVoiceId }
                    ?: voices.firstOrNull()
                settingsStore.updateSettings {
                    it.copy(
                        voiceEngine = "Cartesia",
                        clonedVoiceEnabled = false,
                        cartesiaVoiceId = chosenVoice?.voiceId ?: it.cartesiaVoiceId
                    )
                }
                val chosenLabel = chosenVoice?.name ?: "Default Voice"
                _cartesiaStatus.value = "✓ Connected • ${voices.size}টি ভয়েস পাওয়া গেছে ($chosenLabel)"
                speakText("হ্যালো! আমি এখন সরাসরি কার্টেসিয়া ভয়েসের সাথে যুক্ত হয়ে কথা বলছি।")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _cartesiaStatus.value = "সংযোগ ব্যর্থ: ${e.message}"
            } finally {
                _cartesiaConnecting.value = false
            }
        }
    }

    fun selectCartesiaVoice(voiceId: String, voiceName: String) {
        viewModelScope.launch {
            settingsStore.updateSettings {
                it.copy(
                    voiceEngine = "Cartesia",
                    clonedVoiceEnabled = false,
                    cartesiaVoiceId = voiceId
                )
            }
            _cartesiaStatus.value = "✓ Selected Cartesia Voice: $voiceName"
        }
    }

    // AI Vision
    fun analyzeBitmap(bitmap: Bitmap, prompt: String) {
        viewModelScope.launch {
            _visionUiState.value = VisionUiState.Loading
            try {
                val memories = repository.getTopMemories(8)
                val effectivePrompt = prompt.ifBlank {
                    "Describe what you see, identify key objects, extract any visible text (OCR), and explain any visible UI or errors."
                }
                val result = aiEngine.analyzeImage(bitmap, effectivePrompt, settings.value, memories)
                _visionUiState.value = VisionUiState.Success(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val formatted = formatAiErrorMessage(e)
                Log.e(TAG, "Vision analysis failed: $formatted", e)
                repository.logError("VisionError", formatted)
                _visionUiState.value = VisionUiState.Error(formatted)
            }
        }
    }

    fun analyzeActiveScreenViaAccessibility(question: String) {
        val service = ArfinAccessibilityService.instance
        if (service == null) {
            _visionUiState.value = VisionUiState.Error("Enable TURFA Accessibility Service in Phone Control Settings to read active screen content.")
            return
        }
        val screenText = service.captureActiveScreenText()
        if (screenText.isBlank()) {
            _visionUiState.value = VisionUiState.Error("No readable UI nodes captured from the current screen.")
            return
        }
        viewModelScope.launch {
            _visionUiState.value = VisionUiState.Loading
            try {
                val prompt = """
                    Captured Android Screen UI Nodes:
                    $screenText
                    
                    User Question: ${question.ifBlank { "Explain this screen and any visible errors or next steps." }}
                """.trimIndent()
                val sb = StringBuilder()
                aiEngine.streamChat(prompt, emptyList(), settings.value, emptyList()).collect {
                    sb.clear()
                    sb.append(it)
                }
                _visionUiState.value = VisionUiState.Success(sb.toString())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val formatted = formatAiErrorMessage(e)
                Log.e(TAG, "Screen analysis failed: $formatted", e)
                _visionUiState.value = VisionUiState.Error(formatted)
            }
        }
    }

    // Deep Research
    fun runWebResearch(query: String, deepMode: Boolean) {
        if (query.isBlank()) return
        viewModelScope.launch {
            _researchUiState.value = ResearchUiState.Loading
            try {
                val fetched = researchEngine.searchMultiSource(query, deepMode)
                val sourcesBlock = buildString {
                    fetched.weatherSummary?.let { appendLine("WEATHER DATA: $it\n") }
                    if (fetched.sources.isEmpty()) {
                        appendLine("NO LIVE WEB SOURCES FOUND. Clearly label your response as unverified internal knowledge.")
                    } else {
                        fetched.sources.forEachIndexed { idx, s ->
                            appendLine("[Source ${idx + 1}] (${s.provider}) ${s.title}\nURL: ${s.url}\nSnippet: ${s.snippet}\n")
                        }
                    }
                }
                val prompt = """
                    Perform ${if (deepMode) "deep multi-source" else "concise"} research on: "$query".
                    Use the retrieved live sources below. Cite sources as [Source N].
                    Explicitly separate "Verified from Live Sources" vs "Uncertain / Needs Further Verification".
                    
                    $sourcesBlock
                """.trimIndent()
                val sb = StringBuilder()
                aiEngine.streamChat(prompt, emptyList(), settings.value, emptyList()).collect {
                    sb.clear()
                    sb.append(it)
                }
                _researchUiState.value = ResearchUiState.Success(
                    query = query,
                    synthesis = sb.toString(),
                    sources = fetched.sources,
                    weatherSummary = fetched.weatherSummary
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val formatted = formatAiErrorMessage(e)
                Log.e(TAG, "Research failed: $formatted", e)
                repository.logError("ResearchError", formatted)
                _researchUiState.value = ResearchUiState.Error(formatted)
            }
        }
    }

    fun analyzeWebsiteUrl(url: String) {
        if (url.isBlank()) return
        viewModelScope.launch {
            _researchUiState.value = ResearchUiState.Loading
            try {
                val pageSource = researchEngine.analyzeWebsite(url)
                val prompt = """
                    Analyze this fetched webpage:
                    Title: ${pageSource.title}
                    URL: ${pageSource.url}
                    Extracted Text:
                    ${pageSource.snippet}
                    
                    Provide a structured summary, key takeaways, and credibility notes.
                """.trimIndent()
                val sb = StringBuilder()
                aiEngine.streamChat(prompt, emptyList(), settings.value, emptyList()).collect {
                    sb.clear()
                    sb.append(it)
                }
                _researchUiState.value = ResearchUiState.Success(
                    query = url,
                    synthesis = sb.toString(),
                    sources = listOf(pageSource)
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val formatted = formatAiErrorMessage(e)
                Log.e(TAG, "Website analysis failed: $formatted", e)
                _researchUiState.value = ResearchUiState.Error(formatted)
            }
        }
    }

    // Image Generation (Nano Banana)
    fun generateAiImage(prompt: String, style: String, aspectRatio: String) {
        if (prompt.isBlank()) return
        viewModelScope.launch {
            _imageGenUiState.value = ImageGenUiState.Loading
            try {
                val bitmap = aiEngine.generateImage(prompt, aspectRatio, style)
                val savedFile = documentEngine.saveBitmapImage(prompt, bitmap)
                repository.insertGeneratedImage(
                    GeneratedImageEntity(
                        prompt = prompt,
                        style = style,
                        aspectRatio = aspectRatio,
                        filePath = savedFile.absolutePath
                    )
                )
                _imageGenUiState.value = ImageGenUiState.Success(bitmap, savedFile.absolutePath, prompt)
            } catch (e: TimeoutCancellationException) {
                _imageGenUiState.value = ImageGenUiState.Error("Image generation timed out after 60 seconds. Please retry.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val formatted = formatAiErrorMessage(e)
                Log.e(TAG, "Image generation failed: $formatted", e)
                repository.logError("ImageGenError", formatted)
                _imageGenUiState.value = ImageGenUiState.Error(formatted)
            }
        }
    }

    fun deleteGeneratedImage(item: GeneratedImageEntity) {
        viewModelScope.launch {
            documentEngine.deleteDocument(item.filePath)
            repository.deleteGeneratedImage(item.id)
        }
    }

    fun updateSelectedModel(model: String) {
        viewModelScope.launch { settingsStore.updateSettings { it.copy(selectedModel = model) } }
    }

    fun updateResponseLanguage(lang: String) {
        viewModelScope.launch { settingsStore.updateSettings { it.copy(defaultResponseLanguage = lang) } }
    }

    fun updateVoiceLanguage(tag: String) {
        viewModelScope.launch { settingsStore.updateSettings { it.copy(voiceLanguage = tag) } }
    }

    fun refreshLiveWeather() {
        viewModelScope.launch {
            val snap = researchEngine.fetchCurrentWeatherSnapshot("Dhaka")
            if (snap != null) {
                _weatherSnapshot.value = snap
            }
        }
    }

    fun cyclePersonalityMode() {
        val moods = listOf("Happy", "Loving", "Calm", "Annoyed", "Hurt", "Angry")
        val cur = settings.value.emotionMood
        val next = moods[(moods.indexOf(cur) + 1) % moods.size]
        val profile = ArfinEmotionEngine.profileForMood(next)
        viewModelScope.launch {
            settingsStore.updateSettings {
                it.copy(
                    emotionMood = profile.mood,
                    emotionScore = profile.score,
                    emotionReason = profile.reason
                )
            }
        }
    }

    fun setEmotionMood(mood: String) {
        val profile = ArfinEmotionEngine.profileForMood(mood)
        viewModelScope.launch {
            settingsStore.updateSettings {
                it.copy(
                    emotionMood = profile.mood,
                    emotionScore = profile.score,
                    emotionReason = profile.reason
                )
            }
        }
    }

    fun setAutoFeelingServiceEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.updateSettings { it.copy(autoFeelingServiceEnabled = enabled) }
            val app = getApplication<Application>()
            if (enabled) {
                runtime.startAutoFeelingLoop()
                com.example.service.ArfinFeelingService.start(app)
            } else {
                com.example.service.ArfinFeelingService.stop(app)
            }
        }
    }

    fun saveCustomGeminiApiKey(key: String) {
        val trimmed = key.trim()
        chatJob?.cancel()
        credentialStore.putSecret(SecureCredentialStore.KEY_CUSTOM_GEMINI_API_KEY, trimmed)
        runtime.notifyCustomGeminiKeyChanged(trimmed)
        if (trimmed.isNotBlank()) {
            viewModelScope.launch {
                settingsStore.updateSettings {
                    it.copy(
                        activeApiSlotId = com.example.core.ApiSlotManager.DEFAULT_CLOUD_ID,
                        selectedModel = "gemini-3.8-flash"
                    )
                }
            }
        }
    }

    fun activateDefaultCloud() {
        chatJob?.cancel()
        credentialStore.putSecret(SecureCredentialStore.KEY_CUSTOM_GEMINI_API_KEY, "")
        runtime.notifyCustomGeminiKeyChanged("")
        viewModelScope.launch {
            settingsStore.updateSettings {
                it.copy(
                    activeApiSlotId = com.example.core.ApiSlotManager.DEFAULT_CLOUD_ID,
                    selectedModel = "gemini-3.8-flash"
                )
            }
        }
    }

    fun selectActiveApiSlot(slotId: String) {
        chatJob?.cancel()
        viewModelScope.launch {
            settingsStore.updateSettings { it.copy(activeApiSlotId = slotId) }
        }
    }

    fun saveApiSlot(slot: com.example.core.ApiSlotConfig, setActive: Boolean = false) {
        apiSlotManager.saveSlot(slot)
        if (setActive) {
            chatJob?.cancel()
            selectActiveApiSlot(slot.id)
        }
    }

    fun clearApiSlot(slotId: String) {
        apiSlotManager.clearSlot(slotId)
        if (settings.value.activeApiSlotId == slotId) {
            selectActiveApiSlot(com.example.core.ApiSlotManager.DEFAULT_CLOUD_ID)
        }
    }

    fun getSavedCustomGeminiApiKey(): String =
        credentialStore.getSecret(SecureCredentialStore.KEY_CUSTOM_GEMINI_API_KEY).trim()

    suspend fun testGeminiApiKey(rawKey: String): Result<String> = runCatching {
        val cleaned = rawKey.trim()
        require(cleaned.isNotBlank()) { "দয়া করে আগে Google Gemini API Key বসান।" }
        aiEngine.testApiSlot(
            slot = com.example.core.ApiSlotConfig(
                id = "onboarding_gemini",
                displayTitle = "Google Gemini",
                type = com.example.core.ApiSlotType.GEMINI_KEY,
                apiKey = cleaned,
                modelName = settings.value.selectedModel.ifBlank { "gemini-3.8-flash" }
            ),
            settings = settings.value
        )
    }

    suspend fun testApiSlot(slot: com.example.core.ApiSlotConfig): Result<String> = runCatching {
        aiEngine.testApiSlot(slot, settings.value)
    }

    fun completeOnboarding() {
        viewModelScope.launch {
            settingsStore.updateSettings {
                it.copy(
                    onboardingCompleted = true,
                    setupV2Completed = true,
                    voiceOutputEnabled = true,
                    autoListening = true,
                    startupVoiceEnabled = true
                )
            }
        }
    }

    fun reopenOnboarding() {
        viewModelScope.launch {
            settingsStore.updateSettings { it.copy(onboardingCompleted = false, setupV2Completed = false) }
        }
    }

    fun setVoiceOutputEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.updateSettings { it.copy(voiceOutputEnabled = enabled) }
            if (!enabled) {
                voiceManager.stopSpeaking()
            }
        }
    }

    fun saveMaya1BackendUrl(url: String) {
        val trimmed = url.trim()
        voiceManager.maya1Client.syncConfiguredState(trimmed)
        viewModelScope.launch {
            settingsStore.updateSettings { it.copy(maya1BackendUrl = trimmed) }
        }
    }

    fun saveMaya1ApiKey(apiKey: String) {
        credentialStore.putSecret(SecureCredentialStore.KEY_MAYA1_API_KEY, apiKey.trim())
    }

    fun testMaya1Backend(
        url: String = settings.value.maya1BackendUrl,
        apiKey: String = credentialStore.getSecret(SecureCredentialStore.KEY_MAYA1_API_KEY)
    ) {
        viewModelScope.launch {
            voiceManager.maya1Client.checkHealth(url, apiKey)
        }
    }

    fun activateMaya1Voice(url: String, apiKey: String) {
        val trimmedUrl = url.trim()
        val trimmedKey = apiKey.trim()
        voiceManager.maya1Client.syncConfiguredState(trimmedUrl)
        credentialStore.putSecret(SecureCredentialStore.KEY_MAYA1_API_KEY, trimmedKey)
        viewModelScope.launch {
            settingsStore.updateSettings {
                it.copy(
                    maya1BackendUrl = trimmedUrl,
                    voiceEngine = "Maya-1 Voice",
                    clonedVoiceEnabled = false
                )
            }
        }
    }

    fun testMaya1Voice(testPhrase: String = "") {
        val phrase = testPhrase.trim().ifBlank {
            "হ্যালো! আমি মায়া-১ ভয়েস ইঞ্জিন। আপনার এপিআই সফলভাবে কানেক্ট হয়েছে।"
        }
        val forcedSettings = settings.value.copy(
            voiceEngine = "Maya-1 Voice",
            voiceOutputEnabled = true,
            clonedVoiceEnabled = false
        )
        val maya1Key = credentialStore.getSecret(SecureCredentialStore.KEY_MAYA1_API_KEY)
        voiceManager.speak(
            text = phrase,
            settings = forcedSettings,
            maya1ApiKey = maya1Key
        )
    }

    fun playStartupWelcomeVoice() {
        val cur = settings.value
        if (!cur.voiceOutputEnabled || !cur.startupVoiceEnabled) return
        speakText("আমি জেগে উঠেছি, তোমার সঙ্গে কথা বলতে প্রস্তুত।")
    }

    fun syncPreferencesToFirebaseIfSignedIn() {
        val user = com.google.firebase.Firebase.let {
            runCatching { com.google.firebase.auth.FirebaseAuth.getInstance().currentUser }.getOrNull()
        } ?: return
        val cur = settings.value
        viewModelScope.launch {
            runCatching {
                val db = com.google.firebase.firestore.FirebaseFirestore.getInstance(
                    getApplication<Application>().getString(com.example.R.string.firestore_database_id)
                )
                db.collection("users").document(user.uid)
                    .collection("preferences").document("arfin_ui")
                    .set(
                        mapOf(
                            "voiceEngine" to cur.voiceEngine,
                            "voiceOutputEnabled" to cur.voiceOutputEnabled,
                            "startupVoiceEnabled" to cur.startupVoiceEnabled,
                            "startupAnimationEnabled" to cur.startupAnimationEnabled,
                            "particleEffectsEnabled" to cur.particleEffectsEnabled,
                            "maya1BackendUrl" to cur.maya1BackendUrl,
                            "emotionMood" to cur.emotionMood,
                            "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                        ),
                        com.google.firebase.firestore.SetOptions.merge()
                    )
            }
        }
    }

    // =========================================================================
    // NUSU Feature #3: Real On-Device Speaker Recognition System
    // (Voice Enrollment, SpeakerModel, Owner Recognition, Sample Management, Verification)
    // =========================================================================

    fun clearSpeakerStatusNotice() {
        _speakerStatusNotice.value = null
    }

    private fun cloudSpeakerRepositoryOrNull(): ArfinCloudRepository? {
        val auth = runCatching { com.google.firebase.auth.FirebaseAuth.getInstance() }.getOrNull() ?: return null
        if (auth.currentUser == null) return null
        return runCatching {
            val db = com.google.firebase.firestore.FirebaseFirestore.getInstance(
                getApplication<Application>().getString(com.example.R.string.firestore_database_id)
            )
            ArfinCloudRepository(db, auth)
        }.getOrNull()
    }

    private fun verifyCapturedUtteranceAsync(wavBytes: ByteArray) {
        val cur = settings.value
        if (!cur.voiceRecognitionEnabled) return
        liveSpeakerVerifyJob?.cancel()
        liveSpeakerVerifyJob = viewModelScope.launch(Dispatchers.Default) {
            val profiles = repository.getAuthorizedVoiceProfiles()
            if (profiles.isEmpty()) {
                voiceManager.updateLastSpeakerVerification(null)
                return@launch
            }
            val result = SpeakerModel.verifyWav(
                wavBytes = wavBytes,
                profiles = profiles,
                defaultThreshold = cur.speakerVerifyThreshold
            )
            voiceManager.updateLastSpeakerVerification(result)
            if (result.matchedProfileId > 0L) {
                repository.recordVoiceVerificationHit(result.matchedProfileId, result.similarity)
            }
            if (result.status != SpeakerVerificationStatus.INSUFFICIENT_AUDIO &&
                result.status != SpeakerVerificationStatus.NO_PROFILE_ENROLLED
            ) {
                _speakerStatusNotice.value = result.messageBn
            }
        }
    }

    private fun saveSpeakerWavFile(wavBytes: ByteArray, label: String): File {
        val dir = File(getApplication<Application>().filesDir, "speaker_samples").apply { mkdirs() }
        val safe = label.lowercase().replace(Regex("[^a-z0-9]+"), "_").take(18).ifBlank { "voice" }
        val out = File(dir, "${safe}_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.wav")
        out.writeBytes(wavBytes)
        return out
    }

    fun finishSpeakerRecording() {
        voiceManager.finishSpeakerCapture()
    }

    fun cancelSpeakerRecording() {
        voiceManager.cancelSpeakerCapture()
        speakerRecordJob?.cancel()
        speakerRecordJob = null
        _isSpeakerRecording.value = false
        _speakerRmsLevel.value = 0f
    }

    fun enrollSpeakerSampleFromMic(
        profileId: Long?,
        speakerName: String,
        role: String,
        phrase: String
    ) {
        if (_isSpeakerRecording.value || _speakerBusy.value) return
        val cleanName = speakerName.trim().ifBlank { if (role == "OWNER") "Owner" else "Known Speaker" }
        val cleanRole = if (role.equals("OWNER", ignoreCase = true)) "OWNER" else "KNOWN"
        speakerRecordJob?.cancel()
        speakerRecordJob = viewModelScope.launch {
            _isSpeakerRecording.value = true
            _speakerRmsLevel.value = 0f
            _speakerStatusNotice.value = "রেকর্ড হচ্ছে... স্পষ্ট করে বলো: \"$phrase\""
            try {
                val capture = voiceManager.recordSpeakerWav(
                    maxDurationMs = 5_500L,
                    silenceWaitMs = 6_500L,
                    endOfSpeechSilenceMs = 1_050L,
                    onRmsNormalized = { _speakerRmsLevel.value = it },
                    onSpeechStarted = { _speakerStatusNotice.value = "কণ্ঠ পাওয়া যাচ্ছে... শেষ হলে নিজে থেকেই থামবে" }
                )
                _isSpeakerRecording.value = false
                _speakerRmsLevel.value = 0f
                when (capture) {
                    is PcmCaptureResult.Speech -> {
                        saveAndEnrollSpeakerWav(
                            wavBytes = capture.wavBytes,
                            profileId = profileId,
                            speakerName = cleanName,
                            role = cleanRole,
                            phrase = phrase
                        )
                    }
                    PcmCaptureResult.Silence -> {
                        _speakerStatusNotice.value = "কোনো স্পষ্ট কণ্ঠ শোনা যায়নি — মাইকের কাছে গিয়ে আরেকবার বলো।"
                    }
                    PcmCaptureResult.Cancelled -> {
                        _speakerStatusNotice.value = "রেকর্ডিং বাতিল করা হয়েছে।"
                    }
                    is PcmCaptureResult.Failed -> {
                        _speakerStatusNotice.value = capture.reason
                    }
                }
            } catch (e: CancellationException) {
                _isSpeakerRecording.value = false
                _speakerRmsLevel.value = 0f
                throw e
            }
        }
    }

    fun importSpeakerSampleFromUri(
        uri: Uri,
        profileId: Long?,
        speakerName: String,
        role: String,
        phrase: String
    ) {
        val cleanName = speakerName.trim().ifBlank { if (role == "OWNER") "Owner" else "Known Speaker" }
        val cleanRole = if (role.equals("OWNER", ignoreCase = true)) "OWNER" else "KNOWN"
        viewModelScope.launch {
            _speakerBusy.value = true
            try {
                val bytes = withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openInputStream(uri)?.use { it.readBytes() }
                }
                if (bytes == null || bytes.isEmpty()) {
                    _speakerStatusNotice.value = "অডিও ফাইল পড়া যায়নি।"
                    return@launch
                }
                if (!com.example.voice.isWavContainer(bytes)) {
                    _speakerStatusNotice.value = "ইমপোর্টের জন্য PCM WAV (.wav) ফাইল ব্যবহার করো অথবা সরাসরি মাইকে রেকর্ড করো।"
                    return@launch
                }
                saveAndEnrollSpeakerWav(
                    wavBytes = bytes,
                    profileId = profileId,
                    speakerName = cleanName,
                    role = cleanRole,
                    phrase = phrase.ifBlank { "Imported WAV sample" }
                )
            } finally {
                _speakerBusy.value = false
            }
        }
    }

    private suspend fun saveAndEnrollSpeakerWav(
        wavBytes: ByteArray,
        profileId: Long?,
        speakerName: String,
        role: String,
        phrase: String
    ) {
        _speakerBusy.value = true
        try {
            val features = withContext(Dispatchers.Default) {
                SpeakerModel.analyzeWavBytes(wavBytes)
            }
            if (features == null) {
                _speakerStatusNotice.value = "অডিওতে পর্যাপ্ত স্পষ্ট কথা পাওয়া যায়নি (কমপক্ষে ০.৫ সেকেন্ড কথা বলো)।"
                return
            }
            val savedFile = withContext(Dispatchers.IO) {
                saveSpeakerWavFile(wavBytes, speakerName)
            }
            val embeddingCsv = SpeakerModel.encodeEmbedding(features.embedding)

            val targetProfileId = if (profileId != null && repository.getVoiceProfileById(profileId) != null) {
                profileId
            } else {
                val existingByName = repository.getAllVoiceProfilesOnce()
                    .firstOrNull { it.name.equals(speakerName, ignoreCase = true) }
                existingByName?.id ?: repository.insertVoiceProfile(
                    VoiceProfileEntity(
                        name = speakerName,
                        enrollmentPhrase = phrase,
                        pitchMeanHz = features.pitchMeanHz,
                        energyDb = features.energyDb,
                        role = role,
                        embeddingCsv = embeddingCsv,
                        sampleCount = 0,
                        verifyThreshold = settings.value.speakerVerifyThreshold,
                        isAuthorized = true
                    )
                )
            }

            repository.insertSpeakerSample(
                SpeakerSampleEntity(
                    profileId = targetProfileId,
                    label = phrase,
                    filePath = savedFile.absolutePath,
                    durationSec = features.durationSec,
                    pitchHz = features.pitchMeanHz,
                    energyDb = features.energyDb,
                    qualityScore = features.qualityScore,
                    embeddingCsv = embeddingCsv
                )
            )
            val updatedProfile = repository.rebuildSpeakerProfileModel(targetProfileId)
            settingsStore.updateSettings { it.copy(voiceRecognitionEnabled = true) }

            if (updatedProfile != null) {
                runCatching {
                    cloudSpeakerRepositoryOrNull()?.syncSpeakerProfileMetadata(
                        profileId = updatedProfile.id,
                        name = updatedProfile.name,
                        role = updatedProfile.role,
                        embeddingCsv = updatedProfile.embeddingCsv,
                        sampleCount = updatedProfile.sampleCount,
                        pitchMeanHz = updatedProfile.pitchMeanHz,
                        energyDb = updatedProfile.energyDb,
                        isAuthorized = updatedProfile.isAuthorized,
                        verifyThreshold = updatedProfile.verifyThreshold
                    )
                }
                val roleLabel = if (updatedProfile.role.equals("OWNER", ignoreCase = true)) "মালিক" else "পরিচিত"
                _speakerStatusNotice.value = "✓ ${updatedProfile.name} ($roleLabel) নমুনা সংরক্ষিত! (মান: ${features.qualityScore}%, মোট নমুনা: ${updatedProfile.sampleCount})"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Speaker enrollment failed", e)
            _speakerStatusNotice.value = "নমুনা সংরক্ষণ ব্যর্থ হয়েছে: ${e.message ?: "অজানা ত্রুটি"}"
        } finally {
            _speakerBusy.value = false
        }
    }

    fun verifySpeakerFromMic() {
        if (_isSpeakerRecording.value || _speakerBusy.value) return
        speakerRecordJob?.cancel()
        speakerRecordJob = viewModelScope.launch {
            _isSpeakerRecording.value = true
            _speakerRmsLevel.value = 0f
            _speakerStatusNotice.value = "যাচাই হচ্ছে... এখন ২ সেকেন্ড স্বাভাবিকভাবে কিছু বলো।"
            try {
                val capture = voiceManager.recordSpeakerWav(
                    maxDurationMs = 4_500L,
                    silenceWaitMs = 5_500L,
                    endOfSpeechSilenceMs = 900L,
                    onRmsNormalized = { _speakerRmsLevel.value = it },
                    onSpeechStarted = { _speakerStatusNotice.value = "কণ্ঠ বিশ্লেষণের জন্য রেকর্ড হচ্ছে..." }
                )
                _isSpeakerRecording.value = false
                _speakerRmsLevel.value = 0f
                when (capture) {
                    is PcmCaptureResult.Speech -> {
                        _speakerBusy.value = true
                        try {
                            val profiles = repository.getAuthorizedVoiceProfiles()
                            val result = withContext(Dispatchers.Default) {
                                SpeakerModel.verifyWav(
                                    wavBytes = capture.wavBytes,
                                    profiles = profiles,
                                    defaultThreshold = settings.value.speakerVerifyThreshold
                                )
                            }
                            voiceManager.updateLastSpeakerVerification(result)
                            if (result.matchedProfileId > 0L) {
                                repository.recordVoiceVerificationHit(result.matchedProfileId, result.similarity)
                            }
                            _speakerStatusNotice.value = result.messageBn
                        } finally {
                            _speakerBusy.value = false
                        }
                    }
                    PcmCaptureResult.Silence -> {
                        _speakerStatusNotice.value = "কোনো শব্দ শোনা যায়নি — আবার চেষ্টা করো।"
                    }
                    PcmCaptureResult.Cancelled -> {
                        _speakerStatusNotice.value = "যাচাই বাতিল করা হয়েছে।"
                    }
                    is PcmCaptureResult.Failed -> {
                        _speakerStatusNotice.value = capture.reason
                    }
                }
            } catch (e: CancellationException) {
                _isSpeakerRecording.value = false
                _speakerRmsLevel.value = 0f
                throw e
            }
        }
    }

    fun playSpeakerSample(sample: SpeakerSampleEntity) {
        val file = File(sample.filePath)
        if (!file.exists()) {
            _speakerStatusNotice.value = "এই নমুনার অডিও ফাইল ডিভাইসে পাওয়া যায়নি।"
            return
        }
        voiceManager.playSampleFile(file)
    }

    fun deleteSpeakerSample(sampleId: Long) {
        viewModelScope.launch {
            val profileId = repository.deleteSpeakerSample(sampleId)
            if (profileId != null) {
                val updated = repository.getVoiceProfileById(profileId)
                if (updated != null) {
                    runCatching {
                        cloudSpeakerRepositoryOrNull()?.syncSpeakerProfileMetadata(
                            profileId = updated.id,
                            name = updated.name,
                            role = updated.role,
                            embeddingCsv = updated.embeddingCsv,
                            sampleCount = updated.sampleCount,
                            pitchMeanHz = updated.pitchMeanHz,
                            energyDb = updated.energyDb,
                            isAuthorized = updated.isAuthorized,
                            verifyThreshold = updated.verifyThreshold
                        )
                    }
                }
                _speakerStatusNotice.value = "নমুনা ডিলিট করে SpeakerModel পুনরায় আপডেট করা হয়েছে।"
            }
        }
    }

    fun deleteSpeakerProfile(profileId: Long) {
        viewModelScope.launch {
            repository.deleteVoiceProfile(profileId)
            runCatching { cloudSpeakerRepositoryOrNull()?.deleteSpeakerProfileMetadata(profileId) }
            if (lastSpeakerVerification.value?.matchedProfileId == profileId) {
                voiceManager.updateLastSpeakerVerification(null)
            }
            _speakerStatusNotice.value = "স্পিকার প্রোফাইল ও এর সকল নমুনা মুছে ফেলা হয়েছে।"
        }
    }

    fun toggleSpeakerProfileAuthorized(profile: VoiceProfileEntity) {
        viewModelScope.launch {
            val updated = profile.copy(isAuthorized = !profile.isAuthorized)
            repository.updateVoiceProfile(updated)
            runCatching {
                cloudSpeakerRepositoryOrNull()?.syncSpeakerProfileMetadata(
                    profileId = updated.id,
                    name = updated.name,
                    role = updated.role,
                    embeddingCsv = updated.embeddingCsv,
                    sampleCount = updated.sampleCount,
                    pitchMeanHz = updated.pitchMeanHz,
                    energyDb = updated.energyDb,
                    isAuthorized = updated.isAuthorized,
                    verifyThreshold = updated.verifyThreshold
                )
            }
        }
    }

    fun toggleSpeakerProfileRole(profile: VoiceProfileEntity) {
        viewModelScope.launch {
            val nextRole = if (profile.role.equals("OWNER", ignoreCase = true)) "KNOWN" else "OWNER"
            val updated = profile.copy(role = nextRole)
            repository.updateVoiceProfile(updated)
            val label = if (nextRole == "OWNER") "মালিক (Owner)" else "পরিচিত কণ্ঠ (Known)"
            _speakerStatusNotice.value = "${updated.name}-এর রোল এখন: $label"
            runCatching {
                cloudSpeakerRepositoryOrNull()?.syncSpeakerProfileMetadata(
                    profileId = updated.id,
                    name = updated.name,
                    role = updated.role,
                    embeddingCsv = updated.embeddingCsv,
                    sampleCount = updated.sampleCount,
                    pitchMeanHz = updated.pitchMeanHz,
                    energyDb = updated.energyDb,
                    isAuthorized = updated.isAuthorized,
                    verifyThreshold = updated.verifyThreshold
                )
            }
        }
    }

    fun rebuildAllSpeakerModels() {
        viewModelScope.launch {
            _speakerBusy.value = true
            try {
                val count = repository.rebuildAllSpeakerModels()
                _speakerStatusNotice.value = if (count > 0) {
                    "✓ $count টি স্পিকারের SpeakerModel সেন্ট্রয়েড পুনরায় তৈরি হয়েছে।"
                } else {
                    "রিবিল্ড করার মতো কোনো সংরক্ষিত নমুনা নেই।"
                }
            } finally {
                _speakerBusy.value = false
            }
        }
    }

    fun updateSpeakerThreshold(threshold: Float) {
        val clamped = threshold.coerceIn(0.60f, 0.92f)
        viewModelScope.launch {
            settingsStore.updateSettings { it.copy(speakerVerifyThreshold = clamped) }
        }
    }

    fun updateBlockUnknownVoiceActions(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.updateSettings { it.copy(blockUnknownVoiceActions = enabled) }
        }
    }

    fun syncAllSpeakerProfilesToCloud() {
        viewModelScope.launch {
            val repo = cloudSpeakerRepositoryOrNull()
            if (repo == null) {
                _speakerStatusNotice.value = "ক্লাউড সিঙ্কের জন্য Settings থেকে Google Sign-In করো।"
                return@launch
            }
            _cloudSpeakerSyncBusy.value = true
            try {
                val profiles = repository.getAllVoiceProfilesOnce()
                if (profiles.isEmpty()) {
                    _speakerStatusNotice.value = "সিঙ্ক করার মতো কোনো প্রোফাইল নেই।"
                    return@launch
                }
                var okCount = 0
                for (p in profiles) {
                    val res = repo.syncSpeakerProfileMetadata(
                        profileId = p.id,
                        name = p.name,
                        role = p.role,
                        embeddingCsv = p.embeddingCsv,
                        sampleCount = p.sampleCount,
                        pitchMeanHz = p.pitchMeanHz,
                        energyDb = p.energyDb,
                        isAuthorized = p.isAuthorized,
                        verifyThreshold = p.verifyThreshold
                    )
                    if (res.isSuccess) okCount++
                }
                _speakerStatusNotice.value = "✓ $okCount/${profiles.size} টি প্রোফাইল মেটাডেটা নিরাপদে ক্লাউডে সিঙ্ক হয়েছে (অডিও ফাইল ডিভাইসেই থাকে)।"
            } finally {
                _cloudSpeakerSyncBusy.value = false
            }
        }
    }

    override fun onCleared() {
        chatJob?.cancel()
        speakerRecordJob?.cancel()
        liveSpeakerVerifyJob?.cancel()
        voiceManager.cancelSpeakerCapture()
        voiceManager.disableHandsFreeLoop("activity")
        voiceManager.stopSpeaking()
        super.onCleared()
    }
}
