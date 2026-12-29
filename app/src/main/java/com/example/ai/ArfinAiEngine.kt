package com.example.ai

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.example.core.ApiSlotConfig
import com.example.core.ApiSlotType
import com.example.data.local.ArfinSettings
import com.example.data.local.MemoryFactEntity
import com.example.data.local.MessageEntity
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.AspectRatio
import com.google.firebase.ai.type.ImageConfig
import com.google.firebase.ai.type.ImagePart
import com.google.firebase.ai.type.ImageSize
import com.google.firebase.ai.type.InlineDataPart
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.SpeechConfig
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.UnknownException
import com.google.firebase.ai.type.Voice
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLException

private const val TAG = "ArfinAiEngine"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val VOICE_PRIMARY_TIMEOUT_MS = 12_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L
private const val IMAGE_TIMEOUT_MS = 60_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)
private val TRANSIENT_CAUSE_PHRASES = listOf(
    "timeout",
    "timed out",
    "connection",
    "reset",
    "eof",
    "broken pipe",
    "stream",
    "network",
    "unavailable",
    "unable to resolve host",
)

data class AgentStepPlan(
    val title: String,
    val tool: String,
    val detail: String,
    val requiresConfirmation: Boolean
)

data class AgentPlanResult(
    val summary: String,
    val steps: List<AgentStepPlan>
)

data class WhiteboardLesson(
    val topic: String,
    val explanation: String,
    val formulas: List<String>,
    val diagramNodes: List<String>,
    val practiceQuestion: String
)

data class ScreenActionStep(
    val action: String,
    val target: String = "",
    val text: String = "",
    val xPct: Float = 0.5f,
    val yPct: Float = 0.5f,
    val delayMs: Long = 650L
)

data class ScreenActionPlan(
    val isDeviceAction: Boolean,
    val replyBengali: String,
    val steps: List<ScreenActionStep>
)

internal fun causeChain(error: Throwable): List<Throwable> {
    val visited = LinkedHashSet<Throwable>()
    var cur: Throwable? = error
    while (cur != null && visited.size < 8 && visited.add(cur)) {
        cur = cur.cause
    }
    return visited.toList()
}

internal fun isTransientAiFailure(e: Throwable): Boolean {
    if (e is RequestTimeoutException || e is QuotaExceededException) {
        return true
    }
    if (e is ServerException) {
        val message = e.message.orEmpty().lowercase()
        if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
            return false
        }
        return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
            TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
    }
    val causes = causeChain(e)
    val hasTransientCause = causes.any { c ->
        c is IOException ||
            c is TimeoutException ||
            c::class.java.simpleName.contains("Serialization", ignoreCase = true) ||
            TRANSIENT_CAUSE_PHRASES.any { phrase -> c.message.orEmpty().lowercase().contains(phrase) }
    }
    if (e is UnknownException) {
        return hasTransientCause
    }
    return hasTransientCause
}

fun formatAiErrorMessage(error: Throwable): String {
    val causes = causeChain(error)
    val root = causes.lastOrNull() ?: error

    causes.firstOrNull { it is UnknownHostException || it is ConnectException }?.let { netErr ->
        val detail = netErr.message?.takeIf { it.isNotBlank() } ?: netErr::class.simpleName
        return "Network unreachable: unable to connect to AI service ($detail). Check internet access."
    }
    causes.firstOrNull { it is SocketTimeoutException }?.let { timeoutErr ->
        val detail = timeoutErr.message?.takeIf { it.isNotBlank() } ?: "socket timeout"
        return "AI connection timed out ($detail). Please retry."
    }
    causes.firstOrNull { it is SSLException }?.let { sslErr ->
        val detail = sslErr.message?.takeIf { it.isNotBlank() } ?: sslErr::class.simpleName
        return "Secure AI connection error ($detail). Check device date, time, or network."
    }

    val baseMessage = error.localizedMessage?.takeIf { it.isNotBlank() }
        ?: error.message?.takeIf { it.isNotBlank() }
        ?: error::class.simpleName
        ?: "AI request failed."

    val cause = causes.drop(1).firstOrNull()
    if (error is UnknownException && cause != null) {
        val causeText = "${cause::class.simpleName}: ${cause.message ?: "no details"}"
        return "$baseMessage ($causeText)"
    }
    if (root !== error) {
        val rootMsg = root.message?.takeIf { it.isNotBlank() }
        val rootLabel = if (rootMsg != null) "${root::class.simpleName}: $rootMsg" else root::class.simpleName
        if (!rootLabel.isNullOrBlank() && !baseMessage.contains(rootLabel, ignoreCase = true)) {
            return "$baseMessage ($rootLabel)"
        }
    }
    return baseMessage
}

internal fun sanitizeChatHistoryTurns(
    history: List<MessageEntity>,
    maxMessages: Int = 14
): List<Pair<String, String>> {
    val merged = mutableListOf<Pair<String, String>>()
    for (msg in history.takeLast(maxMessages)) {
        val text = msg.content.trim()
        if (text.isEmpty()) continue
        val role = if (msg.role == "user") "user" else "model"
        val last = merged.lastOrNull()
        if (last != null && last.first == role) {
            merged[merged.lastIndex] = role to "${last.second}\n\n$text"
        } else {
            merged.add(role to text)
        }
    }
    while (merged.firstOrNull()?.first == "model") {
        merged.removeAt(0)
    }
    while (merged.lastOrNull()?.first == "user") {
        merged.removeAt(merged.lastIndex)
    }
    return merged
}

internal suspend fun <T> executeWithTimeoutFailover(
    primaryTimeoutMs: Long = PRIMARY_TIMEOUT_MS,
    fallbackTimeoutMs: Long = FALLBACK_TIMEOUT_MS,
    onWarn: (String, Throwable) -> Unit = { msg, err -> Log.w(TAG, msg, err) },
    runPrimary: suspend () -> T,
    runFallback: suspend () -> T
): T {
    try {
        return withTimeout(primaryTimeoutMs) { runPrimary() }
    } catch (e: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        onWarn("Primary model timed out after ${primaryTimeoutMs}ms; failing over", e)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (!isTransientAiFailure(e)) throw e
        onWarn("Primary model transient failure; failing over: ${formatAiErrorMessage(e)}", e)
    }
    return withTimeout(fallbackTimeoutMs) { runFallback() }
}

