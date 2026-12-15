package id.rmdroid.app.data

import org.json.JSONObject

sealed class PairingParseResult {
    data class FullPairing(
        val relayUrl: String,
        val phoneToken: String,
        val pairCode: String = ""
    ) : PairingParseResult()
    data class PairCodeOnly(val pairCode: String) : PairingParseResult()
    data class TokenOnly(val phoneToken: String) : PairingParseResult()
    data class UrlOnly(val relayUrl: String) : PairingParseResult()
    data class Error(val message: String) : PairingParseResult()
}

object PairingPayloadParser {

    private val SIX_DIGIT_REGEX = Regex("^\\d{6}$")
    private val PAIR_URL_CODE_REGEX = Regex("^https?://[^\\s/]+/pair/(\\d{6})/?$", RegexOption.IGNORE_CASE)

    fun normalizeSixDigitCode(raw: String): String {
        return raw.trim().replace(Regex("[\\s-]+"), "")
    }

    fun isValidSixDigitCode(raw: String): Boolean {
        return SIX_DIGIT_REGEX.matches(normalizeSixDigitCode(raw))
    }

    fun extractPairCode(rawInput: String): String? {
        val trimmed = rawInput.trim()
        val cleanDigits = normalizeSixDigitCode(trimmed)
        if (SIX_DIGIT_REGEX.matches(cleanDigits)) {
            return cleanDigits
        }
        val urlMatch = PAIR_URL_CODE_REGEX.matchEntire(trimmed)
        if (urlMatch != null) {
            return urlMatch.groupValues[1]
        }
        return null
    }

    fun parse(rawInput: String, allowPlainFallback: Boolean): PairingParseResult {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return PairingParseResult.Error("Data pairing kosong")
        }

        if (trimmed.startsWith("{")) {
            return parseJsonPayload(trimmed)
        }

        val extractedCode = extractPairCode(trimmed)
        if (extractedCode != null) {
            return PairingParseResult.PairCodeOnly(extractedCode)
        }

        if (!allowPlainFallback) {
            return PairingParseResult.Error("QR tidak valid: harus JSON pairing atau kode 6 digit")
        }

        if (isValidWsUrl(trimmed) && !trimmed.any { it.isWhitespace() }) {
            return PairingParseResult.UrlOnly(trimmed)
        }

        if (trimmed.length >= 24 && !trimmed.any { it.isWhitespace() }) {
            return PairingParseResult.TokenOnly(trimmed)
        }

        return PairingParseResult.Error("Clipboard tidak berisi kode 6 digit, JSON pairing, atau PHONE_TOKEN yang valid")
    }

    private fun parseJsonPayload(rawJson: String): PairingParseResult {
        return try {
            val obj = JSONObject(rawJson)
            val relayUrl = obj.optString("relay_url", "").trim()
                .ifEmpty { obj.optString("relayUrl", "").trim() }
            val phoneToken = obj.optString("phone_token", "").trim()
                .ifEmpty { obj.optString("phoneToken", "").trim() }
            val rawPairCode = obj.optString("pair_code", "").trim()
                .ifEmpty { obj.optString("pairCode", "").trim() }
            val pairCode = if (isValidSixDigitCode(rawPairCode)) normalizeSixDigitCode(rawPairCode) else ""

            if (!isValidWsUrl(relayUrl)) {
                return PairingParseResult.Error("relay_url tidak valid (harus wss:// atau ws://)")
            }
            if (phoneToken.length < 24) {
                return PairingParseResult.Error("phone_token tidak valid (minimal 24 karakter)")
            }
            PairingParseResult.FullPairing(
                relayUrl = relayUrl,
                phoneToken = phoneToken,
                pairCode = pairCode
            )
        } catch (_: Exception) {
            PairingParseResult.Error("Format JSON pairing tidak valid")
        }
    }

    private fun isValidWsUrl(url: String): Boolean {
        return url.startsWith("wss://") || url.startsWith("ws://")
    }
}
