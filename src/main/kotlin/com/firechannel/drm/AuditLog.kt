package com.firechannel.drm

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.security.MessageDigest
import java.time.Clock
import kotlin.io.path.exists
import kotlin.io.path.readLines

/** One license decision or consumption report (docs/architecture.md §3.6, §3.7). Never contains key material. */
@Serializable
data class AuditRecord(
    val ts: String, val sessionId: String, val accountRef: String, val deviceId: String, val titleId: String,
    val keyIds: List<String>, val securityLevel: String, val decision: String, val reason: String?, val clientIp: String,
    // Consumption evidence (docs/architecture.md §3.7): the client's claim, recorded on the server's clock.
    val territory: String? = null, val playedSec: Double? = null, val positionSec: Double? = null,
    val engagement: String? = null, val endReason: String? = null,
    val prevHash: String = "", val hash: String = "",
)

/**
 * Append-only, hash-chained JSON Lines, split into `partitions` independent chains (docs/architecture.md §3.6).
 * Each record's hash covers its content and the previous hash in ITS chain, so editing or deleting a record breaks
 * verification. A session always maps to the same chain, so per-session order is preserved. Partitions remove the single
 * serial writer that capped one chain at ~60k appends/s (Day 2 bench).
 * checkpoint() records every chain head; verifyAll() checks each head still exists, which also catches truncation of the
 * newest records. Production: checkpoints go to write-once storage (e.g. object lock), not a local file.
 */
class AuditLog(val path: Path, private val clock: Clock, val partitions: Int = 1) {
    init { require(partitions >= 1) }

    private class Chain(val path: Path) {
        var lastHash: String = if (path.exists()) path.readLines().lastOrNull { it.isNotBlank() }
            ?.let { json.decodeFromString(AuditRecord.serializer(), it).hash } ?: GENESIS else GENESIS
        // One open writer per chain for the process lifetime. flush() hands each record to the OS; it is not an fsync.
        val out = Files.newBufferedWriter(path, CREATE, APPEND)
    }

    /** One partition keeps the original single-file layout. */
    val paths: List<Path> = partitionPaths(path, partitions)
    private val chains = paths.map { Chain(it) }
    val checkpointPath: Path = path.resolveSibling("${path.fileName}.checkpoints")

    fun append(r: AuditRecord) {
        val c = chains[Math.floorMod(r.sessionId.hashCode(), partitions)]
        synchronized(c) {
            val withChain = r.copy(ts = clock.instant().toString(), prevHash = c.lastHash, hash = "")
            val sealed = withChain.copy(hash = hashOf(withChain))
            c.out.write(json.encodeToString(AuditRecord.serializer(), sealed)); c.out.newLine(); c.out.flush()
            c.lastHash = sealed.hash
        }
    }

    /** Records every chain head. Scheduled every minute by Main. */
    fun checkpoint() {
        val heads = chains.map { synchronized(it) { it.lastHash } }
        Files.writeString(checkpointPath, "{\"ts\":\"${clock.instant()}\",\"heads\":[${heads.joinToString(",") { "\"$it\"" }}]}\n", CREATE, APPEND)
    }

    /** Every chain verifies AND every checkpointed head is still present in its chain. */
    fun verifyAll(): Boolean = paths.all { verify(it) } && checkpointsHold()

    private fun checkpointsHold(): Boolean {
        if (!checkpointPath.exists()) return true
        val hashes = paths.map { p -> p.readLines().filter { it.isNotBlank() }.map { json.decodeFromString(AuditRecord.serializer(), it).hash }.toSet() }
        return checkpointPath.readLines().filter { it.isNotBlank() }.all { line ->
            val heads = Regex("\"([0-9a-f]{64})\"").findAll(line.substringAfter("heads")).map { it.groupValues[1] }.toList()
            heads.size == partitions && heads.withIndex().all { (i, h) -> h == GENESIS || h in hashes[i] }
        }
    }

    companion object {
        private val json = Json { encodeDefaults = true }
        private const val GENESIS = "0000000000000000000000000000000000000000000000000000000000000000"

        private fun hashOf(r: AuditRecord): String = MessageDigest.getInstance("SHA-256")
            .digest(json.encodeToString(AuditRecord.serializer(), r.copy(hash = "")).toByteArray())
            .joinToString("") { "%02x".format(it) }

        fun partitionPaths(base: Path, partitions: Int): List<Path> =
            if (partitions == 1) listOf(base)
            else (0 until partitions).map { base.resolveSibling(base.fileName.toString().removeSuffix(".jsonl") + ".p$it.jsonl") }

        /** The audit files that exist for a base path: the single file, or its partitions. */
        fun existingPaths(base: Path): List<Path> = if (base.exists()) listOf(base) else
            generateSequence(0) { it + 1 }.map { base.resolveSibling(base.fileName.toString().removeSuffix(".jsonl") + ".p$it.jsonl") }
                .takeWhile { it.exists() }.toList()

        fun verify(path: Path): Boolean {
            var prev = GENESIS
            for (line in path.readLines().filter { it.isNotBlank() }) {
                val r = runCatching { json.decodeFromString(AuditRecord.serializer(), line) }.getOrNull() ?: return false
                if (r.prevHash != prev || r.hash != hashOf(r)) return false
                prev = r.hash
            }
            return true
        }
    }
}