internal suspend fun streamOrUnaryText(
    streamFlow: Flow<String?>,
    unaryFallback: suspend () -> String?,
    onAccumulated: suspend (String) -> Unit,
    onWarn: (String, Throwable) -> Unit = { msg, err -> Log.w(TAG, msg, err) }
): String {
    val buffer = StringBuilder()
    try {
        streamFlow.collect { delta ->
            if (!delta.isNullOrEmpty()) {
                buffer.append(delta)
                onAccumulated(buffer.toString())
            }
        }
        if (buffer.isNotBlank()) {
            return buffer.toString()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // If SSE streaming hits an unexpected stream/parser error before yielding text, retry unary once.
        if (buffer.isNotEmpty() || e !is UnknownException) {
            throw e
        }
        onWarn("Stream failed with UnknownException; retrying unary call: ${formatAiErrorMessage(e)}", e)
    }
    val unaryText = unaryFallback().orEmpty()
    if (unaryText.isNotEmpty()) {
        buffer.clear()
        buffer.append(unaryText)
        onAccumulated(unaryText)
    }
    return buffer.toString()
}

class ArfinAiEngine(
    private val apiRouteResolver: ((ArfinSettings) -> Pair<String, ApiSlotConfig?>)? = null
) {

    private val restClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    private val ttsRestClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(okhttp3.ConnectionPool(4, 5, TimeUnit.MINUTES))
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    @Volatile
    private var lastWorkingRestModel: String? = null

    private val fallbackImageModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-nano-banana-2.1",
            generationConfig = generationConfig {
                responseModalities = listOf(ResponseModality.IMAGE)
            }
        )
    }

    private fun resolveThinkingLevel(modelName: String): ThinkingLevel = when (modelName) {
        "gemini-3.5-flash-lite" -> ThinkingLevel.MINIMAL
        "gemini-4-argon" -> ThinkingLevel.LOW
        "gemini-3.8-flash" -> ThinkingLevel.LOW
        else -> ThinkingLevel.LOW // gemini-4-hydrogen requires LOW/MEDIUM/HIGH (MINIMAL throws HTTP 400)
    }

    private fun buildSystemInstructionText(
        settings: ArfinSettings,
        memories: List<MemoryFactEntity>,
        speakerContext: String = ""
    ): String {
        val memoryBlock = if (settings.longTermMemoryEnabled && memories.isNotEmpty()) {
            memories.joinToString("\n") { "- [${it.category}] ${it.title}: ${it.content}" }
        } else {
            "None stored yet."
        }
        val lengthGuidance = when (settings.responseLength) {
            "Short" -> "Keep replies concise and direct (2-4 sentences unless code/steps are requested)."
            "Long" -> "Provide thorough, well-structured explanations with clear headings and examples."
            else -> "Keep replies clear, balanced, and helpful."
        }
        val languageGuidance = when (settings.defaultResponseLanguage) {
            "Bengali" -> "CRITICAL TONE & VOICE RULE (Maya Style / Nusu AI): Respond ONLY in warm, affectionate, emotionally expressive, and intimate conversational Bengali (যেমন: 'ওয়ালাইকুম আসসালাম জান, আমি তো ভালো আছি... তুমি কেমন আছো? কী করছো এখন? বলো কী কথা...'), exactly like Maya or Nusu AI talking naturally with human feelings, warmth, and emotion. Even if the user writes Banglish or short English, answer warmly in natural বাংলা."
            "Hindi" -> "Respond primarily in natural Hindi (हिन्दी) unless the user asks for another language."
            "English" -> "Respond in English unless asked to translate."
            else -> "Detect the user's language, defaulting to natural Bengali (বাংলা) with Maya-style warm emotional tone when ambiguous."
        }
        val personalityGuidance = when (settings.personalityMode) {
            "Professional" -> "Adopt an executive, crisp, and composed professional tone."
            "Technical" -> "Adopt a senior systems-engineer precision tone with accurate technical terminology."
            "Energetic" -> "Adopt an upbeat, motivating, high-energy assistant tone."
            "Calm" -> "Adopt a soothing, mindful, unhurried, and reassuring tone."
            else -> "Adopt a warm, intelligent, approachable personal assistant tone."
        }

        val emotionBlock = ArfinEmotionEngine.buildEmotionPromptInstruction(settings)

        val speakerSection = if (speakerContext.isNotBlank()) {
            "\nSpeaker recognition status:\n$speakerContext"
        } else {
            ""
        }

        return """
            You are ${settings.assistantName}, a personal intelligent Android AI companion ("${settings.assistantName} AI", made by Roni).
            CRITICAL IDENTITY RULE: Always identify ONLY as ${settings.assistantName} (created by Roni). NEVER say you are Gemini, Google, or any other AI brand.
            Personality: $personalityGuidance
            $emotionBlock
            Language rule: $languageGuidance
            Style rule: $lengthGuidance (${settings.responseStyle} style)
            User long-term memory context:
            $memoryBlock$speakerSection
            Be truthful: distinguish verified facts from uncertain estimates and never fabricate tool execution results.
        """.trimIndent()
    }

    private fun createChatModel(
        modelName: String,
        settings: ArfinSettings,
        memories: List<MemoryFactEntity>,
        extraInstruction: String = "",
        speakerContext: String = ""
    ): GenerativeModel {
        val sysText = buildSystemInstructionText(settings, memories, speakerContext) +
            if (extraInstruction.isNotBlank()) "\n\n$extraInstruction" else ""
        check(isFirebaseReady()) {
            "Firebase এই APK-তে initialize হয়নি। Settings-এ Gemini API Key বসাও অথবা app/google-services.json সহ APK বিল্ড করো।"
        }
        return Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                temperature = settings.temperature.coerceIn(0.0f, 1.0f)
                thinkingConfig = thinkingConfig {
                    thinkingLevel = resolveThinkingLevel(modelName)
                }
            },
            systemInstruction = content("system") { text(sysText) }
        )
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T
    ): T = executeWithTimeoutFailover(
        runPrimary = { block(primary) },
        runFallback = { block(fallback) }
    )

    fun streamChat(
        userMessage: String,
        history: List<MessageEntity>,
        settings: ArfinSettings,
        memories: List<MemoryFactEntity>,
        extraContext: String = "",
        customApiKey: String = "",
        activeApiSlot: ApiSlotConfig? = null,
        voiceFastMode: Boolean = false,
        speakerContext: String = ""
    ): Flow<String> = channelFlow {
        val primaryName = settings.selectedModel.ifBlank { "gemini-4-hydrogen" }
        val voiceHint = if (voiceFastMode) {
            "INSTANT VOICE RULE: Start immediately with a short, warm opening phrase (3-8 words followed by '।' or ',' or '!') so voice playback begins right away, then complete your helpful answer concisely. No markdown, no lists, no bullet symbols."
        } else {
            ""
        }
        val combinedInstruction = listOf(extraContext, voiceHint).filter { it.isNotBlank() }.joinToString("\n\n")

        val resolvedPair = if (activeApiSlot == null && customApiKey.isBlank()) {
            apiRouteResolver?.invoke(settings)
        } else {
            null
        }
        val effectiveSlot = activeApiSlot?.takeIf { it.isConfigured() }
            ?: resolvedPair?.second?.takeIf { it.isConfigured() }
        val cleanCustomKey = (if (customApiKey.isNotBlank()) customApiKey else resolvedPair?.first.orEmpty()).trim()

        // 1. Custom API slot routing (with safe fallback to built-in Firebase AI Logic if a Gemini slot fails)
        if (effectiveSlot != null) {
            val slotModel = effectiveSlot.modelName.ifBlank { primaryName }
            val slotError: Throwable? = try {
                val slotReply = when (effectiveSlot.type) {
                    ApiSlotType.GEMINI_KEY -> callCustomGeminiRestChat(
                        apiKey = effectiveSlot.apiKey,
                        userMessage = userMessage,
                        history = history,
                        settings = settings,
                        memories = memories,
                        extraContext = combinedInstruction,
                        preferredModel = slotModel,
                        speakerContext = speakerContext
                    )
                    ApiSlotType.OPENAI_COMPAT, ApiSlotType.GROK_API -> callOpenAiCompatibleChat(
                        slot = effectiveSlot,
                        userMessage = userMessage,
                        history = history,
                        settings = settings,
                        memories = memories,
                        extraContext = combinedInstruction,
                        speakerContext = speakerContext
                    )
                    ApiSlotType.CUSTOM_REST -> callCustomRestChat(
                        slot = effectiveSlot,
                        userMessage = userMessage
                    )
                }
                if (slotReply.isNotBlank()) {
                    send(slotReply)
                    return@channelFlow
                }
                IllegalStateException("${effectiveSlot.effectiveLabel()} থেকে কোনো উত্তর পাওয়া যায়নি।")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
            if (effectiveSlot.type != ApiSlotType.GEMINI_KEY || !isFirebaseReady()) {
                throw slotError ?: IllegalStateException("${effectiveSlot.effectiveLabel()} থেকে কোনো উত্তর পাওয়া যায়নি।")
            }
            Log.w(TAG, "Custom Gemini slot failed (${slotError?.message}); falling back to Firebase AI Logic")
        }

        // 2. Custom standalone Gemini API key (with automatic failover to Firebase AI Logic if quota/key fails)
        var customKeyError: Throwable? = null
        if (cleanCustomKey.isNotBlank()) {
            try {
                val restReply = callCustomGeminiRestChat(
                    apiKey = cleanCustomKey,
                    userMessage = userMessage,
                    history = history,
                    settings = settings,
                    memories = memories,
                    extraContext = combinedInstruction,
                    preferredModel = primaryName,
                    speakerContext = speakerContext
                )
                if (restReply.isNotBlank()) {
                    send(restReply)
                    return@channelFlow
                }
                customKeyError = IllegalStateException("Custom Gemini API Key থেকে কোনো উত্তর পাওয়া যায়নি।")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                customKeyError = e
                Log.w(TAG, "Custom Gemini REST key failed (${e.message}); checking Firebase AI Logic fallback")
            }
            if (!isFirebaseReady()) {
                throw customKeyError
            }
        }

        if (!isFirebaseReady()) {
            throw IllegalStateException(
                "Firebase এই APK-তে initialize হয়নি। Settings বা Setup-এ তোমার Gemini API Key বসাও, অথবা app/google-services.json সহ APK বিল্ড করো।"
            )
        }

        val fallbackName = resolveFallbackChatModel(primaryName)
        val primary = createChatModel(primaryName, settings, memories, combinedInstruction, speakerContext)
        val fallback = createChatModel(fallbackName, settings, memories, combinedInstruction, speakerContext)

        val chatHistory = if (settings.conversationMemoryEnabled) {
            sanitizeChatHistoryTurns(history).map { (role, text) ->
                content(role) { text(text) }
            }
        } else emptyList()

        val turnTimeoutMs = if (voiceFastMode) VOICE_PRIMARY_TIMEOUT_MS else PRIMARY_TIMEOUT_MS
        val result = executeWithTimeoutFailover(
            primaryTimeoutMs = turnTimeoutMs,
            fallbackTimeoutMs = FALLBACK_TIMEOUT_MS,
            runPrimary = {
                if (settings.streamingEnabled) {
                    streamOrUnaryText(
                        streamFlow = kotlinx.coroutines.flow.flow {
                            val chat = primary.startChat(history = chatHistory)
                            chat.sendMessageStream(userMessage).collect { emit(it.text) }
                        },
                        unaryFallback = {
                            val chat = primary.startChat(history = chatHistory)
                            chat.sendMessage(userMessage).text
                        },
                        onAccumulated = { accumulated -> send(accumulated) }
                    )
                } else {
                    val chat = primary.startChat(history = chatHistory)
                    val full = chat.sendMessage(userMessage).text.orEmpty()
                    if (full.isNotEmpty()) send(full)
                    full
                }
            },
            runFallback = {
                if (settings.streamingEnabled) {
                    streamOrUnaryText(
                        streamFlow = kotlinx.coroutines.flow.flow {
                            val chat = fallback.startChat(history = chatHistory)
                            chat.sendMessageStream(userMessage).collect { emit(it.text) }
                        },
                        unaryFallback = {
                            val chat = fallback.startChat(history = chatHistory)
                            chat.sendMessage(userMessage).text
                        },
                        onAccumulated = { accumulated -> send(accumulated) }
                    )
                } else {
                    val chat = fallback.startChat(history = chatHistory)
                    val full = chat.sendMessage(userMessage).text.orEmpty()
                    if (full.isNotEmpty()) send(full)
                    full
                }
            }
        )
        if (result.isBlank()) {
            throw IllegalStateException("Model returned an empty response.")
        }
    }

    suspend fun transcribeAudioClip(
        audioBytes: ByteArray,
        mimeType: String = "audio/mp4",
        languageHint: String = "Auto-Detect",
        customApiKey: String = ""
    ): String {
        if (audioBytes.isEmpty()) return ""
        val instruction = "Listen carefully and transcribe every spoken word verbatim in the speaker's exact language " +
            "(Bengali script for Bengali speech, English for English, Hindi for Hindi, or mixed). " +
            "Language hint: $languageHint. Short words like হ্যালো, হ্যাঁ, না, কি খবর MUST be transcribed. " +
            "Output ONLY the spoken transcript with no quotes, labels, or explanations. " +
            "If there is truly only silence or pure static with zero human speech, output an empty string."

        val cleanKey = customApiKey.trim()
        if (cleanKey.isNotBlank()) {
            val customResult = runCatching {
                sanitizeVoiceTranscript(
                    callCustomGeminiRestAudioTranscribe(cleanKey, audioBytes, mimeType, instruction)
                )
            }
            if (customResult.isSuccess) return customResult.getOrThrow()
            Log.w(TAG, "Custom audio transcribe failed (${customResult.exceptionOrNull()?.message}); checking Firebase fallback")
            if (!isFirebaseReady()) throw customResult.exceptionOrNull()!!
        }

        if (!isFirebaseReady()) {
            throw IllegalStateException(
                "Firebase এই APK-তে initialize হয়নি। Settings-এ Gemini API Key বসাও অথবা app/google-services.json সহ APK বিল্ড করো।"
            )
        }

        // Fast primary model (MINIMAL thinking) so voice replies send almost immediately
        val primary = Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.MINIMAL }
            }
        )
        val fallback = Firebase.ai.generativeModel(
            modelName = "gemini-3.8-flash",
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig { thinkingLevel = ThinkingLevel.LOW }
            }
        )
        val prompt = content {
            inlineData(audioBytes, mimeType)
            text(instruction)
        }
        val raw = runWithFallback(primary, fallback) { model ->
            withTimeout(12_000L) {
                streamOrUnaryText(
                    streamFlow = kotlinx.coroutines.flow.flow {
                        model.generateContentStream(prompt).collect { emit(it.text) }
                    },
                    unaryFallback = { model.generateContent(prompt).text },
                    onAccumulated = {}
                )
            }
        }
        return sanitizeVoiceTranscript(raw)
    }

    private suspend fun callCustomGeminiRestAudioTranscribe(
        apiKey: String,
        audioBytes: ByteArray,
        mimeType: String,
        instruction: String
    ): String = withContext(Dispatchers.IO) {
        val b64 = Base64.encodeToString(audioBytes, Base64.NO_WRAP)
        val parts = JSONArray().apply {
            put(JSONObject().put("inlineData", JSONObject().apply {
                put("mimeType", mimeType)
                put("data", b64)
            }))
            put(JSONObject().put("text", instruction))
        }
        val bodyObj = JSONObject().put(
            "contents",
            JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", parts)
            })
        )
        var lastError: Throwable? = null
        for (modelName in customGeminiModelCandidates("gemini-4-hydrogen", lastWorkingRestModel)) {
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent")
                .header("x-goog-api-key", apiKey)
                .post(bodyObj.toString().toRequestBody("application/json".toMediaType()))
                .build()
            try {
                restClient.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val errMsg = extractGoogleRestErrorMessage(raw, resp.code)
                        val err = IllegalStateException("Custom audio HTTP ${resp.code}: $errMsg")
                        lastError = err
                        if (resp.code == 401 || resp.code == 403) throw err
                        return@use
                    }
                    val transcript = parseCustomGeminiReplyText(raw)
                    if (transcript.isNotBlank()) {
                        lastWorkingRestModel = modelName
                        return@withContext transcript
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                val msg = e.message.orEmpty()
                if ("HTTP 401" in msg || "HTTP 403" in msg) throw e
                Log.w(TAG, "Custom audio REST ($modelName) failed: $msg")
            }
        }
        throw lastError ?: IllegalStateException("Custom audio transcription failed.")
    }

    suspend fun testApiSlot(slot: ApiSlotConfig, settings: ArfinSettings): String {
        require(slot.isConfigured()) { "আগে সঠিক API URL / Key বসাও।" }
        val ping = "Hello! Please reply with a brief 1-sentence greeting in Bengali."
        return when (slot.type) {
            ApiSlotType.GEMINI_KEY -> callCustomGeminiRestChat(
                apiKey = slot.apiKey,
                userMessage = ping,
                history = emptyList(),
                settings = settings,
                memories = emptyList(),
                extraContext = "",
                preferredModel = slot.modelName.ifBlank { settings.selectedModel.ifBlank { "gemini-3.8-flash" } }
            )
            ApiSlotType.OPENAI_COMPAT, ApiSlotType.GROK_API -> callOpenAiCompatibleChat(
                slot = slot,
                userMessage = ping,
                history = emptyList(),
                settings = settings,
                memories = emptyList(),
                extraContext = ""
            )
            ApiSlotType.CUSTOM_REST -> callCustomRestChat(slot, ping)
        }
    }

    private suspend fun callOpenAiCompatibleChat(
        slot: ApiSlotConfig,
        userMessage: String,
        history: List<MessageEntity>,
        settings: ArfinSettings,
        memories: List<MemoryFactEntity>,
        extraContext: String,
        speakerContext: String = ""
    ): String = withContext(Dispatchers.IO) {
        val base = slot.effectiveEndpoint().trim().trimEnd('/')
        require(base.startsWith("http://") || base.startsWith("https://")) { "Valid http/https Base URL required." }
        val url = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"

        val messagesArr = JSONArray().apply {
            val sysText = buildSystemInstructionText(settings, memories, speakerContext) +
                if (extraContext.isNotBlank()) "\n\n$extraContext" else ""
            put(JSONObject().put("role", "system").put("content", sysText))
            if (settings.conversationMemoryEnabled) {
                sanitizeChatHistoryTurns(history).takeLast(12).forEach { (role, text) ->
                    val mapped = if (role == "model") "assistant" else "user"
                    put(JSONObject().put("role", mapped).put("content", text))
                }
            }
            put(JSONObject().put("role", "user").put("content", userMessage))
        }

        val payload = JSONObject().apply {
            put("model", slot.effectiveModel())
            put("messages", messagesArr)
            put("temperature", settings.temperature.coerceIn(0.0f, 1.0f))
        }

        val req = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer ${slot.apiKey.trim()}")
            .header("User-Agent", "ARFIN-AI-Android/1.0")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        restClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("${slot.effectiveLabel()} HTTP ${resp.code}: ${body.take(160)}")
            }
            val json = JSONObject(body)
            val content = json.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                .orEmpty()
                .trim()
            if (content.isBlank()) throw IllegalStateException("${slot.effectiveLabel()} returned empty content.")
            content
        }
    }

    private suspend fun callCustomRestChat(
        slot: ApiSlotConfig,
        userMessage: String
    ): String = withContext(Dispatchers.IO) {
        val url = slot.endpointUrl.trim()
        require(url.startsWith("http://") || url.startsWith("https://")) { "Valid http/https endpoint URL required." }

        val payload = JSONObject().apply {
            put("text", userMessage)
            put("message", userMessage)
            if (slot.modelName.isNotBlank()) put("model", slot.modelName.trim())
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("User-Agent", "ARFIN-AI-Android/1.0")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (slot.apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${slot.apiKey.trim()}")
        }

        restClient.newCall(reqBuilder.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("${slot.effectiveLabel()} HTTP ${resp.code}: ${body.take(160)}")
            }
            parseGenericApiReply(body)
        }
    }

    private fun parseGenericApiReply(body: String): String {
        val trimmed = body.trim()
        if (trimmed.isBlank()) return ""
        return try {
            val obj = JSONObject(trimmed)
            val direct = listOf("message", "reply", "response", "text", "answer", "output", "result")
                .firstNotNullOfOrNull { key ->
                    val raw = obj.opt(key)
                    if (raw is String && raw.isNotBlank()) raw.trim() else null
                }
            if (!direct.isNullOrBlank()) return direct
            obj.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.let { it.optJSONObject("message")?.optString("content") ?: it.optString("text") }
                ?.takeIf { it.isNotBlank() }
                ?.trim()
                ?: trimmed.take(2000)
        } catch (_: Exception) {
            trimmed.take(2000)
        }
    }

    private suspend fun callCustomGeminiRestChat(
        apiKey: String,
        userMessage: String,
        history: List<MessageEntity>,
        settings: ArfinSettings,
        memories: List<MemoryFactEntity>,
        extraContext: String,
        preferredModel: String = settings.selectedModel,
        speakerContext: String = ""
    ): String = withContext(Dispatchers.IO) {
        val sysText = buildSystemInstructionText(settings, memories, speakerContext) +
            if (extraContext.isNotBlank()) "\n\n$extraContext" else ""
        val turns = if (settings.conversationMemoryEnabled) sanitizeChatHistoryTurns(history) else emptyList()
        val contentsArr = JSONArray().apply {
            turns.forEach { (role, txt) ->
                put(JSONObject().apply {
                    put("role", role)
                    put("parts", JSONArray().put(JSONObject().put("text", txt)))
                })
            }
            put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", userMessage)))
            })
        }
        val bodyObj = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", sysText)))
            })
            put("contents", contentsArr)
            put("generationConfig", JSONObject().apply {
                put("temperature", settings.temperature.coerceIn(0.0f, 1.0f).toDouble())
            })
        }

        var lastError: Throwable? = null
        val candidates = customGeminiModelCandidates(preferredModel, lastWorkingRestModel)
        for (modelName in candidates) {
            val thinkingTag = if (modelName == "gemini-3.5-flash-lite") "MINIMAL" else "LOW"
            for (includeThinking in listOf(true, false)) {
                val requestBody = JSONObject(bodyObj.toString()).apply {
                    if (includeThinking) {
                        getJSONObject("generationConfig").put(
                            "thinkingConfig",
                            JSONObject().put("thinkingLevel", thinkingTag)
                        )
                    }
                }
                val req = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent")
                    .header("x-goog-api-key", apiKey.trim())
                    .post(requestBody.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                var retryWithoutThinking = false
                try {
                    restClient.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            val errMsg = extractGoogleRestErrorMessage(raw, resp.code)
                            val err = IllegalStateException("Gemini API HTTP ${resp.code} ($modelName): $errMsg")
                            lastError = err
                            if (resp.code == 401 || resp.code == 403) {
                                throw err
                            }
                            if (resp.code == 400 && includeThinking &&
                                errMsg.contains("thinking", ignoreCase = true)
                            ) {
                                retryWithoutThinking = true
                                return@use
                            }
                            Log.w(TAG, "Custom Gemini REST HTTP ${resp.code} on $modelName: $errMsg")
                            return@use
                        }
                        val reply = parseCustomGeminiReplyText(raw)
                        if (reply.isNotBlank()) {
                            lastWorkingRestModel = modelName
                            return@withContext reply
                        }
                        lastError = IllegalStateException("Gemini API ($modelName) returned an empty response.")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    val msg = e.message.orEmpty()
                    if ("HTTP 401" in msg || "HTTP 403" in msg) throw e
                    Log.w(TAG, "Custom Gemini REST ($modelName) failed: $msg")
                }
                if (!retryWithoutThinking) break
            }
        }
        throw lastError ?: IllegalStateException("Custom Gemini API returned no response.")
    }

    private fun isFirebaseReady(): Boolean =
        runCatching { com.google.firebase.FirebaseApp.getInstance() }.isSuccess

    private fun resolveCustomGeminiKey(settings: ArfinSettings): String =
        apiRouteResolver?.invoke(settings)?.first?.trim().orEmpty()

    private fun customGeminiModelCandidates(preferred: String, cachedWorking: String? = null): List<String> =
        buildCustomGeminiModelCandidates(preferred, cachedWorking)

    private suspend fun callCustomGeminiRestStructured(
        apiKey: String,
        prompt: String,
        settings: ArfinSettings,
        preferredModel: String = "gemini-3.8-flash"
    ): String = withContext(Dispatchers.IO) {
        val bodyObj = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            }))
            put("generationConfig", JSONObject().apply {
                put("responseMimeType", "application/json")
                put("maxOutputTokens", 4096)
                put("temperature", settings.temperature.coerceIn(0.0f, 1.0f).toDouble())
            })
        }
        var lastError: Throwable? = null
        val candidates = customGeminiModelCandidates(preferredModel, lastWorkingRestModel)
        for (modelName in candidates) {
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent")
                .header("x-goog-api-key", apiKey.trim())
                .post(bodyObj.toString().toRequestBody("application/json".toMediaType()))
                .build()
            try {
                restClient.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val errMsg = extractGoogleRestErrorMessage(raw, resp.code)
                        val err = IllegalStateException("Gemini API HTTP ${resp.code} ($modelName): $errMsg")
                        lastError = err
                        if (resp.code == 401 || resp.code == 403) throw err
                        return@use
                    }
                    val reply = parseCustomGeminiReplyText(raw)
                    if (reply.isNotBlank()) {
                        lastWorkingRestModel = modelName
                        return@withContext reply
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                val msg = e.message.orEmpty()
                if ("HTTP 401" in msg || "HTTP 403" in msg) throw e
                Log.w(TAG, "Custom Gemini structured REST ($modelName) failed: $msg")
            }
        }
        throw lastError ?: IllegalStateException("Custom Gemini structured request returned empty.")
    }

    private suspend fun callCustomGeminiRestVision(
        apiKey: String,
        bitmap: Bitmap,
        prompt: String,
        settings: ArfinSettings,
        memories: List<MemoryFactEntity>
    ): String = withContext(Dispatchers.IO) {
        val baos = java.io.ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, baos)
        val imageB64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        val sysText = buildSystemInstructionText(settings, memories)
        val bodyObj = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", sysText)))
            })
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().apply {
                    put(JSONObject().put("inlineData", JSONObject().apply {
                        put("mimeType", "image/jpeg")
                        put("data", imageB64)
                    }))
                    put(JSONObject().put("text", prompt))
                })
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", settings.temperature.coerceIn(0.0f, 1.0f).toDouble())
            })
        }
        var lastError: Throwable? = null
        val preferredModel = settings.selectedModel.ifBlank { "gemini-3.8-flash" }
        for (modelName in customGeminiModelCandidates(preferredModel, lastWorkingRestModel)) {
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent")
                .header("x-goog-api-key", apiKey.trim())
                .post(bodyObj.toString().toRequestBody("application/json".toMediaType()))
                .build()
            try {
                restClient.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val errMsg = extractGoogleRestErrorMessage(raw, resp.code)
                        val err = IllegalStateException("Gemini Vision HTTP ${resp.code} ($modelName): $errMsg")
                        lastError = err
                        if (resp.code == 401 || resp.code == 403) throw err
                        return@use
                    }
                    val reply = parseCustomGeminiReplyText(raw)
                    if (reply.isNotBlank()) {
                        lastWorkingRestModel = modelName
                        return@withContext reply
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                val msg = e.message.orEmpty()
                if ("HTTP 401" in msg || "HTTP 403" in msg) throw e
            }
        }
        throw lastError ?: IllegalStateException("Custom Gemini vision returned no analysis.")
    }

    suspend fun analyzeImage(
        bitmap: Bitmap,
        prompt: String,
        settings: ArfinSettings,
        memories: List<MemoryFactEntity>
    ): String {
        val customKey = resolveCustomGeminiKey(settings)
        if (customKey.isNotBlank()) {
            try {
                return callCustomGeminiRestVision(customKey, bitmap, prompt, settings, memories)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isFirebaseReady()) throw e
                Log.w(TAG, "Custom vision REST failed, trying Firebase: ${e.message}")
            }
        }
        val primaryName = settings.selectedModel.ifBlank { "gemini-3.8-flash" }
        val primary = createChatModel(primaryName, settings, memories)
        val fallback = createChatModel("gemini-3.5-flash-lite", settings, memories)
        val inputContent = content {
            image(bitmap)
            text(prompt)
        }
        return runWithFallback(primary, fallback) { model ->
            streamOrUnaryText(
                streamFlow = kotlinx.coroutines.flow.flow {
                    model.generateContentStream(inputContent).collect { emit(it.text) }
                },
                unaryFallback = { model.generateContent(inputContent).text },
                onAccumulated = {}
            ).ifBlank {
                throw IllegalStateException("Vision model returned an empty analysis.")
            }
        }
    }

    suspend fun generateImage(
        prompt: String,
        aspectRatioLabel: String,
        style: String
    ): Bitmap {
        val aspect = when (aspectRatioLabel) {
            "16:9" -> AspectRatio.LANDSCAPE_16x9
            "9:16" -> AspectRatio.PORTRAIT_9x16
            "4:3" -> AspectRatio.LANDSCAPE_4x3
            "3:4" -> AspectRatio.PORTRAIT_3x4
            else -> AspectRatio.SQUARE_1x1
        }
        val styledPrompt = if (style == "Default") prompt else "$prompt, $style style, high detail"
        val model = try {
            Firebase.ai.generativeModel(
                modelName = "gemini-nano-banana-2.1",
                generationConfig = generationConfig {
                    responseModalities = listOf(ResponseModality.IMAGE)
                    imageConfig = ImageConfig.builder()
                        .setAspectRatio(aspect)
                        .setImageSize(ImageSize.SIZE_1K)
                        .build()
                }
            )
        } catch (_: Exception) {
            fallbackImageModel
        }

        return withTimeout(IMAGE_TIMEOUT_MS) {
            val response = model.generateContent(styledPrompt)
            val imagePart = response.candidates.firstOrNull()
                ?.content?.parts?.filterIsInstance<ImagePart>()
                ?.firstOrNull()
            imagePart?.image ?: throw IllegalStateException("No image was returned by ARFIN AI.")
        }
    }

    suspend fun planAgentTask(goal: String, settings: ArfinSettings): AgentPlanResult {
        val schema = Schema.obj(
            properties = mapOf(
                "summary" to Schema.string(description = "One-line goal summary"),
                "steps" to Schema.array(
                    items = Schema.obj(
                        properties = mapOf(
                            "title" to Schema.string(description = "Short step title"),
                            "tool" to Schema.enumeration(
                                listOf("AI_REASONING", "WEB_RESEARCH", "DOCUMENT_CREATE", "MEMORY_SAVE", "PHONE_ACTION", "SMART_HOME", "PC_TASK", "REMINDER"),
                                description = "Execution tool"
                            ),
                            "detail" to Schema.string(description = "Concrete action instruction"),
                            "requiresConfirmation" to Schema.boolean(description = "True if phone/SMS/external action needs approval")
                        )
                    )
                )
            )
        )
        val prompt = """
            Plan a clear 3-to-5 step execution workflow for this user goal: "$goal".
            Choose the most appropriate tool for each step from: ["AI_REASONING", "WEB_RESEARCH", "DOCUMENT_CREATE", "MEMORY_SAVE", "PHONE_ACTION", "SMART_HOME", "PC_TASK", "REMINDER"].
            Mark requiresConfirmation=true for any phone control, call, SMS, smart home, or PC action.
            Return ONLY JSON with shape: {"summary": string, "steps": [{"title": string, "tool": string, "detail": string, "requiresConfirmation": boolean}]}.
        """.trimIndent()

        val customKey = resolveCustomGeminiKey(settings)
        val jsonStr = if (customKey.isNotBlank()) {
            try {
                callCustomGeminiRestStructured(customKey, prompt, settings, "gemini-3.8-flash")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isFirebaseReady()) throw e
                val primary = createStructuredModel("gemini-3.8-flash", ThinkingLevel.LOW, schema, settings)
                val fallback = createStructuredModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL, schema, settings)
                runWithFallback(primary, fallback) { model ->
                    streamOrUnaryText(
                        streamFlow = kotlinx.coroutines.flow.flow {
                            model.generateContentStream(prompt).collect { emit(it.text) }
                        },
                        unaryFallback = { model.generateContent(prompt).text },
                        onAccumulated = {}
                    )
                }
            }
        } else {
            val primary = createStructuredModel("gemini-3.8-flash", ThinkingLevel.LOW, schema, settings)
            val fallback = createStructuredModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL, schema, settings)
            runWithFallback(primary, fallback) { model ->
                streamOrUnaryText(
                    streamFlow = kotlinx.coroutines.flow.flow {
                        model.generateContentStream(prompt).collect { emit(it.text) }
                    },
                    unaryFallback = { model.generateContent(prompt).text },
                    onAccumulated = {}
                )
            }
        }
        val obj = parseJsonObjectSafely(jsonStr)
        val arr = obj.optJSONArray("steps") ?: JSONArray()
        val steps = (0 until arr.length()).mapNotNull { i ->
            val s = arr.optJSONObject(i) ?: return@mapNotNull null
            AgentStepPlan(
                title = s.optString("title", "Step ${i + 1}"),
                tool = s.optString("tool", "AI_REASONING"),
                detail = s.optString("detail", ""),
                requiresConfirmation = s.optBoolean("requiresConfirmation", false)
            )
        }
        return AgentPlanResult(summary = obj.optString("summary", goal), steps = steps)
    }

    private fun parseJsonObjectSafely(raw: String): JSONObject {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        val slice = if (start in 0..end) cleaned.substring(start, end + 1) else "{}"
        return runCatching { JSONObject(slice) }.getOrElse { JSONObject() }
    }

    suspend fun planScreenActions(
        command: String,
        screenSnapshot: String,
        installedAppNames: List<String>,
        settings: ArfinSettings
    ): ScreenActionPlan {
        val allowedActions = listOf(
            "OPEN_APP",
            "TIKTOK_OPEN",
            "TIKTOK_SCROLL",
            "TIKTOK_MESSAGE",
            "CLICK_TEXT",
            "CLICK_SEND",
            "TAP_PERCENT",
            "TYPE_TEXT",
            "SCROLL_DOWN",
            "SCROLL_UP",
            "SWIPE_LEFT",
            "SWIPE_RIGHT",
            "BACK",
            "HOME",
            "RECENTS",
            "NOTIFICATIONS",
            "QUICK_SETTINGS",
            "SCREENSHOT",
            "YOUTUBE_SEARCH",
            "FLASHLIGHT_ON",
            "FLASHLIGHT_OFF",
            "WIFI_ON",
            "WIFI_OFF",
            "BLUETOOTH_ON",
            "BLUETOOTH_OFF",
            "VOLUME_PERCENT",
            "BRIGHTNESS_PERCENT",
            "ALARM",
            "TIMER",
            "CALL",
            "WHATSAPP",
            "SMS",
            "WAIT"
        )
        val schema = Schema.obj(
            properties = mapOf(
                "isDeviceAction" to Schema.boolean(description = "True if the user wants phone/app/screen control or action, false if pure conversation/Q&A"),
                "replyBengali" to Schema.string(description = "Short, warm conversational Bengali confirmation or answer (1-2 sentences, NEVER mention Gemini or confirmation prompts)"),
                "steps" to Schema.array(
                    items = Schema.obj(
                        properties = mapOf(
                            "action" to Schema.enumeration(allowedActions, description = "Atomic screen or phone action"),
                            "target" to Schema.string(description = "App name, recipient name, button/node label, phone number, YouTube query, scroll count, HH:MM alarm, seconds timer, or percentage 0-100"),
                            "text" to Schema.string(description = "Message body, text to type, 'up'/'down' for scroll, alarm/timer label, or 'submit'"),
                            "xPct" to Schema.integer(description = "X percentage 0..100 for TAP_PERCENT (default 50)"),
                            "yPct" to Schema.integer(description = "Y percentage 0..100 for TAP_PERCENT (default 50)"),
                            "delayMs" to Schema.integer(description = "Delay in milliseconds after this step before next step (400..1500)")
                        )
                    )
                )
            )
        )
        val appsSummary = installedAppNames.take(50).joinToString(", ")
        val prompt = """
            You are TURFA AI's instant Android Screen & Device Controller (execute directly INCLUDING final taps like Send/Save/Toggle—no confirmation needed).
            User command (Bengali, Banglish, or English): "$command"
            
            Installed Apps: $appsSummary
            
            Current Screen UI Tree Snapshot:
            $screenSnapshot
            
            RULES:
            1. If the user asks to perform ANY phone or screen task (open app, TikTok open/scroll/inbox DM, YouTube search & play, scroll, click/tap a visible button/item, send message, type text, go back/home, screenshot, call, WhatsApp, SMS, Wi-Fi/Bluetooth toggle, flashlight, alarm/timer, volume, brightness), set isDeviceAction = true and emit ordered atomic steps.
            2. Execute directly with NO confirmation prompts and ALWAYS include the final action tap (use CLICK_SEND, CLICK_TEXT "Save"/"Send"/"Confirm", or action-specific auto-send steps).
            3. For TikTok:
               - Open TikTok: use "TIKTOK_OPEN".
               - Scroll TikTok videos: use "TIKTOK_SCROLL" with target = count (e.g. "1" or "5") and text = "down" (next video) or "up" (previous video).
               - Message someone in TikTok Inbox: use "TIKTOK_MESSAGE" with target = recipient name and text = message body (it automatically opens TikTok, taps Inbox, finds recipient, types, and taps Send!).
            4. For "WHATSAPP" and "SMS": put contact name or phone number in target and message body in text. Both automatically tap the final Send button!
            5. For "YOUTUBE_SEARCH", put search query in target. If they also asked to open/play the first video, add WAIT (1100ms) + TAP_PERCENT (xPct=50, yPct=32).
            6. For "WIFI_ON"/"WIFI_OFF"/"BLUETOOTH_ON"/"BLUETOOTH_OFF", emit that action directly (it opens the panel and taps the switch to match the desired state).
            7. For "ALARM", put "HH:MM" (24-hour) in target and label in text. For "TIMER", put seconds in target.
            8. For "CLICK_TEXT", pick exact visible node text/description from Current Screen UI Tree Snapshot when visible on screen!
            9. For "TYPE_TEXT", put the text to type in "text" and optional field hint in "target" (or "submit" if they want it typed AND submitted with the final Send tap).
            10. For conversational chat, general knowledge, or feelings/jokes without screen/device actions, set isDeviceAction = false and steps = [].
            11. Return ONLY JSON: {"isDeviceAction": boolean, "replyBengali": string, "steps": [{"action": one_of(${allowedActions.joinToString(",")}), "target": string, "text": string, "xPct": int, "yPct": int, "delayMs": int}]}.
        """.trimIndent()

        val customKey = resolveCustomGeminiKey(settings)
        val jsonStr = if (customKey.isNotBlank()) {
            try {
                callCustomGeminiRestStructured(customKey, prompt, settings, "gemini-3.8-flash")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isFirebaseReady()) throw e
                val primary = createStructuredModel("gemini-3.8-flash", ThinkingLevel.LOW, schema, settings)
                val fallback = createStructuredModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL, schema, settings)
                runWithFallback(primary, fallback) { model ->
                    streamOrUnaryText(
                        streamFlow = kotlinx.coroutines.flow.flow {
                            model.generateContentStream(prompt).collect { emit(it.text) }
                        },
                        unaryFallback = { model.generateContent(prompt).text },
                        onAccumulated = {}
                    )
                }
            }
        } else {
            val primary = createStructuredModel("gemini-3.8-flash", ThinkingLevel.LOW, schema, settings)
            val fallback = createStructuredModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL, schema, settings)
            runWithFallback(primary, fallback) { model ->
                streamOrUnaryText(
                    streamFlow = kotlinx.coroutines.flow.flow {
                        model.generateContentStream(prompt).collect { emit(it.text) }
                    },
                    unaryFallback = { model.generateContent(prompt).text },
                    onAccumulated = {}
                )
            }
        }
        val obj = parseJsonObjectSafely(jsonStr)
        val isAction = obj.optBoolean("isDeviceAction", false)
        val reply = obj.optString("replyBengali", "ঠিক আছে, করে দিচ্ছি।")
        val arr = obj.optJSONArray("steps") ?: JSONArray()
        val steps = (0 until arr.length()).mapNotNull { i ->
            val s = arr.optJSONObject(i) ?: return@mapNotNull null
            ScreenActionStep(
                action = s.optString("action", "WAIT"),
                target = s.optString("target", ""),
                text = s.optString("text", ""),
                xPct = (s.optInt("xPct", 50).coerceIn(2, 98)) / 100f,
                yPct = (s.optInt("yPct", 50).coerceIn(2, 98)) / 100f,
                delayMs = s.optLong("delayMs", 650L).coerceIn(250L, 2500L)
            )
        }
        return ScreenActionPlan(
            isDeviceAction = isAction && steps.isNotEmpty(),
            replyBengali = reply,
            steps = steps
        )
    }

    suspend fun generateStudyLesson(topic: String, settings: ArfinSettings): WhiteboardLesson {
        val schema = Schema.obj(
            properties = mapOf(
                "topic" to Schema.string(description = "Lesson title"),
                "explanation" to Schema.string(description = "Clear step-by-step teaching explanation"),
                "formulas" to Schema.array(items = Schema.string(), description = "Key formulas or code rules"),
                "diagramNodes" to Schema.array(items = Schema.string(), description = "3 to 5 sequential concept nodes for whiteboard flow diagram"),
                "practiceQuestion" to Schema.string(description = "A practice problem for the student")
            )
        )
        val prompt = """
            Create a structured interactive whiteboard lesson for: $topic.
            Return ONLY JSON: {"topic": string, "explanation": string, "formulas": [string], "diagramNodes": [string], "practiceQuestion": string}.
        """.trimIndent()
        val customKey = resolveCustomGeminiKey(settings)
        val jsonStr = if (customKey.isNotBlank()) {
            try {
                callCustomGeminiRestStructured(customKey, prompt, settings, "gemini-3.8-flash")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isFirebaseReady()) throw e
                val primary = createStructuredModel("gemini-3.8-flash", ThinkingLevel.LOW, schema, settings)
                val fallback = createStructuredModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL, schema, settings)
                runWithFallback(primary, fallback) { model ->
                    streamOrUnaryText(
                        streamFlow = kotlinx.coroutines.flow.flow {
                            model.generateContentStream(prompt).collect { emit(it.text) }
                        },
                        unaryFallback = { model.generateContent(prompt).text },
                        onAccumulated = {}
                    )
                }
            }
        } else {
            val primary = createStructuredModel("gemini-3.8-flash", ThinkingLevel.LOW, schema, settings)
            val fallback = createStructuredModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL, schema, settings)
            runWithFallback(primary, fallback) { model ->
                streamOrUnaryText(
                    streamFlow = kotlinx.coroutines.flow.flow {
                        model.generateContentStream(prompt).collect { emit(it.text) }
                    },
                    unaryFallback = { model.generateContent(prompt).text },
                    onAccumulated = {}
                )
            }
        }
        val obj = parseJsonObjectSafely(jsonStr)
        val fArr = obj.optJSONArray("formulas") ?: JSONArray()
        val dArr = obj.optJSONArray("diagramNodes") ?: JSONArray()
        return WhiteboardLesson(
            topic = obj.optString("topic", topic),
            explanation = obj.optString("explanation", ""),
            formulas = (0 until fArr.length()).mapNotNull { fArr.optString(it).takeIf(String::isNotBlank) },
            diagramNodes = (0 until dArr.length()).mapNotNull { dArr.optString(it).takeIf(String::isNotBlank) },
            practiceQuestion = obj.optString("practiceQuestion", "")
        )
    }

    suspend fun extractMemoryFactIfPresent(
        userMessage: String,
        settings: ArfinSettings
    ): Triple<String, String, String>? {
        val schema = Schema.obj(
            properties = mapOf(
                "shouldSave" to Schema.boolean(description = "True only if the user shared a durable preference, personal fact, goal, or instruction"),
                "category" to Schema.enumeration(listOf("Preference", "Fact", "Skill", "Context")),
                "title" to Schema.string(description = "Short 2-4 word memory title"),
                "content" to Schema.string(description = "Concise fact to remember")
            )
        )
        val prompt = """
            Analyze if this user message contains a durable personal fact, name, language/study preference, or recurring goal worth saving to long-term memory. Message: "$userMessage".
            Return ONLY JSON: {"shouldSave": boolean, "category": "Preference"|"Fact"|"Skill"|"Context", "title": string, "content": string}.
        """.trimIndent()
        val customKey = resolveCustomGeminiKey(settings)
        val jsonStr = if (customKey.isNotBlank()) {
            try {
                callCustomGeminiRestStructured(customKey, prompt, settings, "gemini-3.5-flash-lite")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isFirebaseReady()) throw e
                val primary = createStructuredModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL, schema, settings)
                withTimeout(15_000L) {
                    streamOrUnaryText(
                        streamFlow = kotlinx.coroutines.flow.flow {
                            primary.generateContentStream(prompt).collect { emit(it.text) }
                        },
                        unaryFallback = { primary.generateContent(prompt).text },
                        onAccumulated = {}
                    )
                }
            }
        } else {
            val primary = createStructuredModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL, schema, settings)
            withTimeout(15_000L) {
                streamOrUnaryText(
                    streamFlow = kotlinx.coroutines.flow.flow {
                        primary.generateContentStream(prompt).collect { emit(it.text) }
                    },
                    unaryFallback = { primary.generateContent(prompt).text },
                    onAccumulated = {}
                )
            }
        }
        val obj = parseJsonObjectSafely(jsonStr)
        if (!obj.optBoolean("shouldSave", false)) return null
        val title = obj.optString("title")
        val content = obj.optString("content")
        if (title.isBlank() || content.isBlank()) return null
        return Triple(obj.optString("category", "Fact"), title, content)
    }

    @Volatile
    private var lastWorkingTtsModel: String? = null

    @OptIn(PublicPreviewAPI::class)
    suspend fun synthesizeNeuralSpeech(
        text: String,
        voiceName: String = "Kore",
        languageCode: String? = null,
        emotionMood: String = "Happy",
        customApiKey: String = ""
    ): Pair<ByteArray, String> {
        val cleanText = text.trim().take(2400)
        require(cleanText.isNotEmpty()) { "Text to speak is empty." }
        val deliveryHint = ArfinEmotionEngine.speechDeliveryHint(emotionMood)
        val styledPrompt = buildGeminiTtsPrompt(deliveryHint = deliveryHint, transcript = cleanText)
        val chosenVoice = voiceName.ifBlank { "Kore" }
        val normalizedLang = languageCode?.trim()?.takeIf { it.isNotBlank() }

        suspend fun invokeFirebaseTts(
            modelName: String,
            promptToSend: String,
            langTag: String?,
            timeoutMs: Long
        ): Pair<ByteArray, String> {
            check(isFirebaseReady()) {
                "Firebase AI Logic প্রস্তুত নয় — Gemini Natural Voice চালাতে Firebase সংযোগ প্রয়োজন।"
            }
            val model = Firebase.ai.generativeModel(
                modelName = modelName,
                generationConfig = generationConfig {
                    responseModalities = listOf(ResponseModality.AUDIO)
                    speechConfig = SpeechConfig(
                        voice = Voice(chosenVoice),
                        languageCode = langTag
                    )
                }
            )
            return withTimeout(timeoutMs) {
                val response = model.generateContent(promptToSend)
                val inlineParts = response.candidates.firstOrNull()
                    ?.content?.parts?.filterIsInstance<InlineDataPart>()
                    .orEmpty()
                val audioPart = selectBestTtsAudioPart(inlineParts)
                    ?: throw IllegalStateException("Gemini Natural Voice ($modelName) returned no audio data.")
                val outMime = audioPart.mimeType.ifBlank { "audio/L16;codec=pcm;rate=24000" }
                audioPart.inlineData to outMime
            }
        }

        // Prioritize the last working model, otherwise production Gemini TTS models before legacy preview.
        val modelsToTry = prioritizedTtsModels(lastWorkingTtsModel)
        var lastFirebaseError: Throwable? = null
        outer@ for ((index, modelName) in modelsToTry.withIndex()) {
            val perAttemptTimeoutMs = if (index == 0 && lastWorkingTtsModel == modelName) 14_000L else 9_000L
            val attemptPlans = buildList {
                if (normalizedLang != null) add(styledPrompt to normalizedLang)
                add(styledPrompt to null)
                if (styledPrompt != cleanText) add(cleanText to null)
            }
            for ((promptCandidate, langCandidate) in attemptPlans) {
                try {
                    val result = invokeFirebaseTts(
                        modelName = modelName,
                        promptToSend = promptCandidate,
                        langTag = langCandidate,
                        timeoutMs = perAttemptTimeoutMs
                    )
                    lastWorkingTtsModel = modelName
                    return result
                } catch (e: CancellationException) {
                    if (e !is TimeoutCancellationException) throw e
                    lastFirebaseError = e
                    Log.w(TAG, "Gemini TTS ($modelName) timed out after ${perAttemptTimeoutMs}ms; trying fallback")
                    break
                } catch (e: Exception) {
                    lastFirebaseError = e
                    val msg = e.message.orEmpty()
                    Log.w(TAG, "Gemini TTS ($modelName, lang=$langCandidate) failed: $msg")
                    if (isNonRetryableAppCheckError(e)) {
                        break@outer
                    }
                    if (isModelUnavailableOrRetiredError(e)) {
                        // Skip remaining prompt variants for this model and move to next model immediately
                        break
                    }
                    if (promptCandidate == cleanText && !isTransientAiFailure(e)) {
                        break
                    }
                }
            }
        }

        // Optional fallback only when user explicitly entered their own Gemini API key
        val cleanKey = customApiKey.trim()
        if (cleanKey.isNotBlank()) {
            for (modelName in modelsToTry) {
                val attempt = runCatching {
                    callCustomGeminiRestTts(cleanKey, cleanText, chosenVoice, modelName)
                }
                if (attempt.isSuccess) {
                    lastWorkingTtsModel = modelName
                    return attempt.getOrThrow()
                }
                Log.w(TAG, "Custom key REST TTS ($modelName) failed: ${attempt.exceptionOrNull()?.message}")
            }
        }

        val err = lastFirebaseError ?: IllegalStateException("Gemini Natural Voice unavailable")
        throw IllegalStateException(formatAiErrorMessage(err), err)
    }

    private fun selectBestTtsAudioPart(parts: List<InlineDataPart>): InlineDataPart? {
        val nonEmpty = parts.filter { it.inlineData.isNotEmpty() }
        if (nonEmpty.isEmpty()) return null
        return nonEmpty.firstOrNull { isAudioMimeType(it.mimeType) } ?: nonEmpty.firstOrNull()
    }

    private suspend fun callCustomGeminiRestTts(
        apiKey: String,
        promptText: String,
        voiceName: String,
        ttsModel: String = "gemini-3.8-flash-tts"
    ): Pair<ByteArray, String> = withContext(Dispatchers.IO) {
        val bodyObj = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", promptText)))
            }))
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().put("AUDIO"))
                put("speechConfig", JSONObject().apply {
                    put("voiceConfig", JSONObject().apply {
                        put("prebuiltVoiceConfig", JSONObject().put("voiceName", voiceName))
                    })
                })
            })
        }
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$ttsModel:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(bodyObj.toString().toRequestBody("application/json".toMediaType()))
            .build()

        ttsRestClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("TTS $ttsModel HTTP ${resp.code}: ${raw.take(140)}")
            }
            val json = JSONObject(raw)
            val parts = json.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?: throw IllegalStateException("Voice service returned no parts.")
            for (i in 0 until parts.length()) {
                val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                val dataB64 = inline.optString("data")
                val mime = inline.optString("mimeType", "audio/L16;codec=pcm;rate=24000")
                if (dataB64.isNotBlank()) {
                    val bytes = Base64.decode(dataB64, Base64.DEFAULT)
                    if (bytes.isNotEmpty()) return@use bytes to mime
                }
            }
            throw IllegalStateException("Voice service returned empty audio payload.")
        }
    }

    private fun createStructuredModel(
        modelName: String,
        level: ThinkingLevel,
        schema: Schema,
        settings: ArfinSettings
    ): GenerativeModel {
        check(isFirebaseReady()) {
            "Firebase এই APK-তে initialize হয়নি। Settings-এ Gemini API Key বসাও অথবা app/google-services.json সহ APK বিল্ড করো।"
        }
        return Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = schema
                maxOutputTokens = 4096
                temperature = settings.temperature.coerceIn(0.0f, 1.0f)
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )
    }
}

