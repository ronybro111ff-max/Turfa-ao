package com.example.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

enum class ApiSlotType(val label: String) {
    GEMINI_KEY("Gemini API"),
    OPENAI_COMPAT("OpenAI API"),
    GROK_API("Grok API"),
    CUSTOM_REST("Custom REST");

    companion object {
        val selectableTypes: List<ApiSlotType> = listOf(GEMINI_KEY, OPENAI_COMPAT, GROK_API)

        fun fromStored(raw: String?): ApiSlotType =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: GEMINI_KEY
    }
}

data class ApiSlotConfig(
    val id: String, // slot_1, slot_2, slot_3
    val displayTitle: String,
    val name: String = "",
    val type: ApiSlotType = ApiSlotType.GEMINI_KEY,
    val endpointUrl: String = "",
    val apiKey: String = "",
    val modelName: String = "",
    val sourceBotFileId: String = ""
) {
    fun isConfigured(): Boolean = when (type) {
        ApiSlotType.GEMINI_KEY -> apiKey.isNotBlank()
        ApiSlotType.OPENAI_COMPAT -> apiKey.isNotBlank()
        ApiSlotType.GROK_API -> apiKey.isNotBlank()
        ApiSlotType.CUSTOM_REST -> endpointUrl.trim().startsWith("http")
    }

    fun isExternalNonGemini(): Boolean = isConfigured() && type != ApiSlotType.GEMINI_KEY

    fun effectiveEndpoint(): String = when (type) {
        ApiSlotType.OPENAI_COMPAT -> endpointUrl.trim().ifBlank { "https://api.openai.com/v1" }
        ApiSlotType.GROK_API -> endpointUrl.trim().ifBlank { "https://api.x.ai/v1" }
        else -> endpointUrl.trim()
    }

    fun effectiveModel(): String = when (type) {
        ApiSlotType.OPENAI_COMPAT -> modelName.trim().ifBlank { "gpt-4o-mini" }
        ApiSlotType.GROK_API -> modelName.trim().ifBlank { "grok-2-latest" }
        else -> modelName.trim()
    }

    fun effectiveLabel(): String = name.trim().ifBlank { type.label }
}

data class EffectiveApiRouting(
    val externalOverrideSlot: ApiSlotConfig? = null,
    val customGeminiSlot: ApiSlotConfig? = null,
    val customGeminiKey: String = "",
    val isGeminiPaused: Boolean = false,
    val hasValidGeminiConfig: Boolean = false,
    val statusLabel: String = "Gemini Flash সক্রিয়"
)

fun evaluateApiRouting(
    activeSlotId: String,
    configuredSlots: List<ApiSlotConfig>,
    activeBotFile: SavedBotFile?,
    customGeminiKey: String,
    firebaseReady: Boolean,
    savedFileIds: Set<String>? = null
): EffectiveApiRouting {
    val cleanGeminiKey = customGeminiKey.trim()
    val rawSelectedSlot = configuredSlots.firstOrNull { it.id == activeSlotId && it.isConfigured() }
    val selectedSlotStillValid = rawSelectedSlot?.takeIf { slot ->
        slot.sourceBotFileId.isBlank() || savedFileIds == null || slot.sourceBotFileId in savedFileIds
    }

    if (selectedSlotStillValid != null && selectedSlotStillValid.isExternalNonGemini()) {
        return EffectiveApiRouting(
            externalOverrideSlot = selectedSlotStillValid,
            customGeminiKey = cleanGeminiKey,
            isGeminiPaused = true,
            hasValidGeminiConfig = cleanGeminiKey.isNotBlank() || firebaseReady,
            statusLabel = "${selectedSlotStillValid.effectiveLabel()} চালু • Gemini বন্ধ"
        )
    }

    val activeExternalBotSlot = activeBotFile?.toActiveExternalSlotDraft()?.takeIf { it.isExternalNonGemini() }
    if (activeExternalBotSlot != null) {
        return EffectiveApiRouting(
            externalOverrideSlot = activeExternalBotSlot,
            customGeminiKey = cleanGeminiKey,
            isGeminiPaused = true,
            hasValidGeminiConfig = cleanGeminiKey.isNotBlank() || firebaseReady,
            statusLabel = "${activeExternalBotSlot.effectiveLabel()} ফাইল চালু • Gemini বন্ধ"
        )
    }

    val geminiSlot = selectedSlotStillValid?.takeIf { it.type == ApiSlotType.GEMINI_KEY }
    val hasGemini = geminiSlot != null || cleanGeminiKey.isNotBlank() || firebaseReady
    val activeGeminiLabel = when {
        geminiSlot != null -> "${geminiSlot.effectiveLabel()} সক্রিয়"
        cleanGeminiKey.isNotBlank() -> "Gemini Flash (Custom Key) সক্রিয়"
        firebaseReady -> "Gemini Flash সক্রিয়"
        else -> "Gemini API Key প্রয়োজন"
    }
    return EffectiveApiRouting(
        externalOverrideSlot = null,
        customGeminiSlot = geminiSlot,
        customGeminiKey = cleanGeminiKey,
        isGeminiPaused = false,
        hasValidGeminiConfig = hasGemini,
        statusLabel = activeGeminiLabel
    )
}

