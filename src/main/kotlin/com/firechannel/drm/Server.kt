package com.firechannel.drm

import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Clock
import java.util.Base64

class Deps(
    val tokens: Tokens, val keys: KeyStore, val policy: Policy, val leases: Leases, val audit: AuditLog, val clock: Clock,
    /** DRM_ENV=dev only: enables /dev routes. Never true in production. */
    val dev: Boolean = false,
    /** Browser origins allowed to call the license API (web and webOS clients). */
    val corsOrigins: List<String> = emptyList(),
    /** Per-title upstream Widevine license servers. */
    val widevine: WidevineSources = WidevineSources(emptyList()),
    val upstream: LicenseUpstream = HttpUpstream(),
)

@Serializable data class DevEntitlementRequest(val titleId: String, val sessionId: String, val accountRef: String = "dev-account", val territory: String? = "US", val deviceId: String = "dev-device")
@Serializable data class DevEntitlement(val token: String)

@Serializable data class ClearKeyRequest(val kids: List<String>, val type: String = "temporary")
@Serializable data class Jwk(val kty: String = "oct", val kid: String, val k: String)
@Serializable data class ClearKeyLicense(val keys: List<Jwk>, val type: String = "temporary")
@Serializable data class Lease(val sessionId: String, val expiresAt: String)
@Serializable data class UsageReport(val playedSec: Double, val positionSec: Double? = null, val engagement: String? = null, val endReason: String? = null)

private val ENGAGEMENTS = setOf("active", "passive", "abandoned")
private val END_REASONS = setOf("back", "app_exit", "title_change", "error", "abandoned", "completed")
@Serializable data class Problem(val type: String, val title: String, val status: Int, val detail: String? = null)

