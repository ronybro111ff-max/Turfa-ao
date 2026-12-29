package com.example.core

/**
 * Result of classifying arbitrary user-entered API keys/URLs regardless of input box order.
 */
data class RoutedApiKeys(
    val geminiKey: String = "",
    val elevenLabsPrimaryKey: String = "",
    val elevenLabsBackupKey: String = "",
    val cartesiaKey: String = "",
    val maya1Url: String = "",
    val maya1BearerToken: String = "",
    val totalProvided: Int = 0
) {
    val preferredVoiceEngine: String
        get() = when {
            elevenLabsPrimaryKey.isNotBlank() || elevenLabsBackupKey.isNotBlank() -> "ElevenLabs"
            cartesiaKey.isNotBlank() -> "Cartesia"
            maya1Url.isNotBlank() -> "Maya-1 Voice"
            else -> "Gemini Natural"
        }

    val hasAnyConfigured: Boolean
        get() = totalProvided > 0
}

object SmartApiKeyRouter {

    private val hex32Regex = Regex("^[0-9a-fA-F]{32}$")
    private val urlRegex = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE)
    private val bearerPrefixRegex = Regex("^bearer\\s+", RegexOption.IGNORE_CASE)

    /**
     * Cleans whitespace, line breaks, and accidental surrounding quotes from a pasted credential.
     */
    fun cleanInput(raw: String): String {
        var s = raw.trim()
            .replace("\r", "")
            .replace("\n", "")
            .trim()
        while (s.length >= 2 &&
            ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))
        ) {
            s = s.substring(1, s.length - 1).trim()
        }
        return s
    }

    /**
     * Automatically detects what service each pasted key or URL belongs to,
     * no matter which generic input field the user placed it in.
     */
    fun routeApiKeys(rawInputs: List<String>): RoutedApiKeys {
        val cleanedUnique = rawInputs
            .map(::cleanInput)
            .filter { it.isNotBlank() }
            .distinct()

        if (cleanedUnique.isEmpty()) return RoutedApiKeys()

        var gemini = ""
        var el1 = ""
        var el2 = ""
        var cartesia = ""
        var mayaUrl = ""
        var mayaToken = ""
        val unrecognized = mutableListOf<String>()

        for (entry in cleanedUnique) {
            val lower = entry.lowercase()
            when {
                urlRegex.matches(entry) -> {
                    if (mayaUrl.isBlank()) mayaUrl = entry
                }
                lower.startsWith("sk_car_") -> {
                    if (cartesia.isBlank()) cartesia = entry
                }
                entry.startsWith("AIza") && entry.length >= 16 -> {
                    if (gemini.isBlank()) gemini = entry
                }
                lower.startsWith("sk_") || hex32Regex.matches(entry) -> {
                    when {
                        el1.isBlank() -> el1 = entry
                        el2.isBlank() -> el2 = entry
                    }
                }
                lower.startsWith("maya_") -> {
                    if (mayaToken.isBlank()) mayaToken = entry
                }
                bearerPrefixRegex.containsMatchIn(entry) -> {
                    val stripped = entry.replace(bearerPrefixRegex, "").trim()
                    if (stripped.isNotBlank() && mayaToken.isBlank()) {
                        mayaToken = stripped
                    }
                }
                else -> unrecognized.add(entry)
            }
        }

        // Route any unknown-format key into open voice slots so nothing is silently dropped;
        // the multi-API failover chain automatically skips any key that fails at runtime.
        for (extra in unrecognized) {
            when {
                mayaUrl.isNotBlank() && mayaToken.isBlank() -> mayaToken = extra
                el1.isBlank() -> el1 = extra
                cartesia.isBlank() -> cartesia = extra
                el2.isBlank() -> el2 = extra
                mayaToken.isBlank() -> mayaToken = extra
            }
        }

        return RoutedApiKeys(
            geminiKey = gemini,
            elevenLabsPrimaryKey = el1,
            elevenLabsBackupKey = el2,
            cartesiaKey = cartesia,
            maya1Url = mayaUrl,
            maya1BearerToken = mayaToken,
            totalProvided = cleanedUnique.size
        )
    }
}
