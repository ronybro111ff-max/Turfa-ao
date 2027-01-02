package com.example.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.PlaybackParams
import android.media.audiofx.Visualizer
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.ai.ArfinAiEngine
import com.example.ai.ArfinEmotionEngine
import com.example.data.local.ArfinSettings
import com.example.data.local.ClonedVoiceEntity
import com.example.data.local.VoiceProfileEntity
import com.example.data.local.displayMayaVoiceName
import com.example.data.local.enforceFemaleGeminiVoice
import com.example.data.local.normalizeVoiceEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

private const val TAG = "ArfinVoiceManager"

enum class VoiceState {
    IDLE,
    LISTENING,
    PROCESSING,
    SPEAKING,
    SLEEPING
}

data class VoiceOption(
    val id: String,
    val label: String,
    val localeTag: String,
    val pitchBias: Float = 1.0f,
    val rateBias: Float = 1.0f
)

enum class VoiceProviderId(val displayLabel: String) {
    CARTESIA("Cartesia Sonic-3"),
    ELEVENLABS_PRIMARY("ElevenLabs"),
    ELEVENLABS_BACKUP("ElevenLabs #2 (Backup)"),
    MAYA1("Maya-1 Neural Voice"),
    GEMINI_NATURAL("Gemini Natural")
}

