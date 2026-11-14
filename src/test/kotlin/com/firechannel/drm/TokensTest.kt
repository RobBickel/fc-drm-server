package com.firechannel.drm

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class TokensTest {
    private val clock = FakeClock()
    private val tokens = Tokens(SECRET.toByteArray(), clock)
    private val claims = Entitlement("acct-1", "dev-1", "frog-prince", "sess-1", clock.instant().plusSeconds(300).epochSecond)

    @Test fun `round-trips a signed token`() {
        assertEquals(TokenResult.Valid(claims), tokens.verify(tokens.mint(claims)))
    }

    @Test fun `rejects a token signed with another secret`() {
        val forged = Tokens("some-other-secret-0123456789abcdef".toByteArray(), clock).mint(claims)
        assertEquals(TokenResult.Invalid("bad_signature"), tokens.verify(forged))
    }

    @Test fun `rejects a tampered payload`() {
        val (h, _, s) = tokens.mint(claims).split(".")
        val evil = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"sub":"acct-1","dev":"dev-1","tid":"sintel","sid":"sess-1","exp":${claims.exp}}""".toByteArray())
        assertEquals(TokenResult.Invalid("bad_signature"), tokens.verify("$h.$evil.$s"))
    }

    @Test fun `rejects an expired token`() {
        val t = tokens.mint(claims); clock.advance(Duration.ofMinutes(6))
        assertEquals(TokenResult.Invalid("expired"), tokens.verify(t))
    }

    @Test fun `rejects garbage`() { assertIs<TokenResult.Invalid>(tokens.verify("not-a-jwt")) }

    @Test fun `rejects alg none`() {
        val (_, p, _) = tokens.mint(claims).split(".")
        val none = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"none","typ":"JWT"}""".toByteArray())
        assertEquals(TokenResult.Invalid("bad_alg"), tokens.verify("$none.$p."))
    }
}
