package top.niunaijun.blackboxa.util

/**
 * Removes secrets from diagnostic text before it is exported. Redaction is deliberately
 * aggressive: a few harmless values may be hidden, but credentials must never leak.
 *
 * Covered: Authorization / Cookie headers, bearer tokens, JWTs, key=value or "key":"value"
 * pairs for passwords / tokens / session identifiers (including common Facebook and TikTok
 * cookie names), e-mail addresses and long opaque token-like strings.
 */
object LogRedactor {
    const val MASK = "[REDACTED]"

    private val sensitiveKeys = listOf(
        "password", "passwd", "pwd", "passcode", "pin", "secret", "client_secret",
        "token", "access_token", "refresh_token", "id_token", "auth_token", "authtoken",
        "api_key", "apikey", "api-key", "authorization", "auth", "credential", "credentials",
        "session", "session_id", "sessionid", "sid", "sid_tt", "sid_guard", "sessdata",
        "cookie", "csrf", "csrftoken", "csrf_token", "xsrf", "xsrf-token",
        "c_user", "xs", "datr", "fb_dtsg", "jazoest", "lsd",
        "mstoken", "ttwid", "odin_tt", "uid_tt", "tt_csrf_token", "passport_csrf_token",
        "otp", "code_verifier", "private_key", "signature"
    )

    private val headerLine = Regex(
        "(?im)\\b(authorization|proxy-authorization|cookie|set-cookie|x-auth-token)\\s*:\\s*[^\\r\\n]*"
    )
    private val bearer = Regex("(?i)\\bbearer\\s+[A-Za-z0-9\\-._~+/]+=*")
    private val jwt = Regex("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]*")
    private val keyPattern = sensitiveKeys.joinToString("|") { Regex.escape(it) }
    // "key": "value"   |   key=value   |   key: value   (value may be quoted)
    private val keyValue = Regex(
        "(?i)([\"']?\\b(?:$keyPattern)\\b[\"']?\\s*[:=]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;&\"'}\\]]+)"
    )
    private val email = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val longToken = Regex(
        "(?<![A-Za-z0-9+/_-])(?=[A-Za-z0-9+/_-]*\\d)(?=[A-Za-z0-9+/_-]*[A-Za-z])[A-Za-z0-9+/_-]{40,}={0,2}"
    )

    fun redact(text: String): String {
        var out = text
        out = headerLine.replace(out) { m -> m.groupValues[1] + ": " + MASK }
        out = bearer.replace(out, "Bearer $MASK")
        out = jwt.replace(out, MASK)
        out = keyValue.replace(out) { m -> m.groupValues[1] + MASK }
        out = email.replace(out, "[EMAIL]")
        out = longToken.replace(out, MASK)
        return out
    }
}