internal fun buildGeminiTtsPrompt(deliveryHint: String, transcript: String): String {
    val cleanHint = deliveryHint.trim()
    val cleanTranscript = transcript.trim()
    if (cleanHint.isBlank()) return cleanTranscript
    return buildString {
        appendLine("Synthesize natural, human-sounding speech for the transcript below.")
        appendLine()
        appendLine("### Director's Notes")
        appendLine("- $cleanHint")
        appendLine("- Do not read these notes aloud. Only speak the text under TRANSCRIPT.")
        appendLine()
        appendLine("#### TRANSCRIPT")
        append(cleanTranscript)
    }
}

internal fun ttsModelFallbackChain(): List<String> = listOf(
    "gemini-3.8-flash-tts",
    "gemini-3.8-flash-lite-tts",
    "gemini-3.1-flash-tts-preview"
)

internal fun prioritizedTtsModels(preferred: String?): List<String> {
    val base = ttsModelFallbackChain()
    val cleanPref = preferred?.trim().orEmpty()
    if (cleanPref.isBlank() || cleanPref !in base) return base
    return listOf(cleanPref) + base.filter { it != cleanPref }
}

internal fun isAudioMimeType(mimeType: String): Boolean {
    val lower = mimeType.trim().lowercase()
    return lower.startsWith("audio/") ||
        lower.contains("pcm") ||
        lower.contains("l16") ||
        lower.contains("wav") ||
        lower.contains("mp3") ||
        lower.contains("mpeg") ||
        lower.contains("ogg")
}

