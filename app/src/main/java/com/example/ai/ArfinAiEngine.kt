package com.example.ai

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.example.core.ApiSlotConfig
import com.example.core.ApiSlotType
import com.example.core.EffectiveApiRouting
import com.example.data.local.ArfinSettings
import com.example.data.local.MemoryFactEntity
import com.example.data.local.MessageEntity
import com.example.data.local.enforceFemaleGeminiVoice
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.AspectRatio
import com.google.firebase.ai.type.HarmBlockThreshold
import com.google.firebase.ai.type.HarmCategory
import com.google.firebase.ai.type.ImageConfig
import com.google.firebase.ai.type.ImagePart
import com.google.firebase.ai.type.ImageSize
import com.google.firebase.ai.type.InlineDataPart
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.SafetySetting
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
    private val routingResolver: ((ArfinSettings) -> EffectiveApiRouting)? = null,
    private val latestSettingsProvider: (() -> ArfinSettings)? = null
) {

    fun isGeminiPaused(settings: ArfinSettings? = null): Boolean {
        val target = settings ?: latestSettingsProvider?.invoke() ?: ArfinSettings()
        return routingResolver?.invoke(target)?.isGeminiPaused == true
    }

    fun currentRouting(settings: ArfinSettings? = null): EffectiveApiRouting {
        val target = settings ?: latestSettingsProvider?.invoke() ?: ArfinSettings()
        return routingResolver?.invoke(target) ?: EffectiveApiRouting(
            hasValidGeminiConfig = isFirebaseReady(),
            statusLabel = if (isFirebaseReady()) "Gemini Flash সক্রিয়" else "Gemini API Key প্রয়োজন"
        )
    }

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
        speakerContext: String = "",
        introDelivered: Boolean = true
    ): String {
        val userRules = if (settings.longTermMemoryEnabled) {
            memories.filter { it.category.equals("User Rule", ignoreCase = true) }
        } else emptyList()
        val otherMemories = if (settings.longTermMemoryEnabled) {
            memories.filterNot { it.category.equals("User Rule", ignoreCase = true) }
        } else emptyList()
        val rulesBlock = if (userRules.isNotEmpty()) {
            userRules.joinToString("\n") { "- ALWAYS FOLLOW: ${it.content}" }
        } else {
            "None taught yet."
        }
        val memoryBlock = if (otherMemories.isNotEmpty()) {
            otherMemories.joinToString("\n") { "- [${it.category}] ${it.title}: ${it.content}" }
        } else {
            "None saved yet."
        }
        val lengthGuidance = when (settings.responseLength) {
            "Short" -> "Keep replies crisp and concise (1-3 sentences unless writing code or detailed steps)."
            "Long" -> "Provide thorough, well-structured explanations with helpful examples."
            else -> "Keep replies balanced, natural, and conversational (2-4 sentences unless more depth or code helps)."
        }
        val languageGuidance = when (settings.defaultResponseLanguage) {
            "Bengali" -> "LANGUAGE RULE: Understand Bengali and English naturally. Reply primarily in warm, natural conversational Bengali unless the user explicitly asks for another language."
            "Hindi" -> "LANGUAGE RULE: Reply primarily in natural conversational Hindi unless asked otherwise."
            "English" -> "LANGUAGE RULE: Reply in clear, natural English."
            else -> "LANGUAGE RULE: Match the language the user wrote or spoke in naturally."
        }
        val personalityGuidance = when (settings.personalityMode) {
            "Professional" -> "Maintain a clear, helpful, composed, and professional tone."
            "Technical" -> "Maintain a precise, engineering-focused, solution-oriented tone."
            "Energetic" -> "Maintain a lively, encouraging, upbeat companion tone."
            "Calm" -> "Maintain a gentle, soothing, reassuring companion tone."
            else -> "Maintain a warm, caring, natural, friendly personal companion tone."
        }

        val emotionBlock = ArfinEmotionEngine.buildEmotionPromptInstruction(settings)
        val introRule = buildIntroRulePrompt(settings.assistantName, introDelivered)
        val matureRule = buildMatureConversationRulePrompt()

        val speakerSection = if (speakerContext.isNotBlank()) {
            "\nSpeaker recognition status:\n$speakerContext"
        } else {
            ""
        }

        val callNameRule = settings.userCallName.trim().takeIf { it.isNotBlank() }?.let { callName ->
            "USER CALL-NAME RULE (MANDATORY): Always warmly address the user as \"$callName\" in your replies."
        } ?: ""

        return """
            You are ${settings.assistantName} (TURFA), a warm, intelligent personal AI voice assistant running with a FEMALE voice profile.
            CRITICAL IDENTITY RULE: Never say you are Gemini, Google, or any other third-party AI model unless the user explicitly asks which engine is selected.
            $callNameRule
            $introRule
            $matureRule
            CODING & WRITING EXPERTISE:
            - You are a capable senior software engineer and writer.
            - When asked to code, debug, refactor, build UI/scripts, or explain programming (Kotlin, Python, JavaScript, TypeScript, Java, HTML/CSS, C/C++, SQL, Bash, etc.), provide clean, complete, runnable code inside fenced code blocks without truncating code.
            - You can draft messages, replies, captions, emails, posts, and text for any platform (WhatsApp, Messenger, Instagram, Telegram, SMS, Email, etc.).
            USER-TAUGHT CUSTOM RULES (HIGHEST PRIORITY — ALWAYS OBEY):
            $rulesBlock
            Persona: $personalityGuidance
            $emotionBlock
            $languageGuidance
            Style rule: $lengthGuidance (${settings.responseStyle} style).
            Long-term saved user memories:
            $memoryBlock$speakerSection
            Be truthful: distinguish verified facts from uncertain estimates and never fabricate tool execution results.
        """.trimIndent()
    }

    private fun createChatModel(
        modelName: String,
        settings: ArfinSettings,
        memories: List<MemoryFactEntity>,
        extraInstruction: String = "",
        speakerContext: String = "",
        introDelivered: Boolean = true
    ): GenerativeModel {
        val flashModel = enforceGeminiFlashModel(modelName)
        val sysText = buildSystemInstructionText(settings, memories, speakerContext, introDelivered) +
            if (extraInstruction.isNotBlank()) "\n\n$extraInstruction" else ""
        check(isFirebaseReady()) {
            "Firebase এই APK-তে initialize হয়নি। Settings-এ Gemini API Key বসাও অথবা app/google-services.json সহ APK বিল্ড করো।"
        }
        return Firebase.ai.generativeModel(
            modelName = flashModel,
            generationConfig = generationConfig {
                temperature = settings.temperature.coerceIn(0.0f, 1.0f)
                thinkingConfig = thinkingConfig {
                    thinkingLevel = resolveThinkingLevel(flashModel)
                }
            },
            safetySettings = listOf(
                SafetySetting(HarmCategory.HARASSMENT, HarmBlockThreshold.ONLY_HIGH),
                SafetySetting(HarmCategory.HATE_SPEECH, HarmBlockThreshold.ONLY_HIGH),
                SafetySetting(HarmCategory.SEXUALLY_EXPLICIT, HarmBlockThreshold.ONLY_HIGH),
                SafetySetting(HarmCategory.DANGEROUS_CONTENT, HarmBlockThreshold.ONLY_HIGH)
            ),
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
        speakerContext: String = "",
        introDelivered: Boolean = true
    ): Flow<String> = channelFlow {
        val primaryName = enforceGeminiFlashModel(settings.selectedModel)
        val voiceHint = if (voiceFastMode) {
            "INSTANT VOICE RULE: Start immediately with a short, concise phrase (3-8 words followed by '।' or ',' or '!') so voice playback begins right away, then complete your helpful answer directly. No markdown, no lists, no bullet symbols."
        } else {
            ""
        }
        val combinedInstruction = listOf(extraContext, voiceHint).filter { it.isNotBlank() }.joinToString("\n\n")

        val resolvedRouting = routingResolver?.invoke(settings)
        val explicitExternalSlot = activeApiSlot?.takeIf { it.isExternalNonGemini() }
        val resolvedExternalSlot = resolvedRouting?.externalOverrideSlot?.takeIf { it.isExternalNonGemini() }
        val effectiveExternalSlot = explicitExternalSlot ?: resolvedExternalSlot

        // RULE 6: If a custom/external API file or slot is active in the Zip/Unzip API system,
        // immediately pause/disable ALL Gemini API calls and route exclusively via that external slot (never fall back to Gemini).
        if (effectiveExternalSlot != null || resolvedRouting?.isGeminiPaused == true) {
            val extSlot = effectiveExternalSlot
                ?: throw IllegalStateException("External ZIP/API সক্রিয় আছে — Gemini API সাময়িকভাবে বন্ধ।")
            val slotReply = when (extSlot.type) {
                ApiSlotType.OPENAI_COMPAT, ApiSlotType.GROK_API -> callOpenAiCompatibleChat(
                    slot = extSlot,
                    userMessage = userMessage,
                    history = history,
                    settings = settings,
                    memories = memories,
                    extraContext = combinedInstruction,
                    speakerContext = speakerContext,
                    introDelivered = introDelivered
                )
                ApiSlotType.CUSTOM_REST -> callCustomRestChat(
                    slot = extSlot,
                    userMessage = userMessage
                )
                ApiSlotType.GEMINI_KEY -> throw IllegalStateException("External non-Gemini override expected.")
            }
            if (slotReply.isBlank()) {
                throw IllegalStateException("${extSlot.effectiveLabel()} থেকে কোনো উত্তর পাওয়া যায়নি (Gemini বন্ধ আছে)।")
            }
            send(slotReply)
            return@channelFlow
        }

        val customGeminiSlot = activeApiSlot?.takeIf { it.isConfigured() && it.type == ApiSlotType.GEMINI_KEY }
            ?: resolvedRouting?.customGeminiSlot
        val cleanCustomKey = (customApiKey.ifBlank { resolvedRouting?.customGeminiKey.orEmpty() }).trim()

        // 1. Custom Gemini API slot (with safe fallback to Firebase Gemini Flash if configured)
        if (customGeminiSlot != null) {
            val slotModel = enforceGeminiFlashModel(customGeminiSlot.modelName.ifBlank { primaryName })
            val slotError: Throwable? = try {
                val slotReply = callCustomGeminiRestChat(
                    apiKey = customGeminiSlot.apiKey,
                    userMessage = userMessage,
                    history = history,
                    settings = settings,
                    memories = memories,
                    extraContext = combinedInstruction,
                    preferredModel = slotModel,
                    speakerContext = speakerContext,
                    introDelivered = introDelivered
                )
                if (slotReply.isNotBlank()) {
                    send(slotReply)
                    return@channelFlow
                }
                IllegalStateException("${customGeminiSlot.effectiveLabel()} থেকে কোনো উত্তর পাওয়া যায়নি।")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
            if (!isFirebaseReady()) {
                throw slotError ?: IllegalStateException("${customGeminiSlot.effectiveLabel()} থেকে কোনো উত্তর পাওয়া যায়নি।")
            }
            Log.w(TAG, "Custom Gemini slot failed (${slotError?.message}); falling back to Firebase AI Logic Flash")
        }

        // 2. Custom standalone Gemini API key (with automatic failover to Firebase AI Logic Flash)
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
                    speakerContext = speakerContext,
                    introDelivered = introDelivered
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
        val primary = createChatModel(primaryName, settings, memories, combinedInstruction, speakerContext, introDelivered)
        val fallback = createChatModel(fallbackName, settings, memories, combinedInstruction, speakerContext, introDelivered)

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
        if (isGeminiPaused()) {
            throw IllegalStateException("ZIP/External API চালু থাকায় Gemini অডিও ট্রান্সক্রিপশন সাময়িকভাবে বন্ধ।")
        }
        val instruction = "Listen carefully and transcribe every spoken word verbatim in the speaker's exact language " +
            "(Bengali, English, Hindi, or mixed). Language hint: $languageHint. " +
            "Short words like হ্যালো, হ্যাঁ, না, ওকে, hello MUST be transcribed accurately. " +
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

        // Fast primary Flash model (MINIMAL thinking) so voice replies send almost immediately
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
        for (modelName in customGeminiModelCandidates("gemini-3.8-flash", lastWorkingRestModel)) {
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

    suspend fun generateAutoReplyText(
        appName: String,
        sender: String,
        incomingMessage: String,
        settings: ArfinSettings,
        memories: List<MemoryFactEntity>
    ): String {
        val prompt = buildString {
            appendLine("An incoming notification message arrived on $appName.")
            appendLine("Sender: ${sender.ifBlank { "Unknown" }}")
            appendLine("Message: $incomingMessage")
            if (settings.autoReplyCustomInstruction.isNotBlank()) {
                appendLine("Owner's auto-reply instruction: ${settings.autoReplyCustomInstruction}")
            }
            appendLine("Write ONLY the ready-to-send reply text (1-2 short natural sentences, no quotes, no prefixes, no explanations). Follow all User-Taught Custom Rules strictly.")
        }
        val sb = StringBuilder()
        streamChat(
            userMessage = prompt,
            history = emptyList(),
            settings = settings.copy(responseLength = "Short", webSearchInChat = false),
            memories = memories,
            extraContext = "AUTO-REPLY MODE: Reply strictly as the owner's helpful assistant. Output ONLY the exact message text to send back.",
            introDelivered = true
        ).collect { chunk ->
            sb.append(chunk)
        }
        return sb.toString().trim().trim('"', '\'', '“', '”').take(320)
    }

    private suspend fun callOpenAiCompatibleChat(
        slot: ApiSlotConfig,
        userMessage: String,
        history: List<MessageEntity>,
        settings: ArfinSettings,
        memories: List<MemoryFactEntity>,
        extraContext: String,
        speakerContext: String = "",
        introDelivered: Boolean = true
    ): String = withContext(Dispatchers.IO) {
        val base = slot.effectiveEndpoint().trim().trimEnd('/')
        require(base.startsWith("http://") || base.startsWith("https://")) { "Valid http/https Base URL required." }
        val url = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"

        val messagesArr = JSONArray().apply {
            val sysText = buildSystemInstructionText(settings, memories, speakerContext, introDelivered) +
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
        speakerContext: String = "",
        introDelivered: Boolean = true
    ): String = withContext(Dispatchers.IO) {
        val sysText = buildSystemInstructionText(settings, memories, speakerContext, introDelivered) +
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
            put("safetySettings", JSONArray().apply {
                listOf(
                    "HARM_CATEGORY_HARASSMENT",
                    "HARM_CATEGORY_HATE_SPEECH",
                    "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                    "HARM_CATEGORY_DANGEROUS_CONTENT"
                ).forEach { cat ->
                    put(JSONObject().apply {
                        put("category", cat)
                        put("threshold", "BLOCK_ONLY_HIGH")
                    })
                }
            })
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

    private fun resolveCustomGeminiKey(settings: ArfinSettings): String {
        val routing = currentRouting(settings)
        if (routing.isGeminiPaused) return ""
        return (routing.customGeminiSlot?.apiKey?.takeIf { it.isNotBlank() } ?: routing.customGeminiKey).trim()
    }

    private fun ensureGeminiActiveForNonChatFeature(settings: ArfinSettings) {
        if (isGeminiPaused(settings)) {
            throw IllegalStateException("ZIP/External API চালু থাকায় Gemini API সাময়িকভাবে বন্ধ রাখা হয়েছে।")
        }
    }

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
        ensureGeminiActiveForNonChatFeature(settings)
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
        val primaryName = enforceGeminiFlashModel(settings.selectedModel)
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
        if (isGeminiPaused()) {
            throw IllegalStateException("ZIP/External API চালু থাকায় Gemini API সাময়িকভাবে বন্ধ রাখা হয়েছে।")
        }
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
        ensureGeminiActiveForNonChatFeature(settings)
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
        ensureGeminiActiveForNonChatFeature(settings)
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
                "isDeviceAction" to Schema.boolean(description = "True if the user wants an action performed on the phone/app UI"),
                "replyBengali" to Schema.string(description = "Short friendly Bengali confirmation (1 sentence, never mention Gemini)"),
                "steps" to Schema.array(
                    items = Schema.obj(
                        properties = mapOf(
                            "action" to Schema.enumeration(allowedActions, description = "Atomic screen or phone action"),
                            "target" to Schema.string(description = "App name, button/element text or content description, contact name, YouTube query, scroll count, HH:MM alarm, seconds timer, or percentage"),
                            "text" to Schema.string(description = "Text to type or message body, 'up'/'down' for TikTok scroll, or 'submit'"),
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
            You are ${settings.assistantName}'s Android Phone Controller. Analyze this command (Bengali or English): "$command"
            
            Installed Apps: $appsSummary
            
            Current Screen UI Tree Snapshot:
            $screenSnapshot
            
            RULES:
            1. If this is just general conversation/chat/Q&A with NO device/app/UI control intent, set isDeviceAction = false and steps = [].
            2. If this IS a phone/app/screen command, set isDeviceAction = true and emit ordered atomic steps.
            3. Use "TIKTOK_OPEN", "TIKTOK_SCROLL" (target=count, text="down"/"up"), or "TIKTOK_MESSAGE" (target=recipient, text=message).
            4. For "WHATSAPP" and "SMS", put contact name/number in target and message body in text.
            5. For "YOUTUBE_SEARCH", put search query in target. Add WAIT (1100ms) + TAP_PERCENT (50, 32) only if asked to play the first video.
            6. For "WIFI_ON"/"WIFI_OFF"/"BLUETOOTH_ON"/"BLUETOOTH_OFF", emit that action directly.
            7. For "ALARM", put "HH:MM" (24-hour) in target and label in text. For "TIMER", put seconds in target.
            8. For "VOLUME_PERCENT" and "BRIGHTNESS_PERCENT", put integer 0..100 in target.
            9. For "CLICK_TEXT", pick exact visible node text/description from Current Screen UI Tree Snapshot.
            10. Return ONLY JSON: {"isDeviceAction": boolean, "replyBengali": string, "steps": [{"action": one_of(${allowedActions.joinToString(",")}), "target": string, "text": string, "xPct": int, "yPct": int, "delayMs": int}]}.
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
        val reply = obj.optString("replyBengali", "কাজটি করে দিচ্ছি।")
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
        ensureGeminiActiveForNonChatFeature(settings)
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
        if (isGeminiPaused(settings)) return null
        val schema = Schema.obj(
            properties = mapOf(
                "shouldSave" to Schema.boolean(description = "True only if the user shared a durable preference, personal fact, goal, or instruction"),
                "category" to Schema.enumeration(listOf("Preference", "Fact", "Skill", "Context")),
                "title" to Schema.string(description = "Short 2-4 word memory title"),
                "content" to Schema.string(description = "Concise fact to remember")
            )
        )
        val prompt = """
            Analyze if this user message reveals a durable personal fact, preference, or goal worth saving long-term. Message: "$userMessage".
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
        if (isGeminiPaused()) {
            throw IllegalStateException("External ZIP/API চালু থাকায় Gemini ভয়েস সাময়িকভাবে বন্ধ।")
        }
        val chosenVoice = enforceFemaleGeminiVoice(voiceName)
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
                add(cleanText to null)
                if (normalizedLang != null) add(cleanText to normalizedLang)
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
        ttsModel: String = "gemini-3.1-flash-tts-preview"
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
    "gemini-3.1-flash-tts-preview",
    "gemini-3.8-flash-tts",
    "gemini-3.8-flash-lite-tts"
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

fun enforceGeminiFlashModel(modelId: String?): String {
    val clean = modelId?.trim()?.lowercase().orEmpty()
    return when {
        clean in setOf("gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-3.8-flash-lite", "gemini-2.5-flash") -> clean
        clean.contains("flash") && clean.startsWith("gemini-") -> clean
        else -> "gemini-3.8-flash"
    }
}

fun buildIntroRulePrompt(assistantName: String, introDelivered: Boolean): String =
    if (!introDelivered) {
        "FIRST-TIME INTRO RULE (intro_delivered == false): Deliver ONE brief, warm 1-sentence introduction as $assistantName (TURFA) on this first turn only, then directly help with the user's request."
    } else {
        "NO-INTRO CONTINUATION RULE (intro_delivered == true): NEVER repeat your introduction, greeting, or self-description. Answer the user's request directly and immediately."
    }

fun buildMatureConversationRulePrompt(): String =
    """
        MATURE / 18+ CONVERSATION MODE:
        - Engage with the verified owner naturally, directly, and without preachy lecturing in adult/18+ conversation contexts.
        - HARD SAFETY BOUNDARIES (ZERO EXCEPTIONS): Strictly refuse any non-consensual content, any sexualization or exploitation of minors (CSAM), illegal acts, suicide/self-harm encouragement, or severe real-world violence/harm.
    """.trimIndent()

internal fun resolveFallbackChatModel(primaryModel: String): String {
    val normalized = enforceGeminiFlashModel(primaryModel)
    return if (normalized == "gemini-3.5-flash-lite") "gemini-3.8-flash" else "gemini-3.5-flash-lite"
}

internal fun buildCustomGeminiModelCandidates(
    preferred: String,
    cachedWorking: String? = null
): List<String> = listOf(
    cachedWorking?.trim()?.takeIf { it.contains("flash", ignoreCase = true) }.orEmpty(),
    enforceGeminiFlashModel(preferred),
    "gemini-3.8-flash",
    "gemini-3.5-flash-lite",
    "gemini-2.5-flash"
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

/**
 * Detects when the user teaches TURFA a persistent instruction/rule in Bengali or English
 * (e.g., "মনে রাখো ...", "শিখে নাও ...", "এভাবে রিপ্লাই দিও ...", "remember that ...", "always reply ...").
 * Returns Pair(shortTitle, fullRuleContent) when matched, or null for normal chat turns.
 */
fun detectAndExtractTeachRule(prompt: String): Pair<String, String>? {
    val clean = prompt.trim()
    if (clean.length < 8) return null
    val patterns = listOf(
        Regex("""^(?:মনে\s+রাখো|মনে\s+রেখো|শিখে\s+নাও|শিখো|সেভ\s+করো|রুল\s+সেভ\s+করো|নিয়ম\s+সেভ\s+করো|এখন\s+থেকে|সবসময়|সবসময়)\s*[:,-]?\s*(.+)$""", RegexOption.IGNORE_CASE),
        Regex("""^(?:remember\s+that|remember|learn\s+this|save\s+rule|from\s+now\s+on|always\s+reply|when\s+someone\s+says)\s*[:,-]?\s*(.+)$""", RegexOption.IGNORE_CASE)
    )
    for (p in patterns) {
        val m = p.find(clean) ?: continue
        val body = m.groupValues.getOrNull(1)?.trim().orEmpty()
        if (body.length >= 4) {
            val isWholeRule = clean.startsWith("এখন থেকে") ||
                clean.startsWith("সবসম") ||
                clean.startsWith("from now on", ignoreCase = true) ||
                clean.startsWith("always reply", ignoreCase = true) ||
                clean.startsWith("when someone says", ignoreCase = true)
            val content = if (isWholeRule) clean else body
            val title = content.take(36).trim()
            return title to content
        }
    }
    return null
}

/**
 * Extracts a requested call-name / nickname when the user asks TURFA what to call them
 * (e.g., "আমাকে বস বলে ডাকো", "আমাকে স্যার বলে ডাকবে", "call me Boss", "my name is Rahim").
 */
fun detectAndExtractUserCallName(prompt: String): String? {
    val clean = prompt.trim()
    if (clean.length < 4 || clean.length > 80) return null
    val patterns = listOf(
        Regex("""(?:আমাকে|আমারে)\s+(?:এখন\s+থেকে\s+)?(.+?)\s+(?:বলে\s+)?(?:ডাকো|ডাকবে|ডাকবেন|বলো|বলবে|বলবেন)"""),
        Regex("""(?:আমার\s+নাম)\s+(?:হলো|হল)?\s*([^\s,।!?]+(?:\s+[^\s,।!?]+)?)"""),
        Regex("""\b(?:call\s+me|address\s+me\s+as|you\s+can\s+call\s+me)\s+([A-Za-z0-9\u0980-\u09FF][A-Za-z0-9\u0980-\u09FF\s'-]{0,28})$""", RegexOption.IGNORE_CASE),
        Regex("""\bmy\s+name\s+is\s+([A-Za-z0-9\u0980-\u09FF][A-Za-z0-9\u0980-\u09FF\s'-]{0,28})$""", RegexOption.IGNORE_CASE)
    )
    for (p in patterns) {
        val m = p.find(clean) ?: continue
        val candidate = m.groupValues.getOrNull(1)
            ?.trim()
            ?.trim('"', '\'', '.', ',', '।', '!', '?')
            ?.replace(Regex("""\s+(?:বলে|না|please)$""", RegexOption.IGNORE_CASE), "")
            ?.trim()
            .orEmpty()
        if (candidate.isNotBlank() && candidate.length in 1..28) {
            return candidate
        }
    }
    return null
}

