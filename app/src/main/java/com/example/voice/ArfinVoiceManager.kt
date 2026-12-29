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
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.ai.ArfinAiEngine
import com.example.ai.ArfinEmotionEngine
import com.example.data.local.ArfinSettings
import com.example.data.local.ClonedVoiceEntity
import com.example.data.local.VoiceProfileEntity
import com.example.data.local.displayMayaVoiceName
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

    private var autoRearmJob: Job? = null
    private var hfOnResult: ((String, Float) -> Unit)? = null
    private var hfOnError: ((String) -> Unit)? = null

    private val pcmCapture = PcmVoiceCapture()
    private var captureJob: Job? = null
    private var transcribeJob: Job? = null
    private var fallbackOnResult: ((String, Float) -> Unit)? = null
    private var fallbackOnError: ((String) -> Unit)? = null
    private var listeningAttemptActive = false
    @Volatile private var recordingSessionId = 0L

    private var currentSettings = ArfinSettings()
    private var currentClonedVoice: ClonedVoiceEntity? = null
    private var currentCustomGeminiKey: String = ""
    private var rmsSamples = mutableListOf<Float>()

    // Gemini Live-style pipelined sentence TTS queue (prefetches next sentence while current sentence plays)
    private val streamedAudioQueue = ArrayDeque<Deferred<Pair<ByteArray, String>?>>()
    private var streamedPlaybackJob: Job? = null
    @Volatile private var streamedReplyOpen = false
    @Volatile private var streamedSessionId = 0L
    @Volatile private var lastStreamedTtsError: String? = null
    private var streamedOnDone: (() -> Unit)? = null
    private var streamedSettings: ArfinSettings = ArfinSettings()
    private var streamedVoiceName: String = "Kore"
    private var streamedCustomKey: String = ""

    fun enableHandsFreeLoop(
        ownerTag: String,
        settings: ArfinSettings,
        customGeminiApiKey: String = "",
        onResult: (transcript: String, avgRmsDb: Float) -> Unit,
        onError: (String) -> Unit = {}
    ) {
        currentSettings = settings
        if (customGeminiApiKey.isNotBlank()) currentCustomGeminiKey = customGeminiApiKey
        _handsFreeOwnerTag.value = ownerTag
        hfOnResult = onResult
        hfOnError = onError
        _handsFreeEnabled.value = true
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
                    onError = onErr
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
        "Zephyr",
        "Puck",
        "Charon",
        "Fenrir"
    )

    @Volatile private var onSpeechFinishedCallback: (() -> Unit)? = null

    private fun finishPlaybackAndMaybeRearm(onDone: (() -> Unit)?) {
        stopSpeechRmsMonitor()
        onSpeechFinishedCallback = null
        onDone?.invoke()
        if (_handsFreeEnabled.value && currentSettings.voiceOutputEnabled && currentSettings.autoListening) {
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

    fun speak(
        text: String,
        settings: ArfinSettings,
        activeClonedVoice: ClonedVoiceEntity? = null,
        elevenLabsApiKey: String = "",
        customGeminiApiKey: String = "",
        maya1ApiKey: String = "",
        cartesiaApiKey: String = "",
        onDone: (() -> Unit)? = null
    ) {
        currentSettings = settings
        currentClonedVoice = activeClonedVoice
        currentCustomGeminiKey = customGeminiApiKey
        onSpeechFinishedCallback = onDone

        val cleanText = text
            .replace(Regex("[*`#>]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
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

        val normalizedEngine = normalizeVoiceEngine(settings.voiceEngine)
        val hasCartesia = cartesiaApiKey.isNotBlank() && voiceCloneEngine != null
        val hasElevenLabs = elevenLabsApiKey.isNotBlank() && voiceCloneEngine != null
        val activeClone = activeClonedVoice?.takeIf { settings.clonedVoiceEnabled }

        // EXCLUSIVE CLONED VOICE PATH: When voice clone is enabled, ONLY use the user's cloned voice!
        if (settings.clonedVoiceEnabled && activeClone != null) {
            speechJob = scope.launch {
                val engine = voiceCloneEngine
                if (engine == null) {
                    speakViaGeminiNatural(cleanText, settings, activeClone, customGeminiApiKey, onDone)
                    return@launch
                }
                _voiceState.value = VoiceState.PROCESSING

                // If clone does not yet have a remoteVoiceId but local sample file exists, try auto-cloning now
                var remoteId = activeClone.remoteVoiceId.trim()
                var engineType = activeClone.engineType
                val sampleFile = File(activeClone.sampleFilePath)
                if (remoteId.isBlank() && sampleFile.exists() && sampleFile.length() > 0L) {
                    if (hasCartesia) {
                        runCatching {
                            val newId = engine.cloneVoiceWithCartesia(cartesiaApiKey, activeClone.name, sampleFile)
                            if (newId.isNotBlank()) {
                                remoteId = newId
                                engineType = "Cartesia Neural Clone"
                            }
                        }
                    } else if (hasElevenLabs) {
                        runCatching {
                            val newId = engine.cloneVoiceWithElevenLabs(elevenLabsApiKey, activeClone.name, sampleFile)
                            if (newId.isNotBlank()) {
                                remoteId = newId
                                engineType = "ElevenLabs Neural Clone"
                            }
                        }
                    }
                }

                if (remoteId.isNotBlank()) {
                    val preferCartesia = engineType.contains("Cartesia") || (hasCartesia && !hasElevenLabs)
                    val providers = if (preferCartesia) {
                        buildList {
                            if (hasCartesia) add("Cartesia")
                            if (hasElevenLabs) add("ElevenLabs")
                        }
                    } else {
                        buildList {
                            if (hasElevenLabs) add("ElevenLabs")
                            if (hasCartesia) add("Cartesia")
                        }
                    }

                    for (provider in providers) {
                        try {
                            if (provider == "Cartesia") {
                                _activeEngineUsed.value = "Cloned Voice: ${activeClone.name} (Cartesia)"
                                val outFile = File(context.cacheDir, "cartesia_clone_${System.currentTimeMillis()}.mp3")
                                engine.synthesizeWithCartesia(
                                    apiKey = cartesiaApiKey,
                                    voiceId = remoteId,
                                    text = cleanText,
                                    languageCode = settings.voiceLanguage,
                                    outFile = outFile
                                )
                                playAudioFile(outFile, settings, deleteAfterPlay = true, onDone = onDone)
                                return@launch
                            } else {
                                _activeEngineUsed.value = "Cloned Voice: ${activeClone.name} (ElevenLabs)"
                                val outFile = File(context.cacheDir, "el_clone_${System.currentTimeMillis()}.mp3")
                                engine.synthesizeWithElevenLabs(
                                    apiKey = elevenLabsApiKey,
                                    voiceId = remoteId,
                                    text = cleanText,
                                    outFile = outFile,
                                    speed = settings.voiceSpeed
                                )
                                playAudioFile(outFile, settings, deleteAfterPlay = true, onDone = onDone)
                                return@launch
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Cloned voice synthesis with $provider failed: ${e.message}")
                        }
                    }
                }

                // Fall back to Gemini Natural with the clone's matched voice profile — never robotic device TTS
                speakViaGeminiNatural(
                    cleanText = cleanText,
                    settings = settings,
                    activeClonedVoice = activeClone,
                    customGeminiApiKey = customGeminiApiKey,
                    onDone = onDone
                )
            }
            return
        }

        if (normalizedEngine == "Maya-1 Voice") {
            speechJob = scope.launch {
                _voiceState.value = VoiceState.PROCESSING
                _activeEngineUsed.value = "Maya-1 Neural Voice (Streaming)"
                try {
                    val rawUrl = settings.maya1BackendUrl.ifBlank { Maya1VoiceClient.OFFICIAL_CLOUD_URL }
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
                                _activeEngineUsed.value = "Maya-1 Streaming (${sampleRate / 1000}kHz)"
                            }
                        },
                        onPcmChunk = { chunk ->
                            val track = streamingTrack ?: return@streamSynthesize
                            // Compute lightweight RMS energy for live orb animation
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
                        // Give the hardware buffer a short moment to drain cleanly
                        withContext(Dispatchers.IO) {
                            runCatching { Thread.sleep(160L) }
                        }
                        if (audioTrack === playedTrack) {
                            releaseAudioTrackOnly()
                            abandonSpeechAudioFocus()
                            _rmsLevel.value = 0f
                            _voiceState.value = VoiceState.IDLE
                            finishPlaybackAndMaybeRearm(onDone)
                        }
                        return@launch
                    } else {
                        releaseAudioTrackOnly()
                        abandonSpeechAudioFocus()
                        _rmsLevel.value = 0f
                    }

                    // Fallback to buffered /tts if server does not expose /tts/stream (e.g. HTTP 404/405)
                    _activeEngineUsed.value = "Maya-1 Neural Voice"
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
                        val isPcm = mime.contains("pcm") ||
                            mime.contains("octet-stream") ||
                            mime.contains("l16")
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
                        playAudioFile(outFile, settings, deleteAfterPlay = true, onDone = onDone)
                        return@launch
                    } else {
                        val err = synthRes.exceptionOrNull()?.message ?: "Maya-1 synthesis failed"
                        Log.w(TAG, "Maya-1 synthesis error: $err")
                        _lastError.value = "Maya-1: $err"
                    }
                } catch (e: CancellationException) {
                    releaseAudioTrackOnly()
                    abandonSpeechAudioFocus()
                    _rmsLevel.value = 0f
                    throw e
                } catch (e: Exception) {
                    releaseAudioTrackOnly()
                    abandonSpeechAudioFocus()
                    _rmsLevel.value = 0f
                    Log.w(TAG, "Maya-1 execution exception: ${e.message}")
                    _lastError.value = "Maya-1 error: ${e.message}"
                }

                // Fallback smoothly to permanent Gemini Natural Voice (no robotic device TTS)
                speakViaGeminiNatural(
                    cleanText = cleanText,
                    settings = settings,
                    activeClonedVoice = activeClonedVoice,
                    customGeminiApiKey = customGeminiApiKey,
                    onDone = onDone
                )
            }
            return
        }

        // GEMINI NATURAL VOICE: Permanent default via Firebase AI Logic (gemini-3.1-flash-tts-preview, zero API key needed!)
        if (normalizedEngine == "Gemini Natural" || (!hasCartesia && !hasElevenLabs)) {
            speechJob = scope.launch {
                speakViaGeminiNatural(
                    cleanText = cleanText,
                    settings = settings,
                    activeClonedVoice = activeClonedVoice,
                    customGeminiApiKey = customGeminiApiKey,
                    onDone = onDone
                )
            }
            return
        }

        val preferElevenLabs = normalizedEngine == "ElevenLabs"
        val primaryIsEleven = if (preferElevenLabs && hasElevenLabs) true
        else if (!preferElevenLabs && hasCartesia) false
        else hasElevenLabs

        speechJob = scope.launch {
            val engine = voiceCloneEngine ?: return@launch
            _voiceState.value = VoiceState.PROCESSING
            val order = if (primaryIsEleven) {
                buildList {
                    if (hasElevenLabs) add("ElevenLabs")
                    if (hasCartesia) add("Cartesia")
                }
            } else {
                buildList {
                    if (hasCartesia) add("Cartesia")
                    if (hasElevenLabs) add("ElevenLabs")
                }
            }

            var lastErr: String? = null
            for (provider in order) {
                try {
                    if (provider == "Cartesia") {
                        _activeEngineUsed.value = "Cartesia Sonic-3"
                        val outFile = File(context.cacheDir, "cartesia_tts_${System.currentTimeMillis()}.mp3")
                        engine.synthesizeWithCartesia(
                            apiKey = cartesiaApiKey,
                            voiceId = settings.cartesiaVoiceId.ifBlank { VoiceCloneEngine.DEFAULT_CARTESIA_VOICE_ID },
                            text = cleanText,
                            languageCode = settings.voiceLanguage,
                            outFile = outFile
                        )
                        playAudioFile(outFile, settings, deleteAfterPlay = true, onDone = onDone)
                        return@launch
                    } else {
                        _activeEngineUsed.value = "ElevenLabs Multilingual v2"
                        val outFile = File(context.cacheDir, "el_tts_${System.currentTimeMillis()}.mp3")
                        engine.synthesizeWithElevenLabs(
                            apiKey = elevenLabsApiKey,
                            voiceId = settings.elevenLabsVoiceId.ifBlank { VoiceCloneEngine.DEFAULT_ELEVENLABS_VOICE_ID },
                            text = cleanText,
                            outFile = outFile,
                            speed = settings.voiceSpeed
                        )
                        playAudioFile(outFile, settings, deleteAfterPlay = true, onDone = onDone)
                        return@launch
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "$provider TTS failed: ${e.message}")
                    lastErr = "$provider ভয়েস এরর: ${e.message}"
                }
            }
            // Smooth Gemini Natural fallback (no robotic device TTS)
            speakViaGeminiNatural(
                cleanText = cleanText,
                settings = settings,
                activeClonedVoice = activeClonedVoice,
                customGeminiApiKey = customGeminiApiKey,
                onDone = onDone
            )
        }
    }

    private suspend fun speakViaGeminiNatural(
        cleanText: String,
        settings: ArfinSettings,
        activeClonedVoice: ClonedVoiceEntity?,
        customGeminiApiKey: String,
        onDone: (() -> Unit)?
    ) {
        val engine = aiEngine
        if (engine == null) {
            _voiceState.value = VoiceState.IDLE
            _lastError.value = "Gemini Natural Voice ইঞ্জিন পাওয়া যায়নি।"
            finishPlaybackAndMaybeRearm(onDone)
            return
        }
        val useCloneProfile = settings.clonedVoiceEnabled && activeClonedVoice != null
        val chosenVoice = if (useCloneProfile && activeClonedVoice != null) {
            activeClonedVoice.recommendedGeminiVoice.ifBlank { settings.geminiVoiceName }
        } else {
            settings.geminiVoiceName.ifBlank { "Kore" }
        }
        _voiceState.value = VoiceState.PROCESSING
        _activeEngineUsed.value = if (useCloneProfile && activeClonedVoice != null) {
            "Gemini Natural • ${activeClonedVoice.name}"
        } else {
            "Gemini Natural (${displayMayaVoiceName(chosenVoice)})"
        }

        var lastFailure: String? = null
        val chunkedText = cleanText.take(1800)
        // Attempt up to 2 times so a brief network hiccup never drops voice output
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
                        if (playedViaTrack) return
                    }

                    val tempFile = withContext(Dispatchers.IO) {
                        val payload = preparePlayableFileBytes(audioBytes, info)
                        val outFile = File(context.cacheDir, "gemini_tts_${System.currentTimeMillis()}.${info.extension}")
                        FileOutputStream(outFile).use { it.write(payload) }
                        outFile
                    }
                    playAudioFile(tempFile, settings, deleteAfterPlay = true, onDone = onDone)
                    return
                }
                lastFailure = "খালি অডিও পাওয়া গেছে"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastFailure = e.localizedMessage ?: e.message ?: "Gemini Natural Voice সাময়িক অনুপলব্ধ"
                Log.w(TAG, "Gemini Natural TTS attempt $attempt failed: $lastFailure")
                if (attempt == 1) {
                    delay(350L)
                }
            }
        }

        _voiceState.value = VoiceState.IDLE
        _lastError.value = "Gemini Natural Voice এরর: ${lastFailure ?: "আবার চেষ্টা করো"}"
        finishPlaybackAndMaybeRearm(onDone)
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
        onDone: (() -> Unit)? = null
    ) {
        currentSettings = settings
        currentClonedVoice = activeClonedVoice
        currentCustomGeminiKey = customGeminiApiKey
        autoRearmJob?.cancel()
        stopSpeaking()
        _lastError.value = null
        lastStreamedTtsError = null
        streamedSessionId++
        streamedReplyOpen = true
        streamedOnDone = onDone
        streamedSettings = settings
        streamedCustomKey = customGeminiApiKey
        streamedVoiceName = if (settings.clonedVoiceEnabled && activeClonedVoice != null) {
            activeClonedVoice.recommendedGeminiVoice.ifBlank { settings.geminiVoiceName }
        } else {
            settings.geminiVoiceName.ifBlank { "Kore" }
        }
        _activeEngineUsed.value = "Gemini Natural (${displayMayaVoiceName(streamedVoiceName)})"
        _voiceState.value = VoiceState.PROCESSING
        startStreamedPlaybackConsumer(streamedSessionId)
    }

    fun enqueueStreamedSentence(sentence: String) {
        if (!streamedReplyOpen) return
        val engine = aiEngine ?: run {
            lastStreamedTtsError = "Gemini Natural Voice ইঞ্জিন পাওয়া যায়নি।"
            return
        }
        val clean = sentence
            .replace(Regex("[*`#>]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isBlank()) return

        val mySession = streamedSessionId
        val st = streamedSettings
        val voice = streamedVoiceName
        val apiKey = streamedCustomKey
        val deferred = scope.async(Dispatchers.IO) {
            try {
                engine.synthesizeNeuralSpeech(
                    text = clean.take(600),
                    voiceName = voice,
                    languageCode = st.voiceLanguage,
                    emotionMood = st.emotionMood,
                    customApiKey = apiKey
                )
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                val msg = err.localizedMessage ?: err.message ?: "Gemini Natural Voice সাময়িক অনুপলব্ধ"
                Log.w(TAG, "Streamed sentence TTS failed: $msg", err)
                if (mySession == streamedSessionId) {
                    lastStreamedTtsError = msg
                }
                null
            }
        }
        synchronized(streamedAudioQueue) {
            if (mySession == streamedSessionId && streamedReplyOpen) {
                streamedAudioQueue.addLast(deferred)
            } else {
                deferred.cancel()
            }
        }
    }

    fun finishStreamedReply() {
        streamedReplyOpen = false
    }

    private fun startStreamedPlaybackConsumer(mySession: Long) {
        streamedPlaybackJob?.cancel()
        streamedPlaybackJob = scope.launch {
            var playedAny = false
            try {
                while (mySession == streamedSessionId) {
                    val nextDeferred = synchronized(streamedAudioQueue) {
                        if (streamedAudioQueue.isNotEmpty()) streamedAudioQueue.removeFirst() else null
                    }
                    if (nextDeferred == null) {
                        if (!streamedReplyOpen) break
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
                    // Fallback to MediaPlayer for WAV/MP3/OGG or custom playback speed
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
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (mySession == streamedSessionId) {
                    val cb = streamedOnDone
                    streamedOnDone = null
                    streamedReplyOpen = false
                    _rmsLevel.value = 0f
                    _voiceState.value = VoiceState.IDLE
                    if (!playedAny) {
                        val errMsg = lastStreamedTtsError ?: "খালি অডিও বা প্লেব্যাক সমস্যা হয়েছে।"
                        Log.w(TAG, "Streamed reply produced no playable audio: $errMsg")
                        _lastError.value = "Gemini Natural Voice এরর: $errMsg"
                    }
                    finishPlaybackAndMaybeRearm(cb)
                }
            }
        }
    }

    private fun cancelStreamedQueueOnly() {
        streamedSessionId++
        streamedReplyOpen = false
        streamedOnDone = null
        streamedPlaybackJob?.cancel()
        streamedPlaybackJob = null
        synchronized(streamedAudioQueue) {
            while (streamedAudioQueue.isNotEmpty()) {
                streamedAudioQueue.removeFirst().cancel()
            }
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

            var bytesWrittenTotal = 0
            withContext(Dispatchers.IO) {
                var offset = 0
                val chunkSize = 8192
                while (offset < alignedLength && audioTrack === track) {
                    val toWrite = minOf(chunkSize, alignedLength - offset)
                    val chunkEnd = offset + toWrite
                    // Compute live amplitude from 16-bit PCM samples so 3D companion & orb pulse smoothly with Gemini Natural voice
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
                // Let the final buffered syllable play out smoothly before releasing the track
                if (audioTrack === track && bytesWrittenTotal > 0) {
                    runCatching { track.stop() }
                    runCatching { Thread.sleep(160L) }
                }
            }
            _rmsLevel.value = 0f
            val playedSuccessfully = bytesWrittenTotal > 0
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
        onError: (String) -> Unit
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

        // Use high-sensitivity direct MIC capture + Gemini multimodal transcription as the PRIMARY path
        // so Bengali, Banglish, Hindi, and English speech are ALWAYS caught and sent immediately on every device.
        if (aiEngine != null || forceAudioRecorderFallback || !SpeechRecognizer.isRecognitionAvailable(context)) {
            startVoiceRecordingFallback(
                settings = settings,
                onResult = onResult,
                onError = onError,
                autoStopOnSilence = !forceAudioRecorderFallback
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
                    _voiceState.value = VoiceState.LISTENING
                }

                override fun onRmsChanged(rmsdB: Float) {
                    val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    _rmsLevel.value = normalized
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
                    if (canFailover && aiEngine != null) {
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
            // Ultra-fast end-of-speech detection so TURFA answers immediately (1-3s turn-taking) after the user stops speaking
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 480L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 350L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 250L)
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
        autoStopOnSilence: Boolean = false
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
            "শুনছি... কথা বলো (শেষ হলেই পাঠাবো)"
        } else {
            "রেকর্ড হচ্ছে... কথা বলে পাঠাও চাপো"
        }

        captureJob = scope.launch {
            try {
                val result = pcmCapture.captureUtterance(
                    autoStopOnSilence = autoStopOnSilence,
                    maxDurationMs = if (autoStopOnSilence) 10_000L else 35_000L,
                    silenceWaitMs = 6_000L,
                    endOfSpeechSilenceMs = 520L,
                    onRmsNormalized = { norm ->
                        if (mySession == recordingSessionId) {
                            _rmsLevel.value = norm
                        }
                    },
                    onSpeechStarted = {
                        if (mySession == recordingSessionId) {
                            _partialTranscript.value = "শুনছি... কথা শেষ হলেই পাঠাবো"
                        }
                    }
                )
                if (mySession != recordingSessionId) return@launch
                _isFallbackRecording.value = false
                _rmsLevel.value = 0f

                when (result) {
                    is PcmCaptureResult.Speech -> {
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
                val transcript = kotlinx.coroutines.withTimeout(14_000L) {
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
                    onRes(transcript, avgRms)
                } else if (_handsFreeEnabled.value) {
                    scheduleHandsFreeRearm(320L)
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
                    if (_handsFreeEnabled.value) {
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
                if (_handsFreeEnabled.value) {
                    scheduleHandsFreeRearm(900L)
                } else {
                    onErr("কথা প্রসেস করা যায়নি — ইন্টারনেট চেক করে আবার চেষ্টা করো।")
                }
            }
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
        stopFallbackRecorderOnly()
        runCatching { speechRecognizer?.stopListening() }
        stopSpeaking()
        _voiceState.value = VoiceState.SLEEPING
    }

    fun wakeUp() {
        if (_voiceState.value == VoiceState.SLEEPING) {
            _voiceState.value = VoiceState.IDLE
        }
    }

    fun matchesWakeWord(transcript: String, wakeWord: String): Boolean {
        val norm = transcript.lowercase().trim()
        val target = wakeWord.lowercase().trim()
        return target.isNotBlank() && (norm.contains(target) || norm.contains("hey arfin") || norm.contains("arfin"))
    }

    fun matchesSleepCommand(transcript: String, sleepCmd: String): Boolean {
        val norm = transcript.lowercase().trim()
        val target = sleepCmd.lowercase().trim()
        return target.isNotBlank() && (norm.contains(target) || norm.contains("goodnight arfin") || norm.contains("go to sleep arfin"))
    }

    fun verifyVoiceProfile(avgRmsDb: Float, profiles: List<VoiceProfileEntity>): Boolean {
        if (profiles.isEmpty()) return false
        return profiles.any { abs(it.energyDb - avgRmsDb) <= 8.5f }
    }

    fun release() {
        speechJob?.cancel()
        stopFallbackRecorderOnly()
        releaseAudioOutputs()
        abandonSpeechAudioFocus()
        scope.cancel()
        speechRecognizer?.destroy()
        speechRecognizer = null
    }
}

internal fun computeSpeechStartThreshold(noiseFloorAmp: Int): Int {
    val safeFloor = noiseFloorAmp.coerceIn(40, 320)
    return maxOf(140, (safeFloor * 1.45f).toInt())
}

internal fun computeSpeechQuietCutoff(peakAmp: Int, noiseFloorAmp: Int): Int {
    val safeFloor = noiseFloorAmp.coerceIn(40, 320)
    return maxOf(95, (safeFloor * 1.15f).toInt(), (peakAmp * 0.22f).toInt())
}
