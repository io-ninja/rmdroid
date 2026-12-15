package id.rmdroid.app.data

import org.json.JSONObject

sealed class PairingParseResult {
    data class FullPairing(val relayUrl: String, val phoneToken: String) : PairingParseResult()
    data class TokenOnly(val phoneToken: String) : PairingParseResult()
    data class UrlOnly(val relayUrl: String) : PairingParseResult()
    data class Error(val message: String) : PairingParseResult()
}

object PairingPayloadParser {

    fun parse(rawInput: String, allowPlainFallback: Boolean): PairingParseResult {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return PairingParseResult.Error("Data pairing kosong")
        }

        if (trimmed.startsWith("{")) {
            return parseJsonPayload(trimmed)
        }

        if (!allowPlainFallback) {
            return PairingParseResult.Error("QR tidak valid: harus JSON berisi relay_url dan phone_token")
        }

        if (isValidWsUrl(trimmed) && !trimmed.any { it.isWhitespace() }) {
            return PairingParseResult.UrlOnly(trimmed)
        }

        if (trimmed.length >= 24 && !trimmed.any { it.isWhitespace() }) {
            return PairingParseResult.TokenOnly(trimmed)
        }

        return PairingParseResult.Error("Clipboard tidak berisi JSON pairing atau PHONE_TOKEN yang valid")
    }

    private fun parseJsonPayload(rawJson: String): PairingParseResult {
        return try {
            val obj = JSONObject(rawJson)
            val relayUrl = obj.optString("relay_url", "").trim()
                .ifEmpty { obj.optString("relayUrl", "").trim() }
            val phoneToken = obj.optString("phone_token", "").trim()
                .ifEmpty { obj.optString("phoneToken", "").trim() }

            if (!isValidWsUrl(relayUrl)) {
                return PairingParseResult.Error("relay_url tidak valid (harus wss:// atau ws://)")
            }
            if (phoneToken.length < 24) {
                return PairingParseResult.Error("phone_token tidak valid (minimal 24 karakter)")
            }
            PairingParseResult.FullPairing(relayUrl = relayUrl, phoneToken = phoneToken)
        } catch (_: Exception) {
            PairingParseResult.Error("Format JSON pairing tidak valid")
        }
    }

    private fun isValidWsUrl(url: String): Boolean {
        return url.startsWith("wss://") || url.startsWith("ws://")
    }
}