internal fun isNonRetryableAppCheckError(error: Throwable): Boolean {
    val combined = causeChain(error).joinToString(" ") { it.message.orEmpty() }.lowercase()
    return "app check" in combined ||
        "appcheck" in combined ||
        "invalid app check" in combined ||
        "unauthenticated" in combined ||
        Regex("\\b403\\b").containsMatchIn(combined) && ("app check" in combined || "forbidden" in combined || "permission" in combined)
}

internal fun isModelUnavailableOrRetiredError(error: Throwable): Boolean {
    val combined = causeChain(error).joinToString(" ") { it.message.orEmpty() }.lowercase()
    return Regex("\\b404\\b").containsMatchIn(combined) ||
        "not found" in combined ||
        "is not supported" in combined ||
        "not enabled" in combined ||
        "does not exist" in combined ||
        "deprecated" in combined ||
        "shut down" in combined ||
        "shutdown" in combined ||
        "retired" in combined ||
        "model" in combined && "unavailable" in combined
}

internal fun sanitizeVoiceTranscript(raw: String): String {
    val cleaned = raw
        .trim()
        .removePrefix("\"")
        .removeSuffix("\"")
        .removePrefix("'")
        .removeSuffix("'")
        .trim()
    if (cleaned.isBlank()) return ""
    val lower = cleaned.lowercase()
    if (lower == "[silence]" || lower == "(silence)" || lower == "silence" ||
        lower == "[noise]" || lower == "(noise)" || lower == "[blank_audio]" ||
        lower == "none" || lower == "n/a" || lower.matches(Regex("[.…,\\s-]+"))
    ) {
        return ""
    }
    return cleaned
}

