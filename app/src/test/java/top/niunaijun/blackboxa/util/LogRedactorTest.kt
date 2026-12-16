package top.niunaijun.blackboxa.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogRedactorTest {

    private fun assertHidden(input: String, secret: String) {
        val out = LogRedactor.redact(input)
        assertFalse("secret '$secret' leaked in: $out", out.contains(secret))
    }

    @Test fun authorizationHeader() = assertHidden("Authorization: Bearer abc123SECRET", "abc123SECRET")

    @Test fun bearerInsideText() = assertHidden("sending with Bearer sk_live_ABCdef123456 now", "sk_live_ABCdef123456")

    @Test fun passwordKeyValue() = assertHidden("login failed password=hunter2 user=x", "hunter2")

    @Test fun jsonToken() = assertHidden("""{"access_token":"ya29.abcdefSECRET","expires":3600}""", "ya29.abcdefSECRET")

    @Test fun quotedPassword() = assertHidden("""pwd: "my secret phrase" ok""", "my secret phrase")

    @Test fun cookieHeaderWholeLine() {
        val out = LogRedactor.redact("Cookie: c_user=1000123; xs=44%3Aabc; datr=zzz\nnext line")
        assertFalse(out.contains("1000123"))
        assertFalse(out.contains("44%3Aabc"))
        assertTrue(out.contains("next line"))
    }

    @Test fun setCookieHeader() = assertHidden("Set-Cookie: sessionid=deadbeef1234; Path=/", "deadbeef1234")

    @Test fun platformSessionNames() {
        assertHidden("c_user=100012345 xs=abc%3Adef", "100012345")
        assertHidden("url?msToken=TOKENVALUE123&x=1", "TOKENVALUE123")
        assertHidden("sid_tt=abcd1234efgh", "abcd1234efgh")
    }

    @Test fun jwt() = assertHidden(
        "id eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dBjftJeZ4CVPmB92K27uhbUJU1p1r_wW1gFWFOEjXk end",
        "eyJhbGciOiJIUzI1NiJ9"
    )

    @Test fun email() = assertHidden("user someone@example.com tried", "someone@example.com")

    @Test fun longOpaqueToken() = assertHidden(
        "key AbCdEfGhIjKlMnOpQrStUvWxYz0123456789AbCdEfGh used", "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789AbCdEfGh"
    )

    @Test fun ordinaryLogLineIsUntouched() {
        val line = "D/BProcessManager: init bUid = 10042, bPid = 3 pkg=com.example.app"
        assertEquals(line, LogRedactor.redact(line))
    }

    @Test fun wordsContainingKeysAreNotMangled() {
        val line = "inside the session started; authority=top.x pin pointer"
        assertEquals(line, LogRedactor.redact(line))
    }
}