private val b64e = Base64.getUrlEncoder().withoutPadding()
private val b64d = Base64.getUrlDecoder()
private fun hexToB64(hex: String) = b64e.encodeToString(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
private fun b64ToHex(s: String) = b64d.decode(s).joinToString("") { "%02x".format(it) }
private val problemJson = Json { explicitNulls = false }

/** Truncate client IPs before they reach the audit log: /24 for IPv4, /48 for IPv6. */
fun truncateIp(ip: String): String = when {
    ip.matches(Regex("""\d+\.\d+\.\d+\.\d+""")) -> ip.substringBeforeLast('.') + ".0/24"
    ':' in ip -> ip.split(':').take(3).joinToString(":") + "::/48"
    else -> ip
}

private suspend fun ApplicationCall.problem(status: HttpStatusCode, type: String, detail: String? = null) =
    respondText(problemJson.encodeToString(Problem.serializer(), Problem(type, status.description, status.value, detail)),
        ContentType.parse("application/problem+json"), status)

fun Application.module(deps: Deps) {
    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; encodeDefaults = true }) }
    if (deps.corsOrigins.isNotEmpty()) install(io.ktor.server.plugins.cors.routing.CORS) {
        deps.corsOrigins.forEach { o -> val u = java.net.URI(o); allowHost(u.authority, schemes = listOf(u.scheme)) }
        allowMethod(HttpMethod.Post); allowMethod(HttpMethod.Options)
        allowHeader(HttpHeaders.Authorization); allowHeader(HttpHeaders.ContentType)
    }

    fun audit(call: ApplicationCall, e: Entitlement?, keyIds: List<String>, decision: String, reason: String?, usage: UsageReport? = null) =
        deps.audit.append(AuditRecord(
            ts = "", sessionId = e?.sid ?: "-", accountRef = e?.sub ?: "-", deviceId = e?.dev ?: "-", titleId = e?.tid ?: "-",
            keyIds = keyIds, securityLevel = "software", decision = decision, reason = reason,
            clientIp = truncateIp(call.request.origin.remoteHost),
            territory = e?.ter, playedSec = usage?.playedSec, positionSec = usage?.positionSec,
            engagement = usage?.engagement, endReason = usage?.endReason,
        ))

    /** Parses and bounds-checks a consumption claim. A claim can't exceed one lease: the client must report at least that often. */
    suspend fun ApplicationCall.usage(required: Boolean, needsEndReason: Boolean): Result<UsageReport?> {
        val text = receiveText()
        if (text.isBlank()) return if (required) Result.failure(IllegalArgumentException("body required")) else Result.success(null)
        val u = runCatching { Json { ignoreUnknownKeys = true }.decodeFromString(UsageReport.serializer(), text) }.getOrElse { return Result.failure(it) }
        val problems = listOfNotNull(
            "playedSec must be between 0 and ${deps.leases.durationSec}".takeIf { u.playedSec !in 0.0..deps.leases.durationSec.toDouble() },
            "positionSec must be >= 0".takeIf { (u.positionSec ?: 0.0) < 0 },
            "engagement must be one of $ENGAGEMENTS".takeIf { u.engagement != null && u.engagement !in ENGAGEMENTS },
            "endReason is required".takeIf { needsEndReason && u.endReason == null },
            "endReason must be one of $END_REASONS".takeIf { u.endReason != null && u.endReason !in END_REASONS },
        )
        return if (problems.isEmpty()) Result.success(u) else Result.failure(IllegalArgumentException(problems.joinToString("; ")))
    }

    /**
     * Verifies the entitlement token, auditing and answering 401 on failure. Bearer header first; a `token` query
     * parameter is accepted for players that can only add headers to every request (Roku sends content headers to the
     * CDN with each segment, so a header token would leak into CDN logs). This server doesn't log request URLs.
     */
    suspend fun ApplicationCall.entitlement(): Entitlement? {
        val token = request.headers[HttpHeaders.Authorization]?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
            ?: request.queryParameters["token"]?.trim()
        val r: TokenResult = if (token.isNullOrEmpty()) TokenResult.Invalid("missing") else deps.tokens.verify(token)
        return when (r) {
            is TokenResult.Valid -> r.claims
            is TokenResult.Invalid -> { audit(this, null, emptyList(), "denied", "unauthenticated:${r.reason}"); problem(HttpStatusCode.Unauthorized, "unauthenticated", r.reason); null }
        }
    }

    routing {
        // Stand-in for the entitlement service so clients can be built and tested end to end. Dev only.
        if (deps.dev) post("/dev/v1/entitlements") {
            val r = runCatching { call.receive<DevEntitlementRequest>() }.getOrNull()
                ?: return@post call.problem(HttpStatusCode.BadRequest, "bad_request", "titleId and sessionId are required")
            val exp = deps.clock.instant().plusSeconds(4 * 3600).epochSecond
            call.respond(DevEntitlement(deps.tokens.mint(Entitlement(r.accountRef, r.deviceId, r.titleId, r.sessionId, exp, r.territory))))
        }

        get("/health") { call.respondText("""{"status":"ok"}""", ContentType.Application.Json) }

        post("/v1/license/clearkey") {
            val e = call.entitlement() ?: return@post
            // EME license requests are opaque bytes: browsers and Android's MediaDrm don't label them as JSON.
            val req = runCatching { Json { ignoreUnknownKeys = true }.decodeFromString(ClearKeyRequest.serializer(), call.receiveText()) }.getOrNull()
            val kidsHex = req?.kids?.mapNotNull { runCatching { b64ToHex(it) }.getOrNull() }
            if (req == null || req.kids.isEmpty() || kidsHex == null || kidsHex.size != req.kids.size || kidsHex.any { it.length != 32 }) {
                audit(call, e, emptyList(), "denied", "bad_request")
                return@post call.problem(HttpStatusCode.BadRequest, "bad_request", "kids must be 1+ base64url 16-byte key IDs")
            }
            val keys = kidsHex.map { deps.keys.find(it) }
            if (keys.any { it == null || it.titleId != e.tid }) {
                audit(call, e, kidsHex, "denied", "not_entitled")
                return@post call.problem(HttpStatusCode.Forbidden, "not_entitled", "key IDs do not belong to title ${e.tid}")
            }
            val allowed = keys.filterNotNull().filter { deps.policy.allows("software", it) }
            if (allowed.isEmpty()) {
                audit(call, e, kidsHex, "denied", "tier_not_allowed")
                return@post call.problem(HttpStatusCode.Forbidden, "tier_not_allowed", "requested tiers need hardware-backed DRM")
            }
            if (!deps.leases.acquire(e.sub, e.sid)) {
                audit(call, e, kidsHex, "denied", "concurrency_limit")
                return@post call.problem(HttpStatusCode.TooManyRequests, "concurrency_limit", "account is at its concurrent-stream limit")
            }
            audit(call, e, allowed.map { it.kidHex }, "granted", null)
            call.respond(ClearKeyLicense(allowed.map { Jwk(kid = hexToB64(it.kidHex), k = hexToB64(it.keyHex)) }))
        }

        // Widevine: our checks, then the opaque challenge goes to the title's upstream license server.
        // The challenge's client security level isn't parsed yet, so it's treated as software: SD keys only (§3.3).
        post("/v1/license/widevine") {
            val e = call.entitlement() ?: return@post
            val body = call.receive<ByteArray>()
            val source = deps.widevine.find(e.tid)
            if (source == null) {
                audit(call, e, emptyList(), "denied", "not_entitled")
                return@post call.problem(HttpStatusCode.Forbidden, "not_entitled", "no Widevine source for title ${e.tid}")
            }
            suspend fun forward(): UpstreamResponse? = runCatching { deps.upstream.post(source.licenseUrl, body) }.getOrNull()
            if (isServiceCertificateRequest(body)) {
                val r = forward() ?: return@post call.problem(HttpStatusCode.BadGateway, "upstream_error", "certificate request failed")
                return@post call.respondBytes(r.body, ContentType.Application.OctetStream, HttpStatusCode.fromValue(r.status))
            }
            if (!deps.policy.allows("software", ContentKey("", "", source.titleId, source.tier))) {
                audit(call, e, emptyList(), "denied", "tier_not_allowed")
                return@post call.problem(HttpStatusCode.Forbidden, "tier_not_allowed", "title tier ${source.tier} needs hardware-backed DRM")
            }
            if (!deps.leases.acquire(e.sub, e.sid)) {
                audit(call, e, emptyList(), "denied", "concurrency_limit")
                return@post call.problem(HttpStatusCode.TooManyRequests, "concurrency_limit", "account is at its concurrent-stream limit")
            }
            val r = forward()
            if (r == null || r.status !in 200..299) {
                deps.leases.release(e.sub, e.sid)
                audit(call, e, emptyList(), "denied", "upstream_error")
                return@post call.problem(HttpStatusCode.BadGateway, "upstream_error", "upstream license server answered ${r?.status ?: "nothing"}")
            }
            audit(call, e, emptyList(), "granted", null)
            call.respondBytes(r.body, ContentType.Application.OctetStream)
        }

        post("/v1/license/renew") {
            val e = call.entitlement() ?: return@post
            val usage = call.usage(required = false, needsEndReason = false).getOrElse {
                audit(call, e, emptyList(), "denied", "bad_request")
                return@post call.problem(HttpStatusCode.BadRequest, "bad_request", it.message)
            }
            val until = deps.leases.renew(e.sub, e.sid)
            if (until == null) {
                audit(call, e, emptyList(), "denied", "unknown_session")
                return@post call.problem(HttpStatusCode.NotFound, "unknown_session", "no live lease for session ${e.sid}")
            }
            audit(call, e, emptyList(), "renewed", null, usage)
            call.respond(Lease(e.sid, until.toString()))
        }

        post("/v1/license/release") {
            val e = call.entitlement() ?: return@post
            val usage = call.usage(required = true, needsEndReason = true).getOrElse {
                audit(call, e, emptyList(), "denied", "bad_request")
                return@post call.problem(HttpStatusCode.BadRequest, "bad_request", it.message)
            }
            if (!deps.leases.release(e.sub, e.sid)) {
                audit(call, e, emptyList(), "denied", "unknown_session")
                return@post call.problem(HttpStatusCode.NotFound, "unknown_session", "no live lease for session ${e.sid}")
            }
            audit(call, e, emptyList(), "released", null, usage)
            call.respond(HttpStatusCode.NoContent)
        }
    }
}
