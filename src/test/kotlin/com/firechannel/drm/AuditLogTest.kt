package com.firechannel.drm

import java.nio.file.Files
import kotlin.io.path.readLines
import kotlin.io.path.writeLines
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuditLogTest {
    private val clock = FakeClock()
    private fun rec(decision: String) = AuditRecord(
        ts = "", sessionId = "sess-1", accountRef = "acct-1", deviceId = "dev-1", titleId = "frog-prince",
        keyIds = listOf(SD_KEY.kidHex), securityLevel = "software", decision = decision, reason = null, clientIp = "203.0.113.0/24",
    )

    @Test fun `appends hash-chained records that verify`() {
        val log = AuditLog(Files.createTempFile("a", ".jsonl"), clock)
        log.append(rec("granted")); log.append(rec("renewed")); log.append(rec("denied"))
        assertEquals(3, log.path.readLines().size)
        assertTrue(AuditLog.verify(log.path))
    }

    @Test fun `detects an edited record`() {
        val log = AuditLog(Files.createTempFile("a", ".jsonl"), clock)
        log.append(rec("denied")); log.append(rec("granted"))
        val lines = log.path.readLines().toMutableList()
        lines[0] = lines[0].replace("\"denied\"", "\"granted\"")
        log.path.writeLines(lines)
        assertFalse(AuditLog.verify(log.path))
    }

    @Test fun `detects a deleted record`() {
        val log = AuditLog(Files.createTempFile("a", ".jsonl"), clock)
        log.append(rec("granted")); log.append(rec("granted")); log.append(rec("granted"))
        log.path.writeLines(log.path.readLines().filterIndexed { i, _ -> i != 1 })
        assertFalse(AuditLog.verify(log.path))
    }

    @Test fun `resumes the chain after a restart`() {
        val path = Files.createTempFile("a", ".jsonl")
        AuditLog(path, clock).append(rec("granted"))
        AuditLog(path, clock).append(rec("renewed"))
        assertTrue(AuditLog.verify(path))
    }
}
