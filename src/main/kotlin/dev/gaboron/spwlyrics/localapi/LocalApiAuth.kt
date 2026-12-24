package dev.gaboron.spwlyrics.localapi

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

internal object LocalApiAuth {
    private const val BEARER_PREFIX = "Bearer "

    fun isValidPort(port: Int): Boolean = port in LOCAL_API_MIN_PORT..LOCAL_API_MAX_PORT

    /** Accept only exact loopback IPv4 Host values to block DNS rebinding attacks. */
    fun isValidHost(hostHeaders: List<String>, port: Int): Boolean {
        if (hostHeaders.size != 1) return false
        return hostHeaders[0] == "$LOCAL_API_HOST:$port"
    }

    /** Requires exactly one Authorization: Bearer <token> header with a single ASCII space. */
    fun extractBearerToken(authorizationHeaders: List<String>): String? {
        if (authorizationHeaders.size != 1) return null
        val header = authorizationHeaders[0]
        if (header.length <= BEARER_PREFIX.length) return null
        if (!header.regionMatches(0, BEARER_PREFIX, 0, BEARER_PREFIX.length, ignoreCase = true)) return null
        val token = header.substring(BEARER_PREFIX.length)
        if (token.isEmpty() || token.length > 256) return null
        if (token.any { it.isWhitespace() || it.isISOControl() }) return null
        return token
    }

    fun matches(expectedTokenBytes: ByteArray, authorizationHeaders: List<String>): Boolean {
        if (expectedTokenBytes.isEmpty()) return false
        val provided = extractBearerToken(authorizationHeaders) ?: return false
        return MessageDigest.isEqual(expectedTokenBytes, provided.toByteArray(StandardCharsets.UTF_8))
    }
}
