package com.firechannel.drm

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.readLines

@Serializable data class TitleInfo(val titleId: String, val runtimeSec: Int, val rightsHolder: String)

/**
 * Versioned so every report says which rules produced it. Change the rules = bump the version.
 * creditAbandoned: whether time played with nobody present counts toward royalties (default: no; it is still reported).
 */
@Serializable data class RoyaltyPolicy(val version: String = "2026-11-11.1", val creditAbandoned: Boolean = false)

/** One aggregate row per title and territory. Deliberately contains no account, device or session identifiers. */
@Serializable data class ReportRow(
    val titleId: String, val territory: String, val rightsHolder: String?,
    // Demand (content ROI)
    val attempts: Int, val grantedSessions: Int, val unmetDemand: Int, val sessionsWithPlay: Int, val completedSessions: Int,
    // Consumption (royalties)
    val claimedSec: Double, val creditedSec: Double, val creditedHours: Double, val views: Double?,
    // Engagement split of claimed play time (content ROI)
    val activeSec: Double, val passiveSec: Double, val abandonedSec: Double,
)

@Serializable data class Report(val policy: RoyaltyPolicy, val generatedFrom: String, val records: Int, val rows: List<ReportRow>)

/**
 * View proof and royalty accounting from the hash-chained audit log (docs/architecture.md §3.7).
 * Credited time per session = min(client-claimed played seconds, server-witnessed session time), where the
 * witnessed time runs from the first grant to the last renewal or release, on the server's clock.
 * Views = credited seconds / runtime (the hours-viewed / runtime definition).
 */
object ConsumptionReport {
    private val json = Json { ignoreUnknownKeys = true }
    private val LICENSE_DENIALS = setOf("not_entitled", "tier_not_allowed", "concurrency_limit")

    private class Session(val titleId: String, val territory: String) {
        var grantedAt: Instant? = null; var lastSeen: Instant? = null
        val claimed = mutableMapOf("active" to 0.0, "passive" to 0.0, "abandoned" to 0.0)
        var endReason: String? = null
    }

    fun build(auditLog: Path, titles: List<TitleInfo>, policy: RoyaltyPolicy = RoyaltyPolicy(),
              from: Instant? = null, to: Instant? = null): List<ReportRow> = build(AuditLog.existingPaths(auditLog), titles, policy, from, to)

    /** All partitions of the audit log. Each session lives in exactly one partition, so sessions never span files. */
    fun build(auditLogs: List<Path>, titles: List<TitleInfo>, policy: RoyaltyPolicy = RoyaltyPolicy(),
              from: Instant? = null, to: Instant? = null): List<ReportRow> {
        check(auditLogs.isNotEmpty() && auditLogs.all { AuditLog.verify(it) }) { "audit chain is broken or missing; refusing to report consumption from tampered evidence" }
        val records = auditLogs.flatMap { p -> p.readLines().filter { it.isNotBlank() }.map { json.decodeFromString(AuditRecord.serializer(), it) } }
            .sortedBy { it.ts }
            .filter { r -> val t = Instant.parse(r.ts); (from == null || !t.isBefore(from)) && (to == null || t.isBefore(to)) }
            .filter { it.titleId != "-" }

        val sessions = linkedMapOf<Pair<String, String>, Session>()
        val denials = mutableMapOf<Pair<String, String>, MutableMap<String, Int>>()
        for (r in records) {
            val territory = r.territory ?: "unknown"
            val key = r.accountRef to r.sessionId
            when (r.decision) {
                "granted" -> sessions.getOrPut(key) { Session(r.titleId, territory) }.apply {
                    if (grantedAt == null) grantedAt = Instant.parse(r.ts); lastSeen = Instant.parse(r.ts)
                }
                "renewed", "released" -> sessions[key]?.apply {
                    lastSeen = Instant.parse(r.ts)
                    r.playedSec?.let { claimed.merge(r.engagement ?: "active", it, Double::plus) }
                    if (r.decision == "released") endReason = r.endReason
                }
                "denied" -> if (r.reason in LICENSE_DENIALS)
                    denials.getOrPut(r.titleId to territory) { mutableMapOf() }.merge(r.reason!!, 1, Int::plus)
            }
        }

        val byTitle = titles.associateBy { it.titleId }
        val groups = (sessions.values.map { it.titleId to it.territory } + denials.keys).distinct()
        return groups.map { (titleId, territory) ->
            val ss = sessions.values.filter { it.titleId == titleId && it.territory == territory }
            val credited = ss.sumOf { s ->
                val witnessed = Duration.between(s.grantedAt, s.lastSeen).toMillis() / 1000.0
                val eligible = s.claimed.getValue("active") + s.claimed.getValue("passive") +
                    if (policy.creditAbandoned) s.claimed.getValue("abandoned") else 0.0
                minOf(eligible, witnessed)
            }
            val denied = denials[titleId to territory].orEmpty()
            val runtime = byTitle[titleId]?.runtimeSec
            ReportRow(
                titleId = titleId, territory = territory, rightsHolder = byTitle[titleId]?.rightsHolder,
                attempts = ss.size + denied.values.sum(), grantedSessions = ss.size,
                unmetDemand = denied["concurrency_limit"] ?: 0,
                sessionsWithPlay = ss.count { s -> s.claimed.values.sum() > 0 },
                completedSessions = ss.count { it.endReason == "completed" },
                claimedSec = ss.sumOf { it.claimed.values.sum() }, creditedSec = credited, creditedHours = credited / 3600.0,
                views = runtime?.let { credited / it },
                activeSec = ss.sumOf { it.claimed.getValue("active") }, passiveSec = ss.sumOf { it.claimed.getValue("passive") },
                abandonedSec = ss.sumOf { it.claimed.getValue("abandoned") },
            )
        }.sortedWith(compareBy({ it.titleId }, { it.territory }))
    }

    fun toJson(rows: List<ReportRow>, policy: RoyaltyPolicy = RoyaltyPolicy(), source: String = "", records: Int = 0): String =
        Json { prettyPrint = true }.encodeToString(Report.serializer(), Report(policy, source, records, rows))
}

/** CLI: ./gradlew consumptionReport --args="<audit.jsonl> <titles.json> [--credit-abandoned]" */
fun main(args: Array<String>) {
    require(args.size >= 2) { "usage: <audit.jsonl> <titles.json> [--credit-abandoned]" }
    val policy = RoyaltyPolicy(creditAbandoned = "--credit-abandoned" in args)
    val titles = Json.decodeFromString<List<TitleInfo>>(Path.of(args[1]).toFile().readText())
    val rows = ConsumptionReport.build(Path.of(args[0]), titles, policy)
    println("%-14s %-4s %8s %7s %6s %7s %10s %10s %7s %9s %9s %9s".format(
        "title", "terr", "attempts", "granted", "unmet", "played", "claimed s", "credited s", "views", "active s", "passive s", "abandon s"))
    for (r in rows) println("%-14s %-4s %8d %7d %6d %7d %10.0f %10.0f %7s %9.0f %9.0f %9.0f".format(
        r.titleId, r.territory, r.attempts, r.grantedSessions, r.unmetDemand, r.sessionsWithPlay, r.claimedSec, r.creditedSec,
        r.views?.let { "%.2f".format(it) } ?: "-", r.activeSec, r.passiveSec, r.abandonedSec))
    println("policy ${policy.version}, creditAbandoned=${policy.creditAbandoned}")
}
