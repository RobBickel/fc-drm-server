package com.firechannel.drm

import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.time.Duration
import kotlin.io.path.readLines
import kotlin.io.path.writeLines
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Royalty and ROI reporting from the audit chain. Sessions are driven through the real API on a fake clock,
 * so the server-witnessed times are exactly known.
 */
class ConsumptionReportTest {
    private val sdKid = "ASNFZ4mrze8BI0VniavN7w"
    private val clock = FakeClock()
    private val deps = testDeps(clock = clock, maxStreams = 1)

    private suspend fun ApplicationTestBuilder.grant(sub: String, sid: String, ter: String = "US") = client.post("/v1/license/clearkey") {
        bearerAuth(deps.token(sub = sub, sid = sid, ter = ter)); contentType(ContentType.Application.Json); setBody("""{"kids":["$sdKid"]}""")
    }
    private suspend fun ApplicationTestBuilder.renew(sub: String, sid: String, played: Double, engagement: String = "active", ter: String = "US") =
        client.post("/v1/license/renew") {
            bearerAuth(deps.token(sub = sub, sid = sid, ter = ter)); contentType(ContentType.Application.Json)
            setBody("""{"playedSec":$played,"engagement":"$engagement"}""")
        }
    private suspend fun ApplicationTestBuilder.release(sub: String, sid: String, played: Double, reason: String, engagement: String = "active", ter: String = "US") =
        client.post("/v1/license/release") {
            bearerAuth(deps.token(sub = sub, sid = sid, ter = ter)); contentType(ContentType.Application.Json)
            setBody("""{"playedSec":$played,"engagement":"$engagement","endReason":"$reason"}""")
        }
    private fun report(policy: RoyaltyPolicy = RoyaltyPolicy()) = ConsumptionReport.build(deps.audit.path, TITLES, policy)
    private fun row(r: List<ReportRow>, territory: String = "US") = r.single { it.titleId == "frog-prince" && it.territory == territory }

    @Test fun `credits the client's played time when the server witnessed at least that long`() = testApplication {
        application { module(deps) }
        grant("a1", "s1"); clock.advance(Duration.ofMinutes(5)); renew("a1", "s1", 290.0)
        clock.advance(Duration.ofMinutes(3)); release("a1", "s1", 170.0, "completed")
        val r = row(report())
        assertEquals(460.0, r.creditedSec)            // 290 + 170 claimed, 480 s witnessed
        assertEquals(4.6, r.views!!, 1e-9)            // 460 s / 100 s runtime
        assertEquals(1, r.completedSessions)
    }

    @Test fun `caps inflated claims at the server-witnessed session time`() = testApplication {
        application { module(deps) }
        grant("a1", "s1"); clock.advance(Duration.ofMinutes(5)); renew("a1", "s1", 600.0)
        clock.advance(Duration.ofMinutes(1)); release("a1", "s1", 600.0, "back")
        val r = row(report())
        assertEquals(360.0, r.creditedSec)            // claimed 1,200 s, witnessed 6 min
        assertEquals(1_200.0, r.claimedSec)
    }

    @Test fun `abandoned time is reported but not credited, unless the policy says so`() = testApplication {
        application { module(deps) }
        grant("a1", "s1"); clock.advance(Duration.ofMinutes(5)); renew("a1", "s1", 300.0, "active")
        clock.advance(Duration.ofMinutes(5)); renew("a1", "s1", 300.0, "passive")
        clock.advance(Duration.ofMinutes(5)); release("a1", "s1", 300.0, "abandoned", engagement = "abandoned")
        val default = row(report())
        assertEquals(600.0, default.creditedSec)
        assertEquals(300.0, default.activeSec); assertEquals(300.0, default.passiveSec); assertEquals(300.0, default.abandonedSec)
        assertEquals(900.0, row(report(RoyaltyPolicy(creditAbandoned = true))).creditedSec)
    }

    @Test fun `splits by territory and counts unmet demand`() = testApplication {
        application { module(deps) }
        grant("a1", "s1", ter = "US")
        grant("a1", "s2", ter = "US")                 // denied: concurrency limit = unmet demand
        grant("a2", "s3", ter = "GB"); clock.advance(Duration.ofMinutes(2)); release("a2", "s3", 100.0, "completed", ter = "GB")
        val rows = report()
        val us = row(rows, "US"); val gb = row(rows, "GB")
        assertEquals(2, us.attempts); assertEquals(1, us.grantedSessions); assertEquals(1, us.unmetDemand)
        assertEquals(0, us.sessionsWithPlay)          // granted but never reported playing
        assertEquals(1, gb.grantedSessions); assertEquals(100.0, gb.creditedSec)
    }

    @Test fun `reports contain no account or device identifiers`() = testApplication {
        application { module(deps) }
        grant("acct-secret-123", "s1"); clock.advance(Duration.ofMinutes(1)); release("acct-secret-123", "s1", 60.0, "back")
        val text = ConsumptionReport.toJson(report())
        assertTrue("acct-secret-123" !in text && "dev-1" !in text && "s1" !in text, text)
    }

    @Test fun `refuses to report from a tampered audit chain`() = testApplication {
        application { module(deps) }
        grant("a1", "s1"); clock.advance(Duration.ofMinutes(5)); renew("a1", "s1", 100.0)
        val lines = deps.audit.path.readLines().toMutableList()
        lines[1] = lines[1].replace("\"playedSec\":100.0", "\"playedSec\":300.0")
        deps.audit.path.writeLines(lines)
        assertFailsWith<IllegalStateException> { report() }
    }
}