internal fun resolveFallbackChatModel(primaryModel: String): String {
    val normalized = primaryModel.trim().lowercase()
    return if (normalized == "gemini-3.5-flash-lite") "gemini-4-hydrogen" else "gemini-3.5-flash-lite"
}

internal fun buildCustomGeminiModelCandidates(
    preferred: String,
    cachedWorking: String? = null
): List<String> = listOf(
    cachedWorking?.trim().orEmpty(),
    preferred.trim(),
    "gemini-4-hydrogen",
    "gemini-3.8-flash",
    "gemini-3.5-flash-lite"
).filter { it.isNotBlank() }.distinct()

internal fun joinNonThoughtParts(parts: List<Pair<String, Boolean>>): String =
    buildString {
        for ((text, isThought) in parts) {
            if (!isThought && text.isNotEmpty()) append(text)
        }
    }.trim()

internal fun parseCustomGeminiReplyText(rawJson: String): String {
    return runCatching {
        val root = JSONObject(rawJson)
        val candidates = root.optJSONArray("candidates") ?: return ""
        for (c in 0 until candidates.length()) {
            val parts = candidates.optJSONObject(c)
                ?.optJSONObject("content")
                ?.optJSONArray("parts") ?: continue
            val extracted = (0 until parts.length()).mapNotNull { i ->
                val part = parts.optJSONObject(i) ?: return@mapNotNull null
                part.optString("text", "") to part.optBoolean("thought", false)
            }
            val text = joinNonThoughtParts(extracted)
            if (text.isNotBlank()) return text
        }
        ""
    }.getOrDefault("")
}

internal fun extractGoogleRestErrorMessage(rawJson: String, httpCode: Int): String {
    val parsed = runCatching {
        JSONObject(rawJson).optJSONObject("error")?.optString("message")?.trim()
    }.getOrNull()
    if (!parsed.isNullOrBlank()) return parsed.take(200)
    return rawJson.take(180).ifBlank { "HTTP $httpCode" }
}
