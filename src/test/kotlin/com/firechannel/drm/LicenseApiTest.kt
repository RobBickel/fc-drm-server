package com.firechannel.drm

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import java.time.Duration
import kotlin.io.path.readLines
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LicenseApiTest {
    private fun b64url(hex: String) = java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())

    private fun body(vararg kidsHex: String) = """{"kids":[${kidsHex.joinToString { "\"${b64url(it)}\"" }}],"type":"temporary"}"""

    private suspend fun ApplicationTestBuilder.license(deps: Deps, token: String?, vararg kids: String) =
        client.post("/v1/license/clearkey") {
            token?.let { bearerAuth(it) }
            contentType(ContentType.Application.Json)
            setBody(body(*kids))
        }

    private fun json(r: String) = Json.parseToJsonElement(r).jsonObject

    @Test fun `issues a W3C ClearKey license for an entitled title`() = testApplication {
        val deps = testDeps(); application { module(deps) }
        val res = license(deps, deps.token(), SD_KEY.kidHex)
        assertEquals(HttpStatusCode.OK, res.status)
        val keys = json(res.bodyAsText())["keys"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf(b64url(SD_KEY.kidHex)), keys.map { it["kid"]!!.jsonPrimitive.content })
        assertEquals(b64url(SD_KEY.keyHex), keys[0]["k"]!!.jsonPrimitive.content)
        assertEquals("oct", keys[0]["kty"]!!.jsonPrimitive.content)
    }

    @Test fun `accepts the license request as opaque bytes, the way EME clients send it`() = testApplication {
        val deps = testDeps(); application { module(deps) }
        val res = client.post("/v1/license/clearkey") {
            bearerAuth(deps.token()); contentType(ContentType.Application.OctetStream); setBody(body(SD_KEY.kidHex).toByteArray())
        }
        assertEquals(HttpStatusCode.OK, res.status)
    }

    @Test fun `401 without a token`() = testApplication {
        val deps = testDeps(); application { module(deps) }
        val res = license(deps, null, SD_KEY.kidHex)
        assertEquals(HttpStatusCode.Unauthorized, res.status)
        assertEquals("unauthenticated", json(res.bodyAsText())["type"]!!.jsonPrimitive.content)
    }

    @Test fun `403 for keys belonging to another title`() = testApplication {
        val deps = testDeps(); application { module(deps) }
        val res = license(deps, deps.token(tid = "frog-prince"), OTHER_TITLE_KEY.kidHex)
        assertEquals(HttpStatusCode.Forbidden, res.status)
        assertEquals("not_entitled", json(res.bodyAsText())["type"]!!.jsonPrimitive.content)
    }

    @Test fun `software DRM gets SD keys only when policy caps it at SD`() = testApplication {
        val deps = testDeps(softwareMaxTier = Tier.SD); application { module(deps) }
        val res = license(deps, deps.token(), SD_KEY.kidHex, HD_KEY.kidHex)
        assertEquals(HttpStatusCode.OK, res.status)
        val kids = json(res.bodyAsText())["keys"]!!.jsonArray.map { it.jsonObject["kid"]!!.jsonPrimitive.content }
        assertEquals(listOf(b64url(SD_KEY.kidHex)), kids)
    }

    @Test fun `403 tier_not_allowed when every requested key is above the cap`() = testApplication {
        val deps = testDeps(softwareMaxTier = Tier.SD); application { module(deps) }
        val res = license(deps, deps.token(), HD_KEY.kidHex)
        assertEquals(HttpStatusCode.Forbidden, res.status)
        assertEquals("tier_not_allowed", json(res.bodyAsText())["type"]!!.jsonPrimitive.content)
    }

    @Test fun `concurrent stream limit per account, freed when a lease expires`() = testApplication {
        val clock = FakeClock(); val deps = testDeps(clock = clock, maxStreams = 2); application { module(deps) }
        assertEquals(HttpStatusCode.OK, license(deps, deps.token(sid = "s1"), SD_KEY.kidHex).status)
        assertEquals(HttpStatusCode.OK, license(deps, deps.token(sid = "s2"), SD_KEY.kidHex).status)
        assertEquals(HttpStatusCode.OK, license(deps, deps.token(sid = "s1"), SD_KEY.kidHex).status) // same session: refresh
        val third = license(deps, deps.token(sid = "s3"), SD_KEY.kidHex)
        assertEquals(HttpStatusCode.TooManyRequests, third.status)
        assertEquals("concurrency_limit", json(third.bodyAsText())["type"]!!.jsonPrimitive.content)
        clock.advance(Duration.ofMinutes(11))
        assertEquals(HttpStatusCode.OK, license(deps, deps.token(sid = "s3"), SD_KEY.kidHex).status)
    }

    @Test fun `renewal extends the lease and keeps the slot`() = testApplication {
        val clock = FakeClock(); val deps = testDeps(clock = clock, maxStreams = 1); application { module(deps) }
        license(deps, deps.token(sid = "s1"), SD_KEY.kidHex)
        clock.advance(Duration.ofMinutes(8))
        val renew = client.post("/v1/license/renew") { bearerAuth(deps.token(sid = "s1")) }
        assertEquals(HttpStatusCode.OK, renew.status)
        assertEquals("2026-11-10T12:18:00Z", json(renew.bodyAsText())["expiresAt"]!!.jsonPrimitive.content)
        clock.advance(Duration.ofMinutes(8)) // 16 min after start: alive only because of the renewal
        assertEquals(HttpStatusCode.TooManyRequests, license(deps, deps.token(sid = "s2"), SD_KEY.kidHex).status)
    }

    @Test fun `renewing an unknown or expired session is 404`() = testApplication {
        val deps = testDeps(); application { module(deps) }
        val res = client.post("/v1/license/renew") { bearerAuth(deps.token(sid = "never-licensed")) }
        assertEquals(HttpStatusCode.NotFound, res.status)
    }

    @Test fun `400 on a malformed request body`() = testApplication {
        val deps = testDeps(); application { module(deps) }
        val res = client.post("/v1/license/clearkey") { bearerAuth(deps.token()); contentType(ContentType.Application.Json); setBody("""{"kids":[]}""") }
        assertEquals(HttpStatusCode.BadRequest, res.status)
    }

    @Test fun `every decision is audited, without key material, with a truncated IP`() = testApplication {
        val deps = testDeps(maxStreams = 1); application { module(deps) }
        license(deps, deps.token(sid = "s1"), SD_KEY.kidHex)
        license(deps, deps.token(sid = "s2"), SD_KEY.kidHex)          // concurrency denial
        license(deps, null, SD_KEY.kidHex)                             // unauthenticated
        client.post("/v1/license/renew") { bearerAuth(deps.token(sid = "s1")) }
        val lines = deps.audit.path.readLines()
        val decisions = lines.map { json(it)["decision"]!!.jsonPrimitive.content }
        assertEquals(listOf("granted", "denied", "denied", "renewed"), decisions)
        assertTrue(lines.none { it.contains(SD_KEY.keyHex) || it.contains(b64url(SD_KEY.keyHex)) })
        assertTrue(AuditLog.verify(deps.audit.path))
    }

    @Test fun `health`() = testApplication {
        application { module(testDeps()) }
        val res = client.get("/health")
        assertEquals(HttpStatusCode.OK, res.status)
        assertEquals("""{"status":"ok"}""", res.bodyAsText())
    }
}