class ArfinVoiceManager(
    private val context: Context,
    private val aiEngine: ArfinAiEngine? = null,
    private val voiceCloneEngine: VoiceCloneEngine? = null,
    val maya1Client: Maya1VoiceClient = Maya1VoiceClient()
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var speechJob: Job? = null
    @Volatile private var mediaPlayer: MediaPlayer? = null
    @Volatile private var audioTrack: AudioTrack? = null
    private var audioVisualizer: Visualizer? = null
    private var speechVisualizerJob: Job? = null
    private val audioManager by lazy { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    private var focusRequest: AudioFocusRequest? = null

    private var speechRecognizer: SpeechRecognizer? = null
    @Volatile private var androidTts: TextToSpeech? = null
    @Volatile private var androidTtsReady: Boolean = false
    private var androidTtsRmsJob: Job? = null

    private val _voiceState = MutableStateFlow(VoiceState.IDLE)
    val voiceState: StateFlow<VoiceState> = _voiceState.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _activeEngineUsed = MutableStateFlow("Gemini Natural Voice")
    val activeEngineUsed: StateFlow<String> = _activeEngineUsed.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _isFallbackRecording = MutableStateFlow(false)
    val isFallbackRecording: StateFlow<Boolean> = _isFallbackRecording.asStateFlow()

    private val _handsFreeEnabled = MutableStateFlow(false)
    val handsFreeEnabled: StateFlow<Boolean> = _handsFreeEnabled.asStateFlow()

    private val _handsFreeOwnerTag = MutableStateFlow("")
    val handsFreeOwnerTag: StateFlow<String> = _handsFreeOwnerTag.asStateFlow()

    private val _lastSpeakerVerification = MutableStateFlow<SpeakerVerificationResult?>(null)
    val lastSpeakerVerification: StateFlow<SpeakerVerificationResult?> = _lastSpeakerVerification.asStateFlow()

    fun updateLastSpeakerVerification(result: SpeakerVerificationResult?) {
        _lastSpeakerVerification.value = result
    }

    private var autoRearmJob: Job? = null
    private var inactivitySleepJob: Job? = null
    private var passiveWakeJob: Job? = null
    @Volatile private var lastVoiceActivityMs: Long = System.currentTimeMillis()
    private var hfOnResult: ((String, Float) -> Unit)? = null
    private var hfOnError: ((String) -> Unit)? = null
    private var hfOnWavCaptured: ((ByteArray) -> Unit)? = null

    private val pcmCapture = PcmVoiceCapture()
    private val speakerCapture = PcmVoiceCapture()
    private var captureJob: Job? = null
    private var transcribeJob: Job? = null
    private var fallbackOnResult: ((String, Float) -> Unit)? = null
    private var fallbackOnError: ((String) -> Unit)? = null
    private var listeningAttemptActive = false
    @Volatile private var recordingSessionId = 0L

    private var currentSettings = ArfinSettings()
    private var currentClonedVoice: ClonedVoiceEntity? = null
    private var currentCustomGeminiKey: String = ""
    private var currentElevenLabsKey: String = ""
    private var currentElevenLabsBackupKey: String = ""
    private var currentElevenLabsExtraKeys: List<String> = emptyList()
    private var currentCartesiaKey: String = ""
    private var currentMaya1Key: String = ""
    private val providerCooldownUntilMs = java.util.concurrent.ConcurrentHashMap<VoiceProviderId, Long>()
    private val extraKeyCooldownUntilMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var rmsSamples = mutableListOf<Float>()

    // Gemini Live-style pipelined sentence TTS queue (prefetches next sentence while current sentence plays)
    private val streamLock = Any()
    private val streamedAudioQueue = ArrayDeque<Deferred<Pair<ByteArray, String>?>>()
    private val streamedTexts = mutableListOf<String>()
    private var streamedPlaybackJob: Job? = null
    @Volatile private var streamedReplyOpen = false
    @Volatile private var streamedConsumerExiting = false
    @Volatile private var streamedSessionId = 0L
    @Volatile private var lastStreamedTtsError: String? = null
    private var streamedOnDone: (() -> Unit)? = null
    private var streamedSettings: ArfinSettings = ArfinSettings()
    private var streamedVoiceName: String = "Kore"
    private var streamedCustomKey: String = ""

    fun markVoiceActivity() {
        lastVoiceActivityMs = System.currentTimeMillis()
    }

    private fun startInactivitySleepWatchdog() {
        inactivitySleepJob?.cancel()
        inactivitySleepJob = scope.launch {
            while (_handsFreeEnabled.value) {
                delay(5_000L)
                if (!_handsFreeEnabled.value) break
                val st = _voiceState.value
                if (st == VoiceState.SLEEPING) {
                    continue
                }
                if (st == VoiceState.SPEAKING || st == VoiceState.PROCESSING) {
                    lastVoiceActivityMs = System.currentTimeMillis()
                    continue
                }
                val idleMs = System.currentTimeMillis() - lastVoiceActivityMs
                if (idleMs >= AUTO_SLEEP_INACTIVITY_MS) {
                    Log.i(TAG, "No voice activity for ${idleMs}ms -> entering sleep mode")
                    setSleeping()
                }
            }
        }
    }

    fun enableHandsFreeLoop(
        ownerTag: String,
        settings: ArfinSettings,
        customGeminiApiKey: String = "",
        onResult: (transcript: String, avgRmsDb: Float) -> Unit,
        onError: (String) -> Unit = {},
        onWavCaptured: ((ByteArray) -> Unit)? = null
    ) {
        currentSettings = settings
        if (customGeminiApiKey.isNotBlank()) currentCustomGeminiKey = customGeminiApiKey
        _handsFreeOwnerTag.value = ownerTag
        hfOnResult = onResult
        hfOnError = onError
        hfOnWavCaptured = onWavCaptured
        _handsFreeEnabled.value = true
        markVoiceActivity()
        startInactivitySleepWatchdog()
        if (_voiceState.value == VoiceState.IDLE && !_isFallbackRecording.value && !listeningAttemptActive) {
            scheduleHandsFreeRearm(180L)
        }
    }

    fun disableHandsFreeLoop(ownerTag: String? = null) {
        if (ownerTag != null && _handsFreeOwnerTag.value != ownerTag) return
        _handsFreeEnabled.value = false
        _handsFreeOwnerTag.value = ""
        autoRearmJob?.cancel()
        autoRearmJob = null
        inactivitySleepJob?.cancel()
        inactivitySleepJob = null
        passiveWakeJob?.cancel()
        passiveWakeJob = null
        listeningAttemptActive = false
        stopFallbackRecorderOnly()
        runCatching { speechRecognizer?.cancel() }
        _rmsLevel.value = 0f
        _partialTranscript.value = ""
        if (_voiceState.value == VoiceState.LISTENING) {
            _voiceState.value = VoiceState.IDLE
        }
    }

    fun scheduleHandsFreeRearm(delayMs: Long = 100L) {
        if (!_handsFreeEnabled.value) return
        val onRes = hfOnResult ?: return
        val onErr = hfOnError ?: {}
        autoRearmJob?.cancel()
        autoRearmJob = scope.launch {
            delay(delayMs)
            if (_handsFreeEnabled.value &&
                _voiceState.value == VoiceState.IDLE &&
                !_isFallbackRecording.value &&
                !listeningAttemptActive
            ) {
                startListening(
                    settings = currentSettings,
                    forceAudioRecorderFallback = false,
                    customGeminiApiKey = currentCustomGeminiKey,
                    onResult = onRes,
                    onError = onErr,
                    onWavCaptured = hfOnWavCaptured
                )
            }
        }
    }

    val presetVoices: List<VoiceOption> = listOf(
        VoiceOption("arfin_core", "ARFIN Core (Balanced)", "en-US", 1.0f, 1.0f),
        VoiceOption("arfin_nova", "ARFIN Nova (Warm & Clear)", "en-US", 1.08f, 1.02f),
        VoiceOption("arfin_atlas", "ARFIN Atlas (Deep & Calm)", "en-US", 0.86f, 0.96f),
        VoiceOption("arfin_bn", "ARFIN Bangla (বাংলা)", "bn-BD", 1.0f, 0.98f),
        VoiceOption("arfin_hi", "ARFIN Hindi (हिन्दी)", "hi-IN", 1.0f, 0.98f)
    )

    val geminiNeuralVoices: List<String> = listOf(
        "Kore",
        "Aoede",
        "Leda",
        "Zephyr"
    )

    @Volatile private var onSpeechFinishedCallback: (() -> Unit)? = null

    private fun finishPlaybackAndMaybeRearm(onDone: (() -> Unit)?) {
        stopSpeechRmsMonitor()
        onSpeechFinishedCallback = null
        onDone?.invoke()
        if (_voiceState.value != VoiceState.SLEEPING &&
            _handsFreeEnabled.value &&
            currentSettings.voiceOutputEnabled &&
            currentSettings.autoListening
        ) {
            markVoiceActivity()
            scheduleHandsFreeRearm(140L)
        }
    }

    fun applyVoiceSettings(
        settings: ArfinSettings,
        clonedVoice: ClonedVoiceEntity? = currentClonedVoice
    ) {
        currentSettings = settings
        currentClonedVoice = clonedVoice
    }

    fun updateVoiceApiKeys(
        elevenLabsApiKey: String = currentElevenLabsKey,
        elevenLabsBackupApiKey: String = currentElevenLabsBackupKey,
        elevenLabsExtraKeys: List<String> = currentElevenLabsExtraKeys,
        cartesiaApiKey: String = currentCartesiaKey,
        maya1ApiKey: String = currentMaya1Key,
        customGeminiApiKey: String = currentCustomGeminiKey
    ) {
        currentElevenLabsKey = elevenLabsApiKey.trim()
        currentElevenLabsBackupKey = elevenLabsBackupApiKey.trim()
        currentElevenLabsExtraKeys = elevenLabsExtraKeys.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        currentCartesiaKey = cartesiaApiKey.trim()
        currentMaya1Key = maya1ApiKey.trim()
        if (customGeminiApiKey.isNotBlank()) currentCustomGeminiKey = customGeminiApiKey.trim()
    }

    fun resetProviderCooldowns() {
        providerCooldownUntilMs.clear()
        extraKeyCooldownUntilMs.clear()
    }

    fun speak(
        text: String,
        settings: ArfinSettings,
        activeClonedVoice: ClonedVoiceEntity? = null,
        elevenLabsApiKey: String = "",
        customGeminiApiKey: String = "",
        maya1ApiKey: String = "",
        cartesiaApiKey: String = "",
        elevenLabsBackupApiKey: String = "",
        elevenLabsExtraKeys: List<String> = currentElevenLabsExtraKeys,
        onDone: (() -> Unit)? = null
    ) {
        currentSettings = settings
        currentClonedVoice = activeClonedVoice
        currentCustomGeminiKey = customGeminiApiKey
        currentElevenLabsKey = elevenLabsApiKey.trim()
        currentElevenLabsBackupKey = elevenLabsBackupApiKey.trim()
        currentElevenLabsExtraKeys = elevenLabsExtraKeys.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        currentCartesiaKey = cartesiaApiKey.trim()
        currentMaya1Key = maya1ApiKey.trim()
        onSpeechFinishedCallback = onDone

        val cleanText = sanitizeSpokenTranscript(text)
        if (cleanText.isBlank()) {
            finishPlaybackAndMaybeRearm(onDone)
            return
        }

        autoRearmJob?.cancel()
        stopSpeaking()
        _lastError.value = null
        onSpeechFinishedCallback = onDone

        if (!settings.voiceOutputEnabled) {
            _lastError.value = "ভয়েস আউটপুট বন্ধ (Mute) করা আছে — চালু করতে নিচের লাল মাইক বা Settings-এ টগল অন করো।"
            stopSpeaking()
            finishPlaybackAndMaybeRearm(onDone)
            return
        }

        val activeClone = activeClonedVoice?.takeIf { settings.clonedVoiceEnabled }

        // EXCLUSIVE GEMINI NATURAL + VOICE CLONING PATH (no ElevenLabs / Cartesia / Maya-1 APIs)
        speechJob = scope.launch {
            speakViaGeminiNatural(
                cleanText = cleanText,
                settings = settings,
                activeClonedVoice = activeClone,
                customGeminiApiKey = customGeminiApiKey,
                onDone = onDone
            )
        }
    }

    private fun markProviderCooldown(provider: VoiceProviderId, errMsg: String) {
        val cooldownMs = if (isVoiceQuotaOrLimitError(errMsg)) 180_000L else 45_000L
        providerCooldownUntilMs[provider] = System.currentTimeMillis() + cooldownMs
        Log.w(TAG, "Voice provider ${provider.displayLabel} put on cooldown for ${cooldownMs / 1000}s: $errMsg")
    }

    private suspend fun speakWithProviderChain(
        providers: List<VoiceProviderId>,
        cleanText: String,
        settings: ArfinSettings,
        activeClonedVoice: ClonedVoiceEntity?,
        elevenLabsApiKey: String,
        elevenLabsBackupApiKey: String,
        cartesiaApiKey: String,
        maya1ApiKey: String,
        customGeminiApiKey: String,
        onDone: (() -> Unit)?
    ) {
        var lastErr: String? = null
        var switchedCount = 0

        for ((index, provider) in providers.withIndex()) {
            val autoSuffix = if (index > 0 || switchedCount > 0) " (Auto-switched)" else ""
            val ok = try {
                when (provider) {
                    VoiceProviderId.MAYA1 -> trySpeakMaya1(
                        cleanText = cleanText,
                        settings = settings,
                        maya1ApiKey = maya1ApiKey,
                        autoSuffix = autoSuffix,
                        onDone = onDone
                    )
                    VoiceProviderId.CARTESIA -> {
                        val engine = voiceCloneEngine ?: throw IllegalStateException("Voice engine unavailable")
                        _voiceState.value = VoiceState.PROCESSING
                        _activeEngineUsed.value = "Cartesia Sonic-3$autoSuffix"
                        val outFile = File(context.cacheDir, "cartesia_tts_${System.currentTimeMillis()}.mp3")
                        engine.synthesizeWithCartesia(
                            apiKey = cartesiaApiKey,
                            voiceId = settings.cartesiaVoiceId.takeIf {
                                it.isNotBlank() && it != "a0e99841-438c-4a64-b679-ae501e7d6091"
                            } ?: VoiceCloneEngine.DEFAULT_CARTESIA_VOICE_ID,
                            text = cleanText,
                            languageCode = settings.voiceLanguage,
                            outFile = outFile
                        )
                        providerCooldownUntilMs.remove(provider)
                        _lastError.value = null
                        playAudioFile(outFile, settings, deleteAfterPlay = true, onDone = onDone)
                    }
                    VoiceProviderId.ELEVENLABS_PRIMARY -> {
                        val engine = voiceCloneEngine ?: throw IllegalStateException("Voice engine unavailable")
                        val baseLabel = provider.displayLabel
                        _voiceState.value = VoiceState.PROCESSING
                        _activeEngineUsed.value = "$baseLabel$autoSuffix"
                        val outFile = File(context.cacheDir, "el_tts_${System.currentTimeMillis()}.mp3")
                        engine.synthesizeWithElevenLabs(
                            apiKey = elevenLabsApiKey,
                            voiceId = settings.elevenLabsVoiceId.takeIf {
                                it.isNotBlank() && it != "ErXwobaYiN019PkySvjV"
                            } ?: VoiceCloneEngine.DEFAULT_ELEVENLABS_VOICE_ID,
                            text = cleanText,
                            outFile = outFile,
                            speed = settings.voiceSpeed
                        )
                        providerCooldownUntilMs.remove(provider)
                        _lastError.value = null
                        playAudioFile(outFile, settings, deleteAfterPlay = true, onDone = onDone)
                    }
                    VoiceProviderId.ELEVENLABS_BACKUP -> {
                        val engine = voiceCloneEngine ?: throw IllegalStateException("Voice engine unavailable")
                        val backupCandidates = buildList {
                            val b = elevenLabsBackupApiKey.trim()
                            if (b.isNotBlank() && b != elevenLabsApiKey.trim()) add(b)
                            currentElevenLabsExtraKeys.forEach { extra ->
                                val c = extra.trim()
                                if (c.isNotBlank() && c != elevenLabsApiKey.trim() && c !in this) add(c)
                            }
                        }
                        val now = System.currentTimeMillis()
                        val orderedKeys = backupCandidates.sortedBy { k ->
                            val until = extraKeyCooldownUntilMs[k] ?: 0L
                            if (until > now) 1 else 0
                        }
                        var playedBackup = false
                        var backupErr: Throwable? = null
                        for ((bIdx, candidateKey) in orderedKeys.withIndex()) {
                            val suffix = if (bIdx > 0) " (Auto-switched)" else autoSuffix
                            val keyLabel = if (bIdx == 0) provider.displayLabel else "ElevenLabs #${bIdx + 2}"
                            _voiceState.value = VoiceState.PROCESSING
                            _activeEngineUsed.value = "$keyLabel$suffix"
                            val outFile = File(context.cacheDir, "el_tts_${System.currentTimeMillis()}.mp3")
                            try {
                                engine.synthesizeWithElevenLabs(
                                    apiKey = candidateKey,
                                    voiceId = settings.elevenLabsVoiceId.takeIf {
                                        it.isNotBlank() && it != "ErXwobaYiN019PkySvjV"
                                    } ?: VoiceCloneEngine.DEFAULT_ELEVENLABS_VOICE_ID,
                                    text = cleanText,
                                    outFile = outFile,
                                    speed = settings.voiceSpeed
                                )
                                extraKeyCooldownUntilMs.remove(candidateKey)
                                providerCooldownUntilMs.remove(provider)
                                _lastError.value = null
                                playedBackup = playAudioFile(outFile, settings, deleteAfterPlay = true, onDone = onDone)
                                if (playedBackup) break
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                backupErr = e
                                val errMsg = e.localizedMessage ?: e.message.orEmpty()
                                val cdMs = if (isVoiceQuotaOrLimitError(errMsg)) 180_000L else 45_000L
                                extraKeyCooldownUntilMs[candidateKey] = System.currentTimeMillis() + cdMs
                                Log.w(TAG, "Backup voice key #${bIdx + 2} failed ($errMsg), trying next...")
                            }
                        }
                        if (!playedBackup) {
                            throw backupErr ?: IllegalStateException("Backup voice key unavailable")
                        }
                        true
                    }
                    VoiceProviderId.GEMINI_NATURAL -> {
                        val played = trySpeakViaGeminiNatural(
                            cleanText = cleanText,
                            settings = settings,
                            activeClonedVoice = activeClonedVoice,
                            customGeminiApiKey = customGeminiApiKey,
                            autoSuffix = autoSuffix,
                            onDone = onDone
                        )
                        if (played) {
                            providerCooldownUntilMs.remove(provider)
                            _lastError.value = null
                        }
                        played
                    }
                }
            } catch (e: CancellationException) {
                releaseAudioTrackOnly()
                abandonSpeechAudioFocus()
                _rmsLevel.value = 0f
                throw e
            } catch (e: Exception) {
                val msg = e.localizedMessage ?: e.message ?: "${provider.displayLabel} error"
                Log.w(TAG, "Voice failover: ${provider.displayLabel} failed ($msg), trying next API...")
                lastErr = "${provider.displayLabel}: $msg"
                markProviderCooldown(provider, msg)
                false
            }

            if (ok) {
                return
            }
            switchedCount++
        }

        _voiceState.value = VoiceState.IDLE
        _lastError.value = "সবগুলো ভয়েস API লিমিট শেষ বা এরর হয়েছে: ${lastErr ?: "আবার চেষ্টা করো"}"
        finishPlaybackAndMaybeRearm(onDone)
    }

    private suspend fun trySpeakMaya1(
        cleanText: String,
        settings: ArfinSettings,
        maya1ApiKey: String,
        autoSuffix: String,
        onDone: (() -> Unit)?
    ): Boolean {
        val rawUrl = settings.maya1BackendUrl.trim()
        if (rawUrl.isBlank()) return false
        _voiceState.value = VoiceState.PROCESSING
        _activeEngineUsed.value = "Maya-1 Neural Voice$autoSuffix"
        val vol = settings.voiceVolume.coerceIn(0.15f, 1.0f)
        var streamingTrack: AudioTrack? = null
        val streamRes = maya1Client.streamSynthesize(
            rawEndpointUrl = rawUrl,
            text = cleanText,
            languageCode = settings.voiceLanguage,
            emotionMood = settings.emotionMood,
            bearerToken = maya1ApiKey,
            voiceName = "Tarini",
            onStreamStart = { sampleRate ->
                withContext(Dispatchers.Main) {
                    releaseAudioOutputs()
                    requestSpeechAudioFocus()
                    val minBuf = AudioTrack.getMinBufferSize(
                        sampleRate,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    ).coerceAtLeast(8192)
                    val bufSize = maxOf(minBuf * 2, 16384)
                    val track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setBufferSizeInBytes(bufSize)
                        .build()
                    track.setVolume(vol)
                    track.play()
                    streamingTrack = track
                    audioTrack = track
                    _voiceState.value = VoiceState.SPEAKING
                    _activeEngineUsed.value = "Maya-1 Streaming$autoSuffix"
                }
            },
            onPcmChunk = { chunk ->
                val track = streamingTrack ?: return@streamSynthesize
                var sumSq = 0.0
                val sampleCount = chunk.size / 2
                if (sampleCount > 0) {
                    var i = 0
                    while (i + 1 < chunk.size) {
                        val lo = chunk[i].toInt() and 0xFF
                        val hi = chunk[i + 1].toInt()
                        val s = ((hi shl 8) or lo).toShort().toDouble() / 32768.0
                        sumSq += s * s
                        i += 2
                    }
                    val rms = kotlin.math.sqrt(sumSq / sampleCount).toFloat()
                    _rmsLevel.value = (rms * 3.2f).coerceIn(0f, 1f)
                }
                runCatching {
                    track.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
                }
            }
        )

        if (streamRes.isSuccess && streamingTrack != null) {
            val playedTrack = streamingTrack
            withContext(Dispatchers.IO) {
                runCatching { Thread.sleep(240L) }
            }
            if (audioTrack === playedTrack) {
                releaseAudioTrackOnly()
                abandonSpeechAudioFocus()
                _rmsLevel.value = 0f
                _voiceState.value = VoiceState.IDLE
                providerCooldownUntilMs.remove(VoiceProviderId.MAYA1)
                _lastError.value = null
                finishPlaybackAndMaybeRearm(onDone)
            }
            return true
        } else {
            releaseAudioTrackOnly()
            abandonSpeechAudioFocus()
            _rmsLevel.value = 0f
        }

        val synthRes = maya1Client.synthesize(
            rawEndpointUrl = rawUrl,
            text = cleanText,
            languageCode = settings.voiceLanguage,
            emotionMood = settings.emotionMood,
            bearerToken = maya1ApiKey,
            voiceName = "Tarini"
        )
        if (synthRes.isSuccess) {
            val audioResult = synthRes.getOrThrow()
            val mime = audioResult.mimeType.lowercase()
            val isPcm = mime.contains("pcm") || mime.contains("octet-stream") || mime.contains("l16")
            val ext = when {
                isPcm || mime.contains("wav") -> "wav"
                mime.contains("ogg") -> "ogg"
                else -> "mp3"
            }
            val outFile = File(context.cacheDir, "maya1_tts_${System.currentTimeMillis()}.$ext")
            val bytesToWrite = if (isPcm) {
                createWavBytesFromPcm(audioResult.audioBytes, sampleRate = 24000)
            } else {
                audioResult.audioBytes
            }
            outFile.writeBytes(bytesToWrite)
            providerCooldownUntilMs.remove(VoiceProviderId.MAYA1)
            _lastError.value = null
            return playAudioFile(outFile, settings, deleteAfterPlay = true, onDone = onDone)
        }
        val err = synthRes.exceptionOrNull()?.message ?: "Maya-1 synthesis failed"
        throw IllegalStateException(err)
    }

    private suspend fun trySpeakViaGeminiNatural(
        cleanText: String,
        settings: ArfinSettings,
        activeClonedVoice: ClonedVoiceEntity?,
        customGeminiApiKey: String,
        autoSuffix: String = "",
        onDone: (() -> Unit)?
    ): Boolean {
        val engine = aiEngine ?: return false
        if (engine.isGeminiPaused(settings)) {
            throw IllegalStateException("ZIP/External API চালু থাকায় Gemini ভয়েস বন্ধ আছে — ElevenLabs বা Cartesia ভয়েস কী বসাও।")
        }
        val activeClone = activeClonedVoice
        val useCloneProfile = settings.clonedVoiceEnabled && activeClone != null
        val chosenVoice = enforceFemaleGeminiVoice(
            if (useCloneProfile && activeClone != null) {
                activeClone.recommendedGeminiVoice.ifBlank { settings.geminiVoiceName }
            } else {
                settings.geminiVoiceName
            }
        )
        _voiceState.value = VoiceState.PROCESSING
        _activeEngineUsed.value = if (useCloneProfile && activeClone != null) {
            "Gemini Natural • ${activeClone.name}$autoSuffix"
        } else {
            "Gemini Natural (${displayMayaVoiceName(chosenVoice)})$autoSuffix"
        }

        val chunkedText = cleanText.take(1800)
        var lastFailure: String? = null
        for (attempt in 1..2) {
            try {
                val (audioBytes, mimeType) = engine.synthesizeNeuralSpeech(
                    text = chunkedText,
                    voiceName = chosenVoice,
                    languageCode = settings.voiceLanguage,
                    emotionMood = settings.emotionMood,
                    customApiKey = customGeminiApiKey
                )
                if (audioBytes.isNotEmpty()) {
                    val info = inspectAudioPayload(audioBytes, mimeType, defaultRate = 24000)
                    if (info.isRawPcm && abs(settings.voiceSpeed - 1.0f) < 0.04f) {
                        val playedViaTrack = playPcmViaAudioTrack(
                            pcmBytes = audioBytes,
                            sampleRate = info.sampleRate,
                            volume = settings.voiceVolume,
                            onDone = onDone
                        )
                        if (playedViaTrack) return true
                    }

                    val tempFile = withContext(Dispatchers.IO) {
                        val payload = preparePlayableFileBytes(audioBytes, info)
                        val outFile = File(context.cacheDir, "gemini_tts_${System.currentTimeMillis()}.${info.extension}")
                        FileOutputStream(outFile).use { it.write(payload) }
                        outFile
                    }
                    return playAudioFile(tempFile, settings, deleteAfterPlay = true, onDone = onDone)
                }
                lastFailure = "খালি অডিও পাওয়া গেছে"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastFailure = e.localizedMessage ?: e.message ?: "Gemini Natural Voice সাময়িক অনুপলব্ধ"
                Log.w(TAG, "Gemini Natural TTS attempt $attempt failed: $lastFailure")
                if (attempt == 1) delay(250L)
            }
        }
        throw IllegalStateException(lastFailure ?: "Gemini Natural Voice unavailable")
    }

    private suspend fun speakViaGeminiNatural(
        cleanText: String,
        settings: ArfinSettings,
        activeClonedVoice: ClonedVoiceEntity?,
        customGeminiApiKey: String,
        onDone: (() -> Unit)?
    ) {
        val geminiPaused = aiEngine?.isGeminiPaused(settings) == true
        if (!geminiPaused) {
            try {
                val ok = trySpeakViaGeminiNatural(cleanText, settings, activeClonedVoice, customGeminiApiKey, "", onDone)
                if (ok) return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Gemini Natural Voice failed, falling back to Android female TTS: ${e.message}")
            }
        } else {
            Log.i(TAG, "Gemini paused (external AI active); speaking via Android female TTS fallback")
        }

        // Reliable device female voice fallback so TURFA never stays silently muted
        val fallbackOk = speakViaAndroidTtsFallback(cleanText, settings, onDone)
        if (!fallbackOk) {
            _voiceState.value = VoiceState.IDLE
            _lastError.value = "ভয়েস প্লেব্যাক সাময়িকভাবে অনুপলব্ধ।"
            finishPlaybackAndMaybeRearm(onDone)
        }
    }

    private suspend fun ensureAndroidTtsReady(): TextToSpeech? {
        val existing = androidTts
        if (existing != null && androidTtsReady) return existing
        return kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val resumed = java.util.concurrent.atomic.AtomicBoolean(false)
            val ref = java.util.concurrent.atomic.AtomicReference<TextToSpeech?>(null)
            try {
                val created = TextToSpeech(context.applicationContext) { status ->
                    scope.launch {
                        // Allow constructor assignment to complete before reading ref
                        if (ref.get() == null) delay(40L)
                        val readyInstance = ref.get()
                        if (status == TextToSpeech.SUCCESS && readyInstance != null) {
                            androidTts = readyInstance
                            androidTtsReady = true
                            if (resumed.compareAndSet(false, true)) cont.resumeWith(Result.success(readyInstance))
                        } else {
                            androidTtsReady = false
                            if (resumed.compareAndSet(false, true)) cont.resumeWith(Result.success(null))
                        }
                    }
                }
                ref.set(created)
                androidTts = created
                scope.launch {
                    delay(2_500L)
                    if (resumed.compareAndSet(false, true)) {
                        cont.resumeWith(Result.success(if (androidTtsReady) androidTts else null))
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Android TextToSpeech init failed: ${e.message}")
                if (resumed.compareAndSet(false, true)) cont.resumeWith(Result.success(null))
            }
        }
    }

    private fun containsBengaliScript(text: String): Boolean =
        text.any { ch -> ch in '\u0980'..'\u09FF' }

    private fun selectPreferredFemaleVoice(tts: TextToSpeech, targetLocale: Locale): android.speech.tts.Voice? {
        val voices = runCatching { tts.voices?.toList().orEmpty() }.getOrDefault(emptyList())
        if (voices.isEmpty()) return null
        val femaleHints = listOf("female", "woman", "girl", "sfg", "bn-bd-x-ban", "bn-in-x-bnf", "en-us-x-sfg", "en-us-x-tpf", "en-us-x-iob", "hi-in-x-hia", "hi-in-x-hic")
        val maleHints = listOf("male", "man", "boy", "iom", "tpd", "sfb", "bnc")
        val langMatches = voices.filter {
            it.locale.language.equals(targetLocale.language, ignoreCase = true) && !it.isNetworkConnectionRequired
        }.ifEmpty {
            voices.filter { it.locale.language.equals(targetLocale.language, ignoreCase = true) }
        }
        val pool = langMatches.ifEmpty { voices }
        return pool.firstOrNull { v ->
            val name = v.name.lowercase(Locale.ROOT)
            val feats = v.features.joinToString(" ").lowercase(Locale.ROOT)
            femaleHints.any { it in name || it in feats } && maleHints.none { "-$it" in name || " $it" in name || "_$it" in name }
        } ?: pool.firstOrNull { v ->
            val name = v.name.lowercase(Locale.ROOT)
            maleHints.none { it in name }
        } ?: pool.firstOrNull()
    }

    private suspend fun speakViaAndroidTtsFallback(
        cleanText: String,
        settings: ArfinSettings,
        onDone: (() -> Unit)?
    ): Boolean {
        val tts = ensureAndroidTtsReady() ?: return false
        val wantsBengali = containsBengaliScript(cleanText) || settings.voiceLanguage.startsWith("bn", ignoreCase = true)
        val targetLocale = when {
            wantsBengali -> Locale("bn", "BD")
            settings.voiceLanguage.startsWith("hi", ignoreCase = true) -> Locale("hi", "IN")
            else -> Locale.US
        }
        var activeLocale = targetLocale
        var langResult = runCatching { tts.setLanguage(activeLocale) }.getOrDefault(TextToSpeech.LANG_MISSING_DATA)
        if ((langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) && wantsBengali) {
            activeLocale = Locale("bn", "IN")
            langResult = runCatching { tts.setLanguage(activeLocale) }.getOrDefault(TextToSpeech.LANG_MISSING_DATA)
        }
        if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
            activeLocale = Locale.US
            runCatching { tts.setLanguage(activeLocale) }
        }
        val preferredVoice = selectPreferredFemaleVoice(tts, activeLocale)
        if (preferredVoice != null) {
            runCatching { tts.voice = preferredVoice }
        }
        val isTaggedFemale = preferredVoice?.let { v ->
            val name = v.name.lowercase(Locale.ROOT)
            val feats = v.features.joinToString(" ").lowercase(Locale.ROOT)
            "female" in name || "female" in feats || "sfg" in name || "bnf" in name || "tpf" in name || "hia" in name
        } == true
        val pitchBoost = if (isTaggedFemale) {
            settings.voicePitch.coerceIn(0.95f, 1.35f)
        } else {
            (settings.voicePitch * 1.14f).coerceIn(1.08f, 1.38f)
        }
        runCatching {
            tts.setPitch(pitchBoost)
            tts.setSpeechRate(settings.voiceSpeed.coerceIn(0.75f, 1.45f))
        }
        val utteranceId = "turfa_tts_${UUID.randomUUID()}"
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        _activeEngineUsed.value = "TURFA Voice (Backup)"
        _lastError.value = null
        _voiceState.value = VoiceState.SPEAKING
        markVoiceActivity()
        androidTtsRmsJob?.cancel()
        androidTtsRmsJob = scope.launch {
            var tick = 0
            while (!finished.get()) {
                _rmsLevel.value = 0.35f + 0.45f * abs(kotlin.math.sin(tick * 0.65f))
                tick++
                delay(75L)
            }
            _rmsLevel.value = 0f
        }
        return try {
            kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { cont ->
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {
                        _voiceState.value = VoiceState.SPEAKING
                    }
                    override fun onDone(id: String?) {
                        if (id == utteranceId && finished.compareAndSet(false, true)) {
                            cont.resumeWith(Result.success(true))
                        }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) {
                        if (id == utteranceId && finished.compareAndSet(false, true)) {
                            cont.resumeWith(Result.success(false))
                        }
                    }
                    override fun onError(id: String?, errorCode: Int) {
                        if (id == utteranceId && finished.compareAndSet(false, true)) {
                            cont.resumeWith(Result.success(false))
                        }
                    }
                })
                cont.invokeOnCancellation {
                    finished.set(true)
                    runCatching { tts.stop() }
                }
                val params = Bundle().apply {
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, settings.voiceVolume.coerceIn(0.2f, 1.0f))
                }
                val queued = tts.speak(cleanText.take(1800), TextToSpeech.QUEUE_FLUSH, params, utteranceId)
                if (queued != TextToSpeech.SUCCESS && finished.compareAndSet(false, true)) {
                    cont.resumeWith(Result.success(false))
                }
            }.also { ok ->
                finished.set(true)
                androidTtsRmsJob?.cancel()
                _rmsLevel.value = 0f
                _voiceState.value = VoiceState.IDLE
                if (ok) {
                    markVoiceActivity()
                    finishPlaybackAndMaybeRearm(onDone)
                }
            }
        } catch (e: CancellationException) {
            finished.set(true)
            androidTtsRmsJob?.cancel()
            _rmsLevel.value = 0f
            runCatching { tts.stop() }
            throw e
        }
    }

    /**
     * Starts a Gemini Live-style pipelined voice reply. As each sentence finishes streaming
     * from the LLM, call [enqueueStreamedSentence] so TTS synthesis runs in parallel while
     * earlier sentences are already playing through AudioTrack. Call [finishStreamedReply]
     * once text streaming completes so hands-free listening resumes immediately afterwards.
     */
    fun beginStreamedReply(
        settings: ArfinSettings,
        activeClonedVoice: ClonedVoiceEntity?,
        customGeminiApiKey: String,
        onDone: (() -> Unit)? = null,
        interruptCurrent: Boolean = true
    ) {
        currentSettings = settings
        currentClonedVoice = activeClonedVoice
        currentCustomGeminiKey = customGeminiApiKey
        autoRearmJob?.cancel()

        val shouldStartNewSession = synchronized(streamLock) {
            interruptCurrent ||
                streamedConsumerExiting ||
                (!streamedReplyOpen && streamedPlaybackJob?.isActive != true && _voiceState.value != VoiceState.SPEAKING)
        }
        if (shouldStartNewSession) {
            stopSpeaking()
            _lastError.value = null
            lastStreamedTtsError = null
            warnIfDeviceMediaMuted()
            val mySession = synchronized(streamLock) {
                streamedSessionId++
                streamedReplyOpen = true
                streamedConsumerExiting = false
                streamedTexts.clear()
                streamedOnDone = onDone
                streamedSettings = settings
                streamedCustomKey = customGeminiApiKey
                streamedVoiceName = enforceFemaleGeminiVoice(
                    if (settings.clonedVoiceEnabled && activeClonedVoice != null) {
                        activeClonedVoice.recommendedGeminiVoice.ifBlank { settings.geminiVoiceName }
                    } else {
                        settings.geminiVoiceName
                    }
                )
                streamedSessionId
            }
            _activeEngineUsed.value = "Gemini Natural (${displayMayaVoiceName(streamedVoiceName)})"
            _voiceState.value = VoiceState.PROCESSING
            startStreamedPlaybackConsumer(mySession)
        } else {
            synchronized(streamLock) {
                streamedReplyOpen = true
                if (onDone != null) streamedOnDone = onDone
            }
        }
    }

    fun isActivelySpeakingOrQueued(): Boolean = synchronized(streamLock) {
        (streamedReplyOpen && !streamedConsumerExiting) ||
            (streamedPlaybackJob?.isActive == true && !streamedConsumerExiting) ||
            _voiceState.value == VoiceState.SPEAKING
    }

    fun enqueueStreamedSentence(sentence: String) {
        val (mySession, st, voice, apiKey) = synchronized(streamLock) {
            if (!streamedReplyOpen) return
            StreamSnapshot(streamedSessionId, streamedSettings, streamedVoiceName, streamedCustomKey)
        }
        val engine = aiEngine ?: run {
            lastStreamedTtsError = "Gemini Natural Voice ইঞ্জিন পাওয়া যায়নি।"
            return
        }
        val clean = sanitizeSpokenTranscript(sentence)
        if (clean.isBlank()) return

        val deferred = scope.async(Dispatchers.IO) {
            var lastErr: String? = null
            for (attempt in 1..2) {
                try {
                    return@async engine.synthesizeNeuralSpeech(
                        text = clean.take(600),
                        voiceName = voice,
                        languageCode = st.voiceLanguage,
                        emotionMood = st.emotionMood,
                        customApiKey = apiKey
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (err: Exception) {
                    lastErr = err.localizedMessage ?: err.message ?: "Gemini Natural Voice সাময়িক অনুপলব্ধ"
                    Log.w(TAG, "Streamed sentence TTS attempt $attempt failed: $lastErr", err)
                    if (attempt == 1) delay(220L)
                }
            }
            if (mySession == streamedSessionId) {
                lastStreamedTtsError = lastErr
            }
            null
        }
        synchronized(streamLock) {
            if (mySession == streamedSessionId && streamedReplyOpen) {
                streamedTexts.add(clean)
                streamedAudioQueue.addLast(deferred)
            } else {
                deferred.cancel()
            }
        }
    }

    private data class StreamFallbackSnapshot(
        val text: String,
        val settings: ArfinSettings,
        val apiKey: String,
        val onDone: (() -> Unit)?
    )

    private data class StreamSnapshot(
        val sessionId: Long,
        val settings: ArfinSettings,
        val voiceName: String,
        val apiKey: String
    )

    fun finishStreamedReply() {
        synchronized(streamLock) {
            streamedReplyOpen = false
        }
    }

    private fun startStreamedPlaybackConsumer(mySession: Long) {
        streamedPlaybackJob?.cancel()
        streamedPlaybackJob = scope.launch {
            var playedAny = false
            var fallbackHandled = false
            try {
                while (true) {
                    val nextDeferred = synchronized(streamLock) {
                        if (mySession != streamedSessionId) return@launch
                        if (streamedAudioQueue.isNotEmpty()) {
                            streamedAudioQueue.removeFirst()
                        } else if (!streamedReplyOpen) {
                            streamedConsumerExiting = true
                            null
                        } else {
                            null
                        }
                    }
                    if (nextDeferred == null) {
                        if (synchronized(streamLock) { streamedConsumerExiting || mySession != streamedSessionId }) {
                            break
                        }
                        delay(35L)
                        continue
                    }
                    val audioPair = nextDeferred.await()
                    if (mySession != streamedSessionId) break
                    if (audioPair == null || audioPair.first.isEmpty()) continue
                    val (audioBytes, mimeType) = audioPair
                    val info = inspectAudioPayload(audioBytes, mimeType, defaultRate = 24000)
                    if (info.isRawPcm && abs(streamedSettings.voiceSpeed - 1.0f) < 0.04f) {
                        val played = playPcmViaAudioTrack(
                            pcmBytes = audioBytes,
                            sampleRate = info.sampleRate,
                            volume = streamedSettings.voiceVolume,
                            onDone = null,
                            rearmWhenDone = false
                        )
                        if (played) {
                            playedAny = true
                            continue
                        }
                    }
                    // Fallback to MediaPlayer for WAV/MP3/OGG, custom playback speed, or AudioTrack failure
                    val doneSignal = kotlinx.coroutines.CompletableDeferred<Boolean>()
                    val tempFile = withContext(Dispatchers.IO) {
                        val payload = preparePlayableFileBytes(audioBytes, info)
                        File(context.cacheDir, "gemini_live_${System.currentTimeMillis()}.${info.extension}").also {
                            FileOutputStream(it).use { fos -> fos.write(payload) }
                        }
                    }
                    val started = playAudioFile(tempFile, streamedSettings, deleteAfterPlay = true, onDone = {
                        doneSignal.complete(true)
                    }, rearmWhenDone = false)
                    if (started) {
                        doneSignal.await()
                        playedAny = true
                    } else if (lastStreamedTtsError.isNullOrBlank()) {
                        lastStreamedTtsError = _lastError.value ?: "অডিও ফাইল প্লে করা যায়নি।"
                    }
                }

                if (!playedAny && mySession == streamedSessionId) {
                    val snapshot = synchronized(streamLock) {
                        if (mySession != streamedSessionId) null
                        else StreamFallbackSnapshot(
                            text = streamedTexts.joinToString(" ").trim().take(1800),
                            settings = streamedSettings,
                            apiKey = streamedCustomKey,
                            onDone = streamedOnDone
                        )
                    }
                    if (snapshot != null && snapshot.text.isNotBlank()) {
                        synchronized(streamLock) {
                            if (mySession == streamedSessionId) {
                                streamedOnDone = null
                                streamedReplyOpen = false
                                streamedConsumerExiting = false
                                streamedTexts.clear()
                            }
                        }
                        fallbackHandled = true
                        Log.w(TAG, "Streamed Gemini Natural failed; falling back to Android female TTS")
                        val ok = speakViaAndroidTtsFallback(snapshot.text, snapshot.settings, snapshot.onDone)
                        if (!ok) {
                            _voiceState.value = VoiceState.IDLE
                            _lastError.value = "Gemini Natural Voice এরর: ${lastStreamedTtsError ?: "আবার চেষ্টা করো"}"
                            finishPlaybackAndMaybeRearm(snapshot.onDone)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (!fallbackHandled) {
                    val finishCallback: (() -> Unit)? = synchronized(streamLock) {
                        if (mySession == streamedSessionId) {
                            val cb = streamedOnDone
                            streamedOnDone = null
                            streamedReplyOpen = false
                            streamedConsumerExiting = false
                            streamedTexts.clear()
                            cb
                        } else {
                            null
                        }
                    }
                    if (mySession == streamedSessionId) {
                        _rmsLevel.value = 0f
                        _voiceState.value = VoiceState.IDLE
                        if (!playedAny) {
                            val errMsg = lastStreamedTtsError ?: "খালি অডিও বা প্লেব্যাক সমস্যা হয়েছে।"
                            Log.w(TAG, "Streamed reply produced no playable audio: $errMsg")
                            _lastError.value = "Gemini Natural Voice এরর: $errMsg"
                        }
                        finishPlaybackAndMaybeRearm(finishCallback)
                    }
                }
            }
        }
    }

    private fun cancelStreamedQueueOnly() {
        val toCancel = mutableListOf<Deferred<Pair<ByteArray, String>?>>()
        synchronized(streamLock) {
            streamedSessionId++
            streamedReplyOpen = false
            streamedConsumerExiting = false
            streamedOnDone = null
            streamedTexts.clear()
            while (streamedAudioQueue.isNotEmpty()) {
                toCancel.add(streamedAudioQueue.removeFirst())
            }
        }
        streamedPlaybackJob?.cancel()
        streamedPlaybackJob = null
        toCancel.forEach { it.cancel() }
    }

    private fun warnIfDeviceMediaMuted() {
        val am = audioManager ?: return
        val vol = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(1)
        if (vol == 0) {
            _lastError.value = "ফোনের মিডিয়া ভলিউম ০ (Mute) করা আছে — সাইড ভলিউম বাটন দিয়ে সাউন্ড বাড়াও।"
        }
    }

    private suspend fun playPcmViaAudioTrack(
        pcmBytes: ByteArray,
        sampleRate: Int,
        volume: Float,
        onDone: (() -> Unit)?,
        rearmWhenDone: Boolean = true
    ): Boolean {
        return try {
            warnIfDeviceMediaMuted()
            releaseAudioOutputs()
            requestSpeechAudioFocus()
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(8192)
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val alignedLength = pcmBytes.size - (pcmBytes.size % 2)
            if (alignedLength <= 0) {
                releaseAudioTrackOnly()
                abandonSpeechAudioFocus()
                return false
            }
            val totalFrames = alignedLength / 2
            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(minBuf * 2, minOf(alignedLength, 65536)))
                .build()

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                Log.w(TAG, "AudioTrack failed to initialize (state=${track.state}); falling back to MediaPlayer")
                runCatching { track.release() }
                abandonSpeechAudioFocus()
                return false
            }

            val clampedVol = volume.coerceIn(0.15f, 1.0f)
            track.setVolume(clampedVol)
            audioTrack = track
            _voiceState.value = VoiceState.SPEAKING
            track.play()
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                Log.w(TAG, "AudioTrack did not enter PLAYSTATE_PLAYING (state=${track.playState}); falling back to MediaPlayer")
                releaseAudioTrackOnly()
                abandonSpeechAudioFocus()
                return false
            }

            var bytesWrittenTotal = 0
            withContext(Dispatchers.IO) {
                var offset = 0
                val chunkSize = 8192
                while (offset < alignedLength && audioTrack === track) {
                    val toWrite = minOf(chunkSize, alignedLength - offset)
                    val chunkEnd = offset + toWrite
                    var sum = 0.0
                    var samples = 0
                    var idx = offset
                    while (idx + 1 < chunkEnd) {
                        val s = ((pcmBytes[idx + 1].toInt() shl 8) or (pcmBytes[idx].toInt() and 0xFF)).toShort().toInt()
                        sum += s * s
                        samples++
                        idx += 8
                    }
                    if (samples > 0) {
                        val rms = kotlin.math.sqrt(sum / samples) / 14000.0
                        _rmsLevel.value = rms.toFloat().coerceIn(0.08f, 1.0f)
                    }
                    val written = track.write(pcmBytes, offset, toWrite, AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) {
                        Log.w(TAG, "AudioTrack.write returned $written at offset $offset")
                        break
                    }
                    offset += written
                    bytesWrittenTotal += written
                }
                // CRITICAL: Wait until AudioTrack actually finishes playing the buffered PCM frames
                // before releasing it, otherwise short phrases (<= 1.36s @ 24kHz) are cut off / silent!
                if (audioTrack === track && bytesWrittenTotal > 0) {
                    val writtenFrames = bytesWrittenTotal / 2
                    val maxDrainMs = computeAudioDrainTimeoutMs(writtenFrames, sampleRate)
                    val deadline = System.currentTimeMillis() + maxDrainMs
                    var lastHead = -1
                    var stagnantMs = 0L
                    while (audioTrack === track && System.currentTimeMillis() < deadline) {
                        val head = runCatching { track.playbackHeadPosition }.getOrDefault(writtenFrames)
                        if (head >= writtenFrames) break
                        if (head == lastHead) {
                            stagnantMs += 40L
                            if (stagnantMs >= 1200L) break
                        } else {
                            lastHead = head
                            stagnantMs = 0L
                        }
                        runCatching { Thread.sleep(40L) }
                    }
                    runCatching { track.stop() }
                    runCatching { Thread.sleep(60L) }
                }
            }
            _rmsLevel.value = 0f
            val playedSuccessfully = bytesWrittenTotal >= alignedLength && totalFrames > 0
            if (audioTrack === track) {
                releaseAudioTrackOnly()
                abandonSpeechAudioFocus()
                if (rearmWhenDone && playedSuccessfully) {
                    _voiceState.value = VoiceState.IDLE
                    finishPlaybackAndMaybeRearm(onDone)
                }
            }
            playedSuccessfully
        } catch (e: CancellationException) {
            releaseAudioTrackOnly()
            abandonSpeechAudioFocus()
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack PCM playback failed, falling back to MediaPlayer WAV: ${e.message}")
            releaseAudioTrackOnly()
            abandonSpeechAudioFocus()
            false
        }
    }



    fun playSampleFile(file: File, onDone: (() -> Unit)? = null) {
        if (!file.exists() || file.length() == 0L) {
            _lastError.value = "অডিও স্যাম্পল ফাইল পাওয়া যায়নি।"
            onDone?.invoke()
            return
        }
        stopSpeaking()
        scope.launch {
            playAudioFile(file, currentSettings, deleteAfterPlay = false, onDone = onDone)
        }
    }

    private fun playAudioFile(
        file: File,
        settings: ArfinSettings,
        deleteAfterPlay: Boolean,
        onDone: (() -> Unit)?,
        rearmWhenDone: Boolean = true
    ): Boolean {
        warnIfDeviceMediaMuted()
        releaseAudioOutputs()
        requestSpeechAudioFocus()
        return try {
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                prepare()
                val vol = settings.voiceVolume.coerceIn(0.15f, 1.0f)
                setVolume(vol, vol)
                val targetSpeed = settings.voiceSpeed.coerceIn(0.6f, 1.8f)
                if (abs(targetSpeed - 1.0f) >= 0.04f) {
                    runCatching {
                        playbackParams = PlaybackParams().apply { speed = targetSpeed }
                    }
                }
                setOnCompletionListener { mp ->
                    if (mediaPlayer === mp) {
                        releaseMediaPlayer()
                        abandonSpeechAudioFocus()
                        if (deleteAfterPlay) runCatching { file.delete() }
                        if (rearmWhenDone) {
                            _voiceState.value = VoiceState.IDLE
                            finishPlaybackAndMaybeRearm(onDone)
                        } else {
                            onDone?.invoke()
                        }
                    } else if (deleteAfterPlay) {
                        runCatching { file.delete() }
                    }
                }
                setOnErrorListener { mp, what, extra ->
                    if (mediaPlayer === mp) {
                        releaseMediaPlayer()
                        abandonSpeechAudioFocus()
                        if (deleteAfterPlay) runCatching { file.delete() }
                        _lastError.value = "অডিও প্লেব্যাক এরর ($what/$extra)"
                        if (rearmWhenDone) {
                            _voiceState.value = VoiceState.IDLE
                            finishPlaybackAndMaybeRearm(onDone)
                        } else {
                            onDone?.invoke()
                        }
                    } else if (deleteAfterPlay) {
                        runCatching { file.delete() }
                    }
                    true
                }
                start()
            }
            mediaPlayer = player
            _voiceState.value = VoiceState.SPEAKING
            attachPlaybackRmsMonitor(player, settings.voiceSpeed)
            true
        } catch (e: Exception) {
            Log.e(TAG, "MediaPlayer playback failed", e)
            releaseMediaPlayer()
            abandonSpeechAudioFocus()
            if (deleteAfterPlay) runCatching { file.delete() }
            _lastError.value = "অডিও প্লেব্যাক ব্যর্থ: ${e.message}"
            if (rearmWhenDone) {
                _voiceState.value = VoiceState.IDLE
                finishPlaybackAndMaybeRearm(onDone)
            } else {
                onDone?.invoke()
            }
            false
        }
    }

    private fun attachPlaybackRmsMonitor(player: MediaPlayer, speed: Float) {
        stopSpeechRmsMonitor()
        var visualizerLive = false
        val hasAudioPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasAudioPerm) {
            runCatching {
                val range = Visualizer.getCaptureSizeRange()
                val captureSize = range.firstOrNull()?.coerceIn(128, 1024) ?: 256
                val viz = Visualizer(player.audioSessionId).apply {
                    setCaptureSize(captureSize)
                    setDataCaptureListener(
                        object : Visualizer.OnDataCaptureListener {
                            override fun onWaveFormDataCapture(
                                visualizer: Visualizer?,
                                waveform: ByteArray?,
                                samplingRate: Int
                            ) {
                                if (waveform == null || waveform.isEmpty()) return
                                var sumSq = 0.0
                                for (b in waveform) {
                                    val centered = (b.toInt() and 0xFF) - 128
                                    sumSq += centered * centered
                                }
                                val rms = kotlin.math.sqrt(sumSq / waveform.size) / 68.0
                                val level = rms.toFloat().coerceIn(0f, 1f)
                                if (level > 0.02f) visualizerLive = true
                                _rmsLevel.value = level.coerceIn(0.06f, 1f)
                            }

                            override fun onFftDataCapture(
                                visualizer: Visualizer?,
                                fft: ByteArray?,
                                samplingRate: Int
                            ) = Unit
                        },
                        (Visualizer.getMaxCaptureRate() / 2).coerceAtLeast(10000),
                        true,
                        false
                    )
                    enabled = true
                }
                audioVisualizer = viz
            }
        }
        speechVisualizerJob = scope.launch {
            var phase = 0f
            val step = 0.34f * speed.coerceIn(0.7f, 1.5f)
            while (_voiceState.value == VoiceState.SPEAKING && mediaPlayer === player) {
                if (!visualizerLive) {
                    phase += step
                    val syllable = (kotlin.math.sin(phase.toDouble()) * 0.5 + 0.5) *
                        (kotlin.math.sin((phase * 2.3).toDouble()) * 0.35 + 0.65)
                    _rmsLevel.value = (0.18f + syllable.toFloat() * 0.66f).coerceIn(0.14f, 0.92f)
                }
                delay(48L)
            }
            if (visualizerLive) {
                _rmsLevel.value = _rmsLevel.value.coerceAtLeast(0f)
            }
        }
    }



    private fun stopSpeechRmsMonitor() {
        speechVisualizerJob?.cancel()
        speechVisualizerJob = null
        val viz = audioVisualizer
        audioVisualizer = null
        runCatching {
            viz?.enabled = false
            viz?.release()
        }
        if (_voiceState.value != VoiceState.LISTENING) {
            _rmsLevel.value = 0f
        }
    }

    private fun requestSpeechAudioFocus() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .build()
                focusRequest = req
                audioManager?.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                audioManager?.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
        }
    }

    private fun abandonSpeechAudioFocus() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
                focusRequest = null
            }
        }
    }

    private fun releaseAudioTrackOnly() {
        val track = audioTrack
        audioTrack = null
        runCatching {
            track?.let {
                if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.stop()
                it.release()
            }
        }
    }

    private fun releaseMediaPlayer() {
        stopSpeechRmsMonitor()
        val player = mediaPlayer
        mediaPlayer = null
        runCatching {
            player?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        }
    }

    private fun releaseAudioOutputs() {
        releaseMediaPlayer()
        releaseAudioTrackOnly()
    }

    fun stopSpeaking() {
        cancelStreamedQueueOnly()
        speechJob?.cancel()
        speechJob = null
        androidTtsRmsJob?.cancel()
        androidTtsRmsJob = null
        runCatching { androidTts?.stop() }
        stopSpeechRmsMonitor()
        onSpeechFinishedCallback = null
        releaseAudioOutputs()
        abandonSpeechAudioFocus()
        if (_voiceState.value == VoiceState.SPEAKING || _voiceState.value == VoiceState.PROCESSING) {
            _voiceState.value = VoiceState.IDLE
        }
    }

    fun startListening(
        settings: ArfinSettings,
        forceAudioRecorderFallback: Boolean = false,
        customGeminiApiKey: String = "",
        onResult: (transcript: String, avgRmsDb: Float) -> Unit,
        onError: (String) -> Unit,
        onWavCaptured: ((ByteArray) -> Unit)? = null
    ) {
        currentSettings = settings
        if (customGeminiApiKey.isNotBlank()) currentCustomGeminiKey = customGeminiApiKey
        if (settings.interruptibleSpeech && _voiceState.value == VoiceState.SPEAKING) {
            stopSpeaking()
        }
        if (_isFallbackRecording.value) {
            stopVoiceRecordingFallbackAndProcess()
            return
        }

        // Use high-sensitivity direct MIC capture + Gemini multimodal transcription when Gemini is active;
        // if Gemini API is paused by an external ZIP/API override, route via Android SpeechRecognizer instead!
        val geminiActiveForStt = aiEngine != null && !aiEngine.isGeminiPaused(settings)
        if ((geminiActiveForStt || forceAudioRecorderFallback || !SpeechRecognizer.isRecognitionAvailable(context))) {
            startVoiceRecordingFallback(
                settings = settings,
                onResult = onResult,
                onError = onError,
                autoStopOnSilence = !forceAudioRecorderFallback,
                onWavCaptured = onWavCaptured
            )
            return
        }

        rmsSamples.clear()
        _partialTranscript.value = ""
        _lastError.value = null
        listeningAttemptActive = true

        runCatching { speechRecognizer?.cancel() }
        runCatching { speechRecognizer?.destroy() }
        val recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }
            .onFailure {
                listeningAttemptActive = false
                Log.w(TAG, "SpeechRecognizer creation failed; falling back to direct voice capture", it)
            }
            .getOrNull()
        if (recognizer == null) {
            startVoiceRecordingFallback(settings, onResult, onError, autoStopOnSilence = true)
            return
        }
        speechRecognizer = recognizer.apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    _voiceState.value = VoiceState.LISTENING
                }

                override fun onBeginningOfSpeech() {
                    markVoiceActivity()
                    _voiceState.value = VoiceState.LISTENING
                }

                override fun onRmsChanged(rmsdB: Float) {
                    val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    _rmsLevel.value = normalized
                    if (normalized > 0.35f) markVoiceActivity()
                    rmsSamples.add(rmsdB)
                }

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    _rmsLevel.value = 0f
                    _voiceState.value = VoiceState.PROCESSING
                }

                override fun onError(error: Int) {
                    if (!listeningAttemptActive) return
                    listeningAttemptActive = false
                    _rmsLevel.value = 0f
                    _voiceState.value = VoiceState.IDLE

                    if (_handsFreeEnabled.value && (
                            error == SpeechRecognizer.ERROR_NO_MATCH ||
                                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                        )
                    ) {
                        if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                            runCatching { speechRecognizer?.destroy() }
                            speechRecognizer = null
                        }
                        scheduleHandsFreeRearm(if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 900L else 420L)
                        return
                    }

                    // Automatic failover to Gemini direct audio recording on device SpeechRecognizer failures
                    // (including Android 12+ error 11 ERROR_SERVER_DISCONNECTED, 12/13 unsupported language, 10 rate limit, 3 audio)
                    val canFailover = error == SpeechRecognizer.ERROR_CLIENT ||
                        error == SpeechRecognizer.ERROR_SERVER ||
                        error == SpeechRecognizer.ERROR_NETWORK ||
                        error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                        error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        error == SpeechRecognizer.ERROR_AUDIO ||
                        error in 10..15
                    if (canFailover && aiEngine != null && !aiEngine.isGeminiPaused(settings)) {
                        Log.w(TAG, "SpeechRecognizer error ($error); switching automatically to direct voice capture")
                        runCatching { speechRecognizer?.destroy() }
                        speechRecognizer = null
                        startVoiceRecordingFallback(settings, onResult, onError, autoStopOnSilence = true)
                        return
                    }
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "মাইক্রোফোন পারমিশন দেওয়া হয়নি — Allow করো।"
                        SpeechRecognizer.ERROR_NO_MATCH -> "কোনো কথা শোনা যায়নি — আবার Orb-এ ট্যাপ করে বলো অথবা লিখে পাঠাও!"
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "সময় শেষ, কথা শোনা যায়নি — আবার ট্যাপ করে বলো।"
                        else -> "ভয়েস এরর ($error) — Voice Note বা লিখে কথা বলো।"
                    }
                    _lastError.value = msg
                    onError(msg)
                    if (_handsFreeEnabled.value && error != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        scheduleHandsFreeRearm(1100L)
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (!listeningAttemptActive) return
                    listeningAttemptActive = false
                    _rmsLevel.value = 0f
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val best = matches?.firstOrNull().orEmpty()
                    val avgRms = if (rmsSamples.isNotEmpty()) rmsSamples.average().toFloat() else 0f
                    _voiceState.value = VoiceState.IDLE
                    if (best.isNotBlank()) {
                        markVoiceActivity()
                        onResult(best, avgRms)
                    } else if (_handsFreeEnabled.value) {
                        scheduleHandsFreeRearm(420L)
                    } else {
                        onError("কোনো কথা শোনা যায়নি — আবার বলো বা নিচের বক্সে লিখে পাঠাও।")
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    if (partial.isNotBlank()) {
                        markVoiceActivity()
                        _partialTranscript.value = partial
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, settings.voiceLanguage)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, settings.voiceLanguage)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1300L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 950L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 600L)
        }
        try {
            _voiceState.value = VoiceState.LISTENING
            speechRecognizer?.startListening(intent)
        } catch (e: Exception) {
            listeningAttemptActive = false
            Log.w(TAG, "SpeechRecognizer start failed; launching direct voice recorder", e)
            startVoiceRecordingFallback(settings, onResult, onError, autoStopOnSilence = true)
        }
    }

    fun startVoiceRecordingFallback(
        settings: ArfinSettings,
        onResult: (transcript: String, avgRmsDb: Float) -> Unit,
        onError: (String) -> Unit,
        autoStopOnSilence: Boolean = false,
        onWavCaptured: ((ByteArray) -> Unit)? = null
    ) {
        currentSettings = settings
        stopFallbackRecorderOnly()
        val mySession = ++recordingSessionId
        fallbackOnResult = onResult
        fallbackOnError = onError
        _lastError.value = null
        _isFallbackRecording.value = true
        _voiceState.value = VoiceState.LISTENING
        _partialTranscript.value = if (autoStopOnSilence) {
            "শুনছি... কথা বলো"
        } else {
            "রেকর্ড হচ্ছে... কথা বলে পাঠাও চাপো"
        }

        captureJob = scope.launch {
            try {
                val result = pcmCapture.captureUtterance(
                    autoStopOnSilence = autoStopOnSilence,
                    maxDurationMs = if (autoStopOnSilence) 18_000L else 30_000L,
                    silenceWaitMs = 6_500L,
                    endOfSpeechSilenceMs = 950L,
                    onRmsNormalized = { norm ->
                        if (mySession == recordingSessionId) {
                            _rmsLevel.value = norm
                        }
                    },
                    onSpeechStarted = {
                        if (mySession == recordingSessionId) {
                            markVoiceActivity()
                            _partialTranscript.value = "শুনছি..."
                        }
                    }
                )
                if (mySession != recordingSessionId) return@launch
                _isFallbackRecording.value = false
                _rmsLevel.value = 0f

                when (result) {
                    is PcmCaptureResult.Speech -> {
                        if (onWavCaptured != null) {
                            scope.launch(Dispatchers.Default) {
                                runCatching { onWavCaptured(result.wavBytes) }
                                    .onFailure { Log.w(TAG, "onWavCaptured failed", it) }
                            }
                        }
                        transcribeCapturedWav(
                            wavBytes = result.wavBytes,
                            avgRms = result.avgRmsDb,
                            onRes = onResult,
                            onErr = onError,
                            mySession = mySession
                        )
                    }
                    PcmCaptureResult.Silence -> {
                        _partialTranscript.value = ""
                        _voiceState.value = VoiceState.IDLE
                        if (_handsFreeEnabled.value) {
                            scheduleHandsFreeRearm(260L)
                        } else {
                            onError("মাইকে কোনো কথা শোনা যায়নি — আবার বলো!")
                        }
                    }
                    PcmCaptureResult.Cancelled -> {
                        _partialTranscript.value = ""
                        if (_voiceState.value == VoiceState.LISTENING) {
                            _voiceState.value = VoiceState.IDLE
                        }
                    }
                    is PcmCaptureResult.Failed -> {
                        _partialTranscript.value = ""
                        _voiceState.value = VoiceState.IDLE
                        _lastError.value = result.reason
                        onError(result.reason)
                        if (_handsFreeEnabled.value) {
                            scheduleHandsFreeRearm(1200L)
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (mySession == recordingSessionId) {
                    _isFallbackRecording.value = false
                    _rmsLevel.value = 0f
                    _partialTranscript.value = ""
                    if (_voiceState.value == VoiceState.LISTENING) {
                        _voiceState.value = VoiceState.IDLE
                    }
                }
                throw e
            }
        }
    }

    private fun transcribeCapturedWav(
        wavBytes: ByteArray,
        avgRms: Float,
        onRes: (String, Float) -> Unit,
        onErr: (String) -> Unit,
        mySession: Long
    ) {
        val engine = aiEngine
        if (engine == null) {
            _voiceState.value = VoiceState.IDLE
            _partialTranscript.value = ""
            onErr("ভয়েস ইঞ্জিন প্রস্তুত নয় — একটু পরে আবার চেষ্টা করো।")
            return
        }
        transcribeJob?.cancel()
        _voiceState.value = VoiceState.PROCESSING
        _partialTranscript.value = "তোমার কথা বুঝতেছি..."

        transcribeJob = scope.launch {
            try {
                val transcript = kotlinx.coroutines.withTimeout(8_000L) {
                    engine.transcribeAudioClip(
                        audioBytes = wavBytes,
                        mimeType = "audio/wav",
                        languageHint = currentSettings.defaultResponseLanguage,
                        customApiKey = currentCustomGeminiKey
                    )
                }
                if (mySession != recordingSessionId) return@launch
                _partialTranscript.value = ""
                _voiceState.value = VoiceState.IDLE
                if (transcript.isNotBlank()) {
                    markVoiceActivity()
                    onRes(transcript, avgRms)
                } else if (_handsFreeEnabled.value) {
                    if (SpeechRecognizer.isRecognitionAvailable(context)) {
                        tryFallbackSpeechRecognizer(onRes, onErr)
                    } else {
                        scheduleHandsFreeRearm(320L)
                    }
                } else {
                    onErr("কথা পরিষ্কার বোঝা যায়নি — আরেকবার একটু স্পষ্ট করে বলো।")
                }
            } catch (e: CancellationException) {
                if (mySession == recordingSessionId) {
                    _partialTranscript.value = ""
                    if (_voiceState.value == VoiceState.PROCESSING) {
                        _voiceState.value = VoiceState.IDLE
                    }
                }
                if (e is kotlinx.coroutines.TimeoutCancellationException) {
                    Log.w(TAG, "Audio transcription timed out")
                    if (SpeechRecognizer.isRecognitionAvailable(context)) {
                        tryFallbackSpeechRecognizer(onRes, onErr)
                    } else if (_handsFreeEnabled.value) {
                        scheduleHandsFreeRearm(500L)
                    } else {
                        onErr("ইন্টারনেট ধীর ছিল — আরেকবার বলো।")
                    }
                } else {
                    throw e
                }
            } catch (e: Exception) {
                Log.e(TAG, "Audio transcription failed", e)
                if (mySession != recordingSessionId) return@launch
                _partialTranscript.value = ""
                _voiceState.value = VoiceState.IDLE
                if (SpeechRecognizer.isRecognitionAvailable(context)) {
                    tryFallbackSpeechRecognizer(onRes, onErr)
                } else if (_handsFreeEnabled.value) {
                    scheduleHandsFreeRearm(900L)
                } else {
                    onErr("কথা প্রসেস করা যায়নি — ইন্টারনেট চেক করে আবার চেষ্টা করো।")
                }
            }
        }
    }

    private fun tryFallbackSpeechRecognizer(
        onRes: (String, Float) -> Unit,
        onErr: (String) -> Unit
    ) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            if (_handsFreeEnabled.value) scheduleHandsFreeRearm(500L)
            return
        }
        val recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        if (recognizer == null) {
            if (_handsFreeEnabled.value) scheduleHandsFreeRearm(600L)
            return
        }
        runCatching { speechRecognizer?.cancel() }
        runCatching { speechRecognizer?.destroy() }
        listeningAttemptActive = true
        speechRecognizer = recognizer.apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    _voiceState.value = VoiceState.LISTENING
                }
                override fun onBeginningOfSpeech() {
                    markVoiceActivity()
                    _voiceState.value = VoiceState.LISTENING
                }
                override fun onRmsChanged(rmsdB: Float) {
                    _rmsLevel.value = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    _rmsLevel.value = 0f
                    _voiceState.value = VoiceState.PROCESSING
                }
                override fun onError(error: Int) {
                    if (!listeningAttemptActive) return
                    listeningAttemptActive = false
                    _rmsLevel.value = 0f
                    _voiceState.value = VoiceState.IDLE
                    if (_handsFreeEnabled.value && _voiceState.value != VoiceState.SLEEPING) {
                        scheduleHandsFreeRearm(750L)
                    } else if (!_handsFreeEnabled.value) {
                        onErr("কথা বোঝা যায়নি — আরেকবার বলো।")
                    }
                }
                override fun onResults(results: Bundle?) {
                    if (!listeningAttemptActive) return
                    listeningAttemptActive = false
                    _rmsLevel.value = 0f
                    _voiceState.value = VoiceState.IDLE
                    val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    if (best.isNotBlank()) {
                        markVoiceActivity()
                        onRes(best, 0f)
                    } else if (_handsFreeEnabled.value) {
                        scheduleHandsFreeRearm(420L)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    if (p.isNotBlank()) {
                        markVoiceActivity()
                        _partialTranscript.value = p
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, currentSettings.voiceLanguage)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, currentSettings.voiceLanguage)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        runCatching {
            _voiceState.value = VoiceState.LISTENING
            speechRecognizer?.startListening(intent)
        }.onFailure {
            listeningAttemptActive = false
            _voiceState.value = VoiceState.IDLE
            if (_handsFreeEnabled.value) scheduleHandsFreeRearm(800L)
        }
    }

    fun stopVoiceRecordingFallbackAndProcess() {
        // Tell the active AudioRecord loop on Dispatchers.IO to finish immediately and send the WAV
        if (_isFallbackRecording.value) {
            pcmCapture.requestFinishAndSend()
        }
    }

    private fun stopFallbackRecorderOnly() {
        recordingSessionId++
        pcmCapture.requestCancel()
        captureJob?.cancel()
        captureJob = null
        transcribeJob?.cancel()
        transcribeJob = null
        _isFallbackRecording.value = false
    }

    fun stopListening(cancelRecording: Boolean = false) {
        listeningAttemptActive = false
        if (_isFallbackRecording.value) {
            if (cancelRecording) {
                stopFallbackRecorderOnly()
                _rmsLevel.value = 0f
                _partialTranscript.value = ""
                if (_voiceState.value == VoiceState.LISTENING || _voiceState.value == VoiceState.PROCESSING) {
                    _voiceState.value = VoiceState.IDLE
                }
            } else {
                stopVoiceRecordingFallbackAndProcess()
            }
            return
        }
        runCatching { speechRecognizer?.stopListening() }
        _rmsLevel.value = 0f
        if (_voiceState.value == VoiceState.LISTENING) {
            _voiceState.value = VoiceState.IDLE
        }
    }

    fun setSleeping() {
        autoRearmJob?.cancel()
        autoRearmJob = null
        listeningAttemptActive = false
        stopFallbackRecorderOnly()
        runCatching { speechRecognizer?.cancel() }
        stopSpeaking()
        _rmsLevel.value = 0f
        _partialTranscript.value = ""
        _voiceState.value = VoiceState.SLEEPING
        startPassiveWakeWordListening()
    }

    fun wakeUp(speakGreeting: Boolean = false) {
        passiveWakeJob?.cancel()
        passiveWakeJob = null
        markVoiceActivity()
        val wasSleeping = _voiceState.value == VoiceState.SLEEPING
        if (wasSleeping) {
            runCatching { speechRecognizer?.cancel() }
            _voiceState.value = VoiceState.IDLE
        }
        if (speakGreeting && wasSleeping) {
            speak(
                text = "হ্যাঁ বলো, আমি শুনছি!",
                settings = currentSettings,
                activeClonedVoice = currentClonedVoice,
                elevenLabsApiKey = currentElevenLabsKey,
                customGeminiApiKey = currentCustomGeminiKey,
                maya1ApiKey = currentMaya1Key,
                cartesiaApiKey = currentCartesiaKey,
                elevenLabsBackupApiKey = currentElevenLabsBackupKey,
                elevenLabsExtraKeys = currentElevenLabsExtraKeys
            )
        } else if (wasSleeping && _handsFreeEnabled.value) {
            scheduleHandsFreeRearm(180L)
        }
    }

    private fun startPassiveWakeWordListening() {
        passiveWakeJob?.cancel()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        passiveWakeJob = scope.launch {
            while (_voiceState.value == VoiceState.SLEEPING) {
                if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                    delay(2_000L)
                    continue
                }
                val detected = kotlinx.coroutines.suspendCancellableCoroutine<String?> { cont ->
                    val recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
                    if (recognizer == null) {
                        if (cont.isActive) cont.resume(null) {}
                        return@suspendCancellableCoroutine
                    }
                    runCatching { speechRecognizer?.destroy() }
                    speechRecognizer = recognizer
                    var resumed = false
                    fun finish(text: String?) {
                        if (!resumed) {
                            resumed = true
                            runCatching { recognizer.destroy() }
                            if (speechRecognizer === recognizer) speechRecognizer = null
                            if (cont.isActive) cont.resume(text) {}
                        }
                    }
                    recognizer.setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {}
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {}
                        override fun onError(error: Int) = finish(null)
                        override fun onResults(results: Bundle?) {
                            val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.joinToString(" ").orEmpty()
                            finish(best.takeIf { it.isNotBlank() })
                        }
                        override fun onPartialResults(partialResults: Bundle?) {
                            val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.joinToString(" ").orEmpty()
                            if (matchesWakeWord(p, currentSettings.wakeWord)) {
                                finish(p)
                            }
                        }
                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, currentSettings.voiceLanguage)
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    }
                    cont.invokeOnCancellation {
                        runCatching { recognizer.cancel() }
                        runCatching { recognizer.destroy() }
                    }
                    runCatching { recognizer.startListening(intent) }.onFailure { finish(null) }
                }
                if (_voiceState.value != VoiceState.SLEEPING) break
                if (!detected.isNullOrBlank() && matchesWakeWord(detected, currentSettings.wakeWord)) {
                    wakeUp(speakGreeting = true)
                    break
                }
                delay(650L)
            }
        }
    }

    fun matchesWakeWord(transcript: String, wakeWord: String): Boolean {
        val norm = transcript.lowercase().trim()
        if (norm.isBlank()) return false
        val target = wakeWord.lowercase().trim()
        val aliases = listOf(
            "হেই তুরফা",
            "হে তুরফা",
            "হাই তুরফা",
            "হ্যালো তুরফা",
            "তুরফা",
            "hey turfa",
            "hi turfa",
            "hello turfa",
            "hey torfa",
            "turfa",
            "hey arfin",
            "arfin"
        )
        return (target.isNotBlank() && norm.contains(target)) || aliases.any { norm.contains(it) }
    }

    fun matchesSleepCommand(transcript: String, sleepCmd: String): Boolean {
        val norm = transcript.lowercase().trim()
        val target = sleepCmd.lowercase().trim()
        return target.isNotBlank() && (
            norm.contains(target) ||
                norm.contains("goodnight turfa") ||
                norm.contains("goodnight arfin") ||
                norm.contains("go to sleep") ||
                norm.contains("ঘুমাও") ||
                norm.contains("স্লিপ মোড")
            )
    }

    companion object {
        const val AUTO_SLEEP_INACTIVITY_MS: Long = 180_000L
    }

    suspend fun recordSpeakerWav(
        maxDurationMs: Long = 5_000L,
        silenceWaitMs: Long = 6_000L,
        endOfSpeechSilenceMs: Long = 950L,
        onRmsNormalized: (Float) -> Unit = {},
        onSpeechStarted: () -> Unit = {}
    ): PcmCaptureResult {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return PcmCaptureResult.Failed("মাইক্রোফোন পারমিশন (RECORD_AUDIO) Allow করো।")
        }
        stopSpeaking()
        stopFallbackRecorderOnly()
        runCatching { speechRecognizer?.cancel() }
        return speakerCapture.captureUtterance(
            autoStopOnSilence = true,
            maxDurationMs = maxDurationMs,
            silenceWaitMs = silenceWaitMs,
            endOfSpeechSilenceMs = endOfSpeechSilenceMs,
            onRmsNormalized = onRmsNormalized,
            onSpeechStarted = onSpeechStarted
        )
    }

    fun finishSpeakerCapture() {
        speakerCapture.requestFinishAndSend()
    }

    fun cancelSpeakerCapture() {
        speakerCapture.requestCancel()
    }

    fun verifyVoiceProfile(avgRmsDb: Float, profiles: List<VoiceProfileEntity>): Boolean {
        if (profiles.isEmpty()) return false
        return profiles.any { abs(it.energyDb - avgRmsDb) <= 8.5f }
    }

    fun release() {
        speechJob?.cancel()
        androidTtsRmsJob?.cancel()
        runCatching {
            androidTts?.stop()
            androidTts?.shutdown()
        }
        androidTts = null
        androidTtsReady = false
        stopFallbackRecorderOnly()
        speakerCapture.requestCancel()
        releaseAudioOutputs()
        abandonSpeechAudioFocus()
        scope.cancel()
        speechRecognizer?.destroy()
        speechRecognizer = null
    }
}