/**
 * Manages 3 persistent, encrypted custom API slots inside Android Keystore.
 * Every saved API remains stored when switching between Default Cloud, Slot 1, Slot 2, or Slot 3.
 */
class ApiSlotManager(private val credentialStore: SecureCredentialStore) {

    private val _slots = MutableStateFlow(loadAllSlots())
    val slots: StateFlow<List<ApiSlotConfig>> = _slots.asStateFlow()

    fun loadAllSlots(): List<ApiSlotConfig> = SLOT_IDS.mapIndexed { idx, slotId ->
        loadSlot(slotId, "API Slot ${idx + 1}")
    }

    fun getSlot(slotId: String): ApiSlotConfig? {
        val idx = SLOT_IDS.indexOf(slotId)
        if (idx < 0) return null
        return loadSlot(slotId, "API Slot ${idx + 1}")
    }

    private fun loadSlot(slotId: String, defaultTitle: String): ApiSlotConfig {
        val raw = credentialStore.getSecret(storageKey(slotId))
        if (raw.isBlank()) {
            val defaultType = when (slotId) {
                SLOT_1 -> ApiSlotType.GEMINI_KEY
                SLOT_2 -> ApiSlotType.OPENAI_COMPAT
                else -> ApiSlotType.GROK_API
            }
            return ApiSlotConfig(id = slotId, displayTitle = defaultTitle, type = defaultType)
        }
        return try {
            val obj = JSONObject(raw)
            ApiSlotConfig(
                id = slotId,
                displayTitle = defaultTitle,
                name = obj.optString("name", ""),
                type = ApiSlotType.fromStored(obj.optString("type", ApiSlotType.GEMINI_KEY.name)),
                endpointUrl = obj.optString("endpointUrl", ""),
                apiKey = obj.optString("apiKey", ""),
                modelName = obj.optString("modelName", ""),
                sourceBotFileId = obj.optString("sourceBotFileId", "")
            )
        } catch (_: Exception) {
            ApiSlotConfig(id = slotId, displayTitle = defaultTitle)
        }
    }

    fun saveSlot(slot: ApiSlotConfig): Boolean {
        val safeUrl = slot.endpointUrl.trim().let { url ->
            if (url.isBlank() || url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
        }
        val payload = JSONObject().apply {
            put("name", slot.name.trim())
            put("type", slot.type.name)
            put("endpointUrl", safeUrl)
            put("apiKey", slot.apiKey.trim())
            put("modelName", slot.modelName.trim())
            put("sourceBotFileId", slot.sourceBotFileId.trim())
        }.toString()
        val ok = credentialStore.putSecret(storageKey(slot.id), payload)
        if (ok) _slots.value = loadAllSlots()
        return ok
    }

    fun clearSlot(slotId: String) {
        credentialStore.putSecret(storageKey(slotId), "")
        _slots.value = loadAllSlots()
    }

    fun clearSlotsForSourceFile(fileId: String): List<String> {
        if (fileId.isBlank()) return emptyList()
        val clearedIds = mutableListOf<String>()
        loadAllSlots().forEach { slot ->
            if (slot.sourceBotFileId == fileId) {
                credentialStore.putSecret(storageKey(slot.id), "")
                clearedIds.add(slot.id)
            }
        }
        if (clearedIds.isNotEmpty()) {
            _slots.value = loadAllSlots()
        }
        return clearedIds
    }

    private fun storageKey(slotId: String): String = "custom_api_slot_cfg_$slotId"

    companion object {
        const val DEFAULT_CLOUD_ID = "default"
        const val SLOT_1 = "slot_1"
        const val SLOT_2 = "slot_2"
        const val SLOT_3 = "slot_3"
        val SLOT_IDS = listOf(SLOT_1, SLOT_2, SLOT_3)
    }
}
