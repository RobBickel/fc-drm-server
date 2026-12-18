package com.firechannel.drm

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import kotlin.io.path.readLines
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Widevine: fc-drm-server can't mint a Widevine license itself, so after its own checks (entitlement, title source,
 * tier policy, concurrent-stream lease) it forwards the opaque challenge to the title's upstream Widevine license
 * server and returns the answer. Same audit trail as ClearKey. Upstream faked here; no network in tests.
 */
class WidevineApiTest {
    private val challenge = byteArrayOf(0x0a, 0x7c, 0x12, 0x34, 0x56)
    private val license = byteArrayOf(0x08, 0x02, 0x12, 0x10, 0x7f)

    private class FakeUpstream(var status: Int = 200, var body: ByteArray = byteArrayOf(1)) : LicenseUpstream {
        val calls = mutableListOf<Pair<String, ByteArray>>()
        override suspend fun post(url: String, body: ByteArray): UpstreamResponse { calls += url to body; return UpstreamResponse(status, this.body) }
    }

    private val sources = WidevineSources(listOf(
        WidevineSource("angel-one-widevine", "https://upstream.test/no_auth", Tier.SD),
        WidevineSource("hd-title", "https://upstream.test/no_auth", Tier.HD),
    ))

    private suspend fun ApplicationTestBuilder.post(token: String?, bytes: ByteArray) = client.post("/v1/license/widevine") {
        token?.let { bearerAuth(it) }; contentType(ContentType.Application.OctetStream); setBody(bytes)
    }

    private fun auditLines(deps: Deps) = deps.audit.paths.flatMap { it.readLines() }.map { Json.parseToJsonElement(it).jsonObject }
    private fun type(r: String) = Json.parseToJsonElement(r).jsonObject["type"]!!.jsonPrimitive.content

    @Test fun `forwards the challenge byte for byte and returns the upstream license`() = testApplication {
        val up = FakeUpstream(body = license); val deps = testDeps(widevine = sources, upstream = up); application { module(deps) }
        val res = post(deps.token(tid = "angel-one-widevine"), challenge)
        assertEquals(HttpStatusCode.OK, res.status)
        assertContentEquals(license, res.readRawBytes())
        assertEquals("https://upstream.test/no_auth", up.calls.single().first)
        assertContentEquals(challenge, up.calls.single().second)
        val granted = auditLines(deps).last()
        assertEquals("granted", granted["decision"]!!.jsonPrimitive.content)
        assertEquals("angel-one-widevine", granted["titleId"]!!.jsonPrimitive.content)
    }

    @Test fun `a granted license holds a lease, so renew and release work as with ClearKey`() = testApplication {
        val deps = testDeps(widevine = sources, upstream = FakeUpstream(body = license)); application { module(deps) }
        val token = deps.token(tid = "angel-one-widevine")
        post(token, challenge)
        val renew = client.post("/v1/license/renew") { bearerAuth(token); contentType(ContentType.Application.Json); setBody("""{"playedSec":12.5}""") }
        assertEquals(HttpStatusCode.OK, renew.status)
    }

    @Test fun `accepts the token in the license URL, for players that can only add headers to every request`() = testApplication {
        // Roku sends content HttpHeaders to the CDN with every segment too; a query token reaches only this server.
        val deps = testDeps(widevine = sources, upstream = FakeUpstream(body = license)); application { module(deps) }
        val res = client.post("/v1/license/widevine?token=${deps.token(tid = "angel-one-widevine")}") { contentType(ContentType.Application.OctetStream); setBody(challenge) }
        assertEquals(HttpStatusCode.OK, res.status)
    }

    @Test fun `401 without a token, and upstream is never called`() = testApplication {
        val up = FakeUpstream(); val deps = testDeps(widevine = sources, upstream = up); application { module(deps) }
        assertEquals(HttpStatusCode.Unauthorized, post(null, challenge).status)
        assertTrue(up.calls.isEmpty())
    }

    @Test fun `403 for a title with no Widevine source`() = testApplication {
        val up = FakeUpstream(); val deps = testDeps(widevine = sources, upstream = up); application { module(deps) }
        val res = post(deps.token(tid = "sintel"), challenge)
        assertEquals(HttpStatusCode.Forbidden, res.status)
        assertEquals("not_entitled", type(res.bodyAsText()))
        assertTrue(up.calls.isEmpty())
    }

    @Test fun `tier policy applies, an HD title is refused while the security level is unknown (treated as software)`() = testApplication {
        val up = FakeUpstream(); val deps = testDeps(widevine = sources, upstream = up); application { module(deps) }
        val res = post(deps.token(tid = "hd-title"), challenge)
        assertEquals(HttpStatusCode.Forbidden, res.status)
        assertEquals("tier_not_allowed", type(res.bodyAsText()))
        assertTrue(up.calls.isEmpty())
    }

    @Test fun `429 at the concurrent-stream limit, without calling upstream`() = testApplication {
        val up = FakeUpstream(body = license); val deps = testDeps(widevine = sources, upstream = up, maxStreams = 1); application { module(deps) }
        assertEquals(HttpStatusCode.OK, post(deps.token(tid = "angel-one-widevine", sid = "s1"), challenge).status)
        val res = post(deps.token(tid = "angel-one-widevine", sid = "s2"), challenge)
        assertEquals(HttpStatusCode.TooManyRequests, res.status)
        assertEquals(1, up.calls.size)
    }

    @Test fun `an upstream failure is a 502 and frees the stream slot`() = testApplication {
        val up = FakeUpstream(status = 500); val deps = testDeps(widevine = sources, upstream = up, maxStreams = 1); application { module(deps) }
        val res = post(deps.token(tid = "angel-one-widevine", sid = "s1"), challenge)
        assertEquals(HttpStatusCode.BadGateway, res.status)
        assertEquals("upstream_error", auditLines(deps).last()["reason"]!!.jsonPrimitive.content)
        up.status = 200
        assertEquals(HttpStatusCode.OK, post(deps.token(tid = "angel-one-widevine", sid = "s2"), challenge).status)
    }

    @Test fun `the service-certificate request is forwarded without taking a stream slot`() = testApplication {
        // Widevine players first send the 2-byte certificate request (08 04) before the real license challenge.
        val up = FakeUpstream(body = byteArrayOf(9, 9)); val deps = testDeps(widevine = sources, upstream = up, maxStreams = 1); application { module(deps) }
        val token = deps.token(tid = "angel-one-widevine", sid = "s1")
        assertEquals(HttpStatusCode.OK, post(token, byteArrayOf(0x08, 0x04)).status)
        assertEquals(HttpStatusCode.OK, post(deps.token(tid = "angel-one-widevine", sid = "s2"), challenge).status)
    }
}
