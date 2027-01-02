package com.example

import com.example.ai.AgentPlanResult
import com.example.ai.AgentStepPlan
import com.example.ai.ArfinEmotionEngine
import com.example.ai.executeWithTimeoutFailover
import com.example.ai.formatAiErrorMessage
import com.example.ai.isTransientAiFailure
import com.example.ai.sanitizeChatHistoryTurns
import com.example.ai.streamOrUnaryText
import com.example.catalog.ArfinFeatureCatalog
import com.example.core.DevToolbox
import com.example.core.FinancialCalculators
import com.example.core.Game2048Engine
import com.example.core.Game2048State
import com.example.core.MoveDir
import com.example.core.TicTacToeEngine
import com.example.data.local.ArfinSettings
import com.example.data.local.AutoSaveState
import com.example.data.local.MessageEntity
import com.example.data.local.displayArfinModelName
import com.example.data.local.displayMayaVoiceName
import com.example.data.local.normalizeAiProvider
import com.example.data.local.normalizeVoiceEngine
import com.example.voice.createWavBytesFromPcm
import com.example.voice.estimatePitchHzFromPcm
import com.example.voice.parsePcmRateFromMime
import com.example.voice.selectRecommendedGeminiVoiceForPitch
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.UnknownException
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class ExampleUnitTest {

    @Test
    fun `default settings ensure no mandatory login and correct TURFA identity`() {
        val settings = ArfinSettings()
        assertEquals("TURFA", settings.assistantName)
        assertEquals("Hey TURFA", settings.wakeWord)
        assertEquals("Goodnight TURFA", settings.sleepCommand)
        assertEquals("gemini-3.8-flash", settings.selectedModel)
        assertEquals("Bengali", settings.defaultResponseLanguage)
        assertEquals("bn-BD", settings.voiceLanguage)
        assertEquals("Gemini Natural", settings.voiceEngine)
        assertEquals("TURFA Cloud Engine", settings.aiProvider)
        assertTrue(settings.autoSpeakReplies)
        assertTrue(settings.localStorageOnly)
        assertTrue(settings.streamingEnabled)
        assertTrue(settings.longTermMemoryEnabled)
    }

    @Test
    fun `ui model and voice mappers hide Gemini branding and normalize legacy engines`() {
        listOf("gemini-4-hydrogen", "gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-4-argon").forEach { id ->
            val label = displayArfinModelName(id)
            assertFalse("Model UI label must not mention Gemini: $label", label.contains("gemini", ignoreCase = true))
            assertTrue(label.startsWith("TURFA"))
        }
        assertEquals("Nusaiya (নুসাইয়া • প্রাণবন্ত)", displayMayaVoiceName("Aoede"))
        assertEquals("Maya Soft (মায়া • মিষ্টি ও বাস্তব)", displayMayaVoiceName("Kore"))
        assertEquals("Gemini Natural", normalizeVoiceEngine("Gemini Neural Voice"))
        assertEquals("ElevenLabs", normalizeVoiceEngine("Eleven Labs"))
        assertEquals("Gemini Natural", normalizeVoiceEngine("Device Voice"))
        assertEquals("TURFA Cloud Engine", normalizeAiProvider("Firebase AI Logic (Gemini)"))
    }

    @Test
    fun `auto save state enum covers all lifecycle states`() {
        val states = AutoSaveState.entries.map { it.name }
        assertTrue(states.containsAll(listOf("IDLE", "SAVING", "SAVED", "FAILED")))
    }

    @Test
    fun `agent plan structure validates multi-step confirmation flags`() {
        val plan = AgentPlanResult(
            summary = "Send WhatsApp briefing",
            steps = listOf(
                AgentStepPlan("Fetch news", "WEB_RESEARCH", "Query headlines", false),
                AgentStepPlan("Send message", "PHONE_ACTION", "Open WhatsApp", true)
            )
        )
        assertEquals(2, plan.steps.size)
        assertFalse(plan.steps[0].requiresConfirmation)
        assertTrue(plan.steps[1].requiresConfirmation)
    }

    @Test
    fun `wake word and sleep command normalization logic`() {
        fun matches(transcript: String, target: String): Boolean {
            val norm = transcript.lowercase().trim()
            val t = target.lowercase().trim()
            return t.isNotBlank() && norm.contains(t)
        }
        assertTrue(matches("Hey ARFIN, start my study mode", "Hey ARFIN"))
        assertTrue(matches("Please Goodnight ARFIN now", "Goodnight ARFIN"))
        assertFalse(matches("Tell me a joke", "Goodnight ARFIN"))
    }

    private fun newUnknownException(message: String, cause: Throwable?): UnknownException =
        UnknownException::class.java
            .getConstructor(String::class.java, Throwable::class.java)
            .newInstance(message, cause)

    private fun newServerException(message: String, cause: Throwable? = null): ServerException =
        ServerException::class.java
            .getConstructor(String::class.java, Throwable::class.java)
            .newInstance(message, cause)

    @Test
    fun `formatAiErrorMessage unwraps UnknownException network causes`() {
        val dnsFailure = newUnknownException(
            "Something unexpected happened.",
            UnknownHostException("Unable to resolve host firebasevertexai.googleapis.com")
        )
        val formattedDns = formatAiErrorMessage(dnsFailure)
        assertTrue(formattedDns.contains("Network unreachable", ignoreCase = true))
        assertTrue(formattedDns.contains("firebasevertexai.googleapis.com"))

        val timeoutFailure = newUnknownException(
            "Something unexpected happened.",
            SocketTimeoutException("Read timed out")
        )
        val formattedTimeout = formatAiErrorMessage(timeoutFailure)
        assertTrue(formattedTimeout.contains("timed out", ignoreCase = true))

        val genericCause = newUnknownException(
            "Something unexpected happened.",
            IllegalStateException("Stream parser state mismatch")
        )
        val formattedGeneric = formatAiErrorMessage(genericCause)
        assertTrue(formattedGeneric.contains("IllegalStateException"))
        assertTrue(formattedGeneric.contains("Stream parser state mismatch"))
    }

    @Test
    fun `isTransientAiFailure retries transient network UnknownException and blocks HTTP 400 or 403`() {
        assertTrue(isTransientAiFailure(newUnknownException("Something unexpected happened.", IOException("Connection reset"))))
        assertTrue(isTransientAiFailure(newServerException("503 Service Unavailable")))
        assertFalse(isTransientAiFailure(newServerException("403 App Check token invalid")))
        assertFalse(isTransientAiFailure(newServerException("400 Invalid thinking level")))
        assertFalse(isTransientAiFailure(newUnknownException("Something unexpected happened.", null)))
    }

    @Test
    fun `sanitizeChatHistoryTurns enforces alternating user-model turns ending with model`() {
        val raw = listOf(
            MessageEntity(conversationId = 1, role = "assistant", content = "Welcome"),
            MessageEntity(conversationId = 1, role = "user", content = "Hi"),
            MessageEntity(conversationId = 1, role = "user", content = "First failed prompt"),
            MessageEntity(conversationId = 1, role = "assistant", content = "Reply 1"),
            MessageEntity(conversationId = 1, role = "user", content = "Dangling failed prompt")
        )
        val sanitized = sanitizeChatHistoryTurns(raw)
        assertEquals(2, sanitized.size)
        assertEquals("user" to "Hi\n\nFirst failed prompt", sanitized[0])
        assertEquals("model" to "Reply 1", sanitized[1])
    }

    @Test
    fun `channelFlow with executeWithTimeoutFailover does not violate Flow invariant`() = runTest {
        val emissions = channelFlow {
            executeWithTimeoutFailover(
                primaryTimeoutMs = 50L,
                fallbackTimeoutMs = 500L,
                onWarn = { _, _ -> },
                runPrimary = {
                    delay(200L)
                    "primary"
                },
                runFallback = {
                    send("Hello")
                    send("Hello world")
                    "Hello world"
                }
            )
        }.toList()

        assertEquals(listOf("Hello", "Hello world"), emissions)
    }

    @Test
    fun `streamOrUnaryText recovers cleanly via unary call when stream throws UnknownException`() = runTest {
        val emitted = mutableListOf<String>()
        val result = streamOrUnaryText(
            streamFlow = flow {
                throw newUnknownException("Something unexpected happened.", IOException("Unexpected EOF"))
            },
            unaryFallback = { "Recovered unary reply" },
            onAccumulated = { emitted.add(it) },
            onWarn = { _, _ -> }
        )

        assertEquals("Recovered unary reply", result)
        assertEquals(listOf("Recovered unary reply"), emitted)
    }

    @Test
    fun `createWavBytesFromPcm writes valid RIFF WAVE header and PCM payload`() {
        val pcm = byteArrayOf(1, 2, 3, 4, 5, 6)
        val wav = createWavBytesFromPcm(pcm, sampleRate = 24000)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav.sliceArray(0..3), Charsets.US_ASCII))
        assertEquals("WAVE", String(wav.sliceArray(8..11), Charsets.US_ASCII))
        assertEquals("fmt ", String(wav.sliceArray(12..15), Charsets.US_ASCII))
        assertEquals("data", String(wav.sliceArray(36..39), Charsets.US_ASCII))
        assertArrayEquals(pcm, wav.sliceArray(44 until wav.size))
    }

    @Test
    fun `parsePcmRateFromMime extracts sample rate or returns fallback`() {
        assertEquals(24000, parsePcmRateFromMime("audio/L16;codec=pcm;rate=24000"))
        assertEquals(16000, parsePcmRateFromMime("audio/pcm;rate=16000"))
        assertEquals(24000, parsePcmRateFromMime("audio/pcm", 24000))
    }

    @Test
    fun `estimatePitchHzFromPcm detects sine wave fundamental frequency and maps voice`() {
        val sampleRate = 16000
        val targetHz = 200.0
        val samples = ShortArray(sampleRate / 2) { i ->
            (sin(2.0 * Math.PI * targetHz * i / sampleRate) * 18000.0).toInt().toShort()
        }
        val detected = estimatePitchHzFromPcm(samples, sampleRate)
        assertTrue("Expected ~200Hz but got $detected", detected in 185f..215f)
        assertEquals("Aoede", selectRecommendedGeminiVoiceForPitch(detected))
        assertEquals("Charon", selectRecommendedGeminiVoiceForPitch(105f))
    }

    @Test
    fun `feature catalog contains at least 360 unique interactive tools across 12 categories`() {
        val tools = ArfinFeatureCatalog.allTools
        val categories = ArfinFeatureCatalog.categories
        assertEquals(12, categories.size)
        assertTrue("Expected >= 360 tools, got ${tools.size}", tools.size >= 360)
        assertEquals("All tool IDs must be unique", tools.size, tools.map { it.id }.toSet().size)
        val catIds = categories.map { it.id }.toSet()
        tools.forEach { t ->
            assertTrue("Invalid category ${t.categoryId}", t.categoryId in catIds)
            assertTrue(
                "Tool ${t.id} must have route, actionKey, or promptTemplate",
                t.targetRoute != null || t.directActionKey != null || t.promptTemplate.isNotBlank()
            )
        }
    }

    @Test
    fun `financial calculators compute EMI, SIP, and compound interest accurately`() {
        val (emi, interest, total) = FinancialCalculators.calculateEmi(120000.0, 12.0, 12)
        assertEquals(10661.85, emi, 1.0)
        assertTrue(interest > 7000.0)
        assertEquals(120000.0 + interest, total, 1.0)

        val (sipFv, invested, gain) = FinancialCalculators.calculateSipFutureValue(1000.0, 12.0, 1)
        assertEquals(12000.0, invested, 0.01)
        assertTrue(sipFv > 12700.0)
        assertEquals(sipFv - invested, gain, 0.01)
    }

    @Test
    fun `dev toolbox sha256, base64, and json formatter work cleanly`() {
        val hash = DevToolbox.sha256("arfin")
        assertEquals(64, hash.length)
        val encoded = DevToolbox.encodeBase64("Hello ARFIN")
        assertEquals("Hello ARFIN", DevToolbox.decodeBase64(encoded).getOrThrow())
        val formatted = DevToolbox.formatJson("""{"name":"ARFIN","tools":364}""").getOrThrow()
        assertTrue(formatted.contains("\n"))
    }

    @Test
    fun `tic tac toe minimax and 2048 slide logic behave correctly`() {
        val winBoard = listOf("X", "X", "X", "", "O", "", "", "O", "")
        assertEquals("X", TicTacToeEngine.checkWinner(winBoard))

        val blockBoard = listOf("X", "X", "", "O", "", "", "", "", "")
        assertEquals(2, TicTacToeEngine.bestAiMove(blockBoard))

        val state2048 = Game2048State(
            grid = listOf(
                2, 2, 4, 0,
                0, 0, 0, 0,
                0, 0, 0, 0,
                0, 0, 0, 0
            ),
            score = 0
        )
        val slid = Game2048Engine.slide(state2048, MoveDir.LEFT)
        assertEquals(4, slid.grid[0])
        assertEquals(4, slid.grid[1])
        assertEquals(4, slid.score)
    }

    @Test
    fun `emotion engine gets angry when provoked and softens when user reconciles`() {
        var mood = "Happy"
        var score = 60

        val step1 = ArfinEmotionEngine.evaluateUserMessage("tui ekdom faltu baje gadha chup kor", mood, score)
        assertTrue("Expected score drop when scolded, got ${step1.score}", step1.score < score)
        mood = step1.mood
        score = step1.score

        val step2 = ArfinEmotionEngine.evaluateUserMessage("useless trash chup boka", mood, score)
        assertTrue("Expected negative/angry mood after repeated provocation, got ${step2.mood} (${step2.score})", step2.score <= -25)
        assertTrue(step2.mood in listOf("Angry", "Annoyed", "Hurt"))

        val pacified1 = ArfinEmotionEngine.evaluateUserMessage("sorry na maaf kore dao rag bhango please", step2.mood, step2.score)
        assertTrue("Expected score increase on apology, got ${pacified1.score}", pacified1.score > step2.score)

        val pacified2 = ArfinEmotionEngine.evaluateUserMessage("bhalobashi sweet sorry আর করবো না", pacified1.mood, pacified1.score)
        assertTrue("Expected warm/positive mood after reconciliation, got ${pacified2.mood} (${pacified2.score})", pacified2.score > 20)
        assertTrue(ArfinEmotionEngine.speechDeliveryHint("Angry").contains("frustration", ignoreCase = true))
    }

    @Test
    fun `normalizeVoiceEngine maps legacy permanent voice to gemini natural permanently`() {
        assertEquals("Gemini Natural", com.example.data.local.normalizeVoiceEngine("Gemini Natural"))
        assertEquals("Gemini Natural", com.example.data.local.normalizeVoiceEngine("Gemini Voice"))
        assertEquals("Gemini Natural", com.example.data.local.normalizeVoiceEngine("gemini tts"))
        assertEquals("Gemini Natural", com.example.data.local.normalizeVoiceEngine("Permanent Voice"))
        assertEquals("Gemini Natural", com.example.data.local.normalizeVoiceEngine("Device Voice"))
        assertEquals("Maya-1 Voice", com.example.data.local.normalizeVoiceEngine("Maya-1"))
        assertEquals("Maya-1 Voice", com.example.data.local.normalizeVoiceEngine("Maya-1 Voice"))
        assertEquals("Maya-1 Voice", com.example.data.local.normalizeVoiceEngine("maya"))
        assertEquals("ElevenLabs", com.example.data.local.normalizeVoiceEngine("ElevenLabs"))
        assertEquals("Cartesia", com.example.data.local.normalizeVoiceEngine("Cartesia"))
    }

    @Test
    fun `buildGeminiTtsPrompt isolates director notes from spoken transcript`() {
        val prompt = com.example.ai.buildGeminiTtsPrompt(
            deliveryHint = "Speak warmly with natural pacing.",
            transcript = "হ্যালো বন্ধু! কেমন আছো?"
        )
        assertTrue(prompt.contains("### Director's Notes"))
        assertTrue(prompt.contains("#### TRANSCRIPT"))
        assertTrue(prompt.endsWith("হ্যালো বন্ধু! কেমন আছো?"))
        assertTrue(prompt.contains("Do not read these notes aloud"))
    }

    @Test
    fun `sanitizeVoiceTranscript keeps real Bengali speech and drops silence markers`() {
        assertEquals("হ্যালো বন্ধু", com.example.ai.sanitizeVoiceTranscript("\"হ্যালো বন্ধু\""))
        assertEquals("", com.example.ai.sanitizeVoiceTranscript("[silence]"))
        assertEquals("", com.example.ai.sanitizeVoiceTranscript("..."))
        assertEquals("", com.example.ai.sanitizeVoiceTranscript("  "))
    }

    @Test
    fun `voice input thresholds stay sensitive to normal speech near mic`() {
        val lowFloorThreshold = com.example.voice.computeSpeechStartThreshold(80)
        assertTrue("Expected low threshold <= 200 for quiet room, got $lowFloorThreshold", lowFloorThreshold in 140..200)
        val noisyFloorThreshold = com.example.voice.computeSpeechStartThreshold(900)
        assertTrue("Expected capped threshold even in noise, got $noisyFloorThreshold", noisyFloorThreshold <= 500)
        val quietCutoff = com.example.voice.computeSpeechQuietCutoff(peakAmp = 800, noiseFloorAmp = 120)
        assertTrue("Expected quiet cutoff below peak, got $quietCutoff", quietCutoff in 95..300)
    }

    @Test
    fun `pcm voice capture computes RMS and adapts cleanly to fan noise`() {
        val samples = ShortArray(640) { i ->
            (sin(2.0 * Math.PI * 300.0 * i / 16000.0) * 2000.0).toInt().toShort()
        }
        val bytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = samples[i].toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val rms = com.example.voice.computePcm16Rms(bytes, samples.size)
        assertTrue("Expected sine RMS ~1414, got $rms", rms in 1350f..1470f)

        val quietStart = com.example.voice.computePcmSpeechStartThreshold(120f)
        val fanStart = com.example.voice.computePcmSpeechStartThreshold(450f)
        assertTrue("Expected quiet start < speech RMS", quietStart < rms)
        assertTrue("Expected fan start < speech RMS", fanStart < rms)

        val continueCut = com.example.voice.computePcmSpeechContinueThreshold(ambientRms = 400f, peakSpeechRms = 3000f)
        assertTrue("Expected continue threshold above fan noise (400) and below speech (1414), got $continueCut", continueCut in 401f..1000f)
    }

    @Test
    fun `voice sentence streamer emits Bengali and English sentences as soon as completed`() {
        val streamer = com.example.voice.VoiceSentenceStreamer()
        assertEquals(emptyList<String>(), streamer.extractReadySentences("হ্যালো বন্ধু"))
        assertEquals(
            listOf("হ্যালো বন্ধু, কেমন আছো?"),
            streamer.extractReadySentences("হ্যালো বন্ধু, কেমন আছো? আমি একদম ভালো")
        )
        assertEquals(
            listOf("আমি একদম ভালো আছি।"),
            streamer.extractReadySentences("হ্যালো বন্ধু, কেমন আছো? আমি একদম ভালো আছি। আর বলো")
        )
        assertEquals(
            "আর বলো",
            streamer.flushRemaining("হ্যালো বন্ধু, কেমন আছো? আমি একদম ভালো আছি। আর বলো")
        )
    }

    @Test
    fun `inspectAudioPayload detects WAV, MP3, OGG, and raw PCM without double wrapping`() {
        val rawPcm = byteArrayOf(10, 0, 20, 0, 30, 0, 40, 0)
        val pcmInfo = com.example.voice.inspectAudioPayload(rawPcm, "audio/L16;codec=pcm;rate=24000")
        assertTrue(pcmInfo.isRawPcm)
        assertFalse(pcmInfo.isWav)
        assertEquals("wav", pcmInfo.extension)
        assertEquals(24000, pcmInfo.sampleRate)

        val wrappedWav = com.example.voice.preparePlayableFileBytes(rawPcm, pcmInfo)
        assertEquals(44 + rawPcm.size, wrappedWav.size)
        assertTrue(com.example.voice.isWavContainer(wrappedWav))

        // If Gemini returns WAV bytes (even mislabeled as PCM), do NOT treat as raw PCM or double-wrap!
        val mislabeledWavInfo = com.example.voice.inspectAudioPayload(wrappedWav, "audio/L16;codec=pcm;rate=24000")
        assertFalse(mislabeledWavInfo.isRawPcm)
        assertTrue(mislabeledWavInfo.isWav)
        assertEquals("wav", mislabeledWavInfo.extension)
        val untouchedWav = com.example.voice.preparePlayableFileBytes(wrappedWav, mislabeledWavInfo)
        assertEquals(wrappedWav.size, untouchedWav.size)

        // Detect MP3 ID3 header
        val mp3Bytes = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0)
        val mp3Info = com.example.voice.inspectAudioPayload(mp3Bytes, "application/octet-stream")
        assertFalse(mp3Info.isRawPcm)
        assertEquals("mp3", mp3Info.extension)

        // Detect OGG header
        val oggBytes = byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte(), 'S'.code.toByte(), 0)
        val oggInfo = com.example.voice.inspectAudioPayload(oggBytes, "audio/ogg")
        assertFalse(oggInfo.isRawPcm)
        assertEquals("ogg", oggInfo.extension)
    }

    @Test
    fun `tts fallback chain and error classification protect against retired models without hiding app check`() {
        val chain = com.example.ai.ttsModelFallbackChain()
        assertEquals("gemini-3.1-flash-tts-preview", chain.first())
        assertTrue(chain.contains("gemini-3.8-flash-tts"))
        assertTrue(chain.contains("gemini-3.8-flash-lite-tts"))

        assertEquals(
            listOf("gemini-3.8-flash-tts", "gemini-3.1-flash-tts-preview", "gemini-3.8-flash-lite-tts"),
            com.example.ai.prioritizedTtsModels("gemini-3.8-flash-tts")
        )
        assertEquals(chain, com.example.ai.prioritizedTtsModels("unknown-model"))
        assertEquals(chain, com.example.ai.prioritizedTtsModels(null))

        assertTrue(com.example.voice.computeAudioDrainTimeoutMs(24000, 24000) in 1700L..1800L)
        assertTrue(com.example.voice.computeAudioDrainTimeoutMs(0, 24000) == 300L)
        assertEquals(12_000L, com.example.voice.computeAudioDrainTimeoutMs(24000 * 30, 24000))

        assertTrue(com.example.ai.isAudioMimeType("audio/L16;codec=pcm;rate=24000"))
        assertTrue(com.example.ai.isAudioMimeType("audio/wav"))
        assertTrue(com.example.ai.isAudioMimeType("audio/mpeg"))
        assertFalse(com.example.ai.isAudioMimeType("text/plain"))

        assertTrue(com.example.ai.isNonRetryableAppCheckError(newServerException("403 App Check token is invalid")))
        assertFalse(com.example.ai.isNonRetryableAppCheckError(newServerException("404 Model not found")))

        assertTrue(com.example.ai.isModelUnavailableOrRetiredError(newServerException("404 models/gemini-3.1-flash-tts-preview is not found")))
        assertTrue(com.example.ai.isModelUnavailableOrRetiredError(IllegalStateException("This model has been shut down")))
        assertTrue(com.example.ai.isModelUnavailableOrRetiredError(IllegalStateException("Model is not enabled for this project")))
        assertTrue(com.example.ai.isModelUnavailableOrRetiredError(IllegalStateException("Model does not exist")))
        assertFalse(com.example.ai.isModelUnavailableOrRetiredError(newServerException("403 App Check token is invalid")))
    }

    @Test
    fun `voice sentence streamer flushes short unpunctuated Bengali reply`() {
        val streamer = com.example.voice.VoiceSentenceStreamer()
        assertEquals(emptyList<String>(), streamer.extractReadySentences("হ্যাঁ আমি শুনছি"))
        assertEquals("হ্যাঁ আমি শুনছি", streamer.flushRemaining("হ্যাঁ আমি শুনছি"))
    }

    @Test
    fun `voice sentence streamer flushes first clause early for instant chat voice`() {
        val streamer = com.example.voice.VoiceSentenceStreamer()
        val early = streamer.extractReadySentences("হ্যালো জান আমি শুনছি, আমি এখনই তোমার কাজটা করে দিচ্ছি")
        assertEquals(listOf("হ্যালো জান আমি শুনছি,"), early)
        // After the opening chunk, commas should no longer split mid-sentence
        val mid = streamer.extractReadySentences("হ্যালো জান আমি শুনছি, আমি এখনই তোমার কাজটা, ধীরেসুস্থে করে দিচ্ছি")
        assertEquals(emptyList<String>(), mid)
        val done = streamer.extractReadySentences("হ্যালো জান আমি শুনছি, আমি এখনই তোমার কাজটা, ধীরেসুস্থে করে দিচ্ছি।")
        assertEquals(listOf("আমি এখনই তোমার কাজটা, ধীরেসুস্থে করে দিচ্ছি।"), done)
    }

    private fun buildSyntheticVoiceWav(
        fundamentalHz: Double,
        harmonicWeights: DoubleArray,
        durationSec: Double = 1.4,
        sampleRate: Int = 16000,
        amplitude: Double = 14000.0
    ): ByteArray {
        val total = (sampleRate * durationSec).toInt()
        val pcm = ByteArray(total * 2)
        val weightSum = harmonicWeights.sum().coerceAtLeast(1.0)
        for (i in 0 until total) {
            val t = i.toDouble() / sampleRate
            // Slight natural vibrato so pitch variance behaves like real speech
            val modFreq = fundamentalHz * (1.0 + 0.018 * sin(2.0 * Math.PI * 4.5 * t))
            var v = 0.0
            for (h in harmonicWeights.indices) {
                v += harmonicWeights[h] * sin(2.0 * Math.PI * modFreq * (h + 1) * t)
            }
            val env = 0.8 + 0.2 * sin(2.0 * Math.PI * 3.0 * t)
            val s = ((v / weightSum) * amplitude * env).toInt().coerceIn(-32000, 32000).toShort()
            pcm[i * 2] = (s.toInt() and 0xFF).toByte()
            pcm[i * 2 + 1] = ((s.toInt() shr 8) and 0xFF).toByte()
        }
        return createWavBytesFromPcm(pcm, sampleRate = sampleRate)
    }

    @Test
    fun `speaker model encodes 32D embedding and separates owner known and unknown voices`() {
        val ownerWav1 = buildSyntheticVoiceWav(118.0, doubleArrayOf(1.0, 0.75, 0.45, 0.2, 0.1))
        val ownerWav2 = buildSyntheticVoiceWav(121.0, doubleArrayOf(1.0, 0.72, 0.42, 0.18, 0.09))
        val ownerTest = buildSyntheticVoiceWav(119.5, doubleArrayOf(1.0, 0.74, 0.44, 0.19, 0.1))
        val knownWav = buildSyntheticVoiceWav(225.0, doubleArrayOf(0.5, 1.0, 0.7, 0.55, 0.35, 0.25))
        val unknownWav = buildSyntheticVoiceWav(305.0, doubleArrayOf(0.25, 0.4, 0.85, 1.0, 0.9, 0.65, 0.4))

        val ownerFeat1 = com.example.voice.SpeakerModel.analyzeWavBytes(ownerWav1)
        val ownerFeat2 = com.example.voice.SpeakerModel.analyzeWavBytes(ownerWav2)
        val knownFeat = com.example.voice.SpeakerModel.analyzeWavBytes(knownWav)
        assertNotNull(ownerFeat1)
        assertNotNull(ownerFeat2)
        assertNotNull(knownFeat)

        val csv = com.example.voice.SpeakerModel.encodeEmbedding(ownerFeat1!!.embedding)
        assertTrue("Embedding CSV must stay under Firestore 1024-char limit, got ${csv.length}", csv.length <= 1024)
        val decoded = com.example.voice.SpeakerModel.decodeEmbedding(csv)
        assertEquals(com.example.voice.SPEAKER_EMBEDDING_DIM, decoded.size)
        assertTrue(com.example.voice.SpeakerModel.cosineSimilarity(ownerFeat1.embedding, decoded) > 0.999f)

        val ownerProfileBase = com.example.data.local.VoiceProfileEntity(
            id = 1L,
            name = "Roni",
            enrollmentPhrase = "Owner phrase",
            pitchMeanHz = ownerFeat1.pitchMeanHz,
            energyDb = ownerFeat1.energyDb,
            role = "OWNER",
            isAuthorized = true
        )
        val sample1 = com.example.data.local.SpeakerSampleEntity(
            id = 10L,
            profileId = 1L,
            label = "Sample 1",
            filePath = "",
            durationSec = ownerFeat1.durationSec,
            pitchHz = ownerFeat1.pitchMeanHz,
            energyDb = ownerFeat1.energyDb,
            qualityScore = ownerFeat1.qualityScore,
            embeddingCsv = com.example.voice.SpeakerModel.encodeEmbedding(ownerFeat1.embedding)
        )
        val sample2 = com.example.data.local.SpeakerSampleEntity(
            id = 11L,
            profileId = 1L,
            label = "Sample 2",
            filePath = "",
            durationSec = ownerFeat2!!.durationSec,
            pitchHz = ownerFeat2.pitchMeanHz,
            energyDb = ownerFeat2.energyDb,
            qualityScore = ownerFeat2.qualityScore,
            embeddingCsv = com.example.voice.SpeakerModel.encodeEmbedding(ownerFeat2.embedding)
        )
        val ownerProfile = com.example.voice.SpeakerModel.rebuildProfileFromSamples(ownerProfileBase, listOf(sample1, sample2))
        assertEquals(2, ownerProfile.sampleCount)
        assertTrue(ownerProfile.embeddingCsv.isNotBlank())

        val knownProfile = com.example.data.local.VoiceProfileEntity(
            id = 2L,
            name = "Friend",
            enrollmentPhrase = "Known phrase",
            role = "KNOWN",
            embeddingCsv = com.example.voice.SpeakerModel.encodeEmbedding(knownFeat!!.embedding),
            pitchMeanHz = knownFeat.pitchMeanHz,
            energyDb = knownFeat.energyDb,
            sampleCount = 1,
            isAuthorized = true
        )
        val profiles = listOf(ownerProfile, knownProfile)

        val ownerResult = com.example.voice.SpeakerModel.verifyWav(ownerTest, profiles, defaultThreshold = 0.78f)
        assertEquals(com.example.voice.SpeakerVerificationStatus.OWNER_VERIFIED, ownerResult.status)
        assertEquals("Roni", ownerResult.matchedName)
        assertTrue("Expected high owner similarity, got ${ownerResult.similarity}", ownerResult.similarity >= 0.85f)
        assertTrue(ownerResult.toAiContextNote().contains("OWNER"))

        val knownResult = com.example.voice.SpeakerModel.verifyWav(knownWav, profiles, defaultThreshold = 0.78f)
        assertEquals(com.example.voice.SpeakerVerificationStatus.KNOWN_SPEAKER, knownResult.status)
        assertEquals("Friend", knownResult.matchedName)
        assertTrue(knownResult.toAiContextNote().contains("KNOWN SPEAKER"))

        val unknownResult = com.example.voice.SpeakerModel.verifyWav(unknownWav, profiles, defaultThreshold = 0.78f)
        assertEquals(com.example.voice.SpeakerVerificationStatus.UNKNOWN_SPEAKER, unknownResult.status)
        assertTrue(unknownResult.toAiContextNote().contains("UNKNOWN"))

        // Rebuilding after deleting one sample updates sampleCount accurately
        val rebuiltAfterDelete = com.example.voice.SpeakerModel.rebuildProfileFromSamples(ownerProfile, listOf(sample1))
        assertEquals(1, rebuiltAfterDelete.sampleCount)
        val rebuiltEmpty = com.example.voice.SpeakerModel.rebuildProfileFromSamples(ownerProfile, emptyList())
        assertEquals(0, rebuiltEmpty.sampleCount)
        assertEquals("", rebuiltEmpty.embeddingCsv)
    }

    @Test
    fun `isVoiceQuotaOrLimitError detects quota billing and auth limit responses`() {
        assertTrue(com.example.voice.isVoiceQuotaOrLimitError("HTTP 429 Too Many Requests"))
        assertTrue(com.example.voice.isVoiceQuotaOrLimitError("HTTP 402 payment required"))
        assertTrue(com.example.voice.isVoiceQuotaOrLimitError("HTTP 401 invalid_api_key"))
        assertTrue(com.example.voice.isVoiceQuotaOrLimitError("Monthly quota exceeded for voice"))
        assertTrue(com.example.voice.isVoiceQuotaOrLimitError("Insufficient credits remaining"))
        assertTrue(com.example.voice.isVoiceQuotaOrLimitError("Rate limit hit, slow down"))
        assertTrue(com.example.voice.isVoiceQuotaOrLimitError("RESOURCE_EXHAUSTED"))
        assertTrue(com.example.voice.isVoiceQuotaOrLimitError("Character limit reached"))

        assertFalse(com.example.voice.isVoiceQuotaOrLimitError("Socket timeout connecting to host"))
        assertFalse(com.example.voice.isVoiceQuotaOrLimitError("HTTP 500 internal server error"))
        assertFalse(com.example.voice.isVoiceQuotaOrLimitError("HTTP 404 voice id not found"))
        assertFalse(com.example.voice.isVoiceQuotaOrLimitError("Unknown host exception"))
    }

    @Test
    fun `buildVoiceFailoverOrder rotates all configured providers and honors cooldowns`() {
        val elevenOrder = com.example.voice.buildVoiceFailoverOrder(
            preferredEngine = "ElevenLabs",
            hasCartesia = true,
            hasElevenPrimary = true,
            hasElevenBackup = true,
            hasMaya1 = true
        )
        assertEquals(
            listOf(
                com.example.voice.VoiceProviderId.ELEVENLABS_PRIMARY,
                com.example.voice.VoiceProviderId.ELEVENLABS_BACKUP,
                com.example.voice.VoiceProviderId.CARTESIA,
                com.example.voice.VoiceProviderId.MAYA1,
                com.example.voice.VoiceProviderId.GEMINI_NATURAL
            ),
            elevenOrder
        )

        val cartesiaOrder = com.example.voice.buildVoiceFailoverOrder(
            preferredEngine = "Cartesia",
            hasCartesia = true,
            hasElevenPrimary = true,
            hasElevenBackup = true,
            hasMaya1 = false
        )
        assertEquals(
            listOf(
                com.example.voice.VoiceProviderId.CARTESIA,
                com.example.voice.VoiceProviderId.ELEVENLABS_PRIMARY,
                com.example.voice.VoiceProviderId.ELEVENLABS_BACKUP,
                com.example.voice.VoiceProviderId.GEMINI_NATURAL
            ),
            cartesiaOrder
        )

        val mayaOrder = com.example.voice.buildVoiceFailoverOrder(
            preferredEngine = "Maya-1 Voice",
            hasCartesia = true,
            hasElevenPrimary = false,
            hasElevenBackup = true,
            hasMaya1 = true
        )
        assertEquals(
            listOf(
                com.example.voice.VoiceProviderId.MAYA1,
                com.example.voice.VoiceProviderId.CARTESIA,
                com.example.voice.VoiceProviderId.ELEVENLABS_BACKUP,
                com.example.voice.VoiceProviderId.GEMINI_NATURAL
            ),
            mayaOrder
        )

        val geminiOrder = com.example.voice.buildVoiceFailoverOrder(
            preferredEngine = "Gemini Natural",
            hasCartesia = true,
            hasElevenPrimary = true,
            hasElevenBackup = false,
            hasMaya1 = true
        )
        assertEquals(
            listOf(
                com.example.voice.VoiceProviderId.GEMINI_NATURAL,
                com.example.voice.VoiceProviderId.CARTESIA,
                com.example.voice.VoiceProviderId.ELEVENLABS_PRIMARY,
                com.example.voice.VoiceProviderId.MAYA1
            ),
            geminiOrder
        )

        // Cooldown rotation pushes exhausted providers behind healthy ones
        val cooldowns = mapOf(
            com.example.voice.VoiceProviderId.ELEVENLABS_PRIMARY to 200_000L,
            com.example.voice.VoiceProviderId.ELEVENLABS_BACKUP to 50_000L // expired
        )
        val rotated = com.example.voice.buildVoiceFailoverOrder(
            preferredEngine = "ElevenLabs",
            hasCartesia = true,
            hasElevenPrimary = true,
            hasElevenBackup = true,
            hasMaya1 = false,
            cooldownsMs = cooldowns,
            nowMs = 100_000L
        )
        assertEquals(
            listOf(
                com.example.voice.VoiceProviderId.ELEVENLABS_BACKUP,
                com.example.voice.VoiceProviderId.CARTESIA,
                com.example.voice.VoiceProviderId.GEMINI_NATURAL,
                com.example.voice.VoiceProviderId.ELEVENLABS_PRIMARY
            ),
            rotated
        )

        // If every configured provider is cooling down, preserve the original preferred order
        val allCooling = com.example.voice.VoiceProviderId.entries.associateWith { 500_000L }
        val fallbackOrder = com.example.voice.buildVoiceFailoverOrder(
            preferredEngine = "ElevenLabs",
            hasCartesia = true,
            hasElevenPrimary = true,
            hasElevenBackup = true,
            hasMaya1 = true,
            cooldownsMs = allCooling,
            nowMs = 100_000L
        )
        assertEquals(elevenOrder, fallbackOrder)
    }

    @Test
    fun `smart api key router detects any provider key regardless of field order`() {
        val mixed = com.example.core.SmartApiKeyRouter.routeApiKeys(
            listOf(
                "  \"sk_car_cartesia_123456\"  ",
                "https://voice.example.com/tts",
                "AIzaSyTestGeminiKeyValue1234567890",
                "sk_eleven_primary_1111",
                "sk_eleven_backup_2222"
            )
        )
        assertEquals("sk_car_cartesia_123456", mixed.cartesiaKey)
        assertEquals("https://voice.example.com/tts", mixed.maya1Url)
        assertEquals("AIzaSyTestGeminiKeyValue1234567890", mixed.geminiKey)
        assertEquals("sk_eleven_primary_1111", mixed.elevenLabsPrimaryKey)
        assertEquals("sk_eleven_backup_2222", mixed.elevenLabsBackupKey)
        assertEquals("ElevenLabs", mixed.preferredVoiceEngine)
        assertEquals(5, mixed.totalProvided)

        // Legacy 32-char hex ElevenLabs key + Bearer prefix token + duplicate dedup
        val legacy = com.example.core.SmartApiKeyRouter.routeApiKeys(
            listOf(
                "0123456789abcdef0123456789abcdef",
                "0123456789abcdef0123456789abcdef",
                "Bearer my_secret_token_99"
            )
        )
        assertEquals("0123456789abcdef0123456789abcdef", legacy.elevenLabsPrimaryKey)
        assertEquals("", legacy.elevenLabsBackupKey)
        assertEquals("my_secret_token_99", legacy.maya1BearerToken)
        assertEquals(2, legacy.totalProvided)

        // Cartesia-only selects Cartesia as primary voice engine
        val cartesiaOnly = com.example.core.SmartApiKeyRouter.routeApiKeys(listOf("sk_car_only_999"))
        assertEquals("Cartesia", cartesiaOnly.preferredVoiceEngine)

        // Empty list returns defaults
        val empty = com.example.core.SmartApiKeyRouter.routeApiKeys(listOf("", "   "))
        assertFalse(empty.hasAnyConfigured)
        assertEquals("Gemini Natural", empty.preferredVoiceEngine)

        // Unrecognized key with Maya URL present goes to Maya token; otherwise fills open voice slot
        val withUrl = com.example.core.SmartApiKeyRouter.routeApiKeys(
            listOf("https://my-host.test/tts", "custom_token_abc")
        )
        assertEquals("https://my-host.test/tts", withUrl.maya1Url)
        assertEquals("custom_token_abc", withUrl.maya1BearerToken)
        assertEquals("Maya-1 Voice", withUrl.preferredVoiceEngine)
    }

    @Test
    fun `gemini reply helpers prioritize working model filter thoughts and extract clean errors`() {
        assertEquals("gemini-3.8-flash", com.example.ai.resolveFallbackChatModel("gemini-3.5-flash-lite"))
        assertEquals("gemini-3.5-flash-lite", com.example.ai.resolveFallbackChatModel("gemini-4-hydrogen"))
        assertEquals("gemini-3.5-flash-lite", com.example.ai.resolveFallbackChatModel("gemini-3.8-flash"))

        assertEquals(
            listOf("gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-2.5-flash"),
            com.example.ai.buildCustomGeminiModelCandidates(preferred = "gemini-3.8-flash", cachedWorking = null)
        )
        assertEquals(
            listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-2.5-flash"),
            com.example.ai.buildCustomGeminiModelCandidates(preferred = "gemini-4-hydrogen", cachedWorking = "gemini-3.5-flash-lite")
        )

        assertEquals(
            "হ্যালো বন্ধু! আমি একদম ভালো আছি।",
            com.example.ai.joinNonThoughtParts(
                listOf(
                    "Internal reasoning step..." to true,
                    "হ্যালো বন্ধু! " to false,
                    "আমি একদম ভালো আছি।" to false
                )
            )
        )
        assertEquals("", com.example.ai.joinNonThoughtParts(listOf("Hidden thought" to true)))
        assertEquals("", com.example.ai.parseCustomGeminiReplyText("{invalid json"))
        assertEquals("HTTP 503", com.example.ai.extractGoogleRestErrorMessage("", 503))
    }

    @Test
    fun `voiceover-only router isolates gemini keys and preserves 5 elevenlabs voice keys`() {
        val fiveElevenKeys = com.example.core.SmartApiKeyRouter.routeVoiceoverApiKeys(
            listOf(
                "sk_eleven_1111",
                "sk_eleven_2222",
                "sk_eleven_3333",
                "sk_eleven_4444",
                "sk_eleven_5555"
            )
        )
        assertEquals("", fiveElevenKeys.geminiKey)
        assertEquals("sk_eleven_1111", fiveElevenKeys.elevenLabsPrimaryKey)
        assertEquals("sk_eleven_2222", fiveElevenKeys.elevenLabsBackupKey)
        assertEquals(listOf("sk_eleven_3333", "sk_eleven_4444", "sk_eleven_5555"), fiveElevenKeys.elevenLabsExtraKeys)
        assertTrue(fiveElevenKeys.hasAnyVoiceoverConfigured)
        assertEquals("ElevenLabs", fiveElevenKeys.preferredVoiceEngine)
        assertEquals(5, fiveElevenKeys.totalProvided)

        // Gemini key pasted into voiceover boxes is ignored and never stored into geminiKey
        val geminiIgnored = com.example.core.SmartApiKeyRouter.routeVoiceoverApiKeys(
            listOf(
                "AIzaSyAccidentallyPastedGeminiKey123456",
                "sk_car_cartesia_999"
            )
        )
        assertEquals("", geminiIgnored.geminiKey)
        assertEquals("sk_car_cartesia_999", geminiIgnored.cartesiaKey)
        assertTrue(geminiIgnored.hasAnyVoiceoverConfigured)
        assertEquals(1, geminiIgnored.totalProvided)

        val onlyGeminiIgnored = com.example.core.SmartApiKeyRouter.routeVoiceoverApiKeys(
            listOf("AIzaSyAccidentallyPastedGeminiKey123456")
        )
        assertEquals("", onlyGeminiIgnored.geminiKey)
        assertFalse(onlyGeminiIgnored.hasAnyVoiceoverConfigured)
        assertEquals(0, onlyGeminiIgnored.totalProvided)
    }

    @Test
    fun `zip api override pauses gemini and auto-resumes gemini when file removed`() {
        val extBotFile = com.example.core.SavedBotFile(
            id = "zip_api_1",
            fileName = "custom_openai.json",
            kind = "API Config",
            sizeBytes = 512L,
            extractedUrl = "https://api.openai.com/v1",
            extractedKey = "sk-proj-custom-external-999",
            extractedType = com.example.core.ApiSlotType.OPENAI_COMPAT,
            hasExecutableCode = false
        )
        val extSlot = extBotFile.toActiveExternalSlotDraft()!!.copy(id = "slot_1")

        // Active custom external file pauses Gemini immediately
        val pausedFromFile = com.example.core.evaluateApiRouting(
            activeSlotId = com.example.core.ApiSlotManager.DEFAULT_CLOUD_ID,
            configuredSlots = emptyList(),
            activeBotFile = extBotFile,
            customGeminiKey = "AIzaSyValidGeminiKey12345",
            firebaseReady = true,
            savedFileIds = setOf("zip_api_1")
        )
        assertTrue(pausedFromFile.isGeminiPaused)
        assertNotNull(pausedFromFile.externalOverrideSlot)

        // Active external slot backed by ZIP file also pauses Gemini
        val pausedFromSlot = com.example.core.evaluateApiRouting(
            activeSlotId = "slot_1",
            configuredSlots = listOf(extSlot),
            activeBotFile = null,
            customGeminiKey = "AIzaSyValidGeminiKey12345",
            firebaseReady = true,
            savedFileIds = setOf("zip_api_1")
        )
        assertTrue(pausedFromSlot.isGeminiPaused)

        // When ZIP/external file is deleted, Gemini automatically resumes if valid Gemini exists
        val resumedAfterDelete = com.example.core.evaluateApiRouting(
            activeSlotId = "slot_1",
            configuredSlots = listOf(extSlot),
            activeBotFile = null,
            customGeminiKey = "AIzaSyValidGeminiKey12345",
            firebaseReady = true,
            savedFileIds = emptySet()
        )
        assertFalse(resumedAfterDelete.isGeminiPaused)
        assertTrue(resumedAfterDelete.hasValidGeminiConfig)
        assertNull(resumedAfterDelete.externalOverrideSlot)
    }

    @Test
    fun `flash model female voice intro rule and owner speaker gate enforce strict rules`() {
        // Rule 1: Flash model & Female voice enforcement
        assertEquals("gemini-3.8-flash", com.example.ai.enforceGeminiFlashModel("gemini-4-hydrogen"))
        assertEquals("gemini-3.5-flash-lite", com.example.ai.enforceGeminiFlashModel("gemini-3.5-flash-lite"))
        assertEquals("Kore", com.example.data.local.enforceFemaleGeminiVoice("Charon"))
        assertEquals("Aoede", com.example.data.local.enforceFemaleGeminiVoice("Aoede"))
        assertEquals("Kore", ArfinSettings().geminiVoiceName)
        assertEquals(180_000L, com.example.voice.ArfinVoiceManager.AUTO_SLEEP_INACTIVITY_MS)
        assertEquals(
            "হ্যালো বন্ধু!",
            com.example.voice.sanitizeSpokenTranscript("Synthesize natural, human-sounding speech ### Director's Notes #### TRANSCRIPT হ্যালো বন্ধু!")
        )
        assertEquals(
            "আমি প্রস্তুত",
            com.example.voice.sanitizeSpokenTranscript("হিউম্যান টেক্সট আমি প্রস্তুত")
        )

        // Rule 4: Intro only once per session
        val firstTurn = com.example.ai.buildIntroRulePrompt("TURFA", introDelivered = false)
        assertTrue(firstTurn.contains("intro_delivered == false"))
        val secondTurn = com.example.ai.buildIntroRulePrompt("TURFA", introDelivered = true)
        assertTrue(secondTurn.contains("intro_delivered == true"))
        assertTrue(secondTurn.contains("NEVER repeat"))

        // Rule 2: Owner Voice Lock gate
        val ownerOk = com.example.voice.evaluateSpeakerGate(
            voiceRmsDb = -18f,
            verification = com.example.voice.SpeakerVerificationResult(
                status = com.example.voice.SpeakerVerificationStatus.OWNER_VERIFIED,
                matchedName = "Roni",
                similarity = 0.92f
            ),
            voiceRecognitionEnabled = true,
            hasEnrolledOwnerProfile = true,
            blockUnknownVoiceActions = true,
            isDeviceCommand = true,
            sessionOwnerLocked = false
        )
        assertTrue(ownerOk.allowed)
        assertTrue(ownerOk.verifiedOwner)

        val unknownBlocked = com.example.voice.evaluateSpeakerGate(
            voiceRmsDb = -18f,
            verification = com.example.voice.SpeakerVerificationResult(
                status = com.example.voice.SpeakerVerificationStatus.UNKNOWN_SPEAKER,
                similarity = 0.42f
            ),
            voiceRecognitionEnabled = true,
            hasEnrolledOwnerProfile = true,
            blockUnknownVoiceActions = true,
            isDeviceCommand = false,
            sessionOwnerLocked = true
        )
        assertFalse(unknownBlocked.allowed)

        val knownNonOwnerBlocked = com.example.voice.evaluateSpeakerGate(
            voiceRmsDb = -18f,
            verification = com.example.voice.SpeakerVerificationResult(
                status = com.example.voice.SpeakerVerificationStatus.KNOWN_SPEAKER,
                matchedName = "Friend",
                similarity = 0.84f
            ),
            voiceRecognitionEnabled = true,
            hasEnrolledOwnerProfile = true,
            blockUnknownVoiceActions = true,
            isDeviceCommand = false,
            sessionOwnerLocked = true
        )
        assertFalse(knownNonOwnerBlocked.allowed)

        // Text-only continuity
        val textMode = com.example.voice.evaluateSpeakerGate(
            voiceRmsDb = null,
            verification = null,
            voiceRecognitionEnabled = true,
            hasEnrolledOwnerProfile = true,
            blockUnknownVoiceActions = true,
            isDeviceCommand = false,
            sessionOwnerLocked = true
        )
        assertTrue(textMode.allowed)
        assertTrue(textMode.contextNote.contains("owner", ignoreCase = true))

        // Insufficient audio must NOT block normal listening
        val insufficientAllowed = com.example.voice.evaluateSpeakerGate(
            voiceRmsDb = -20f,
            verification = com.example.voice.SpeakerVerificationResult(
                status = com.example.voice.SpeakerVerificationStatus.INSUFFICIENT_AUDIO,
                similarity = 0f
            ),
            voiceRecognitionEnabled = true,
            hasEnrolledOwnerProfile = true,
            blockUnknownVoiceActions = true,
            isDeviceCommand = false,
            sessionOwnerLocked = false
        )
        assertTrue(insufficientAllowed.allowed)
    }

    @Test
    fun `teach rule extraction and cross platform auto reply package matching work accurately`() {
        val bnRule = com.example.ai.detectAndExtractTeachRule("মনে রাখো আমি সবসময় ভদ্রভাবে উত্তর চাই")
        assertNotNull(bnRule)
        assertEquals("আমি সবসময় ভদ্রভাবে উত্তর চাই", bnRule?.second)

        val enRule = com.example.ai.detectAndExtractTeachRule("Remember that I prefer Kotlin code")
        assertNotNull(enRule)
        assertEquals("I prefer Kotlin code", enRule?.second)

        val fromNowOn = com.example.ai.detectAndExtractTeachRule("এখন থেকে কেউ সালাম দিলে ওয়ালাইকুম আসসালাম বলবে")
        assertNotNull(fromNowOn)

        assertNull(com.example.ai.detectAndExtractTeachRule("আজকে আবহাওয়া কেমন?"))

        assertTrue(com.example.service.isAutoReplySupportedPackage("com.whatsapp"))
        assertTrue(com.example.service.isAutoReplySupportedPackage("com.facebook.orca"))
        assertTrue(com.example.service.isAutoReplySupportedPackage("com.instagram.android"))
        assertTrue(com.example.service.isAutoReplySupportedPackage("org.telegram.messenger"))
        assertTrue(com.example.service.isAutoReplySupportedPackage("com.google.android.apps.messaging"))
        assertFalse(com.example.service.isAutoReplySupportedPackage("com.android.calculator2"))
        assertFalse(ArfinSettings().autoReplyEnabled)
        assertEquals("", ArfinSettings().userCallName)
    }

    @Test
    fun `custom user call name extraction recognizes Bengali and English requests`() {
        assertEquals("বস", com.example.ai.detectAndExtractUserCallName("আমাকে বস বলে ডাকো"))
        assertEquals("স্যার", com.example.ai.detectAndExtractUserCallName("আমাকে এখন থেকে স্যার বলে ডাকবে"))
        assertEquals("রাহিম", com.example.ai.detectAndExtractUserCallName("আমার নাম রাহিম"))
        assertEquals("Boss", com.example.ai.detectAndExtractUserCallName("call me Boss"))
        assertEquals("Rony", com.example.ai.detectAndExtractUserCallName("My name is Rony"))
        assertNull(com.example.ai.detectAndExtractUserCallName("আজকের আবহাওয়া কেমন?"))
    }
}

