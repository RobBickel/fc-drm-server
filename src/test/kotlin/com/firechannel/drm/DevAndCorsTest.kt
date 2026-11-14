package com.firechannel.drm

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class DevAndCorsTest {
    @Test fun `browser clients on allowed origins pass the CORS preflight for license requests`() = testApplication {
        application { module(testDeps(corsOrigins = listOf("http://localhost:5173"))) }
        val res = client.options("/v1/license/clearkey") {
            header(HttpHeaders.Origin, "http://localhost:5173")
            header(HttpHeaders.AccessControlRequestMethod, "POST")
            header(HttpHeaders.AccessControlRequestHeaders, "authorization,content-type")
        }
        assertEquals(HttpStatusCode.OK, res.status)
        assertEquals("http://localhost:5173", res.headers[HttpHeaders.AccessControlAllowOrigin])
    }

    @Test fun `other origins get no CORS grant`() = testApplication {
        application { module(testDeps(corsOrigins = listOf("http://localhost:5173"))) }
        val res = client.get("/health") { header(HttpHeaders.Origin, "https://evil.example") }
        assertNull(res.headers[HttpHeaders.AccessControlAllowOrigin])
    }

    @Test fun `dev mode issues an entitlement token the license endpoint accepts`() = testApplication {
        val deps = testDeps(dev = true); application { module(deps) }
        val res = client.post("/dev/v1/entitlements") {
            contentType(ContentType.Application.Json); setBody("""{"titleId":"frog-prince","sessionId":"web-abc12345","territory":"US"}""")
        }
        assertEquals(HttpStatusCode.OK, res.status)
        val token = Json.parseToJsonElement(res.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
        val claims = assertIs<TokenResult.Valid>(deps.tokens.verify(token)).claims
        assertEquals("frog-prince", claims.tid); assertEquals("web-abc12345", claims.sid); assertEquals("US", claims.ter)
    }

    @Test fun `the dev entitlement endpoint does not exist outside dev mode`() = testApplication {
        application { module(testDeps(dev = false)) }
        val res = client.post("/dev/v1/entitlements") { contentType(ContentType.Application.Json); setBody("""{"titleId":"frog-prince","sessionId":"s-12345678"}""") }
        assertEquals(HttpStatusCode.NotFound, res.status)
    }
}
