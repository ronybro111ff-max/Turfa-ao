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

        assertTrue(com.example.ai.isAudioMimeType("audio/L16;codec=pcm;rate=24000"))
        assertTrue(com.example.ai.isAudioMimeType("audio/wav"))
        assertTrue(com.example.ai.isAudioMimeType("audio/mpeg"))
        assertFalse(com.example.ai.isAudioMimeType("text/plain"))

        assertTrue(com.example.ai.isNonRetryableAppCheckError(newServerException("403 App Check token is invalid")))
        assertFalse(com.example.ai.isNonRetryableAppCheckError(newServerException("404 Model not found")))

        assertTrue(com.example.ai.isModelUnavailableOrRetiredError(newServerException("404 models/gemini-3.1-flash-tts-preview is not found")))
        assertTrue(com.example.ai.isModelUnavailableOrRetiredError(IllegalStateException("This model has been shut down")))
        assertFalse(com.example.ai.isModelUnavailableOrRetiredError(newServerException("403 App Check token is invalid")))
    }

    @Test
    fun `voice sentence streamer flushes short unpunctuated Bengali reply`() {
        val streamer = com.example.voice.VoiceSentenceStreamer()
        assertEquals(emptyList<String>(), streamer.extractReadySentences("হ্যাঁ আমি শুনছি"))
        assertEquals("হ্যাঁ আমি শুনছি", streamer.flushRemaining("হ্যাঁ আমি শুনছি"))
    }
}
