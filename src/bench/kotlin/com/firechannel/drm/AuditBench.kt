package com.firechannel.drm

import java.nio.file.Files
import java.time.Clock
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * Measures the audit chain's append ceiling with no HTTP in the way: the one serial step in the license path.
 * Usage: ./gradlew auditBench   (writes to a temp file, deleted afterwards)
 */
fun main() {
    val rec = AuditRecord("", "sess-1", "acct-1", "dev-1", "frog-prince", listOf("0123456789abcdef0123456789abcdef"),
        "software", "granted", null, "203.0.113.0/24")
    val n = 400_000
    fun run(threads: Int, partitions: Int): Double {
        val path = Files.createTempDirectory("bench").resolve("a.jsonl")
        val log = AuditLog(path, Clock.systemUTC(), partitions)
        repeat(50_000) { log.append(rec) } // warm-up (JIT)
        val latch = CountDownLatch(threads)
        val t0 = System.nanoTime()
        // Distinct sessions per thread so partitioned chains actually spread the load.
        repeat(threads) { t -> thread { val r = rec.copy(sessionId = "sess-$t"); repeat(n / threads) { log.append(r) }; latch.countDown() } }
        latch.await()
        val perSec = n / ((System.nanoTime() - t0) / 1e9)
        log.paths.forEach { Files.deleteIfExists(it) }
        return perSec
    }
    for (partitions in listOf(1, 16)) for (threads in listOf(1, 2, 4, 8, 16)) {
        val best = (1..3).maxOf { run(threads, partitions) }
        println("partitions=%2d threads=%2d  appends/s=%,.0f".format(partitions, threads, best))
    }
}
