package com.firechannel.drm

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import kotlin.io.path.readLines
import kotlin.test.Test
import kotlin.test.assertEquals

/** Consumption reporting on renew and release (fc-contracts drm.yaml: UsageReport, ReleaseReport). */
class ConsumptionApiTest {
    private val sdKid = "ASNFZ4mrze8BI0VniavN7w"
    private suspend fun ApplicationTestBuilder.grant(token: String) = client.post("/v1/license/clearkey") {
        bearerAuth(token); contentType(ContentType.Application.Json); setBody("""{"kids":["$sdKid"]}""")
    }
    private suspend fun ApplicationTestBuilder.renew(token: String, body: String?) = client.post("/v1/license/renew") {
        bearerAuth(token); if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
    }
    private suspend fun ApplicationTestBuilder.release(token: String, body: String) = client.post("/v1/license/release") {
        bearerAuth(token); contentType(ContentType.Application.Json); setBody(body)
    }
    private fun Deps.lastRecord() = Json.parseToJsonElement(audit.path.readLines().last()).jsonObject

    @Test fun `renew records the client's consumption claim and territory in the audit chain`() = testApplication {
        val deps = testDeps(); application { module(deps) }
        grant(deps.token(ter = "GB"))
        assertEquals(HttpStatusCode.OK, renew(deps.token(ter = "GB"), """{"positionSec":301.5,"playedSec":298.0,"engagement":"active"}""").status)
        val r = deps.lastRecord()
        assertEquals("renewed", r["decision"]!!.jsonPrimitive.content)
        assertEquals(298.0, r["playedSec"]!!.jsonPrimitive.double)
        assertEquals("active", r["engagement"]!!.jsonPrimitive.content)
        assertEquals("GB", r["territory"]!!.jsonPrimitive.content)
        assertEquals(true, AuditLog.verify(deps.audit.path))
    }

    @Test fun `renew without a body still works`() = testApplication {
        val deps = testDeps(); application { module(deps) }
        grant(deps.token())
        assertEquals(HttpStatusCode.OK, renew(deps.token(), null).status)
    }

    @Test fun `a claim longer than one lease is rejected`() = testApplication {
        val deps = testDeps(); application { module(deps) }
        grant(deps.token())
        val res = renew(deps.token(), """{"playedSec":601}""")
        assertEquals(HttpStatusCode.BadRequest, res.status)
    }

    @Test fun `release records the end, and frees the stream slot immediately`() = testApplication {
        val deps = testDeps(maxStreams = 1); application { module(deps) }
        grant(deps.token(sid = "s1"))
        assertEquals(HttpStatusCode.TooManyRequests, grant(deps.token(sid = "s2")).status)
        assertEquals(HttpStatusCode.NoContent, release(deps.token(sid = "s1"), """{"playedSec":95,"positionSec":100,"engagement":"active","endReason":"completed"}""").status)
        val r = deps.lastRecord()
        assertEquals("released", r["decision"]!!.jsonPrimitive.content)
        assertEquals("completed", r["endReason"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, grant(deps.token(sid = "s2")).status)
    }

    @Test fun `releasing twice or an unknown session is 404`() = testApplication {
        val deps = testDeps(); application { module(deps) }
        grant(deps.token(sid = "s1"))
        release(deps.token(sid = "s1"), """{"playedSec":1,"endReason":"back"}""")
        assertEquals(HttpStatusCode.NotFound, release(deps.token(sid = "s1"), """{"playedSec":1,"endReason":"back"}""").status)
    }

    @Test fun `release needs an end reason`() = testApplication {
        val deps = testDeps(); application { module(deps) }
        grant(deps.token())
        assertEquals(HttpStatusCode.BadRequest, release(deps.token(), """{"playedSec":1}""").status)
    }
}