internal fun sanitizeSpokenTranscript(raw: String): String {
    return raw
        .replace(Regex("(?is)synthesize natural,\\s*human-sounding speech.*?transcript\\s*:?"), " ")
        .replace(Regex("(?is)###?\\s*director'?s notes.*?(?=(####\\s*transcript|$))"), " ")
        .replace(Regex("(?i)####?\\s*transcript\\s*:?"), " ")
        .replace(Regex("(?i)\\b(human[- ]sounding( speech)?|human text)\\b"), " ")
        .replace("হিউম্যান টেক্সট", " ")
        .replace(Regex("[*`#>]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}

internal fun computeSpeechStartThreshold(noiseFloorAmp: Int): Int {
    val safeFloor = noiseFloorAmp.coerceIn(40, 320)
    return maxOf(140, (safeFloor * 1.45f).toInt())
}

internal fun computeSpeechQuietCutoff(peakAmp: Int, noiseFloorAmp: Int): Int {
    val safeFloor = noiseFloorAmp.coerceIn(40, 320)
    return maxOf(95, (safeFloor * 1.15f).toInt(), (peakAmp * 0.22f).toInt())
}

internal fun computeAudioDrainTimeoutMs(writtenFrames: Int, sampleRate: Int): Long {
    if (writtenFrames <= 0 || sampleRate <= 0) return 300L
    val durationMs = (writtenFrames.toLong() * 1000L) / sampleRate.toLong()
    return (durationMs + 750L).coerceIn(300L, 12_000L)
}

internal fun isVoiceQuotaOrLimitError(message: String): Boolean {
    val lower = message.lowercase()
    return Regex("\\b(?:429|402|401)\\b").containsMatchIn(lower) ||
        "quota" in lower ||
        "rate limit" in lower ||
        "rate_limit" in lower ||
        "too many requests" in lower ||
        "credit" in lower ||
        "insufficient" in lower ||
        "limit" in lower ||
        "exceeded" in lower ||
        "resource_exhausted" in lower ||
        "unusual_activity" in lower ||
        "billing" in lower ||
        "payment" in lower ||
        "character" in lower
}

internal fun buildVoiceFailoverOrder(
    preferredEngine: String,
    hasCartesia: Boolean,
    hasElevenPrimary: Boolean,
    hasElevenBackup: Boolean,
    hasMaya1: Boolean,
    cooldownsMs: Map<VoiceProviderId, Long> = emptyMap(),
    nowMs: Long = 0L
): List<VoiceProviderId> {
    val available = buildList {
        when (preferredEngine) {
            "Cartesia" -> {
                if (hasCartesia) add(VoiceProviderId.CARTESIA)
                if (hasElevenPrimary) add(VoiceProviderId.ELEVENLABS_PRIMARY)
                if (hasElevenBackup) add(VoiceProviderId.ELEVENLABS_BACKUP)
                if (hasMaya1) add(VoiceProviderId.MAYA1)
                add(VoiceProviderId.GEMINI_NATURAL)
            }
            "ElevenLabs" -> {
                if (hasElevenPrimary) add(VoiceProviderId.ELEVENLABS_PRIMARY)
                if (hasElevenBackup) add(VoiceProviderId.ELEVENLABS_BACKUP)
                if (hasCartesia) add(VoiceProviderId.CARTESIA)
                if (hasMaya1) add(VoiceProviderId.MAYA1)
                add(VoiceProviderId.GEMINI_NATURAL)
            }
            "Maya-1 Voice" -> {
                if (hasMaya1) add(VoiceProviderId.MAYA1)
                if (hasCartesia) add(VoiceProviderId.CARTESIA)
                if (hasElevenPrimary) add(VoiceProviderId.ELEVENLABS_PRIMARY)
                if (hasElevenBackup) add(VoiceProviderId.ELEVENLABS_BACKUP)
                add(VoiceProviderId.GEMINI_NATURAL)
            }
            else -> {
                add(VoiceProviderId.GEMINI_NATURAL)
                if (hasCartesia) add(VoiceProviderId.CARTESIA)
                if (hasElevenPrimary) add(VoiceProviderId.ELEVENLABS_PRIMARY)
                if (hasElevenBackup) add(VoiceProviderId.ELEVENLABS_BACKUP)
                if (hasMaya1) add(VoiceProviderId.MAYA1)
            }
        }
    }
    if (cooldownsMs.isEmpty()) return available
    val (healthy, cooling) = available.partition { (cooldownsMs[it] ?: 0L) <= nowMs }
    return if (healthy.isNotEmpty()) healthy + cooling else available
}
