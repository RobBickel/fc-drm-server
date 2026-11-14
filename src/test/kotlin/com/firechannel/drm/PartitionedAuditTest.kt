package com.firechannel.drm

import java.nio.file.Files
import kotlin.io.path.readLines
import kotlin.io.path.writeLines
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Day 2 found one chain caps the fleet near 60k appends/s. Partitioned chains remove that serial step. */
class PartitionedAuditTest {
    private val clock = FakeClock()
    private fun rec(sid: String, decision: String = "granted") = AuditRecord("", sid, "acct", "dev", "frog-prince", emptyList(), "software", decision, null, "203.0.113.0/24")
    private fun log(partitions: Int = 4) = AuditLog(Files.createTempDirectory("audit").resolve("drm.audit.jsonl"), clock, partitions)

    @Test fun `a session always lands in the same partition, and sessions spread across all of them`() {
        val a = log()
        repeat(100) { a.append(rec("sess-$it")); a.append(rec("sess-$it", "renewed")) }
        val perPartition = a.paths.map { p -> p.readLines().map { it.substringAfter("\"sessionId\":\"").substringBefore('"') }.toSet() }
        assertEquals(4, perPartition.count { it.isNotEmpty() })
        assertEquals(100, perPartition.sumOf { it.size })   // no session split across partitions
    }

    @Test fun `every partition is its own verifiable chain, and tampering in one is caught`() {
        val a = log()
        repeat(40) { a.append(rec("sess-$it")) }
        assertTrue(a.verifyAll())
        val p = a.paths[2]; val lines = p.readLines().toMutableList()
        lines[0] = lines[0].replace("\"granted\"", "\"denied\""); p.writeLines(lines)
        assertFalse(a.verifyAll())
    }

    @Test fun `checkpoints catch truncation of the newest records`() {
        val a = log()
        repeat(40) { a.append(rec("sess-$it")) }
        a.checkpoint()
        assertTrue(a.verifyAll())
        val p = a.paths.first { it.readLines().size > 1 }
        p.writeLines(p.readLines().dropLast(1))       // delete the newest record: the chain alone still verifies
        assertTrue(AuditLog.verify(p))
        assertFalse(a.verifyAll())                     // but the checkpointed head is gone
    }

    @Test fun `each partition's chain resumes after a restart`() {
        val dir = Files.createTempDirectory("audit").resolve("drm.audit.jsonl")
        AuditLog(dir, clock, 4).apply { repeat(20) { append(rec("sess-$it")) } }
        AuditLog(dir, clock, 4).apply { repeat(20) { append(rec("sess-$it", "renewed")) }; assertTrue(verifyAll()) }
    }

    @Test fun `one partition keeps the original single-file layout`() {
        val a = log(partitions = 1)
        a.append(rec("s1"))
        assertEquals(listOf(a.path), a.paths)
    }
}
